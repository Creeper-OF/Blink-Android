package com.creeperof.blink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.creeperof.blink.MainActivity
import com.creeperof.blink.R
import com.creeperof.blink.ui.ClipboardImageRelayActivity
import java.io.File

class ClipboardSyncService : Service() {
    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannels(this)
        val st = ClipboardSyncManager.state.value
        val notif = buildOngoingNotification(this, st)
        lastRenderedSignature = computeOngoingSignature(st)
        isForegroundActive = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isForegroundActive = false
        lastRenderedSignature = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "blink_clipboard_sync"
        private const val INCOMING_CHANNEL_ID = "blink_clipboard_incoming"
        internal const val NOTIFICATION_ID = 52442
        private const val INCOMING_TEXT_NOTIFICATION_ID = 52443
        private const val INCOMING_IMAGE_NOTIFICATION_ID = 52444
        const val ACTION_REFRESH_NOTIFICATION = "com.creeperof.blink.action.CLIP_REFRESH_NOTIF"

        @Volatile
        private var isForegroundActive: Boolean = false

        @Volatile
        private var lastRenderedSignature: String? = null

        /**
         * Computes a compact visual-content signature for the ongoing notification so steady-state
         * heartbeats or non-visual state updates never re-post identical notifications to SystemUI
         * or Meta Quest Horizon OS `OculusNotificationListenerService`.
         */
        internal fun computeOngoingSignature(st: ClipboardSyncState): String {
            val hasValidImg = !st.latestReceivedImagePath.isNullOrBlank()
            return buildString(96) {
                append(st.port)
                append('|')
                append(st.onlinePeers.size)
                append('|')
                if (hasValidImg) {
                    append(st.latestReceivedImagePath)
                    append('|')
                    append(st.latestReceivedImageSender.orEmpty())
                    append('|')
                    append(st.latestReceivedImageDims.orEmpty())
                }
            }
        }

