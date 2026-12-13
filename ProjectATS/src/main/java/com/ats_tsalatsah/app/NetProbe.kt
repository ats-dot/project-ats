package com.ats_tsalatsah.app

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import java.net.Inet6Address
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Pendeteksi jaringan antara apk game (klien) dan servernya, hanya di putaran 1.
// Tidak mengirim apa pun ke internet: semua dibaca lewat Shizuku dari HP sendiri.
//  - Tiap apk dicuplik dua kali selama jatah waktunya (sekitar 45% dan 85%), di thread sendiri, jadi tidak menambah waktu.
//  - Cuplikan: apakah proses apk hidup, daftar koneksi TCP milik UID apk itu (/proc/net/tcp dan tcp6), dan di cuplikan
//    terakhir baris logcat apk itu yang berisi kata kunci error jaringan.
//  - Sekali per sesi: VPN, proxy, Private DNS, DNS, IPv6, jam otomatis, Data Saver, dan daftar UID yang dibatasi data latar.
// Di akhir putaran 1 hasilnya ditulis ke satu berkas teks di Download/Project ats (bukan ke log sesi).
object NetProbe {

    private class Row(val ip: String, val port: Int, val state: String)

    private class Sample(val alive: Boolean, val rows: List<Row>, val errs: List<String>, val note: String)

    private class Entry(val pkg: String, val uid: Int, val attempt: Int) {
        val samples = ArrayList<Sample>()
        var thread: Thread? = null
    }

    private val lock = Any()
    private val entries = ArrayList<Entry>()
    private val attempts = HashMap<String, Int>()
    private var globalThread: Thread? = null
    private var global = ArrayList<String>()
    private var blacklistRaw = ""
    private var policyDump = ""
    @Volatile private var cancelled = false

    private val ERR_WORDS = "unreachable|unknownhost|unknown host|no address associated|econn|etimedout|timed out|" +
        "timeout|socketexception|failed to connect|connection refused|connection reset|ssl.*(fail|error)|" +
        "handshake|could not resolve|resolve.*fail|network is|no route|software caused"

    private val STATES = mapOf(
        "01" to "ESTABLISHED", "02" to "SYN_SENT", "03" to "SYN_RECV", "04" to "FIN_WAIT1", "05" to "FIN_WAIT2",
        "06" to "TIME_WAIT", "07" to "CLOSE", "08" to "CLOSE_WAIT", "09" to "LAST_ACK", "0A" to "LISTEN", "0B" to "CLOSING"
    )

    // Awal sesi: kosongkan data lama dan ambil info umum HP di latar
    fun begin(ctx: Context) {
        synchronized(lock) {
            entries.clear()
            attempts.clear()
            global = ArrayList()
            blacklistRaw = ""
            policyDump = ""
        }
        cancelled = false
        val t = Thread { readGlobal(ctx.applicationContext) }
        t.isDaemon = true
        globalThread = t
        t.start()
    }

    // Dipanggil tepat sesudah apk dibuka. windowMs = jatah waktu apk itu.
    fun watch(pkg: String, uid: Int, windowMs: Long) {
        val e: Entry
        synchronized(lock) {
            val n = (attempts[pkg] ?: 0) + 1
            attempts[pkg] = n
            e = Entry(pkg, uid, n)
            entries.add(e)
        }
        val t0 = SystemClock.uptimeMillis()
        val w = if (windowMs < 3000L) 3000L else windowMs
        val t = Thread {
            try {
                sampleAt(e, t0 + (w * 45) / 100, false)
                sampleAt(e, t0 + (w * 85) / 100, true)
            } catch (x: Throwable) {
                synchronized(lock) { e.samples.add(Sample(false, emptyList(), emptyList(), "cuplikan gagal: ${x.javaClass.simpleName}")) }
            }
        }
        t.isDaemon = true
        e.thread = t
        t.start()
    }

