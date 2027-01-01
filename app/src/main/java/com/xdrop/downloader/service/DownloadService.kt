package com.xdrop.downloader.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.xdrop.downloader.R
import com.xdrop.downloader.XDropApp
import com.xdrop.downloader.core.DownloadEngine
import com.xdrop.downloader.data.EngineSnapshot
import com.xdrop.downloader.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private lateinit var engine: DownloadEngine
    private var isForegroundStarted = false

    override fun onCreate() {
        super.onCreate()
        engine = DownloadEngine.get(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                engine.cancelAll()
                stopSelfSafe()
                return START_NOT_STICKY
            }
            else -> {
                promoteForeground(engine.snapshot.value)
                startObserving()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ enforces a 6h/day limit for dataSync FGS; stop cleanly instead of crashing.
        engine.cancelAll()
        stopSelfSafe()
    }

    private var lastNotifyAt = 0L

    private fun startObserving() {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            var wasRunning = false
            engine.snapshot.collectLatest { snap ->
                if (snap.isRunning) {
                    val now = System.currentTimeMillis()
                    if (!wasRunning || now - lastNotifyAt >= 700L) {
                        wasRunning = true
                        lastNotifyAt = now
                        updateNotification(snap)
                    }
                } else if (wasRunning) {
                    wasRunning = false
                    lastNotifyAt = 0L
                    showCompletionNotification(snap.statusText)
                    stopSelfSafe()
                }
            }
        }
    }

    private fun promoteForeground(snap: EngineSnapshot) {
        val notification = buildProgressNotification(snap)
        if (!isForegroundStarted) {
            isForegroundStarted = true
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIF_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    startForeground(NOTIF_ID, notification)
                }
            }
        } else {
            runCatching {
                getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification)
            }
        }
    }

    private fun updateNotification(snap: EngineSnapshot) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIF_ID, buildProgressNotification(snap))
        }
    }

    private fun buildProgressNotification(snap: EngineSnapshot): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val total = snap.totalFound
        val done = snap.completedCount + snap.skippedCount + snap.failedCount
        val title = if (snap.isScanning) {
            snap.statusText.ifBlank { "분석 중" }
        } else {
            "다운로드 중 ($done/$total)"
        }
        val text = snap.activeDetail.ifBlank {
            "완료 ${snap.completedCount} · 중복 ${snap.skippedCount} · 실패 ${snap.failedCount}"
        }

        return NotificationCompat.Builder(this, XDropApp.CHANNEL_DOWNLOAD)
            .setSmallIcon(R.drawable.ic_stat_xdrop)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setProgress(
                if (snap.isScanning || total <= 0) 0 else total,
                if (snap.isScanning || total <= 0) 0 else done,
                snap.isScanning || total <= 0
            )
            .addAction(0, "중지", stopIntent)
            .build()
    }

    private fun showCompletionNotification(summary: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, XDropApp.CHANNEL_DOWNLOAD)
            .setSmallIcon(R.drawable.ic_stat_xdrop)
            .setContentTitle("다운로드 완료")
            .setContentText(summary.ifBlank { "완료" })
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        runCatching { nm.notify(NOTIF_COMPLETE_ID, notification) }
    }

    private fun stopSelfSafe() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.xdrop.downloader.action.START"
        const val ACTION_STOP = "com.xdrop.downloader.action.STOP"
        private const val NOTIF_ID = 1001
        private const val NOTIF_COMPLETE_ID = 1002

        fun notifyIdle(context: Context, summary: String) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val openIntent = PendingIntent.getActivity(
                context,
                2,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(context, XDropApp.CHANNEL_DOWNLOAD)
                .setSmallIcon(R.drawable.ic_stat_xdrop)
                .setContentTitle("다운로드 완료")
                .setContentText(summary.ifBlank { "완료" })
                .setAutoCancel(true)
                .setContentIntent(openIntent)
                .build()
            runCatching { nm.notify(NOTIF_COMPLETE_ID, notification) }
        }
    }
}
