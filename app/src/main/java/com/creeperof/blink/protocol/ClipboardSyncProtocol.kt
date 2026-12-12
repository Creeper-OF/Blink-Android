package com.creeperof.blink.protocol

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.math.abs

data class ClipboardPeer(
    val deviceId: String,
    val deviceName: String,
    val ip: String,
    val port: Int = ClipboardSyncProtocol.DEFAULT_PORT,
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class ClipboardPacket(
    val originId: String,
    val seq: Long,
    val sha256: String,
    val roomHash: String,
    val senderName: String,
    val text: String
)

data class ClipboardImagePacket(
    val originId: String,
    val seq: Long,
    val sha256: String,
    val roomHash: String,
    val senderName: String,
    val mime: String,
    val width: Int,
    val height: Int,
    val rawBytes: ByteArray
)

sealed interface TcpClipboardFrame {
    data class Text(val rawPacket: String) : TcpClipboardFrame
    data class Image(val rawPayload: ByteArray) : TcpClipboardFrame
}

data class ClipboardHello(
    val isAck: Boolean,
    val originId: String,
    val roomHash: String,
    val deviceName: String,
    val advertisedIp: String,
    val port: Int
)

/**
 * Pure-logic 4-layer anti-broadcast-storm guard matching Windows Blink v2.9.3 ClipboardStormGuard:
 *  1. Origin persistent device_id check
 *  2. Shared per-origin monotonic sequence number deduplication across text & image channels
 *  3. Content SHA-256 hash + white-composited 16x16 RGB mean digest (mean |A_i - B_i| <= 4) + 1500ms suppression window
 *  4. Minimum 250ms outbound broadcast cooldown
 */
class ClipboardStormGuard(val localDeviceId: String) {
    private var localSeq = 0L
    private var lastBroadcastMs = 0L
    private var suppressUntilMs = 0L
    private var lastSentHash = ""
    private var lastAppliedRemoteHash = ""
    private var lastSentImgDigest: ByteArray? = null
    private var lastRemoteImgDigest: ByteArray? = null
    private val peerLastSeq = HashMap<String, Long>()

    @Synchronized
    fun shouldBroadcastLocal(
        utf8Text: String,
        nowMs: Long,
        forceManual: Boolean = false
    ): Pair<Long, String>? {
        val bytes = utf8Text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > ClipboardSyncProtocol.MAX_CLIP_TEXT_BYTES) return null
        val hash = ClipboardSyncProtocol.sha256Hex(bytes)
        if (!forceManual) {
            if (hash == lastAppliedRemoteHash || nowMs < suppressUntilMs) return null
            if (hash == lastSentHash) return null
        }
        if (lastBroadcastMs > 0 && nowMs < lastBroadcastMs + 250L) return null

        localSeq++
        lastSentHash = hash
        lastSentImgDigest = null
        lastRemoteImgDigest = null
        lastBroadcastMs = nowMs
        return localSeq to hash
    }

    @Synchronized
    fun shouldBroadcastLocalImage(
        rawImageBytes: ByteArray,
        digest: ByteArray,
        nowMs: Long,
        forceManual: Boolean = false
    ): Pair<Long, String>? {
        if (rawImageBytes.isEmpty() || rawImageBytes.size > ClipboardSyncProtocol.MAX_CLIP_IMAGE_RAW_BYTES) {
            return null
        }
        val hash = ClipboardSyncProtocol.sha256Hex(rawImageBytes)
        if (!forceManual) {
            if (nowMs < suppressUntilMs || hash == lastAppliedRemoteHash) return null

            val remoteDigest = lastRemoteImgDigest
            if (remoteDigest != null && ClipboardSyncProtocol.isSameImageDigest(digest, remoteDigest)) {
                return null
            }

            val sentDigest = lastSentImgDigest
            if (hash == lastSentHash || (sentDigest != null && ClipboardSyncProtocol.isSameImageDigest(digest, sentDigest))) {
                return null
            }
        }

        if (lastBroadcastMs > 0 && nowMs < lastBroadcastMs + 250L) return null

        localSeq++
        lastSentHash = hash
        lastSentImgDigest = digest.copyOf()
        lastRemoteImgDigest = null
        lastBroadcastMs = nowMs
        return localSeq to hash
    }

    @Synchronized
    fun shouldAcceptRemote(originId: String, seq: Long, contentHash: String, nowMs: Long): Boolean {
        if (originId.isEmpty() || originId == localDeviceId) return false
        val prevSeq = peerLastSeq[originId]
        if (prevSeq != null && seq <= prevSeq) return false
        peerLastSeq[originId] = seq

        if (contentHash.isEmpty() || contentHash == lastSentHash || contentHash == lastAppliedRemoteHash) {
            return false
        }
        lastAppliedRemoteHash = contentHash
        lastSentHash = contentHash
        lastRemoteImgDigest = null
        suppressUntilMs = nowMs + 1500L
        return true
    }

    @Synchronized
    fun recordRemoteImageDigest(digest: ByteArray, nowMs: Long) {
        if (digest.size != ClipboardSyncProtocol.IMAGE_DIGEST_BYTES) return
        val copy = digest.copyOf()
        lastRemoteImgDigest = copy
        lastSentImgDigest = copy.copyOf()
        suppressUntilMs = nowMs + 1500L
    }
}

