#!/usr/bin/env python3
"""Local HTTP server for AI Passport Studio (zero third-party dependencies).

Provides:
- Interactive FoloToy AI Passport hardware simulator UI (`index.html` + official shell PNGs)
- Declarative 9-slot keymap storage (`keymap.local.json`, gitignored) + Web Bluetooth push
- Live declarative workflow editor (`workflows.json` + `workflows.local.json`)
- One-click live workflow execution & audio preview directly on the simulator screen
"""

from __future__ import annotations

import argparse
import base64
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import mimetypes
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.parse
import webbrowser
from typing import Any

STUDIO_DIR = os.path.dirname(os.path.abspath(__file__))
PKG_ROOT = os.path.abspath(os.path.join(STUDIO_DIR, ".."))
REPO_ROOT = os.getcwd()
BRIDGE_DIR = os.path.join(PKG_ROOT, "bridge")
if BRIDGE_DIR not in sys.path:
    sys.path.insert(0, BRIDGE_DIR)

import bridge  # noqa: E402
from bridge_config import passport_home  # noqa: E402
import tts_adpcm  # noqa: E402
import workflows  # noqa: E402

USER_HOME_DIR = os.environ.get("AI_PASSPORT_HOME") or os.path.join(os.path.expanduser("~"), ".ai-passport")
os.makedirs(USER_HOME_DIR, exist_ok=True)
AI_PASSPORT_CLI = os.path.join(PKG_ROOT, "bin", "ai-passport")
DAEMON_LOG_PATH = str(passport_home() / "bridge.log")
KEYMAP_LOCAL_PATH = os.path.join(USER_HOME_DIR, "keymap.local.json")
WORKFLOW_NAME_RE = re.compile(r"^[a-z0-9_-]{1,31}$")
DEVICE_LINE_RE = re.compile(r"(?im)^\s*DEVICE\s*[:：]\s*(.+)$")

DEFAULT_KEYMAP: dict[str, dict[str, str]] = {
    "up_click": {"kind": "local", "param": "muyu", "label": "MUYU"},
    "up_double": {"kind": "workflow", "param": "book_room", "label": "BOOKING ROOM"},
    "up_long": {"kind": "local", "param": "unpair", "label": "UNPAIR"},
    "down_click": {"kind": "local", "param": "toggle_info", "label": "INFO"},
    "down_double": {"kind": "workflow", "param": "today_agenda", "label": "AGENDA"},
    "down_long": {"kind": "voice", "param": "task", "label": "VOICE TASK"},
    "ok_click": {"kind": "local", "param": "home", "label": "HOME"},
    "ok_double": {"kind": "workflow", "param": "my_tasks", "label": "MY TASKS"},
    "ok_long": {"kind": "voice", "param": "meeting", "label": "MEETING REC"},
}


