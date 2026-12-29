package com.tarkovdrops.auto.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.tarkovdrops.auto.data.AppPrefs
import com.tarkovdrops.auto.data.CampaignScheduleParser

/**
 * Schedules zero-battery OS-level AlarmManager wakeups so the app can automatically
 * start watching when a new Drops day/campaign begins even while the app is completely closed.
 */
object AutoWakeScheduler {

    const val ACTION_AUTO_WAKE = "com.tarkovdrops.auto.ACTION_AUTO_WAKE"

    private const val REQUEST_CODE_WAKE = 4101
    private const val CAMPAIGN_ROLLOVER_BUFFER_MS = 4 * 60 * 1000L // +4m after end (e.g. 23:59 -> 00:03)
    private const val PERIODIC_STANDBY_INTERVAL_MS = 60 * 60 * 1000L // 1h standby check when no end time is known
    private const val MIN_DELAY_MS = 3 * 60 * 1000L

    fun scheduleSmartNextWake(context: Context, reasonOverride: String? = null): Long {
        val prefs = AppPrefs(context)
        if (!prefs.autoWakeEnabled) {
            cancel(context)
            return 0L
        }

        val now = System.currentTimeMillis()
        val knownEnd = prefs.knownCampaignEndMs
        val (triggerAtMs, reason) = if (knownEnd > now + 60_000L) {
            val rolloverWake = knownEnd + CAMPAIGN_ROLLOVER_BUFFER_MS
            // If campaign end is > 24h away (e.g. only Sub Reward end date seen), still check in 2h
            val maxGap = 24 * 60 * 60 * 1000L
            if (rolloverWake - now <= maxGap) {
                rolloverWake to (reasonOverride ?: "캠페인 갱신 직후")
            } else {
                (now + PERIODIC_STANDBY_INTERVAL_MS) to (reasonOverride ?: "주기 확인 (1시간)")
            }
        } else {
            (now + PERIODIC_STANDBY_INTERVAL_MS) to (reasonOverride ?: "주기 확인 (1시간)")
        }

        val safeTrigger = maxOf(triggerAtMs, now + MIN_DELAY_MS)
        scheduleExactOrIdle(context, safeTrigger)
        prefs.nextAutoWakeMs = safeTrigger
        prefs.nextAutoWakeReason = reason
        return safeTrigger
    }

    fun restoreSavedScheduleIfEnabled(context: Context) {
        val prefs = AppPrefs(context)
        if (!prefs.autoWakeEnabled) {
            cancel(context)
            return
        }
        val now = System.currentTimeMillis()
        val saved = prefs.nextAutoWakeMs
        if (saved > now + 60_000L) {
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
            return "켜짐 · 예약 대기 중"
        }
        val whenStr = CampaignScheduleParser.formatShortDateTime(ts)
        val reason = prefs.nextAutoWakeReason.ifBlank { "자동 확인" }
        return "다음 기상 $whenStr ($reason)"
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
