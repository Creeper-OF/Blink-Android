package com.creeperof.blink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.creeperof.blink.R
import com.creeperof.blink.protocol.BlinkLocalWebDavServer
import com.creeperof.blink.protocol.LanNetworkUtils
import com.creeperof.blink.protocol.PhoneShareConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class PhoneShareState(
    val isRunning: Boolean = false,
    val ip: String = "",
    val port: Int = 52440,
    val readOnly: Boolean = false,
    val requireAuth: Boolean = false,
    val username: String = "blink",
    val password: String = "",
    val error: String? = null
) {
    val davUrl: String get() = if (ip.isNotEmpty()) "http://$ip:$port/dav/" else ""
}

object PhoneShareManager {
    private val _state = MutableStateFlow(PhoneShareState())
    val state: StateFlow<PhoneShareState> = _state.asStateFlow()
    private var server: BlinkLocalWebDavServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start(
        context: Context,
        port: Int = 52440,
        readOnly: Boolean = false,
        requireAuth: Boolean = false,
        username: String = "blink",
        password: String = ""
    ) {
        stop(context)
        val cfg = PhoneShareConfig(
            rootDir = Environment.getExternalStorageDirectory(),
            shareAlias = "Phone",
            deviceName = Build.MODEL.ifBlank { "Blink-Android" },
            port = port,
            readOnly = readOnly,
            requireAuth = requireAuth,
            username = username,
            password = password,
            deviceId = LanNetworkUtils.getDeviceId(context)
        )
        val srv = BlinkLocalWebDavServer(cfg)
        runCatching { srv.start() }.fold(
            onSuccess = {
                server = srv
                runCatching {
                    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    multicastLock = wm?.createMulticastLock("blink_phone_share")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
                val ip = BlinkLocalWebDavServer.detectLocalLanIp()
                _state.value = PhoneShareState(
                    isRunning = true,
                    ip = ip,
                    port = port,
                    readOnly = readOnly,
                    requireAuth = requireAuth,
                    username = username,
                    password = password
                )
                runCatching {
                    val intent = Intent(context.applicationContext, PhoneShareService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.applicationContext.startForegroundService(intent)
                    } else {
                        context.applicationContext.startService(intent)
                    }
                }
            },
            onFailure = { err ->
                _state.update { it.copy(isRunning = false, error = "启动失败：${err.message}") }
            }
        )
    }

    fun stop(context: Context) {
        runCatching { server?.stop() }
        server = null
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        multicastLock = null
        _state.update { it.copy(isRunning = false, error = null) }
        runCatching {
            context.applicationContext.stopService(Intent(context.applicationContext, PhoneShareService::class.java))
        }
    }
}

class PhoneShareService : Service() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Blink 手机反向共享",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "允许电脑端 Blink 在局域网中发现并挂载手机文件"
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val url = PhoneShareManager.state.value.davUrl.ifEmpty { "局域网 WebDAV 服务" }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Blink 手机共享已开启")
            .setContentText("电脑端 Blink 可直接挂载：$url")
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "blink_phone_share"
        private const val NOTIFICATION_ID = 52441
    }
}
