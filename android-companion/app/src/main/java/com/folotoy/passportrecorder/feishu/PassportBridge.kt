package com.folotoy.passportrecorder.feishu

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The webhook URL identifies the destination. Chat IDs are used only to read matching replies. */
internal object PassportBridge {
    private val webhookPath = Regex("/open-apis/bot/v2/hook/[a-zA-Z0-9_-]{8,256}")
    private val chatId = Regex("oc_[a-zA-Z0-9_-]{1,125}")
    private val keyHex = Regex("[0-9a-fA-F]{64}")
    private val requestId = Regex("[0-9a-f]{32}")
    private val workflow = Regex("[a-z][a-z0-9_]{0,31}")
    private val replyHeader = Regex("AP1 (ok|error) ([0-9a-f]{32}) ([1-9][0-9]{0,18}) ([01]) ([0-9a-f]{64})")
    private const val REQUEST_PREFIX = "AI Passport · 工牌闪念"
    private const val REPLY_PREFIX = "🤖 [Codex]"
    private const val HEX = "0123456789abcdef"

    class Request(val id: String, val voice: Boolean, val text: String)
    class Reply(val ok: Boolean, val voice: Boolean, val body: String)

    /** Accept only the three lines explicitly selected for the phone. Never import a whole config. */
    fun importSettings(value: String, current: FeishuConfig): FeishuConfig? {
        if (value.length > 2048) return null
        val fields = mutableMapOf<String, String>()
        for (line in value.lineSequence().filter { it.isNotBlank() }) {
            val name = line.substringBefore('=').trim()
            val field = line.substringAfter('=', "").trim()
            if (field.isBlank() || fields.put(name, field) != null) return null
        }
        if (fields.size != 3) return null
        val config = withWebhook(current, fields["feishu.groupWebhook"] ?: return null).copy(
            flashGroupChatId = fields["feishu.flashGroupChatId"] ?: return null,
            pairingKey = fields["bridge.pairingKey"] ?: return null,
            paipaiP2pChatId = ""
        )
        return config.takeIf { configError(it) == null }
    }

    fun withWebhook(current: FeishuConfig, webhook: String): FeishuConfig {
        val url = webhook.trim()
        val international = when {
            url.startsWith("https://open.larksuite.com/") -> true
            url.startsWith("https://open.feishu.cn/") || url.startsWith("https://open.larkoffice.com/") -> false
            else -> current.useLarkDomain
        }
        return withRegion(current, international).copy(groupWebhook = url)
    }

    /** Credentials issued for one region must never be reused at the other region's API. */
    fun withRegion(current: FeishuConfig, international: Boolean): FeishuConfig =
        if (international == current.useLarkDomain) current else FeishuConfig(
            useLarkDomain = international,
            autoUploadEnabled = current.autoUploadEnabled
        )

    fun configError(config: FeishuConfig): String? = when {
        !validWebhook(config.groupWebhook) -> "请填写飞书或 Lark 自定义机器人的 HTTPS Webhook"
        config.useLarkDomain != config.groupWebhook.startsWith("https://open.larksuite.com/") ->
            "服务区域与 Webhook 不符，请重新填写 Webhook"
        !chatId.matches(config.flashGroupChatId) -> "请填写目标群的会话 ID（oc_ 开头）"
        config.pairingKey.isNotBlank() && !keyHex.matches(config.pairingKey) ->
            "配对密钥应为 64 位十六进制（或留空）"
        config.paipaiP2pChatId.isNotBlank() && !chatId.matches(config.paipaiP2pChatId) ->
            "回复会话 ID 应以 oc_ 开头，留空使用目标群"
        else -> null
    }

    private fun validWebhook(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme == "https" &&
            uri.rawAuthority in setOf("open.feishu.cn", "open.larkoffice.com", "open.larksuite.com") &&
            uri.rawQuery == null && uri.rawFragment == null && webhookPath.matches(uri.rawPath)
    }.getOrDefault(false)

    fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    fun validTask(content: String): Boolean {
        val body = normalize(content).trim()
        return body.isNotEmpty() && '\u0000' !in body && body.toByteArray().size <= 4096
    }

