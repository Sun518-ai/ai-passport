"""Exercise both CLI entry points without access to real LaunchAgents or accounts."""

import concurrent.futures
import json
import os
from pathlib import Path
import plistlib
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
PACKAGE = REPO / "packages" / "ai-passport-cli"
CLI = PACKAGE / "bin" / "ai-passport"
CHECKOUT = Path(__file__).resolve().with_name("ai-passport")
LABEL = "com.folotoy.ai-passport-bridge"

# These executables only see the temporary HOME. PATH has no system directories.
FAKE_LAUNCHCTL = """#!/usr/bin/env python3
from pathlib import Path
import sys
home = Path.home()
action, *args = sys.argv[1:]
with (home / "events").open("a") as f:
    print(action, file=f)
if action == "bootstrap":
    plist = Path(args[-1])
    (home / plist.stem).write_text(str(plist))
elif action in ("print", "bootout"):
    marker = home / args[-1].split("/")[-1]
    if not marker.exists():
        sys.exit(113)
    if action == "print":
        print("path =", marker.read_text())
        print("state = running")
        print("pid = 456")
    else:
        marker.unlink()
else:
    sys.exit(2)
"""
FAKE_SCRIPT = """
import json, os, sys
from pathlib import Path
home = Path.home()
with (home / "invoked").open("a") as f:
    print(json.dumps({"args": sys.argv[1:], "config": os.environ["AI_PASSPORT_CONFIG"],
                      "home": os.environ["AI_PASSPORT_HOME"],
                      "has_secret": "AI_PASSPORT_PAIRING_KEY" in os.environ}), file=f)
if "--doctor" in sys.argv and not (home / "ready").exists():
    sys.exit(7)
"""


class CliTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.home = self.root / "home & work"
        self.home.mkdir(mode=0o700)
        self.app_home = self.home / ".ai-passport"
        self.config = self.app_home / "config.properties"
        self.plist = self.home / "Library" / "LaunchAgents" / f"{LABEL}.plist"
        commands = self.root / "commands"
        commands.mkdir()
        (commands / "python3").symlink_to(sys.executable)
        fake = commands / "launchctl"
        fake.write_text(FAKE_LAUNCHCTL)
        fake.chmod(0o700)
        self.env = {"HOME": str(self.home), "PATH": str(commands), "PYTHONDONTWRITEBYTECODE": "1"}

    def isolated_cli(self):
        package = self.root / "isolated package"
        entry = package / "bin" / "ai-passport"
        for source in (CLI, PACKAGE / "bridge" / "configure.py", PACKAGE / "bridge" / "bridge_config.py",
                       PACKAGE / "bridge" / "task_protocol.py"):
            dest = package / source.relative_to(PACKAGE)
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(source, dest)
        (package / "bridge" / "bridge.py").write_text(FAKE_SCRIPT)
        (package / "studio").mkdir()
        (package / "studio" / "server.py").write_text(FAKE_SCRIPT)
        return entry

    def cli(self, *args, entry=CLI, expected=0):
        proc = subprocess.run([entry, *args], cwd=self.home, env=self.env,
                              capture_output=True, text=True, timeout=15)
        self.assertEqual(proc.returncode, expected, proc.stderr)
        return proc.stdout + proc.stderr

    def invocations(self):
        return [json.loads(line) for line in (self.home / "invoked").read_text().splitlines()]

    def test_private_init_is_idempotent_across_entry_points(self):
        link = self.home / "ai-passport"
        link.symlink_to(CHECKOUT)
        output = self.cli("init", entry=link)
        original = self.config.read_text()
        props = dict(line.split("=", 1) for line in original.splitlines() if line and not line.startswith("#"))
        self.assertRegex(props["bridge.pairingKey"], r"^[0-9a-f]{64}$")
        self.assertNotIn(props["bridge.pairingKey"], output)
        self.assertEqual(props["bridge.workflows"], "book_room,today_agenda,my_tasks,daily_brief")
        self.assertFalse(props["feishu.allowUserOpenId"])
        self.assertEqual(stat.S_IMODE(self.config.stat().st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(self.app_home.stat().st_mode), 0o700)
        before = self.config.stat().st_ino
        self.cli("init")
        self.assertEqual(self.config.read_text(), original)
        self.assertEqual(self.config.stat().st_ino, before)

    def test_migrate_preserves_private_values_and_empty_allowlist(self):
        custom = self.home / "existing.properties"
        old = ("# Local settings\r\nfeishu.appSecret=private=test\r\n"
               "bridge.pairingKey=" + "a" * 64 + "\r\nbridge.workflows=\r\ncustom.key=preserve")
        custom.write_bytes(old.encode("utf-8-sig"))
        custom.chmod(0o644)
        self.env["AI_PASSPORT_HOME"] = str(self.home / "other")
        output = self.cli("--config", custom.name, "init")
        text = custom.read_bytes().decode("utf-8-sig")
        self.assertTrue(text.startswith(old + "\r\n"))
        self.assertEqual(text.count("bridge.pairingKey="), 1)
        self.assertEqual(text.count("bridge.workflows="), 1)
        self.assertNotIn("private=test", output)
        self.assertNotIn("a" * 64, output)
        self.assertEqual(stat.S_IMODE(custom.stat().st_mode), 0o600)
        self.assertFalse(self.config.exists())
        self.assertFalse((self.home / "other").exists())

    def test_missing_or_blank_key_is_generated_once(self):
        for i, line in enumerate(("", "bridge.pairingKey=  ", "bridge.pairingKey=<YOUR_PAIRING_KEY>")):
            path = self.home / f"pair-{i}.properties"
            path.write_text("feishu.flashGroupChatId=oc_example\n" + line)
            self.cli("init", "--config", path)
            first = path.read_text()
            self.assertEqual(len(re.findall(r"^bridge\.pairingKey=[a-f0-9]{64}$", first, re.M)), 1)
            self.cli("init", "--config", path)
            self.assertEqual(first, path.read_text())

    def test_concurrent_initializers_share_one_key(self):
        self.env["AI_PASSPORT_HOME"] = str(self.home / "team")
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: self.cli("init"), range(4)))
        path = self.home / "team" / "config.properties"
        self.assertEqual(path.read_text().count("bridge.pairingKey="), 1)
        self.assertEqual(sum(result.startswith("Initialized ") for result in results), 1)
        self.assertFalse(self.config.exists())

    def test_pair_exports_only_three_validated_settings(self):
        source = self.home / "profile.properties"
        self.env["AI_PASSPORT_HOME"] = "local settings"
        self.env["AI_PASSPORT_PAIRING_KEY"] = "b" * 64
        self.env["FEISHU_GROUP_WEBHOOK"] = "https://open.feishu.cn/open-apis/bot/v2/hook/unwanted-hook"
        fields = [
            "feishu.flashGroupChatId=oc_private_group",
            "feishu.groupWebhook=https://open.feishu.cn/open-apis/bot/v2/hook/private-hook",
            "bridge.pairingKey=" + "a" * 64,
        ]
        original = "\n".join([*fields, "feishu.appSecret=never-share", "feishu.appId=cli_demo",
                               "feishu.allowUserOpenId=ou_example", "workflow.city=local-only"])
        source.write_text(original)
        default = self.home / "local settings" / "phone.properties"
        output = self.cli("pair", "--config", source, entry=CHECKOUT)
        before = default.stat().st_ino
        output += self.cli("--config", source, "pair")
        self.assertEqual(before, default.stat().st_ino)
        custom = self.home / "custom" / "android.properties"
        output += self.cli("pair", "--output", custom, "--config", source)
        for path in (default, custom):
            self.assertEqual(path.read_text().splitlines(), fields)
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        for value in ("oc_private_group", "private-hook", "a" * 64, "never-share", "ou_example"):
            self.assertNotIn(value, output)
        self.assertEqual(source.read_text(), original)
        self.assertFalse((self.home / "events").exists())

    def test_pair_rejects_invalid_input_and_never_overwrites_another_file(self):
        self.cli("init")
        phone = self.app_home / "phone.properties"
        self.cli("pair", expected=1)
        valid = ("feishu.flashGroupChatId=oc_demo\n"
                 "feishu.groupWebhook=https://open.larksuite.com/open-apis/bot/v2/hook/mock-12345\n"
                 "bridge.pairingKey=" + "1" * 64 + "\n")
        for malformed in (valid.replace("oc_demo", "bad-group"), valid.replace("open.larksuite.com", "invalid"),
                          valid.replace("1" * 64, "wrong-key"), valid + "bridge.pairingKey=duplicate\n"):
            self.config.write_text(malformed)
            result = self.cli("pair", expected=1)
            self.assertNotIn("mock-12345", result)
            self.assertNotIn("1" * 64, result)
            self.assertFalse(phone.exists())
        self.config.write_text(valid)
        phone.write_text("keep")
        self.cli("pair", expected=1)
        self.assertEqual(phone.read_text(), "keep")
        self.cli("pair", "--output", self.config, expected=1)
        phone.unlink()
        phone.symlink_to(self.config)
        self.cli("pair", expected=1)
        self.assertEqual(self.config.read_text(), valid)

    def test_init_refuses_links_duplicates_and_unrelated_files(self):
        self.cli("init", "--config", self.app_home / "bridge.log", expected=1)
        self.assertFalse((self.app_home / "bridge.log").exists())
        target = self.home / "private"
        target.write_text("feishu.appId=existing")
        soft = self.home / "soft"
        soft.symlink_to(target)
        hard = self.home / "hard"
        os.link(target, hard)
        unrelated = self.home / "unrelated"
        unrelated.write_text("SHELL_SETTING=keep")
        duplicate = self.home / "duplicate"
        duplicate.write_text("bridge.pairingKey=keep\nbridge.pairingKey=other")
        for path in (soft, hard, unrelated, duplicate):
            before = path.read_bytes()
            self.cli("init", "--config", path, expected=1)
            self.assertEqual(path.read_bytes(), before)
        self.assertTrue(soft.is_symlink())

    def test_run_and_self_test_are_direct_and_configurable(self):
        entry = self.isolated_cli()
        self.env["AI_PASSPORT_CONFIG"] = "env.properties"
        self.env["AI_PASSPORT_HOME"] = "private data"
        self.cli("self-test", entry=entry)
        flags = ["--mode", "bot-ws", "--check-ready", "--dry-run"]
        self.cli("run", "--config", "explicit.properties", *flags, entry=entry)
        self.cli("run", "--self-test", entry=entry)
        self.cli("studio", "--foreground", "--port", "8787", "--no-open", entry=entry)
        offline, run, direct, studio = self.invocations()
        self.assertEqual(offline["args"], ["--workdir", str(self.home), "--self-test"])
        self.assertEqual(offline["config"], str(self.home / "env.properties"))
        self.assertEqual(run["home"], str(self.home / "private data"))
        self.assertEqual(run["config"], str(self.home / "explicit.properties"))
        self.assertEqual(run["args"][2:], flags)
        self.assertEqual(direct["args"][2:], ["--self-test"])
        self.assertEqual(studio["args"], ["--port", "8787", "--no-open"])
        self.assertFalse((self.home / "events").exists())

    def test_offline_bridge_and_redacted_doctor(self):
        for command in ("lark-cli", "codex"):
            stub = Path(self.env["PATH"]) / command
            stub.write_text('#!/bin/sh\ntouch_marker="$HOME/invoked"\n: > "$touch_marker"\nexit 98\n')
            stub.chmod(0o700)
        self.cli("self-test", entry=CHECKOUT)
        self.cli("run", "--self-test")
        self.assertFalse(self.config.exists())

        custom = self.home / "group.properties"
        self.cli("init", "--config", custom)
        self.assertIn("feishu.flashGroupChatId", self.cli("doctor", "--config", custom, expected=2))
        text = custom.read_text().replace("feishu.flashGroupChatId=", "feishu.flashGroupChatId=oc_private")
        hook = "https://open.feishu.cn/open-apis/bot/v2/hook/demo-private-hook"
        text = text.replace("feishu.groupWebhook=", "feishu.groupWebhook=" + hook)
        custom.write_text(text.replace("feishu.appSecret=", "feishu.appSecret=example-private-secret"))
        key = re.search(r"^bridge\.pairingKey=(.+)$", text, re.M)[1]
        output = self.cli("doctor", "--config", custom, entry=CHECKOUT)
        custom.write_text(text.replace("oc_private", "invalid-private-id"))
        output += self.cli("doctor", "--config", custom, expected=2)
        for value in ("oc_private", "invalid-private-id", "demo-private-hook", "example-private-secret", key):
            self.assertNotIn(value, output)
        self.assertFalse((self.home / "invoked").exists())

    def test_failed_preflight_never_changes_agents(self):
        entry = self.isolated_cli()
        self.env["AI_PASSPORT_PAIRING_KEY"] = "temporary-secret"
        for command in ("doctor", "start", "restart"):
            output = self.cli(command, entry=entry, expected=7)
            self.assertNotIn("temporary-secret", output)
        doctor, start, restart = self.invocations()
        self.assertIn("--doctor", doctor["args"])
        self.assertFalse(start["has_secret"] or restart["has_secret"])
        self.assertFalse((self.home / "events").exists())
        self.assertFalse(self.plist.exists())

    def test_mock_launchd_lifecycle_with_private_logs(self):
        entry = self.isolated_cli()
        (self.home / "ready").touch()
        self.env["AI_PASSPORT_PAIRING_KEY"] = "temporary-secret"
        custom = self.home / "custom & private"
        self.cli("start", "--config", custom, entry=entry)
        info = plistlib.loads(self.plist.read_bytes())
        self.assertNotIn(b"temporary-secret", self.plist.read_bytes())
        self.assertEqual(info["EnvironmentVariables"]["AI_PASSPORT_CONFIG"], str(custom))
        self.assertEqual(info["WorkingDirectory"], str(self.home))
        self.assertEqual(info["KeepAlive"], {"Crashed": True})
        self.assertEqual(info["StandardOutPath"], str(self.app_home / "bridge.log"))
        for path in (self.plist, self.app_home / "bridge.log", self.app_home / "studio.log"):
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        self.assertIn("pid=456", self.cli("status", entry=entry))
        self.cli("start", entry=entry)
        self.assertEqual((self.home / "events").read_text().count("bootstrap"), 2)
        before = self.plist.read_bytes()
        (self.home / "ready").unlink()
        self.cli("restart", entry=entry, expected=7)
        self.assertEqual(self.plist.read_bytes(), before)
        self.assertNotIn("bootout", (self.home / "events").read_text())
        (self.home / "ready").touch()
        self.cli("restart", entry=entry)
        self.assertEqual((self.home / "events").read_text().count("bootstrap"), 3)
        self.cli("uninstall", entry=entry)
        self.assertFalse(self.plist.exists())
        self.assertFalse((self.home / LABEL).exists())
        self.assertTrue((self.app_home / "bridge.log").exists())

    def test_start_refuses_log_symlink_and_unrelated_plist(self):
        entry = self.isolated_cli()
        (self.home / "ready").touch()
        self.app_home.mkdir(mode=0o700)
        log = self.app_home / "bridge.log"
        target = self.home / "keep"
        target.write_text("untouched")
        log.symlink_to(target)
        self.cli("start", "--no-studio", entry=entry, expected=1)
        self.assertEqual(target.read_text(), "untouched")
        self.assertFalse(self.plist.exists())
        log.unlink()
        self.plist.parent.mkdir(parents=True)
        self.plist.write_bytes(plistlib.dumps({"Label": "different"}))
        before = self.plist.read_bytes()
        self.cli("start", "--no-studio", entry=entry, expected=1)
        self.cli("uninstall", entry=entry, expected=1)
        self.assertEqual(self.plist.read_bytes(), before)
        self.assertNotIn("bootstrap", (self.home / "events").read_text())


if __name__ == "__main__":
    unittest.main()
