package com.creeperof.blink.protocol

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Zero-dependency binary wire discovery for:
 * 1. SMB2/3 `IPC$` + DCE/RPC `\pipe\srvsvc` `NetrShareEnum` (InfoLevel 1, MS-SRVS §3.1.4.8)
 *    — enumerates all disk shares on Windows, Samba, Synology, QNAP, fnOS (飞牛), ZSpace (极空间), TrueNAS.
 * 2. NFSv3 ONC-RPC Portmapper (`PMAPPROC_GETPORT`, TCP 111) + `MOUNTPROC3_EXPORT` (`prog=100005`, `proc=5`)
 *    — enumerates all exported mount paths on Linux, Synology, QNAP, TrueNAS, OpenWrt.
 */
object SmbNfsShareDiscovery {

    // srvsvc UUID: 4b324fc8-1670-01d3-1278-5a47bf6ee188 v3.0 (DCE mixed-endian)
    private val SRVSVC_UUID_BYTES = byteArrayOf(
        0xC8.toByte(), 0x4F, 0x32, 0x4B,
        0x70, 0x16,
        0xD3.toByte(), 0x01,
        0x12, 0x78, 0x5A, 0x47, 0xBF.toByte(), 0x6E, 0xE1.toByte(), 0x88.toByte()
    )

    // NDR32 transfer syntax UUID: 8a885d04-1ceb-11c9-9fe8-08002b104860 v2.0 (DCE mixed-endian)
    private val NDR32_UUID_BYTES = byteArrayOf(
        0x04, 0x5D, 0x88.toByte(), 0x8A.toByte(),
        0xEB.toByte(), 0x1C,
        0xC9.toByte(), 0x11,
        0x9F.toByte(), 0xE8.toByte(), 0x08, 0x00, 0x2B, 0x10, 0x48, 0x60
    )

    private const val STYPE_DISKTREE = 0
    private const val STYPE_MASK = 0x0FFFFFFF
    private const val STYPE_SPECIAL_FLAG = -0x80000000 // 0x80000000.toInt()

    internal fun buildSrvsvcBindPdu(callId: Int = 1): ByteArray {
        val buf = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
        // DCE/RPC Common Header (16 bytes)
        buf.put(5) // rpc_vers = 5
        buf.put(0) // rpc_vers_minor = 0
        buf.put(11) // ptype = BIND (11)
        buf.put(0x03) // pfc_flags = FIRST_FRAG | LAST_FRAG
        buf.put(byteArrayOf(0x10, 0x00, 0x00, 0x00)) // Little-Endian, ASCII, IEEE float
        buf.putShort(72) // frag_length
        buf.putShort(0) // auth_length
        buf.putInt(callId) // call_id

        // Bind fields (12 bytes)
        buf.putShort(4280) // max_xmit_frag
        buf.putShort(4280) // max_recv_frag
        buf.putInt(0) // assoc_group_id
        buf.put(1) // n_context_elem = 1
        buf.put(byteArrayOf(0, 0, 0)) // alignment pad

        // Context Elem 0 (44 bytes)
        buf.putShort(0) // p_cont_id = 0
        buf.put(1) // n_transfer_syn = 1
        buf.put(0) // reserved
        buf.put(SRVSVC_UUID_BYTES)
        buf.putShort(3) // srvsvc v3
        buf.putShort(0) // minor 0
        buf.put(NDR32_UUID_BYTES)
        buf.putInt(2) // NDR v2.0
        return buf.array()
    }

    internal fun isValidBindAck(pdu: ByteArray, readLen: Int = pdu.size): Boolean {
        if (readLen < 24) return false
        val version = pdu[0].toInt() and 0xFF
        val ptype = pdu[2].toInt() and 0xFF
        return version == 5 && ptype == 12 // PTYPE_BIND_ACK
    }

