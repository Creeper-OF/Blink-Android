package com.creeperof.blink.data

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
    val destinationLabel: String = ""
) {
    val progress: Float
        get() = if (totalBytes > 0L) {
            (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            if (status == TransferStatus.COMPLETED) 1f else 0f
        }
}
