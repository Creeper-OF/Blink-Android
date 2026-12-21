package com.creeperof.blink.data

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * LIFO (Last-In-First-Out) cancellable permit scheduler for remote & video thumbnail pipelines:
 * - Standard `Semaphore` is FIFO, so scrolling rapidly down a 500-photo NAS folder forces currently
 *   visible items at the bottom to wait behind dozens of earlier requests!
 * - `LifoPermitScheduler` always wakes the **most recently visible** (`removeLast()`) request next,
 *   and immediately purges scrolled-off cancelled waiters in-place without wasting a single permit.
 */
class LifoPermitScheduler(private val maxPermits: Int) {
    init {
        require(maxPermits >= 1) { "maxPermits must be >= 1" }
    }

    private val lock = Any()
    private var activePermits = 0
    private val waiters = ArrayDeque<CancellableContinuation<Unit>>()

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire() {
        synchronized(lock) {
            if (activePermits < maxPermits) {
                activePermits++
                return
            }
        }
        suspendCancellableCoroutine<Unit> { cont ->
            synchronized(lock) {
                if (activePermits < maxPermits) {
                    activePermits++
                    cont.resume(Unit)
                    return@suspendCancellableCoroutine
                }
                waiters.addLast(cont)
            }
            cont.invokeOnCancellation {
                synchronized(lock) {
                    waiters.remove(cont)
                }
            }
        }
    }

    private fun release() {
        while (true) {
            val nextToWake: CancellableContinuation<Unit>? = synchronized(lock) {
                if (waiters.isEmpty()) {
                    activePermits = (activePermits - 1).coerceAtLeast(0)
                    null
                } else {
                    // LIFO: wake the newest visible viewport item first!
                    waiters.removeLast()
                }
            }
            if (nextToWake == null) return
            if (nextToWake.isActive) {
                nextToWake.resume(Unit)
                return
            }
            // If `nextToWake` was concurrently cancelled right before resume, loop to pick the next LIFO waiter
        }
    }

    fun activeCount(): Int = synchronized(lock) { activePermits }
    fun queuedCount(): Int = synchronized(lock) { waiters.size }
}

/**
 * Lightweight scroll-velocity fling coordinator:
 * While the user is actively flinging a list/grid at high speed, newly composed items stay on screen
 * for only 1–2 frames before being disposed. Waiting ~65ms during active flings lets Compose cancel
 * transient items BEFORE they ever hit the network or spin up video decoders, while disk-cached
 * thumbnails still render immediately in 0ms!
 */
object ThumbnailScrollCoordinator {
    private const val FLING_QUIET_WINDOW_MS = 95L
    private val lastFastScrollTickMs = AtomicLong(0L)

    fun notifyFastScrollTick(nowMs: Long = System.currentTimeMillis()) {
        lastFastScrollTickMs.set(nowMs)
    }

    suspend fun awaitScrollSettled() {
        var guard = 0
        while (guard < 8) {
            val elapsed = System.currentTimeMillis() - lastFastScrollTickMs.get()
            if (elapsed >= FLING_QUIET_WINDOW_MS) return
            guard++
            delay((FLING_QUIET_WINDOW_MS - elapsed).coerceIn(25L, 70L))
        }
    }
}

/**
 * Pure-Kotlin zero-dependency embedded album cover extractor for `.mp3` (ID3v2.3 / ID3v2.4 `APIC`)
 * and `.flac` (`METADATA_BLOCK_PICTURE` block type 6) from the first 128–256 KB of a file!
 */
object EmbeddedAudioCoverExtractor {

    fun extractCoverImageBytes(headBytes: ByteArray): ByteArray? {
        if (headBytes.size < 16) return null
        // 1. ID3v2 header ("ID3")
        if (headBytes[0] == 'I'.code.toByte() &&
            headBytes[1] == 'D'.code.toByte() &&
            headBytes[2] == '3'.code.toByte()
        ) {
            return extractId3v2Apic(headBytes)
        }
        // 2. Native FLAC stream ("fLaC")
        if (headBytes[0] == 'f'.code.toByte() &&
            headBytes[1] == 'L'.code.toByte() &&
            headBytes[2] == 'a'.code.toByte() &&
            headBytes[3] == 'C'.code.toByte()
        ) {
            return extractFlacPicture(headBytes)
        }
        return null
    }

