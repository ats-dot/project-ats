package com.ats_tsalatsah.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * VpnService that intercepts MLBB game-server traffic on port 10003.
 *
 * Routes only Moonton subnets through TUN — all other traffic goes
 * through the device's default interface.
 *
 * Architecture:
 *   TUN read loop → IpTcpPacket dispatcher → MlbbTcpSession per flow
 *   MlbbTcpSession.writeToTun() → TUN write (synchronized)
 */
class MlbbVpnService : VpnService() {

    companion object {
        private const val TAG = "MlbbVpnService"
        const val ACTION_START = "com.ats_tsalatsah.app.VPN_START"
        const val ACTION_STOP  = "com.ats_tsalatsah.app.VPN_STOP"
        const val NOTIF_CHANNEL = "mlbb_vpn"
        const val NOTIF_ID = 0xBBC

        const val TUN_ADDRESS = "10.1.0.2"
        const val TUN_PREFIX  = 32

        const val GAME_PORT = 10003
        const val BBC_PORT  = 30190

        const val MLBB_PKG = "com.mobile.legends"
        const val EXTRA_TARGET_PKG = "target_pkg"

        @Volatile var instance: MlbbVpnService? = null

        // Session token captured from 924E opcode
        @Volatile var capturedSessionToken: ByteArray? = null
        @Volatile var capturedServerIp: String? = null
    }

