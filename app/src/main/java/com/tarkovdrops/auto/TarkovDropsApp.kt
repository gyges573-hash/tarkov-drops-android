package com.tarkovdrops.auto

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class TarkovDropsApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return

            // Remove legacy IMPORTANCE_LOW channel that Samsung One UI / Android 14 minimized
            nm.deleteNotificationChannel(LEGACY_CHANNEL_SERVICE)

            // IMPORTANCE_DEFAULT + silent sound/vibration guarantees immediate top-shade & status-bar visibility without noise
            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                "드롭스 실시간 작동 상태",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "현재 시청 채널·진행률·대기 상태를 상단 알림창에 표시합니다."
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }

            val alertChannel = NotificationChannel(
                CHANNEL_ALERTS,
                "드롭스 시작 및 수령 알림",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "드롭스 시작 감지, 자동 수령 완료, 재로그인 필요 알림을 표시합니다."
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }

            nm.createNotificationChannel(serviceChannel)
            nm.createNotificationChannel(alertChannel)
        }
    }

    companion object {
        private const val LEGACY_CHANNEL_SERVICE = "tarkov_drops_service"
        const val CHANNEL_SERVICE = "tarkov_drops_service_v2"
        const val CHANNEL_ALERTS = "tarkov_drops_alerts"
    }
}