    internal fun buildNetrShareEnumRequestPdu(serverHost: String, callId: Int = 2): ByteArray {
        val unc = "\\\\${serverHost.trim().ifEmpty { "127.0.0.1" }}"
        val uncChars = unc.length + 1 // include NUL terminator
        val uncBytes = ByteArray(uncChars * 2)
        val charBuf = ByteBuffer.wrap(uncBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (ch in unc) charBuf.putShort(ch.code.toShort())
        charBuf.putShort(0) // NUL

        val stubOut = ByteArrayOutputStream(128)
        val stub = ByteBuffer.allocate(128 + uncBytes.size).order(ByteOrder.LITTLE_ENDIAN)

        // 1. ServerUnc ([in, string, unique] wchar_t*)
        stub.putInt(0x00020000) // referent_id
        stub.putInt(uncChars) // max_count
        stub.putInt(0) // offset
        stub.putInt(uncChars) // actual_count
        stub.put(uncBytes)
        while (stub.position() % 4 != 0) stub.put(0)

        // 2. InfoStruct (SHARE_ENUM_STRUCT: Level=1, Switch=1, CtrPtr -> SHARE_INFO_1_CONTAINER{0, NULL})
        stub.putInt(1) // Level = 1
        stub.putInt(1) // Union switch = 1
        stub.putInt(0x00020004) // Container pointer referent_id
        stub.putInt(0) // EntriesRead = 0
        stub.putInt(0) // Buffer = NULL

        // 3. PreferedMaximumLength = 0xFFFFFFFF
        stub.putInt(-1)
        // 4. ResumeHandle ([in, out, unique] DWORD*) = NULL
        stub.putInt(0)

        val stubLen = stub.position()
        stubOut.write(stub.array(), 0, stubLen)
        val stubBytes = stubOut.toByteArray()

        val totalLen = 24 + stubBytes.size
        val pdu = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        pdu.put(5) // rpc_vers
        pdu.put(0) // minor
        pdu.put(0) // ptype = REQUEST (0)
        pdu.put(0x03) // FIRST_FRAG | LAST_FRAG
        pdu.put(byteArrayOf(0x10, 0x00, 0x00, 0x00)) // LE NDR
        pdu.putShort(totalLen.toShort())
        pdu.putShort(0) // auth_length
        pdu.putInt(callId)
        pdu.putInt(stubBytes.size) // alloc_hint
        pdu.putShort(0) // p_cont_id = 0
        pdu.putShort(15) // opnum = 15 (NetrShareEnum)
        pdu.put(stubBytes)
        return pdu.array()
    }

    /**
     * Reassembles one or more DCE/RPC RESPONSE fragments (`ptype == 0`) into contiguous NDR stub bytes,
     * reading additional fragments from [readMore] whenever `PFC_LAST_FRAG (0x02)` is not yet set.
     */
    internal fun extractReassembledRpcStub(
        firstChunk: ByteArray,
        firstLen: Int,
        readMore: () -> ByteArray?
    ): ByteArray {
        val rawStream = ByteArrayOutputStream(firstLen.coerceAtLeast(256))
        if (firstLen > 0) rawStream.write(firstChunk, 0, firstLen)

        val stubAcc = ByteArrayOutputStream(firstLen.coerceAtLeast(256))
        var cursor = 0
        var guard = 0
        while (guard++ < 64) {
            var buf = rawStream.toByteArray()
            while (buf.size - cursor < 24) {
                val more = readMore() ?: break
                if (more.isEmpty()) break
                rawStream.write(more)
                buf = rawStream.toByteArray()
            }
            if (buf.size - cursor < 24) break

            val hdr = ByteBuffer.wrap(buf, cursor, 24).order(ByteOrder.LITTLE_ENDIAN)
            val ver = hdr.get().toInt() and 0xFF
            hdr.get() // minor
            val ptype = hdr.get().toInt() and 0xFF
            val flags = hdr.get().toInt() and 0xFF
            hdr.position(cursor + 8)
            val fragLen = hdr.short.toInt() and 0xFFFF
            val authLen = hdr.short.toInt() and 0xFFFF
            if (ver != 5 || ptype != 0 || fragLen < 24) {
                throw IOException("SMB srvsvc RPC 响应异常 (ptype=$ptype)")
            }

            while (buf.size - cursor < fragLen) {
                val more = readMore() ?: break
                if (more.isEmpty()) break
                rawStream.write(more)
                buf = rawStream.toByteArray()
            }
            if (buf.size - cursor < fragLen) break

            val stubEnd = (cursor + fragLen - authLen).coerceAtLeast(cursor + 24)
            val stubSliceLen = stubEnd - (cursor + 24)
            if (stubSliceLen > 0) {
                stubAcc.write(buf, cursor + 24, stubSliceLen)
            }
            cursor += fragLen
            if ((flags and 0x02) != 0) break // PFC_LAST_FRAG
        }
        return stubAcc.toByteArray()
    }

    internal fun parseNetrShareEnumStub(stub: ByteArray, includeHiddenDollarShares: Boolean = false): List<String> {
        if (stub.size < 20) return emptyList()
        val bb = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)

        fun align4() {
            val rem = bb.position() and 3
            if (rem != 0) {
                val next = (bb.position() + (4 - rem)).coerceAtMost(bb.limit())
                bb.position(next)
            }
        }

        fun readNdrUnicodeString(): String {
            align4()
            if (bb.remaining() < 12) return ""
            bb.int // max_count
            val offset = bb.int
            val actualCount = bb.int
            if (actualCount <= 0 || actualCount > 32768) return ""
            val byteCount = actualCount * 2
            if (bb.remaining() < byteCount) return ""
            val strBytes = ByteArray(byteCount)
            bb.get(strBytes)
            val skipChars = (offset * 2).coerceIn(0, byteCount)
            val rawStr = String(strBytes, skipChars, byteCount - skipChars, Charsets.UTF_16LE)
            return rawStr.trimEnd('\u0000')
        }

        val level = bb.int
        val switchLevel = bb.int
        if (level != 1 || switchLevel != 1) return emptyList()
        val ctrPtr = bb.int
        if (ctrPtr == 0 || bb.remaining() < 8) return emptyList()

        val entriesRead = bb.int
        val bufferPtr = bb.int
        if (entriesRead <= 0 || entriesRead > 4096 || bufferPtr == 0 || bb.remaining() < 4) {
            return emptyList()
        }

        val maxCount = bb.int
        val structCount = minOf(entriesRead, maxCount)
        if (bb.remaining() < structCount * 12) return emptyList()

        data class RawShareHeader(val namePtr: Int, val type: Int, val remarkPtr: Int)
        val headers = ArrayList<RawShareHeader>(structCount)
        for (i in 0 until structCount) {
            headers += RawShareHeader(
                namePtr = bb.int,
                type = bb.int,
                remarkPtr = bb.int
            )
        }

        val shares = ArrayList<String>(structCount)
        for (h in headers) {
            val name = if (h.namePtr != 0) readNdrUnicodeString() else ""
            if (h.remarkPtr != 0) readNdrUnicodeString() // advance cursor past remark string
            if (name.isBlank()) continue
            val baseType = h.type and STYPE_MASK
            val isSpecial = (h.type and STYPE_SPECIAL_FLAG) != 0
            val isDollarHidden = name.endsWith("$")
            val isIpcOrPrint = name.equals("IPC$", ignoreCase = true) || name.equals("print$", ignoreCase = true)
            if (baseType == STYPE_DISKTREE && !isIpcOrPrint) {
                if (includeHiddenDollarShares || (!isSpecial && !isDollarHidden)) {
                    shares += name
                }
            }
        }
        return shares.distinct().sortedBy { it.lowercase(Locale.ROOT) }
    }