    private var tunFd: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)

    // Active TCP sessions keyed by (mlbbIp, mlbbPort, serverIp)
    private val sessions = ConcurrentHashMap<Long, MlbbTcpSession>()

    // TUN write lock
    private val tunLock = Any()
    private var tunOut: FileOutputStream? = null

    // Diagnostic counters
    private val tunRxTotal     = AtomicLong(0)
    private val tunRxTcp       = AtomicLong(0)
    private val tunRxUdp       = AtomicLong(0)
    private val firstPktLogged = AtomicBoolean(false)

    // Target app filtering
    private var targetPkg: String? = null

    // Unique connections tracked for summary
    private val seenConnections = ConcurrentHashMap.newKeySet<String>()

    private lateinit var cm: ConnectivityManager
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    // ─────────────────────────────────────────────────────────────────────
    // Service lifecycle
    // ─────────────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        instance = this
        cm = getSystemService(ConnectivityManager::class.java)
        createNotifChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopVpn(); return START_NOT_STICKY }
            else -> {
                targetPkg = intent?.getStringExtra(EXTRA_TARGET_PKG)
                startVpn()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stopVpn()
        if (instance === this) instance = null
    }

    override fun onRevoke() {
        stopVpn()
    }

    // ─────────────────────────────────────────────────────────────────────
    // VPN setup
    // ─────────────────────────────────────────────────────────────────────

    private fun startVpn() {
        if (running.getAndSet(true)) return
        Log.i(TAG, "Starting VPN")
        AppLog.add("[VPN] Memulai interceptor...")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, buildNotif(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, buildNotif())
        }

        // Set underlying network so VPN inherits VALIDATED/INTERNET capability
        val activeNet = cm.activeNetwork
        if (activeNet != null) {
            setUnderlyingNetworks(arrayOf(activeNet))
            val caps = cm.getNetworkCapabilities(activeNet)
            val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false
            AppLog.add("[VPN] Underlying network: ${if (validated) "VALIDATED ✓" else "not validated"}")
        } else {
            AppLog.add("[VPN] Tidak ada jaringan aktif!")
        }

        val builder = Builder()
            .setSession("MLBB Interceptor")
            .addAddress(TUN_ADDRESS, TUN_PREFIX)
            .setMtu(1500)
            .addDnsServer("8.8.8.8")

        // ── Routing: tangkap SEMUA traffic dari app target ──
        val tPkg = targetPkg
        if (tPkg != null) {
            // Route SEMUA IPv4 — hanya dari app target
            builder.addRoute("0.0.0.0", 0)
            try { builder.addAllowedApplication(tPkg) } catch (e: Exception) {
                AppLog.add("[VPN] addAllowedApplication($tPkg) gagal: $e")
            }
            AppLog.add("[VPN] Mode: SEMUA traffic dari $tPkg → TUN")
        } else {
            // Fallback: Moonton subnet saja, semua app kecuali diri sendiri
            val gameRoutes = listOf(
                "148.153.0.0"   to 16,   // Moonton primary
                "164.52.0.0"    to 16,   // Moonton secondary
                "103.62.54.0"   to 24,   // Tencent Jakarta MLBB
                "216.133.157.0" to 24,   // Zenlayer Jakarta MLBB
                "156.59.161.0"  to 24,   // Zenlayer Jakarta MLBB
                "103.157.33.0"  to 24,   // Jakarta MLBB
                "115.84.125.0"  to 24,   // Moonton CDN
                "157.185.147.0" to 24,   // Moonton
                "158.140.170.0" to 24,   // BBC gift server
            )
            gameRoutes.forEach { (ip, prefix) ->
                try { builder.addRoute(ip, prefix) } catch (_: Exception) {}
            }
            try { builder.addDisallowedApplication(packageName) } catch (_: Exception) {}
            AppLog.add("[VPN] Mode: ${gameRoutes.size} Moonton subnet → TUN (semua app)")
        }

        try {
            val fd = builder.establish() ?: run {
                Log.e(TAG, "establish() returned null — VPN permission not granted?")
                AppLog.add("[VPN] Gagal: izin VPN belum diberikan?")
                running.set(false)
                return
            }
            tunFd = fd
            enforceFdBlocking(fd)
            tunOut = FileOutputStream(fd.fileDescriptor)

            // Keep underlying network updated on network changes
            netCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    setUnderlyingNetworks(arrayOf(network))
                    AppLog.add("[VPN] Underlying network updated")
                }
                override fun onLost(network: Network) {
                    setUnderlyingNetworks(null)
                    AppLog.add("[VPN] Underlying network lost")
                }
            }
            cm.registerDefaultNetworkCallback(netCallback!!)

            thread(name = "mlbb-tun-reader", isDaemon = true) { tunReadLoop(fd) }
            // Diagnostic: log packet counts every 10s
            thread(name = "mlbb-tun-diag", isDaemon = true) {
                while (running.get()) {
                    Thread.sleep(10_000L)
                    if (!running.get()) break
                    val total = tunRxTotal.get()
                    val tcp   = tunRxTcp.get()
                    val udp   = tunRxUdp.get()
                    val sesi  = sessions.size
                    val game  = sessions.values.count { it.gamePortOnly }
                    val conns = seenConnections.size
                    AppLog.add("[VPN] TUN rx: $total pkt ($tcp TCP, $udp UDP), $sesi sesi ($game game), $conns koneksi unik")
                }
            }
            Log.i(TAG, "VPN established, TUN up (target=$targetPkg)")
            val tgtMsg = if (targetPkg != null) "target: $targetPkg" else "semua app (Moonton subnet)"
            AppLog.add("[VPN] TUN aktif — $tgtMsg")
        } catch (e: Exception) {
            Log.e(TAG, "VPN start failed: $e")
            AppLog.add("[VPN] Gagal start: $e")
            running.set(false)
        }
    }

    private fun stopVpn() {
        if (!running.getAndSet(false)) return
        Log.i(TAG, "Stopping VPN")
        netCallback?.let { cb ->
            try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) {}
            netCallback = null
        }
        // Summary koneksi
        if (seenConnections.isNotEmpty()) {
            AppLog.add("[VPN] ─── Ringkasan koneksi ───")
            seenConnections.forEach { AppLog.add("[VPN]   $it") }
            AppLog.add("[VPN] ─── ${seenConnections.size} koneksi unik ───")
        }
        AppLog.add("[VPN] Berhenti — ${sessions.size} sesi, ${tunRxTotal.get()} pkt (${tunRxTcp.get()} TCP, ${tunRxUdp.get()} UDP)")
        sessions.values.forEach { it.close() }
        sessions.clear()
        seenConnections.clear()
        tunRxTotal.set(0); tunRxTcp.set(0); tunRxUdp.set(0)
        firstPktLogged.set(false)
        try { tunFd?.close() } catch (_: Exception) {}
        tunFd = null
        tunOut = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ─────────────────────────────────────────────────────────────────────
    // TUN read loop
    // ─────────────────────────────────────────────────────────────────────

    private fun tunReadLoop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val buf = ByteArray(32768)
        var pktCount = 0L
        try {
            while (running.get()) {
                val n = input.read(buf)
                when {
                    n > 0 -> {
                        pktCount++
                        tunRxTotal.incrementAndGet()
                        handleTunPacket(buf, n)
                    }
                    n == 0 -> Thread.yield()
                    else -> {
                        AppLog.add("[VPN] TUN read n=$n setelah $pktCount pkt — loop berhenti")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.add("[VPN] TUN read exception setelah $pktCount pkt: ${e.javaClass.simpleName}: $e")
            if (running.get()) Log.e(TAG, "TUN read error: $e")
        }
        if (pktCount == 0L) {
            AppLog.add("[VPN] ⚠️ Loop exit: 0 pkt! fd non-blocking atau MLBB bypass VPN.")
        }
        AppLog.add("[VPN] tunReadLoop exit — $pktCount pkt total")
    }

    private fun enforceFdBlocking(fd: ParcelFileDescriptor) {
        try {
            val flags = Os.fcntlInt(fd.fileDescriptor, OsConstants.F_GETFL, 0)
            if (flags and OsConstants.O_NONBLOCK != 0) {
                Os.fcntlInt(fd.fileDescriptor, OsConstants.F_SETFL, flags and OsConstants.O_NONBLOCK.inv())
                AppLog.add("[VPN] TUN fd: non-blocking → BLOCKING ✓")
            }
        } catch (e: Exception) {
            AppLog.add("[VPN] Set blocking gagal (lanjut): $e")
        }
    }

    private fun handleTunPacket(buf: ByteArray, len: Int) {
        if (len < 1) return

        val version = (buf[0].toInt() and 0xF0) ushr 4

        // ── Log paket pertama dengan detail ──
        if (firstPktLogged.compareAndSet(false, true)) {
            val hexDump = buf.take(40.coerceAtMost(len)).joinToString("") { "%02x".format(it) }
            AppLog.add("[VPN] 🎯 Paket PERTAMA: ver=$version len=$len hex=$hexDump")
        }

        // ── IPv6: log tapi tidak proses ──
        if (version == 6) {
            if (len >= 8) {
                val nextHdr = buf[6].toInt() and 0xFF
                val protoName = when (nextHdr) { 6 -> "TCP"; 17 -> "UDP"; 58 -> "ICMPv6"; else -> "proto=$nextHdr" }
                // Dst IPv6 di byte 24-39
                if (len >= 40) {
                    val dst = (24..39).joinToString(":") { i -> "%02x".format(buf[i].toInt() and 0xFF) }
                    val connKey = "v6:$protoName→$dst"
                    if (seenConnections.add(connKey)) {
                        AppLog.add("[VPN] IPv6 $protoName → $dst (tidak diproses)")
                    }
                }
            }
            return
        }

        // ── Bukan IPv4: skip ──
        if (version != 4 || len < 20) return

        val proto = buf[9].toInt() and 0xFF
        val ihl = (buf[0].toInt() and 0x0F) * 4
        val dstIpStr = "${buf[16].toInt() and 0xFF}.${buf[17].toInt() and 0xFF}.${buf[18].toInt() and 0xFF}.${buf[19].toInt() and 0xFF}"
        val srcIpStr = "${buf[12].toInt() and 0xFF}.${buf[13].toInt() and 0xFF}.${buf[14].toInt() and 0xFF}.${buf[15].toInt() and 0xFF}"

        when (proto) {
            6 -> { // ── TCP ──
                tunRxTcp.incrementAndGet()
                handleTcpPacket(buf, len, ihl, srcIpStr, dstIpStr)
            }
            17 -> { // ── UDP ──
                tunRxUdp.incrementAndGet()
                handleUdpPacket(buf, len, ihl, srcIpStr, dstIpStr)
            }
            1 -> { // ICMP
                val connKey = "ICMP→$dstIpStr"
                if (seenConnections.add(connKey)) {
                    AppLog.add("[VPN] ICMP → $dstIpStr len=$len")
                }
            }
            else -> {
                val connKey = "P$proto→$dstIpStr"
                if (seenConnections.add(connKey)) {
                    AppLog.add("[VPN] Proto=$proto → $dstIpStr len=$len")
                }
            }
        }
    }

    // ── TCP handler — existing session-based proxy ──
    private fun handleTcpPacket(buf: ByteArray, len: Int, ihl: Int, srcIpStr: String, dstIpStr: String) {
        with(IpTcpPacket) {
            val dstPort  = dstPort(buf)
            val srcPort  = srcPort(buf)
            val mlbbIp   = srcIp(buf)
            val mlbbPort = srcPort
            val srvIp    = dstIp(buf)
            val srvPort  = dstPort
            val isGame   = (dstPort == GAME_PORT || dstPort == BBC_PORT)

            // Log koneksi unik
            val connKey = "TCP→$dstIpStr:$dstPort"
            if (seenConnections.add(connKey)) {
                AppLog.add("[VPN] 🔗 TCP $srcIpStr:$srcPort → $dstIpStr:$dstPort${if (isGame) " 🎮" else ""}")
            }

            val key = sessionKey(mlbbIp, mlbbPort, srvIp)

            val session = sessions.getOrPut(key) {
                val srvIpStr = IpTcpPacket.intToIp(srvIp)
                Log.d(TAG, "New session mlbb:$mlbbPort → $srvIpStr:$srvPort (game=$isGame)")
                AppLog.add("[VPN] Sesi baru: port $mlbbPort → $srvIpStr:$srvPort${if (isGame) " 🎮" else ""}")
                MlbbTcpSession(
                    mlbbIp = mlbbIp, mlbbPort = mlbbPort,
                    serverIp = srvIp, serverPort = srvPort,
                    gamePortOnly = isGame,
                    writeToTun = ::writeToTun,
                    vpnService = this@MlbbVpnService,
                    onClosed = { sessions.remove(key) }
                ).also { newSess ->
                    newSess.onSessionToken = { token, ip ->
                        capturedSessionToken = token
                        capturedServerIp = ip
                        AppLog.add("[VPN] 🔑 Token tersimpan dari $ip!")
                    }
                }
            }

            session.onPacket(buf, len)
        }
    }

    // ── UDP handler — log + forward semua ──
    private fun handleUdpPacket(buf: ByteArray, len: Int, ihl: Int, srcIpStr: String, dstIpStr: String) {
        if (len < ihl + 8) return
        val srcPort = ((buf[ihl].toInt() and 0xFF) shl 8) or (buf[ihl + 1].toInt() and 0xFF)
        val dstPort = ((buf[ihl + 2].toInt() and 0xFF) shl 8) or (buf[ihl + 3].toInt() and 0xFF)
        val udpLen  = ((buf[ihl + 4].toInt() and 0xFF) shl 8) or (buf[ihl + 5].toInt() and 0xFF)
        val payloadOff = ihl + 8
        val payloadLen = len - payloadOff

        // Log koneksi unik
        val connKey = "UDP→$dstIpStr:$dstPort"
        if (seenConnections.add(connKey)) {
            AppLog.add("[VPN] 📡 UDP $srcIpStr:$srcPort → $dstIpStr:$dstPort paylen=$payloadLen")
        }

        // BBC Gift special handling
        if (dstPort == BBC_PORT) {
            handleUdpBbcGift(buf, len)
            return
        }

        // Forward semua UDP via protected socket
        if (payloadLen > 0) {
            try {
                val payload = buf.copyOfRange(payloadOff, payloadOff + payloadLen)
                val sock = DatagramSocket()
                protect(sock)
                val addr = InetAddress.getByName(dstIpStr)
                val pkt = DatagramPacket(payload, payload.size, addr, dstPort)
                sock.send(pkt)
                sock.close()
            } catch (e: Exception) {
                val errKey = "UDP_ERR→$dstIpStr:$dstPort"
                if (seenConnections.add(errKey)) {
                    AppLog.add("[VPN] UDP forward error $dstIpStr:$dstPort: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // UDP BBC Gift interceptor
    // ─────────────────────────────────────────────────────────────────────

    private fun handleUdpBbcGift(buf: ByteArray, len: Int) {
        val payloadOffset = 28
        if (len < payloadOffset + 1) return
        val payloadLen = len - payloadOffset
        val payload = buf.copyOfRange(payloadOffset, payloadOffset + payloadLen)
        val srvIpInt = IpTcpPacket.dstIp(buf)
        val srvIpStr = IpTcpPacket.intToIp(srvIpInt)
        val dstPort = ((buf[22].toInt() and 0xFF) shl 8) or (buf[23].toInt() and 0xFF)

        val opHex = if (payloadLen >= 8) payload.slice(4..7).joinToString("") { "%02x".format(it) } else "????"
        AppLog.add("[VPN] 📡 UDP→$srvIpStr:$dstPort len=$payloadLen op=$opHex")

        // Forward ke server via protected DatagramSocket
        try {
            val sock = DatagramSocket()
            protect(sock)
            val addr = InetAddress.getByName(srvIpStr)
            val pkt = DatagramPacket(payload, payload.size, addr, dstPort)
            sock.send(pkt)
            sock.close()
        } catch (e: Exception) {
            AppLog.add("[VPN] UDP forward error: $e")
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // TUN write
    // ─────────────────────────────────────────────────────────────────────

    fun writeToTun(pkt: ByteArray) {
        synchronized(tunLock) {
            try {
                tunOut?.write(pkt)
            } catch (e: Exception) {
                if (running.get()) Log.e(TAG, "TUN write failed: $e") else Unit
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Injection entry points
    // ─────────────────────────────────────────────────────────────────────

    fun inject(pkt: ByteArray): Boolean {
        var injected = false
        for (session in sessions.values) {
            if (session.gamePortOnly && session.isEstablished()) {
                if (session.inject(pkt)) {
                    injected = true
                    AppLog.add("[VPN] Packet dikirim ke server (${pkt.size} byte)")
                    break
                }
            }
        }
        if (!injected) {
            val gameSessions = sessions.values.count { it.gamePortOnly }
            if (gameSessions == 0) {
                AppLog.add("[VPN] Inject gagal: belum ada sesi port 10003")
            } else {
                AppLog.add("[VPN] Inject gagal: $gameSessions sesi game belum ESTABLISHED")
            }
        }
        return injected
    }

    fun injectRaw(pkt: ByteArray): Boolean {
        for (session in sessions.values) {
            if (session.gamePortOnly && session.isEstablished()) {
                if (session.injectRaw(pkt)) {
                    AppLog.add("[VPN] Raw packet dikirim (${pkt.size}B)")
                    return true
                }
            }
        }
        AppLog.add("[VPN] injectRaw gagal: tidak ada sesi game ESTABLISHED")
        return false
    }

    fun waitForEstablishedGameSession(timeoutMs: Long = 8_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var waited = 0L
        while (System.currentTimeMillis() < deadline) {
            if (sessions.values.any { it.gamePortOnly && it.isEstablished() }) {
                if (waited > 0) AppLog.add("[VPN] Sesi game ESTABLISHED setelah ${waited}ms")
                return true
            }
            Thread.sleep(200)
            waited += 200
        }
        AppLog.add("[VPN] waitForEstablished TIMEOUT ${timeoutMs}ms")
        return false
    }

    fun isRunning() = running.get()

    fun getActiveGameSession(): MlbbTcpSession? =
        sessions.values.firstOrNull { it.gamePortOnly && it.isEstablished() }

    /**
     * Cari sesi established yang serverIp-nya masuk ke subnet tertentu.
     * @param subnet network address sebagai Int (misal 0x9E8CAA00 = 158.140.170.0)
     * @param prefixLen panjang prefix CIDR (misal 24 → mask 0xFFFFFF00)
     */
    fun findSessionByServerSubnet(subnet: Int, prefixLen: Int): MlbbTcpSession? {
        val mask = if (prefixLen <= 0) 0 else (-1 shl (32 - prefixLen))
        return sessions.values.firstOrNull {
            it.isEstablished() && (it.serverIp and mask) == (subnet and mask)
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────

    private fun sessionKey(mlbbIp: Int, mlbbPort: Int, srvIp: Int): Long =
        (mlbbIp.toLong() and 0xFFFFFFFFL shl 32) or
        ((mlbbPort.toLong() and 0xFFFFL) shl 16) or
        (srvIp.toLong() and 0xFFFFL)

    private fun createNotifChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                NOTIF_CHANNEL, "MLBB VPN", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Background interceptor" }
            getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(ch)
        }
    }

    private fun buildNotif(): Notification {
        val stopIntent = Intent(this, MlbbVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val pi = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, NOTIF_CHANNEL)
            .setContentTitle("MLBB Interceptor aktif")
            .setContentText("Mengintersep port $GAME_PORT")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .addAction(Notification.Action.Builder(null, "Stop", pi).build())
            .setOngoing(true)
            .build()
    }
}
