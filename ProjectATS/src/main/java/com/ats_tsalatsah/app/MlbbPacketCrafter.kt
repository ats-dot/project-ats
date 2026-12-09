package com.ats_tsalatsah.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * Craft raw MLBB binary packets buat dikirim langsung ke game server.
 *
 * Header format (14 bytes), berdasarkan hasil RE game server traffic:
 *   [0-3]  total packet length (4 bytes, Big-Endian)
 *   [4-7]  opcode (4 bytes, Big-Endian)
 *   [8]    = 0x01
 *   [9]    = 0x01
 *   [10]   appSeq counter (1 byte, increment per packet)
 *   [11]   sub-counter (1 byte, biasanya 0x00)
 *   [12]   = 0x45  (magic byte, constant)
 *   [13]   body length (1 byte, max 255)
 *   [14+]  body
 *
 * Opcodes confirmed dari libgame.so RE / community RE:
 *   0x7000914e = LOGIN
 *   0x7000a6f9 = BELI_PRODUK (TopUp)
 *   0x7000bbea = KLAIM_BBC (BBC Gift Claim)
 *   0x700093a0 = KLAIM_VG  (VG weekly claim)
 */
object MlbbPacketCrafter {

    // ─── Opcodes ──────────────────────────────────────────────────────────────
    private val OP_LOGIN     = 0x7000914e.toInt()
    private val OP_TOPUP     = 0x7000a6f9.toInt()
    private val OP_KLAIM_BBC = 0x7000bbea.toInt()
    private val OP_KLAIM_VG  = 0x700093a0.toInt()

    // Session counter — increment per packet (wraps at 255)
    @Volatile private var appSeq: Byte = 0x00
    @Synchronized private fun nextSeq(): Byte = appSeq++

    // ─── Public craft methods ─────────────────────────────────────────────────

    fun craftLogin(
        authKey: String,
        deviceId: String,
        country: String = "ID",
        version: String = "2.2.26.1235.4"
    ): ByteArray {
        val body = buildLoginBodyFormatA(authKey, deviceId, country, version)
        return build(OP_LOGIN, body, nextSeq())
    }

    fun craftLoginFormatB(
        authKey: String,
        deviceId: String,
        country: String = "ID"
    ): ByteArray {
        val body = buildLoginBodyFormatB(authKey, deviceId, country)
        return build(OP_LOGIN, body, nextSeq())
    }

    fun craftLoginProbe(): ByteArray {
        return build(OP_LOGIN, byteArrayOf(), nextSeq())
    }

    fun craftLoginVariant(
        authKey: String,
        deviceId: String,
        bodyLenOverride: Int = -1,
        country: String = "ID",
        version: String = "2.2.26.1235.4"
    ): ByteArray {
        val body = buildLoginBodyFormatA(authKey, deviceId, country, version)
        val bLen: Byte = when {
            bodyLenOverride < 0 -> (body.size and 0xFF).toByte()
            else                -> (bodyLenOverride and 0xFF).toByte()
        }
        return build(OP_LOGIN, body, nextSeq(), bodyLenOverride = bLen)
    }

    fun craftLoginNaked(): ByteArray = build(OP_LOGIN, byteArrayOf(), nextSeq())

    fun craftVgKlaim(variant: Int = 1): ByteArray {
        val body = ByteBuffer.allocate(4)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(variant)
            .array()
        return build(OP_KLAIM_VG, body, nextSeq())
    }

    fun craftBbcKirim(targetId: String = ""): ByteArray {
        val body = if (targetId.isEmpty()) {
            byteArrayOf(0x00)
        } else {
            val tb = targetId.toByteArray(Charsets.UTF_8)
            byteArrayOf(tb.size.toByte()) + tb
        }
        return build(OP_KLAIM_BBC, body, nextSeq())
    }

    fun craftTopup500DM(productId: Int = 500): ByteArray {
        val body = ByteBuffer.allocate(8)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(productId)
            .putInt(1)
            .array()
        return build(OP_TOPUP, body, nextSeq())
    }

