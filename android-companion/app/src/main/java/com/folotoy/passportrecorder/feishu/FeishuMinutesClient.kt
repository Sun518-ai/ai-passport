package com.folotoy.passportrecorder.feishu

import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID

data class MinuteUploadResult(
    val fileToken: String,
    val minuteToken: String,
    val minuteUrl: String
)

/**
 * Direct Feishu/Lark OpenAPI client for uploading local `.wav` recordings to Drive
 * (single-shot <= 20 MB, 3-step chunked > 20 MB) and creating Feishu Minutes.
 */
class FeishuMinutesClient {

    @Throws(IOException::class)
    fun uploadWavToMinutes(
        accessToken: String,
        apiBaseUrl: String,
        wavFile: File,
        displayName: String = wavFile.name,
        explicitFolderToken: String = ""
    ): MinuteUploadResult {
        if (!wavFile.exists() || wavFile.length() <= 0L) {
            throw IOException("Recording file is missing or empty")
        }

        // When explicitFolderToken is empty, Feishu Drive accepts parent_node="" with
        // parent_type="explorer" to upload directly into the caller's root folder
        // without requiring extra folder-read scopes.
        val parentNode = explicitFolderToken.trim()

        val fileToken = if (wavFile.length() <= SINGLE_UPLOAD_MAX_BYTES) {
            uploadDriveSingle(accessToken, apiBaseUrl, wavFile, displayName, parentNode)
        } else {
            uploadDriveChunked(accessToken, apiBaseUrl, wavFile, displayName, parentNode)
        }

        return createMinuteFromFileToken(accessToken, apiBaseUrl, fileToken)
    }

    @Throws(IOException::class)
    private fun fetchRootFolderToken(accessToken: String, apiBaseUrl: String): String {
        val url = "$apiBaseUrl/open-apis/drive/explorer/v2/root_folder/meta"
        val resp = executeJsonRequest("GET", url, accessToken, null)
        return parseRootFolderToken(resp)
    }

