package com.ats_tsalatsah.app

import android.net.VpnService
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * User-space TCP session for one MLBB → game-server connection.
 *
 * The VPN TUN loop hands raw IP/TCP packets here.  We:
 *   1. Run the TCP handshake with MLBB (forge SYN-ACK etc. via TUN writes).
 *   2. Maintain a real (protected) Socket to the actual game server.
 *   3. Bidirectionally proxy the byte streams.
 *   4. Track the MLBB application-level SEQ (byte[10]) so inject() uses
 *      the correct next value and patches the following real packet.
 */
class MlbbTcpSession(
    val mlbbIp: Int,
    val mlbbPort: Int,
    val serverIp: Int,
    val serverPort: Int,
    /** true → track MLBB appSeq & support inject(); false → plain TCP pass-through */
    val gamePortOnly: Boolean = true,
    private val writeToTun: (ByteArray) -> Unit,
    private val vpnService: VpnService,
    private val onClosed: () -> Unit
) {
    companion object {
        private const val TAG = "MlbbSession"
        private const val MAX_MLBB_PKT = 4096
        private const val MAX_SEGMENT = 1460   // MSS — max payload per TUN packet

        // ─── Persistent fake device IDs — 1 set per app session ─────────
        private val FAKE_UUID = UUID.randomUUID().toString()
        private val FAKE_ADID = UUID.randomUUID().toString()

        // Pattern: 36 chars UUID = 00000000-0000-0000-0000-000000000000
        private val ZERO_UUID = "00000000-0000-0000-0000-000000000000"
        private val ZERO_UUID_BYTES = ZERO_UUID.toByteArray(Charsets.US_ASCII)
        private val FAKE_UUID_BYTES = FAKE_UUID.toByteArray(Charsets.US_ASCII)
        private val FAKE_ADID_BYTES = FAKE_ADID.toByteArray(Charsets.US_ASCII)

        init {
            AppLog.add("[VPN] 🆔 Fake UUID: $FAKE_UUID")
            AppLog.add("[VPN] 🆔 Fake ADID: $FAKE_ADID")
        }

        /**
         * Patch login packet on port 30021:
         * Replace zeroed UUIDs with random persistent ones.
         *
         * Login packet structure:
         *   [4B length][2B proto=7000][1B type=01][...payload with ASCII UUIDs...]
         *
         * UUIDs appear as ASCII "00000000-0000-0000-0000-000000000000" (36 bytes).
         * First occurrence = device UUID, inside gps_adid= block = advertising ID.
         */
        fun patchLoginPacket(data: ByteArray): ByteArray {
            val str = String(data, Charsets.US_ASCII)

            // Cari gps_adid= dulu untuk bedain UUID device vs ads ID
            val adidPrefix = "gps_adid="
            val adidIdx = str.indexOf(adidPrefix)

            var patched = data.copyOf()
            var replacements = 0

            // Replace SEMUA zero UUID instances
            var searchFrom = 0
            while (true) {
                val idx = indexOf(patched, ZERO_UUID_BYTES, searchFrom)
                if (idx < 0) break

                // Tentukan: ini gps_adid atau device UUID?
                val isAdid = adidIdx >= 0 && idx > adidIdx && idx <= adidIdx + adidPrefix.length + 2
                val replacement = if (isAdid) FAKE_ADID_BYTES else FAKE_UUID_BYTES

                System.arraycopy(replacement, 0, patched, idx, 36)
                replacements++
                searchFrom = idx + 36
            }

            if (replacements > 0) {
                AppLog.add("[VPN] 🔧 Login packet PATCHED: $replacements UUID(s) replaced")
            }
            return patched
        }

        /** Find needle in haystack starting from offset */
        private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int = 0): Int {
            outer@ for (i in from..haystack.size - needle.size) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return i
            }
            return -1
        }
    }

    // ─── TCP state machine ────────────────────────────────────────────────

    private enum class State { SYN_RCVD, ESTABLISHED, FIN_WAIT, CLOSED }

    @Volatile private var state = State.SYN_RCVD

    private var ourSeq  = (System.nanoTime() and 0xFFFFFFFFL)
    private var mlbbNextSeq = 0L

    // ─── Application-level SEQ tracking ──────────────────────────────────

    private val lastAppSeq = AtomicInteger(-1)
    @Volatile private var pendingSeqBump = 0

    // ─── Upstream socket to real game server ──────────────────────────────

    @Volatile private var serverSocket: Socket? = null
    @Volatile private var serverOut: OutputStream? = null
    @Volatile private var serverIn: InputStream? = null

    @Volatile private var closed = false
    @Volatile private var connecting = false

    // ─── Login packet accumulator (port 30021) ────────────────────────
    private val loginBuf = java.io.ByteArrayOutputStream()
    private var loginMsgLen = -1       // expected full message length from header
    private var loginPatched = false   // sudah di-patch?

    // ─── Async write queue (decouple TUN read dari server write) ────────
    private val sendQueue = LinkedBlockingQueue<ByteArray>(512)
    private val writeLock = Any()   // Sinkronisasi antara sendQueue writer dan inject()

    // ─── Diagnostic counters ────────────────────────────────────────────
    private val totalAppToServer = AtomicInteger(0)   // bytes app → server
    private val totalServerToApp = AtomicInteger(0)   // bytes server → app
    private val pktAppToServer   = AtomicInteger(0)   // packet count app → server
    private val pktServerToApp   = AtomicInteger(0)   // packet count server → app
    private var connectStartMs   = 0L
    private var firstDataFromApp = 0L
    private var firstDataFromSrv = 0L
    private var highestSeqSeen   = -1L                // retransmission detection
    private var retransmitCount  = AtomicInteger(0)   // jumlah retransmit yang di-skip

    // ─── Token capture / data intercept callbacks ─────────────────────────

    /** Invoked once per session when 924E session token is captured. */
    @Volatile var onSessionToken: ((token: ByteArray, serverIp: String) -> Unit)? = null

    /** Invoked for every data chunk received from server on a game-port session. */
    @Volatile var onServerData: ((data: ByteArray) -> Unit)? = null

    // ─── Stream buffer untuk 924E detection ──────────────────────────────
    private val srvBuf = java.io.ByteArrayOutputStream(32768)
    @Volatile private var found924E = false

    // ─────────────────────────────────────────────────────────────────────
    // Public API
    // ─────────────────────────────────────────────────────────────────────

    fun isEstablished() = state == State.ESTABLISHED

    fun onPacket(pkt: ByteArray, len: Int) {
        if (closed) return
        with(IpTcpPacket) {
            val hasPayload = payloadLen(pkt, len) > 0
            when {
                isRst(pkt) -> { close("RST dari MLBB"); return }
                isSyn(pkt) && !isAck(pkt)
                        && state == State.SYN_RCVD -> handleSyn(pkt)
                // Handshake ACK tanpa data
                isAck(pkt) && !hasPayload
                        && state == State.SYN_RCVD -> handleHandshakeAck()
                // Data — terima baik saat SYN_RCVD maupun ESTABLISHED
                hasPayload && (state == State.SYN_RCVD || state == State.ESTABLISHED)
                        -> handleData(pkt, len)
                isAck(pkt) && state == State.ESTABLISHED -> { /* ack, skip */ }
                isFin(pkt) && (state == State.ESTABLISHED || state == State.SYN_RCVD)
                        -> handleFin(pkt)
            }
        }
    }

    /**
     * Inject a raw MLBB-protocol packet into the MLBB→Server direction.
     * byte[10] (appSeq) is patched here with the correct next value.
     */
    fun inject(pkt: ByteArray): Boolean {
        if (state != State.ESTABLISHED) return false
        val out = serverOut ?: return false

        val cur = lastAppSeq.get()
        val next = if (cur < 0) 0x01 else (cur + 1) and 0xFF

        val patched = pkt.copyOf()
        patched[10] = next.toByte()

        return try {
            synchronized(writeLock) { out.write(patched) }
            pendingSeqBump += 1
            Log.i(TAG, "Injected ${patched.size}B appSeq=$next port=$mlbbPort")
            true
        } catch (e: IOException) {
            Log.e(TAG, "inject write failed: $e")
            close("inject IOException: $e")
            false
        }
    }

    /**
     * Inject paket MLBB langsung tanpa patch appSeq byte[10].
     * Pakai ini kalau seq sudah di-embed manual di body.
     */
    fun injectRaw(pkt: ByteArray): Boolean {
        if (state != State.ESTABLISHED) return false
        val out = serverOut ?: return false
        return try {
            synchronized(writeLock) { out.write(pkt) }
            if (pkt.size >= 10 && pkt[8] == 0x02.toByte() && pkt[9] == 0x01.toByte()) {
                pendingSeqBump += 1
                Log.i(TAG, "injectRaw klaim-type ${pkt.size}B port=$mlbbPort (pendingBump=$pendingSeqBump)")
            } else {
                Log.i(TAG, "injectRaw non-klaim ${pkt.size}B port=$mlbbPort (pendingBump unchanged=$pendingSeqBump)")
            }
            true
        } catch (e: IOException) {
            Log.e(TAG, "injectRaw write failed: $e")
            close("injectRaw IOException: $e")
            false
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // TCP handlers
    // ─────────────────────────────────────────────────────────────────────

    private fun handleSyn(pkt: ByteArray) {
        if (connecting) return          // SYN retransmit — abaikan
        connecting = true
        val clientIsn = IpTcpPacket.tcpSeq(pkt)
        mlbbNextSeq = (clientIsn + 1) and 0xFFFFFFFFL

        // SYN-ACK langsung ke app — jangan tunggu server connect
        val synAck = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x12,   // SYN+ACK
            mssOpt = true
        )
        ourSeq = (ourSeq + 1) and 0xFFFFFFFFL
        writeToTun(synAck)

        thread(name = "mlbb-connect-$mlbbPort", isDaemon = true) { connectToServer() }
    }

    private fun connectToServer() {
        connectStartMs = System.currentTimeMillis()
        try {
            val serverIpStr = IpTcpPacket.intToIp(serverIp)
            AppLog.add("[VPN] 🔌 Connecting port=$mlbbPort → $serverIpStr:$serverPort ...")

            val sock = Socket()
            vpnService.protect(sock)
            sock.connect(
                InetSocketAddress(
                    InetAddress.getByName(serverIpStr),
                    serverPort
                ), 8_000
            )
            sock.tcpNoDelay = true        // Matikan Nagle — game butuh low latency
            sock.sendBufferSize = 32768   // Buffer kecil = kurang queueing
            sock.receiveBufferSize = 32768
            serverSocket = sock
            val out = sock.getOutputStream()
            serverIn  = sock.getInputStream()
            serverOut = out  // Set volatile AFTER stream ready

            val connectMs = System.currentTimeMillis() - connectStartMs
            AppLog.add("[VPN] ✅ Connected port=$mlbbPort → $serverIpStr:$serverPort in ${connectMs}ms")

            // Instant flush — kirim data yg sudah antri SEKARANG, tanpa nunggu thread start
            val pending = mutableListOf<ByteArray>()
            sendQueue.drainTo(pending)
            if (pending.isNotEmpty()) {
                AppLog.add("[VPN] ⚡ Instant flush ${pending.size} pkt port=$mlbbPort")
                for (data in pending) out.write(data)
            }

            // Start writer thread untuk data berikutnya
            thread(name = "mlbb-write-$mlbbPort", isDaemon = true) { serverWriteLoop(out) }
            thread(name = "mlbb-srvread-$mlbbPort", isDaemon = true) { serverReadLoop() }

        } catch (e: Exception) {
            val connectMs = System.currentTimeMillis() - connectStartMs
            Log.e(TAG, "Connect to server failed after ${connectMs}ms: $e")
            AppLog.add("[VPN] ❌ Gagal konek ke server port=$mlbbPort setelah ${connectMs}ms: $e")
            sendRst()
            close("connectToServer gagal: $e")
        }
    }

    private fun handleHandshakeAck() {
        state = State.ESTABLISHED
        Log.i(TAG, "ESTABLISHED port=$mlbbPort server:$serverPort game=$gamePortOnly")
        val tag = if (gamePortOnly) "🎮 siap" else "auth/other"
        AppLog.add("[VPN] Sesi ESTABLISHED port=$mlbbPort → server:$serverPort [$tag]")
    }

    private fun handleData(pkt: ByteArray, len: Int) {
        val payload = IpTcpPacket.payload(pkt, len)
        val incomingSeq = IpTcpPacket.tcpSeq(pkt)
        val nextSeqAfter = (incomingSeq + payload.size) and 0xFFFFFFFFL

        // ── Retransmission detection ─────────────────────────────────────
        // Kalau seq ini sudah pernah diproses, ACK aja tapi JANGAN forward
        // Ini KRUSIAL untuk TLS — data duplikat bikin record boundary rusak
        if (highestSeqSeen >= 0) {
            // seq < highestSeqSeen berarti data lama (retransmit)
            val seqDiff = (incomingSeq - highestSeqSeen) and 0xFFFFFFFFL
            if (seqDiff > 0x80000000L) {
                // Wraparound: seq lebih kecil dari highest = retransmit
                val cnt = retransmitCount.incrementAndGet()
                mlbbNextSeq = (highestSeqSeen) and 0xFFFFFFFFL
                sendAck()
                if (cnt <= 5 || cnt % 10 == 0) {
                    AppLog.add("[VPN] 🔄 Retransmit #$cnt SKIP port=$mlbbPort seq=$incomingSeq (expected≥$highestSeqSeen) ${payload.size}B")
                }
                return
            }
        }
        highestSeqSeen = nextSeqAfter
        mlbbNextSeq = nextSeqAfter

        if (state == State.SYN_RCVD && serverOut != null) {
            state = State.ESTABLISHED
            Log.i(TAG, "ESTABLISHED (data-first) port=$mlbbPort server:$serverPort game=$gamePortOnly")
            val tag = if (gamePortOnly) "🎮 siap" else "auth/other"
            AppLog.add("[VPN] Sesi ESTABLISHED (data-first) port=$mlbbPort → server:$serverPort [$tag]")
        }

        sendAck()

        // ── Diagnostic logging ───────────────────────────────────────────
        val pktNum = pktAppToServer.incrementAndGet()
        val totalBytes = totalAppToServer.addAndGet(payload.size)
        if (firstDataFromApp == 0L) {
            firstDataFromApp = System.currentTimeMillis()
            AppLog.add("[VPN] 📤 First data app→srv port=$mlbbPort ${payload.size}B")

            // Hex dump first app→server data pada game ports
            if (serverPort != 443 && serverPort != 853) {
                val hexLen = minOf(payload.size, 128)
                val hexStr = payload.take(hexLen).joinToString(" ") { "%02X".format(it) }
                AppLog.add("[VPN] 🔬 HEX app→srv port=$mlbbPort first ${hexLen}B: $hexStr")
            }
        }
        if (pktNum <= 10 || pktNum % 25 == 0) {
            AppLog.add("[VPN] 📤 app→srv #$pktNum port=$mlbbPort ${payload.size}B (total=${totalBytes}B)")
        }

        // Parse / optionally patch application-level SEQ, then forward
        val patched = if (gamePortOnly) trackAndPatch(payload) else payload

        // InjectionEngine: scan C→S packets (BBC Gift Receiver ID swap, template capture)
        val afterEngine = if (gamePortOnly) {
            InjectionEngine.processClientPacket(patched, patched.size)
        } else {
            patched
        }

        // ── Port 30021: accumulate + patch login packet ─────────────────
        val forward = if (serverPort == 30021 && !loginPatched) {
            accumulateAndPatchLogin(afterEngine)
        } else {
            afterEngine
        }

        if (forward != null) {
            // Non-blocking: masukkan ke queue, writer thread yg kirim ke server
            // Ini KRUSIAL — jangan pernah block TUN read loop dgn socket write
            if (!sendQueue.offer(forward.copyOf())) {
                AppLog.add("[VPN] ⚠️ Send queue full port=$mlbbPort — ${forward.size}B dropped")
            }
        }
    }

    // Accumulate login packet fragments on port 30021.
    // Login packet format: 4B big-endian length + payload
    // First fragment ~1036B, second ~105B, total ~1141B.
    // Returns null while accumulating, patched bytes when complete.
    private fun accumulateAndPatchLogin(data: ByteArray): ByteArray? {
        // First data: cek apakah ini ADV protocol (byte[4..5] = 70 00)
        // Kalo bukan (misal MLBB Beta pake Zstd), skip accumulator — langsung terusin
        if (loginBuf.size() == 0 && data.size >= 6) {
            if (data[4] != 0x70.toByte() || data[5] != 0x00.toByte()) {
                loginPatched = true   // matikan accumulator untuk sesi ini
                AppLog.add("[VPN] 📦 Port 30021 bukan format ADV (byte[4..5]=0x${"%02X".format(data[4])}${"%02X".format(data[5])}), passthrough")
                return data
            }
        }

        loginBuf.write(data)
        val accumulated = loginBuf.toByteArray()

        // Parse length dari header (first 4 bytes, big-endian)
        if (loginMsgLen < 0 && accumulated.size >= 4) {
            loginMsgLen = ((accumulated[0].toInt() and 0xFF) shl 24) or
                          ((accumulated[1].toInt() and 0xFF) shl 16) or
                          ((accumulated[2].toInt() and 0xFF) shl 8) or
                          (accumulated[3].toInt() and 0xFF)
            AppLog.add("[VPN] 📦 Login packet length from header: $loginMsgLen, accumulated: ${accumulated.size}")
        }

        // Belum lengkap — tunggu fragment berikutnya
        if (loginMsgLen > 0 && accumulated.size < loginMsgLen) {
            AppLog.add("[VPN] 📦 Login accumulating: ${accumulated.size}/$loginMsgLen")
            return null
        }

        // Lengkap — patch dan forward
        loginPatched = true
        val patched = patchLoginPacket(accumulated)

        // Hex dump patched packet untuk verifikasi
        val hexLen = minOf(patched.size, 128)
        val hexStr = patched.take(hexLen).joinToString(" ") { "%02X".format(it) }
        AppLog.add("[VPN] 🔧 HEX PATCHED login first ${hexLen}B: $hexStr")

        return patched
    }

    private fun handleFin(pkt: ByteArray) {
        state = State.FIN_WAIT
        mlbbNextSeq = (mlbbNextSeq + 1) and 0xFFFFFFFFL
        sendAck()
        val fin = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x11   // FIN+ACK
        )
        ourSeq = (ourSeq + 1) and 0xFFFFFFFFL
        writeToTun(fin)
        close("handleFin dari MLBB")
    }

    // ─────────────────────────────────────────────────────────────────────
    // Server write loop — drain sendQueue ke server socket (async)
    // ─────────────────────────────────────────────────────────────────────

    private fun serverWriteLoop(out: OutputStream) {
        try {
            while (!closed) {
                val data = sendQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                synchronized(writeLock) { out.write(data) }
            }
        } catch (e: IOException) {
            if (!closed) {
                AppLog.add("[VPN] Write error port=$mlbbPort: $e")
                close("serverWriteLoop: $e")
            }
        } catch (_: InterruptedException) {}
    }

    // ─────────────────────────────────────────────────────────────────────
    // Server read loop — relay server→app via TUN, MSS-segmented
    // ─────────────────────────────────────────────────────────────────────

    private fun serverReadLoop() {
        val input = serverIn ?: return
        val buf = ByteArray(8192)
        try {
            while (!closed) {
                val n = input.read(buf)
                if (n <= 0) {
                    if (!closed) {
                        val totalIn = totalAppToServer.get()
                        val totalOut = totalServerToApp.get()
                        AppLog.add("[VPN] Server tutup koneksi port=$mlbbPort — app→srv=${totalIn}B srv→app=${totalOut}B retransmit=${retransmitCount.get()}")
                        sendFin()
                    }
                    break
                }
                val data = buf.copyOf(n)

                // ── Diagnostic logging server→app ────────────────────────
                val pktNum = pktServerToApp.incrementAndGet()
                val totalBytes = totalServerToApp.addAndGet(n)
                if (firstDataFromSrv == 0L) {
                    firstDataFromSrv = System.currentTimeMillis()
                    val sinceConnect = firstDataFromSrv - connectStartMs
                    AppLog.add("[VPN] 📥 First response srv→app port=$mlbbPort ${n}B (${sinceConnect}ms after connect)")

                    // ── Hex dump first response — krusial untuk diagnosis ──
                    val hexLen = minOf(n, 128) // max 128 byte pertama
                    val hexStr = data.take(hexLen).joinToString(" ") { "%02X".format(it) }
                    AppLog.add("[VPN] 🔬 HEX port=$mlbbPort first ${hexLen}B: $hexStr")

                    // TLS alert detection
                    if (n >= 7 && data[0] == 0x15.toByte()) {
                        val tlsLevel = if (data[5] == 1.toByte()) "warning" else "fatal"
                        val tlsDesc = data[6].toInt() and 0xFF
                        val descName = when (tlsDesc) {
                            0  -> "close_notify"
                            10 -> "unexpected_message"
                            20 -> "bad_record_mac"
                            40 -> "handshake_failure"
                            42 -> "bad_certificate"
                            43 -> "unsupported_certificate"
                            44 -> "certificate_revoked"
                            45 -> "certificate_expired"
                            46 -> "certificate_unknown"
                            47 -> "illegal_parameter"
                            48 -> "unknown_ca"
                            49 -> "access_denied"
                            50 -> "decode_error"
                            51 -> "decrypt_error"
                            70 -> "protocol_version"
                            71 -> "insufficient_security"
                            80 -> "internal_error"
                            86 -> "inappropriate_fallback"
                            90 -> "user_canceled"
                            109 -> "missing_extension"
                            112 -> "unrecognized_name"
                            else -> "code_$tlsDesc"
                        }
                        AppLog.add("[VPN] 🚨 TLS ALERT port=$mlbbPort level=$tlsLevel desc=$descName ($tlsDesc)")
                    }
                    // Custom protocol / non-TLS detection
                    else if (n >= 2 && data[0] != 0x16.toByte() && serverPort != 443 && serverPort != 853) {
                        AppLog.add("[VPN] 📋 Non-TLS response port=$mlbbPort byte[0]=0x${"%02X".format(data[0])} byte[1]=0x${"%02X".format(data[1])} (custom protocol?)")
                    }
                }
                if (pktNum <= 10 || pktNum % 25 == 0) {
                    AppLog.add("[VPN] 📥 srv→app #$pktNum port=$mlbbPort ${n}B (total=${totalBytes}B)")
                }

                // Split jadi MSS-sized segments — hindari oversized TUN packets
                var off = 0
                while (off < data.size) {
                    val seg = minOf(MAX_SEGMENT, data.size - off)
                    val chunk = if (off == 0 && seg == data.size) data
                               else data.copyOfRange(off, off + seg)
                    // PSH hanya di segment terakhir
                    val flags = if (off + seg >= data.size) 0x18 else 0x10
                    val psh = IpTcpPacket.craft(
                        srcIp = serverIp, srcPort = serverPort,
                        dstIp = mlbbIp,   dstPort = mlbbPort,
                        seq = ourSeq, ack = mlbbNextSeq,
                        flags = flags,
                        payload = chunk
                    )
                    ourSeq = (ourSeq + seg) and 0xFFFFFFFFL
                    writeToTun(psh)
                    off += seg
                }

                if (gamePortOnly) onServerData?.invoke(data)
                if (gamePortOnly) {
                    try {
                        InjectionEngine.processServerPacket(data, data.size)
                    } catch (e: Exception) {
                        AppLog.add("[VPN] ⚠️ processServerPacket err port=$mlbbPort (loop lanjut): ${e.message}")
                    }
                }
                if (gamePortOnly) scanFor924E(data)
            }
        } catch (e: Exception) {
            if (!closed) {
                AppLog.add("[VPN] Server read exception port=$mlbbPort: $e — kirim RST ke MLBB")
                sendRst()
            }
        }
        close("serverReadLoop selesai port=$mlbbPort")
    }

    /**
     * Scan stream dari server untuk opcode 924E = 0x7000924E (session token delivery).
     */
    private fun scanFor924E(data: ByteArray) {
        if (found924E) return
        if (onSessionToken == null) return
        srvBuf.write(data)
        val buf = srvBuf.toByteArray()
        if (buf.size < 12) return

        val serverIpStr = IpTcpPacket.intToIp(serverIp)
        var i = 4
        while (i + 4 <= buf.size) {
            if (buf[i].toInt() and 0xFF == 0x70 &&
                buf[i+1].toInt() and 0xFF == 0x00 &&
                buf[i+2].toInt() and 0xFF == 0x92 &&
                buf[i+3].toInt() and 0xFF == 0x4e) {

                val pktStart = i - 4
                val pktLen = readInt32(buf, pktStart)
                val bodyStart = i + 4
                val pktEnd = pktStart + pktLen

                if (pktEnd > buf.size) {
                    AppLog.add("[VPN] 924E terdeteksi @ $serverIpStr, tunggu body")
                    return
                }

                if (bodyStart + 3 > pktEnd) { i++; continue }
                val tagByte = buf[bodyStart + 1].toInt() and 0xFF
                val lenOffset = if ((tagByte and 0x80) != 0) bodyStart + 3 else bodyStart + 2
                if (lenOffset >= pktEnd) { i++; continue }
                val tokenLen = buf[lenOffset].toInt() and 0xFF
                val tokenStart = lenOffset + 1
                val tokenEnd = tokenStart + tokenLen

                if (tokenEnd > pktEnd) {
                    AppLog.add("[VPN] 924E body ada, token belum lengkap")
                    return
                }

                val token = buf.copyOfRange(tokenStart, tokenEnd)
                val tokenStr = String(token, Charsets.ISO_8859_1)
                found924E = true
                AppLog.add("[VPN] 🔑 924E token captured! len=$tokenLen dari $serverIpStr: $tokenStr")
                onSessionToken?.invoke(token, serverIpStr)
                srvBuf.reset()
                return
            }
            i++
        }

        if (srvBuf.size() > 524_288) {
            AppLog.add("[VPN] ⚠️ 512KB tanpa 924E — scan dihentikan")
            found924E = true
            srvBuf.reset()
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // MLBB appSeq tracking / injection-bump
    // ─────────────────────────────────────────────────────────────────────

    private fun trackAndPatch(payload: ByteArray): ByteArray {
        if (payload.size < 14) return payload
        if (payload[4].toUByte().toInt() != 0x70) return payload

        val pktLen = readInt32(payload, 0)
        if (pktLen < 14 || pktLen > MAX_MLBB_PKT) return payload

        val bump = pendingSeqBump
        if (bump > 0) {
            val b8 = payload[8].toUByte().toInt()
            val b9 = payload[9].toUByte().toInt()
            if (b8 == 0x02 && b9 == 0x01) {
                val curSeq = ((payload[10].toUByte().toInt() shl 8) or payload[11].toUByte().toInt())
                val newSeq = (curSeq + bump) and 0xFFFF
                payload[10] = ((newSeq shr 8) and 0xFF).toByte()
                payload[11] = (newSeq and 0xFF).toByte()
                pendingSeqBump = 0
                Log.d(TAG, "klaim-type seq bumped 0x${"%04x".format(curSeq)} → 0x${"%04x".format(newSeq)} (+$bump)")
            }
        }
        lastAppSeq.set(payload[10].toUByte().toInt())
        // Notify InjectionEngine tentang seq 2-byte terbaru untuk crafting klaim paket
        InjectionEngine.trackClientSeq(payload)
        return payload
    }

    private fun readInt32(b: ByteArray, off: Int) =
        (b[off].toUByte().toInt() shl 24) or (b[off+1].toUByte().toInt() shl 16) or
        (b[off+2].toUByte().toInt() shl 8) or b[off+3].toUByte().toInt()

    // ─────────────────────────────────────────────────────────────────────
    // ACK / RST helpers
    // ─────────────────────────────────────────────────────────────────────

    private fun sendAck() {
        val ack = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x10
        )
        writeToTun(ack)
    }

    private fun sendFin() {
        val fin = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x11
        )
        ourSeq = (ourSeq + 1) and 0xFFFFFFFFL
        writeToTun(fin)
    }

    private fun sendRst() {
        val rst = IpTcpPacket.craft(
            srcIp = serverIp, srcPort = serverPort,
            dstIp = mlbbIp,   dstPort = mlbbPort,
            seq = ourSeq, ack = mlbbNextSeq,
            flags = 0x04
        )
        writeToTun(rst)
    }

    // ─────────────────────────────────────────────────────────────────────
    // Lifecycle
    // ─────────────────────────────────────────────────────────────────────

    fun close(reason: String = "unspecified") {
        if (closed) return
        closed = true
        state = State.CLOSED
        try { serverSocket?.close() } catch (_: Exception) {}
        val totalIn = totalAppToServer.get()
        val totalOut = totalServerToApp.get()
        val retrans = retransmitCount.get()
        val durationMs = if (connectStartMs > 0) System.currentTimeMillis() - connectStartMs else 0
        AppLog.add("[VPN] 📊 Sesi port=$mlbbPort TUTUP: $reason | " +
            "app→srv=${totalIn}B(${pktAppToServer.get()}pkt) " +
            "srv→app=${totalOut}B(${pktServerToApp.get()}pkt) " +
            "retransmit=$retrans durasi=${durationMs}ms")
        onClosed()
        Log.d(TAG, "Session closed port=$mlbbPort reason=$reason")
    }
}
