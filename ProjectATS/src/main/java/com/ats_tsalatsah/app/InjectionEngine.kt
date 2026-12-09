// File: InjectionEngine.kt | Runtime: Android | Target: MLBB BBC gift packet (op=70009b5e)
// Vektor B: swap Receiver ID di packet gift final send sebelum diteruskan ke server
// Efek: server menerima request BBC gift dengan receiver ID berbeda → gift dikirim ke akun lain
package com.ats_tsalatsah.app

import android.util.Log
import com.github.luben.zstd.Zstd
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/*
 * InjectionEngine: intercept dan modifikasi packet MLBB di layer TunProxy.
 *
 * Saat ini mendukung satu injection point:
 *   op=70009b5e  (C→S, 116–117B) — BBC Gift Final Send
 *   → Swap Receiver ID (10 byte ASCII, field tag 4b 0a) ke targetId
 *
 * Cara pakai:
 *   1. Set [targetReceiverId] sebelum inject berlangsung
 *   2. Daftarkan [onServerData] callback di MlbbTcpSession untuk data C→S
 *   3. Panggil [processClientPacket] di callback itu — terima ByteArray hasil modif
 *
 * Packet MLBB format:
 *   [totalLen: 4B BE][opcode: 4B BE][body...][80 80]
 */
object InjectionEngine {

    private const val TAG = "InjectionEngine"

    // Opcode BBC Gift Final Send (C→S)
    private val OPCODE_BBC_GIFT_SEND = byteArrayOf(0x70.toByte(), 0x00, 0x9b.toByte(), 0x5e)

    // Field tag Receiver ID di body packet
    private val TAG_RECEIVER_ID = byteArrayOf(0x4b, 0x0a)

    // Field tag Sender ID (pengirim gift): 4c 0a + 10 byte ASCII = ID akun pengirim
    private val TAG_SENDER_ID = byteArrayOf(0x4c, 0x0a)

    // Panjang ID MLBB selalu 10 digit ASCII
    private const val ID_LEN = 10

    /**
     * Target receiver ID yang akan diinject. Set ini sebelum send flow berlangsung.
     * Harus tepat 10 karakter digit ASCII (mis. "2191503950").
     * null = injection dinonaktifkan, packet diteruskan apa adanya.
     */
    @Volatile var targetReceiverId: String? = null

    /**
     * Callback: dipanggil setiap kali inject berhasil dilakukan.
     * Parameter: (originalId: String, replacedId: String)
     */
    @Volatile var onInjected: ((original: String, replaced: String) -> Unit)? = null

    /**
     * Callback: dipanggil kalau packet adalah BBC send tapi inject dilewati
     * (targetReceiverId null, format salah, atau ID sama).
     */
    @Volatile var onSkipped: ((reason: String) -> Unit)? = null

    // ─── 2-byte session seq tracking (dari C→S paket MLBB) ───────────────────

    /**
     * Seq 2-byte terakhir yang dilihat dari C→S stream.
     * -1 = belum ada paket yang ditrack.
     * Diupdate dari MlbbTcpSession.trackAndPatch() tiap paket C→S lewat.
     */
    private val lastSeq2 = AtomicInteger(-1)

    /**
     * Dipanggil dari MlbbTcpSession.trackAndPatch() untuk tiap C→S payload.
     * Baca bytes [10][11] sebagai 2-byte BE seq counter.
     */
    fun trackClientSeq(data: ByteArray) {
        if (data.size < 12) return
        // Sanity: harus paket MLBB (opcode top byte = 0x70)
        if (data[4].toUByte().toInt() != 0x70) return
        // FIX: hanya paket 02 01 prefix (klaim-type) yang punya seq di byte[10][11].
        if (data[8] != 0x02.toByte() || data[9] != 0x01.toByte()) return
        val hi = data[10].toUByte().toInt()
        val lo = data[11].toUByte().toInt()
        lastSeq2.set((hi shl 8) or lo)
    }

    /**
     * Return seq 2-byte berikutnya untuk digunakan di klaim paket.
     * Fallback ke 0x0010 kalau belum ada paket yang ditrack.
     */
    fun nextSeq2(): Int {
        val before = lastSeq2.get()
        val next = lastSeq2.updateAndGet { cur ->
            if (cur < 0) 0x0010 else (cur + 1) and 0xFFFF
        }
        AppLog.add("[SEQ2] lastSeq2: 0x${"%04x".format(if (before < 0) -1 else before)} → next: 0x${"%04x".format(next)}")
        return next
    }

    // ─── TopUp varint seq tracking (dari C→S paket 01-prefix) ───────────────

    private val lastTopupSeq = AtomicInteger(-1)

