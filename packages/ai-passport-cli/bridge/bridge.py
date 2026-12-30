"""AI Passport task bridge. The installed CLI and repository use this same entry point."""
from __future__ import annotations

import argparse
from collections import deque
from dataclasses import dataclass, field
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import tempfile
import threading
import time

from bridge_config import WEBHOOK, child_env, configure
import feishu_transport as transport
from task_protocol import Envelope, REPLY_PREFIX as BRIDGE_REPLY_PREFIX, claim_task, decode, encode
from workflows import run_declared_workflow

MAX_SEEN_IDS = 1024
MAX_REPLY_CHARS = 3500


@dataclass(frozen=True)
class IncomingMessage:
    message_id: str
    chat_id: str
    chat_type: str
    sender_id: str
    sender_type: str
    message_type: str
    prompt: str = field(repr=False)
    request: Envelope | None = None
    kind: str = "task"
    voice: bool = True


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


def _text(content) -> str:
    if isinstance(content, str):
        if len(content) > 32768:
            return ""
        if not content.lstrip().startswith("{"):
            return content
        try:
            content = json.loads(content)
        except (ValueError, RecursionError):
            return ""
    text = content.get("text") if isinstance(content, dict) else None
    return text if isinstance(text, str) else ""


def extract_prompt_text(raw_content, require_prefix: bool = False) -> str | None:
    text = re.sub(r"^(?:@_user_\d+\s+)+", "", _text(raw_content).strip())
    match = re.fullmatch(r"#codex\s+(.+)", text, re.IGNORECASE | re.DOTALL)
    if match:
        text = match[1].strip()
    elif require_prefix:
        return None
    if not text or "\0" in text or text.startswith(BRIDGE_REPLY_PREFIX):
        return None
    try:
        return text if len(text.encode("utf-8")) <= 4096 else None
    except UnicodeError:
        return None


