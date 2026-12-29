#!/usr/bin/env python3
"""Feishu -> local Codex bridge daemon for AI Passport (Scenario A).

Supports two modes:
1. `group-poll` (default): Polls the configured 「工牌闪念」 Feishu group (`feishu.flashGroupChatId`
   in `android-companion/local.properties`) via `lark-cli im +chat-messages-list --as user`. Automatically picks up any new
   `🎙️ 工牌闪念` webhook message pushed from the AI Passport Android app (DOWN button)
   as well as `#codex` messages from the authorized user, runs local `codex exec`, and
   replies directly in the group.
2. `bot-ws`: Subscribes to `im.message.receive_v1` over Feishu's official WebSocket long
   connection via `lark-cli event consume --as bot` for direct P2P messages to the bot.
"""

from __future__ import annotations

import argparse
from collections import deque
from dataclasses import dataclass
import json
import os
import re
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
from typing import Callable, Optional

from tts_adpcm import synthesize_tts_adpcm
from workflows import run_declared_workflow

DEFAULT_ALLOW_USER = ""
DEFAULT_PAIPAI_USER_ID = ""
DEFAULT_FLASH_CHAT_ID = ""
DEFAULT_SANDBOX = "bypass"
DEFAULT_TIMEOUT_SEC = 180
DEFAULT_POLL_INTERVAL_SEC = 3.0
MAX_REPLY_CHARS = 3500
MAX_SEEN_IDS = 512

FLASH_NOTE_PREFIX = "🎙️ 工牌闪念"
WORKFLOW_PREFIX = "⚡ WORKFLOW:"
BRIDGE_REPLY_PREFIX = "🤖 [Codex]"

MENTION_RE = re.compile(r"@_user_\d+\s*")
PREFIX_RE = re.compile(r"^(?:#codex|/codex|codex[:：])\s*", re.IGNORECASE)


@dataclass(frozen=True)
class IncomingMessage:
    message_id: str
    chat_id: str
    chat_type: str
    sender_id: str
    sender_type: str
    message_type: str
    prompt: str


class MessageDeduplicator:
    """Bounded FIFO deduplicator keyed by Feishu `message_id`."""

    def __init__(self, capacity: int = MAX_SEEN_IDS) -> None:
        self._capacity = max(1, capacity)
        self._order: deque[str] = deque()
        self._seen: set[str] = set()

    def mark_seen(self, message_id: str) -> None:
        if not message_id or message_id in self._seen:
            return
        if len(self._order) >= self._capacity:
            oldest = self._order.popleft()
            self._seen.discard(oldest)
        self._order.append(message_id)
        self._seen.add(message_id)

    def seen_or_add(self, message_id: str) -> bool:
        if not message_id:
            return True
        if message_id in self._seen:
            return True
        self.mark_seen(message_id)
        return False


def extract_prompt_text(raw_content: str, require_prefix: bool = False) -> Optional[str]:
    """Cleans Feishu text content, stripping mention tokens and optional trigger prefix."""
    if not raw_content:
        return None
    text = raw_content.strip()
    if text.startswith("{") and text.endswith("}"):
        try:
            parsed = json.loads(text)
            if isinstance(parsed, dict) and isinstance(parsed.get("text"), str):
                text = parsed["text"].strip()
        except json.JSONDecodeError:
            pass

    if text.startswith(BRIDGE_REPLY_PREFIX):
        return None

    text = MENTION_RE.sub("", text).strip()
    if not text:
        return None

    if text.startswith(FLASH_NOTE_PREFIX):
        rest = text[len(FLASH_NOTE_PREFIX) :].strip()
        return rest if rest else None

    if text.startswith(WORKFLOW_PREFIX):
        return text

    has_prefix = bool(PREFIX_RE.match(text))
    if require_prefix and not has_prefix:
        return None
    if has_prefix:
        text = PREFIX_RE.sub("", text).strip()

    return text if text else None