    /** Decode varint protobuf (1 atau 2 byte) dari [data] mulai [offset]. -1 jika invalid. */
    private fun readVarint(data: ByteArray, offset: Int): Int {
        if (offset >= data.size) return -1
        val b0 = data[offset].toUByte().toInt()
        return if (b0 and 0x80 == 0) {
            b0
        } else {
            if (offset + 1 >= data.size) return -1
            val b1 = data[offset + 1].toUByte().toInt()
            (b0 and 0x7F) or (b1 shl 7)
        }
    }

    private fun trackTopupSeq(data: ByteArray, seqOffset: Int) {
        val seq = readVarint(data, seqOffset)
        if (seq >= 0) lastTopupSeq.set(seq)
    }

    /** Return seq TopUp berikutnya. Fallback 1 kalau belum ada yang ditrack. */
    fun nextTopupSeq(): Int {
        val before = lastTopupSeq.get()
        val next = lastTopupSeq.updateAndGet { cur ->
            if (cur < 0) 1 else cur + 1
        }
        AppLog.add("[SEQ-TOPUP] lastTopupSeq: $before → next: $next (0x${"%04x".format(next)})")
        return next
    }

    /** Encode int ke varint protobuf: 1 byte jika < 128, 2 byte jika 128–16383. */
    fun encodeVarint(value: Int): ByteArray = if (value < 128) {
        byteArrayOf(value.toByte())
    } else {
        byteArrayOf((value and 0x7F or 0x80).toByte(), (value ushr 7).toByte())
    }

    /**
     * Patch seq varint di [template] pada [seqOffset] dengan [newSeq].
     * Handle perubahan panjang varint (1↔2 byte): rebuild array + fix frameLen header.
     */
    fun patchSeqInTemplate(template: ByteArray, seqOffset: Int, newSeq: Int): ByteArray {
        val oldB0 = template[seqOffset].toUByte().toInt()
        val oldLen = if (oldB0 and 0x80 == 0) 1 else 2
        val newBytes = encodeVarint(newSeq)
        val newLen = newBytes.size
        val sizeDelta = newLen - oldLen

        if (sizeDelta == 0 && template[seqOffset] == newBytes[0] &&
            (newLen == 1 || template[seqOffset + 1] == newBytes[1])) {
            return template.copyOf()
        }

        val result = ByteArray(template.size + sizeDelta)
        System.arraycopy(template, 0, result, 0, seqOffset)
        System.arraycopy(newBytes, 0, result, seqOffset, newLen)
        System.arraycopy(
            template, seqOffset + oldLen,
            result, seqOffset + newLen,
            template.size - seqOffset - oldLen
        )
        if (sizeDelta != 0) {
            val newFrameLen = result.size
            result[0] = (newFrameLen ushr 24).toByte()
            result[1] = (newFrameLen ushr 16).toByte()
            result[2] = (newFrameLen ushr  8).toByte()
            result[3] = (newFrameLen and 0xFF).toByte()
        }
        return result
    }

    // ─── S→C klaim response watcher ──────────────────────────────────────────

    private val KLAIM_RESPONSE_OPCODES = mapOf(
        0x7000a19b to "HadiahPembaruan",
        0x7000cf82 to "VgCoinSupply",
        0x7000fb94 to "VerifikasiUsia",
        0x7000a39c to "GenericSuccessAck",
        0x7000859a to "AdvServerKlaim",
        0x7000a79c to "DiamondCredit",
        0x7000ad9c to "AdvServerKlaimAck1",
        0x7000b99c to "AdvServerKlaimData",
        0x7000fc98 to "AdvServerToken",
        0x7000cf95 to "AdvServerSelectAck",
        0x7000bcea to "BbcEntityGiftAck",
        0x7000b4ea to "BbcEntityGiftResult"
    )

    val topUpConfirmed = AtomicBoolean(false)
    fun clearTopUpFlag() = topUpConfirmed.set(false)
    fun isTopUpConfirmed() = topUpConfirmed.get()

    val advServerKlaimConfirmed = AtomicBoolean(false)
    fun clearAdvServerKlaimFlag() = advServerKlaimConfirmed.set(false)
    fun isAdvServerKlaimConfirmed() = advServerKlaimConfirmed.get()

    val advKlaimSentTime = AtomicLong(0L)
    val topupBuySentTime = AtomicLong(0L)

    val cf95SelectAckReceived = AtomicBoolean(false)
    fun clearCf95Flag() = cf95SelectAckReceived.set(false)
    fun isCf95Received() = cf95SelectAckReceived.get()

    // ─── Template capture untuk full TCP ────────────────────────────────

    @Volatile var capturedFc98Token: ByteArray? = null
        private set

