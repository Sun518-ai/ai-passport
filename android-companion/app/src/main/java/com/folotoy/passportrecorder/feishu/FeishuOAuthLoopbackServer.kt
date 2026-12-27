package com.folotoy.passportrecorder.feishu

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight local loopback HTTP listener on `127.0.0.1:18421` that captures
 * Feishu OAuth redirect callbacks (`http://127.0.0.1:18421/callback?code=...&state=...`).
 */
class FeishuOAuthLoopbackServer(
    private val port: Int = FeishuAuthManager.LOOPBACK_PORT
) {
    @Volatile
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)

    fun start(
        timeoutMs: Int = 180_000,
        onCallback: (code: String?, state: String?, error: String?) -> Result<String>
    ) {
        stop()
        running.set(true)
        Thread({
            var sock: ServerSocket? = null
            try {
                sock = ServerSocket(port, 5, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                    soTimeout = timeoutMs
                }
                serverSocket = sock
                Log.i(TAG, "Listening for Feishu OAuth callback on http://127.0.0.1:$port/callback")

                while (running.get()) {
                    val client = sock.accept()
                    try {
                        client.soTimeout = 5_000
                        val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                        val requestLine = reader.readLine().orEmpty()
                        // Drain headers
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }

                        val path = parseRequestTarget(requestLine)
                        if (!path.startsWith("/callback")) {
                            writeHtml(client, 404, "Not Found", "Waiting for /callback")
                            continue
                        }

                        val params = parseQueryParams(path)
                        val result = onCallback(params["code"], params["state"], params["error"])
                        if (result.isSuccess) {
                            writeHtml(
                                client,
                                200,
                                "Feishu Authorized",
                                "<h2>Feishu Minutes Authorized!</h2><p>You can close this page and return to <b>AI Passport Recorder</b>.</p>"
                            )
                        } else {
                            val errText = result.exceptionOrNull()?.message ?: "Authorization failed"
                            writeHtml(
                                client,
                                400,
                                "Authorization Failed",
                                "<h2>Authorization Failed</h2><p>${escapeHtml(errText)}</p>"
                            )
                        }
                        break
                    } finally {
                        runCatching { client.close() }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "OAuth loopback server stopped: ${e.message}")
                }
            } finally {
                running.set(false)
                runCatching { sock?.close() }
                if (serverSocket == sock) serverSocket = null
            }
        }, "FeishuOAuthLoopback").start()
    }

    fun stop() {
        running.set(false)
        val sock = serverSocket
        serverSocket = null
        runCatching { sock?.close() }
    }

    private fun writeHtml(socket: java.net.Socket, status: Int, title: String, bodyHtml: String) {
        val html = "<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>$title</title>" +
            "<style>body{font-family:sans-serif;padding:32px;text-align:center;color:#222}h2{color:#1b873f}</style></head><body>$bodyHtml</body></html>"
        val bodyBytes = html.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 $status OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(header.toByteArray(StandardCharsets.UTF_8))
            write(bodyBytes)
            flush()
        }
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    companion object {
        private const val TAG = "FeishuOAuthLoopback"

        fun parseRequestTarget(requestLine: String): String {
            val parts = requestLine.split(" ")
            return if (parts.size >= 2) parts[1] else ""
        }

        fun parseQueryParams(target: String): Map<String, String> {
            val qIdx = target.indexOf('?')
            if (qIdx < 0 || qIdx + 1 >= target.length) return emptyMap()
            val query = target.substring(qIdx + 1)
            val result = LinkedHashMap<String, String>()
            for (pair in query.split("&")) {
                if (pair.isBlank()) continue
                val eq = pair.indexOf('=')
                val key = if (eq >= 0) pair.substring(0, eq) else pair
                val value = if (eq >= 0) pair.substring(eq + 1) else ""
                result[URLDecoder.decode(key, StandardCharsets.UTF_8.name())] =
                    URLDecoder.decode(value, StandardCharsets.UTF_8.name())
            }
            return result
        }
    }
}
