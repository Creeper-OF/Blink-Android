package com.creeperof.blink.protocol

data class LanPeer(
    val deviceName: String,
    val ip: String,
    val port: Int = 52440,
    val requireAuth: Boolean = true,
    val webDavEnabled: Boolean = true,
    val shareCount: Int = 0,
    val sftpEnabled: Boolean = false,
    val sftpPort: Int = 2222,
    val useHttps: Boolean = false,
    val isManual: Boolean = false
) {
    val id: String get() = "$ip:$port"
    val scheme: String get() = if (useHttps) "https" else "http"
    val baseUrl: String get() = "$scheme://$ip:$port"
}
