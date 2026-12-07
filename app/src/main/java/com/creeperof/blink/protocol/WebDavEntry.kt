package com.creeperof.blink.protocol

data class WebDavEntry(
    val name: String,
    val remotePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long = 0L
) {
    val extension: String
        get() = name.substringAfterLast('.', "").lowercase()

    val isImage: Boolean
        get() = !isDirectory && extension in IMAGE_EXTENSIONS

    val isVideo: Boolean
        get() = !isDirectory && extension in VIDEO_EXTENSIONS

    val isAudio: Boolean
        get() = !isDirectory && extension in AUDIO_EXTENSIONS

    companion object {
        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "avif")
        val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "flv", "3gp")
        val AUDIO_EXTENSIONS = setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus")
    }
}