/**
 * Wire-compatible implementation of Blink UDP + TCP 52442 clipboard sync protocol (Windows v2.9.3+ & Android v0.9.0+):
 *  - UDP:
 *    - BLINK_CLIP_HELLO|<origin_id>|<room_hash>|<device_name>|<pref_ip>|<port>
 *    - BLINK_CLIP_HELLO_ACK|<origin_id>|<room_hash>|<device_name>|<pref_ip>|<port>
 *    - BLINK_CLIP_V1|<origin_id>|<seq>|<sha256>|<room_hash>|<sender_name>|<utf8_text> (<= 1400B fast path)
 *  - TCP (same port, 4-byte uint32_be frame length + 18-byte magic dispatch):
 *    - BLINK_CLIP_V1|... (UTF-8 text frame, <= 256 KB)
 *    - BLINK_CLIP_IMG_V1|<origin_id>|<seq>|<sha256_hex>|<room_hash>|<sender_name>|<mime>|<width>x<height>|<raw_image_bytes>
 *      (raw binary image frame, zero Base64, <= 16 MB)
 */
object ClipboardSyncProtocol {
    const val DEFAULT_PORT = 52442
    const val CLIP_PREFIX = "BLINK_CLIP_V1|"
    const val CLIP_IMG_PREFIX = "BLINK_CLIP_IMG_V1|"
    const val HELLO_PREFIX = "BLINK_CLIP_HELLO|"
    const val HELLO_ACK_PREFIX = "BLINK_CLIP_HELLO_ACK|"
    const val PEER_TTL_MS = 20_000L

    const val MAX_UDP_FAST_BYTES = 1400
    const val MAX_UDP_FALLBACK_BYTES = 56 * 1024
    const val MAX_TCP_FRAME_BYTES = 256 * 1024
    // Leave 512 bytes headroom for BLINK_CLIP_V1 header fields so full frame stays <= 256 KB
    const val MAX_CLIP_TEXT_BYTES = MAX_TCP_FRAME_BYTES - 512

    const val MAX_TCP_IMAGE_FRAME_BYTES = 16 * 1024 * 1024
    const val MAX_CLIP_IMAGE_RAW_BYTES = MAX_TCP_IMAGE_FRAME_BYTES - 256

    const val TCP_CONNECT_TIMEOUT_MS = 2_000
    const val TCP_IO_TIMEOUT_MS = 15_000

    const val IMAGE_DIGEST_BYTES = 768 // 16 * 16 * 3
    const val IMAGE_DIGEST_MAX_DIFF_SUM = 4 * IMAGE_DIGEST_BYTES // mean(|A_i - B_i|) <= 4.0

