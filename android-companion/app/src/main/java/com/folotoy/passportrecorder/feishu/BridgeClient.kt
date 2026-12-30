package com.folotoy.passportrecorder.feishu

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.UUID

/** Only explicit local diagnostics may reach the phone UI. Remote errors can contain secrets. */
internal class BridgeFailure(message: String) : IOException(message)

internal class HttpStatusException(val status: Int, val feishuCode: Int?) : IOException("HTTP $status")

internal class BridgeClient(private val config: FeishuConfig) {
    private var tenantToken: String? = null

    enum class Delivery { SENT, AWAIT_REPLY }

    // Send once. A network failure can happen after the bot already received the request.
    fun send(
        request: PassportBridge.Request,
        post: (String, JSONObject) -> JSONObject = { url, payload -> json(url, payload) }
    ): Delivery {
        PassportBridge.configError(config)?.let { throw BridgeFailure(it) }
        val payload = JSONObject().put("msg_type", "text").put("content", JSONObject().put("text", request.text))
        val response = post(config.groupWebhook, payload)
        val code = response.optInt("code", response.optInt("StatusCode", -1))
        if (code != 0) throw BridgeFailure("群机器人拒绝请求（$code），请检查 Webhook 和机器人安全设置")
        return if (config.hasAppCredentials) Delivery.AWAIT_REPLY else Delivery.SENT
    }

    fun recentMessageIds(): Set<String> {
        val url = "${config.apiBaseUrl}/open-apis/im/v1/messages" +
            "?container_id_type=chat&container_id=${config.replyChatId}&sort_type=ByCreateTimeDesc&page_size=20"
        val response = json(url, bearerToken = token())
        if (response.optInt("code", -1) != 0) return emptySet()
        val items = response.optJSONObject("data")?.optJSONArray("items") ?: return emptySet()
        val ids = HashSet<String>(items.length())
        for (i in 0 until items.length()) {
            val mid = items.optJSONObject(i)?.optString("message_id", "")?.trim().orEmpty()
            if (mid.isNotEmpty()) ids.add(mid)
        }
        return ids
    }

    fun findReply(id: String, baselineIds: Set<String> = emptySet()): PassportBridge.Reply? {
        val url = "${config.apiBaseUrl}/open-apis/im/v1/messages" +
            "?container_id_type=chat&container_id=${config.replyChatId}&sort_type=ByCreateTimeDesc&page_size=20"
        val response = try {
            json(url, bearerToken = token())
        } catch (e: HttpStatusException) {
            throw BridgeFailure("读取回复失败（HTTP ${e.status}${e.feishuCode?.let { ", code=$it" } ?: ""}），请检查会话 ID、应用入群和读消息权限")
        }
        val code = response.optInt("code", -1)
        if (code != 0) throw BridgeFailure("读取回复失败（code=$code），请检查会话 ID、应用入群和读消息权限")
        val items = response.optJSONObject("data")?.optJSONArray("items") ?: return null
        return PassportBridge.findNewReply(items, baselineIds)
    }

    fun transcribe(pcm: ByteArray): String {
        val safePcm = if (pcm.size % 2 == 0) pcm else pcm.copyOf(pcm.size - 1)
        if (safePcm.isEmpty()) throw BridgeFailure("录音过短")
        val body = JSONObject()
            .put("speech", JSONObject().put("speech", Base64.getEncoder().encodeToString(safePcm)))
            .put("config", JSONObject()
                .put("file_id", UUID.randomUUID().toString().replace("-", "").take(16))
                .put("format", "pcm")
                .put("engine_type", "16k_auto"))
        val response = try {
            json("${config.apiBaseUrl}/open-apis/speech_to_text/v1/speech/file_recognize", body, token())
        } catch (e: BridgeFailure) {
            throw e
        } catch (e: HttpStatusException) {
            throw BridgeFailure("飞书语音识别失败（HTTP ${e.status}${e.feishuCode?.let { ", code=$it" } ?: ""}）")
        } catch (e: IOException) {
            throw BridgeFailure("飞书语音识别网络异常（${e.javaClass.simpleName}），请检查手机网络")
        }
        val code = response.optInt("code", -1)
        if (code != 0) throw BridgeFailure("语音识别失败（code=$code），请检查飞书应用语音识别权限")
        return response.optJSONObject("data")?.optString("recognition_text", "")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: throw BridgeFailure("未识别到有效语音内容")
    }

    fun downloadAudio(fileKey: String, stillEnabled: () -> Boolean): ByteArray? {
        if (!stillEnabled() || !Regex("[A-Za-z0-9_-]{1,256}").matches(fileKey)) return null
        val token = token()
        if (!stillEnabled()) return null
        return request("${config.apiBaseUrl}/open-apis/im/v1/files/$fileKey", null, token, 8 * 1024 * 1024, stillEnabled)
    }

    private fun token(): String {
        tenantToken?.let { return it }
        if (!config.hasAppCredentials) throw BridgeFailure("请先填写飞书 App ID 和 App Secret")
        val body = JSONObject().put("app_id", config.appId).put("app_secret", config.appSecret)
        val response = try {
            json("${config.apiBaseUrl}/open-apis/auth/v3/tenant_access_token/internal", body)
        } catch (e: HttpStatusException) {
            throw BridgeFailure("获取飞书令牌失败（HTTP ${e.status}${e.feishuCode?.let { ", code=$it" } ?: ""}），请检查 App ID/Secret 及服务区域")
        } catch (e: IOException) {
            throw BridgeFailure("获取飞书令牌网络异常（${e.javaClass.simpleName}），请检查手机网络")
        }
        val token = response.opt("tenant_access_token") as? String
        if (response.optInt("code", -1) != 0 || token.isNullOrBlank()) {
            throw BridgeFailure("无法获取应用令牌（code=${response.optInt("code", -1)}），请检查飞书 App ID、App Secret 及服务区域")
        }
        tenantToken = token
        return token
    }

    private fun json(url: String, body: JSONObject? = null, bearerToken: String? = null): JSONObject {
        val bytes = request(url, body, bearerToken, 2 * 1024 * 1024) { true } ?: throw IOException()
        return JSONObject(bytes.decodeToString())
    }

    private fun request(
        url: String,
        body: JSONObject?,
        bearerToken: String?,
        byteLimit: Int,
        active: () -> Boolean
    ): ByteArray? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 10_000
            readTimeout = 20_000
            requestMethod = if (body == null) "GET" else "POST"
            if (!bearerToken.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearerToken")
        }
        try {
            if (body != null) {
                val payload = body.toString().toByteArray()
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(payload.size)
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(payload) }
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                val feishuCode = runCatching {
                    val errBytes = connection.errorStream?.use { err ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(1024)
                        var total = 0
                        while (total < 4096) {
                            val n = err.read(buf, 0, minOf(buf.size, 4096 - total))
                            if (n < 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                        out.toByteArray()
                    }
                    if (errBytes != null && errBytes.isNotEmpty()) {
                        val obj = JSONObject(errBytes.decodeToString())
                        when {
                            obj.has("code") -> obj.optInt("code")
                            obj.has("StatusCode") -> obj.optInt("StatusCode")
                            else -> null
                        }
                    } else null
                }.getOrNull()
                throw HttpStatusException(status, feishuCode)
            }
            return connection.inputStream.use { input ->
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (active()) {
                    val count = input.read(buffer)
                    if (count < 0) return@use bytes.toByteArray()
                    if (bytes.size() + count > byteLimit) throw IOException()
                    bytes.write(buffer, 0, count)
                }
                null
            }
        } finally {
            connection.disconnect()
        }
    }
}
