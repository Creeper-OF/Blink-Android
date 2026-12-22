package com.creeperof.blink.protocol

enum class RemoteProtocol(val label: String) {
    WEBDAV("WebDAV"),
    SFTP("SFTP"),
    SMB("SMB"),
    NFS("NFS")
}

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
    val isManual: Boolean = false,
    val protocol: RemoteProtocol = RemoteProtocol.WEBDAV,
    val basePath: String = "",
    val deviceId: String = "",
    val allowSelfSigned: Boolean = false
) {
    val id: String get() = "${protocol.name.lowercase()}:$ip:$port:${basePath.trim('/')}"
    val scheme: String get() = if (useHttps) "https" else "http"
    val baseUrl: String get() = "$scheme://$ip:$port${basePath.trimEnd('/')}"

    fun isVirtualShareRoot(remotePath: String): Boolean {
        if (protocol == RemoteProtocol.SFTP) return false
        if (basePath.isNotBlank()) return false
        return remotePath.trimEnd('/').ifEmpty { "/" } == "/"
    }
}
