package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.feishu.CodexReplyParser
import org.junit.Assert.assertEquals
import org.junit.Test

class CodexReplyParserTest {
    @Test
    fun extractsExplicitDeviceLineAndStripsHeader() {
        val raw = """
            🤖 [Codex]
            截至今天，你还有 15 天年假（法定 10 天 + 福利 5 天）。
            DEVICE: 15d annual leave left (10+5)
            AUDIO_KEY: file_v3_test_audio_key
        """.trimIndent()

        assertEquals(
            "截至今天，你还有 15 天年假（法定 10 天 + 福利 5 天）。",
            CodexReplyParser.stripDisplayHeader(raw)
        )
        assertEquals(
            "15d annual leave left (10+5)",
            CodexReplyParser.extractDeviceSummary(raw)
        )
        assertEquals(
            "file_v3_test_audio_key",
            CodexReplyParser.extractAudioKey(raw)
        )
    }

    @Test
    fun fallsBackCleanlyWhenReplyIsPureChinese() {
        val raw = "🤖 [Codex]\n已完成全部检查，没有异常。"
        assertEquals("Codex replied (see Feishu)", CodexReplyParser.extractDeviceSummary(raw))
    }
}