        private fun buildOngoingNotification(
            context: Context,
            st: ClipboardSyncState = ClipboardSyncManager.state.value
        ): Notification {
            val appCtx = context.applicationContext
            val openAppIntent = PendingIntent.getActivity(
                appCtx,
                0,
                Intent(appCtx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val latestImgFile = st.latestReceivedImagePath?.let { File(it) }?.takeIf { it.isFile }
            val subtitle = if (latestImgFile != null) {
                "最新收到 ${st.latestReceivedImageSender ?: "电脑"} 图片 (${st.latestReceivedImageDims ?: ""}) · 在线 ${st.onlinePeers.size} 台"
            } else {
                "端口 ${st.port} · 在线 ${st.onlinePeers.size} 台 · 文本与截图免点击自动写入剪贴板"
            }

            val builder = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Blink 剪贴板同步运行中")
                .setContentText(subtitle)
                .setContentIntent(openAppIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)

            if (latestImgFile != null) {
                val sharePi = buildRelayPendingIntent(
                    context = appCtx,
                    requestCode = 11,
                    mode = ClipboardImageRelayActivity.MODE_IMAGE_SHARE_OR_OPEN,
                    imagePath = latestImgFile.absolutePath,
                    imageMime = st.latestReceivedImageMime
                )
                val savePi = buildRelayPendingIntent(
                    context = appCtx,
                    requestCode = 12,
                    mode = ClipboardImageRelayActivity.MODE_IMAGE_SAVE_GALLERY,
                    imagePath = latestImgFile.absolutePath,
                    imageMime = st.latestReceivedImageMime
                )
                builder.addAction(0, "分享 / 打开", sharePi)
                builder.addAction(0, "存相册", savePi)
            }

            return builder.build()
        }

        private fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val ongoingChannel = NotificationChannel(
                CHANNEL_ID,
                "Blink 剪贴板同步常驻",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持与电脑端 Blink 的局域网文本及截图剪贴板双向同步"
                setShowBadge(false)
            }
            val incomingChannel = NotificationChannel(
                INCOMING_CHANNEL_ID,
                "Blink 剪贴板接收通知",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "收到电脑剪贴板文本或图片自动写入手机剪贴板后的状态栏提示与快捷分享入口"
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ongoingChannel)
            nm.createNotificationChannel(incomingChannel)
        }

        private fun buildRelayPendingIntent(
            context: Context,
            requestCode: Int,
            mode: String,
            imagePath: String? = null,
            imageMime: String? = null,
            textContent: String? = null
        ): PendingIntent {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, ClipboardImageRelayActivity::class.java).apply {
                putExtra(ClipboardImageRelayActivity.EXTRA_MODE, mode)
                if (!imagePath.isNullOrBlank()) {
                    putExtra(ClipboardImageRelayActivity.EXTRA_IMAGE_PATH, imagePath)
                }
                if (!imageMime.isNullOrBlank()) {
                    putExtra(ClipboardImageRelayActivity.EXTRA_IMAGE_MIME, imageMime)
                }
                if (!textContent.isNullOrEmpty()) {
                    putExtra(ClipboardImageRelayActivity.EXTRA_TEXT_CONTENT, textContent.take(32768))
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                appCtx,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        /**
         * Updates the ongoing notification in-place via `NotificationManager.notify` ONLY when
         * visible notification text/actions actually changed, instead of repeatedly calling
         * `startService()` + `startForeground()` on every LAN heartbeat.
         */
        fun notifyStatusChanged(context: Context) {
            val st = ClipboardSyncManager.state.value
            if (!st.isRunning) return
            val sig = computeOngoingSignature(st)
            if (sig == lastRenderedSignature && isForegroundActive) return
            runCatching {
                val appCtx = context.applicationContext
                if (isForegroundActive) {
                    ensureChannels(appCtx)
                    val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
                    lastRenderedSignature = sig
                    nm.notify(NOTIFICATION_ID, buildOngoingNotification(appCtx, st))
                } else {
                    val intent = Intent(appCtx, ClipboardSyncService::class.java).apply {
                        action = ACTION_REFRESH_NOTIFICATION
                    }
                    appCtx.startService(intent)
                }
            }
        }

        fun postIncomingTextNotification(context: Context, senderName: String, text: String) {
            runCatching {
                val appCtx = context.applicationContext
                ensureChannels(appCtx)
                val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
                val sender = senderName.ifBlank { "电脑" }
                val oneLine = text.replace(Regex("\\s+"), " ").trim()
                val shortPreview = if (oneLine.length > 72) "${oneLine.take(72)}…" else oneLine
                val expandedPreview = if (text.length > 360) "${text.take(360)}…" else text

                val clickPi = buildRelayPendingIntent(
                    context = appCtx,
                    requestCode = 52443,
                    mode = ClipboardImageRelayActivity.MODE_TEXT_CHOOSER,
                    textContent = text
                )

                val notif = NotificationCompat.Builder(appCtx, INCOMING_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("已自动写入手机剪贴板（来自 $sender）")
                    .setContentText(shortPreview.ifEmpty { "可直接粘贴使用" })
                    .setStyle(
                        NotificationCompat.BigTextStyle()
                            .bigText("$expandedPreview\n\n已直接粘入手机自带剪贴板，点击通知可快速发送到其他软件")
                    )
                    .setContentIntent(clickPi)
                    .setAutoCancel(true)
                    .setSilent(true)
                    .build()

                nm.notify(INCOMING_TEXT_NOTIFICATION_ID, notif)
            }
        }

        fun postIncomingImageNotification(
            context: Context,
            senderName: String,
            imageFile: File,
            mimeType: String,
            width: Int,
            height: Int
        ) {
            runCatching {
                val appCtx = context.applicationContext
                ensureChannels(appCtx)
                val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
                val sender = senderName.ifBlank { "电脑" }
                val path = imageFile.absolutePath

                val shareOrOpenPi = buildRelayPendingIntent(
                    context = appCtx,
                    requestCode = 52444,
                    mode = ClipboardImageRelayActivity.MODE_IMAGE_SHARE_OR_OPEN,
                    imagePath = path,
                    imageMime = mimeType
                )
                val openOnlyPi = buildRelayPendingIntent(
                    context = appCtx,
                    requestCode = 52446,
                    mode = ClipboardImageRelayActivity.MODE_IMAGE_OPEN_ONLY,
                    imagePath = path,
                    imageMime = mimeType
                )
                val saveGalleryPi = buildRelayPendingIntent(
                    context = appCtx,
                    requestCode = 52447,
                    mode = ClipboardImageRelayActivity.MODE_IMAGE_SAVE_GALLERY,
                    imagePath = path,
                    imageMime = mimeType
                )

                val previewBitmap = decodeNotificationPreviewBitmap(imageFile)
                val builder = NotificationCompat.Builder(appCtx, INCOMING_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("图片已写入剪贴板 · 点击选择发送位置")
                    .setContentText("来自 $sender (${width}×${height}) · 点击分享到或选择打开软件")
                    .setContentIntent(shareOrOpenPi)
                    .setAutoCancel(true)
                    .setSilent(true)
                    .addAction(0, "分享到 / 发送", shareOrOpenPi)
                    .addAction(0, "打开到软件", openOnlyPi)
                    .addAction(0, "存相册", saveGalleryPi)

                if (previewBitmap != null) {
                    builder.setLargeIcon(previewBitmap)
                    builder.setStyle(
                        NotificationCompat.BigPictureStyle()
                            .bigPicture(previewBitmap)
                            .bigLargeIcon(null as Bitmap?)
                            .setSummaryText("已自动写入手机剪贴板 · 点击选择分享到或用什么软件打开")
                    )
                }

                nm.notify(INCOMING_IMAGE_NOTIFICATION_ID, builder.build())
            }
        }

        private fun decodeNotificationPreviewBitmap(file: File): Bitmap? {
            return runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                val w = bounds.outWidth
                val h = bounds.outHeight
                if (w <= 0 || h <= 0) return null
                var sample = 1
                while ((w / sample) > 1024 || (h / sample) > 1024) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }.getOrNull()
        }
    }
}