    // ─── Packet builder ───────────────────────────────────────────────────────

    private fun build(
        opcode: Int,
        body: ByteArray,
        seq: Byte,
        bodyLenOverride: Byte? = null
    ): ByteArray {
        val total = 14 + body.size
        val p = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        p.putInt(total)
        p.putInt(opcode)
        p.put(0x01)
        p.put(0x01)
        p.put(seq)
        p.put(0x00)
        p.put(0x45)
        p.put(bodyLenOverride ?: (body.size and 0xFF).toByte())
        p.put(body)
        return p.array()
    }

    // ─── Login body builders ─────────────────────────────────────────────────

    private fun buildLoginBodyFormatA(
        authKey: String,
        deviceId: String,
        country: String,
        version: String
    ): ByteArray {
        val fields = listOf(
            "auth_key"   to authKey,
            "account"    to deviceId,
            "country"    to country,
            "ver"        to version,
            "platform"   to "android",
            "sdk_ver"    to "30",
            "channel"    to "and_taptap"
        )

        val buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(fields.size.toShort())
        for ((k, v) in fields) {
            val kb = k.toByteArray(Charsets.UTF_8)
            val vb = v.toByteArray(Charsets.UTF_8)
            buf.putShort(kb.size.toShort())
            buf.put(kb)
            buf.putShort(vb.size.toShort())
            buf.put(vb)
        }

        val len = buf.position()
        return buf.array().copyOf(len)
    }

    private fun buildLoginBodyFormatB(
        authKey: String,
        deviceId: String,
        country: String
    ): ByteArray {
        fun encodeField(fieldNum: Int, value: String): ByteArray {
            val tag = (fieldNum shl 3) or 2
            val bytes = value.toByteArray(Charsets.UTF_8)
            val tagBuf = encodeVarint(tag.toLong())
            val lenBuf = encodeVarint(bytes.size.toLong())
            return tagBuf + lenBuf + bytes
        }
        return encodeField(1, authKey) + encodeField(2, deviceId) + encodeField(3, country)
    }

    private fun encodeVarint(value: Long): ByteArray {
        var v = value
        val buf = mutableListOf<Byte>()
        do {
            var b = (v and 0x7F).toByte()
            v = v ushr 7
            if (v != 0L) b = (b.toInt() or 0x80).toByte()
            buf.add(b)
        } while (v != 0L)
        return buf.toByteArray()
    }

    // ─── VG Klaim (PCAP-confirmed) ───────────────────────────────────────────

    fun craftVgQuery(sessionToken: ByteArray): ByteArray {
        val body = byteArrayOf(0x02, 0x01, 0x83.toByte(), 0x03, 0x45, 0x0c, 0x70, 0x00) +
                   sessionToken +
                   byteArrayOf(0x52, 0x01, 0x00, 0x01, 0x80.toByte(), 0x80.toByte())
        return be32(8 + body.size) + be32(0x7000CE82.toInt()) + body
    }

    fun craftVgClaim(): ByteArray {
        val actId  = byteArrayOf(0xa5.toByte(), 0xa9.toByte(), 0x01)
        val itemId = byteArrayOf(0xe5.toByte(), 0x97.toByte(), 0x1f)
        val body = byteArrayOf(0x02, 0x01, 0x9d.toByte(), 0x03, 0x45, 0x12, 0x70, 0x00) +
                   actId +
                   byteArrayOf(0x01) +
                   itemId +
                   byteArrayOf(0x02, 0x01, 0x64, 0x01, 0x00, 0x0b, 0x00, 0x01, 0x80.toByte(), 0x80.toByte())
        return be32(8 + body.size) + be32(0x70008E85.toInt()) + body
    }

    // ─── Klaim reward TCP injection (PCAP-confirmed) ────────────────────────

