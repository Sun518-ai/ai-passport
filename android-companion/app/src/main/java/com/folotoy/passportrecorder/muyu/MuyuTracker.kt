package com.folotoy.passportrecorder.muyu

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.folotoy.passportrecorder.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields

data class MuyuDayCount(
    val date: LocalDate,
    val label: String,
    val count: Int
)

data class WeeklyMuyuReport(
    val weekKey: String,
    val weekRangeText: String,
    val days: List<MuyuDayCount>,
    val totalCount: Int,
    val peakDayLabel: String,
    val peakDayEn: String,
    val peakDateText: String,
    val peakCount: Int,
    val trendSummary: String,
    val sparklineText: String,
    val encouragement: String,
    val notificationTitle: String,
    val notificationBody: String
)

data class MuyuUiState(
    val todayCount: Int = 0,
    val recent7Days: List<MuyuDayCount> = emptyList(),
    val lastWeekReport: WeeklyMuyuReport? = null,
    val lastNotifiedWeekKey: String? = null
)

/**
 * Pure date/report helpers kept static for unit testing.
 */
object MuyuReportBuilder {
    private val DAY_LABELS = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    private val DAY_EN_LABELS = listOf("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")
    private val SHORT_LABELS = listOf("一", "二", "三", "四", "五", "六", "日")
    private val SPARK_BLOCKS = charArrayOf('▁', '▂', '▃', '▄', '▅', '▆', '▇', '█')
    private val MD_FMT = DateTimeFormatter.ofPattern("MM/dd")

    fun weekKeyFor(date: LocalDate): String {
        val wf = WeekFields.ISO
        val weekYear = date.get(wf.weekBasedYear())
        val weekNum = date.get(wf.weekOfWeekBasedYear())
        return "%04d-W%02d".format(weekYear, weekNum)
    }

    /**
     * Computes the previous full ISO week (Monday..Sunday) relative to [referenceDate].
     */
    fun lastWeekMonday(referenceDate: LocalDate): LocalDate {
        val thisMonday = referenceDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return thisMonday.minusWeeks(1)
    }

    fun buildLastWeekReport(
        dailyCounts: Map<LocalDate, Int>,
        referenceDate: LocalDate = LocalDate.now()
    ): WeeklyMuyuReport {
        val startMonday = lastWeekMonday(referenceDate)
        val endSunday = startMonday.plusDays(6)
        val days = (0L..6L).map { offset ->
            val d = startMonday.plusDays(offset)
            MuyuDayCount(
                date = d,
                label = DAY_LABELS[offset.toInt()],
                count = (dailyCounts[d] ?: 0).coerceAtLeast(0)
            )
        }
        val total = days.sumOf { it.count }
        val peakIdx = days.indices.maxByOrNull { days[it].count } ?: 0
        val peak = days[peakIdx]
        val peakDayEn = DAY_EN_LABELS[peakIdx]
        val maxVal = peak.count.coerceAtLeast(1)

        val sparkline = days.mapIndexed { idx, entry ->
            val block = if (entry.count <= 0) {
                '·'
            } else {
                val level = ((entry.count.toFloat() / maxVal) * (SPARK_BLOCKS.size - 1))
                    .toInt()
                    .coerceIn(0, SPARK_BLOCKS.size - 1)
                SPARK_BLOCKS[level]
            }
            "${SHORT_LABELS[idx]}$block${entry.count}"
        }.joinToString("  ")

        val earlyAvg = (days[0].count + days[1].count + days[2].count) / 3.0
        val lateAvg = (days[3].count + days[4].count + days[5].count + days[6].count) / 4.0
        val trendSummary = when {
            total == 0 -> "上周零敲击，心态稳如泰山"
            lateAvg > earlyAvg * 1.25 -> "后半周压力走高"
            earlyAvg > lateAvg * 1.25 -> "前半周最紧绷，后半周慢慢松弛下来了"
            else -> "整周节奏比较平稳"
        }

        val encouragement = when {
            total == 0 -> "上周一次木鱼都没敲，情绪稳得很！新的一周继续保持松弛感 ✨"
            total >= 150 -> "上周一共敲了 $total 下，${peak.label}（${peak.count}次）最辛苦！新的一周少一点焦虑，把大事拆小、给自己留口喘息的空间 🌿"
            total >= 40 -> "上周一共敲了 $total 下，${peak.label}达到小高峰（${peak.count}次）。新的一周少一点焦虑，慢慢来反而更快 🍃"
            else -> "上周轻轻敲了 $total 下（${peak.label}最多，${peak.count}次），情绪调节得很棒！新的一周继续从容前行 ☀️"
        }

        val weekRange = "${startMonday.format(MD_FMT)}-${endSunday.format(MD_FMT)}"
        val title = "🪵 周一木鱼彩蛋 · 新的一周少一点焦虑"
        val body = buildString {
            append("上周（$weekRange）走势：$trendSummary\n")
            append(sparkline)
            if (total > 0) {
                append("\n最高：${peak.label}（${peak.date.format(MD_FMT)}）共 ${peak.count} 次")
            }
            append("\n$encouragement")
        }

        return WeeklyMuyuReport(
            weekKey = weekKeyFor(referenceDate),
            weekRangeText = weekRange,
            days = days,
            totalCount = total,
            peakDayLabel = peak.label,
            peakDayEn = peakDayEn,
            peakDateText = peak.date.format(MD_FMT),
            peakCount = peak.count,
            trendSummary = trendSummary,
            sparklineText = sparkline,
            encouragement = encouragement,
            notificationTitle = title,
            notificationBody = body
        )
    }