    val SUPPORTED_IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/webp")

    private val CLIP_PREFIX_BYTES = CLIP_PREFIX.toByteArray(Charsets.US_ASCII)
    private val CLIP_IMG_PREFIX_BYTES = CLIP_IMG_PREFIX.toByteArray(Charsets.US_ASCII)
    private const val HEX_CHARS = "0123456789abcdef"

    fun sha256Hex(data: String): String {
        val bytes = data.toByteArray(Charsets.UTF_8)
        return sha256Hex(bytes, 0, bytes.size)
    }

    fun sha256Hex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String {
        val md = MessageDigest.getInstance("SHA-256")
        if (length > 0) {
            md.update(bytes, offset, length)
        }
        val digest = md.digest()
        return buildString(64) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    /**
     * Computes the exact white-background composited 16x16 RGB mean digest (768 bytes) matching
     * Windows v2.9.3 `ComputeWhiteComposited16x16RgbDigest` bit-for-bit, reading only 1 row buffer
     * (`IntArray(width)`) at a time to prevent multi-MB pixel allocations.
     */
    fun computeWhiteComposited16x16RgbDigest(
        width: Int,
        height: Int,
        isPremultiplied: Boolean = false,
        readRowArgb: (y: Int, rowBuffer: IntArray) -> Unit
    ): ByteArray {
        val out = ByteArray(IMAGE_DIGEST_BYTES) { 0xFF.toByte() }
        if (width <= 0 || height <= 0) return out

        val x0Arr = IntArray(16) { gx -> (gx * width) / 16 }
        val x1Arr = IntArray(16) { gx ->
            minOf(width, maxOf(x0Arr[gx] + 1, ((gx + 1) * width) / 16))
        }

        val rowBuf = IntArray(width)
        var cachedRowY = -1
        val sumR = LongArray(16)
        val sumG = LongArray(16)
        val sumB = LongArray(16)
        val cnt = LongArray(16)

        for (gy in 0 until 16) {
            val y0 = (gy * height) / 16
            val y1 = minOf(height, maxOf(y0 + 1, ((gy + 1) * height) / 16))
            sumR.fill(0L)
            sumG.fill(0L)
            sumB.fill(0L)
            cnt.fill(0L)

            for (y in y0 until y1) {
                if (y != cachedRowY) {
                    readRowArgb(y, rowBuf)
                    cachedRowY = y
                }
                for (gx in 0 until 16) {
                    val xs = x0Arr[gx]
                    val xe = x1Arr[gx]
                    var sr = 0L
                    var sg = 0L
                    var sb = 0L
                    for (x in xs until xe) {
                        val px = rowBuf[x]
                        val a = (px ushr 24) and 0xFF
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        val invA = 255 - a
                        if (isPremultiplied) {
                            sr += minOf(255, r + invA).toLong()
                            sg += minOf(255, g + invA).toLong()
                            sb += minOf(255, b + invA).toLong()
                        } else {
                            sr += ((r * a + 255 * invA + 127) / 255).toLong()
                            sg += ((g * a + 255 * invA + 127) / 255).toLong()
                            sb += ((b * a + 255 * invA + 127) / 255).toLong()
                        }
                    }
                    sumR[gx] += sr
                    sumG[gx] += sg
                    sumB[gx] += sb
                    cnt[gx] += (xe - xs).toLong()
                }
            }

            for (gx in 0 until 16) {
                val c = cnt[gx]
                if (c > 0L) {
                    val idx = (gy * 16 + gx) * 3
                    out[idx] = ((sumR[gx] + c / 2L) / c).toInt().toByte()
                    out[idx + 1] = ((sumG[gx] + c / 2L) / c).toInt().toByte()
                    out[idx + 2] = ((sumB[gx] + c / 2L) / c).toInt().toByte()
                }
            }
        }
        return out
    }

    fun isSameImageDigest(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != IMAGE_DIGEST_BYTES || b.size != IMAGE_DIGEST_BYTES) return false
        var diffSum = 0
        for (i in 0 until IMAGE_DIGEST_BYTES) {
            diffSum += abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
        }
        return diffSum <= IMAGE_DIGEST_MAX_DIFF_SUM
    }