def parse_feishu_event(
    line: str,
    allowed_user_id: str,
    require_group_prefix: bool = True,
) -> Optional[IncomingMessage]:
    """Parses one NDJSON line from `lark-cli event consume im.message.receive_v1`."""
    try:
        payload = json.loads(line)
    except json.JSONDecodeError:
        return None

    if not isinstance(payload, dict):
        return None
    if payload.get("type") != "im.message.receive_v1":
        return None
    if payload.get("sender_type") != "user":
        return None

    sender_id = str(payload.get("sender_id") or "").strip()
    if allowed_user_id and sender_id != allowed_user_id:
        return None

    message_id = str(payload.get("message_id") or payload.get("id") or "").strip()
    chat_id = str(payload.get("chat_id") or "").strip()
    chat_type = str(payload.get("chat_type") or "p2p").strip()
    message_type = str(payload.get("message_type") or "text").strip()
    if not message_id or not chat_id:
        return None
    if message_type not in ("text", "post"):
        return None

    raw_content = str(payload.get("content") or "")
    require_prefix = require_group_prefix and chat_type == "group"
    prompt = extract_prompt_text(raw_content, require_prefix=require_prefix)
    if not prompt:
        return None

    return IncomingMessage(
        message_id=message_id,
        chat_id=chat_id,
        chat_type=chat_type,
        sender_id=sender_id,
        sender_type="user",
        message_type=message_type,
        prompt=prompt,
    )


def parse_group_list_message(
    item: dict,
    allowed_user_id: str,
    allow_webhook_flash_note: bool = True,
) -> Optional[IncomingMessage]:
    """Parses one message object from `lark-cli im +chat-messages-list`.

    Accepts:
    - Custom bot webhook messages (`sender_type == "app"`) starting with `🎙️ 工牌闪念`, OR
    - Authorized user messages starting with `#codex` / `/codex` / `codex:` (or `🎙️ 工牌闪念`).
    Never triggers on our own `🤖 [Codex]` replies.
    """
    if not isinstance(item, dict) or item.get("deleted"):
        return None

    message_id = str(item.get("message_id") or "").strip()
    chat_id = str(item.get("chat_id") or "").strip()
    msg_type = str(item.get("msg_type") or "").strip()
    content = str(item.get("content") or "").strip()
    if not message_id or not chat_id or not content or msg_type not in ("text", "post"):
        return None
    if content.startswith(BRIDGE_REPLY_PREFIX):
        return None

    sender = item.get("sender") if isinstance(item.get("sender"), dict) else {}
    sender_type = str(sender.get("sender_type") or "").strip()
    sender_id = str(sender.get("id") or "").strip()

    if sender_type == "app":
        if not allow_webhook_flash_note or (
            not content.startswith(FLASH_NOTE_PREFIX) and not content.startswith(WORKFLOW_PREFIX)
        ):
            return None
        prompt = extract_prompt_text(content, require_prefix=False)
    elif sender_type == "user":
        if allowed_user_id and sender_id != allowed_user_id:
            return None
        prompt = extract_prompt_text(content, require_prefix=True)
    else:
        return None

    if not prompt:
        return None

    return IncomingMessage(
        message_id=message_id,
        chat_id=chat_id,
        chat_type="group",
        sender_id=sender_id,
        sender_type=sender_type,
        message_type=msg_type,
        prompt=prompt,
    )


def format_feishu_reply(reply_text: str, max_chars: int = MAX_REPLY_CHARS) -> str:
    clean = (reply_text or "").strip()
    if not clean:
        clean = "已完成处理，但未返回文本内容。"
    if not clean.startswith(BRIDGE_REPLY_PREFIX):
        clean = f"{BRIDGE_REPLY_PREFIX}\n{clean}"
    if len(clean) <= max_chars:
        return clean
    return clean[: max_chars - 24].rstrip() + "\n\n…（输出过长已截断）"


