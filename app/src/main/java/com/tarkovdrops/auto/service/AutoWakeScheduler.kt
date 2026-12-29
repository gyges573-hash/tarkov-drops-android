package com.tarkovdrops.auto.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.tarkovdrops.auto.data.AppPrefs
import com.tarkovdrops.auto.data.CampaignScheduleParser
import java.util.Calendar
import java.util.TimeZone

/**
 * Schedules zero-battery OS-level AlarmManager wakeups aligned to Twitch's exact :00 / :30
 * Drops rollover schedule — waking at :01 and :31 of every hour (00:01, 00:31, 01:01, 01:31, ...).
 */
object AutoWakeScheduler {

    const val ACTION_AUTO_WAKE = "com.tarkovdrops.auto.ACTION_AUTO_WAKE"

    private const val REQUEST_CODE_WAKE = 4101

    /**
     * Computes the next :01 or :31 clock-aligned wake timestamp strictly after [nowMs].
     * Examples:
     *  - 00:00:10 -> 00:01:00
     *  - 00:01:00 -> 00:31:00
     *  - 00:30:20 -> 00:31:00
     *  - 00:31:00 -> 01:01:00
     *  - 23:31:00 -> next day 00:01:00
     */
    internal fun computeNextHalfHourSlotMs(
        nowMs: Long = System.currentTimeMillis(),
        tz: TimeZone = TimeZone.getDefault()
    ): Long {
        val cal = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val min = cal.get(Calendar.MINUTE)
        when {
            min < 1 -> cal.set(Calendar.MINUTE, 1)
            min < 31 -> cal.set(Calendar.MINUTE, 31)
            else -> {
                cal.add(Calendar.HOUR_OF_DAY, 1)
                cal.set(Calendar.MINUTE, 1)
            }
        }
        // Ensure at least 20 seconds in the future so an alarm firing at 00:00:59 doesn't re-fire instantly
        if (cal.timeInMillis <= nowMs + 20_000L) {
            cal.add(Calendar.MINUTE, 30)
        }
        return cal.timeInMillis
    }

    fun scheduleSmartNextWake(context: Context, reasonOverride: String? = null): Long {
        val prefs = AppPrefs(context)
        if (!prefs.autoWakeEnabled) {
            cancel(context)
            return 0L
        }

        val now = System.currentTimeMillis()
        val triggerAtMs = computeNextHalfHourSlotMs(now)
        val reason = reasonOverride ?: "매시 :01 / :31 자동 확인"

        scheduleExactOrIdle(context, triggerAtMs)
        prefs.nextAutoWakeMs = triggerAtMs
        prefs.nextAutoWakeReason = reason
        return triggerAtMs
    }

    fun restoreSavedScheduleIfEnabled(context: Context) {
        val prefs = AppPrefs(context)
        if (!prefs.autoWakeEnabled) {
            cancel(context)
            return
        }
        val now = System.currentTimeMillis()
        val saved = prefs.nextAutoWakeMs
        if (saved > now + 20_000L) {
            scheduleExactOrIdle(context, saved)
        } else {
            scheduleSmartNextWake(context)
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        am?.cancel(buildWakePendingIntent(context))
        val prefs = AppPrefs(context)
        prefs.nextAutoWakeMs = 0L
        prefs.nextAutoWakeReason = ""
    }

    fun formatScheduleSummary(prefs: AppPrefs): String {
        if (!prefs.autoWakeEnabled) return "꺼짐"
        val ts = prefs.nextAutoWakeMs
        if (ts <= System.currentTimeMillis()) {
            val next = computeNextHalfHourSlotMs()
            return "켜짐 · 다음 ${CampaignScheduleParser.formatShortDateTime(next)} (매시 :01/:31)"
        }
        val whenStr = CampaignScheduleParser.formatShortDateTime(ts)
        return "다음 자동 기상 $whenStr (매시 :01/:31)"
    }

    private fun scheduleExactOrIdle(context: Context, triggerAtMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = buildWakePendingIntent(context)
        try {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        } catch (_: Exception) {
        }
    }

    private fun buildWakePendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, DropsWakeReceiver::class.java).apply {
            action = ACTION_AUTO_WAKE
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_WAKE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