    fun roomHash(roomKey: String): String {
        if (roomKey.isEmpty()) return "public"
        return sha256Hex("blink-room:$roomKey").substring(0, 16)
    }

    fun sanitizeName(raw: String): String {
        return raw.ifBlank { "Blink-Android" }.map { ch ->
            if (ch == '|' || ch == '\r' || ch == '\n') '_' else ch
        }.joinToString("")
    }

    fun buildHelloPacket(
        isAck: Boolean,
        originId: String,
        roomKey: String,
        deviceName: String,
        localIp: String,
        port: Int = DEFAULT_PORT
    ): String {
        val prefix = if (isAck) HELLO_ACK_PREFIX else HELLO_PREFIX
        return "$prefix$originId|${roomHash(roomKey)}|${sanitizeName(deviceName)}|$localIp|$port"
    }

    fun parseHelloPacket(raw: String): ClipboardHello? {
        val isHello = raw.startsWith(HELLO_PREFIX)
        val isAck = raw.startsWith(HELLO_ACK_PREFIX)
        if (!isHello && !isAck) return null
        val body = raw.removePrefix(if (isHello) HELLO_PREFIX else HELLO_ACK_PREFIX)
        val fields = body.split('|')
        if (fields.size < 5) return null
        val port = fields[4].trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_PORT
        return ClipboardHello(
            isAck = isAck,
            originId = fields[0],
            roomHash = fields[1],
            deviceName = fields[2].ifBlank { "Blink-PC" },
            advertisedIp = fields[3],
            port = port
        )
    }

    fun buildClipPacket(
        originId: String,
        seq: Long,
        sha256: String,
        roomKey: String,
        senderName: String,
        utf8Text: String
    ): String {
        return "$CLIP_PREFIX$originId|$seq|$sha256|${roomHash(roomKey)}|${sanitizeName(senderName)}|$utf8Text"
    }

    fun parseClipPacket(raw: String): ClipboardPacket? {
        if (!raw.startsWith(CLIP_PREFIX)) return null
        val fields = ArrayList<String>(5)
        var pos = CLIP_PREFIX.length
        for (i in 0 until 5) {
            val bar = raw.indexOf('|', pos)
            if (bar < 0) return null
            fields.add(raw.substring(pos, bar))
            pos = bar + 1
        }
        if (pos >= raw.length) return null
        val text = raw.substring(pos)
        val seq = fields[1].toLongOrNull() ?: return null
        val sha = fields[2].lowercase()
        if (sha256Hex(text) != sha) return null
        return ClipboardPacket(
            originId = fields[0],
            seq = seq,
            sha256 = sha,
            roomHash = fields[3],
            senderName = fields[4].ifBlank { "Blink-PC" },
            text = text
        )
    }

    fun buildClipImageHeaderBytes(
        originId: String,
        seq: Long,
        sha256: String,
        roomKey: String,
        senderName: String,
        mime: String,
        width: Int,
        height: Int
    ): ByteArray {
        require(mime in SUPPORTED_IMAGE_MIMES) { "Unsupported clipboard image MIME: $mime" }
        require(width in 1..16384 && height in 1..16384) { "Invalid image dimensions: ${width}x$height" }
        val header = "$CLIP_IMG_PREFIX$originId|$seq|${sha256.lowercase()}|${roomHash(roomKey)}|${sanitizeName(senderName)}|$mime|${width}x$height|"
        return header.toByteArray(Charsets.UTF_8)
    }

