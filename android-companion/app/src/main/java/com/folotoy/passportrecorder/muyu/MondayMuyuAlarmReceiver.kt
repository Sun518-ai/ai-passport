package com.folotoy.passportrecorder.muyu

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives the scheduled Monday 10:00 AM alarm (and device boot events) to deliver the
 * weekly electronic wooden-fish trend & anti-anxiety easter egg notification, then
 * schedules the following Monday's alarm.
 */
class MondayMuyuAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_MONDAY_MUYU_REPORT -> {
                MuyuTracker.checkAndDeliverMondayEasterEgg(context, forcePreview = false)
                MuyuTracker.scheduleNextMondayTenAm(context)
            }

            Intent.ACTION_BOOT_COMPLETED -> {
                MuyuTracker.scheduleNextMondayTenAm(context)
                MuyuTracker.checkAndDeliverMondayEasterEgg(context, forcePreview = false)
            }
        }
    }

    companion object {
        const val ACTION_MONDAY_MUYU_REPORT =
            "com.folotoy.passportrecorder.action.MONDAY_MUYU_REPORT"
    }
}
