package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.feishu.FeishuAuthManager
import com.folotoy.passportrecorder.feishu.FeishuMinutesClient
import com.folotoy.passportrecorder.feishu.FeishuOAuthLoopbackServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class FeishuMinutesTest {

    @Test
    fun authorizeUrlContainsExpectedParams() {
        val challenge = FeishuAuthManager.computePkceChallenge("test_verifier_12345")
        val url = FeishuAuthManager.buildAuthorizeUrl(
            accountsBaseUrl = "https://accounts.feishu.cn",
            appId = "cli_test_app_id",
            state = "nonce42",
            codeChallenge = challenge
        )
        assertTrue(url.startsWith("https://accounts.feishu.cn/open-apis/authen/v1/authorize?"))
        assertTrue(url.contains("client_id=cli_test_app_id"))
        assertTrue(url.contains("state=nonce42"))
        assertTrue(url.contains("http%3A%2F%2F127.0.0.1%3A18421%2Fcallback"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("minutes%3Aminutes.upload%3Awrite"))
    }

    @Test
    fun loopbackRequestAndQueryParsing() {
        val target = FeishuOAuthLoopbackServer.parseRequestTarget(
            "GET /callback?code=abc123&state=nonce42 HTTP/1.1"
        )
        assertEquals("/callback?code=abc123&state=nonce42", target)
        val params = FeishuOAuthLoopbackServer.parseQueryParams(target)
        assertEquals("abc123", params["code"])
        assertEquals("nonce42", params["state"])
    }

    @Test
    fun parseTokenResponseSupportsV2AndRejectsErrors() {
        val payload = FeishuAuthManager.parseTokenResponse(
            """{"code":0,"access_token":"u-tok123","refresh_token":"ur-ref456","expires_in":7200}"""
        )
        assertEquals("u-tok123", payload.accessToken)
        assertEquals("ur-ref456", payload.refreshToken)
        assertEquals(7200L, payload.expiresInSec)

        try {
            FeishuAuthManager.parseTokenResponse("""{"code":20003,"error_description":"invalid code"}""")
            fail("Expected IOException for non-zero error code")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("20003"))
        }
    }

    @Test
    fun parseDriveAndMinutesResponses() {
        val root = FeishuMinutesClient.parseRootFolderToken(
            """{"code":0,"msg":"success","data":{"token":"fldcnROOT123"}}"""
        )
        assertEquals("fldcnROOT123", root)

        val fileToken = FeishuMinutesClient.parseDriveFileToken(
            """{"code":0,"msg":"success","data":{"file_token":"boxcnWAV789"}}"""
        )
        assertEquals("boxcnWAV789", fileToken)

        val minute = FeishuMinutesClient.parseMinutesUploadResult(
            """{"code":0,"msg":"success","data":{"minute_url":"https://bytedance.feishu.cn/minutes/obcn998877"}}""",
            fileToken = fileToken
        )
        assertEquals("boxcnWAV789", minute.fileToken)
        assertEquals("obcn998877", minute.minuteToken)
        assertEquals("https://bytedance.feishu.cn/minutes/obcn998877", minute.minuteUrl)
    }
}