def build_codex_prompt(user_prompt: str) -> str:
    return (
        "用户通过飞书 / AI Passport 工牌语音远程向你发来一条指令。\n"
        "请直接给出清晰、简洁的中文回复（适合手机飞书阅读，不要输出多余寒暄），"
        "并在回复的最后单独加一行 `DEVICE: <不超过48字符的纯英文/数字摘要>` "
        "（例如 `DEVICE: 15d annual leave left` 或 `DEVICE: Sunny 22C tomorrow`），"
        "用于同步展示在工牌的 ASCII 小屏幕上：\n\n"
        f"{user_prompt}"
    )


def _child_env() -> dict[str, str]:
    env = os.environ.copy()
    env["LARK_CLI_NO_PROXY"] = "1"
    path = env.get("PATH", "")
    extra = ["/opt/homebrew/bin", "/usr/local/bin"]
    for p in extra:
        if p not in path:
            path = f"{p}:{path}"
    env["PATH"] = path
    return env


def run_codex_exec(
    prompt: str,
    workdir: str,
    sandbox: str = DEFAULT_SANDBOX,
    model: Optional[str] = None,
    timeout_sec: int = DEFAULT_TIMEOUT_SEC,
) -> tuple[bool, str]:
    """Runs local `codex exec` non-interactively and captures the final reply."""
    with tempfile.NamedTemporaryFile(prefix="codex_reply_", suffix=".txt", delete=False) as tf:
        out_path = tf.name

    cmd = ["codex", "exec"]
    if sandbox == "bypass":
        cmd.append("--dangerously-bypass-approvals-and-sandbox")
    else:
        cmd.extend(["--sandbox", sandbox])
    cmd.extend([
        "--skip-git-repo-check",
        "-C",
        workdir,
        "-o",
        out_path,
    ])
    if model:
        cmd.extend(["-m", model])
    cmd.append(build_codex_prompt(prompt))

    try:
        proc = subprocess.run(
            cmd,
            env=_child_env(),
            capture_output=True,
            text=True,
            timeout=timeout_sec,
            check=False,
        )
        reply = ""
        if os.path.exists(out_path):
            with open(out_path, "r", encoding="utf-8", errors="replace") as f:
                reply = f.read().strip()

        if proc.returncode == 0 and reply:
            return True, reply
        if reply:
            return True, reply

        err_tail = (proc.stderr or proc.stdout or "").strip()[-400:]
        return False, f"Codex 执行失败（exit={proc.returncode}）：\n{err_tail}"
    except subprocess.TimeoutExpired:
        return False, f"Codex 执行超时（>{timeout_sec}s），请简化问题或稍后重试。"
    except FileNotFoundError:
        return False, "本机未找到 `codex` 命令，请检查 PATH 配置。"
    finally:
        try:
            os.remove(out_path)
        except OSError:
            pass


def fetch_group_messages(chat_id: str, page_size: int = 8) -> list[dict]:
    cmd = [
        "lark-cli",
        "im",
        "+chat-messages-list",
        "--chat-id",
        chat_id,
        "--page-size",
        str(page_size),
        "--as",
        "user",
    ]
    proc = subprocess.run(
        cmd,
        env=_child_env(),
        capture_output=True,
        text=True,
        timeout=20,
        check=False,
    )
    if proc.returncode != 0:
        print(f"[bridge] fetch_group_messages failed: {proc.stderr.strip()}", file=sys.stderr, flush=True)
        return []
    try:
        parsed = json.loads(proc.stdout)
        msgs = parsed.get("data", {}).get("messages", [])
        return msgs if isinstance(msgs, list) else []
    except json.JSONDecodeError:
        return []