    fun buildClipImagePayload(
        originId: String,
        seq: Long,
        sha256: String,
        roomKey: String,
        senderName: String,
        mime: String,
        width: Int,
        height: Int,
        rawImageBytes: ByteArray
    ): ByteArray {
        require(rawImageBytes.isNotEmpty() && rawImageBytes.size <= MAX_CLIP_IMAGE_RAW_BYTES) {
            "Image raw bytes out of bounds: ${rawImageBytes.size}"
        }
        val hdr = buildClipImageHeaderBytes(originId, seq, sha256, roomKey, senderName, mime, width, height)
        require(hdr.size + rawImageBytes.size <= MAX_TCP_IMAGE_FRAME_BYTES) {
            "Total BLINK_CLIP_IMG_V1 frame exceeds 16 MB"
        }
        val out = ByteArray(hdr.size + rawImageBytes.size)
        System.arraycopy(hdr, 0, out, 0, hdr.size)
        System.arraycopy(rawImageBytes, 0, out, hdr.size, rawImageBytes.size)
        return out
    }

    fun parseClipImagePayload(payload: ByteArray): ClipboardImagePacket? {
        if (payload.size <= CLIP_IMG_PREFIX_BYTES.size || payload.size > MAX_TCP_IMAGE_FRAME_BYTES) {
            return null
        }
        if (!prefixEquals(payload, CLIP_IMG_PREFIX_BYTES)) return null

        val fields = Array(7) { "" }
        var pos = CLIP_IMG_PREFIX_BYTES.size
        for (i in 0 until 7) {
            var bar = -1
            for (j in pos until minOf(payload.size, pos + 512)) {
                if (payload[j] == '|'.code.toByte()) {
                    bar = j
                    break
                }
            }
            if (bar < 0) return null
            fields[i] = String(payload, pos, bar - pos, Charsets.UTF_8)
            pos = bar + 1
        }
        val rawLen = payload.size - pos
        if (rawLen <= 0 || rawLen > MAX_CLIP_IMAGE_RAW_BYTES) return null

        val originId = fields[0]
        val seq = fields[1].toLongOrNull() ?: return null
        val sha = fields[2].lowercase()
        val roomHash = fields[3]
        val senderName = fields[4].ifBlank { "Blink-PC" }
        val mime = fields[5]
        val dimSpec = fields[6]

        if (originId.isBlank() || sha.length != 64 || mime !in SUPPORTED_IMAGE_MIMES) return null
        val xIdx = dimSpec.indexOfFirst { it == 'x' || it == 'X' }
        if (xIdx <= 0 || xIdx >= dimSpec.length - 1) return null
        val width = dimSpec.substring(0, xIdx).toIntOrNull()?.takeIf { it in 1..16384 } ?: return null
        val height = dimSpec.substring(xIdx + 1).toIntOrNull()?.takeIf { it in 1..16384 } ?: return null

        if (sha256Hex(payload, pos, rawLen) != sha) return null
        val rawCopy = payload.copyOfRange(pos, payload.size)
        return ClipboardImagePacket(
            originId = originId,
            seq = seq,
            sha256 = sha,
            roomHash = roomHash,
            senderName = senderName,
            mime = mime,
            width = width,
            height = height,
            rawBytes = rawCopy
        )
    }

    fun encodeTcpFrame(packet: String): ByteArray {
        val payload = packet.toByteArray(Charsets.UTF_8)
        return encodeTcpBinaryFrame(payload, MAX_TCP_FRAME_BYTES)
    }

    fun encodeTcpBinaryFrame(
        payload: ByteArray,
        maxAllowedBytes: Int = MAX_TCP_IMAGE_FRAME_BYTES
    ): ByteArray {
        require(payload.isNotEmpty() && payload.size <= maxAllowedBytes) {
            "TCP clipboard frame size out of bounds: ${payload.size} (max $maxAllowedBytes)"
        }
        val len = payload.size
        val frame = ByteArray(4 + len)
        frame[0] = ((len ushr 24) and 0xFF).toByte()
        frame[1] = ((len ushr 16) and 0xFF).toByte()
        frame[2] = ((len ushr 8) and 0xFF).toByte()
        frame[3] = (len and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 4, len)
        return frame
    }