    private val capturedPergiTemplateRef = AtomicReference<ByteArray?>(null)
    val capturedPergiTemplate: ByteArray? get() = capturedPergiTemplateRef.get()
    val hasPergiTemplate: Boolean get() = capturedPergiTemplateRef.get() != null

    private val capturedTopupOpenRef   = AtomicReference<ByteArray?>(null)
    private val capturedTopupChargeRef = AtomicReference<ByteArray?>(null)
    private val capturedTopupBuyRef    = AtomicReference<ByteArray?>(null)
    val capturedTopupOpen:   ByteArray? get() = capturedTopupOpenRef.get()
    val capturedTopupCharge: ByteArray? get() = capturedTopupChargeRef.get()
    val capturedTopupBuy:    ByteArray? get() = capturedTopupBuyRef.get()
    val hasTopupTemplates: Boolean
        get() = capturedTopupOpenRef.get() != null &&
                capturedTopupChargeRef.get() != null &&
                capturedTopupBuyRef.get() != null

    val capturedBbcSenderUid = AtomicLong(-1L)

    val bbcGiftRefReceived    = AtomicBoolean(false)
    val bbcGiftRef            = AtomicLong(-1L)
    val bbcGiftResultReceived = AtomicBoolean(false)
    fun clearBbcGiftState() {
        bbcGiftRefReceived.set(false)
        bbcGiftRef.set(-1L)
        bbcGiftResultReceived.set(false)
    }

    private val capturedFb98TemplateRef   = AtomicReference<ByteArray?>(null)
    private val capturedCe95TemplateRef   = AtomicReference<ByteArray?>(null)
    private val capturedKlaim849aRef      = AtomicReference<ByteArray?>(null)
    val capturedFb98Template:  ByteArray? get() = capturedFb98TemplateRef.get()
    val capturedCe95Template:  ByteArray? get() = capturedCe95TemplateRef.get()
    val capturedKlaim849a:     ByteArray? get() = capturedKlaim849aRef.get()
    val hasAdvServerKlaimTemplates: Boolean
        get() = capturedCe95TemplateRef.get() != null &&
                capturedKlaim849aRef.get() != null

    @Volatile private var zstdReassemblyBuf: ByteArray? = null