def load_keymap() -> dict[str, dict[str, str]]:
    result = {k: dict(v) for k, v in DEFAULT_KEYMAP.items()}
    if not os.path.isfile(KEYMAP_LOCAL_PATH):
        return result
    try:
        with open(KEYMAP_LOCAL_PATH, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            for slot in DEFAULT_KEYMAP:
                item = data.get(slot)
                if isinstance(item, dict) and item.get("kind") in ("none", "local", "voice", "workflow"):
                    result[slot] = {
                        "kind": str(item.get("kind", "none")),
                        "param": str(item.get("param", ""))[:31],
                        "label": str(item.get("label", ""))[:23],
                    }
    except (OSError, json.JSONDecodeError):
        pass
    return result


def save_keymap(keymap: dict[str, Any]) -> dict[str, dict[str, str]]:
    merged = load_keymap()
    for slot in DEFAULT_KEYMAP:
        item = keymap.get(slot)
        if isinstance(item, dict) and item.get("kind") in ("none", "local", "voice", "workflow"):
            merged[slot] = {
                "kind": str(item.get("kind", "none")),
                "param": str(item.get("param", ""))[:31],
                "label": str(item.get("label", ""))[:23],
            }
    with open(KEYMAP_LOCAL_PATH, "w", encoding="utf-8") as f:
        json.dump(merged, f, ensure_ascii=False, indent=2)
    return merged


def load_workflows_with_source() -> dict[str, dict[str, Any]]:
    base_reg = workflows.load_workflow_registry(
        base_path=workflows.DEFAULT_WORKFLOWS_PATH, local_path=""
    )
    local_reg = workflows.load_workflow_registry(
        base_path="", local_path=workflows.LOCAL_WORKFLOWS_PATH
    )
    out: dict[str, dict[str, Any]] = {}
    for k, v in base_reg.items():
        entry = dict(v)
        entry["source"] = "default"
        out[k] = entry
    for k, v in local_reg.items():
        entry = dict(v)
        entry["source"] = "local"
        out[k] = entry
    return out


def save_local_workflow(name: str, spec: dict[str, Any]) -> None:
    existing: dict[str, Any] = {}
    if os.path.isfile(workflows.LOCAL_WORKFLOWS_PATH):
        try:
            with open(workflows.LOCAL_WORKFLOWS_PATH, "r", encoding="utf-8") as f:
                data = json.load(f)
            if isinstance(data, dict):
                wfs = data.get("workflows", data)
                if isinstance(wfs, dict):
                    existing = dict(wfs)
        except (OSError, json.JSONDecodeError):
            existing = {}
    existing[name] = spec
    with open(workflows.LOCAL_WORKFLOWS_PATH, "w", encoding="utf-8") as f:
        json.dump({"workflows": existing}, f, ensure_ascii=False, indent=2)


def delete_local_workflow(name: str) -> bool:
    if not os.path.isfile(workflows.LOCAL_WORKFLOWS_PATH):
        return False
    try:
        with open(workflows.LOCAL_WORKFLOWS_PATH, "r", encoding="utf-8") as f:
            data = json.load(f)
        wfs = data.get("workflows", data) if isinstance(data, dict) else {}
        if not isinstance(wfs, dict) or name not in wfs:
            return False
        del wfs[name]
        with open(workflows.LOCAL_WORKFLOWS_PATH, "w", encoding="utf-8") as f:
            json.dump({"workflows": wfs}, f, ensure_ascii=False, indent=2)
        return True
    except (OSError, json.JSONDecodeError):
        return False


def check_daemon_status() -> dict[str, Any]:
    uid = os.getuid()
    proc = subprocess.run(
        ["launchctl", "print", f"gui/{uid}/com.folotoy.ai-passport-bridge"],
        capture_output=True,
        text=True,
        timeout=5,
        check=False,
    )
    if proc.returncode != 0:
        return {"running": False, "pid": None}
    pid_match = re.search(r"pid = (\d+)", proc.stdout)
    return {"running": True, "pid": int(pid_match.group(1)) if pid_match else None}


def read_daemon_logs(lines: int = 40) -> str:
    if not os.path.isfile(DAEMON_LOG_PATH):
        return "(暂无日志)"
    try:
        with open(DAEMON_LOG_PATH, "r", encoding="utf-8", errors="replace") as f:
            all_lines = f.readlines()
        return "".join(all_lines[-max(1, min(lines, 200)) :]).strip() or "(日志为空)"
    except OSError as exc:
        return f"(读取日志失败: {exc})"


def run_daemon_action(action: str) -> dict[str, Any]:
    if action not in ("start", "stop", "restart"):
        return {"ok": False, "error": f"unsupported action: {action}", "daemon": check_daemon_status()}
    proc = subprocess.run(
        [AI_PASSPORT_CLI, action] + (["--no-studio"] if action == "start" else []),
        capture_output=True,
        text=True,
        timeout=20,
        check=False,
    )
    out = ((proc.stdout or "") + "\n" + (proc.stderr or "")).strip()
    return {
        "ok": proc.returncode == 0,
        "output": out[-500:],
        "daemon": check_daemon_status(),
        "logs": read_daemon_logs(40),
    }


def synthesize_preview_wav_b64(text: str) -> str:
    spoken = tts_adpcm.clean_text_for_tts(text, max_chars=180)
    if not spoken:
        return ""
    try:
        with tempfile.TemporaryDirectory(prefix="studio_tts_") as tmpdir:
            wav_path = tts_adpcm._synthesize_with_edge_tts(spoken, tmpdir)
            if wav_path is None:
                wav_path = tts_adpcm._synthesize_with_macos_say(spoken, tmpdir)
            if wav_path is None or not os.path.isfile(wav_path):
                return ""
            with open(wav_path, "rb") as f:
                return base64.b64encode(f.read()).decode("ascii")
    except Exception:
        return ""


def extract_device_summary(text: str, fallback: str) -> str:
    m = DEVICE_LINE_RE.search(text or "")
    if m:
        return m.group(1).strip()[:56]
    return fallback[:56]


class StudioHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args: Any) -> None:
        return

    def _send_json(self, payload: Any, status: int = HTTPStatus.OK) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def _read_json_body(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length") or "0")
        if length <= 0 or length > 262144:
            return {}
        raw = self.rfile.read(length)
        try:
            parsed = json.loads(raw.decode("utf-8"))
            return parsed if isinstance(parsed, dict) else {}
        except json.JSONDecodeError:
            return {}

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path

        if path == "/api/state":
            self._send_json(
                {
                    "ok": True,
                    "keymap": load_keymap(),
                    "defaults": DEFAULT_KEYMAP,
                    "workflows": load_workflows_with_source(),
                    "daemon": check_daemon_status(),
                }
            )
            return

        if path == "/api/daemon/logs":
            qs = urllib.parse.parse_qs(parsed.query)
            lines = int((qs.get("lines") or ["50"])[0])
            self._send_json(
                {
                    "ok": True,
                    "daemon": check_daemon_status(),
                    "logs": read_daemon_logs(lines),
                }
            )
            return

        if path == "/" or path == "/index.html":
            self._serve_file(os.path.join(STUDIO_DIR, "index.html"))
            return

        if path.startswith("/assets/"):
            rel = os.path.basename(path[len("/assets/") :])
            self._serve_file(os.path.join(STUDIO_DIR, "assets", rel))
            return

        self._send_json({"ok": False, "error": "Not found"}, status=HTTPStatus.NOT_FOUND)

    def do_PUT(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        body = self._read_json_body()

        if path == "/api/keymap":
            km = save_keymap(body.get("keymap", body))
            self._send_json({"ok": True, "keymap": km})
            return

        if path.startswith("/api/workflows/"):
            name = urllib.parse.unquote(path[len("/api/workflows/") :]).strip().lower()
            if not WORKFLOW_NAME_RE.match(name):
                self._send_json(
                    {"ok": False, "error": "工作流名称仅支持小写字母、数字、下划线和短横线（1-31位）"},
                    status=HTTPStatus.BAD_REQUEST,
                )
                return
            wf_type = str(body.get("type") or "").strip().lower()
            if wf_type not in ("shell", "codex"):
                self._send_json(
                    {"ok": False, "error": "自定义工作流类型仅支持 shell 或 codex"},
                    status=HTTPStatus.BAD_REQUEST,
                )
                return
            spec: dict[str, Any] = {
                "type": wf_type,
                "label": str(body.get("label") or name.upper())[:23],
                "description": str(body.get("description") or "").strip()[:120],
            }
            if wf_type == "shell":
                cmd = str(body.get("command") or "").strip()
                if not cmd:
                    self._send_json({"ok": False, "error": "shell 工作流必须填写 command"}, status=HTTPStatus.BAD_REQUEST)
                    return
                spec["command"] = cmd
                spec["timeout_sec"] = int(body.get("timeout_sec") or 30)
            else:
                prompt = str(body.get("prompt") or "").strip()
                if not prompt:
                    self._send_json({"ok": False, "error": "codex 工作流必须填写 prompt"}, status=HTTPStatus.BAD_REQUEST)
                    return
                spec["prompt"] = prompt
            save_local_workflow(name, spec)
            self._send_json({"ok": True, "workflows": load_workflows_with_source()})
            return

        self._send_json({"ok": False, "error": "Not found"}, status=HTTPStatus.NOT_FOUND)

    def do_DELETE(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path.startswith("/api/workflows/"):
            name = urllib.parse.unquote(path[len("/api/workflows/") :]).strip().lower()
            removed = delete_local_workflow(name)
            self._send_json({"ok": removed, "workflows": load_workflows_with_source()})
            return
        self._send_json({"ok": False, "error": "Not found"}, status=HTTPStatus.NOT_FOUND)

    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        body = self._read_json_body()

        if path == "/api/keymap/reset":
            if os.path.isfile(KEYMAP_LOCAL_PATH):
                try:
                    os.remove(KEYMAP_LOCAL_PATH)
                except OSError:
                    pass
            self._send_json({"ok": True, "keymap": load_keymap()})
            return

        if path in ("/api/daemon/start", "/api/daemon/stop", "/api/daemon/restart"):
            action = path.rsplit("/", 1)[-1]
            self._send_json(run_daemon_action(action))
            return

        if path.startswith("/api/workflows/") and path.endswith("/test"):
            name = urllib.parse.unquote(path[len("/api/workflows/") : -len("/test")]).strip().lower()
            with_tts = body.get("tts") is True
            dry_run = bool(body.get("dry_run", False))
            t0 = time.monotonic()

            if name == "book_room" and dry_run:
                res = workflows.run_book_room_workflow(dry_run=True, repo_root=REPO_ROOT)
                ok, output = res.ok, res.message
            else:
                ok, output = workflows.run_declared_workflow(
                    name,
                    codex_runner=lambda p: bridge.run_codex_exec(prompt=p, workdir=REPO_ROOT),
                    workdir=REPO_ROOT,
                )
            elapsed_ms = int((time.monotonic() - t0) * 1000)
            device_summary = extract_device_summary(output, f"{name} {'OK' if ok else 'ERR'}")
            wav_b64 = synthesize_preview_wav_b64(output) if with_tts else ""
            self._send_json(
                {
                    "ok": ok,
                    "name": name,
                    "output": output,
                    "device_summary": device_summary,
                    "elapsed_ms": elapsed_ms,
                    "audio_wav_b64": wav_b64,
                }
            )
            return

        self._send_json({"ok": False, "error": "Not found"}, status=HTTPStatus.NOT_FOUND)

    def _serve_file(self, filepath: str) -> None:
        if not os.path.isfile(filepath):
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        ctype, _ = mimetypes.guess_type(filepath)
        with open(filepath, "rb") as f:
            data = f.read()
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", ctype or "application/octet-stream")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(data)


def main() -> int:
    parser = argparse.ArgumentParser(description="AI Passport Studio local web client")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--no-open", action="store_true")
    args = parser.parse_args()

    server = ThreadingHTTPServer((args.host, args.port), StudioHandler)
    url = f"http://{args.host}:{args.port}"
    print(f"[studio] AI Passport Studio running at {url} (Ctrl+C to stop)", flush=True)
    if not args.no_open:
        try:
            webbrowser.open(url)
        except Exception:
            pass
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[studio] Stopped.", flush=True)
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
