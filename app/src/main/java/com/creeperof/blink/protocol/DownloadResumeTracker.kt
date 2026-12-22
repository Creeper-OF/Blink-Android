package com.creeperof.blink.protocol

import java.io.File

/**
 * Coordinates safe byte-offset download resumption across WebDAV, SFTP, SMB, and NFS:
 * - Stores `<destDir>/.<destName>.blinktmp` alongside `<destDir>/.<destName>.blinktmp.meta`
 *   containing `remoteTotalBytes|remoteMtimeMs`.
 * - If a multi-GB transfer drops mid-way due to Wi-Fi roam, socket timeout, or task pause/cancel,
 *   the partial `.blinktmp` is preserved on disk (for up to 48 hours) and validated against the
 *   remote file's size and mtime before resuming from `existingBytes`!
 * - If the remote file size or mtime changed since the partial transfer started, discards the
 *   stale `.blinktmp` automatically to guarantee 0-corruption byte integrity.
 */
object DownloadResumeTracker {
    private const val PARTIAL_MAX_AGE_MS = 48L * 3600_000L

    data class ResumeFiles(
        val tempFile: File,
        val metaFile: File
    )

    fun filesFor(destFile: File): ResumeFiles {
        val parent = destFile.parentFile ?: File(".")
        val temp = File(parent, ".${destFile.name}.blinktmp")
        val meta = File(parent, ".${destFile.name}.blinktmp.meta")
        return ResumeFiles(temp, meta)
    }

    fun prepareResumeOffset(
        files: ResumeFiles,
        remoteTotalBytes: Long,
        remoteMtimeMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val temp = files.tempFile
        val meta = files.metaFile
        if (!temp.exists() || !temp.isFile) {
            runCatching { meta.delete() }
            return 0L
        }
        val existingLen = temp.length()
        val ageMs = nowMs - temp.lastModified()
        if (remoteTotalBytes <= 0L || existingLen <= 0L || existingLen >= remoteTotalBytes || ageMs > PARTIAL_MAX_AGE_MS) {
            discard(files)
            writeMeta(meta, remoteTotalBytes, remoteMtimeMs)
            return 0L
        }

        val savedMeta = runCatching { if (meta.isFile) meta.readText(Charsets.UTF_8).trim() else "" }.getOrDefault("")
        if (savedMeta.isNotEmpty()) {
            val parts = savedMeta.split('|')
            val savedTotal = parts.getOrNull(0)?.toLongOrNull() ?: -1L
            val savedMtime = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            val totalMismatch = savedTotal > 0L && savedTotal != remoteTotalBytes
            val mtimeMismatch = savedMtime > 0L && remoteMtimeMs > 0L && savedMtime != remoteMtimeMs
            if (totalMismatch || mtimeMismatch) {
                discard(files)
                writeMeta(meta, remoteTotalBytes, remoteMtimeMs)
                return 0L
            }
        }
        writeMeta(meta, remoteTotalBytes, remoteMtimeMs)
        return existingLen
    }

    fun writeMeta(metaFile: File, remoteTotalBytes: Long, remoteMtimeMs: Long = 0L) {
        if (remoteTotalBytes <= 0L) return
        runCatching {
            metaFile.parentFile?.mkdirs()
            metaFile.writeText("$remoteTotalBytes|$remoteMtimeMs", Charsets.UTF_8)
        }
    }

    fun commitCompleted(files: ResumeFiles, destFile: File) {
        runCatching { files.metaFile.delete() }
        if (destFile.exists()) destFile.delete()
        if (!files.tempFile.renameTo(destFile)) {
            files.tempFile.copyTo(destFile, overwrite = true)
            files.tempFile.delete()
        }
    }

    fun handleFailureCleanup(files: ResumeFiles, remoteTotalBytes: Long) {
        val len = if (files.tempFile.isFile) files.tempFile.length() else 0L
        if (len <= 0L || (remoteTotalBytes > 0L && len >= remoteTotalBytes)) {
            discard(files)
        }
        // Otherwise keep non-empty partial `.blinktmp` + `.meta` on disk for instant resume!
    }

    fun discard(files: ResumeFiles) {
        runCatching { files.tempFile.delete() }
        runCatching { files.metaFile.delete() }
    }
}