def load_local_properties(repo_root: str) -> dict[str, str]:
    """Reads key/value pairs from `~/.ai-passport/config.properties` and optional `android-companion/local.properties`."""
    home_dir = os.environ.get("AI_PASSPORT_HOME") or os.path.join(os.path.expanduser("~"), ".ai-passport")
    candidates = [
        os.path.join(repo_root, "android-companion", "local.properties"),
        os.path.join(home_dir, "config.properties"),
    ]
    result: dict[str, str] = {}
    for props_path in candidates:
        if not os.path.isfile(props_path):
            continue
        try:
            with open(props_path, "r", encoding="utf-8") as f:
                for raw_line in f:
                    line = raw_line.strip()
                    if not line or line.startswith("#") or "=" not in line:
                        continue
                    k, v = line.split("=", 1)
                    result[k.strip()] = v.strip().replace("\\:", ":").replace("\\=", "=")
        except OSError:
            continue
    return result


def load_webhook_from_local_properties(repo_root: str) -> str:
    return load_local_properties(repo_root).get("feishu.groupWebhook", "")


def _fetch_paipai_tenant_token(app_id: str, app_secret: str) -> str:
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    token_req = urllib.request.Request(
        "https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal",
        data=json.dumps({"app_id": app_id, "app_secret": app_secret}).encode("utf-8"),
        headers={"Content-Type": "application/json; charset=utf-8"},
        method="POST",
    )
    with opener.open(token_req, timeout=15) as resp:
        tok_data = json.loads(resp.read().decode("utf-8", errors="replace"))
    return str(tok_data.get("tenant_access_token") or "").strip()


def upload_paipai_audio_file(tenant_token: str, adpcm_bytes: bytes) -> str:
    """Uploads raw 208-byte IMA-ADPCM frames via Feishu `im/v1/files`, returning `file_key`."""
    if not tenant_token or not adpcm_bytes:
        return ""
    boundary = "----CodexTts" + uuid.uuid4().hex
    parts = [
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file_type\"\r\n\r\nstream\r\n".encode("utf-8"),
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file_name\"\r\n\r\ncodex_reply.adpcm\r\n".encode("utf-8"),
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"codex_reply.adpcm\"\r\nContent-Type: application/octet-stream\r\n\r\n".encode("utf-8"),
        adpcm_bytes,
        f"\r\n--{boundary}--\r\n".encode("utf-8"),
    ]
    body = b"".join(parts)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(
        "https://open.feishu.cn/open-apis/im/v1/files",
        data=body,
        headers={
            "Authorization": f"Bearer {tenant_token}",
            "Content-Type": f"multipart/form-data; boundary={boundary}",
        },
        method="POST",
    )
    with opener.open(req, timeout=30) as resp:
        data = json.loads(resp.read().decode("utf-8", errors="replace"))
    if data.get("code", -1) != 0:
        return ""
    return str(data.get("data", {}).get("file_key") or "").strip()


def send_paipai_p2p(
    app_id: str,
    app_secret: str,
    receive_open_id: str,
    text: str,
    with_tts: bool = True,
) -> bool:
    """Sends Codex's reply (plus optional Tingting TTS `.adpcm` file_key) to the 派派 P2P chat."""
    if not app_id or not app_secret or not receive_open_id:
        return False
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        tenant_token = _fetch_paipai_tenant_token(app_id, app_secret)
        if not tenant_token:
            return False

        formatted = format_feishu_reply(text)
        if with_tts:
            adpcm = synthesize_tts_adpcm(text)
            if adpcm:
                file_key = upload_paipai_audio_file(tenant_token, adpcm)
                if file_key:
                    formatted = f"{formatted}\nAUDIO_KEY: {file_key}"
                    print(
                        f"[bridge] Uploaded TTS ADPCM ({len(adpcm)} B, {len(adpcm)//208} frames) -> {file_key}",
                        flush=True,
                    )

        msg_body = {
            "receive_id": receive_open_id,
            "msg_type": "text",
            "content": json.dumps({"text": formatted}, ensure_ascii=False),
        }
        msg_req = urllib.request.Request(
            "https://open.feishu.cn/open-apis/im/v1/messages?receive_id_type=open_id",
            data=json.dumps(msg_body, ensure_ascii=False).encode("utf-8"),
            headers={
                "Content-Type": "application/json; charset=utf-8",
                "Authorization": f"Bearer {tenant_token}",
            },
            method="POST",
        )
        with opener.open(msg_req, timeout=15) as resp2:
            res_data = json.loads(resp2.read().decode("utf-8", errors="replace"))
            if res_data.get("code", -1) != 0:
                print(f"[bridge] send_paipai_p2p API error: {res_data}", file=sys.stderr, flush=True)
                return False
            return True
    except (urllib.error.URLError, OSError, json.JSONDecodeError) as err:
        print(f"[bridge] send_paipai_p2p error: {err}", file=sys.stderr, flush=True)
        return False


