package com.creeperof.blink.data

import android.media.MediaDataSource
import com.creeperof.blink.protocol.BlinkNfsClient
import com.creeperof.blink.protocol.BlinkSftpClient
import com.creeperof.blink.protocol.BlinkSmbClient
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.SftpSessionLane
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import java.io.IOException
import java.util.EnumSet
import java.util.LinkedHashMap

/**
 * Direct random-access Android [MediaDataSource] for remote video thumbnail extraction (`v0.9.8`):
 *
 * Eliminates the 5–8 loopback HTTP Range connection/teardown storms caused by Stagefright's
 * `MediaMetadataRetriever.setDataSource(httpUrl)`!
 * - Serves Stagefright `readAt(position, buffer, offset, size)` directly from `256 KB` page-aligned
 *   in-memory blocks (`BLOCK_BYTES = 256 * 1024`, up to `MAX_CACHED_BLOCKS = 12` per active decode).
 * - Bidirectionally shares & warms `RemoteStreamProxyServer`'s `16 MiB` Head (`128 KB`) / Tail (`512 KB`)
 *   `HotMediaSlice` cache so tapping any video whose thumbnail was extracted opens in `0ms` from RAM!
 * - Reuses warm pooled SFTP `CONTROL` `ChannelSftp` (`0` channel open/close handshakes!) and holds
 *   at most one SMB `File` handle for the duration of frame extraction.
 * - Immediately throws `IOException` (`0ms` preemption) when `VideoPlaybackCoordinator.isPlaybackActive`
 *   becomes `true` so active video playback never waits on a background frame decode.
 */