    /**
     * Dipanggil dari MlbbTcpSession.serverReadLoop() untuk tiap S→C data chunk.
     * Scan untuk opcode response klaim dan log hasilnya ke AppLog.
     */
    fun processServerPacket(data: ByteArray, len: Int) {
        if (len < 1) return

        val effective: ByteArray
        val effectiveLen: Int
        val pending = zstdReassemblyBuf
        if (pending != null) {
            effective = pending + data.copyOf(len)
            effectiveLen = effective.size
            zstdReassemblyBuf = null
            AppLog.add("[INJ] ZstdBlk reassembled: ${pending.size}B + ${len}B = ${effectiveLen}B")
        } else {
            effective = if (len == data.size) data else data.copyOf(len)
            effectiveLen = len
        }

        if (effectiveLen < 8) return
        var offset = 0
        while (offset + 8 <= effectiveLen) {

            // --- ZSTD PREFIXED BLOCK: [10][len:3B BE][28 B5 2F FD ...compressed...] ---
            if (effective[offset] == 0x10.toByte() &&
                offset + 7 < effectiveLen &&
                effective[offset + 4] == 0x28.toByte() &&
                effective[offset + 5] == 0xB5.toByte() &&
                effective[offset + 6] == 0x2F.toByte() &&
                effective[offset + 7] == 0xFD.toByte()) {

                val zstdLen = ((effective[offset + 1].toUByte().toInt() shl 16) or
                               (effective[offset + 2].toUByte().toInt() shl  8) or
                                effective[offset + 3].toUByte().toInt())

                if (zstdLen <= 0) {
                    AppLog.add("[INJ] ZstdBlk invalid len=$zstdLen offset=$offset — skip header")
                    offset += 4
                    continue
                }

                val srcOffset   = offset + 4
                val srcAvail    = effectiveLen - srcOffset
                val actualFrameSize = zstdFrameCompressedSize(effective, srcOffset, srcAvail)
                if (actualFrameSize < 0) {
                    AppLog.add("[INJ] ZstdBlk fragment: dstHint=$zstdLen have=$srcAvail, buffering ${effectiveLen - offset}B")
                    zstdReassemblyBuf = effective.copyOfRange(offset, effectiveLen)
                    break
                }

                val compressed = effective.copyOfRange(srcOffset, srcOffset + actualFrameSize)
                var dstSize = maxOf(zstdLen, 4096)
                var decompressed: ByteArray? = null
                var decompError: String? = null
                while (dstSize <= 32_000_000) {
                    val dst = ByteArray(dstSize)
                    try {
                        val r = Zstd.decompressByteArray(dst, 0, dstSize, compressed, 0, compressed.size)
                        if (!Zstd.isError(r)) {
                            decompressed = dst.copyOf(r.toInt()); break
                        } else {
                            val errName = Zstd.getErrorName(r)
                            if (errName.contains("too small", ignoreCase = true)) dstSize *= 2
                            else { decompError = errName; break }
                        }
                    } catch (e: com.github.luben.zstd.ZstdException) {
                        val msg = e.message ?: "ZstdException"
                        if (msg.contains("too small", ignoreCase = true) ||
                            msg.contains("Destination", ignoreCase = true)) {
                            dstSize *= 2
                        } else {
                            decompError = msg; break
                        }
                    }
                }
                if (decompressed != null) {
                    AppLog.add("[INJ] ZstdBlk decomp offset=$offset compLen=$actualFrameSize dstHint=$zstdLen decompLen=${decompressed.size}")
                    parseFrames(decompressed, decompressed.size)
                } else {
                    val errMsg = decompError ?: "exceeded 32MB (last dstSize=${dstSize / 1_000_000}MB)"
                    AppLog.add("[INJ] ZstdBlk decomp ERROR offset=$offset compLen=$actualFrameSize dstHint=$zstdLen: $errMsg")
                }
                offset += 4 + actualFrameSize
                continue
            }

            // --- ZSTD BARE MAGIC (28 B5 2F FD) di awal frame — stop parse ---
            if (effective[offset]     == 0x28.toByte() &&
                effective[offset + 1] == 0xB5.toByte() &&
                effective[offset + 2] == 0x2F.toByte() &&
                effective[offset + 3] == 0xFD.toByte()) break

            // --- VALIDASI: MLBB frame normal dimulai dengan 0x00 ---
            if (effective[offset] != 0x00.toByte()) { offset++; continue }

            val frameLen = ((effective[offset].toUByte().toInt()     shl 24) or
                            (effective[offset + 1].toUByte().toInt() shl 16) or
                            (effective[offset + 2].toUByte().toInt() shl  8) or
                             effective[offset + 3].toUByte().toInt())
            if (frameLen < 8 || offset + frameLen > effectiveLen) break

            val opInt = ((effective[offset + 4].toUByte().toInt() shl 24) or
                         (effective[offset + 5].toUByte().toInt() shl 16) or
                         (effective[offset + 6].toUByte().toInt() shl  8) or
                          effective[offset + 7].toUByte().toInt())

            checkKlaimOpcode(opInt, effective, offset, frameLen)
            offset += frameLen
        }
    }

    /**
     * Parse header Zstd frame untuk menghitung ukuran compressed yang sebenarnya.
     */
    private fun zstdFrameCompressedSize(data: ByteArray, srcOffset: Int, srcLen: Int): Int {
        if (srcLen < 10) return -1
        var pos = srcOffset
        val end = srcOffset + srcLen

        if (pos + 4 > end) return -1
        if (data[pos]   != 0x28.toByte() || data[pos+1] != 0xB5.toByte() ||
            data[pos+2] != 0x2F.toByte() || data[pos+3] != 0xFD.toByte()) return -1
        pos += 4

        if (pos >= end) return -1
        val fhd         = data[pos++].toUByte().toInt()
        val fcsFlag     = (fhd shr 6) and 0x3
        val singleSeg   = (fhd and 0x20) != 0
        val hasChecksum = (fhd and 0x04) != 0
        val dictIdFlag  = fhd and 0x3

        if (!singleSeg) { if (pos >= end) return -1; pos++ }

        val dictIdSize = when (dictIdFlag) { 1 -> 1; 2 -> 2; 3 -> 4; else -> 0 }
        if (pos + dictIdSize > end) return -1
        pos += dictIdSize

        val fcsSize = when (fcsFlag) {
            0    -> if (singleSeg) 1 else 0
            1    -> 2
            2    -> 4
            else -> 8
        }
        if (pos + fcsSize > end) return -1
        pos += fcsSize

        while (true) {
            if (pos + 3 > end) return -1
            val bh = (data[pos].toUByte().toInt()) or
                     (data[pos+1].toUByte().toInt() shl 8) or
                     (data[pos+2].toUByte().toInt() shl 16)
            val lastBlock = bh and 1
            val blockType = (bh shr 1) and 3
            val blockSize = bh ushr 3
            pos += 3

            when (blockType) {
                0 -> { if (pos + blockSize > end) return -1; pos += blockSize }
                1 -> { if (pos >= end) return -1; pos += 1 }
                2 -> { if (pos + blockSize > end) return -1; pos += blockSize }
                else -> return -1
            }
            if (lastBlock != 0) break
        }

        if (hasChecksum) {
            if (pos + 4 > end) return -1
            pos += 4
        }

        return pos - srcOffset
    }