    // ================= NFSv3 ONC-RPC Portmap (111) + MOUNTPROC3_EXPORT (100005) =================

    private const val PMAP_PROG = 100000
    private const val PMAP_VERS = 2
    private const val PMAPPROC_GETPORT = 3

    private const val MOUNT_PROG = 100005
    private const val MOUNT_VERS_3 = 3
    private const val MOUNT_VERS_1 = 1
    private const val MOUNTPROC_EXPORT = 5
    private const val IPPROTO_TCP = 6
    private const val DEFAULT_MOUNTD_PORT = 20048

    fun discoverNfsExports(host: String, timeoutMs: Int = 4_500): List<String> {
        val cleanHost = host.trim()
        require(cleanHost.isNotEmpty()) { "主机地址不能为空" }

        val mountPortV3 = runCatching { queryPortmapperTcp(cleanHost, MOUNT_PROG, MOUNT_VERS_3, timeoutMs) }.getOrDefault(0)
        if (mountPortV3 in 1..65535) {
            runCatching { queryMountExportsTcp(cleanHost, mountPortV3, MOUNT_VERS_3, timeoutMs) }
                .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }

        val mountPortV1 = runCatching { queryPortmapperTcp(cleanHost, MOUNT_PROG, MOUNT_VERS_1, timeoutMs) }.getOrDefault(0)
        if (mountPortV1 in 1..65535) {
            runCatching { queryMountExportsTcp(cleanHost, mountPortV1, MOUNT_VERS_1, timeoutMs) }
                .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }

        // Fallback directly to standard Linux rpc.mountd port 20048 if rpcbind 111 is firewalled
        return queryMountExportsTcp(cleanHost, DEFAULT_MOUNTD_PORT, MOUNT_VERS_3, timeoutMs)
    }