    /**
     * Returns the next Monday at 10:00:00 strictly after [now].
     */
    fun nextMondayTenAm(now: LocalDateTime): LocalDateTime {
        val todayMondayTen = now.toLocalDate()
            .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
            .atTime(LocalTime.of(10, 0))
        return if (todayMondayTen.isAfter(now)) {
            todayMondayTen
        } else {
            todayMondayTen.plusWeeks(1)
        }
    }

    fun isMondayTenAmWindow(now: LocalDateTime): Boolean {
        return now.dayOfWeek == DayOfWeek.MONDAY && now.hour >= 10
    }
}

/**
 * Tracks daily electronic wooden-fish taps synced from the ESP32-C3, persists 60-day history
 * in SharedPreferences, and delivers the Monday 10:00 AM anti-anxiety weekly report easter egg.
 */
object MuyuTracker {
    private const val TAG = "MuyuTracker"
    private const val PREFS_NAME = "muyu_daily_prefs"
    private const val KEY_DAY_PREFIX = "day_"
    private const val KEY_LAST_NOTIFIED_WEEK = "last_notified_week"
    private const val KEEP_DAYS = 60L

    const val WEEKLY_CHANNEL_ID = "muyu_weekly_easter_egg"
    private const val WEEKLY_NOTIFICATION_ID = 4201
    private const val ALARM_REQUEST_CODE = 4210

    private val DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE

    private val _uiState = MutableStateFlow(MuyuUiState())
    val uiState: StateFlow<MuyuUiState> = _uiState.asStateFlow()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun refresh(context: Context, nowDate: LocalDate = LocalDate.now()) {
        val sp = prefs(context)
        val counts = loadAllCounts(sp)
        val todayCount = counts[nowDate] ?: 0
        val recent7 = (6L downTo 0L).map { ago ->
            val d = nowDate.minusDays(ago)
            val label = when (d.dayOfWeek) {
                DayOfWeek.MONDAY -> "一"
                DayOfWeek.TUESDAY -> "二"
                DayOfWeek.WEDNESDAY -> "三"
                DayOfWeek.THURSDAY -> "四"
                DayOfWeek.FRIDAY -> "五"
                DayOfWeek.SATURDAY -> "六"
                DayOfWeek.SUNDAY -> "日"
            }
            MuyuDayCount(date = d, label = label, count = counts[d] ?: 0)
        }
        val report = MuyuReportBuilder.buildLastWeekReport(counts, nowDate)
        _uiState.value = MuyuUiState(
            todayCount = todayCount,
            recent7Days = recent7,
            lastWeekReport = report,
            lastNotifiedWeekKey = sp.getString(KEY_LAST_NOTIFIED_WEEK, null)
        )
    }

    @Synchronized
    fun recordTap(
        context: Context,
        delta: Int,
        deviceTodayCount: Int? = null,
        nowDate: LocalDate = LocalDate.now()
    ): Int {
        val sp = prefs(context)
        val key = KEY_DAY_PREFIX + nowDate.format(DATE_FMT)
        val current = sp.getInt(key, 0)
        val incremented = current + delta.coerceAtLeast(0)
        val next = if (deviceTodayCount != null && deviceTodayCount > incremented) {
            deviceTodayCount
        } else {
            incremented
        }

        val editor = sp.edit().putInt(key, next)
        pruneOldKeys(sp, editor, nowDate)
        editor.apply()

        refresh(context, nowDate)
        return next
    }