    private fun parseFrames(data: ByteArray, len: Int) {
        if (len < 8) return
        var offset = 0
        while (offset + 8 <= len) {
            if (data[offset]     == 0x28.toByte() &&
                data[offset + 1] == 0xB5.toByte() &&
                data[offset + 2] == 0x2F.toByte() &&
                data[offset + 3] == 0xFD.toByte()) break

            if (data[offset] != 0x00.toByte()) { offset++; continue }

            val frameLen = ((data[offset].toUByte().toInt()     shl 24) or
                            (data[offset + 1].toUByte().toInt() shl 16) or
                            (data[offset + 2].toUByte().toInt() shl  8) or
                             data[offset + 3].toUByte().toInt())
            if (frameLen < 8 || offset + frameLen > len) break

            val opInt = ((data[offset + 4].toUByte().toInt() shl 24) or
                         (data[offset + 5].toUByte().toInt() shl 16) or
                         (data[offset + 6].toUByte().toInt() shl  8) or
                          data[offset + 7].toUByte().toInt())

            checkKlaimOpcode(opInt, data, offset, frameLen)
            offset += frameLen
        }
    }

    private fun checkKlaimOpcode(opInt: Int, data: ByteArray, offset: Int, frameLen: Int) {
        val name = KLAIM_RESPONSE_OPCODES[opInt] ?: return
        val end = minOf(offset + frameLen, offset + 24)
        val bodyHex = data.slice(offset until end).joinToString(" ") { "%02x".format(it) }
        AppLog.add("[INJ] S→C KlaimResp $name op=0x${"%08x".format(opInt)} frameLen=$frameLen offset=$offset | $bodyHex")
        Log.i(TAG, "Klaim response $name op=0x${"%08x".format(opInt)} frameLen=$frameLen")
        when (opInt) {
            0x7000a39c -> {
                val now = System.currentTimeMillis()
                val advAge  = advKlaimSentTime.get().let  { if (it > 0) now - it else Long.MAX_VALUE }
                val topAge  = topupBuySentTime.get().let { if (it > 0) now - it else Long.MAX_VALUE }
                val WINDOW  = 15_000L
                when {
                    advAge  <= WINDOW && advAge  <= topAge -> {
                        advServerKlaimConfirmed.set(true)
                        AppLog.add("[INJ] 7000a39c → AdvServer CLAIM SUCCESS ✅ (${advAge}ms after 849a)")
                    }
                    topAge <= WINDOW -> {
                        topUpConfirmed.set(true)
                        AppLog.add("[INJ] 7000a39c → TopUp PURCHASE SUCCESS ✅ (${topAge}ms after a6f9)")
                    }
                    else -> {
                        advServerKlaimConfirmed.set(true)
                        topUpConfirmed.set(true)
                        AppLog.add("[INJ] 7000a39c → SUCCESS (konteks tidak diketahui — set kedua flag)")
                    }
                }
            }
            0x7000859a -> {
                advServerKlaimConfirmed.set(true)
                AppLog.add("[INJ] 7000859a → AdvServer CLAIM CONFIRMED ✅")
            }
            0x7000cf95 -> {
                cf95SelectAckReceived.set(true)
                AppLog.add("[INJ] 7000cf95 → AdvServerSelectAck ✅ — siap kirim 849a klaim")
            }
            0x7000a79c -> {
                AppLog.add("[INJ] 7000a79c → Diamond credited (TopUp)")
            }
            0x7000fc98 -> captureAdvServerToken(data, offset + 8, offset + frameLen)
            0x7000bcea -> {
                val giftRef = extractProtoVarint(data, offset + 8, offset + frameLen, 0x18)
                if (giftRef >= 0) {
                    bbcGiftRef.set(giftRef.toLong())
                    bbcGiftRefReceived.set(true)
                    AppLog.add("[BBC] 7000bcea ✅ gift_ref=$giftRef")
                } else {
                    AppLog.add("[BBC] 7000bcea WARNING: gift_ref tidak ditemukan di body")
                }
            }
            0x7000b4ea -> {
                bbcGiftResultReceived.set(true)
                AppLog.add("[BBC] 7000b4ea ✅ BBC entity gift berhasil diterima")
            }
        }
    }

