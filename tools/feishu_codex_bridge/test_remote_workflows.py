"""Exercise both workflow entry points without launching a CLI or booking a room."""

import json
import os
from pathlib import Path
import runpy
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

import book_room
import workflows


class RemoteWorkflowsTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.base = self.root / "workflows.json"
        self.local = self.root / "workflows.local.json"
        self.config = self.root / "chosen.properties"
        self.home = self.root / "private"
        env = patch.dict(os.environ, {
            "AI_PASSPORT_HOME": str(self.home),
            "AI_PASSPORT_CONFIG": str(self.config),
            "AI_PASSPORT_PAIRING_KEY": "fixture",
            "FEISHU_GROUP_WEBHOOK": "fixture",
        }, clear=True)
        env.start()
        self.addCleanup(env.stop)
        run = patch("subprocess.run", return_value=subprocess.CompletedProcess([], 0, '{"data":[]}'))
        self.run_cli = run.start()
        self.addCleanup(run.stop)
        self.runner = Mock(return_value=(True, "done"))

    def invoke(self, name, **kwargs):
        return workflows.run_declared_workflow(
            name, self.runner, str(self.root), str(self.base), str(self.local), **kwargs
        )

    def assert_private_env(self, call):
        env = call.kwargs["env"]
        self.assertEqual(env["LARK_CLI_NO_PROXY"], "1")
        for key in ("AI_PASSPORT_CONFIG", "AI_PASSPORT_PAIRING_KEY", "FEISHU_GROUP_WEBHOOK"):
            self.assertNotIn(key, env)

    def test_import_does_not_create_home(self):
        module = runpy.run_path(workflows.__file__)
        self.assertEqual(Path(module["LOCAL_WORKFLOWS_PATH"]), self.home / self.local.name)
        self.assertFalse(self.home.exists())

    def test_deny_before_reading_registry(self):
        with patch.object(workflows, "load_workflow_registry") as load:
            for name, allow in [
                ("my_tasks", frozenset()), ("book_room", frozenset({"my_tasks"})),
                ("MY_TASKS", frozenset({"MY_TASKS"})), (" my_tasks", frozenset({" my_tasks"})),
                ("tasks", "my_tasks"),
            ]:
                with self.subTest(name=name):
                    self.assertFalse(self.invoke(name, remote_allow=allow)[0])
            load.assert_not_called()

    def test_remote_uses_single_merged_definition(self):
        self.base.write_text(json.dumps({"workflows": {"daily_brief": {"type": "shell", "command": "x"}}}))
        self.local.write_text(json.dumps({"daily_brief": {"type": "codex", "prompt": "  summarize  "}}))
        with patch.object(workflows, "load_workflow_registry", wraps=workflows.load_workflow_registry) as load:
            self.assertEqual(self.invoke("daily_brief", remote_allow=frozenset({"daily_brief"})), (True, "done"))
            load.assert_called_once()
        self.runner.assert_called_once_with("summarize")
        self.run_cli.assert_not_called()

    def test_remote_forbids_shell_overrides_and_malformed_definitions(self):
        self.base.write_text(json.dumps({"daily_brief": {"type": "codex", "prompt": "base"}}))
        for spec in [
            {"type": "shell", "command": "x"}, {"type": "shell", "command": ["x"]},
            {"type": "other"}, {"type": "codex", "prompt": []}, {"type": "codex", "prompt": " "},
        ]:
            with self.subTest(spec=spec):
                self.local.write_text(json.dumps({"daily_brief": spec}))
                self.assertFalse(self.invoke("daily_brief", remote_allow=frozenset({"daily_brief"}))[0])
        self.runner.assert_not_called()
        self.run_cli.assert_not_called()

    def test_builtin_alias_requires_handler_permission(self):
        self.base.write_text(json.dumps({"today_agenda": {"type": "builtin"}}))
        with patch.object(workflows, "run_book_room_workflow") as book:
            for handler in (None, [], "", " BOOK_ROOM ", "book_room"):
                self.local.write_text(json.dumps({"today_agenda": {"type": "builtin", "handler": handler}}))
                self.assertFalse(self.invoke("today_agenda", remote_allow=frozenset({"today_agenda"}))[0])
            self.run_cli.assert_not_called()
            book.assert_not_called()
            book.return_value = book_room.BookRoomResult(True, "ok", "room")
            allowed = frozenset({"today_agenda", "book_room"})
            self.assertEqual(self.invoke("today_agenda", remote_allow=allowed), (True, "ok"))
            book.assert_called_once_with(repo_root=str(self.root))

    def test_allowed_builtin_uses_sanitized_environment(self):
        for name, verb in (("today_agenda", "+agenda"), ("my_tasks", "+get-my-tasks")):
            self.base.write_text(json.dumps({name: {"type": "builtin"}}))
            self.assertTrue(self.invoke(name, remote_allow=frozenset({name}))[0])
            self.assertIn(verb, self.run_cli.call_args.args[0])
            self.assert_private_env(self.run_cli.call_args)
        self.runner.assert_not_called()

    def test_local_studio_keeps_shell_support(self):
        self.base.write_text(json.dumps({"demo": {"type": "shell", "command": "echo local"}}))
        self.run_cli.return_value = subprocess.CompletedProcess([], 0, "local")
        self.assertEqual(self.invoke(" DEMO "), (True, "local\nDEVICE: demo OK"))
        self.run_cli.assert_called_once()
        self.assertTrue(self.run_cli.call_args.kwargs["shell"])
        self.assertEqual(self.run_cli.call_args.kwargs["cwd"], str(self.root))
        self.assert_private_env(self.run_cli.call_args)

    def test_room_uses_only_cli_config_and_sanitizes_both_calls(self):
        self.config.write_text("workflow.city=City\nworkflow.building=Tower\nworkflow.floor=F3\n")
        room = {"room_id": "r1", "room_name": "F3-A", "capacity": 3}
        slots = {"time_slots": [{"meeting_rooms": [room]}]}
        self.run_cli.side_effect = [
            subprocess.CompletedProcess([], 0, json.dumps({"ok": True, "data": data}))
            for data in (slots, {"event_id": "e1"})
        ]
        result = book_room.run_book_room_workflow(repo_root=str(self.root), dry_run=True)
        self.assertTrue(result.ok)
        self.assertEqual(result.event_id, "e1")
        find, create = self.run_cli.call_args_list
        for flag, value in (("--city", "City"), ("--building", "Tower"), ("--floor", "F3")):
            self.assertEqual(find.args[0][find.args[0].index(flag) + 1], value)
        self.assertIn("--dry-run", create.args[0])
        self.assert_private_env(find)
        self.assert_private_env(create)

    def test_missing_or_duplicate_room_config_does_not_fall_back_to_android(self):
        android = self.root / "android-companion" / "local.properties"
        android.parent.mkdir()
        android.write_text("workflow.building=Ignored\nworkflow.floor=F1\n")
        self.assertFalse(book_room.run_book_room_workflow(repo_root=str(self.root), dry_run=True).ok)
        self.config.write_text("workflow.building=Tower\nworkflow.floor=F3\nworkflow.floor=F4\n")
        self.assertFalse(book_room.run_book_room_workflow(repo_root=str(self.root), dry_run=True).ok)
        self.run_cli.assert_not_called()


if __name__ == "__main__":
    unittest.main()