    fun writeTcpSegmentedFrame(
        out: OutputStream,
        partA: ByteArray,
        partB: ByteArray = ByteArray(0),
        maxAllowedBytes: Int = MAX_TCP_IMAGE_FRAME_BYTES
    ) {
        val total = partA.size + partB.size
        require(total in 1..maxAllowedBytes) {
            "TCP clipboard frame size out of bounds: $total (max $maxAllowedBytes)"
        }
        val hdr = byteArrayOf(
            ((total ushr 24) and 0xFF).toByte(),
            ((total ushr 16) and 0xFF).toByte(),
            ((total ushr 8) and 0xFF).toByte(),
            (total and 0xFF).toByte()
        )
        out.write(hdr)
        out.write(partA)
        if (partB.isNotEmpty()) {
            out.write(partB)
        }
        out.flush()
    }

    /**
     * Reads a length-prefixed TCP clipboard frame with 18-byte magic dispatch:
     *  - `BLINK_CLIP_V1|` text frames strictly bounded to 256 KB
     *  - `BLINK_CLIP_IMG_V1|` binary image frames bounded to 16 MB
     */
    fun readTcpClipboardFrame(input: InputStream): TcpClipboardFrame? {
        val header = ByteArray(4)
        if (!readExact(input, header, 0, 4)) return null

        val lenLong = ((header[0].toLong() and 0xFFL) shl 24) or
            ((header[1].toLong() and 0xFFL) shl 16) or
            ((header[2].toLong() and 0xFFL) shl 8) or
            (header[3].toLong() and 0xFFL)
        if (lenLong <= 0L || lenLong > MAX_TCP_IMAGE_FRAME_BYTES.toLong()) return null
        val len = lenLong.toInt()

        val preLen = minOf(len, CLIP_IMG_PREFIX_BYTES.size)
        val pre = ByteArray(preLen)
        if (!readExact(input, pre, 0, preLen)) return null

        val isText = preLen >= CLIP_PREFIX_BYTES.size && prefixEquals(pre, CLIP_PREFIX_BYTES)
        val isImage = preLen == CLIP_IMG_PREFIX_BYTES.size && prefixEquals(pre, CLIP_IMG_PREFIX_BYTES)
        if (!isText && !isImage) return null
        if (isText && len > MAX_TCP_FRAME_BYTES) return null

        val payload = ByteArray(len)
        System.arraycopy(pre, 0, payload, 0, preLen)
        if (len > preLen && !readExact(input, payload, preLen, len - preLen)) {
            return null
        }

        return if (isImage) {
            TcpClipboardFrame.Image(payload)
        } else {
            TcpClipboardFrame.Text(String(payload, Charsets.UTF_8))
        }
    }

    fun readTcpFrame(input: InputStream, maxFrameBytes: Int = MAX_TCP_FRAME_BYTES): String? {
        val header = ByteArray(4)
        if (!readExact(input, header, 0, 4)) return null
        val lenLong = ((header[0].toLong() and 0xFFL) shl 24) or
            ((header[1].toLong() and 0xFFL) shl 16) or
            ((header[2].toLong() and 0xFFL) shl 8) or
            (header[3].toLong() and 0xFFL)
        if (lenLong <= 0L || lenLong > maxFrameBytes.toLong()) return null
        val len = lenLong.toInt()
        val payload = ByteArray(len)
        if (!readExact(input, payload, 0, len)) return null
        return String(payload, Charsets.UTF_8)
    }

    private fun readExact(input: InputStream, dst: ByteArray, offset: Int, len: Int): Boolean {
        var got = 0
        while (got < len) {
            val r = input.read(dst, offset + got, len - got)
            if (r <= 0) return false
            got += r
        }
        return true
    }

    private fun prefixEquals(buf: ByteArray, prefix: ByteArray): Boolean {
        if (buf.size < prefix.size) return false
        for (i in prefix.indices) {
            if (buf[i] != prefix[i]) return false
        }
        return true
    }
}