    fun checkAndDeliverMondayEasterEgg(
        context: Context,
        now: LocalDateTime = LocalDateTime.now(),
        forcePreview: Boolean = false
    ): WeeklyMuyuReport? {
        val sp = prefs(context)
        val currentWeekKey = MuyuReportBuilder.weekKeyFor(now.toLocalDate())
        if (!forcePreview) {
            if (!MuyuReportBuilder.isMondayTenAmWindow(now)) {
                return null
            }
            val already = sp.getString(KEY_LAST_NOTIFIED_WEEK, null)
            if (already == currentWeekKey) {
                return null
            }
        }

        val counts = loadAllCounts(sp)
        val report = MuyuReportBuilder.buildLastWeekReport(counts, now.toLocalDate())
        postWeeklyNotification(context, report)

        if (!forcePreview) {
            sp.edit().putString(KEY_LAST_NOTIFIED_WEEK, currentWeekKey).apply()
        }
        refresh(context, now.toLocalDate())
        Log.i(TAG, "Delivered Monday Muyu easter egg (preview=$forcePreview, week=$currentWeekKey)")
        return report
    }

    fun scheduleNextMondayTenAm(context: Context, now: LocalDateTime = LocalDateTime.now()) {
        val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return
        val nextTrigger = MuyuReportBuilder.nextMondayTenAm(now)
        val triggerMillis = nextTrigger.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

        val intent = Intent(context.applicationContext, MondayMuyuAlarmReceiver::class.java).apply {
            action = MondayMuyuAlarmReceiver.ACTION_MONDAY_MUYU_REPORT
        }
        val pi = PendingIntent.getBroadcast(
            context.applicationContext,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMillis, pi)
            Log.i(TAG, "Scheduled next Monday 10:00 Muyu report for $nextTrigger")
        }.onFailure { err ->
            Log.w(TAG, "Failed to schedule Monday Muyu alarm: ${err.message}")
        }
    }

    private fun postWeeklyNotification(context: Context, report: WeeklyMuyuReport) {
        val appCtx = context.applicationContext
        val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                WEEKLY_CHANNEL_ID,
                "周一木鱼周报彩蛋",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "每周一早上 10:00 推送上周木鱼敲击走势与防焦虑鼓励"
            }
            nm.createNotificationChannel(channel)
        }

        val openIntent = Intent(appCtx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            appCtx,
            WEEKLY_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appCtx, WEEKLY_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(report.notificationTitle)
            .setContentText(
                if (report.totalCount > 0) {
                    "上周共 ${report.totalCount} 次，${report.peakDayLabel}最高（${report.peakCount}次）· 展开看走势"
                } else {
                    "上周 0 次敲击，情绪超稳！点开看新一周鼓励"
                }
            )
            .setStyle(NotificationCompat.BigTextStyle().bigText(report.notificationBody))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .build()

        runCatching {
            nm.notify(WEEKLY_NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.w(TAG, "Unable to post Monday Muyu notification: ${err.message}")
        }
    }

    private fun loadAllCounts(sp: SharedPreferences): Map<LocalDate, Int> {
        val out = HashMap<LocalDate, Int>()
        for ((k, v) in sp.all) {
            if (k.startsWith(KEY_DAY_PREFIX) && v is Int) {
                val dateStr = k.removePrefix(KEY_DAY_PREFIX)
                runCatching { LocalDate.parse(dateStr, DATE_FMT) }
                    .getOrNull()
                    ?.let { out[it] = v }
            }
        }
        return out
    }

    private fun pruneOldKeys(
        sp: SharedPreferences,
        editor: SharedPreferences.Editor,
        today: LocalDate
    ) {
        val cutoff = today.minusDays(KEEP_DAYS)
        for (k in sp.all.keys) {
            if (!k.startsWith(KEY_DAY_PREFIX)) continue
            val d = runCatching { LocalDate.parse(k.removePrefix(KEY_DAY_PREFIX), DATE_FMT) }.getOrNull()
            if (d != null && d.isBefore(cutoff)) {
                editor.remove(k)
            }
        }
    }
}
