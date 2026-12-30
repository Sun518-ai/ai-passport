"""Configuration for a single paired phone and trusted work directory."""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil

from task_protocol import is_valid_key

DEFAULT_WORKFLOWS = "book_room,today_agenda,my_tasks,daily_brief"
CHAT_ID = re.compile(r"oc_[A-Za-z0-9_-]{1,125}")
USER_ID = re.compile(r"ou_[A-Za-z0-9_-]+")
WEBHOOK = re.compile(r"https://open\.(?:feishu\.cn|larksuite\.com|larkoffice\.com)/open-apis/bot/v2/hook/[A-Za-z0-9_-]{8,256}")
WORKFLOW = re.compile(r"[a-z][a-z0-9_]{0,31}")


def passport_home() -> Path:
    return Path(os.environ.get("AI_PASSPORT_HOME") or "~/.ai-passport").expanduser().absolute()


def config_path() -> Path:
    return Path(os.environ.get("AI_PASSPORT_CONFIG") or passport_home() / "config.properties").expanduser()


def load_properties() -> dict[str, str]:
    # Do not mix identifiers from one tenant with credentials from another.
    path = config_path()
    if not path.exists():
        return {}
    result: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8-sig").splitlines():
        line = raw.strip()
        if not line or line.startswith(("#", "!")) or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        if not key.startswith(("bridge.", "feishu.", "workflow.")):
            continue
        if key in result:
            raise ValueError("Duplicate property")
        value = value.strip().replace(r"\:", ":").replace(r"\=", "=")
        result[key] = "" if value.startswith("<") else value
    return result


def child_env() -> dict[str, str]:
    env = os.environ.copy()
    for key in ("FEISHU_GROUP_WEBHOOK", "AI_PASSPORT_PAIRING_KEY", "FEISHU_APP_SECRET",
                "AI_PASSPORT_CONFIG", "FEISHU_FLASH_CHAT_ID", "FEISHU_ALLOW_USER_OPEN_ID",
                "FEISHU_PAIPAI_USER_OPEN_ID"):
        env.pop(key, None)
    env.update(LARK_CLI_NO_PROXY="1", LARKSUITE_CLI_NO_UPDATE_NOTIFIER="1",
               LARKSUITE_CLI_NO_SKILLS_NOTIFIER="1")
    paths = env.get("PATH", "").split(os.pathsep)
    for directory in ("/opt/homebrew/bin", "/usr/local/bin"):
        if directory not in paths:
            paths.append(directory)
    env["PATH"] = os.pathsep.join(paths)
    return env


def configure(args) -> list[str]:
    props = load_properties()

    def value(flag: str, var: str, key: str) -> str:
        return (flag or os.environ.get(var) or props.get(key, "")).strip()

    args.chat_id = value(args.chat_id, "FEISHU_FLASH_CHAT_ID", "feishu.flashGroupChatId")
    args.webhook_url = value(args.webhook_url, "FEISHU_GROUP_WEBHOOK", "feishu.groupWebhook")
    args.allow_user = value(args.allow_user, "FEISHU_ALLOW_USER_OPEN_ID", "feishu.allowUserOpenId")
    args.pairing_key = value("", "AI_PASSPORT_PAIRING_KEY", "bridge.pairingKey")
    args.mirror_id = value(args.paipai_user_id, "FEISHU_PAIPAI_USER_OPEN_ID", "feishu.paipaiUserOpenId")
    args.app_id = props.get("feishu.appId", "")
    args.app_secret = props.get("feishu.appSecret", "")
    args.api_base = ("https://open.larksuite.com" if args.webhook_url.startswith("https://open.larksuite.com/")
                     else "https://open.feishu.cn")
    args.workflows = frozenset(x.strip() for x in props.get("bridge.workflows", DEFAULT_WORKFLOWS).split(",")
                               if x.strip())
    args.db_path = passport_home() / "tasks.sqlite3"
    args.workdir = str(Path(args.workdir).expanduser().resolve())
    problems = []
    if not Path(args.workdir).is_dir():
        problems.append("workdir")
    if not 1 <= args.poll_interval <= 120:
        problems.append("poll-interval (1..120)")
    if not 1 <= args.timeout <= 600:
        problems.append("timeout (1..600)")
    if any(not WORKFLOW.fullmatch(name) for name in args.workflows):
        problems.append("bridge.workflows")
    if args.allow_user or args.mode == "bot-ws" or args.reply_mode == "bot-dm":
        if not USER_ID.fullmatch(args.allow_user):
            problems.append("feishu.allowUserOpenId")
    if args.chat_id or args.mode == "group-poll":
        if not CHAT_ID.fullmatch(args.chat_id):
            problems.append("feishu.flashGroupChatId")
    if args.mode == "group-poll" and not args.check_ready:
        if args.pairing_key and not is_valid_key(args.pairing_key):
            problems.append("bridge.pairingKey")
        if not args.dry_run and args.reply_mode == "webhook":
            if not WEBHOOK.fullmatch(args.webhook_url):
                problems.append("feishu.groupWebhook")
            if args.mirror_id and not (USER_ID.fullmatch(args.mirror_id) and args.app_id and args.app_secret):
                problems.append("feishu.paipaiUserOpenId + feishu.appId + feishu.appSecret")
    if args.check_ready and args.mode != "group-poll":
        problems.append("--check-ready requires group-poll")
    if not shutil.which("lark-cli", path=child_env()["PATH"]):
        problems.append("lark-cli (PATH)")
    if not (args.dry_run or args.check_ready) and not shutil.which("codex", path=child_env()["PATH"]):
        problems.append("codex (PATH)")
    return problems