    fun craftKlaimHadiahPembaruan(seq: Int): ByteArray {
        val seqHi = (seq shr 8).toByte()
        val seqLo = seq.toByte()
        val body = byteArrayOf(
            0x02, 0x01, seqHi, seqLo,
            0x45, 0x0a, 0x70, 0x00,
            0xdb.toByte(), 0xc9.toByte(), 0xc2.toByte(), 0xdd.toByte(), 0x09,
            0x01, 0x01,
            0x80.toByte(), 0x80.toByte()
        )
        return be32(8 + body.size) + be32(0x7000a09b.toInt()) + body
    }

    fun craftKlaimVgCoin(seq: Int): ByteArray {
        val seqHi = (seq shr 8).toByte()
        val seqLo = seq.toByte()
        val body = byteArrayOf(
            0x02, 0x01, seqHi, seqLo,
            0x45, 0x0c, 0x70, 0x00,
            0xef.toByte(), 0xd5.toByte(), 0xa1.toByte(), 0xd8.toByte(), 0x09,
            0x52, 0x01, 0x00, 0x01,
            0x80.toByte(), 0x80.toByte()
        )
        return be32(8 + body.size) + be32(0x7000ce82.toInt()) + body
    }

    fun craftKlaimVerifikasiUsia(seq: Int): ByteArray {
        val seqHi = (seq shr 8).toByte()
        val seqLo = seq.toByte()
        val body = byteArrayOf(
            0x02, 0x01, seqHi, seqLo,
            0x45, 0x0e, 0x70, 0x00,
            0xae.toByte(), 0xde.toByte(), 0x8a.toByte(), 0xdc.toByte(), 0x09,
            0x52, 0x01, 0x00, 0x01, 0x03, 0x01,
            0x80.toByte(), 0x80.toByte()
        )
        return be32(8 + body.size) + be32(0x7000fa94.toInt()) + body
    }

    // ─── TopUp PURCHASE REQUEST (PCAP-confirmed) ───────────────────────

    fun craftTopupBuyRaw(
        seqno: Int,
        sku: String = "com.moonton.diamond_500",
        token: ByteArray = ByteArray(4).also { java.util.Random().nextBytes(it) }
    ): ByteArray {
        require(token.size == 4) { "token must be exactly 4 bytes" }
        val skuBytes  = sku.toByteArray(Charsets.US_ASCII)
        val innerLen  = (9 + skuBytes.size).toByte()
        val seqVarint = encodeVarint(seqno.toLong())
        val body = byteArrayOf(0x01, 0x01) +
                   seqVarint +
                   byteArrayOf(0x45, innerLen, 0x70, 0x00) +
                   token +
                   skuBytes +
                   byteArrayOf(0x02, 0x02, 0x80.toByte(), 0x80.toByte())
        return be32(8 + body.size) + be32(0x7000a6f9.toInt()) + body
    }

    private fun be32(v: Int): ByteArray = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()
    )

    // ─── Hex utils ────────────────────────────────────────────────────────────

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it) }

    fun parseResponseHeader(bytes: ByteArray): String {
        if (bytes.size < 14) return "Response too short (${bytes.size} bytes)"
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val len    = bb.int
        val opcode = bb.int
        val b8     = bb.get()
        val b9     = bb.get()
        val seq    = bb.get()
        val sub    = bb.get()
        val magic  = bb.get()
        val blen   = bb.get()
        return buildString {
            appendLine("=== Response Header ===")
            appendLine("total_len : $len (0x${"%08X".format(len)})")
            appendLine("opcode    : 0x${"%08X".format(opcode)}")
            appendLine("b[8]      : 0x${"%02X".format(b8)}")
            appendLine("b[9]      : 0x${"%02X".format(b9)}")
            appendLine("appSeq    : 0x${"%02X".format(seq)}")
            appendLine("sub       : 0x${"%02X".format(sub)}")
            appendLine("magic     : 0x${"%02X".format(magic)}")
            appendLine("body_len  : $blen")
            if (bytes.size > 14) {
                val body = bytes.drop(14).toByteArray()
                appendLine("body hex  : ${toHex(body)}")
                try {
                    val str = body.toString(Charsets.UTF_8)
                    if (str.all { it.code in 32..126 }) appendLine("body str  : $str")
                } catch (_: Exception) {}
            }
        }
    }
}