    private fun captureAdvServerToken(data: ByteArray, bodyStart: Int, bodyEnd: Int) {
        for (i in bodyStart until bodyEnd - 81) {
            var ok = true
            for (j in 0 until 82) {
                val b = data[i + j].toInt() and 0xFF
                if (!((b in 0x41..0x5A) || (b in 0x61..0x7A) || (b in 0x30..0x39) ||
                      b == 0x2B || b == 0x2F || b == 0x3D || b == 0x2D || b == 0x5F)) {
                    ok = false; break
                }
            }
            if (ok) {
                capturedFc98Token = data.copyOfRange(i, i + 82)
                AppLog.add("[INJ] S→C 7000fc98 AdvServerToken captured (82B base64url) @ body+${i - bodyStart}")
                return
            }
        }
        AppLog.add("[INJ] S→C 7000fc98 AdvServerToken: token 82B tidak ditemukan (bodyLen=${bodyEnd - bodyStart})")
    }

    private fun captureClientTemplate(opInt: Int, data: ByteArray, len: Int) {
        when (opInt) {
            0x7000fb98 -> {
                capturedFb98TemplateRef.set(data.copyOf(len))
                AppLog.add("[INJ] C→S 7000fb98 captured: auth token request ${len}B")
            }
            0x7000869a -> {
                capturedPergiTemplateRef.set(data.copyOf(len))
                val seqAt1011 = if (len >= 12) ((data[10].toUByte().toInt() shl 8) or data[11].toUByte().toInt()) else -1
                AppLog.add("[INJ] C→S 7000869a captured: Pergi template ${len}B seq=$seqAt1011 (klaim-type 02 01)")
            }
            0x7000ce95 -> {
                capturedCe95TemplateRef.set(data.copyOf(len))
                AppLog.add("[INJ] C→S 7000ce95 captured: server selection ${len}B (IP list advance server)")
            }
            0x7000849a -> {
                capturedKlaim849aRef.set(data.copyOf(len))
                val seqAt1011 = if (len >= 12) ((data[10].toUByte().toInt() shl 8) or data[11].toUByte().toInt()) else -1
                AppLog.add("[INJ] C→S 7000849a captured: CLAIM template ${len}B seq=$seqAt1011 (klaim-type 02 01)")
            }
            0x7000d495 -> {
                AppLog.add("[INJ] C→S 7000d495 seen: physical server migration ${len}B (abaikan — bukan adv server confirm)")
            }
            0x7000a19a -> {
                trackTopupSeq(data, 10)
                capturedTopupOpenRef.set(data.copyOf(len))
                AppLog.add("[INJ] C→S 7000a19a captured: TopUp Open ${len}B seq=${lastTopupSeq.get()}")
            }
            0x7000cf63 -> {
                trackTopupSeq(data, 9)
                if (capturedTopupChargeRef.get() == null) {
                    capturedTopupChargeRef.set(data.copyOf(len))
                    AppLog.add("[INJ] C→S 7000cf63 captured: Charge template ${len}B seq=${lastTopupSeq.get()} (first)")
                }
            }
            0x7000a6f9 -> {
                trackTopupSeq(data, 9)
                capturedTopupBuyRef.set(data.copyOf(len))
                AppLog.add("[INJ] C→S 7000a6f9 captured: TopUp Buy ${len}B seq=${lastTopupSeq.get()}")
            }
        }
    }

    // ─── Replay crafters ─────────────────────────────────────────────────

    fun craftPergiReplay(): ByteArray? {
        val template = capturedPergiTemplateRef.get() ?: return null
        val newToken = capturedFc98Token
        val result = template.copyOf()
        if (newToken != null && newToken.size == 82) {
            val tokenOffset = findBase64Token(result, 8)
            if (tokenOffset >= 0) {
                System.arraycopy(newToken, 0, result, tokenOffset, 82)
                AppLog.add("[INJ] Pergi replay: token 82B patched @ offset $tokenOffset")
            } else {
                AppLog.add("[INJ] Pergi replay: token 82B tidak ditemukan di template (normal — 869a hanya 17B), replay as-is")
            }
        } else {
            AppLog.add("[INJ] Pergi replay: capturedFc98Token null atau bukan 82B, replay as-is")
        }
        if (result.size >= 12) {
            val newSeq = nextSeq2()
            result[10] = ((newSeq shr 8) and 0xFF).toByte()
            result[11] = (newSeq and 0xFF).toByte()
            AppLog.add("[INJ] Pergi replay: seq patched bytes[10-11] = $newSeq (0x${"%04x".format(newSeq)}) klaim-type BE")
        }
        return result
    }