def send_feishu_webhook(webhook_url: str, text: str) -> bool:
    """Posts a text message directly to a Feishu Custom Bot Webhook (no user send scope needed)."""
    if not webhook_url:
        print("[bridge] send_feishu_webhook failed: missing webhook URL", file=sys.stderr, flush=True)
        return False
    body = json.dumps(
        {
            "msg_type": "text",
            "content": {"text": format_feishu_reply(text)},
        },
        ensure_ascii=False,
    ).encode("utf-8")
    req = urllib.request.Request(
        webhook_url,
        data=body,
        headers={"Content-Type": "application/json; charset=utf-8"},
        method="POST",
    )
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=20) as resp:
            resp_text = resp.read().decode("utf-8", errors="replace")
            if resp.status < 200 or resp.status >= 300:
                print(f"[bridge] webhook HTTP {resp.status}: {resp_text[:200]}", file=sys.stderr, flush=True)
                return False
            try:
                parsed = json.loads(resp_text)
                if parsed.get("code", parsed.get("StatusCode", 0)) != 0:
                    print(f"[bridge] webhook API error: {resp_text[:200]}", file=sys.stderr, flush=True)
                    return False
            except json.JSONDecodeError:
                pass
            return True
    except (urllib.error.URLError, OSError) as err:
        print(f"[bridge] send_feishu_webhook error: {err}", file=sys.stderr, flush=True)
        return False


def send_feishu_bot_dm(user_open_id: str, text: str) -> bool:
    """Sends a text message directly to the user via the lark-cli bot identity."""
    cmd = [
        "lark-cli",
        "im",
        "+messages-send",
        "--user-id",
        user_open_id,
        "--text",
        format_feishu_reply(text),
        "--as",
        "bot",
    ]
    proc = subprocess.run(
        cmd,
        env=_child_env(),
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )
    if proc.returncode != 0:
        print(f"[bridge] send_feishu_bot_dm failed: {proc.stderr.strip()}", file=sys.stderr, flush=True)
        return False
    return True


def send_feishu_text(chat_id: str, text: str, identity: str = "bot") -> bool:
    """Sends a text message back to the Feishu chat."""
    cmd = [
        "lark-cli",
        "im",
        "+messages-send",
        "--chat-id",
        chat_id,
        "--text",
        format_feishu_reply(text),
        "--as",
        identity,
    ]
    proc = subprocess.run(
        cmd,
        env=_child_env(),
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )
    if proc.returncode != 0:
        print(f"[bridge] send_feishu_text failed: {proc.stderr.strip()}", file=sys.stderr, flush=True)
        return False
    return True


def dispatch_workflow_or_codex(
    prompt: str,
    codex_runner: Callable[[str], tuple[bool, str]],
    workdir: str = "",
) -> tuple[bool, str]:
    """Runs declarative workflows from workflows.json; falls back to Codex for free-form prompts."""
    if prompt.startswith(WORKFLOW_PREFIX):
        wf_name = prompt[len(WORKFLOW_PREFIX) :].strip().lower()
        return run_declared_workflow(wf_name, codex_runner=codex_runner, workdir=workdir)
    return codex_runner(prompt)


