from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from dataclasses import replace
import hmac
import os
from pathlib import Path
import sqlite3
import stat
import subprocess
import sys
import tempfile
import unittest

from task_protocol import CLAIM_RETENTION_SEC, Envelope, claim_task, decode, encode, is_valid_key


KEY = bytes(range(32)).hex()
TASK_ID = "0123456789ab4def8123456789abcdef"
NOW = 1700000000
TASK = Envelope("task", TASK_ID, NOW, True, "明天的会议\n第二行")
RESULT = Envelope("ok", TASK_ID, NOW, True, "明天有 3 场会议\nDEVICE: 3 meetings\nAUDIO_KEY: test-key")


class TaskProtocolTest(unittest.TestCase):
    def test_android_vectors(self):
        for envelope, prefix, signature in (
            (TASK, "AI Passport · 工牌闪念", "97aed512ea118a4e2fffb18a7abd34ce366aba177e38bfe9147f84c0309f9659"),
            (RESULT, "🤖 [Codex]", "de50b71592dfb447686c34b403c1c49e7dea0ab8a33cc18ccb1860ce13fd2355"),
            (Envelope("workflow", TASK_ID, NOW, False, "today_agenda"), "AI Passport · 工牌闪念",
             "b1b1fbf80c3ce7f81662a5484c01f11991ed20c7d4f1d7d0941fa37b922eeebe"),
            (Envelope("error", TASK_ID, NOW, False, "未能执行"), "🤖 [Codex]",
             "0b906d53f10dbc38cc6016757263c2ae6ac8b81dbba9637908613e1f8c6a1cb5"),
        ):
            with self.subTest(kind=envelope.kind):
                header = f"AP1 {envelope.kind} {TASK_ID} {NOW} {int(envelope.voice)}"
                wire = f"{prefix}\n{header} {signature}\n{envelope.body}"
                reply = envelope.kind in ("ok", "error")
                self.assertEqual(encode(envelope, KEY), wire)
                self.assertEqual(decode(wire, KEY, reply=reply, now=NOW), envelope)
                self.assertIsNone(decode(wire, KEY, reply=not reply, now=NOW))

    def test_body_normalization_and_byte_limits(self):
        wire = encode(TASK, KEY)
        self.assertEqual(encode(replace(TASK, body="  明天的会议\r第二行\r\n "), KEY), wire)
        self.assertEqual(decode(wire.replace("\n", "\r\n"), KEY, now=NOW), TASK)
        for template, limit, reply in ((TASK, 4096, False), (RESULT, 16384, True)):
            envelope = replace(template, body="测" * (limit // 3) + "a" * (limit % 3))
            self.assertEqual(decode(encode(envelope, KEY), KEY, reply=reply, now=NOW), envelope)
            with self.assertRaises(ValueError):
                encode(replace(envelope, body=envelope.body + "x"), KEY)

    def test_tampering_and_malformed_messages(self):
        request = encode(TASK, KEY)
        reply = encode(RESULT, KEY)
        for field, value in (
            ("AP1", "AP2"), ("task", "workflow"), ("task", "ack"),
            (TASK_ID, "a" * 32), (str(NOW), str(NOW + 1)), (" 1 ", " 0 "),
            (" 1 ", " 2 "), (" 1 ", "  1 "), ("明天", "后天"),
            ("97aed5", "97AED5"), ("97aed5", "0"), ("AI Passport", "Other"),
        ):
            with self.subTest(field=field, value=value):
                self.assertIsNone(decode(request.replace(field, value), KEY, now=NOW))
        for field in ("DEVICE:", "AUDIO_KEY:", "3 meetings", "test-key"):
            self.assertIsNone(decode(reply.replace(field, "changed"), KEY, reply=True, now=NOW))
        for malformed in ("", "AP1", "🤖 [Codex]\n收到", request + "\nextra", request + "\ud800", None):
            self.assertIsNone(decode(malformed, KEY, now=NOW))
        self.assertIsNone(decode(request, "ab" * 32, now=NOW))

    def test_freshness_window(self):
        wire = encode(TASK, KEY)
        for age in (-60, 0, 300):
            self.assertEqual(decode(wire, KEY, now=NOW + age), TASK)
        for age in (-61, 301):
            self.assertIsNone(decode(wire, KEY, now=NOW + age))

    def test_authenticated_but_invalid_fields(self):
        for kind, body in (
            ("task", "a" * 4097),
            ("workflow", "today_agenda\nextra"),
            ("workflow", "a" * 33),
            ("task", "nul\0byte"),
        ):
            header = f"AP1 {kind} {TASK_ID} {NOW} 1"
            payload = f"{header}\n{body}".encode()
            signature = hmac.digest(bytes.fromhex(KEY), payload, "sha256").hex()
            wire = f"AI Passport · 工牌闪念\n{header} {signature}\n{body}"
            self.assertIsNone(decode(wire, KEY, now=NOW))

    def test_invalid_configuration_and_fields(self):
        self.assertTrue(is_valid_key(KEY.upper()))
        for key in (KEY[:-1], KEY + "0", KEY + "\n", "g" * 64, "", None):
            self.assertFalse(is_valid_key(key))
            self.assertIsNone(decode(encode(TASK, KEY), key, now=NOW))
            with self.assertRaises(ValueError):
                encode(TASK, key)
        for fields in (
            {"kind": "ack"}, {"timestamp": 0}, {"timestamp": True}, {"voice": 1},
            {"task_id": TASK_ID.upper()}, {"task_id": "x"}, {"body": "\t \n"},
            {"body": "bad\0text"}, {"body": "\ud800"},
        ):
            with self.assertRaises(ValueError):
                encode(replace(TASK, **fields), KEY)
        for name in ("1abc", "a-b", "agenda\nother", "A", "a" * 33, "../run"):
            with self.assertRaises(ValueError):
                encode(replace(TASK, kind="workflow", body=name), KEY)


class TaskClaimTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.db = Path(tmp.name) / "private" / "claims.sqlite3"

    def test_restart_and_private_storage(self):
        self.assertTrue(claim_task(self.db, TASK_ID, now=NOW))
        self.assertEqual(stat.S_IMODE(self.db.stat().st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(self.db.parent.stat().st_mode), 0o700)
        # New interpreter and a different Feishu delivery still share the same AP1 ID.
        script = (
            "import sys; from task_protocol import claim_task; "
            "print(claim_task(sys.argv[1], sys.argv[2], now=int(sys.argv[3])))"
        )
        out = subprocess.check_output(
            [sys.executable, "-B", "-c", script, str(self.db), TASK_ID, str(NOW + 1)],
            cwd=Path(sys.modules["task_protocol"].__file__).parent,
            text=True,
        )
        self.assertEqual(out.strip(), "False")
        self.assertTrue(claim_task(self.db, "a" * 32, now=NOW))

    def test_atomic_claim(self):
        with ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(lambda _: claim_task(self.db, TASK_ID, now=NOW), range(24)))
        self.assertEqual(sum(results), 1)
        self.assertFalse(claim_task(self.db, TASK_ID, now=NOW + 1))

    def test_retention_discards_only_old_claims(self):
        self.assertTrue(claim_task(self.db, TASK_ID, now=NOW))
        later = NOW + CLAIM_RETENTION_SEC
        self.assertTrue(claim_task(self.db, "b" * 32, now=later))
        self.assertFalse(claim_task(self.db, "b" * 32, now=later + 1))
        with closing(sqlite3.connect(self.db)) as db:
            self.assertEqual(db.execute("SELECT task_id FROM claims").fetchall(), [("b" * 32,)])
        self.assertIsNone(decode(encode(TASK, KEY), KEY, now=later + 1))

    def test_invalid_id_and_storage_failure_are_closed(self):
        for bad_id in ("", TASK_ID.upper(), TASK_ID + "\n", None):
            self.assertFalse(claim_task(self.db, bad_id))
        self.assertFalse(claim_task(self.db.parent / ":memory:", TASK_ID))
        self.assertFalse(self.db.exists())
        self.db.parent.mkdir(mode=0o700)
        self.db.write_bytes(b"not a database")
        self.db.chmod(0o600)
        self.assertFalse(claim_task(self.db, TASK_ID))
        self.assertEqual(self.db.read_bytes(), b"not a database")
        self.assertFalse(claim_task(self.db / "invalid", TASK_ID))

    def test_unsafe_locations_are_rejected(self):
        self.db.parent.mkdir(mode=0o700)
        public = self.db.with_name("other")
        public.touch(mode=0o600)
        self.db.symlink_to(public)
        self.assertFalse(claim_task(self.db, TASK_ID))
        os.unlink(self.db)
        public.chmod(0o644)
        self.assertFalse(claim_task(public, TASK_ID))
        self.db.parent.chmod(0o777)
        self.assertFalse(claim_task(self.db, TASK_ID))
        self.assertEqual(public.read_bytes(), b"")


if __name__ == "__main__":
    unittest.main()