    fun request(
        kind: String,
        content: String,
        voice: Boolean,
        pairingKey: String = "",
        id: String = newId(),
        unix: Long = System.currentTimeMillis() / 1000L
    ): Request {
        require(kind == "task" || kind == "workflow")
        require(requestId.matches(id) && unix > 0)
        val body = normalize(content).trim()
        require(validTask(body))
        require(kind != "workflow" || workflow.matches(body))
        val text = if (kind == "workflow") {
            "⚡ WORKFLOW:$body"
        } else {
            "🎙️ 工牌闪念\n$body"
        }
        return Request(id, voice, text)
    }

    fun parsePlainReply(text: String): Reply? {
        if (text.length > 33_280) return null
        val normalized = normalize(text).trim()
        if (!normalized.startsWith(REPLY_PREFIX)) return null
        val rest = normalized.removePrefix(REPLY_PREFIX).trim()
        if (rest.isEmpty() || '\u0000' in rest) return null
        // Strip legacy AP1 header line if an older bridge replies with one.
        val lines = rest.split('\n', limit = 2)
        val cleanBody = if (lines.size == 2 && replyHeader.matches(lines[0])) {
            lines[1].trim()
        } else {
            rest
        }
        if (cleanBody.isEmpty()) return null
        val hasAudio = cleanBody.contains("AUDIO_KEY:", ignoreCase = true)
        val failed = cleanBody.startsWith("工作流未获允许") ||
            cleanBody.startsWith("本机 Codex 执行失败") ||
            cleanBody.startsWith("电脑未授权此工作流") ||
            cleanBody.startsWith("本机处理失败")
        return Reply(ok = !failed, voice = hasAudio, body = cleanBody)
    }

    fun findNewReply(items: JSONArray, baselineIds: Set<String>): Reply? {
        for (i in 0 until items.length()) {
            val message = items.optJSONObject(i) ?: continue
            if (message.optBoolean("deleted") || message.optString("msg_type", "text") != "text") continue
            val msgId = message.optString("message_id", "").trim()
            if (msgId.isNotEmpty() && msgId in baselineIds) continue
            val raw = message.optJSONObject("body")?.optString("content", "") ?: continue
            val text = runCatching { JSONObject(raw).opt("text") as? String }.getOrNull() ?: continue
            parsePlainReply(text)?.let { return it }
        }
        return null
    }

    fun verifyReply(text: String, expectedId: String, pairingKey: String): Reply? {
        if (text.length > 33_280 || !keyHex.matches(pairingKey)) return null
        val lines = normalize(text).split('\n', limit = 3)
        if (lines.size != 3 || lines[0] != REPLY_PREFIX) return null
        val match = replyHeader.matchEntire(lines[1]) ?: return null
        val (kind, id, unix, voice, signature) = match.destructured
        if (id != expectedId || unix.toLongOrNull() == null) return null
        val body = lines[2].trim()
        if (body.isEmpty() || '\u0000' in body || body.toByteArray().size > 16_384) return null
        val expected = sign(pairingKey, "AP1 $kind $id $unix $voice\n$body")
        if (!MessageDigest.isEqual(signature.toByteArray(), expected.toByteArray())) return null
        return Reply(kind == "ok", voice == "1", body)
    }

    fun findReply(items: JSONArray, expectedId: String, pairingKey: String): Reply? {
        for (i in 0 until items.length()) {
            val message = items.optJSONObject(i) ?: continue
            if (message.optBoolean("deleted") || message.optString("msg_type", "text") != "text") continue
            val raw = message.optJSONObject("body")?.optString("content", "") ?: continue
            val text = runCatching { JSONObject(raw).opt("text") as? String }.getOrNull() ?: continue
            verifyReply(text, expectedId, pairingKey)?.let { return it }
        }
        return null
    }

    private fun normalize(value: String) = value.replace("\r\n", "\n").replace('\r', '\n')

    private fun sign(pairingKey: String, content: String): String {
        require(keyHex.matches(pairingKey))
        val key = ByteArray(32) { pairingKey.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return buildString {
            for (byte in mac.doFinal(content.toByteArray())) {
                append(HEX[(byte.toInt() and 255) ushr 4])
                append(HEX[byte.toInt() and 15])
            }
        }
    }
}
