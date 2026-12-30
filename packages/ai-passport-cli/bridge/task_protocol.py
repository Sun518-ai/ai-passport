"""Signed AP1 group messages and durable, at-most-once task claims."""

from __future__ import annotations

from contextlib import closing
from dataclasses import dataclass, field
import hmac
import os
from pathlib import Path
import re
import sqlite3
import stat
from threading import Lock
import time


REQUEST_PREFIX = "AI Passport · 工牌闪念"
REPLY_PREFIX = "🤖 [Codex]"
MAX_REQUEST_BYTES = 4096
MAX_REPLY_BYTES = 16384
CLAIM_RETENTION_SEC = 7 * 24 * 60 * 60

_REQUESTS = ("task", "workflow")
_REPLIES = ("ok", "error")
_TASK_ID = re.compile(r"[0-9a-f]{32}")
_WORKFLOW = re.compile(r"[a-z][a-z0-9_]{0,31}")
_MAX_TIMESTAMP = (1 << 63) - 1
_CREATE_LOCK = Lock()


@dataclass(frozen=True)
class Envelope:
    kind: str
    task_id: str
    timestamp: int
    voice: bool
    body: str = field(repr=False)


def is_valid_key(key_hex: str) -> bool:
    return isinstance(key_hex, str) and re.fullmatch(r"[0-9a-fA-F]{64}", key_hex) is not None


def _now(now: int | float | None) -> int:
    seconds = time.time() if now is None else now
    if type(seconds) not in (int, float) or not 0 <= seconds <= _MAX_TIMESTAMP:
        raise ValueError("Invalid AP1 clock")
    return int(seconds)


def _body(kind: str, text: str) -> str:
    limit = MAX_REPLY_BYTES if kind in _REPLIES else MAX_REQUEST_BYTES
    if not isinstance(text, str) or "\0" in text:
        raise ValueError("Invalid AP1 body")
    body = text.replace("\r\n", "\n").replace("\r", "\n").strip()
    if not body or len(body.encode("utf-8")) > limit:
        raise ValueError("Invalid AP1 body length")
    if kind == "workflow" and not _WORKFLOW.fullmatch(body):
        raise ValueError("Invalid AP1 workflow name")
    return body


def _signature(key_hex: str, header: str, body: str) -> str:
    payload = f"{header}\n{body}".encode("utf-8")
    return hmac.digest(bytes.fromhex(key_hex), payload, "sha256").hex()


def encode(envelope: Envelope, key_hex: str) -> str:
    """Encode a request or terminal reply. Invalid fields raise ValueError."""
    if (
        not is_valid_key(key_hex)
        or not isinstance(envelope, Envelope)
        or envelope.kind not in _REQUESTS + _REPLIES
        or not isinstance(envelope.task_id, str)
        or not _TASK_ID.fullmatch(envelope.task_id)
        or type(envelope.timestamp) is not int
        or not 1 <= envelope.timestamp <= _MAX_TIMESTAMP
        or type(envelope.voice) is not bool
    ):
        raise ValueError("Invalid AP1 envelope or pairing key")
    prefix = REPLY_PREFIX if envelope.kind in _REPLIES else REQUEST_PREFIX
    header = f"AP1 {envelope.kind} {envelope.task_id} {envelope.timestamp} {int(envelope.voice)}"
    body = _body(envelope.kind, envelope.body)
    return f"{prefix}\n{header} {_signature(key_hex, header, body)}\n{body}"


def decode(
    text: str, key_hex: str, *, reply: bool = False, now: int | float | None = None
) -> Envelope | None:
    """Verify the full body, including device and audio metadata, before dispatch."""
    # Reserve space for the header and expanded CRLF before normalizing untrusted text.
    limit = MAX_REPLY_BYTES if reply else MAX_REQUEST_BYTES
    if not is_valid_key(key_hex) or not isinstance(text, str) or len(text) > 2 * limit + 256:
        return None
    try:
        lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n", 2)
        prefix, signed_header, raw_body = lines
        if prefix != (REPLY_PREFIX if reply else REQUEST_PREFIX):
            return None
        header, _, signature = signed_header.rpartition(" ")
        version, kind, task_id, stamp, voice = header.split(" ")
        if (
            version != "AP1"
            or kind not in (_REPLIES if reply else _REQUESTS)
            or not _TASK_ID.fullmatch(task_id)
            or not re.fullmatch(r"[1-9][0-9]{0,18}", stamp)
            or voice not in ("0", "1")
            or not re.fullmatch(r"[0-9a-f]{64}", signature)
        ):
            return None
        timestamp = int(stamp)
        age = _now(now) - timestamp
        if timestamp > _MAX_TIMESTAMP or not -60 <= age <= 300:
            return None
        body = _body(kind, raw_body)
        if not hmac.compare_digest(signature, _signature(key_hex, header, body)):
            return None
        return Envelope(kind, task_id, timestamp, voice == "1", body)
    except ValueError:
        return None


def _private_db(db_path: str | Path) -> Path:
    path = Path(db_path).expanduser().absolute()
    if path.name == ":memory:":
        raise ValueError("AP1 requires persistent claim storage")
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    directory = path.parent.lstat()
    if (
        not stat.S_ISDIR(directory.st_mode)
        or directory.st_uid != os.geteuid()
        or directory.st_mode & 0o022
    ):
        raise PermissionError("Unsafe AP1 state directory")
    # SQLite inherits the database mode for journal files. Create it privately
    # before opening SQLite. On POSIX, closing this fd while a second thread
    # already uses SQLite could release the process's database locks.
    with _CREATE_LOCK:
        try:
            fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_RDWR, 0o600)
        except FileExistsError:
            pass
        else:
            os.close(fd)
    info = path.lstat()
    if (
        not stat.S_ISREG(info.st_mode)
        or info.st_uid != os.geteuid()
        or info.st_nlink != 1
        or stat.S_IMODE(info.st_mode) != 0o600
    ):
        raise PermissionError("Unsafe AP1 claim database")
    return path


def claim_task(db_path: str | Path, task_id: str, *, now: int | float | None = None) -> bool:
    """Commit the task ID before execution. Duplicates and storage errors return False."""
    if not isinstance(task_id, str) or not _TASK_ID.fullmatch(task_id):
        return False
    try:
        timestamp = _now(now)
        path = _private_db(db_path)
        with closing(sqlite3.connect(path.as_uri() + "?mode=rw", uri=True, timeout=2)) as db, db:
            db.execute("PRAGMA synchronous=FULL")
            db.execute("BEGIN IMMEDIATE")
            db.execute(
                "CREATE TABLE IF NOT EXISTS claims (task_id TEXT PRIMARY KEY, claimed_at INTEGER NOT NULL)"
            )
            db.execute("CREATE INDEX IF NOT EXISTS claims_by_time ON claims(claimed_at)")
            db.execute("DELETE FROM claims WHERE claimed_at < ?", (timestamp - CLAIM_RETENTION_SEC,))
            cursor = db.execute(
                "INSERT INTO claims(task_id, claimed_at) VALUES(?, ?) ON CONFLICT(task_id) DO NOTHING",
                (task_id, timestamp),
            )
            return cursor.rowcount == 1
    except (OSError, sqlite3.Error, TypeError, ValueError, RuntimeError):
        return False
