package com.ats_tsalatsah.app

import android.net.VpnService
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * User-space TCP session — transparent proxy + hex dump logger.
 *
 * The VPN TUN loop hands raw IP/TCP packets here.  We:
 *   1. Run the TCP handshake with the app (forge SYN-ACK etc. via TUN writes).
 *   2. Maintain a real (protected) Socket to the actual server.
 *   3. Bidirectionally proxy the byte streams WITHOUT modification.
 *   4. Log hex dumps of first packets for network analysis.
 */
class MlbbTcpSession(
    val mlbbIp: Int,
    val mlbbPort: Int,
    val serverIp: Int,
    val serverPort: Int,
    /** true → game/custom protocol port; false → TLS/other */
    val gamePortOnly: Boolean = true,
    private val writeToTun: (ByteArray) -> Unit,
    private val vpnService: VpnService,
    private val onClosed: () -> Unit
) {
    companion object {
        private const val TAG = "MlbbSession"
        private const val MAX_SEGMENT = 1460   // MSS — max payload per TUN packet
    }

    // ─── TCP state machine ────────────────────────────────────────────────

    private enum class State { SYN_RCVD, ESTABLISHED, FIN_WAIT, CLOSED }

    @Volatile private var state = State.SYN_RCVD

    private var ourSeq  = (System.nanoTime() and 0xFFFFFFFFL)
    private var mlbbNextSeq = 0L

    // ─── Upstream socket to real server ─────────────────────────────────

    @Volatile private var serverSocket: Socket? = null
    @Volatile private var serverOut: OutputStream? = null
    @Volatile private var serverIn: InputStream? = null

    @Volatile private var closed = false
    @Volatile private var connecting = false

    // ─── Async write queue (decouple TUN read dari server write) ────────
    private val sendQueue = LinkedBlockingQueue<ByteArray>(512)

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

        // Forward langsung tanpa modifikasi — transparent proxy
        if (!sendQueue.offer(payload.copyOf())) {
            AppLog.add("[VPN] ⚠️ Send queue full port=$mlbbPort — ${payload.size}B dropped")
        }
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
                out.write(data)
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

            }
        } catch (e: Exception) {
            if (!closed) {
                AppLog.add("[VPN] Server read exception port=$mlbbPort: $e — kirim RST ke MLBB")
                sendRst()
            }
        }
        close("serverReadLoop selesai port=$mlbbPort")
    }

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