    private fun sampleAt(e: Entry, at: Long, withLog: Boolean) {
        while (!cancelled && SystemClock.uptimeMillis() < at) {
            try {
                Thread.sleep(minOf(50L, maxOf(1L, at - SystemClock.uptimeMillis())))
            } catch (x: InterruptedException) {
                return
            }
        }
        if (cancelled) return
        val sb = StringBuilder()
        sb.append("echo ==PID; pidof ").append(e.pkg).append("; echo ==TCP; cat /proc/net/tcp /proc/net/tcp6 2>&1;")
        if (withLog) {
            sb.append(" echo ==LOG; logcat -d -v threadtime -t 3000 --uid=").append(e.uid)
                .append(" 2>&1 | grep -iE '").append(ERR_WORDS).append("' | tail -n 60;")
        }
        val r = ShizukuHelper.shell(arrayOf("sh", "-c", sb.toString()))
        val s = if (r.first == -1 && r.second.isEmpty()) {
            Sample(false, emptyList(), emptyList(), "Shizuku tidak bisa menjalankan perintah: ${r.third}")
        } else {
            parseSample(r.second, e.uid)
        }
        synchronized(lock) { e.samples.add(s) }
    }

    private fun parseSample(out: String, uid: Int): Sample {
        var part = ""
        var pid = ""
        val tcp = ArrayList<String>()
        val log = ArrayList<String>()
        for (ln in out.lines()) {
            when {
                ln == "==PID" -> part = "pid"
                ln == "==TCP" -> part = "tcp"
                ln == "==LOG" -> part = "log"
                part == "pid" -> pid += ln.trim()
                part == "tcp" -> tcp.add(ln)
                part == "log" -> log.add(ln)
            }
        }
        val rows = ArrayList<Row>()
        for (ln in tcp) {
            val p = ln.trim().split(Regex("\\s+"))
            if (p.size < 8 || p[0].startsWith("sl")) continue
            if (p[7].toIntOrNull() != uid) continue
            val rem = addr(p[2]) ?: continue
            if (isLocal(rem.first)) continue
            rows.add(Row(rem.first, rem.second, STATES[p[3].uppercase()] ?: p[3]))
        }
        // Baris logcat: buang kolom tanggal, jam, pid, tid supaya pesan sama bisa digabung
        val errs = ArrayList<String>()
        for (ln in log) {
            val cols = ln.trim().split(Regex("\\s+"), 6)
            val msg = if (cols.size >= 6) cols[4] + " " + cols[5] else ln.trim()
            val cut = if (msg.length > 180) msg.substring(0, 180) else msg
            if (cut.isNotEmpty() && !errs.contains(cut)) errs.add(cut)
        }
        return Sample(pid.isNotEmpty(), rows, errs.takeLast(8), "")
    }

    private fun isLocal(ip: String): Boolean =
        ip == "0.0.0.0" || ip == "::" || ip == "::1" || ip.startsWith("127.")

    // Alamat dari /proc/net/tcp: IPv4 8 digit hex (urutan byte terbalik), IPv6 32 digit hex (tiap 4 byte terbalik)
    private fun addr(h: String): Pair<String, Int>? {
        val i = h.indexOf(':')
        if (i < 0) return null
        val a = h.substring(0, i)
        val port = h.substring(i + 1).toIntOrNull(16) ?: return null
        return try {
            if (a.length == 8) {
                Pair(v4(a), port)
            } else if (a.length == 32) {
                val w = a.chunked(8)
                if (w[0] == "00000000" && w[1] == "00000000" && w[2].uppercase() == "FFFF0000") {
                    Pair(v4(w[3]), port)
                } else {
                    val groups = ArrayList<String>()
                    for (x in w) {
                        val b = x.chunked(2).reversed()
                        groups.add((b[0] + b[1]).lowercase().trimStart('0').ifEmpty { "0" })
                        groups.add((b[2] + b[3]).lowercase().trimStart('0').ifEmpty { "0" })
                    }
                    Pair(groups.joinToString(":"), port)
                }
            } else null
        } catch (x: Throwable) {
            null
        }
    }

    private fun v4(a: String): String = a.chunked(2).reversed().joinToString(".") { it.toInt(16).toString() }

