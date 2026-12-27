package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.feishu.FeishuTaskDueParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class FeishuTaskDueParserTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun parsesTomorrowDueTime() {
        val now = LocalDateTime.of(2026, 12, 26, 14, 0)
        val parsed = FeishuTaskDueParser.inferDue("明天下午把方案发给张三", now, zone)
        assertNotNull(parsed)
        assertEquals("明天 18:00", parsed!!.label)
        val expectedMs = LocalDateTime.of(2026, 12, 27, 18, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(expectedMs, parsed.timestampMs)
    }

    @Test
    fun parsesTonightDueTime() {
        val now = LocalDateTime.of(2026, 12, 26, 15, 0)
        val parsed = FeishuTaskDueParser.inferDue("今晚记得买牛奶", now, zone)
        assertNotNull(parsed)
        assertEquals("今晚 21:00", parsed!!.label)
    }

    @Test
    fun returnsNullWhenNoTimeKeyword() {
        val now = LocalDateTime.of(2026, 12, 26, 15, 0)
        assertNull(FeishuTaskDueParser.inferDue("给客户同步最新接口文档", now, zone))
    }
}
