package com.creeperof.blink.protocol

import java.io.InputStream
import java.security.MessageDigest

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

data class ClipboardHello(
    val isAck: Boolean,
    val originId: String,
    val roomHash: String,
    val deviceName: String,
    val advertisedIp: String,
    val port: Int
)

/**
 * Pure-logic 4-layer anti-broadcast-storm guard matching Windows Blink ClipboardStormGuard.
 */
class ClipboardStormGuard(val localDeviceId: String) {
    private var localSeq = 0L
    private var lastBroadcastMs = 0L
    private var suppressUntilMs = 0L
    private var lastSentHash = ""
    private var lastAppliedRemoteHash = ""
    private val peerLastSeq = HashMap<String, Long>()

    @Synchronized
    fun shouldBroadcastLocal(utf8Text: String, nowMs: Long): Pair<Long, String>? {
        val bytes = utf8Text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > ClipboardSyncProtocol.MAX_CLIP_TEXT_BYTES) return null
        val hash = ClipboardSyncProtocol.sha256Hex(utf8Text)
        if (hash == lastAppliedRemoteHash || nowMs < suppressUntilMs) return null
        if (hash == lastSentHash) return null
        if (lastBroadcastMs > 0 && nowMs < lastBroadcastMs + 250L) return null

        localSeq++
        lastSentHash = hash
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
        suppressUntilMs = nowMs + 1500L
        return true
    }
}

/**
 * Wire-compatible implementation of Windows Blink UDP + TCP 52442 clipboard sync protocol:
 *  - UDP:
 *    - BLINK_CLIP_HELLO|<origin_id>|<room_hash>|<device_name>|<pref_ip>|<port>
 *    - BLINK_CLIP_HELLO_ACK|<origin_id>|<room_hash>|<device_name>|<pref_ip>|<port>
 *    - BLINK_CLIP_V1|<origin_id>|<seq>|<sha256>|<room_hash>|<sender_name>|<utf8_text>
 *  - TCP (same port, for over-MTU > 1400B payloads up to 256 KB):
 *    - 4-byte big-endian unsigned length (uint32_be, <= 256 KB) + UTF-8 full BLINK_CLIP_V1|... packet
 */
object ClipboardSyncProtocol {
    const val DEFAULT_PORT = 52442
    const val CLIP_PREFIX = "BLINK_CLIP_V1|"
    const val HELLO_PREFIX = "BLINK_CLIP_HELLO|"
    const val HELLO_ACK_PREFIX = "BLINK_CLIP_HELLO_ACK|"
    const val PEER_TTL_MS = 20_000L

    const val MAX_UDP_FAST_BYTES = 1400
    const val MAX_UDP_FALLBACK_BYTES = 56 * 1024
    const val MAX_TCP_FRAME_BYTES = 256 * 1024
    // Leave 512 bytes headroom for BLINK_CLIP_V1 header fields so full frame stays <= 256 KB
    const val MAX_CLIP_TEXT_BYTES = MAX_TCP_FRAME_BYTES - 512

    fun sha256Hex(data: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8))
        return buildString(64) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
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
        val sha = fields[2]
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

    fun encodeTcpFrame(packet: String): ByteArray {
        val payload = packet.toByteArray(Charsets.UTF_8)
        require(payload.isNotEmpty() && payload.size <= MAX_TCP_FRAME_BYTES) {
            "TCP clipboard frame size out of bounds: ${payload.size}"
        }
        val frame = ByteArray(4 + payload.size)
        val len = payload.size
        frame[0] = ((len ushr 24) and 0xFF).toByte()
        frame[1] = ((len ushr 16) and 0xFF).toByte()
        frame[2] = ((len ushr 8) and 0xFF).toByte()
        frame[3] = (len and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 4, len)
        return frame
    }

    fun readTcpFrame(input: InputStream, maxFrameBytes: Int = MAX_TCP_FRAME_BYTES): String? {
        val header = ByteArray(4)
        var got = 0
        while (got < 4) {
            val r = input.read(header, got, 4 - got)
            if (r <= 0) return null
            got += r
        }
        val lenLong = ((header[0].toLong() and 0xFFL) shl 24) or
            ((header[1].toLong() and 0xFFL) shl 16) or
            ((header[2].toLong() and 0xFFL) shl 8) or
            (header[3].toLong() and 0xFFL)
        if (lenLong <= 0L || lenLong > maxFrameBytes.toLong()) return null
        val len = lenLong.toInt()
        val payload = ByteArray(len)
        var readTotal = 0
        while (readTotal < len) {
            val r = input.read(payload, readTotal, len - readTotal)
            if (r <= 0) return null
            readTotal += r
        }
        return String(payload, Charsets.UTF_8)
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