    @Throws(IOException::class)
    private fun uploadDriveSingle(
        accessToken: String,
        apiBaseUrl: String,
        wavFile: File,
        displayName: String,
        parentNode: String
    ): String {
        val boundary = "----PassportRec${UUID.randomUUID().toString().replace("-", "")}"
        val url = "$apiBaseUrl/open-apis/drive/v1/files/upload_all"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 120_000
            doOutput = true
            setChunkedStreamingMode(64 * 1024)
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        try {
            BufferedOutputStream(conn.outputStream, 64 * 1024).use { out ->
                writeFormField(out, boundary, "file_name", displayName)
                writeFormField(out, boundary, "parent_type", "explorer")
                writeFormField(out, boundary, "parent_node", parentNode)
                writeFormField(out, boundary, "size", wavFile.length().toString())
                writeFilePartHeader(out, boundary, "file", displayName, "audio/wav")
                FileInputStream(wavFile).use { input ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.write("\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            val resp = readHttpResponse(conn, "Drive upload_all")
            return parseDriveFileToken(resp)
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun uploadDriveChunked(
        accessToken: String,
        apiBaseUrl: String,
        wavFile: File,
        displayName: String,
        parentNode: String
    ): String {
        // 1. Prepare
        val prepareBody = JSONObject().apply {
            put("file_name", displayName)
            put("parent_type", "explorer")
            put("parent_node", parentNode)
            put("size", wavFile.length())
        }
        val prepResp = executeJsonRequest(
            "POST",
            "$apiBaseUrl/open-apis/drive/v1/files/upload_prepare",
            accessToken,
            prepareBody
        )
        val prepJson = JSONObject(prepResp)
        ensureOk(prepJson, "Drive upload_prepare")
        val prepData = prepJson.getJSONObject("data")
        val uploadId = prepData.getString("upload_id")
        val blockSize = prepData.optInt("block_size", CHUNK_SIZE_BYTES).coerceAtLeast(1024 * 1024)
        val blockNum = prepData.getInt("block_num")

        // 2. Upload parts
        FileInputStream(wavFile).use { input ->
            val chunkBuf = ByteArray(blockSize)
            for (seq in 0 until blockNum) {
                var offset = 0
                while (offset < blockSize) {
                    val n = input.read(chunkBuf, offset, blockSize - offset)
                    if (n <= 0) break
                    offset += n
                }
                if (offset <= 0) break
                uploadDrivePart(accessToken, apiBaseUrl, uploadId, seq, chunkBuf, offset)
            }
        }

        // 3. Finish
        val finishBody = JSONObject().apply {
            put("upload_id", uploadId)
            put("block_num", blockNum)
        }
        val finishResp = executeJsonRequest(
            "POST",
            "$apiBaseUrl/open-apis/drive/v1/files/upload_finish",
            accessToken,
            finishBody
        )
        return parseDriveFileToken(finishResp)
    }

    @Throws(IOException::class)
    private fun uploadDrivePart(
        accessToken: String,
        apiBaseUrl: String,
        uploadId: String,
        seq: Int,
        chunk: ByteArray,
        length: Int
    ) {
        val boundary = "----PassportPart${UUID.randomUUID().toString().replace("-", "")}"
        val url = "$apiBaseUrl/open-apis/drive/v1/files/upload_part"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 120_000
            doOutput = true
            setChunkedStreamingMode(64 * 1024)
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        try {
            BufferedOutputStream(conn.outputStream, 64 * 1024).use { out ->
                writeFormField(out, boundary, "upload_id", uploadId)
                writeFormField(out, boundary, "seq", seq.toString())
                writeFormField(out, boundary, "size", length.toString())
                writeFilePartHeader(out, boundary, "file", "part_$seq.bin", "application/octet-stream")
                out.write(chunk, 0, length)
                out.write("\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            val resp = readHttpResponse(conn, "Drive upload_part #$seq")
            ensureOk(JSONObject(resp), "Drive upload_part #$seq")
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun createMinuteFromFileToken(
        accessToken: String,
        apiBaseUrl: String,
        fileToken: String
    ): MinuteUploadResult {
        val body = JSONObject().apply {
            put("file_token", fileToken)
        }
        val resp = executeJsonRequest(
            "POST",
            "$apiBaseUrl/open-apis/minutes/v1/minutes/upload",
            accessToken,
            body
        )
        return parseMinutesUploadResult(resp, fileToken)
    }

    @Throws(IOException::class)
    private fun executeJsonRequest(
        method: String,
        urlStr: String,
        accessToken: String,
        body: JSONObject?
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $accessToken")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            }
            val shortPath = urlStr.substringAfter("/open-apis/", urlStr)
            return readHttpResponse(conn, "$method $shortPath")
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun readHttpResponse(conn: HttpURLConnection, label: String): String {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            throw IOException("$label HTTP $code: ${text.take(240)}")
        }
        return text
    }

    private fun writeFormField(out: BufferedOutputStream, boundary: String, name: String, value: String) {
        val part = "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"$name\"\r\n\r\n" +
            "$value\r\n"
        out.write(part.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeFilePartHeader(
        out: BufferedOutputStream,
        boundary: String,
        fieldName: String,
        fileName: String,
        mimeType: String
    ) {
        val safeName = fileName.replace("\"", "_")
        val header = "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"$fieldName\"; filename=\"$safeName\"\r\n" +
            "Content-Type: $mimeType\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.UTF_8))
    }

    companion object {
        const val SINGLE_UPLOAD_MAX_BYTES = 20L * 1024L * 1024L
        private const val CHUNK_SIZE_BYTES = 4 * 1024 * 1024

        @Throws(IOException::class)
        private fun ensureOk(json: JSONObject, op: String) {
            val code = json.optInt("code", -1)
            if (code != 0) {
                val msg = json.optString("msg", "code=$code")
                throw IOException("$op failed ($code): $msg")
            }
        }

        @Throws(IOException::class)
        fun parseRootFolderToken(jsonText: String): String {
            val json = JSONObject(jsonText)
            ensureOk(json, "Root folder lookup")
            val token = json.optJSONObject("data")?.optString("token", "").orEmpty()
            if (token.isBlank()) throw IOException("Root folder token missing in response")
            return token
        }

        @Throws(IOException::class)
        fun parseDriveFileToken(jsonText: String): String {
            val json = JSONObject(jsonText)
            ensureOk(json, "Drive upload")
            val token = json.optJSONObject("data")?.optString("file_token", "").orEmpty()
            if (token.isBlank()) throw IOException("Drive upload response missing file_token")
            return token
        }

        @Throws(IOException::class)
        fun parseMinutesUploadResult(jsonText: String, fileToken: String): MinuteUploadResult {
            val json = JSONObject(jsonText)
            ensureOk(json, "Minutes upload")
            val data = json.optJSONObject("data")
                ?: throw IOException("Minutes upload response missing data")
            val minuteUrl = data.optString("minute_url", "")
            val minuteToken = data.optString("minute_token", "").ifBlank {
                minuteUrl.substringAfterLast("/minutes/", "").substringBefore("?")
            }
            if (minuteUrl.isBlank() && minuteToken.isBlank()) {
                throw IOException("Minutes upload response missing minute_url")
            }
            return MinuteUploadResult(
                fileToken = fileToken,
                minuteToken = minuteToken,
                minuteUrl = minuteUrl
            )
        }
    }
}
