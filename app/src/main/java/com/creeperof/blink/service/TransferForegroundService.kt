package com.creeperof.blink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.creeperof.blink.R
import com.creeperof.blink.data.TransferDirection
import com.creeperof.blink.data.TransferStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Deduplicates and rate-limits high-frequency transfer progress notifications (e.g. 60 Mbps = ~30
 * 256 KB chunks/sec) so SystemUI and VR headsets (`OculusNotificationListenerService`) receive at
 * most ~2 progress updates/sec and never re-render unchanged integer percentages.
 */
internal object TransferNotificationThrottle {
    const val DEFAULT_MIN_INTERVAL_MS = 500L

    fun shouldNotify(
        prevTitle: String?,
        prevPct: Int,
        prevIndeterminate: Boolean,
        prevAtMs: Long,
        newTitle: String,
        newPct: Int,
        newIndeterminate: Boolean,
        nowMs: Long,
        minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS
    ): Boolean {
        if (prevTitle == null) return true
        if (newTitle != prevTitle || newIndeterminate != prevIndeterminate) return true
        if (newIndeterminate) return false
        val clampedNew = newPct.coerceIn(0, 100)
        if (clampedNew == prevPct) return false
        if (clampedNew == 100) return true
        return (nowMs - prevAtMs) >= minIntervalMs
    }
}

class TransferForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var observerJob: Job? = null

    private var lastTitle: String? = null
    private var lastPct: Int = -1
    private var lastIndeterminate: Boolean = true
    private var lastNotifyElapsedMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val initTitle = lastTitle ?: "Blink 文件传输中..."
        val initPct = if (lastPct >= 0) lastPct else 0
        val notif = buildNotification(initTitle, initPct, lastIndeterminate)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        if (observerJob == null) {
            observerJob = serviceScope.launch {
                TransferManager.tasks.collectLatest { tasks ->
                    val runningList = tasks.filter { it.status == TransferStatus.RUNNING }
                    val active = runningList.firstOrNull()
                    if (active == null) {
                        stopSelf()
                    } else {
                        val verb = when (active.direction) {
                            TransferDirection.DOWNLOAD -> "正在下载"
                            TransferDirection.UPLOAD -> "正在上传"
                            TransferDirection.LOCAL -> "正在处理"
                        }
                        val queueSuffix = if (runningList.size > 1) "（共 ${runningList.size} 项）" else ""
                        val title = "$verb：${active.fileName}$queueSuffix"
                        val pct = (active.progress * 100).toInt().coerceIn(0, 100)
                        val indeterminate = active.totalBytes <= 0
                        val nowMs = SystemClock.elapsedRealtime()
                        if (TransferNotificationThrottle.shouldNotify(
                                prevTitle = lastTitle,
                                prevPct = lastPct,
                                prevIndeterminate = lastIndeterminate,
                                prevAtMs = lastNotifyElapsedMs,
                                newTitle = title,
                                newPct = pct,
                                newIndeterminate = indeterminate,
                                nowMs = nowMs
                            )
                        ) {
                            lastTitle = title
                            lastPct = pct
                            lastIndeterminate = indeterminate
                            lastNotifyElapsedMs = nowMs
                            val nm = getSystemService(NotificationManager::class.java)
                            nm?.notify(
                                NOTIFICATION_ID,
                                buildNotification(title, pct, indeterminate)
                            )
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        lastTitle = null
        lastPct = -1
        lastIndeterminate = true
        lastNotifyElapsedMs = 0L
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Blink 文件传输",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示本地与远端文件复制、移动、压缩及上传下载进度"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, progress: Int, indeterminate: Boolean): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, progress, indeterminate)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "blink_transfers"
        // Distinct from BlinkResidentService (52440), PhoneShareService (52441), and ClipboardSyncService (52442)
        internal const val NOTIFICATION_ID = 52445
    }
}
