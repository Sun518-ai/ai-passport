package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.ble.PassportProtocol
import com.folotoy.passportrecorder.muyu.MuyuReportBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime

class MuyuReportTest {

    @Test
    fun parsesMuyuTapControlMessage() {
        val msg = PassportProtocol.parseControlLine("""{"cmd":"muyu/tap","delta":3,"today":17}""")
        assertTrue(msg is PassportProtocol.ControlMessage.MuyuTap)
        val tap = msg as PassportProtocol.ControlMessage.MuyuTap
        assertEquals(3, tap.delta)
        assertEquals(17, tap.todayCount)
    }

    @Test
    fun buildsLastWeekReportWithPeakAndTrend() {
        // Reference: Monday 2026-12-28 -> last week is Mon 2026-12-21 .. Sun 2026-12-27
        val monday = LocalDate.of(2026, 12, 28)
        val counts = mapOf(
            LocalDate.of(2026, 12, 21) to 5,   // Mon
            LocalDate.of(2026, 12, 22) to 12,  // Tue
            LocalDate.of(2026, 12, 23) to 42,  // Wed (peak)
            LocalDate.of(2026, 12, 24) to 28,  // Thu
            LocalDate.of(2026, 12, 25) to 35,  // Fri
            LocalDate.of(2026, 12, 26) to 4,   // Sat
            LocalDate.of(2026, 12, 27) to 2    // Sun
        )
        val report = MuyuReportBuilder.buildLastWeekReport(counts, monday)
        assertEquals(128, report.totalCount)
        assertEquals("周三", report.peakDayLabel)
        assertEquals("WED", report.peakDayEn)
        assertEquals(42, report.peakCount)
        assertEquals("12/21-12/27", report.weekRangeText)
        assertTrue(report.notificationBody.contains("周三"))
        assertTrue(report.notificationBody.contains("少一点焦虑"))

        val bleJson = String(
            PassportProtocol.buildMuyuWeekly(report.totalCount, report.peakDayEn, report.peakCount),
            Charsets.UTF_8
        )
        assertTrue(bleJson.contains("\"cmd\":\"muyu/weekly\""))
        assertTrue(bleJson.contains("\"peak_day\":\"WED\""))
        assertTrue(bleJson.contains("\"total\":128"))
    }

    @Test
    fun computesNextMondayTenAmCorrectly() {
        // Saturday 2026-12-26 22:30 -> Monday 2026-12-28 10:00
        val sat = LocalDateTime.of(2026, 12, 26, 22, 30)
        val next = MuyuReportBuilder.nextMondayTenAm(sat)
        assertEquals(DayOfWeek.MONDAY, next.dayOfWeek)
        assertEquals(LocalDateTime.of(2026, 12, 28, 10, 0), next)

        // Monday 09:59 -> same Monday 10:00
        val monBefore = LocalDateTime.of(2026, 12, 28, 9, 59)
        assertEquals(LocalDateTime.of(2026, 12, 28, 10, 0), MuyuReportBuilder.nextMondayTenAm(monBefore))
        assertFalse(MuyuReportBuilder.isMondayTenAmWindow(monBefore))

        // Monday 10:00 -> next week's Monday 10:00, and currently inside window
        val monAtTen = LocalDateTime.of(2026, 12, 28, 10, 0)
        assertEquals(LocalDateTime.of(2027, 1, 4, 10, 0), MuyuReportBuilder.nextMondayTenAm(monAtTen))
        assertTrue(MuyuReportBuilder.isMondayTenAmWindow(monAtTen))
    }
}
