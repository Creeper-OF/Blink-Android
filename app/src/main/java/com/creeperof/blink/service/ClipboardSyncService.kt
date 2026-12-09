package com.creeperof.blink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.creeperof.blink.MainActivity
import com.creeperof.blink.R
import java.io.File

class ClipboardSyncService : Service() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Blink 剪贴板同步",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持与电脑端 Blink 的局域网文本及截图剪贴板双向同步"
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHARE_LATEST_IMAGE -> {
                val st = ClipboardSyncManager.state.value
                val path = st.latestReceivedImagePath
                if (!path.isNullOrBlank()) {
                    val shareIntent = ClipboardSyncManager.createShareImageIntent(
                        this,
                        File(path),
                        st.latestReceivedImageMime
                    )
                    if (shareIntent != null) {
                        runCatching { startActivity(shareIntent) }
                    }
                }
            }
            ACTION_SAVE_LATEST_IMAGE -> {
                val st = ClipboardSyncManager.state.value
                val path = st.latestReceivedImagePath
                val saved = if (!path.isNullOrBlank()) {
                    ClipboardSyncManager.saveClipboardImageToGallery(this, File(path))
                } else {
                    null
                }
                Toast.makeText(
                    this,
                    if (saved != null) "已保存至相册 Pictures/Blink/${saved.name}" else "暂存图片已过期或不存在",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val st = ClipboardSyncManager.state.value
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val latestImgFile = st.latestReceivedImagePath?.let { File(it) }?.takeIf { it.isFile }
        val subtitle = if (latestImgFile != null) {
            "收到 ${st.latestReceivedImageSender ?: "电脑"} 截图 (${st.latestReceivedImageDims ?: ""}) · 在线 ${st.onlinePeers.size} 台"
        } else {
            "端口 ${st.port} · 在线 ${st.onlinePeers.size} 台 · 文本与手机截屏自动同步"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Blink 剪贴板同步运行中")
            .setContentText(subtitle)
            .setContentIntent(openAppIntent)
            .setOngoing(true)

        if (latestImgFile != null) {
            val sharePi = PendingIntent.getService(
                this,
                1,
                Intent(this, ClipboardSyncService::class.java).apply { action = ACTION_SHARE_LATEST_IMAGE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val savePi = PendingIntent.getService(
                this,
                2,
                Intent(this, ClipboardSyncService::class.java).apply { action = ACTION_SAVE_LATEST_IMAGE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "一键分享", sharePi)
            builder.addAction(0, "存相册", savePi)
        }

        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "blink_clipboard_sync"
        private const val NOTIFICATION_ID = 52442
        const val ACTION_REFRESH_NOTIFICATION = "com.creeperof.blink.action.CLIP_REFRESH_NOTIF"
        const val ACTION_SHARE_LATEST_IMAGE = "com.creeperof.blink.action.CLIP_SHARE_LATEST_IMAGE"
        const val ACTION_SAVE_LATEST_IMAGE = "com.creeperof.blink.action.CLIP_SAVE_LATEST_IMAGE"

        fun notifyStatusChanged(context: Context) {
            if (!ClipboardSyncManager.state.value.isRunning) return
            runCatching {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, ClipboardSyncService::class.java).apply {
                    action = ACTION_REFRESH_NOTIFICATION
                }
                appCtx.startService(intent)
            }
        }
    }
}