def handle_incoming_message(
    msg: IncomingMessage,
    dedup: MessageDeduplicator,
    codex_runner: Callable[[str], tuple[bool, str]],
    feishu_sender: Callable[[str, str], bool],
    send_ack: bool = False,
    dry_run: bool = False,
) -> bool:
    """Processes one validated message: dedup -> optional ack -> workflow/codex -> reply."""
    if dedup.seen_or_add(msg.message_id):
        return False

    print(
        f"[bridge] RX {msg.message_id} ({msg.chat_type}/{msg.sender_type}): {msg.prompt}",
        flush=True,
    )
    if send_ack and not dry_run:
        feishu_sender(msg.chat_id, f"已收到，本机 Codex 正在处理：\n> {msg.prompt}")

    ok, reply = dispatch_workflow_or_codex(msg.prompt, codex_runner)
    formatted = format_feishu_reply(reply)
    print(f"[bridge] Done (ok={ok}, chars={len(formatted)})", flush=True)

    if dry_run:
        print(f"[bridge][dry-run] Would send to {msg.chat_id}:\n{formatted}", flush=True)
        return True

    return feishu_sender(msg.chat_id, formatted)


def run_group_poll_loop(args: argparse.Namespace, stop_flag: threading.Event) -> int:
    dedup = MessageDeduplicator()
    codex_runner = lambda prompt: run_codex_exec(
        prompt=prompt,
        workdir=args.workdir,
        sandbox=args.sandbox,
        model=args.model,
        timeout_sec=args.timeout,
    )

    local_props = load_local_properties(args.workdir)
    chat_id = (
        args.chat_id
        or os.environ.get("FEISHU_FLASH_CHAT_ID", "").strip()
        or local_props.get("feishu.flashGroupChatId", "")
    )
    allow_user = (
        args.allow_user
        or os.environ.get("FEISHU_ALLOW_USER_OPEN_ID", "").strip()
        or local_props.get("feishu.allowUserOpenId", "")
    )
    paipai_user_id = (
        args.paipai_user_id
        or os.environ.get("FEISHU_PAIPAI_USER_OPEN_ID", "").strip()
        or local_props.get("feishu.paipaiUserOpenId", "")
    )
    if not chat_id:
        print(
            "[bridge] ERROR: missing --chat-id / feishu.flashGroupChatId in android-companion/local.properties",
            file=sys.stderr,
            flush=True,
        )
        return 2
    args.chat_id = chat_id
    args.allow_user = allow_user
    args.paipai_user_id = paipai_user_id

    webhook_url = (
        args.webhook_url
        or os.environ.get("FEISHU_GROUP_WEBHOOK", "").strip()
        or local_props.get("feishu.groupWebhook", "")
    )
    paipai_app_id = local_props.get("feishu.appId", "")
    paipai_app_secret = local_props.get("feishu.appSecret", "")
    paipai_enabled = bool(paipai_app_id and paipai_app_secret and args.paipai_user_id)

    if args.reply_mode == "webhook":
        if not webhook_url:
            print(
                "[bridge] ERROR: --reply-mode webhook requires --webhook-url, "
                "FEISHU_GROUP_WEBHOOK, or feishu.groupWebhook in android-companion/local.properties",
                file=sys.stderr,
                flush=True,
            )
            return 2

        def _send_webhook_and_paipai(_chat_id: str, text: str) -> bool:
            ok_wh = send_feishu_webhook(webhook_url, text)
            ok_p2p = (
                send_paipai_p2p(paipai_app_id, paipai_app_secret, args.paipai_user_id, text)
                if paipai_enabled
                else False
            )
            return ok_wh or ok_p2p

        sender = _send_webhook_and_paipai
    else:
        sender = lambda _chat_id, text: send_feishu_bot_dm(args.allow_user, text)

    print(
        f"[bridge] Polling group {args.chat_id} every {args.poll_interval}s "
        f"(reply={args.reply_mode}, paipai_p2p={paipai_enabled}, sandbox={args.sandbox}, workdir={args.workdir})",
        flush=True,
    )

    # Seed existing message IDs so startup does not replay historical messages.
    initial = fetch_group_messages(args.chat_id, page_size=15)
    for item in initial:
        mid = str(item.get("message_id") or "").strip()
        if mid:
            dedup.mark_seen(mid)
    print(f"[bridge] Ready! Seeded {len(initial)} existing messages. Waiting for new 🎙️ 工牌闪念 / #codex ...", flush=True)

    if args.check_ready:
        return 0

    while not stop_flag.is_set():
        stop_flag.wait(args.poll_interval)
        if stop_flag.is_set():
            break

        msgs = fetch_group_messages(args.chat_id, page_size=8)
        # Process oldest-first among newly fetched items.
        for item in reversed(msgs):
            if stop_flag.is_set():
                break
            mid = str(item.get("message_id") or "").strip()
            parsed = parse_group_list_message(
                item,
                allowed_user_id=args.allow_user,
                allow_webhook_flash_note=True,
            )
            if parsed is None:
                if mid:
                    dedup.mark_seen(mid)
                continue
            handled = handle_incoming_message(
                msg=parsed,
                dedup=dedup,
                codex_runner=codex_runner,
                feishu_sender=sender,
                send_ack=args.ack,
                dry_run=args.dry_run,
            )
            if handled and args.once:
                return 0

    return 0


