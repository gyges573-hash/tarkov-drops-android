package com.tarkovdrops.auto.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.tarkovdrops.auto.data.AppPrefs
import com.tarkovdrops.auto.data.DropsStateRepository
import com.tarkovdrops.auto.webview.TwitchConfig

class DropsWakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val prefs = AppPrefs(context)

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (prefs.autoWakeEnabled) {
                    AutoWakeScheduler.restoreSavedScheduleIfEnabled(context)
                }
            }
            AutoWakeScheduler.ACTION_AUTO_WAKE -> {
                if (!prefs.autoWakeEnabled) return
                if (!TwitchConfig.isLoggedIn()) {
                    // Reschedule later in case user logs back in
                    AutoWakeScheduler.scheduleSmartNextWake(context, "로그인 대기")
                    return
                }
                val svcIntent = Intent(context, DropsForegroundService::class.java).apply {
                    this.action = DropsForegroundService.ACTION_AUTO_WAKE_CHECK
                }
                try {
                    ContextCompat.startForegroundService(context, svcIntent)
                } catch (_: Exception) {
                    DropsStateRepository.log("백그라운드 자동 기상 제한됨 · 배터리 최적화 해제 확인 필요")
                    AutoWakeScheduler.scheduleSmartNextWake(context, "재시도 예약")
                }
            }
        }
    }
}