    internal fun buildRpcCallPayload(
        xid: Int,
        prog: Int,
        vers: Int,
        proc: Int,
        argsBytes: ByteArray = ByteArray(0)
    ): ByteArray {
        val bb = ByteBuffer.allocate(40 + argsBytes.size).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(xid)
        bb.putInt(0) // msg_type = CALL (0)
        bb.putInt(2) // rpcvers = 2
        bb.putInt(prog)
        bb.putInt(vers)
        bb.putInt(proc)
        // cred = AUTH_NONE (flavor=0, len=0)
        bb.putInt(0)
        bb.putInt(0)
        // verf = AUTH_NONE (flavor=0, len=0)
        bb.putInt(0)
        bb.putInt(0)
        if (argsBytes.isNotEmpty()) bb.put(argsBytes)
        return bb.array()
    }

    internal fun buildPortmapGetPortArgs(targetProg: Int, targetVers: Int, proto: Int = IPPROTO_TCP): ByteArray {
        val bb = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(targetProg)
        bb.putInt(targetVers)
        bb.putInt(proto)
        bb.putInt(0)
        return bb.array()
    }

    private fun queryPortmapperTcp(host: String, targetProg: Int, targetVers: Int, timeoutMs: Int): Int {
        val xid = (System.nanoTime().toInt() and 0x7FFFFFFF) xor 0x13572468
        val call = buildRpcCallPayload(
            xid = xid,
            prog = PMAP_PROG,
            vers = PMAP_VERS,
            proc = PMAPPROC_GETPORT,
            argsBytes = buildPortmapGetPortArgs(targetProg, targetVers, IPPROTO_TCP)
        )
        val reply = sendOncRpcTcp(host, 111, call, timeoutMs)
        val body = stripAcceptedRpcReplyHeader(reply, xid)
        if (body.remaining() < 4) return 0
        return body.int
    }

    private fun queryMountExportsTcp(host: String, port: Int, mountVers: Int, timeoutMs: Int): List<String> {
        val xid = (System.nanoTime().toInt() and 0x7FFFFFFF) xor 0x24681357
        val call = buildRpcCallPayload(
            xid = xid,
            prog = MOUNT_PROG,
            vers = mountVers,
            proc = MOUNTPROC_EXPORT
        )
        val reply = sendOncRpcTcp(host, port, call, timeoutMs)
        return parseMountExportReply(reply, xid)
    }

