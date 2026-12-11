package com.creeperof.blink.data

import com.creeperof.blink.protocol.LanPeer

enum class TransferDirection {
    DOWNLOAD,
    UPLOAD,
    LOCAL
}

enum class TransferStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class TransferTask(
    val id: String,
    val fileName: String,
    val direction: TransferDirection,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = -1L,
    val status: TransferStatus = TransferStatus.RUNNING,
    val errorMessage: String? = null,
    val destinationLabel: String = "",
    val locateLocalPath: String? = null,
    val locateRemotePeer: LanPeer? = null,
    val locateRemotePath: String? = null
) {
    val progress: Float
        get() = if (totalBytes > 0L) {
            (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            if (status == TransferStatus.COMPLETED) 1f else 0f
        }

    val canLocate: Boolean
        get() = status == TransferStatus.COMPLETED &&
            (!locateLocalPath.isNullOrBlank() || (locateRemotePeer != null && !locateRemotePath.isNullOrBlank()))
}
