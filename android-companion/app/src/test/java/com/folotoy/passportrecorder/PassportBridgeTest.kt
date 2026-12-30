package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.feishu.BridgeClient
import com.folotoy.passportrecorder.feishu.FeishuConfig
import com.folotoy.passportrecorder.feishu.PassportBridge
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PassportBridgeTest {
    // Public cross-language fixtures only.
    private val key = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    private val id = "0123456789ab4def8123456789abcdef"
    private val unix = 1700000000L
    private val ok = "🤖 [Codex]\nAP1 ok $id $unix 1 de50b71592dfb447686c34b403c1c49e7dea0ab8a33cc18ccb1860ce13fd2355\n" +
        "明天有 3 场会议\nDEVICE: 3 meetings\nAUDIO_KEY: test-key"
    private val error = "🤖 [Codex]\nAP1 error $id $unix 0 0b906d53f10dbc38cc6016757263c2ae6ac8b81dbba9637908613e1f8c6a1cb5\n未能执行"
    private val hook = "https://open.feishu.cn/open-apis/bot/v2/hook/test-only"
    private val lines = "feishu.groupWebhook=$hook\nfeishu.flashGroupChatId=oc_testing\nbridge.pairingKey=$key"

    @Test
    fun signsCanonicalTasksAndWorkflows() {
        val task = PassportBridge.request("task", " 明天的会议\r\n第二行\r", true, key, id, unix)
        assertEquals(
            "🎙️ 工牌闪念\n明天的会议\n第二行",
            task.text
        )
        val agenda = PassportBridge.request("workflow", "today_agenda", false, key, id, unix)
        assertEquals(
            "⚡ WORKFLOW:today_agenda",
            agenda.text
        )
        for (name in listOf("book_room", "my_tasks", "daily_brief", "custom_1", "a".repeat(32))) {
            val request = PassportBridge.request("workflow", name, false, key)
            assertTrue(Regex("[0-9a-f]{12}4[0-9a-f]{3}[89ab][0-9a-f]{15}").matches(request.id))
            assertEquals("⚡ WORKFLOW:$name", request.text)
        }
    }

    @Test
    fun rejectsBadWorkflowNamesAndAppliesLimitsInUtf8Bytes() {
        for (bad in listOf("x;rm", "A", "1name", "x-y", "", "a\nb", "a".repeat(33))) {
            assertTrue(runCatching { PassportBridge.request("workflow", bad, false, key) }.isFailure)
        }
        val valid = "中".repeat(1365) + "a"
        assertTrue(PassportBridge.validTask(valid))
        assertTrue(PassportBridge.request("task", valid, true, key).text.endsWith(valid))
        for (bad in listOf(valid + "b", "   ", "a\u0000b")) {
            assertFalse(PassportBridge.validTask(bad))
            assertTrue(runCatching { PassportBridge.request("task", bad, true, key) }.isFailure)
        }
    }

    @Test
    fun verifiesSuccessAndErrorWithAllMetadataSigned() {
        val reply = PassportBridge.verifyReply(ok.replace("\n", "\r\n"), id, key)!!
        assertTrue(reply.ok)
        assertTrue(reply.voice)
        assertTrue(reply.body.endsWith("AUDIO_KEY: test-key"))
        val failure = PassportBridge.verifyReply(error, id, key)!!
        assertFalse(failure.ok)
        assertFalse(failure.voice)
        assertEquals("未能执行", failure.body)
        assertNull(PassportBridge.verifyReply(ok, PassportBridge.newId(), key))
        assertNull(PassportBridge.verifyReply(ok, id, key.reversed()))
        for (bad in listOf(
            ok.replace("test-key", "other"), ok.replace("3 meetings", "2 meetings"),
            ok.replace("ok", "error"), ok.replace(" 1 ", " 0 "), ok.replace("$unix", "0$unix"),
            ok + "x".repeat(16_384), "🤖 [Codex]\nUnsigned"
        )) {
            assertNull(PassportBridge.verifyReply(bad, id, key))
        }
    }

    @Test
    fun ignoresUnrelatedMalformedDeletedAndTamperedMessages() {
        fun item(text: String) = JSONObject().put("body", JSONObject().put("content", JSONObject().put("text", text).toString()))
        val messages = JSONArray()
            .put(JSONObject().put("body", JSONObject().put("content", "{")))
            .put(item("🤖 [Codex]\nold reply"))
            .put(item(ok.replace(id, PassportBridge.newId())))
            .put(item(ok).put("deleted", true))
            .put(item(ok + "!"))
        assertNull(PassportBridge.findReply(messages, id, key))
        messages.put(item(error))
        assertEquals("未能执行", PassportBridge.findReply(messages, id, key)?.body)
    }

    @Test
    fun importOnlyAcceptsThreeNamedFieldsAndDefaultsToGroupReply() {
        val config = PassportBridge.importSettings(lines.replace("\n", "\r\n"), FeishuConfig(paipaiP2pChatId = "oc_old"))!!
        assertNull(PassportBridge.configError(config))
        assertEquals("oc_testing", config.replyChatId)
        assertFalse(config.hasAppCredentials)
        assertEquals("oc_private", config.copy(paipaiP2pChatId = "oc_private").replyChatId)
        assertTrue(config.copy(appId = "test", appSecret = "demo").hasAppCredentials)
        assertFalse(config.toString().contains(key))
        assertFalse(config.toString().contains(hook))
        assertNull(PassportBridge.importSettings(lines + "\nbridge.pairingKey=$key", config))
        assertNull(PassportBridge.importSettings(lines + "\nfeishu.appSecret=x", config))
        assertNull(PassportBridge.importSettings(lines.replace(key, "invalid"), config))
        assertNotNull(PassportBridge.configError(config.copy(paipaiP2pChatId = "oc_bad&extra=1")))
    }

    @Test
    fun domesticLarkOfficeCanDispatchWorkflowWithoutAppCredentials() {
        val domestic = lines.replace("open.feishu.cn", "open.larkoffice.com")
        val config = PassportBridge.importSettings(domestic, FeishuConfig())!!
        assertEquals("https://open.feishu.cn", config.apiBaseUrl)
        val request = PassportBridge.request("workflow", "book_room", false, key)
        var posts = 0
        val delivery = BridgeClient(config).send(request) { url, payload ->
            posts++
            assertEquals(hook.replace("open.feishu.cn", "open.larkoffice.com"), url)
            assertEquals("text", payload.getString("msg_type"))
            assertEquals(request.text, payload.getJSONObject("content").getString("text"))
            assertFalse(payload.toString().contains(key))
            JSONObject().put("code", 0)
        }
        assertEquals(1, posts)
        assertEquals(BridgeClient.Delivery.SENT, delivery)
        val withApp = config.copy(appId = "test", appSecret = "test")
        val accepted = BridgeClient(withApp).send(request) { _, _ -> JSONObject().put("StatusCode", 0) }
        assertEquals(BridgeClient.Delivery.AWAIT_REPLY, accepted)
        assertTrue(runCatching { BridgeClient(config).send(request) { _, _ -> JSONObject() } }.isFailure)
        assertNull(PassportBridge.importSettings(domestic.replace("larkoffice.com", "larkoffice.com.attacker.test"), config))
    }

    @Test
    fun textTaskSharesTheSignedWebhookAndDoesNotRequireAnApp() {
        val config = PassportBridge.importSettings(lines, FeishuConfig())!!
        val request = PassportBridge.request("task", " 明天的会议\r\n第二行 ", true, key, id, unix)
        val delivery = BridgeClient(config).send(request) { url, payload ->
            assertEquals(hook, url)
            assertEquals(
                "🎙️ 工牌闪念\n明天的会议\n第二行",
                payload.getJSONObject("content").getString("text")
            )
            JSONObject().put("code", 0)
        }
        assertEquals(BridgeClient.Delivery.SENT, delivery)
    }

    @Test
    fun switchingRegionsUsesMatchingApisAndDropsOldCredentials() {
        val old = FeishuConfig(
            appId = "old-id", appSecret = "old-secret", manualAccessToken = "old-token",
            folderToken = "old-folder", paipaiP2pChatId = "oc_old"
        )
        val international = PassportBridge.importSettings(lines.replace("feishu.cn", "larksuite.com"), old)!!
        assertEquals("https://open.larksuite.com", international.apiBaseUrl)
        assertEquals("https://accounts.larksuite.com", international.accountsBaseUrl)
        assertEquals("", international.appId)
        assertEquals("", international.appSecret)
        assertEquals("", international.folderToken)
        assertEquals("", international.manualAccessToken)
        assertEquals("oc_testing", international.replyChatId)
        val withCredentials = international.copy(appId = "new-id", appSecret = "new-secret")
        val domestic = PassportBridge.importSettings(lines.replace("feishu.cn", "larkoffice.com"), withCredentials)!!
        assertEquals("https://open.feishu.cn", domestic.apiBaseUrl)
        assertEquals("https://accounts.feishu.cn", domestic.accountsBaseUrl)
        assertFalse(domestic.hasAppCredentials)
        assertFalse(PassportBridge.withWebhook(withCredentials, hook).hasAppCredentials)
        assertTrue(PassportBridge.withWebhook(old, hook).hasAppCredentials)
        assertTrue(PassportBridge.withRegion(withCredentials, false).groupWebhook.isEmpty())
    }

    @Test
    fun limitsBotDestinationsToOfficialHttpsEndpoints() {
        val config = PassportBridge.importSettings(lines, FeishuConfig())!!
        val lark = hook.replace("feishu.cn", "larksuite.com")
        val moved = PassportBridge.withWebhook(config, lark)
        assertTrue(moved.flashGroupChatId.isEmpty() && moved.pairingKey.isEmpty())
        assertNull(PassportBridge.configError(moved.copy(flashGroupChatId = "oc_new", pairingKey = key)))
        assertNotNull(PassportBridge.configError(config.copy(groupWebhook = lark)))
        for (bad in listOf(
            hook.replace("https:", "http:"), hook.replace("feishu.cn", "feishu.cn.example.com"),
            hook.replace("feishu.cn", "feishu.cn@example.com"), hook.replace("bot/v2/hook", "auth"),
            hook + "?x=1", hook + "#fragment", hook + "/.."
        )) assertNotNull(PassportBridge.configError(config.copy(groupWebhook = bad)))
    }
}
