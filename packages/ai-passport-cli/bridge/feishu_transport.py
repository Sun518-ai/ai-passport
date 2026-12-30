"""Feishu group polling and result delivery. Never print message or credential contents."""

from __future__ import annotations

import json
import re
import subprocess
import sys
import time
import urllib.request
import uuid
from datetime import datetime, timezone

from bridge_config import WEBHOOK, child_env
from task_protocol import Envelope, encode
from tts_adpcm import synthesize_tts_adpcm


class PollError(Exception):
    """A failed read is different from an empty group."""


def fetch_group_messages(chat_id: str, page_size: int = 50, *, since: float | None = None) -> list[dict]:
    cmd = ["lark-cli", "im", "+chat-messages-list", "--chat-id", chat_id, "--as", "user",
           "--format", "json", "--no-reactions", "--order", "desc", "--page-size", str(page_size)]
    if since is not None:
        start = datetime.fromtimestamp(int(since), timezone.utc).isoformat()
        cmd += ["--start", start, "--page-all", "--page-limit", "5"]
    try:
        proc = subprocess.run(cmd, env=child_env(), capture_output=True, text=True, timeout=25, check=True)
        result = json.loads(proc.stdout)
        data = result.get("data") if isinstance(result, dict) else None
        if not isinstance(data, dict):
            raise PollError("Invalid response from lark-cli")
        items = data.get("messages")
        if items is None:
            items = []
        if (result.get("ok", True) is not True or not isinstance(items, list)
                or any(not isinstance(item, dict) for item in items)):
            raise PollError("Invalid response from lark-cli")
        if since is not None and data.get("has_more"):
            raise PollError("Group too busy, use a dedicated task group")
        return items
    except subprocess.CalledProcessError as exc:
        raw = (exc.stdout or exc.stderr or "").strip()
        detail = f"exit={exc.returncode}"
        try:
            err_json = json.loads(raw)
            err_msg = err_json.get("error", {}).get("message") or err_json.get("message")
            if err_msg:
                detail = str(err_msg)[:180]
        except ValueError:
            lines = [ln.strip() for ln in raw.splitlines() if ln.strip()]
            if lines:
                detail = lines[-1][:180]
        raise PollError(f"Cannot read task group ({detail}).") from exc
    except (OSError, subprocess.SubprocessError, ValueError, TypeError, KeyError, RecursionError) as exc:
        raise PollError(f"Cannot read task group ({type(exc).__name__}).") from exc


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def _opener():
    return urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect())


def _open_with_fallback(req: urllib.request.Request, timeout: int):
    try:
        return _opener().open(req, timeout=timeout)
    except OSError:
        return urllib.request.build_opener(_NoRedirect()).open(req, timeout=timeout)


def _post(url: str, payload: dict, token: str = "") -> bool:
    headers = {"Content-Type": "application/json; charset=utf-8"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=json.dumps(payload, ensure_ascii=False).encode(), headers=headers)
    try:
        with _open_with_fallback(req, timeout=15) as response:
            result = json.loads(response.read())
            if not isinstance(result, dict):
                return False
            code = result.get("code", result.get("StatusCode"))
            return 200 <= response.status < 300 and type(code) is int and code == 0
    except (OSError, ValueError):
        return False


def send_feishu_webhook(webhook_url: str, text: str) -> bool:
    if not WEBHOOK.fullmatch(webhook_url):
        return False
    return _post(webhook_url, {"msg_type": "text", "content": {"text": text}})


def _fetch_paipai_tenant_token(app_id: str, app_secret: str, api_base: str) -> str:
    token_req = urllib.request.Request(
        f"{api_base}/open-apis/auth/v3/tenant_access_token/internal",
        data=json.dumps({"app_id": app_id, "app_secret": app_secret}).encode("utf-8"),
        headers={"Content-Type": "application/json; charset=utf-8"},
        method="POST",
    )
    with _open_with_fallback(token_req, timeout=15) as resp:
        tok_data = json.loads(resp.read().decode("utf-8", errors="replace"))
    return str(tok_data.get("tenant_access_token") or "").strip()


def upload_paipai_audio_file(tenant_token: str, adpcm_bytes: bytes, api_base: str) -> str:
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
    req = urllib.request.Request(
        f"{api_base}/open-apis/im/v1/files",
        data=body,
        headers={
            "Authorization": f"Bearer {tenant_token}",
            "Content-Type": f"multipart/form-data; boundary={boundary}",
        },
        method="POST",
    )
    with _open_with_fallback(req, timeout=30) as resp:
        data = json.loads(resp.read().decode("utf-8", errors="replace"))
    if data.get("code", -1) != 0:
        return ""
    return str(data.get("data", {}).get("file_key") or "").strip()


def send_feishu_text(target: str, text: str, *, direct: bool = False) -> bool:
    cmd = ["lark-cli", "im", "+messages-send", "--user-id" if direct else "--chat-id",
           target, "--text", "-", "--as", "bot", "--format", "json"]
    try:
        proc = subprocess.run(cmd, input=text, env=child_env(), capture_output=True,
                              text=True, timeout=30, check=True)
        result = json.loads(proc.stdout)
        return isinstance(result, dict) and result.get("ok") is True
    except (OSError, ValueError, subprocess.SubprocessError):
        return False


def deliver(args, request: Envelope | None, ok: bool, body: str, *, want_voice_override: bool = True) -> bool:
    """Send clean human-readable reply (no AP1 header noise) with optional TTS audio key."""
    key = ""
    token = ""
    want_voice = (request.voice if request is not None else want_voice_override) and ok and args.reply_mode == "webhook"
    if args.app_id and args.app_secret and (args.mirror_id or want_voice):
        try:
            token = _fetch_paipai_tenant_token(args.app_id, args.app_secret, args.api_base)
            if token and want_voice:
                audio = synthesize_tts_adpcm(body)
                if audio:
                    uploaded = upload_paipai_audio_file(token, audio, args.api_base)
                    if re.fullmatch(r"[A-Za-z0-9_-]{1,256}", uploaded):
                        key = uploaded
        except Exception:
            print("[bridge] Optional voice or mirror service unavailable", file=sys.stderr)

    stamp = int(time.time())

    def wire(audio_key: str) -> str:
        message = body + (f"\nAUDIO_KEY: {audio_key}" if audio_key else "")
        if request is not None and args.pairing_key:
            return encode(Envelope("ok" if ok else "error", request.task_id, stamp,
                                   bool(audio_key), message), args.pairing_key)
        return f"🤖 [Codex]\n{message}"

    if args.reply_mode == "bot-dm":
        return send_feishu_text(args.allow_user, wire(""), direct=True)
    # Keep private attachment references out of the group when using the P2P channel.
    sent = send_feishu_webhook(args.webhook_url, wire("" if args.mirror_id else key))
    if args.mirror_id:
        mirrored = bool(token) and _post(
            args.api_base + "/open-apis/im/v1/messages?receive_id_type=open_id",
            {"receive_id": args.mirror_id, "msg_type": "text",
             "content": json.dumps({"text": wire(key)}, ensure_ascii=False)}, token)
        if not mirrored:
            print("[bridge] Optional P2P delivery failed", file=sys.stderr)
        return sent or mirrored
    return sent