def run_bot_ws_loop(args: argparse.Namespace, stop_flag: threading.Event) -> int:
    dedup = MessageDeduplicator()
    active_proc: list[Optional[subprocess.Popen[str]]] = [None]

    codex_runner = lambda prompt: run_codex_exec(
        prompt=prompt,
        workdir=args.workdir,
        sandbox=args.sandbox,
        model=args.model,
        timeout_sec=args.timeout,
    )
    sender = lambda chat_id, text: send_feishu_text(chat_id, text, identity="bot")

    backoff_sec = 2
    handled_count = 0

    while not stop_flag.is_set():
        cmd = ["lark-cli", "event", "consume", "im.message.receive_v1", "--as", "bot"]
        if args.max_events > 0:
            cmd.extend(["--max-events", str(args.max_events)])

        print(
            f"[bridge] Starting Feishu Bot WebSocket listener (allow={args.allow_user}, "
            f"sandbox={args.sandbox}, workdir={args.workdir})",
            flush=True,
        )
        proc = subprocess.Popen(
            cmd,
            env=_child_env(),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            bufsize=1,
        )
        active_proc[0] = proc

        def _drain_stderr(stream) -> None:
            for err_line in stream:
                line_s = err_line.rstrip()
                if line_s:
                    print(f"[lark-event] {line_s}", file=sys.stderr, flush=True)

        stderr_thread = threading.Thread(target=_drain_stderr, args=(proc.stderr,), daemon=True)
        stderr_thread.start()

        assert proc.stdout is not None
        for line in proc.stdout:
            if stop_flag.is_set():
                break
            msg = parse_feishu_event(
                line,
                allowed_user_id=args.allow_user,
                require_group_prefix=not args.no_group_prefix,
            )
            if msg is None:
                continue
            if handle_incoming_message(
                msg=msg,
                dedup=dedup,
                codex_runner=codex_runner,
                feishu_sender=sender,
                send_ack=args.ack,
                dry_run=args.dry_run,
            ):
                handled_count += 1
                backoff_sec = 2
                if args.once:
                    stop_flag.set()
                    proc.terminate()
                    break

        if proc.stdin:
            try:
                proc.stdin.close()
            except OSError:
                pass
        try:
            rc = proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.terminate()
            rc = proc.wait(timeout=5)
        active_proc[0] = None

        if stop_flag.is_set() or (args.max_events > 0 and handled_count >= args.max_events):
            break

        print(f"[bridge] Event stream exited (rc={rc}); reconnecting in {backoff_sec}s...", flush=True)
        stop_flag.wait(backoff_sec)
        backoff_sec = min(backoff_sec * 2, 30)

    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Bridge Feishu 「工牌闪念」 webhook / bot messages to local Codex CLI."
    )
    parser.add_argument(
        "--mode",
        default="group-poll",
        choices=["group-poll", "bot-ws"],
        help="group-poll: watch 「工牌闪念」 group webhook messages (default); bot-ws: Feishu bot WebSocket DM",
    )
    parser.add_argument(
        "--chat-id",
        default=DEFAULT_FLASH_CHAT_ID,
        help=f"Group chat_id to poll in group-poll mode (default: {DEFAULT_FLASH_CHAT_ID})",
    )
    parser.add_argument(
        "--poll-interval",
        type=float,
        default=DEFAULT_POLL_INTERVAL_SEC,
        help=f"Poll interval in seconds for group-poll mode (default: {DEFAULT_POLL_INTERVAL_SEC})",
    )
    parser.add_argument(
        "--allow-user",
        default=DEFAULT_ALLOW_USER,
        help=f"Authorized Feishu user open_id (default: {DEFAULT_ALLOW_USER})",
    )
    parser.add_argument(
        "--workdir",
        default=os.getcwd(),
        help="Working directory for `codex exec` (default: current directory)",
    )
    parser.add_argument(
        "--sandbox",
        default=DEFAULT_SANDBOX,
        choices=["bypass", "read-only", "workspace-write"],
        help=f"Codex sandbox mode (default: {DEFAULT_SANDBOX}, uses --dangerously-bypass-approvals-and-sandbox)",
    )
    parser.add_argument(
        "--model",
        default=None,
        help="Optional Codex model override",
    )
    parser.add_argument(
        "--timeout",
        type=int,
        default=DEFAULT_TIMEOUT_SEC,
        help=f"Codex execution timeout in seconds (default: {DEFAULT_TIMEOUT_SEC})",
    )
    parser.add_argument(
        "--reply-mode",
        default="webhook",
        choices=["webhook", "bot-dm"],
        help="How to deliver Codex results in group-poll mode: webhook (default, posts back to group webhook) or bot-dm (DMs user via lark-cli bot)",
    )
    parser.add_argument(
        "--webhook-url",
        default="",
        help="Feishu Custom Bot Webhook URL (auto-loaded from FEISHU_GROUP_WEBHOOK or android-companion/local.properties)",
    )
    parser.add_argument(
        "--paipai-user-id",
        default=DEFAULT_PAIPAI_USER_ID,
        help=f"User open_id under the 派派 app for P2P reply mirror to Android/device (default: {DEFAULT_PAIPAI_USER_ID})",
    )
    parser.add_argument(
        "--ack",
        action="store_true",
        help="Send an immediate 'Codex thinking...' acknowledgement before the final answer (off by default)",
    )
    parser.add_argument(
        "--no-group-prefix",
        action="store_true",
        help="In bot-ws group chats, process all messages without requiring #codex prefix",
    )
    parser.add_argument(
        "--once",
        action="store_true",
        help="Process a single matching message and exit",
    )
    parser.add_argument(
        "--check-ready",
        action="store_true",
        help="Seed existing group messages and exit 0 immediately (connectivity self-test)",
    )
    parser.add_argument(
        "--max-events",
        type=int,
        default=0,
        help="Optional max events passed to lark-cli event consume in bot-ws mode (0 = unlimited)",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Run Codex locally but print the reply instead of sending to Feishu",
    )
    return parser


def main() -> int:
    parser = build_arg_parser()
    args = parser.parse_args()
    stop_flag = threading.Event()

    def _on_signal(signum: int, _frame: object) -> None:
        print(f"\n[bridge] Caught signal {signum}, shutting down gracefully...", flush=True)
        stop_flag.set()

    signal.signal(signal.SIGINT, _on_signal)
    signal.signal(signal.SIGTERM, _on_signal)

    if args.mode == "bot-ws":
        return run_bot_ws_loop(args, stop_flag)
    return run_group_poll_loop(args, stop_flag)


if __name__ == "__main__":
    raise SystemExit(main())