class RemoteBlockMediaDataSource(
    private val peer: LanPeer,
    private val remotePath: String,
    private val totalSizeBytes: Long,
    private val credentials: PeerCredentials?,
    private val blockSize: Int = DEFAULT_BLOCK_BYTES,
    private val maxCachedBlocks: Int = DEFAULT_MAX_CACHED_BLOCKS,
    private val checkPreempted: () -> Boolean = { VideoPlaybackCoordinator.isPlaybackActive },
    private val customBlockFetcher: ((offset: Long, length: Int) -> ByteArray?)? = null
) : MediaDataSource() {

    init {
        require(totalSizeBytes > 0L) { "totalSizeBytes must be > 0" }
        require(blockSize >= 4096) { "blockSize must be >= 4096" }
    }

    private val ioLock = Any()
    @Volatile private var closed = false
    private var networkBlockFetchCount = 0

    private val hotToken: String = RemoteStreamProxyServer.computeDeterministicToken(peer, remotePath, credentials)
    private var openSmbFile: com.hierynomus.smbj.share.File? = null

    private val blockCache = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean {
            return size > maxCachedBlocks
        }
    }

    fun fetchedBlockCountForTest(): Int = synchronized(ioLock) { networkBlockFetchCount }

    override fun getSize(): Long = totalSizeBytes

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position < 0L || offset < 0 || size < 0 || offset + size > buffer.size) {
            throw IndexOutOfBoundsException("Invalid readAt(pos=$position, off=$offset, size=$size, buf=${buffer.size})")
        }
        if (position >= totalSizeBytes) return -1
        if (closed || checkPreempted()) {
            throw IOException("Remote video thumbnail readAt preempted or closed")
        }

        val maxReadable = minOf(size.toLong(), totalSizeBytes - position).toInt()
        var dstPos = offset
        var curFilePos = position
        var remaining = maxReadable
        var totalCopied = 0

        synchronized(ioLock) {
            while (remaining > 0) {
                if (closed || checkPreempted()) {
                    throw IOException("Remote video thumbnail readAt preempted")
                }

                // 1. Check shared RemoteStreamProxyServer Head/Tail Hot RAM Cache first (0ms, 0 network I/O!)
                val hotServed = tryCopyFromSharedHotCacheLocked(curFilePos, buffer, dstPos, remaining)
                if (hotServed > 0) {
                    curFilePos += hotServed.toLong()
                    dstPos += hotServed
                    remaining -= hotServed
                    totalCopied += hotServed
                    continue
                }

                // 2. Fetch or reuse 256 KB page-aligned block
                val blockIndex = curFilePos / blockSize.toLong()
                val blockStart = blockIndex * blockSize.toLong()
                val expectedBlockLen = minOf(blockSize.toLong(), totalSizeBytes - blockStart).toInt()
                if (expectedBlockLen <= 0) break

                var blockBytes = blockCache[blockIndex]
                if (blockBytes == null) {
                    blockBytes = fetchAlignedBlockLocked(blockStart, expectedBlockLen)
                        ?: throw IOException("Failed to fetch remote video block at offset=$blockStart")
                    if (blockBytes.isEmpty()) break
                    blockCache[blockIndex] = blockBytes
                    warmSharedHotCacheIfApplicableLocked(blockStart, blockBytes)
                }

                val inBlockOffset = (curFilePos - blockStart).toInt()
                if (inBlockOffset >= blockBytes.size) break
                val copyLen = minOf(remaining, blockBytes.size - inBlockOffset)
                System.arraycopy(blockBytes, inBlockOffset, buffer, dstPos, copyLen)

                curFilePos += copyLen.toLong()
                dstPos += copyLen
                remaining -= copyLen
                totalCopied += copyLen

                // Short read at EOF
                if (blockBytes.size < expectedBlockLen && curFilePos >= blockStart + blockBytes.size) {
                    break
                }
            }
        }

        return if (totalCopied == 0 && position >= totalSizeBytes) -1 else if (totalCopied == 0) -1 else totalCopied
    }

    private fun tryCopyFromSharedHotCacheLocked(
        filePos: Long,
        dst: ByteArray,
        dstOffset: Int,
        maxLen: Int
    ): Int {
        val hot = RemoteStreamProxyServer.peekHotSliceByToken(hotToken) ?: return 0
        val head = hot.headBytes
        if (head != null && filePos >= 0L && filePos < head.size.toLong()) {
            val s = filePos.toInt()
            val copyLen = minOf(maxLen, head.size - s)
            if (copyLen > 0) {
                System.arraycopy(head, s, dst, dstOffset, copyLen)
                return copyLen
            }
        }
        val tail = hot.tailBytes
        val tailStart = hot.tailStartOffset
        if (tail != null && tailStart >= 0L &&
            filePos >= tailStart &&
            filePos < tailStart + tail.size.toLong()
        ) {
            val s = (filePos - tailStart).toInt()
            val copyLen = minOf(maxLen, tail.size - s)
            if (copyLen > 0) {
                System.arraycopy(tail, s, dst, dstOffset, copyLen)
                return copyLen
            }
        }
        return 0
    }

    private fun warmSharedHotCacheIfApplicableLocked(blockStart: Long, blockBytes: ByteArray) {
        if (blockStart == 0L && blockBytes.isNotEmpty()) {
            val headLen = minOf(blockBytes.size, RemoteStreamProxyServer.HEAD_HOT_BYTES)
            val headCopy = if (headLen == blockBytes.size) blockBytes else blockBytes.copyOf(headLen)
            RemoteStreamProxyServer.putHotHeadSlice(hotToken, headCopy)
        }
        // If file tail fits inside this final block (or we just fetched the tail window), warm tail slice too!
        if (blockStart + blockBytes.size.toLong() == totalSizeBytes && blockBytes.isNotEmpty()) {
            val keepTail = minOf(blockBytes.size, RemoteStreamProxyServer.TAIL_HOT_BYTES)
            val existingTailSize = RemoteStreamProxyServer.peekHotSliceByToken(hotToken)?.tailBytes?.size ?: 0
            if (keepTail > existingTailSize) {
                val sliceStartInBlock = blockBytes.size - keepTail
                val tailBytes = if (sliceStartInBlock == 0) {
                    blockBytes
                } else {
                    blockBytes.copyOfRange(sliceStartInBlock, blockBytes.size)
                }
                RemoteStreamProxyServer.putHotTailSlice(
                    hotToken,
                    blockStart + sliceStartInBlock.toLong(),
                    tailBytes
                )
            }
        }
    }

    private fun fetchAlignedBlockLocked(offset: Long, length: Int): ByteArray? {
        networkBlockFetchCount++
        customBlockFetcher?.let { fetcher ->
            return fetcher(offset, length)
        }

        // Special optimization: if Stagefright jumps into the last 512 KB `moov` zone of a large file,
        // fetch & cache the full 512 KB tail slice once into RemoteStreamProxyServer's hot cache!
        val tailHotWindowStart = (totalSizeBytes - RemoteStreamProxyServer.TAIL_HOT_BYTES).coerceAtLeast(0L)
        if (totalSizeBytes > RemoteStreamProxyServer.TAIL_HOT_BYTES &&
            offset >= tailHotWindowStart &&
            RemoteStreamProxyServer.peekHotSliceByToken(hotToken)?.tailBytes == null
        ) {
            val tailLen = (totalSizeBytes - tailHotWindowStart).toInt()
            val fullTail = fetchRawProtocolSliceLocked(tailHotWindowStart, tailLen)
            if (fullTail != null && fullTail.size == tailLen) {
                RemoteStreamProxyServer.putHotTailSlice(hotToken, tailHotWindowStart, fullTail)
                val relStart = (offset - tailHotWindowStart).toInt()
                val relEnd = minOf(fullTail.size, relStart + length)
                if (relStart in 0 until relEnd) {
                    return fullTail.copyOfRange(relStart, relEnd)
                }
            }
        }

        return fetchRawProtocolSliceLocked(offset, length)
    }

    private fun fetchRawProtocolSliceLocked(offset: Long, length: Int): ByteArray? {
        return when (peer.protocol) {
            RemoteProtocol.WEBDAV -> sharedWebDav.readRangeBytesBlocking(peer, remotePath, offset, length, credentials)
            RemoteProtocol.SFTP -> BlinkSftpClient.readRangeBytesBlocking(
                peer = peer,
                remotePath = remotePath,
                offset = offset,
                maxBytes = length,
                credentials = credentials,
                lane = SftpSessionLane.CONTROL,
                requireAuthCheck = false
            )
            RemoteProtocol.SMB -> readSmbSliceWithCachedHandleLocked(offset, length)
            RemoteProtocol.NFS -> readNfsSliceBlocking(offset, length)
        }
    }

    private fun readSmbSliceWithCachedHandleLocked(offset: Long, length: Int): ByteArray? {
        for (attempt in 0..1) {
            try {
                var rf = openSmbFile
                if (rf == null) {
                    rf = BlinkSmbClient.withPooledShareForPath(peer, remotePath, credentials) { ds, smbPath ->
                        ds.openFile(
                            smbPath,
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            SMB2ShareAccess.ALL,
                            SMB2CreateDisposition.FILE_OPEN,
                            null
                        )
                    }
                    openSmbFile = rf
                }
                val buf = ByteArray(length)
                var got = 0
                while (got < length) {
                    if (closed || checkPreempted()) throw IOException("SMB video thumb preempted")
                    val r = rf.read(buf, offset + got.toLong(), got, length - got)
                    if (r <= 0) break
                    got += r
                }
                return if (got == length) buf else buf.copyOf(got)
            } catch (_: Throwable) {
                runCatching { openSmbFile?.close() }
                openSmbFile = null
                if (closed || checkPreempted()) return null
            }
        }
        return null
    }

    private fun readNfsSliceBlocking(offset: Long, length: Int): ByteArray? = runCatching {
        BlinkNfsClient.withPooledNfs3ForPath(peer, remotePath) { nfs, subPath, _ ->
            val rf = Nfs3File(nfs, subPath)
            val buf = ByteArray(length)
            var got = 0
            while (got < length) {
                if (closed || checkPreempted()) throw IOException("NFS video thumb preempted")
                val resp = rf.read(offset + got.toLong(), length - got, buf, got)
                if (resp.bytesRead <= 0) break
                got += resp.bytesRead
                if (resp.isEof) break
            }
            if (got == length) buf else buf.copyOf(got)
        }
    }.getOrNull()

    override fun close() {
        closed = true
        synchronized(ioLock) {
            blockCache.clear()
            val rf = openSmbFile
            openSmbFile = null
            runCatching { rf?.close() }
        }
    }

    companion object {
        const val DEFAULT_BLOCK_BYTES = 256 * 1024
        const val DEFAULT_MAX_CACHED_BLOCKS = 12
        private val sharedWebDav = BlinkWebDavClient()
    }
}