    fun craftKlaim849aReplay(): ByteArray? {
        val template = capturedKlaim849aRef.get() ?: return null
        val result = template.copyOf()
        if (result.size >= 12) {
            val newSeq = nextSeq2()
            result[10] = ((newSeq shr 8) and 0xFF).toByte()
            result[11] = (newSeq and 0xFF).toByte()
            AppLog.add("[INJ] Klaim849a replay: seq patched bytes[10-11] = $newSeq (0x${"%04x".format(newSeq)}) klaim-type BE")
        }
        return result
    }

    fun craftCe95Replay(): ByteArray? {
        val template = capturedCe95TemplateRef.get() ?: return null
        val result = template.copyOf()
        if (result.size >= 12) {
            val newSeq = nextSeq2()
            result[10] = ((newSeq shr 8) and 0xFF).toByte()
            result[11] = (newSeq and 0xFF).toByte()
            AppLog.add("[INJ] Ce95 replay: seq patched bytes[10-11] = $newSeq (0x${"%04x".format(newSeq)}) klaim-type BE")
        }
        return result
    }

    fun craftChargeReplay(): ByteArray? {
        val template = capturedTopupChargeRef.get() ?: return null
        val newSeq = nextTopupSeq()
        val patched = patchSeqInTemplate(template, 9, newSeq)
        AppLog.add("[INJ] Charge replay: seq patched varint[9-10] = $newSeq (0x${"%04x".format(newSeq)}) topup-type")
        return patched
    }

    // ─── BBC entity gift craft ────────────────────────────────────────────

    fun craftBbcSetup(receiverUid: Long, itemType: Int, qty: Int): ByteArray {
        val body = encodeProtoField(1, receiverUid) +
                   encodeProtoField(2, itemType.toLong()) +
                   encodeProtoField(3, qty.toLong())
        return buildBbcFrame(0x7000bbea.toInt(), body)
    }

    fun craftBbcConfirm(senderUid: Long, receiverUid: Long, giftRef: Long, itemType: Int, qty: Int): ByteArray {
        val body = encodeProtoField(1, senderUid) +
                   encodeProtoField(2, receiverUid) +
                   encodeProtoField(3, giftRef) +
                   encodeProtoField(4, itemType.toLong()) +
                   encodeProtoField(5, qty.toLong())
        return buildBbcFrame(0x7000b3ea.toInt(), body)
    }

    private fun buildBbcFrame(opcode: Int, body: ByteArray): ByteArray {
        val totalLen = 8 + body.size + 2
        val frame = ByteArray(totalLen)
        frame[0] = (totalLen ushr 24).toByte()
        frame[1] = (totalLen ushr 16).toByte()
        frame[2] = (totalLen ushr  8).toByte()
        frame[3] = (totalLen and 0xFF).toByte()
        frame[4] = (opcode ushr 24).toByte()
        frame[5] = (opcode ushr 16).toByte()
        frame[6] = (opcode ushr  8).toByte()
        frame[7] = (opcode and 0xFF).toByte()
        System.arraycopy(body, 0, frame, 8, body.size)
        frame[totalLen - 2] = 0x80.toByte()
        frame[totalLen - 1] = 0x80.toByte()
        return frame
    }

    private fun encodeProtoField(fieldNum: Int, value: Long): ByteArray =
        encodeULongVarint((fieldNum * 8).toLong()) + encodeULongVarint(value)

    private fun encodeULongVarint(value: Long): ByteArray {
        var v = value
        val bytes = mutableListOf<Byte>()
        while (v and 0x7FL.inv() != 0L) {
            bytes.add(((v and 0x7F) or 0x80).toByte())
            v = v ushr 7
        }
        bytes.add(v.toByte())
        return bytes.toByteArray()
    }

    private fun extractProtoVarint(data: ByteArray, start: Int, end: Int, tag: Int): Int {
        var pos = start
        while (pos < end - 1) {
            if (data[pos].toInt() and 0xFF == tag) {
                return readVarint(data, pos + 1)
            }
            pos++
        }
        return -1
    }

    private fun findBase64Token(data: ByteArray, startOffset: Int): Int {
        for (i in startOffset until data.size - 81) {
            var ok = true
            for (j in 0 until 82) {
                val b = data[i + j].toInt() and 0xFF
                if (!((b in 0x41..0x5A) || (b in 0x61..0x7A) || (b in 0x30..0x39) ||
                      b == 0x2B || b == 0x2F || b == 0x3D || b == 0x2D || b == 0x5F)) {
                    ok = false; break
                }
            }
            if (ok) return i
        }
        return -1
    }

    // ─── Stats ────────────────────────────────────────────────────────────

    @Volatile var injectCount = 0
        private set
    @Volatile var skipCount = 0
        private set

    // ─── Core: process satu packet dari client ────────────────────────────