    internal fun parseMountExportReply(replyBytes: ByteArray, expectedXid: Int): List<String> {
        val bb = stripAcceptedRpcReplyHeader(replyBytes, expectedXid)
        val exports = ArrayList<String>()

        fun readXdrString(): String {
            if (bb.remaining() < 4) throw EOFException("Truncated XDR string length")
            val len = bb.int
            if (len < 0 || len > 4096 || bb.remaining() < len) throw IOException("Invalid XDR string length: $len")
            val raw = ByteArray(len)
            bb.get(raw)
            val pad = (4 - (len and 3)) and 3
            if (bb.remaining() < pad) throw EOFException("Truncated XDR padding")
            bb.position(bb.position() + pad)
            return String(raw, Charsets.UTF_8).trim()
        }

        var guard = 0
        while (bb.remaining() >= 4 && guard++ < 512) {
            val valueFollows = bb.int
            if (valueFollows == 0) break
            if (valueFollows != 1) throw IOException("Invalid exportnode flag: $valueFollows")
            val dirPath = readXdrString()
            if (dirPath.isNotEmpty()) {
                val normalized = if (dirPath.startsWith("/")) dirPath else "/$dirPath"
                exports += normalized.trimEnd('/').ifEmpty { "/" }
            }
            // Skip `groups` linked list (`groupnode *ex_groups`)
            var grpGuard = 0
            while (bb.remaining() >= 4 && grpGuard++ < 512) {
                val groupFollows = bb.int
                if (groupFollows == 0) break
                if (groupFollows != 1) throw IOException("Invalid groupnode flag: $groupFollows")
                readXdrString()
            }
        }
        return exports.distinct().sortedBy { it.lowercase(Locale.ROOT) }
    }

    private fun stripAcceptedRpcReplyHeader(replyBytes: ByteArray, expectedXid: Int): ByteBuffer {
        val bb = ByteBuffer.wrap(replyBytes).order(ByteOrder.BIG_ENDIAN)
        if (bb.remaining() < 24) throw IOException("RPC 响应过短")
        val rxid = bb.int
        if (rxid != expectedXid) throw IOException("RPC XID 不匹配")
        val msgType = bb.int
        val replyStat = bb.int
        if (msgType != 1 || replyStat != 0) throw IOException("RPC 调用被拒绝 (stat=$replyStat)")
        bb.int // verf flavor
        val verfLen = bb.int
        if (verfLen < 0 || verfLen > 1024 || bb.remaining() < verfLen + 4) throw IOException("RPC Verifier 非法")
        val paddedVerf = verfLen + ((4 - (verfLen and 3)) and 3)
        bb.position(bb.position() + paddedVerf)
        val acceptStat = bb.int
        if (acceptStat != 0) throw IOException("RPC 过程返回错误码 ($acceptStat)")
        return bb
    }

    private fun sendOncRpcTcp(host: String, port: Int, callPayload: ByteArray, timeoutMs: Int): ByteArray {
        LanNetworkUtils.lanAwareSocketFactory.createSocket().use { sock ->
            sock.soTimeout = timeoutMs
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            val out = DataOutputStream(sock.getOutputStream())
            // ONC-RPC Record Marking: bit 31 = 1 (last fragment) | payload length
            out.writeInt(0x80000000.toInt() or callPayload.size)
            out.write(callPayload)
            out.flush()

            val input = DataInputStream(sock.getInputStream())
            val reassembled = ByteArrayOutputStream(512)
            var frags = 0
            while (frags++ < 64) {
                val mark = input.readInt()
                val isLast = (mark and 0x80000000.toInt()) != 0
                val len = mark and 0x7FFFFFFF
                if (len < 0 || len > 4 * 1024 * 1024) throw IOException("ONC-RPC 分片过大: $len")
                if (len > 0) {
                    val chunk = ByteArray(len)
                    input.readFully(chunk)
                    reassembled.write(chunk)
                }
                if (isLast) break
            }
            return reassembled.toByteArray()
        }
    }
}