def _ids_valid(*values) -> bool:
    return all(isinstance(v, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,256}", v) for v in values)


def parse_feishu_event(line: str, allowed_user_id: str, *, chat_id: str = "") -> IncomingMessage | None:
    """Optional bot stream. Only an explicitly trusted user can send manual requests."""
    try:
        event = json.loads(line)
    except (ValueError, RecursionError):
        return None
    if not isinstance(event, dict) or event.get("type") != "im.message.receive_v1":
        return None
    if (not allowed_user_id or event.get("sender_id") != allowed_user_id
            or event.get("sender_type") != "user" or event.get("message_type") != "text"
            or not _ids_valid(event.get("message_id"), event.get("chat_id"))):
        return None
    kind = event.get("chat_type")
    if kind != "p2p" and not (kind == "group" and chat_id and event["chat_id"] == chat_id):
        return None
    prompt = extract_prompt_text(event.get("content"), require_prefix=kind == "group")
    if prompt:
        return IncomingMessage(event["message_id"], event["chat_id"], kind, allowed_user_id,
                               "user", "text", prompt)
    return None


def parse_group_list_message(item: dict, allowed_user_id: str = "", *, chat_id: str,
                             pairing_key: str = "") -> IncomingMessage | None:
    if (not isinstance(item, dict) or not chat_id or item.get("chat_id") != chat_id
            or item.get("msg_type") != "text" or item.get("deleted") or item.get("updated")):
        return None
    sender = item.get("sender")
    if not isinstance(sender, dict) or not _ids_valid(item.get("message_id"), sender.get("id")):
        return None
    source = sender.get("sender_type")
    request = None
    kind = "manual"
    voice = True
    raw_text = _text(item.get("content")).strip()
    if not raw_text or raw_text.startswith(BRIDGE_REPLY_PREFIX):
        return None
    if source == "app":
        if raw_text.startswith("⚡ WORKFLOW:"):
            wf = raw_text[len("⚡ WORKFLOW:"):].strip().lower()
            if not wf:
                return None
            kind = "workflow"
            prompt = wf
        elif raw_text.startswith("🎙️ 工牌闪念"):
            rest = raw_text[len("🎙️ 工牌闪念"):].strip()
            if not rest:
                return None
            kind = "task"
            prompt = rest
        elif pairing_key:
            request = decode(raw_text, pairing_key)
            if not request:
                return None
            kind = request.kind
            voice = request.voice
            prompt = request.body
        else:
            return None
    elif source == "user" and allowed_user_id and sender["id"] == allowed_user_id:
        if raw_text.startswith("⚡ WORKFLOW:"):
            wf = raw_text[len("⚡ WORKFLOW:"):].strip().lower()
            if not wf:
                return None
            kind = "workflow"
            prompt = wf
        else:
            prompt = extract_prompt_text(item.get("content"), require_prefix=True)
            if not prompt:
                return None
            kind = "manual"
    else:
        return None
    return IncomingMessage(item["message_id"], chat_id, "group", sender["id"], source,
                           "text", prompt, request, kind=kind, voice=voice)


def _clean_reply(reply: str, limit: int = MAX_REPLY_CHARS) -> str:
    # Only the transport may append an uploaded attachment key. Keep the display
    # line at the end even when a long Codex response needs to be clipped.
    reply = reply.replace("\0", "").replace(BRIDGE_REPLY_PREFIX, "")
    lines, device = [], ""
    for line in reply.splitlines():
        if re.match(r"^\s*AUDIO_KEY\s*[:：]", line, re.I):
            continue
        if re.match(r"^\s*DEVICE\s*[:：]", line, re.I):
            device = "\n" + line.strip()[:80]
        else:
            lines.append(line)
    body = "\n".join(lines).strip() or "已处理。"
    if len(body) + len(device) > limit:
        suffix = "\n…（输出过长已截断）"
        body = body[:max(0, limit - len(device) - len(suffix))].rstrip() + suffix
    return (body + device)[:limit]


def _redact(text: str, args) -> str:
    # Avoid echoing an accidental credential from a diagnostic or model answer.
    text = WEBHOOK.sub("[redacted]", text)
    for value in (args.pairing_key, args.app_secret, args.webhook_url):
        if value:
            text = text.replace(value, "[redacted]")
    return text


def format_feishu_reply(reply_text: str, max_chars: int = MAX_REPLY_CHARS) -> str:
    prefix = BRIDGE_REPLY_PREFIX + "\n"
    return (prefix + _clean_reply(reply_text, max_chars - len(prefix)))[:max_chars]


def build_codex_prompt(user_prompt: str) -> str:
    return (
        "这是一条由 AI Passport 转发的任务。回复将发到飞书群，全群可见。"
        "请简洁回答，不要披露凭据、配置文件内容、隐私信息或原始日志。"
        "最后另起一行 DEVICE: 加不超过 48 个英文字符的工牌摘要。\n\n"
        + user_prompt
    )


def run_codex_exec(prompt: str, workdir: str, sandbox: str = "bypass",
                   model: str | None = None, timeout_sec: int = 180) -> tuple[bool, str]:
    if sandbox not in ("read-only", "workspace-write", "bypass"):
        return False, "Invalid Codex sandbox"
    try:
        with tempfile.TemporaryDirectory(prefix="passport-reply-") as tmp:
            output = Path(tmp) / "reply.txt"
            cmd = ["codex", "exec"]
            if sandbox == "bypass":
                cmd.append("--dangerously-bypass-approvals-and-sandbox")
            else:
                cmd += ["--sandbox", sandbox]
            cmd += ["--ephemeral", "--skip-git-repo-check", "-C", workdir, "-o", str(output)]
            if model:
                cmd += ["-m", model]
            # Keep the remote prompt off the command line. Never publish CLI diagnostics.
            proc = subprocess.run(cmd + ["-"], input=build_codex_prompt(prompt).encode("utf-8"),
                                  env=child_env(), cwd=workdir, stdout=subprocess.DEVNULL,
                                  stderr=subprocess.DEVNULL, timeout=timeout_sec)
            if proc.returncode == 0 and output.is_file() and not output.is_symlink():
                with output.open(encoding="utf-8", errors="replace") as stream:
                    result = stream.read(65536).strip()
                if result:
                    return True, result
    except subprocess.TimeoutExpired:
        return False, "Codex 执行超时。"
    except OSError:
        pass
    return False, "Codex 执行失败，请在电脑上检查登录和工作目录。"


def handle_incoming_message(msg: IncomingMessage, dedup: MessageDeduplicator,
                            codex_runner, feishu_sender, *, args) -> bool:
    if dedup.seen_or_add(msg.message_id):
        return False
    request = msg.request
    kind = request.kind if request else msg.kind
    if args.dry_run:
        print(f"[bridge] dry-run matched {kind}, no action taken", flush=True)
        return True
    if request:
        if not -60 <= int(time.time()) - request.timestamp <= 300:
            return False
        if not claim_task(args.db_path, request.task_id):
            print("[bridge] Skipped duplicate task or unavailable claim database", file=sys.stderr)
            return False

    try:
        if kind == "workflow":
            ok, result = run_declared_workflow(msg.prompt, codex_runner, workdir=args.workdir,
                                               remote_allow=args.workflows)
            if msg.prompt not in args.workflows:
                ok, result = False, "电脑未授权此工作流，请检查 bridge.workflows。\nDEVICE: Workflow blocked"
            elif not ok:
                result = "工作流未获允许或执行失败，请在电脑上检查工作流配置和权限。\nDEVICE: Workflow failed"
        else:
            ok, result = codex_runner(msg.prompt)
            if not ok:
                result = "本机 Codex 执行失败或超时，请检查登录和工作目录。\nDEVICE: Codex failed"
        result = _clean_reply(_redact(result, args))
    except Exception:
        ok, result = False, "本机处理失败，请检查桥接服务。\nDEVICE: Task failed"

    try:
        if request or msg.sender_type == "app":
            sent = transport.deliver(args, request, ok, result, want_voice_override=msg.voice)
        else:
            sent = feishu_sender(msg.chat_id, format_feishu_reply(result))
    except Exception:
        sent = False
    print(f"[bridge] {kind} execution={'ok' if ok else 'error'} delivery={'ok' if sent else 'error'}",
          flush=True)
    return True


def _dispatch(args, msg: IncomingMessage, dedup: MessageDeduplicator) -> bool:
    def runner(prompt):
        return run_codex_exec(prompt, args.workdir, args.sandbox, args.model, args.timeout)

    def send(chat_id, text):
        if args.mode == "bot-ws":
            return transport.send_feishu_text(chat_id, text)
        if args.reply_mode == "bot-dm":
            return transport.send_feishu_text(args.allow_user, text, direct=True)
        return transport.send_feishu_webhook(args.webhook_url, text)

    return handle_incoming_message(msg, dedup, runner, send, args=args)


def run_group_poll_loop(args, stop: threading.Event) -> int:
    dedup = MessageDeduplicator()
    cursor = None
    delay = args.poll_interval
    handled = 0
    while not stop.is_set():
        before_read = time.time()
        # Advance only after a successful read. Overlap for delayed indexing,
        # and include the time spent inside the previous Codex job.
        start = before_read - 5 if cursor is None else max(before_read - 300, cursor - 5)
        try:
            batch = transport.fetch_group_messages(args.chat_id, since=start)
        except transport.PollError as err:
            print(f"[bridge] {err}", file=sys.stderr)
            if args.check_ready:
                return 1
            stop.wait(delay)
            delay = min(delay * 2, max(60, args.poll_interval))
            continue
        delay = args.poll_interval
        if cursor is None:
            for item in batch:
                mid = item.get("message_id")
                if isinstance(mid, str):
                    dedup.mark_seen(mid)
            print("[bridge] Group read OK, existing messages skipped", flush=True)
            if args.check_ready:
                return 0
        else:
            for item in reversed(batch):
                if stop.is_set():
                    break
                msg = parse_group_list_message(item, args.allow_user, chat_id=args.chat_id,
                                               pairing_key=args.pairing_key)
                if msg and _dispatch(args, msg, dedup):
                    handled += 1
                    if args.once or 0 < args.max_events <= handled:
                        return 0
        cursor = before_read
        stop.wait(delay)
    return 0


def run_bot_ws_loop(args, stop: threading.Event) -> int:
    dedup = MessageDeduplicator()
    cmd = ["lark-cli", "event", "consume", "im.message.receive_v1", "--as", "bot"]
    delay = 2
    handled = 0
    while not stop.is_set():
        with subprocess.Popen(cmd, env=child_env(), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, text=True, errors="replace") as proc:
            def watch_stop():
                while proc.poll() is None:
                    if stop.wait(1):
                        proc.terminate()
                        break

            watcher = threading.Thread(target=watch_stop, daemon=True)
            watcher.start()
            try:
                for line in proc.stdout:
                    if stop.is_set():
                        break
                    msg = parse_feishu_event(line, args.allow_user, chat_id=args.chat_id)
                    if msg and _dispatch(args, msg, dedup):
                        delay = 2
                        handled += 1
                        if args.once or 0 < args.max_events <= handled:
                            return 0
            finally:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                watcher.join(timeout=2)
        print("[bridge] Bot stream disconnected, reconnecting", file=sys.stderr)
        stop.wait(delay)
        delay = min(delay * 2, 30)
    return 0


def self_test(args) -> int:
    """Offline exercise of the real parser, task claim, dispatch and signed response."""
    from unittest.mock import patch

    key = secrets.token_hex(32)
    task = Envelope("task", secrets.token_hex(16), int(time.time()), False, "offline")
    item = {"chat_id": "oc_demo", "msg_type": "text", "message_id": "om_demo",
            "sender": {"id": "cli_example", "sender_type": "app"}, "content": encode(task, key)}
    msg = parse_group_list_message(item, chat_id="oc_demo", pairing_key=key)
    if not msg or parse_group_list_message(item, chat_id="oc_other", pairing_key=key):
        return 1
    args.pairing_key, args.app_id, args.app_secret = key, "", ""
    args.mirror_id, args.reply_mode = "", "webhook"
    args.dry_run = False
    with tempfile.TemporaryDirectory() as tmp, \
            patch.object(transport, "send_feishu_webhook", return_value=True) as send, \
            patch.object(sys.modules[__name__], "run_codex_exec", return_value=(True, "offline-ok")) as run:
        args.db_path = Path(tmp) / "tasks.sqlite3"
        if not _dispatch(args, msg, MessageDeduplicator()):
            return 1
        if _dispatch(args, msg, MessageDeduplicator()) or run.call_count != 1 or send.call_count != 1:
            return 1
        result = decode(send.call_args.args[1], key, reply=True)
        if not result or result.kind != "ok" or result.task_id != task.task_id or result.body != "offline-ok":
            return 1
    print("[bridge] Offline self-test passed (signed request, single execution, signed reply)")
    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Forward verified Feishu tasks to local Codex.")
    parser.add_argument("--mode", choices=["group-poll", "bot-ws"], default="group-poll")
    parser.add_argument("--workdir", default=os.environ.get("AI_PASSPORT_WORKDIR") or os.getcwd())
    parser.add_argument("--chat-id", default="")
    parser.add_argument("--allow-user", default="", help="Optional user open_id for manual #codex requests")
    parser.add_argument("--paipai-user-id", default="", help="Optional P2P result mirror open_id")
    parser.add_argument("--webhook-url", default="", help="Prefer private config instead of command-line secrets")
    parser.add_argument("--reply-mode", choices=["webhook", "bot-dm"], default="webhook")
    parser.add_argument("--poll-interval", type=float, default=3)
    parser.add_argument("--timeout", type=int, default=180)
    parser.add_argument("--sandbox", choices=["read-only", "workspace-write", "bypass"], default="bypass")
    parser.add_argument("--model")
    parser.add_argument("--once", action="store_true", help="Exit after the next matching task")
    parser.add_argument("--max-events", type=int, default=0)
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--dry-run", action="store_true", help="Observe without executing or replying")
    action.add_argument("--doctor", action="store_true", help="Check local configuration only")
    action.add_argument("--self-test", action="store_true", help="Simulate a task offline")
    action.add_argument("--check-ready", action="store_true", help="Check group read access only")
    return parser


def main() -> int:
    args = build_arg_parser().parse_args()
    if args.self_test:
        return self_test(args)
    try:
        problems = configure(args)
    except (OSError, ValueError):
        print("[bridge] Cannot read configuration or duplicate properties found", file=sys.stderr)
        return 2
    if problems:
        print("[bridge] Check " + ", ".join(problems), file=sys.stderr)
        return 2
    if args.doctor:
        print("[bridge] Local configuration and commands OK. Use run --check-ready for group access.")
        return 0
    stop = threading.Event()
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, lambda *_: stop.set())
    if args.mode == "group-poll":
        return run_group_poll_loop(args, stop)
    return run_bot_ws_loop(args, stop)


if __name__ == "__main__":
    raise SystemExit(main())