    fun processClientPacket(data: ByteArray, len: Int): ByteArray {
        if (len < 10) return data.copyOf(len)

        val opHex = data.slice(4..7).joinToString("") { "%02x".format(it) }
        val hexPrev = data.take(16).joinToString(" ") { "%02x".format(it) }
        AppLog.add("[INJ] TCP pkt len=$len op=$opHex | $hexPrev")

        val opInt4 = ((data[4].toUByte().toInt() shl 24) or
                      (data[5].toUByte().toInt() shl 16) or
                      (data[6].toUByte().toInt() shl  8) or
                       data[7].toUByte().toInt())
        captureClientTemplate(opInt4, data, len)

        if (!matchOpcode(data, OPCODE_BBC_GIFT_SEND)) return data.copyOf(len)

        AppLog.add("[INJ] Packet BBC send terdeteksi (${len}B) — cek receiver ID")
        Log.d(TAG, "BBC gift send packet detected, len=$len")

        val target = targetReceiverId
        if (target == null) {
            skip("targetReceiverId belum di-set")
            return data.copyOf(len)
        }
        if (target.length != ID_LEN || !target.all { it.isDigit() }) {
            skip("targetReceiverId tidak valid: '$target' (harus 10 digit)")
            return data.copyOf(len)
        }

        val bodyStart = 8
        val bodyEnd   = len - 2

        val receiverTagIdx = findSequence(data, TAG_RECEIVER_ID, bodyStart, bodyEnd)
        if (receiverTagIdx < 0) {
            skip("field tag 4b 0a (receiver) tidak ditemukan di body")
            return data.copyOf(len)
        }

        val receiverIdStart = receiverTagIdx + 2
        val receiverIdEnd   = receiverIdStart + ID_LEN

        if (receiverIdEnd > bodyEnd) {
            skip("receiver ID field melampaui batas packet")
            return data.copyOf(len)
        }

        val originalId = String(data, receiverIdStart, ID_LEN, Charsets.US_ASCII)

        if (originalId == target) {
            skip("receiver ID sudah '$target' — tidak perlu diubah")
            return data.copyOf(len)
        }

        val senderTagIdx = findSequence(data, TAG_SENDER_ID, bodyStart, bodyEnd)
        if (senderTagIdx >= 0 && senderTagIdx + 2 + ID_LEN <= bodyEnd) {
            val senderId = String(data, senderTagIdx + 2, ID_LEN, Charsets.US_ASCII)
            AppLog.add("[INJ] Sender: $senderId | Original receiver: $originalId → Inject: $target")
            senderId.toLongOrNull()?.let { capturedBbcSenderUid.set(it) }
        } else {
            AppLog.add("[INJ] Original receiver: $originalId → Inject: $target")
        }

        val modified = data.copyOf(len)
        val targetBytes = target.toByteArray(Charsets.US_ASCII)
        System.arraycopy(targetBytes, 0, modified, receiverIdStart, ID_LEN)

        injectCount++
        onInjected?.invoke(originalId, target)
        Log.i(TAG, "Injected: receiver $originalId → $target (packet ${len}B, inject #$injectCount)")

        return modified
    }

    // ─── Helpers ─────────────────────────────────────────────────────────

    private fun matchOpcode(data: ByteArray, expected: ByteArray): Boolean {
        if (data.size < 8) return false
        return data[4] == expected[0] &&
               data[5] == expected[1] &&
               data[6] == expected[2] &&
               data[7] == expected[3]
    }

    private fun findSequence(
        haystack: ByteArray,
        needle: ByteArray,
        from: Int,
        until: Int
    ): Int {
        val end = until - needle.size
        for (i in from..end) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) { match = false; break }
            }
            if (match) return i
        }
        return -1
    }

    private fun skip(reason: String) {
        skipCount++
        Log.d(TAG, "Inject skip: $reason")
        onSkipped?.invoke(reason)
    }

    // ─── Reset ───────────────────────────────────────────────────────────

    fun reset() {
        targetReceiverId = null
        injectCount = 0
        skipCount = 0
        lastSeq2.set(-1)
        lastTopupSeq.set(-1)
    }

    fun clearAllTemplates() {
        capturedPergiTemplateRef.set(null)
        capturedFb98TemplateRef.set(null)
        capturedCe95TemplateRef.set(null)
        capturedKlaim849aRef.set(null)
        capturedTopupOpenRef.set(null)
        capturedTopupChargeRef.set(null)
        capturedTopupBuyRef.set(null)
        lastTopupSeq.set(-1)
        advKlaimSentTime.set(0L)
        topupBuySentTime.set(0L)
        AppLog.add("[INJ] Templates cleared (TCP session closed → menunggu capture baru)")
    }
}
