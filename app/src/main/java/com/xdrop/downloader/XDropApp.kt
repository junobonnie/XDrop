package com.xdrop.downloader

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.xdrop.downloader.core.XAuthManager

class XDropApp : Application() {
    override fun onCreate() {
        super.onCreate()
        XAuthManager.init(this)
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_DOWNLOAD,
                    "다운로드 진행 상태",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "X 미디어 다운로드 진행률 및 완료 알림"
                    setShowBadge(false)
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_PIP,
                    "플로팅 PiP 창",
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = "다른 앱 위에서 X 링크를 붙여넣고 다운로드하는 PiP 미니 창"
                    setShowBadge(false)
                }
            )
        }
    }

    companion object {
        const val CHANNEL_DOWNLOAD = "xdrop_download"
        const val CHANNEL_PIP = "xdrop_pip"
    }
}
