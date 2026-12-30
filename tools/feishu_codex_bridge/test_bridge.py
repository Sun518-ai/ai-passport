import json
import unittest
import time
from task_protocol import Envelope, encode

from bridge import (
    BRIDGE_REPLY_PREFIX,
    MessageDeduplicator,
    extract_prompt_text,
    format_feishu_reply,
    parse_feishu_event,
    parse_group_list_message,
)

TEST_KEY = "1a" * 32
TEST_ALLOW_USER = "ou_example_user_001"
TEST_GROUP_ID = "oc_example_group_001"
TEST_P2P_ID = "oc_example_p2p_001"
TEST_WEBHOOK_APP = "cli_example_webhook_bot"


class FeishuCodexBridgeTest(unittest.TestCase):
    def test_accepts_authorized_p2p_text(self) -> None:
        ev = json.dumps(
            {
                "type": "im.message.receive_v1",
                "message_id": "om_123",
                "chat_id": TEST_P2P_ID,
                "chat_type": "p2p",
                "sender_id": TEST_ALLOW_USER,
                "sender_type": "user",
                "message_type": "text",
                "content": "帮我看下当前分支的 git status",
            }
        )
        msg = parse_feishu_event(ev, allowed_user_id=TEST_ALLOW_USER, chat_id=TEST_GROUP_ID)
        self.assertIsNotNone(msg)
        assert msg is not None
        self.assertEqual(msg.message_id, "om_123")
        self.assertEqual(msg.prompt, "帮我看下当前分支的 git status")

    def test_accepts_flash_note_webhook_message_in_group_poll(self) -> None:
        item = {
            "chat_id": TEST_GROUP_ID,
            "content": encode(Envelope("task", "1a" * 16, int(time.time()), False,
                                       "查一下我今天下午有哪些会议"), TEST_KEY),
            "deleted": False,
            "message_id": "om_webhook_1",
            "msg_type": "text",
            "sender": {
                "id": TEST_WEBHOOK_APP,
                "sender_type": "app",
            },
        }
        msg = parse_group_list_message(item, chat_id=TEST_GROUP_ID, pairing_key=TEST_KEY)
        self.assertIsNotNone(msg)
        assert msg is not None
        self.assertEqual(msg.prompt, "查一下我今天下午有哪些会议")
        self.assertEqual(msg.sender_type, "app")
        item["content"] = "🎙️ 工牌闪念\n未签名任务"
        plain_msg = parse_group_list_message(item, chat_id=TEST_GROUP_ID, pairing_key=TEST_KEY)
        self.assertIsNotNone(plain_msg)
        assert plain_msg is not None
        self.assertEqual(plain_msg.prompt, "未签名任务")
        self.assertEqual(plain_msg.kind, "task")

    def test_ignores_own_codex_replies_and_non_prefixed_group_chat(self) -> None:
        own_reply = {
            "chat_id": TEST_GROUP_ID,
            "content": f"{BRIDGE_REPLY_PREFIX}\n已收到，本机 Codex 正在处理",
            "deleted": False,
            "message_id": "om_reply_1",
            "msg_type": "text",
            "sender": {"id": TEST_ALLOW_USER, "sender_type": "user"},
        }
        plain_chat = {
            "chat_id": TEST_GROUP_ID,
            "content": "我还有多少天年假呀？",
            "deleted": False,
            "message_id": "om_plain_1",
            "msg_type": "text",
            "sender": {"id": TEST_ALLOW_USER, "sender_type": "user"},
        }
        prefixed_chat = {
            "chat_id": TEST_GROUP_ID,
            "content": "#codex 帮我总结今天的代码改动",
            "deleted": False,
            "message_id": "om_codex_1",
            "msg_type": "text",
            "sender": {"id": TEST_ALLOW_USER, "sender_type": "user"},
        }
        self.assertIsNone(parse_group_list_message(own_reply, allowed_user_id=TEST_ALLOW_USER, chat_id=TEST_GROUP_ID))
        self.assertIsNone(parse_group_list_message(plain_chat, allowed_user_id=TEST_ALLOW_USER, chat_id=TEST_GROUP_ID))
        parsed = parse_group_list_message(prefixed_chat, allowed_user_id=TEST_ALLOW_USER, chat_id=TEST_GROUP_ID)
        self.assertIsNotNone(parsed)
        assert parsed is not None
        self.assertEqual(parsed.prompt, "帮我总结今天的代码改动")

    def test_rejects_unauthorized_user_and_bot_messages_in_ws_mode(self) -> None:
        other_user = json.dumps(
            {
                "type": "im.message.receive_v1",
                "message_id": "om_1",
                "chat_id": "oc_1",
                "chat_type": "p2p",
                "sender_id": "ou_someone_else",
                "sender_type": "user",
                "message_type": "text",
                "content": "hello",
            }
        )
        bot_msg = json.dumps(
            {
                "type": "im.message.receive_v1",
                "message_id": "om_2",
                "chat_id": "oc_1",
                "chat_type": "p2p",
                "sender_id": TEST_ALLOW_USER,
                "sender_type": "bot",
                "message_type": "text",
                "content": "hello",
            }
        )
        self.assertIsNone(parse_feishu_event(other_user, allowed_user_id=TEST_ALLOW_USER, chat_id=TEST_GROUP_ID))
        self.assertIsNone(parse_feishu_event(bot_msg, allowed_user_id=TEST_ALLOW_USER, chat_id=TEST_GROUP_ID))

    def test_group_requires_codex_prefix_and_strips_mentions(self) -> None:
        self.assertIsNone(extract_prompt_text("@_user_1 今天吃啥", require_prefix=True))
        self.assertEqual(
            extract_prompt_text("@_user_1 #codex 总结一下代码改动", require_prefix=True),
            "总结一下代码改动",
        )
        self.assertEqual(
            extract_prompt_text('{"text": "明天的日程有哪些"}', require_prefix=False),
            "明天的日程有哪些",
        )

    def test_message_cache_evicts_old_entries(self) -> None:
        cache = MessageDeduplicator(capacity=2)
        self.assertFalse(cache.seen_or_add("first"))
        self.assertTrue(cache.seen_or_add("first"))
        self.assertFalse(cache.seen_or_add("second"))
        self.assertFalse(cache.seen_or_add("third"))
        self.assertFalse(cache.seen_or_add("first"))

    def test_truncates_long_reply(self) -> None:
        long_text = "A" * 4000
        out = format_feishu_reply(long_text, max_chars=200)
        self.assertLessEqual(len(out), 200)
        self.assertIn("截断", out)


if __name__ == "__main__":
    unittest.main()
