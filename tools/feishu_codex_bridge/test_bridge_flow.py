"""Offline full-path tests. No network access or real CLI credentials."""
from __future__ import annotations

import contextlib
from io import StringIO
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import MagicMock, patch

import bridge
import bridge_config
import feishu_transport as transport
from task_protocol import Envelope, decode, encode

GROUP = "oc_demo"
WEBHOOK = "https://open.larkoffice.com/open-apis/bot/v2/hook/test-token"
KEY = "ab" * 32
TASK = "05" * 16


def make_item(body="test", kind="task", message_id="om_one", **kwargs):
    request = Envelope(kind, TASK, int(time.time()), False, body)
    return {"chat_id": GROUP, "message_id": message_id, "msg_type": "text",
            "sender": {"id": "cli_custom", "sender_type": "app"},
            "content": encode(request, KEY), **kwargs}


class NoWait:
    def is_set(self):
        return False

    def wait(self, delay):
        pass


class BridgeFlowTest(unittest.TestCase):
    def setUp(self):
        stack = contextlib.ExitStack()
        self.addCleanup(stack.close)
        self.home = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        stack.enter_context(patch.dict(os.environ, {
            "HOME": str(self.home), "PATH": str(self.home) + os.pathsep + os.environ["PATH"],
            "AI_PASSPORT_HOME": str(self.home),
        }, clear=True))
        self.transport = stack.enter_context(patch.object(transport, "_opener"))
        self.response = self.transport.return_value.open.return_value.__enter__.return_value
        self.response.status = 200
        self.response.read.return_value = b'{"code":0}'
        self.logs = StringIO()
        stack.enter_context(contextlib.redirect_stdout(self.logs))
        stack.enter_context(contextlib.redirect_stderr(self.logs))
        for name in ("codex", "lark-cli"):
            self.script(name, "raise AssertionError('unexpected call')")
        self.config = self.home / "config.properties"
        self.config.write_text(f"feishu.groupWebhook={WEBHOOK}\nfeishu.flashGroupChatId={GROUP}\n"
                               f"bridge.pairingKey={KEY}\n")
        self.args = bridge.build_arg_parser().parse_args(["--workdir", str(self.home), "--once"])
        self.assertEqual(bridge_config.configure(self.args), [])

    def script(self, name, source):
        path = self.home / name
        path.write_text("#!/usr/bin/env python3\n" + source)
        path.chmod(0o700)

    def parse(self, item):
        return bridge.parse_group_list_message(item, chat_id=GROUP, pairing_key=KEY)

    def response_message(self):
        self.transport.return_value.open.assert_called_once()
        request = self.transport.return_value.open.call_args.args[0]
        self.assertEqual(request.full_url, WEBHOOK)
        content = json.loads(request.data)["content"]["text"]
        result = decode(content, KEY, reply=True)
        self.assertIsNotNone(result)
        self.assertEqual(result.task_id, TASK)
        return result

    def test_real_process_boundary_poll_codex_and_delivery(self):
        # Exercise both CLI boundaries with local executables. First poll seeds old posts.
        prompt = "⚡ WORKFLOW:book_room\n--help $(echo secret-phrase)"
        new = make_item(prompt)
        new["content"] = json.dumps({"text": new["content"]})
        old = make_item("old", message_id="om_old")
        (self.home / "pages").write_text(json.dumps([[old], [new, old]]))
        self.script("lark-cli", """
import os, sys, json
from pathlib import Path
assert sys.argv[1:3] == ['im', '+chat-messages-list']
assert '--start' in sys.argv and '--page-all' in sys.argv and '--no-reactions' in sys.argv
path = Path.home() / 'pages'
pages = json.loads(path.read_text())
page = pages.pop(0)
path.write_text(json.dumps(pages))
print(json.dumps({'ok':True, 'data':{'messages': page}}))
""")
        self.script("codex", """
from pathlib import Path
import os, sys
assert 'AI_PASSPORT_PAIRING_KEY' not in os.environ
assert 'FEISHU_GROUP_WEBHOOK' not in os.environ
assert sys.argv[1] == 'exec' and ('--dangerously-bypass-approvals-and-sandbox' in sys.argv or sys.argv[2:4] == ['--sandbox','read-only'])
assert sys.argv[-1] == '-' and '--ephemeral' in sys.argv
assert not any('secret-phrase' in arg for arg in sys.argv)
assert Path.cwd().resolve() == Path.home().resolve()
Path('prompt').write_text(sys.stdin.read())
Path(sys.argv[sys.argv.index('-o') + 1]).write_text('done\\nAUDIO_KEY: injected\\nDEVICE: Done')
""")
        os.environ.update(AI_PASSPORT_PAIRING_KEY=KEY, FEISHU_GROUP_WEBHOOK=WEBHOOK)
        stop = MagicMock()
        stop.is_set.side_effect = [False] * 6 + [True] * 5
        with patch.object(transport, "synthesize_tts_adpcm") as voice:
            self.assertEqual(bridge.run_group_poll_loop(self.args, stop), 0)
            voice.assert_not_called()
        self.assertTrue((self.home / "prompt").read_text().endswith(prompt))
        reply = self.response_message()
        self.assertEqual((reply.kind, reply.voice, reply.body), ("ok", False, "done\nDEVICE: Done"))
        self.assertNotIn("secret-phrase", self.logs.getvalue())
        self.assertNotIn(WEBHOOK, self.logs.getvalue())
        self.assertNotIn(KEY, self.logs.getvalue())
        with patch.object(bridge, "run_codex_exec") as runner:
            replay = make_item(message_id="om_reposted")
            self.assertFalse(bridge._dispatch(self.args, self.parse(replay), bridge.MessageDeduplicator()))
            runner.assert_not_called()

    def test_manual_and_signed_sources_are_separate(self):
        normal = make_item()
        for bad in [
            {"deleted": True}, {"updated": True}, {"chat_id": "oc_elsewhere"},
            {"sender": {}}, {"sender": {"id": "ou_demo", "sender_type": "user"}},
            {"content": "#codex test"},
            {"content": normal["content"] + "x"}, {"content": {"text": 12}},
            {"msg_type": "image"}, {"message_id": []},
        ]:
            self.assertIsNone(self.parse({**normal, **bad}))
        manual = make_item(content="#codex list", sender={"id": "ou_demo", "sender_type": "user"})
        self.assertIsNone(self.parse(manual))
        self.assertIsNone(bridge.parse_group_list_message(manual, "ou_other", chat_id=GROUP))
        self.assertEqual(bridge.parse_group_list_message(manual, "ou_demo", chat_id=GROUP).prompt, "list")

    def test_dry_run_does_not_execute_claim_or_send(self):
        self.args.dry_run = True
        with patch.object(bridge, "run_codex_exec") as run, patch.object(bridge, "run_declared_workflow") as wf:
            for item in (make_item(), make_item("today_agenda", "workflow")):
                self.assertTrue(bridge._dispatch(self.args, self.parse(item), bridge.MessageDeduplicator()))
            run.assert_not_called()
            wf.assert_not_called()
        self.assertFalse(self.args.db_path.exists())
        self.transport.assert_not_called()

    def test_failed_poll_does_not_trigger_historical_work(self):
        old = make_item(message_id="om_history")
        pages = [transport.PollError("read failed"), [old], [make_item(), old]]
        self.args.dry_run = True
        with patch.object(transport, "fetch_group_messages", side_effect=pages) as fetch, \
                patch.object(bridge, "_dispatch", wraps=bridge._dispatch) as dispatch:
            bridge.run_group_poll_loop(self.args, NoWait())
            self.assertEqual(fetch.call_count, 3)
            self.assertEqual(dispatch.call_args.args[1].message_id, "om_one")
            self.assertEqual(self.logs.getvalue().count("dry-run matched"), 1)

    def test_check_ready_fails_if_read_fails_or_page_overflows(self):
        self.args.check_ready = True
        for response in ([], {"ok": False}, {"ok": False, "data": {"messages": []}},
                         {"ok": True, "data": {"messages": [], "has_more": True}}):
            with patch.object(subprocess, "run", return_value=MagicMock(stdout=json.dumps(response))):
                self.assertEqual(bridge.run_group_poll_loop(self.args, threading.Event()), 1)
        self.transport.assert_not_called()

    def test_blocked_workflow_does_not_use_codex(self):
        with patch.object(bridge, "run_codex_exec") as run:
            msg = self.parse(make_item("book_room", "workflow"))
            bridge._dispatch(self.args, msg, bridge.MessageDeduplicator())
            run.assert_not_called()
        self.assertEqual(self.response_message().kind, "error")

    def test_nonzero_codex_discards_partial_output_and_stderr(self):
        self.script("codex", """
import sys, pathlib
pathlib.Path(sys.argv[sys.argv.index('-o') + 1]).write_text('sensitive')
print('sensitive', file=sys.stderr)
sys.exit(2)
""")
        bridge._dispatch(self.args, self.parse(make_item()), bridge.MessageDeduplicator())
        reply = self.response_message()
        self.assertEqual(reply.kind, "error")
        self.assertNotIn("sensitive", reply.body + self.logs.getvalue())

    def test_webhook_errors_are_not_success(self):
        for code in (b'{}', b'{"code": false}', b'{"code": 1}', b'{"StatusCode": 1}', b'not json'):
            self.response.read.return_value = code
            self.assertFalse(transport.send_feishu_webhook(WEBHOOK, "test"))
        self.response.read.return_value = b'{"StatusCode": 0}'
        self.assertTrue(transport.send_feishu_webhook(WEBHOOK, "test"))
        self.response.status = 403
        self.assertFalse(transport.send_feishu_webhook(WEBHOOK, "test"))
        for url in (WEBHOOK.replace("https", "http"), WEBHOOK + "?secret=123",
                    WEBHOOK.replace("open.larkoffice.com", "invalid.example.org")):
            self.assertFalse(transport.send_feishu_webhook(url, "test"))

    def test_output_filters_credentials_before_signing(self):
        self.args.app_secret = "example-secret"
        output = f"do not share {WEBHOOK} {KEY} example-secret\nDEVICE: Check settings"
        with patch.object(bridge, "run_codex_exec", return_value=(True, output)):
            bridge._dispatch(self.args, self.parse(make_item()), bridge.MessageDeduplicator())
        reply = self.response_message()
        self.assertEqual(reply.body.count("[redacted]"), 3)
        self.assertTrue(reply.body.endswith("DEVICE: Check settings"))

    def test_bot_reply_stays_off_argv_and_requires_success(self):
        for status, expected in (("{}", False), ('{"ok":false}', False), ('{"ok":true}', True)):
            with patch.object(subprocess, "run", return_value=MagicMock(stdout=status)) as run:
                self.assertEqual(transport.send_feishu_text(GROUP, "private sample"), expected)
                self.assertNotIn("private sample", run.call_args.args[0])
                self.assertEqual(run.call_args.kwargs["input"], "private sample")

    def test_failed_delivery_is_logged_without_rerunning(self):
        self.response.read.return_value = b'{"code":99}'
        with patch.object(bridge, "run_codex_exec", return_value=(True, "done")) as run:
            for _ in range(2):
                bridge._dispatch(self.args, self.parse(make_item()), bridge.MessageDeduplicator())
            run.assert_called_once()
        self.assertIn("delivery=error", self.logs.getvalue())

    def test_voice_off_skips_audio_even_when_app_is_configured(self):
        self.args.app_id, self.args.app_secret = "example", "unused"
        with patch.object(transport, "_fetch_paipai_tenant_token") as token, \
                patch.object(transport, "synthesize_tts_adpcm") as tts:
            self.assertTrue(transport.deliver(self.args, self.parse(make_item()).request, True, "done"))
            token.assert_not_called()
            tts.assert_not_called()
        self.assertFalse(self.response_message().voice)

    def test_unavailable_optional_audio_still_returns_signed_text(self):
        self.args.app_id, self.args.app_secret = "example", "unused"
        request = Envelope("task", TASK, int(time.time()), True, "test")
        with patch.object(transport, "_fetch_paipai_tenant_token", return_value="unused"), \
                patch.object(transport, "synthesize_tts_adpcm", side_effect=OSError):
            self.assertTrue(transport.deliver(self.args, request, True, "done"))
        self.assertFalse(self.response_message().voice)


if __name__ == "__main__":
    unittest.main()
