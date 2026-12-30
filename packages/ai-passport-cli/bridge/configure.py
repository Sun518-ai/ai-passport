"""Private local configuration and atomic updates for the AI Passport CLI."""

from __future__ import annotations

import fcntl
import os
from pathlib import Path
import re
import secrets
import stat
import tempfile
from typing import Callable, Optional

from bridge_config import CHAT_ID, DEFAULT_WORKFLOWS, WEBHOOK, config_path, load_properties
from task_protocol import is_valid_key

PAIRING_KEY = "bridge.pairingKey"
DEFAULTS = {
    "feishu.flashGroupChatId": "",
    "feishu.groupWebhook": "",
    PAIRING_KEY: "",
    "bridge.workflows": DEFAULT_WORKFLOWS,
    "feishu.allowUserOpenId": "",
    "feishu.appId": "",
    "feishu.appSecret": "",
    "feishu.paipaiUserOpenId": "",
    "feishu.paipaiP2pChatId": "",
    "workflow.city": "",
    "workflow.building": "",
    "workflow.floor": "",
}
COMMENTS = {
    "feishu.flashGroupChatId": "# Required. Enter your private Feishu group ID and its custom bot webhook.",
    PAIRING_KEY: "# Required. Share this generated key only with your own Android companion.",
    "bridge.workflows": "# Optional. Comma-separated workflow allowlist. Room booking is opt-in.",
    "feishu.allowUserOpenId": "# Optional. Only this user may send explicit #codex commands.",
    "feishu.appId": "# Optional. Feishu application and private reply settings.",
    "workflow.city": "# Optional. Room location when book_room is enabled.",
}


def private_directory(path: Path) -> None:
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    st = path.lstat()
    if not stat.S_ISDIR(st.st_mode) or st.st_uid != os.getuid() or st.st_mode & 0o022:
        raise ValueError(f"Choose a directory you own without group or public write access ({path})")


def owned_file(path: Path) -> Optional[os.stat_result]:
    """Reject redirects, special files and hard links before changing a user file."""
    try:
        info = path.lstat()
    except FileNotFoundError:
        return None
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1:
        raise ValueError(f"Expected a regular file owned by you without links ({path})")
    return info


def update_private_file(path: Path, transform: Callable[[Optional[bytes]], bytes]) -> bool:
    """Serialize concurrent initializers and publish a complete 0600 file."""
    private_directory(path.parent)
    lock = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX)
        before = owned_file(path)
        old = None
        if before is not None:
            if before.st_size > 1024 * 1024:
                raise ValueError(f"Unexpectedly large file ({path})")
            with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as src:
                if not os.path.samestat(before, os.fstat(src.fileno())):
                    raise ValueError("File changed during initialization. Retry when editing is finished.")
                old = src.read()
        content = transform(old)
        if before is not None and content == old and stat.S_IMODE(before.st_mode) == 0o600:
            return False

        fd, tmp = tempfile.mkstemp(prefix=".ai-passport-", dir=path.parent)
        try:
            with os.fdopen(fd, "wb") as out:
                os.fchmod(out.fileno(), 0o600)
                out.write(content)
                out.flush()
                os.fsync(out.fileno())
            if before is None:
                os.link(tmp, path)  # Never replace a file created concurrently.
            else:
                current = owned_file(path)
                if (current is None or not os.path.samestat(before, current)
                        or current.st_mtime_ns != before.st_mtime_ns or current.st_size != before.st_size):
                    raise ValueError("File changed during initialization. Retry when editing is finished.")
                os.replace(tmp, path)
        finally:
            Path(tmp).unlink(missing_ok=True)
        return True
    finally:
        os.close(lock)


def config_template(original: Optional[bytes]) -> bytes:
    """Preserve user entries and comments, including an intentionally empty workflow list."""
    try:
        text = (original or b"").decode("utf-8-sig")
    except UnicodeDecodeError:
        raise ValueError("Expected a UTF-8 AI Passport properties file.") from None
    encoding = "utf-8-sig" if (original or b"").startswith(b"\xef\xbb\xbf") else "utf-8"
    lines = text.splitlines(keepends=True)
    seen = set()
    for i, line in enumerate(lines):
        if not line.strip() or line.lstrip().startswith(("#", "!")):
            continue
        key, sep, value = line.partition("=")
        key = key.strip()
        if not sep or not key or "\x00" in line:
            raise ValueError("Refusing to edit a file that is not an AI Passport properties file.")
        if key in DEFAULTS:
            if key in seen:
                raise ValueError(f"Remove duplicate entries for {key} before initializing.")
            seen.add(key)
        if key == PAIRING_KEY and (not value.strip() or re.fullmatch(r"<YOUR_[A-Z_]+>", value.strip())):
            ending = line[len(line.rstrip("\r\n")):]
            lines[i] = f"{PAIRING_KEY}={secrets.token_hex(32)}{ending}"

    if text.strip() and not seen:
        raise ValueError("No AI Passport settings found. Choose a new or existing AI Passport config.")
    missing = [key for key in DEFAULTS if key not in seen]
    newline = "\r\n" if "\r\n" in text else "\n"
    if missing and lines and not lines[-1].endswith(("\r", "\n")):
        lines.append(newline)
    for key in missing:
        if key in COMMENTS:
            lines.append((newline if lines else "") + COMMENTS[key] + newline)
        value = secrets.token_hex(32) if key == PAIRING_KEY else DEFAULTS[key]
        lines.append(f"{key}={value}{newline}")
    return "".join(lines).encode(encoding)


def export_phone(destination: Path) -> None:
    """Export just the three settings accepted by PassportBridge.importSettings."""
    source = config_path()
    info = owned_file(source)
    if info is None or info.st_size > 1024 * 1024:
        raise ValueError("Expected a local AI Passport config. Run ai-passport init first.")
    if source.resolve() == destination.resolve():
        raise ValueError("Choose an --output file separate from the source configuration.")
    try:
        props = load_properties()
    except ValueError:
        raise ValueError("Check the config encoding and remove duplicate settings.") from None
    # Never combine values from the current shell with the selected configuration.
    validators = {
        "feishu.flashGroupChatId": CHAT_ID.fullmatch,
        "feishu.groupWebhook": WEBHOOK.fullmatch,
        PAIRING_KEY: is_valid_key,
    }
    invalid = [name for name, valid in validators.items() if not valid(props.get(name, ""))]
    if invalid:
        raise ValueError("Check " + ", ".join(invalid) + " in the selected config.")
    payload = "".join(f"{name}={props[name]}\n" for name in validators).encode("utf-8")

    def create_or_keep(existing: Optional[bytes]) -> bytes:
        if existing is not None and existing != payload:
            raise ValueError("The output file already exists. Choose a different --output path.")
        return payload

    update_private_file(destination, create_or_keep)