    private fun extractId3v2Apic(buf: ByteArray): ByteArray? {
        if (buf.size < 14) return null
        val version = buf[3].toInt() and 0xFF // 3 = ID3v2.3, 4 = ID3v2.4
        if (version != 3 && version != 4) return null
        val flags = buf[5].toInt() and 0xFF
        val tagSize = readSynchsafeInt(buf, 6)
        val limit = minOf(buf.size, 10 + tagSize)
        var pos = 10

        // Skip optional extended header
        if ((flags and 0x40) != 0) {
            if (pos + 4 > limit) return null
            val extSize = if (version == 4) readSynchsafeInt(buf, pos) else readBigEndianInt(buf, pos)
            pos += if (version == 4) extSize else (extSize + 4)
        }

        while (pos + 10 <= limit) {
            val id0 = buf[pos].toInt() and 0xFF
            if (id0 == 0) break // Padding reached
            val frameId = String(buf, pos, 4, Charsets.ISO_8859_1)
            val frameSize = if (version == 4) readSynchsafeInt(buf, pos + 4) else readBigEndianInt(buf, pos + 4)
            val frameFlags2 = buf[pos + 9].toInt() and 0xFF
            pos += 10
            if (frameSize <= 0) break

            if (frameId == "APIC") {
                val frameEnd = minOf(limit, pos + frameSize)
                // If unsynchronisation or data-length indicator is set on ID3v2.4 frame, skip 4-byte len if present
                var dataStart = pos
                if (version == 4 && (frameFlags2 and 0x01) != 0) {
                    dataStart += 4
                }
                val extracted = parseApicPayload(buf, dataStart, frameEnd)
                if (extracted != null) return extracted
            }
            pos += frameSize
        }
        return null
    }

    private fun parseApicPayload(buf: ByteArray, start: Int, end: Int): ByteArray? {
        if (start + 4 >= end) return null
        val encoding = buf[start].toInt() and 0xFF
        var p = start + 1
        // Null-terminated ASCII MIME type
        while (p < end && buf[p].toInt() != 0) p++
        p++ // skip MIME NUL
        if (p >= end) return null
        p++ // skip picture type byte (1 byte)
        if (p >= end) return null

        // Skip description string terminated according to text encoding (0/3 = single NUL, 1/2 = UTF-16 double NUL)
        if (encoding == 1 || encoding == 2) {
            while (p + 1 < end) {
                if (buf[p].toInt() == 0 && buf[p + 1].toInt() == 0) {
                    p += 2
                    break
                }
                p += 2
            }
        } else {
            while (p < end && buf[p].toInt() != 0) p++
            p++
        }
        // Fallback magic-byte scan in case a non-compliant tag omitted description NUL accurately
        val imgStart = locateImageMagic(buf, p.coerceAtLeast(start + 2), end) ?: p
        if (imgStart >= end || end - imgStart < 32) return null
        return buf.copyOfRange(imgStart, end)
    }

    private fun extractFlacPicture(buf: ByteArray): ByteArray? {
        var pos = 4
        while (pos + 4 <= buf.size) {
            val header = buf[pos].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val blockLen = ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                (buf[pos + 3].toInt() and 0xFF)
            pos += 4
            if (blockLen < 0) return null

            if (blockType == 6) {
                val blockEnd = minOf(buf.size, pos + blockLen)
                var p = pos + 4 // skip picture type (uint32)
                if (p + 4 > blockEnd) return null
                val mimeLen = readBigEndianInt(buf, p)
                p += 4 + mimeLen
                if (p + 4 > blockEnd) return null
                val descLen = readBigEndianInt(buf, p)
                p += 4 + descLen
                // Skip width, height, color depth, colors used (4 * 4 = 16 bytes)
                p += 16
                if (p + 4 > blockEnd) return null
                val dataLen = readBigEndianInt(buf, p)
                p += 4
                if (dataLen <= 32 || p >= blockEnd) return null
                val actualEnd = minOf(blockEnd, p + dataLen)
                if (actualEnd - p < 32) return null
                return buf.copyOfRange(p, actualEnd)
            }
            if (isLast) break
            pos += blockLen
        }
        return null
    }

    private fun locateImageMagic(buf: ByteArray, from: Int, end: Int): Int? {
        val searchLimit = minOf(end - 4, from + 256)
        for (i in from..searchLimit) {
            val b0 = buf[i].toInt() and 0xFF
            val b1 = buf[i + 1].toInt() and 0xFF
            val b2 = buf[i + 2].toInt() and 0xFF
            // JPEG SOI: FF D8 FF
            if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return i
            // PNG Signature: 89 50 4E 47
            if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && (buf[i + 3].toInt() and 0xFF) == 0x47) return i
        }
        return null
    }

    private fun readSynchsafeInt(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0x7F) shl 21) or
            ((buf[offset + 1].toInt() and 0x7F) shl 14) or
            ((buf[offset + 2].toInt() and 0x7F) shl 7) or
            (buf[offset + 3].toInt() and 0x7F)
    }

    private fun readBigEndianInt(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }
}
