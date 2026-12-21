package com.creeperof.blink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.creeperof.blink.MainActivity
import com.creeperof.blink.R
import com.creeperof.blink.data.AppSettingsStore
import java.io.File

/**
 * Resident foreground guardian service keeping Blink alive in background when the user enables
 * "允许后台常驻" (`allowBackgroundResident`), holding a low-power Wi-Fi lock and orchestrating
 * boot / app-launch restoration of LAN File Share and Clipboard Sync.
 */
class BlinkResidentService : Service() {
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Blink 后台常驻服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 Blink 在后台常驻响应局域网文件共享与剪贴板同步"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
        acquireWifiKeepAlive()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notif = buildOngoingNotification(this)
        lastRenderedSubtitle = computeSubtitle()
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
        lastRenderedSubtitle = null
        releaseWifiKeepAlive()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    private fun acquireWifiKeepAlive() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "blink:resident_keepalive").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWifiKeepAlive() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    companion object {
        private const val CHANNEL_ID = "blink_resident_keepalive"
        private const val BOOT_PROMPT_CHANNEL_ID = "blink_boot_prompt"
        internal const val NOTIFICATION_ID = 52440
        private const val BOOT_PROMPT_NOTIFICATION_ID = 52449

        @Volatile
        private var isForegroundActive: Boolean = false

        @Volatile
        private var lastRenderedSubtitle: String? = null

        internal fun computeSubtitle(): String {
            val shareOn = PhoneShareManager.state.value.isRunning
            val clipOn = ClipboardSyncManager.state.value.isRunning
            val activeParts = buildList {
                if (shareOn) add("局域网文件共享:${PhoneShareManager.state.value.port}")
                if (clipOn) add("剪贴板同步:${ClipboardSyncManager.state.value.port}")
            }
            return if (activeParts.isNotEmpty()) {
                "常驻运行中 · ${activeParts.joinToString(" · ")}"
            } else {
                "后台常驻守护中 · 随时响应局域网连接"
            }
        }

        private fun buildOngoingNotification(context: Context): Notification {
            val appCtx = context.applicationContext
            val openPi = PendingIntent.getActivity(
                appCtx,
                0,
                Intent(appCtx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Blink 后台常驻")
                .setContentText(computeSubtitle())
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .build()
        }

        fun syncResidentState(context: Context) {
            val appCtx = context.applicationContext
            val enabled = AppSettingsStore(appCtx).allowBackgroundResident
            if (enabled) {
                runCatching {
                    val intent = Intent(appCtx, BlinkResidentService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appCtx.startForegroundService(intent)
                    } else {
                        appCtx.startService(intent)
                    }
                }
            } else {
                runCatching {
                    appCtx.stopService(Intent(appCtx, BlinkResidentService::class.java))
                }
            }
        }

        fun refreshIfRunning(context: Context) {
            val appCtx = context.applicationContext
            if (!AppSettingsStore(appCtx).allowBackgroundResident) return
            val subtitle = computeSubtitle()
            if (isForegroundActive && subtitle == lastRenderedSubtitle) return
            runCatching {
                if (isForegroundActive) {
                    val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
                    lastRenderedSubtitle = subtitle
                    nm.notify(NOTIFICATION_ID, buildOngoingNotification(appCtx))
                } else {
                    appCtx.startService(Intent(appCtx, BlinkResidentService::class.java))
                }
            }
        }

        /**
         * Restores background resident service, LAN File Share, and Clipboard Sync according to
         * the user's persisted preferences. If invoked at boot on Android 15+ without battery
         * exemption and OS blocks direct FGS launch, degrades gracefully to a 1-tap notification.
         */
        fun restoreSavedBackgroundServices(context: Context, fromBoot: Boolean) {
            val appCtx = context.applicationContext
            val settings = AppSettingsStore(appCtx)
            if (fromBoot && !settings.bootAutoStart) return

            val wantResident = settings.allowBackgroundResident
            val wantClip = settings.clipboardSyncEnabled
            val wantShare = settings.phoneShareEnabled
            if (!wantResident && !wantClip && !wantShare) return

            var blockedByOs = false

            if (wantResident) {
                runCatching {
                    val intent = Intent(appCtx, BlinkResidentService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appCtx.startForegroundService(intent)
                    } else {
                        appCtx.startService(intent)
                    }
                }.onFailure { blockedByOs = true }
            }

            if (wantClip && !ClipboardSyncManager.state.value.isRunning) {
                runCatching {
                    ClipboardSyncManager.start(
                        context = appCtx,
                        roomKey = settings.clipboardRoomKey,
                        port = settings.clipboardPort,
                        persistPreference = false
                    )
                }.onFailure { blockedByOs = true }
            }

            if (wantShare && !PhoneShareManager.state.value.isRunning) {
                runCatching {
                    val rootDir = File(settings.phoneShareRootPath)
                    if (!settings.phoneShareRequireAuth || settings.phoneSharePassword.isNotEmpty()) {
                        PhoneShareManager.start(
                            context = appCtx,
                            port = settings.phoneSharePort,
                            rootDir = rootDir,
                            readOnly = settings.phoneShareReadOnly,
                            requireAuth = settings.phoneShareRequireAuth,
                            username = settings.phoneShareUsername,
                            password = settings.phoneSharePassword,
                            persistPreference = false
                        )
                    }
                }.onFailure { blockedByOs = true }
            }

            if (fromBoot && blockedByOs) {
                postBootResumeFallbackNotification(appCtx)
            }
        }

        private fun postBootResumeFallbackNotification(ctx: Context) {
            runCatching {
                val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        BOOT_PROMPT_CHANNEL_ID,
                        "Blink 开机自启恢复",
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                    nm.createNotificationChannel(ch)
                }
                val openPi = PendingIntent.getActivity(
                    ctx,
                    99,
                    Intent(ctx, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(ctx, BOOT_PROMPT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("Blink 开机自启已就绪")
                    .setContentText("点击一键恢复局域网文件共享与剪贴板同步（开启电池无限制后可静默自启）")
                    .setContentIntent(openPi)
                    .setAutoCancel(true)
                    .build()
                nm.notify(BOOT_PROMPT_NOTIFICATION_ID, notif)
            }
        }

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
        }

        fun requestIgnoreBatteryOptimizations(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            if (isIgnoringBatteryOptimizations(context)) return
            val direct = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(direct) }.isFailure) {
                val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(fallback) }
            }
        }

        fun openAppSystemSettings(context: Context) {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