    // Info umum HP, sekali per sesi
    private fun readGlobal(ctx: Context) {
        val g = ArrayList<String>()
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            val lp = if (net != null) cm.getLinkProperties(net) else null
            if (net == null || caps == null) {
                g.add("Jaringan aktif: TIDAK ADA")
            } else {
                val tr = ArrayList<String>()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) tr.add("WiFi")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) tr.add("Seluler")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) tr.add("Ethernet")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) tr.add("VPN")
                g.add("Jaringan aktif: " + (if (tr.isEmpty()) "tidak dikenal" else tr.joinToString(" + ")))
                g.add("Internet tervalidasi Android: " +
                    (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "ya" else "TIDAK (Android sendiri menilai internetnya bermasalah)"))
                g.add("Berbayar per kuota (metered): " +
                    (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "tidak" else "ya"))
            }
            var vpn = false
            for (n in cm.allNetworks) {
                val c = cm.getNetworkCapabilities(n)
                if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) vpn = true
            }
            g.add("VPN aktif: " + (if (vpn) "YA" else "tidak"))
            if (lp != null) {
                g.add("Server DNS: " + (if (lp.dnsServers.isEmpty()) "kosong" else lp.dnsServers.joinToString(", ") { it.hostAddress ?: "?" }))
                g.add("Private DNS aktif: " + (if (lp.isPrivateDnsActive) "YA" + (lp.privateDnsServerName?.let { " ($it)" } ?: "") else "tidak"))
                val v6 = lp.linkAddresses.any { it.address is Inet6Address && !it.address.isLinkLocalAddress && !it.address.isLoopbackAddress }
                g.add("Alamat IPv6: " + (if (v6) "ada" else "tidak ada"))
                g.add("Proxy jaringan: " + (lp.httpProxy?.toString() ?: "tidak ada"))
            }
        } catch (x: Throwable) {
            g.add("Info jaringan Android tidak terbaca: ${x.javaClass.simpleName} ${x.message ?: ""}")
        }
        fun sh(label: String, cmd: String) {
            val r = ShizukuHelper.shell(arrayOf("sh", "-c", cmd))
            val t = (if (r.second.isNotEmpty()) r.second else r.third).trim().replace('\n', ' ')
            g.add("$label: " + (if (t.isEmpty()) "-" else if (t.length > 160) t.substring(0, 160) else t))
        }
        sh("Mode Private DNS (pengaturan)", "settings get global private_dns_mode")
        sh("Proxy global (pengaturan)", "settings get global http_proxy")
        sh("Waktu otomatis", "settings get global auto_time")
        sh("Data Saver", "cmd netpolicy get restrict-background")
        val bl = ShizukuHelper.shell(arrayOf("sh", "-c", "cmd netpolicy list restrict-background-blacklist 2>&1"))
        val dm = ShizukuHelper.shell(arrayOf("sh", "-c", "dumpsys netpolicy 2>&1 | head -n 600"))
        synchronized(lock) {
            blacklistRaw = bl.second
            policyDump = dm.second
            global = g
        }
    }

    // Akhir putaran 1: tunggu cuplikan selesai, tulis berkas. Hasil: satu baris untuk log (atau null kalau tidak ada data)
    fun finish(ctx: Context, map: Map<Int, String>): String? {
        val list: List<Entry>
        synchronized(lock) { list = ArrayList(entries) }
        if (list.isEmpty()) return null
        val end = SystemClock.uptimeMillis() + 6000L
        for (e in list) {
            val t = e.thread ?: continue
            val left = end - SystemClock.uptimeMillis()
            if (left > 0) try { t.join(left) } catch (x: InterruptedException) { }
        }
        val gt = globalThread
        if (gt != null) {
            val left = end - SystemClock.uptimeMillis()
            if (left > 0) try { gt.join(left) } catch (x: InterruptedException) { }
        }
        cancelled = true
        return try {
            val text = buildReport(list, map)
            "Hasil cek jaringan: " + save(ctx, text)
        } catch (x: Throwable) {
            "Hasil cek jaringan gagal disimpan: ${x.javaClass.simpleName} ${x.message ?: ""}"
        }
    }

    private class Verdict(val code: String, val text: String)

    private fun verdict(e: Entry, blocked: Boolean, policyLines: List<String>): Verdict {
        val ss = synchronized(lock) { ArrayList(e.samples) }
        if (ss.isEmpty()) return Verdict("belum", "tidak sempat dicek (apk ditutup atau sesi dihentikan sebelum cuplikan)")
        val rows = ss.flatMap { it.rows }
        val alive = ss.any { it.alive }
        val est = rows.filter { it.state == "ESTABLISHED" }.map { it.ip + ":" + it.port }.distinct()
        val syn = rows.filter { it.state == "SYN_SENT" }.map { it.ip + ":" + it.port }.distinct()
        val failNote = ss.firstOrNull { it.note.isNotEmpty() }?.note
        return when {
            failNote != null && rows.isEmpty() -> Verdict("gagal", failNote)
            blocked -> Verdict("blokir", "DIBLOKIR: UID apk ini ada di daftar hitam data latar HP (Data Saver / pembatasan data)")
            policyLines.any { it.contains("REJECT", true) } -> Verdict("blokir", "DIBLOKIR: kebijakan jaringan HP menolak UID apk ini")
            est.isNotEmpty() && syn.isEmpty() -> Verdict("ok", "tersambung ke ${est.size} alamat, tidak ada yang menggantung")
            est.isNotEmpty() -> Verdict("sebagian", "tersambung ke ${est.size} alamat, tapi ${syn.size} alamat menggantung (tidak dijawab)")
            syn.isNotEmpty() -> Verdict("menggantung", "paket keluar tapi TIDAK ADA jawaban dari ${syn.size} alamat (diblokir jaringan atau server tidak merespons)")
            !alive -> Verdict("tertutup", "proses apk sudah tidak ada saat dicek (game tertutup sendiri atau sudah dibersihkan)")
            rows.isEmpty() -> Verdict("kosong", "apk hidup tapi TIDAK ADA koneksi sama sekali (kemungkinan DNS gagal atau dibatasi sebelum sempat sambung)")
            else -> Verdict("lain", "koneksi hanya berstatus: " + rows.map { it.state }.distinct().joinToString(", "))
        }
    }

    private fun buildReport(list: List<Entry>, map: Map<Int, String>): String {
        val srvOf = HashMap<String, Int>()
        for ((s, p) in map) srvOf[p] = s
        val g: List<String>
        val bl: String
        val dump: String
        synchronized(lock) { g = ArrayList(global); bl = blacklistRaw; dump = policyDump }
        val dumpLines = dump.lines()

        val items = ArrayList<Triple<Entry, Verdict, List<String>>>()
        for (e in list) {
            val blocked = Regex("(?<![0-9])" + e.uid + "(?![0-9])").containsMatchIn(bl)
            val pol = dumpLines.filter { Regex("(?<![0-9])" + e.uid + "(?![0-9])").containsMatchIn(it) }
                .map { it.trim() }.filter { it.isNotEmpty() }.take(3)
            items.add(Triple(e, verdict(e, blocked, pol), pol))
        }
        val count = HashMap<String, Int>()
        for (x in items) count[x.second.code] = (count[x.second.code] ?: 0) + 1

        val sb = StringBuilder()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        sb.append("CEK JARINGAN PUTARAN 1 (Project ats)\n")
        sb.append("Waktu: ").append(now).append("\n")
        sb.append("Percobaan dicek: ").append(items.size).append("\n\n")

        sb.append("== KESIMPULAN ==\n")
        val names = linkedMapOf(
            "ok" to "tersambung normal", "sebagian" to "tersambung sebagian", "menggantung" to "paket keluar tanpa jawaban",
            "kosong" to "hidup tapi tanpa koneksi", "blokir" to "diblokir pembatasan HP", "tertutup" to "apk sudah tertutup saat dicek",
            "gagal" to "pengecekan gagal", "belum" to "tidak sempat dicek", "lain" to "status lain"
        )
        for ((k, v) in names) if ((count[k] ?: 0) > 0) sb.append("- ").append(count[k]).append(" apk: ").append(v).append("\n")
        val hints = ArrayList<String>()
        if (g.any { it.startsWith("VPN aktif: YA") }) hints.add("VPN sedang aktif. Coba matikan VPN, lalu ulangi.")
        if (g.any { it.startsWith("Private DNS aktif: YA") }) hints.add("Private DNS aktif. Kalau ada banyak apk 'hidup tanpa koneksi', coba ubah Private DNS ke Otomatis atau Mati.")
        if (g.any { it.contains("TIDAK (Android sendiri") }) hints.add("Android menilai internet WiFi/seluler ini bermasalah (tidak tervalidasi).")
        if ((count["blokir"] ?: 0) > 0) hints.add("Ada apk yang dibatasi data latar. Cek Data Saver dan 'Data latar' di pengaturan apk itu.")
        if ((count["menggantung"] ?: 0) + (count["sebagian"] ?: 0) > 0) hints.add("Ada alamat yang tidak menjawab: biasanya jaringan atau operator memblokir server game, atau server sedang bermasalah. Coba ganti jaringan (WiFi lain atau data seluler).")
        if ((count["kosong"] ?: 0) > 0) hints.add("Apk yang hidup tapi tanpa koneksi biasanya gagal DNS. Lihat baris error di bawah.")
        if (hints.isEmpty()) hints.add("Tidak ada tanda masalah jaringan yang jelas dari pembacaan ini.")
        for (h in hints) sb.append("* ").append(h).append("\n")

        sb.append("\n== KONDISI HP ==\n")
        if (g.isEmpty()) sb.append("(belum terbaca)\n") else for (x in g) sb.append(x).append("\n")

        sb.append("\n== PER APK ==\n")
        val sorted = items.sortedWith(compareBy({ srvOf[it.first.pkg] ?: Int.MAX_VALUE }, { it.first.pkg }, { it.first.attempt }))
        for ((e, v, pol) in sorted) {
            val srv = srvOf[e.pkg]
            sb.append("\n").append(e.pkg)
            if (e.attempt > 1) sb.append(" (percobaan ").append(e.attempt).append(")")
            sb.append("\n  server: ").append(srv ?: "tidak terbaca").append("   uid: ").append(e.uid).append("\n")
            sb.append("  hasil: ").append(v.text).append("\n")
            val ss = synchronized(lock) { ArrayList(e.samples) }
            val rows = LinkedHashMap<String, String>()
            for (s in ss) for (r in s.rows) rows[r.ip + ":" + r.port] = r.state
            if (rows.isNotEmpty()) {
                sb.append("  alamat yang dicoba:\n")
                for ((k, st) in rows.entries.take(10)) sb.append("    ").append(k).append("  ").append(st).append("\n")
                if (rows.size > 10) sb.append("    ... dan ").append(rows.size - 10).append(" lainnya\n")
            }
            for (p in pol) sb.append("  kebijakan: ").append(if (p.length > 160) p.substring(0, 160) else p).append("\n")
            val errs = ss.flatMap { it.errs }.distinct().takeLast(6)
            for (x in errs) sb.append("  log error: ").append(x).append("\n")
        }
        sb.append("\nCatatan: dibaca dari HP lewat Shizuku, tidak ada yang dikirim ke internet. ")
        sb.append("Cuplikan diambil sekitar 45% dan 85% jatah waktu tiap apk. ")
        sb.append("Koneksi yang sudah ditutup (TIME_WAIT) tidak tercatat dengan UID, jadi tidak muncul di sini.\n")
        return sb.toString()
    }

    // Simpan ke Download/Project ats/Cek_jaringan_<waktu>.txt. Hasil: jalur untuk log
    private fun save(ctx: Context, text: String): String {
        val cr = ctx.contentResolver
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "Cek_jaringan_$stamp.txt"
        val cv = ContentValues()
        cv.put(MediaStore.Downloads.DISPLAY_NAME, name)
        cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain")
        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Project ats")
        cv.put(MediaStore.Downloads.IS_PENDING, 1)
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("tidak bisa membuat file")
        val out = cr.openOutputStream(uri) ?: throw IllegalStateException("tidak bisa menulis file")
        out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        val done = ContentValues()
        done.put(MediaStore.Downloads.IS_PENDING, 0)
        cr.update(uri, done, null, null)
        return "Download/Project ats/$name"
    }
}