/**
 * Pure-Kotlin deep-offset EXIF `APP1` embedded JPEG thumbnail scanner (`v0.9.8`):
 *
 * Rescues embedded `FF D8 FF ... FF D9` EXIF `IFD1` preview JPEGs inside the first `256 KB` of a
 * photo even when:
 * 1. Large XMP / ICC Color Profile / Makernote headers push the EXIF thumbnail past `96 KB` (up to `256 KB`), OR
 * 2. Android's `ExifInterface` rejects the `256 KB` prefix stream because a subsequent segment is truncated at `256 KB`.
 *
 * Strictly scopes scanning to genuine `FF E1` (`APP1`) segments starting with `"Exif\u0000\u0000"` so
 * Android 14+ UltraHDR grayscale GainMaps inside `APP2` (`MPF`) are NEVER mistaken for photo thumbnails!
 */
object EmbeddedJpegThumbExtractor {

    private const val MIN_EMBEDDED_JPEG_BYTES = 512
    private const val MAX_EMBEDDED_JPEG_BYTES = 248 * 1024

    fun extractExifEmbeddedJpeg(headBytes: ByteArray): ByteArray? {
        if (headBytes.size < 32) return null
        // Must start with outer JPEG SOI (FF D8)
        if ((headBytes[0].toInt() and 0xFF) != 0xFF || (headBytes[1].toInt() and 0xFF) != 0xD8) {
            return null
        }

        var pos = 2
        val limit = headBytes.size
        while (pos + 4 <= limit) {
            if ((headBytes[pos].toInt() and 0xFF) != 0xFF) break
            while (pos < limit && (headBytes[pos].toInt() and 0xFF) == 0xFF) {
                pos++
            }
            if (pos >= limit) break
            val marker = headBytes[pos].toInt() and 0xFF
            pos++

            // Outer SOS (FF DA) or EOI (FF D9): header metadata is finished
            if (marker == 0xDA || marker == 0xD9) break
            // Standalone markers without 2-byte length
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD8) continue
            if (pos + 2 > limit) break

            val segLen = ((headBytes[pos].toInt() and 0xFF) shl 8) or (headBytes[pos + 1].toInt() and 0xFF)
            if (segLen < 2) break
            val payloadStart = pos + 2
            val payloadEnd = minOf(limit, pos + segLen)

            if (marker == 0xE1 && isExifHeader(headBytes, payloadStart, payloadEnd)) {
                val extracted = locateCompleteInnerJpeg(headBytes, payloadStart + 6, payloadEnd)
                if (extracted != null) return extracted
            }

            // Advance to next top-level marker; if current segment was truncated at `limit`, stop cleanly
            val nextPos = pos + segLen
            if (nextPos > limit) break
            pos = nextPos
        }
        return null
    }

    private fun isExifHeader(buf: ByteArray, start: Int, end: Int): Boolean {
        if (start + 6 > end) return false
        return buf[start] == 'E'.code.toByte() &&
            buf[start + 1] == 'x'.code.toByte() &&
            buf[start + 2] == 'i'.code.toByte() &&
            buf[start + 3] == 'f'.code.toByte() &&
            buf[start + 4].toInt() == 0 &&
            buf[start + 5].toInt() == 0
    }

    private fun locateCompleteInnerJpeg(buf: ByteArray, searchFrom: Int, segEnd: Int): ByteArray? {
        var i = searchFrom
        while (i + 4 < segEnd) {
            if ((buf[i].toInt() and 0xFF) == 0xFF &&
                (buf[i + 1].toInt() and 0xFF) == 0xD8 &&
                (buf[i + 2].toInt() and 0xFF) == 0xFF
            ) {
                val eoiEnd = walkInnerJpegToEoi(buf, i, segEnd)
                if (eoiEnd > i) {
                    val len = eoiEnd - i
                    if (len in MIN_EMBEDDED_JPEG_BYTES..MAX_EMBEDDED_JPEG_BYTES) {
                        return buf.copyOfRange(i, eoiEnd)
                    }
                }
            }
            i++
        }
        return null
    }

    /**
     * Walks a candidate inner JPEG starting at `soiOffset` (`FF D8 FF`), parsing marker segment lengths
     * until inner `FF DA` (`SOS`), then scanning entropy-coded data (skipping `FF 00` stuffed bytes and
     * `FF D0..D7` restart markers) until the true inner `FF D9` (`EOI`). Returns exclusive end index or `-1`.
     */
    private fun walkInnerJpegToEoi(buf: ByteArray, soiOffset: Int, maxEnd: Int): Int {
        var p = soiOffset + 2
        var seenSos = false
        while (p + 2 <= maxEnd) {
            if ((buf[p].toInt() and 0xFF) != 0xFF) return -1
            while (p < maxEnd && (buf[p].toInt() and 0xFF) == 0xFF) p++
            if (p >= maxEnd) return -1
            val m = buf[p].toInt() and 0xFF
            p++

            if (m == 0xD9) {
                return if (seenSos) p else -1
            }
            if (m == 0x00 || m in 0xD0..0xD7 || m == 0x01) {
                continue
            }
            if (p + 2 > maxEnd) return -1
            val len = ((buf[p].toInt() and 0xFF) shl 8) or (buf[p + 1].toInt() and 0xFF)
            if (len < 2 || p + len > maxEnd) return -1
            p += len

            if (m == 0xDA) {
                seenSos = true
                // Scan entropy-coded scan data until non-stuffed marker (`FF` followed by non-`00` and non-`RSTn`)
                while (p < maxEnd) {
                    if ((buf[p].toInt() and 0xFF) != 0xFF) {
                        p++
                        continue
                    }
                    var ffEnd = p
                    while (ffEnd < maxEnd && (buf[ffEnd].toInt() and 0xFF) == 0xFF) {
                        ffEnd++
                    }
                    if (ffEnd >= maxEnd) return -1
                    val nextByte = buf[ffEnd].toInt() and 0xFF
                    if (nextByte == 0x00 || nextByte in 0xD0..0xD7) {
                        // Byte-stuffed 0xFF or Restart Marker inside entropy data
                        p = ffEnd + 1
                        continue
                    }
                    if (nextByte == 0xD9) {
                        return ffEnd + 1
                    }
                    // Multi-scan progressive JPEG (e.g. another DHT / SOS marker): resume marker loop at `ffEnd - 1`
                    p = ffEnd - 1
                    break
                }
            }
        }
        return -1
    }
}
