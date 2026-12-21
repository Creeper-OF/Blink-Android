package com.creeperof.blink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.creeperof.blink.MainActivity
import com.creeperof.blink.R
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.protocol.BlinkLocalWebDavServer
import com.creeperof.blink.protocol.LanNetworkUtils
import com.creeperof.blink.protocol.PhoneShareConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

data class PhoneShareState(
    val isRunning: Boolean = false,
    val ip: String = "",
    val port: Int = 52440,
    val rootPath: String = Environment.getExternalStorageDirectory().absolutePath,
    val readOnly: Boolean = false,
    val requireAuth: Boolean = false,
    val username: String = "blink",
    val password: String = "",
    val error: String? = null
) {
    val davUrl: String get() = if (ip.isNotEmpty()) "http://$ip:$port/dav/" else ""
    val webUrl: String get() = if (ip.isNotEmpty()) "http://$ip:$port/" else ""
}

object PhoneShareManager {
    private val _state = MutableStateFlow(PhoneShareState())
    val state: StateFlow<PhoneShareState> = _state.asStateFlow()
    private var server: BlinkLocalWebDavServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Suppress("DEPRECATION")
    fun start(
        context: Context,
        port: Int = 52440,
        rootDir: File = Environment.getExternalStorageDirectory(),
        readOnly: Boolean = false,
        requireAuth: Boolean = false,
        username: String = "blink",
        password: String = "",
        persistPreference: Boolean = true
    ): Boolean {
        val appCtx = context.applicationContext
        stopInternal(appCtx)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            _state.update {
                it.copy(
                    isRunning = false,
                    error = "未授予“所有文件访问权限”，请先授权后再开启局域网文件共享"
                )
            }
            return false
        }

        val resolvedRoot = rootDir.takeIf { it.exists() && it.isDirectory }
            ?: Environment.getExternalStorageDirectory()
        val alias = if (resolvedRoot.absolutePath == Environment.getExternalStorageDirectory().absolutePath) {
            "Phone"
        } else {
            resolvedRoot.name.replace('/', '_').replace('\\', '_').ifBlank { "Phone" }
        }
        val cleanUser = username.ifBlank { "blink" }

        val cfg = PhoneShareConfig(
            rootDir = resolvedRoot,
            shareAlias = alias,
            deviceName = Build.MODEL.ifBlank { "Blink-Android" },
            port = port,
            readOnly = readOnly,
            requireAuth = requireAuth,
            username = cleanUser,
            password = password,
            deviceId = LanNetworkUtils.getDeviceId(appCtx),
            onPathsMutated = { paths ->
                if (paths.isNotEmpty()) {
                    runCatching {
                        MediaScannerConnection.scanFile(appCtx, paths.toTypedArray(), null, null)
                    }
                }
            }
        )
        val srv = BlinkLocalWebDavServer(cfg)
        return runCatching { srv.start() }.fold(
            onSuccess = {
                server = srv
                if (persistPreference) {
                    val settings = AppSettingsStore(appCtx)
                    settings.phoneShareEnabled = true
                    settings.phoneSharePort = port
                    settings.phoneShareRootPath = resolvedRoot.absolutePath
                    settings.phoneShareReadOnly = readOnly
                    settings.phoneShareRequireAuth = requireAuth
                    settings.phoneShareUsername = cleanUser
                    settings.phoneSharePassword = password
                }
                runCatching {
                    val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    multicastLock = wm?.createMulticastLock("blink_phone_share_mcast")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm?.createWifiLock(lockMode, "blink:phone_share_wifi")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
                val ip = BlinkLocalWebDavServer.detectLocalLanIp()
                _state.value = PhoneShareState(
                    isRunning = true,
                    ip = ip,
                    port = port,
                    rootPath = resolvedRoot.absolutePath,
                    readOnly = readOnly,
                    requireAuth = requireAuth,
                    username = cleanUser,
                    password = password,
                    error = null
                )
                runCatching {
                    val intent = Intent(appCtx, PhoneShareService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appCtx.startForegroundService(intent)
                    } else {
                        appCtx.startService(intent)
                    }
                }
                BlinkResidentService.refreshIfRunning(appCtx)
                true
            },
            onFailure = { err ->
                _state.update { it.copy(isRunning = false, error = "端口 $port 启动失败：${err.message}") }
                BlinkResidentService.refreshIfRunning(appCtx)
                false
            }
        )
    }

    fun stop(context: Context, persistPreference: Boolean = true) {
        val appCtx = context.applicationContext
        if (persistPreference) {
            AppSettingsStore(appCtx).phoneShareEnabled = false
        }
        stopInternal(appCtx)
        BlinkResidentService.refreshIfRunning(appCtx)
    }

    private fun stopInternal(appCtx: Context) {
        runCatching { server?.stop() }
        server = null
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        multicastLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        _state.update { it.copy(isRunning = false, error = null) }
        runCatching {
            appCtx.stopService(Intent(appCtx, PhoneShareService::class.java))
        }
    }
}

class PhoneShareService : Service() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Blink 局域网文件共享",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "允许电脑端 Blink、资源管理器或浏览器在局域网中发现并访问手机文件"
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        val st = PhoneShareManager.state.value
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val url = st.davUrl.ifEmpty { "端口 ${st.port} WebDAV 服务" }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Blink 局域网文件共享运行中")
            .setContentText("WebDAV：$url（网页直传 ${st.webUrl}）")
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "blink_phone_share"
        internal const val NOTIFICATION_ID = 52441
    }
}
