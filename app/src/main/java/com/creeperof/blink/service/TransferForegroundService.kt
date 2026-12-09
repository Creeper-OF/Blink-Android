package com.creeperof.blink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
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

class TransferForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var observerJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notif = buildNotification("Blink 文件传输中...", 0, true)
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
                        val pct = (active.progress * 100).toInt()
                        val nm = getSystemService(NotificationManager::class.java)
                        nm?.notify(
                            NOTIFICATION_ID,
                            buildNotification("$verb：${active.fileName}$queueSuffix", pct, active.totalBytes <= 0)
                        )
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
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
            .setProgress(100, progress, indeterminate)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "blink_transfers"
        private const val NOTIFICATION_ID = 52440
    }
}
