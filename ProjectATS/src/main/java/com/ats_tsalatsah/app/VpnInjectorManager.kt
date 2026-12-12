package com.ats_tsalatsah.app

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log

/**
 * Public singleton API for the MLBB TCP interceptor.
 *
 * Usage from MainActivity / RunnerService:
 *
 *   // 1. Request VPN permission
 *   val permIntent = VpnInjectorManager.prepareVpn(context)
 *   if (permIntent != null) launcher.launch(permIntent)
 *   else VpnInjectorManager.startVpn(context)
 *
 *   // 2. After VPN is running and MLBB has opened its game session:
 *   VpnInjectorManager.injectVgKlaim()
 *   VpnInjectorManager.injectBbcKirim("123456789")
 *   VpnInjectorManager.injectTopup500DM()
 *
 *   // 3. When done
 *   VpnInjectorManager.stopVpn(context)
 */
object VpnInjectorManager {

    private const val TAG = "VpnInjector"

    // ─── VPN lifecycle ────────────────────────────────────────────────────

    fun prepareVpn(context: Context): Intent? =
        VpnService.prepare(context)

    fun startVpn(context: Context, targetPkg: String? = null) {
        val intent = Intent(context, MlbbVpnService::class.java).apply {
            action = MlbbVpnService.ACTION_START
            if (targetPkg != null) putExtra(MlbbVpnService.EXTRA_TARGET_PKG, targetPkg)
        }
        context.startForegroundService(intent)
        Log.i(TAG, "startVpn requested (target=$targetPkg)")
        AppLog.add("[VPN] Service dimulai${if (targetPkg != null) " — target: $targetPkg" else ""}")
    }

    fun stopVpn(context: Context) {
        val intent = Intent(context, MlbbVpnService::class.java).apply {
            action = MlbbVpnService.ACTION_STOP
        }
        context.startService(intent)
        Log.i(TAG, "stopVpn requested")
        AppLog.add("[VPN] Stop diminta")
    }

    fun isRunning(): Boolean = MlbbVpnService.instance?.isRunning() == true

    // ─── Injection API ────────────────────────────────────────────────────

    fun injectVgKlaim(variant: Int = 1): Boolean {
        val svc = guardService() ?: return false
        AppLog.add("[INJ] VG Klaim variant=$variant...")
        val pkt = MlbbPacketCrafter.craftVgKlaim(variant)
        return svc.inject(pkt).also { ok ->
            Log.i(TAG, "injectVgKlaim variant=$variant → $ok")
            AppLog.add("[INJ] VG Klaim → ${if (ok) "OK dikirim" else "GAGAL"}")
        }
    }

    fun injectBbcKirim(targetId: String): Boolean {
        val svc = guardService() ?: return false
        AppLog.add("[INJ] BBC Kirim → id=$targetId...")
        val pkt = MlbbPacketCrafter.craftBbcKirim(targetId)
        return svc.inject(pkt).also { ok ->
            Log.i(TAG, "injectBbcKirim id=$targetId → $ok")
            AppLog.add("[INJ] BBC Kirim → ${if (ok) "OK dikirim" else "GAGAL"}")
        }
    }

    fun injectTopup500DM(): Boolean {
        val svc = guardService() ?: return false
        AppLog.add("[INJ] TopUp 500DM...")
        val pkt = MlbbPacketCrafter.craftTopup500DM()
        return svc.inject(pkt).also { ok ->
            Log.i(TAG, "injectTopup500DM → $ok")
            AppLog.add("[INJ] TopUp 500DM → ${if (ok) "OK dikirim" else "GAGAL"}")
        }
    }

    // ─── Full TCP injection (advance server Pergi + top-up) ─────────

    fun injectAdvServerPergi(): Boolean {
        val svc = guardService() ?: return false
        val pkt = InjectionEngine.craftPergiReplay()
        if (pkt == null) {
            AppLog.add("[INJ] AdvServer Pergi TCP: template belum ada, butuh UI tap dulu")
            return false
        }
        return svc.inject(pkt).also { ok ->
            AppLog.add("[INJ] AdvServer Pergi TCP inject → ${if (ok) "OK" else "GAGAL"}")
        }
    }

    fun hasAdvServerPergiTemplate(): Boolean = InjectionEngine.hasPergiTemplate

    fun injectTopupSequence(): Boolean {
        val svc = guardService() ?: return false
        val open   = InjectionEngine.capturedTopupOpen
        val charge = InjectionEngine.capturedTopupCharge
        val buy    = InjectionEngine.capturedTopupBuy
        if (open == null || charge == null || buy == null) {
            AppLog.add("[INJ] TopUp TCP: template belum lengkap (open=${open != null} charge=${charge != null} buy=${buy != null})")
            return false
        }
        AppLog.add("[INJ] TopUp TCP sequence: 7000a19a → 7000cf63×2 → 7000a6f9")
        val openSeq = InjectionEngine.nextTopupSeq()
        val openPatched = InjectionEngine.patchSeqInTemplate(open, 10, openSeq)
        AppLog.add("[INJ] TopUp Open (a19a) seq patched → $openSeq (0x${"%04x".format(openSeq)})")
        if (!svc.injectRaw(openPatched)) {
            AppLog.add("[INJ] TopUp 7000a19a GAGAL")
            return false
        }
        Thread.sleep(120)
        for (i in 1..2) {
            val chargePkt = InjectionEngine.craftChargeReplay()
            if (chargePkt == null || !svc.injectRaw(chargePkt)) {
                AppLog.add("[INJ] TopUp 7000cf63 #$i GAGAL")
                return false
            }
            Thread.sleep(80)
        }
        Thread.sleep(200)
        val buySeq = InjectionEngine.nextTopupSeq()
        val buyPatched = InjectionEngine.patchSeqInTemplate(buy, 9, buySeq)
        AppLog.add("[INJ] TopUp Buy seq patched → $buySeq (0x${"%04x".format(buySeq)})")
        if (!svc.injectRaw(buyPatched)) {
            AppLog.add("[INJ] TopUp 7000a6f9 GAGAL")
            return false
        }
        InjectionEngine.topupBuySentTime.set(System.currentTimeMillis())
        AppLog.add("[INJ] TopUp TCP sequence injected — menunggu 7000a39c...")
        return true
    }

    fun injectTopupConfirm(): Boolean {
        val svc    = guardService() ?: return false
        val charge = InjectionEngine.capturedTopupCharge
        val buy    = InjectionEngine.capturedTopupBuy
        if (charge == null || buy == null) {
            AppLog.add("[INJ] TopUp Confirm TCP: template belum ada (charge=${charge != null} buy=${buy != null})")
            return false
        }
        AppLog.add("[INJ] TopUp Confirm TCP: 7000cf63×2 → 7000a6f9")
        for (i in 1..2) {
            val chargePkt = InjectionEngine.craftChargeReplay()
            if (chargePkt == null || !svc.injectRaw(chargePkt)) {
                AppLog.add("[INJ] TopUp 7000cf63 #$i GAGAL")
                return false
            }
            Thread.sleep(80)
        }
        Thread.sleep(200)
        val buySeq = InjectionEngine.nextTopupSeq()
        val buyPatched = InjectionEngine.patchSeqInTemplate(buy, 9, buySeq)
        AppLog.add("[INJ] TopUp Confirm Buy seq patched → $buySeq (0x${"%04x".format(buySeq)})")
        if (!svc.injectRaw(buyPatched)) {
            AppLog.add("[INJ] TopUp 7000a6f9 GAGAL")
            return false
        }
        InjectionEngine.topupBuySentTime.set(System.currentTimeMillis())
        AppLog.add("[INJ] TopUp Confirm TCP injected — menunggu 7000a39c...")
        return true
    }

    fun hasTopupTemplates(): Boolean = InjectionEngine.hasTopupTemplates

    fun hasTopupConfirmTemplates(): Boolean =
        InjectionEngine.capturedTopupCharge != null &&
        InjectionEngine.capturedTopupBuy    != null

    fun hasAdvServerKlaimTemplates(): Boolean = InjectionEngine.hasAdvServerKlaimTemplates

    fun injectAdvServerKlaimFull(onResult: ((String) -> Unit)? = null): Boolean {
        val svc = guardService() ?: return false
        val ce95Template   = InjectionEngine.capturedCe95Template
        val klaim849aTemplate = InjectionEngine.capturedKlaim849a
        if (ce95Template == null) {
            AppLog.add("[INJ] AdvServer Klaim: template ce95 belum ada — perlu tap advance server via UI dulu")
            onResult?.invoke("Template ce95 belum ada")
            return false
        }
        if (klaim849aTemplate == null) {
            AppLog.add("[INJ] AdvServer Klaim: template 849a belum ada — perlu tap advance server via UI dulu")
            onResult?.invoke("Template 849a belum ada")
            return false
        }
        InjectionEngine.clearAdvServerKlaimFlag()
        InjectionEngine.advKlaimSentTime.set(0L)
        Thread {
            AppLog.add("[INJ] AdvServer Klaim full TCP mulai...")
            val fb98 = InjectionEngine.capturedFb98Template
            if (fb98 != null) {
                svc.injectRaw(fb98)
                AppLog.add("[INJ] 7000fb98 auth token request injected")
                Thread.sleep(100)
            }
            val pergiPkt = InjectionEngine.craftPergiReplay()
            if (pergiPkt != null) {
                svc.injectRaw(pergiPkt)
                AppLog.add("[INJ] 7000869a Pergi injected")
            } else {
                AppLog.add("[INJ] WARNING: Pergi template null — advance server mungkin gagal tapi lanjut...")
            }
            Thread.sleep(2500)
            InjectionEngine.clearCf95Flag()
            val ce95Pkt = InjectionEngine.craftCe95Replay()
            if (ce95Pkt != null) {
                svc.injectRaw(ce95Pkt)
                AppLog.add("[INJ] 7000ce95 server selection injected dengan seq terbaru")
            } else {
                AppLog.add("[INJ] WARNING: ce95 template null — advance server mungkin gagal")
            }
            var cf95Waited = 0
            while (cf95Waited < 5000 && !InjectionEngine.isCf95Received()) {
                Thread.sleep(100)
                cf95Waited += 100
            }
            if (InjectionEngine.isCf95Received()) {
                AppLog.add("[INJ] cf95 ack diterima (${cf95Waited}ms) — kirim 849a klaim")
            } else {
                AppLog.add("[INJ] WARNING: cf95 tidak datang dalam 5s — kirim 849a tetap (best effort)")
            }
            val klaimPkt = InjectionEngine.craftKlaim849aReplay()
            if (klaimPkt != null) {
                InjectionEngine.advKlaimSentTime.set(System.currentTimeMillis())
                svc.injectRaw(klaimPkt)
                AppLog.add("[INJ] 7000849a KLAIM injected — menunggu 7000a39c atau 7000859a...")
            } else {
                AppLog.add("[INJ] GAGAL: template 849a null saat mau inject")
                onResult?.invoke("GAGAL: template 849a null")
                return@Thread
            }
            var waited = 0
            while (waited < 15_000) {
                Thread.sleep(500)
                waited += 500
                if (InjectionEngine.isAdvServerKlaimConfirmed()) {
                    AppLog.add("[INJ] AdvServer Klaim SUKSES ✅ (${waited}ms)")
                    onResult?.invoke("✅ Advance Server Klaim berhasil!")
                    return@Thread
                }
            }
            AppLog.add("[INJ] AdvServer Klaim TIMEOUT 15s — lihat AppLog")
            onResult?.invoke("⏳ Timeout — tidak ada respons dari server")
        }.also { it.isDaemon = true }.start()
        return true
    }

    // ─── Connection & token accessors ──────────────────────────────────────

    /** All unique connections seen by VPN (e.g. "TCP→1.2.3.4:30220") */
    fun seenConnections(): Set<String> =
        MlbbVpnService.instance?.getSeenConnections() ?: emptySet()

    /** Non-DNS, non-standard-HTTPS server connections (game/app servers) */
    fun serverConnections(): List<String> {
        val dns = setOf("8.8.8.8", "8.8.4.4", "1.1.1.1", "1.0.0.1")
        return seenConnections()
            .filter { it.startsWith("TCP→") || it.startsWith("UDP→") }
            .filter { conn ->
                val parts = conn.substringAfter("→").split(":")
                val ip = parts.getOrNull(0) ?: return@filter false
                val port = parts.getOrNull(1)?.toIntOrNull() ?: return@filter false
                // Filter out DNS (53, 853) and DNS-over-HTTPS to known resolvers
                !(port == 53 || port == 853 || (port == 443 && ip in dns))
            }
    }

    fun capturedToken(): ByteArray? = MlbbVpnService.capturedSessionToken
    fun capturedServerIp(): String? = MlbbVpnService.capturedServerIp

    fun clearCapturedToken() {
        MlbbVpnService.capturedSessionToken = null
        MlbbVpnService.capturedServerIp = null
        AppLog.add("[VPN] Session token dihapus")
    }

    // ─── VG Klaim via VPN (auto flow: CE82 → B4EA → 8E85 → A39C) ────────

    fun performVgKlaimViaVpn(onResult: (String) -> Unit) {
        val svc = guardService() ?: run { onResult("VPN tidak aktif"); return }
        val session = svc.getActiveGameSession() ?: run {
            onResult("Belum ada sesi game aktif — buka MLBB terlebih dahulu")
            return
        }
        val token = MlbbVpnService.capturedSessionToken ?: run {
            onResult("Session token belum tercapture — tunggu MLBB login selesai lalu coba lagi")
            return
        }
        AppLog.add("[VPN_KL] Memulai Auto Klaim VG...")
        var state = "QUERYING"

        session.onServerData = dataCallback@{ data ->
            if (data.size < 8) return@dataCallback
            val opc = ((data[4].toUByte().toInt() shl 24) or
                       (data[5].toUByte().toInt() shl 16) or
                       (data[6].toUByte().toInt() shl  8) or
                        data[7].toUByte().toInt())
            when {
                opc == 0x7000B4EA.toInt() && state == "QUERYING" -> {
                    state = "CLAIMING"
                    AppLog.add("[VPN_KL] B4EA VG status diterima — mengirim 8E85 claim...")
                    session.inject(MlbbPacketCrafter.craftVgClaim())
                }
                opc == 0x7000A39C.toInt() && state == "CLAIMING" -> {
                    state = "DONE"
                    session.onServerData = null
                    AppLog.add("[VPN_KL] A39C: Claim sukses!")
                    onResult("VG Klaim berhasil!")
                }
            }
        }

        val queryPkt = try {
            MlbbPacketCrafter.craftVgQuery(token)
        } catch (e: Exception) {
            session.onServerData = null
            AppLog.add("[VPN_KL] Gagal craft CE82: ${e.message}")
            onResult("Gagal craft paket CE82: ${e.message}")
            return
        }
        svc.inject(queryPkt)
        AppLog.add("[VPN_KL] CE82 dikirim (${queryPkt.size}B, token=${token.size}B) — menunggu B4EA...")

        Thread {
            Thread.sleep(30_000L)
            if (state != "DONE") {
                session.onServerData = null
                AppLog.add("[VPN_KL] Timeout 30 detik — lihat AppLog")
                onResult("Timeout — tidak ada respons dari server. Cek AppLog.")
            }
        }.also { it.isDaemon = true }.start()
    }

    // ─── Klaim reward TCP injection ───────────────────────────────────────

    fun injectKlaimAll(): Int {
        val svc = guardService() ?: return 0

        if (!svc.waitForEstablishedGameSession(8_000L)) {
            AppLog.add("[VGK] KlaimTCP BATAL: sesi game tidak ESTABLISHED dalam 8 detik")
            return 0
        }

        val seq0 = InjectionEngine.nextSeq2()
        var sent = 0

        val pkt1 = MlbbPacketCrafter.craftKlaimHadiahPembaruan(seq0)
        if (svc.injectRaw(pkt1)) {
            AppLog.add("[VGK] KlaimTCP HadiahPembaruan dikirim seq=${"%04x".format(seq0)}")
            sent++
        } else {
            AppLog.add("[VGK] KlaimTCP HadiahPembaruan GAGAL (sesi tidak ready)")
        }
        Thread.sleep(80)

        val pkt2 = MlbbPacketCrafter.craftKlaimVgCoin((seq0 + 1) and 0xFFFF)
        if (svc.injectRaw(pkt2)) {
            AppLog.add("[VGK] KlaimTCP VgCoinSupply dikirim seq=${"%04x".format((seq0 + 1) and 0xFFFF)}")
            sent++
        } else {
            AppLog.add("[VGK] KlaimTCP VgCoinSupply GAGAL (sesi tidak ready)")
        }
        Thread.sleep(80)

        val pkt3 = MlbbPacketCrafter.craftKlaimVerifikasiUsia((seq0 + 2) and 0xFFFF)
        if (svc.injectRaw(pkt3)) {
            AppLog.add("[VGK] KlaimTCP VerifikasiUsia dikirim seq=${"%04x".format((seq0 + 2) and 0xFFFF)}")
            sent++
        } else {
            AppLog.add("[VGK] KlaimTCP VerifikasiUsia GAGAL (sesi tidak ready)")
        }

        AppLog.add("[VGK] KlaimTCP selesai: $sent/3 paket terkirim (seq0=${"%04x".format(seq0)})")
        Log.i(TAG, "injectKlaimAll: $sent/3 sent seq0=0x${"%04x".format(seq0)}")
        return sent
    }

    // ─── BBC Entity Gift via TCP ──────────────────────────────────────────

    fun injectBbcEntityGift(receiverIdStr: String, itemType: Int, qty: Int): Boolean {
        val svc = guardService() ?: return false

        val bbcSession = svc.findSessionByServerSubnet(0x9E8CAA00.toInt(), 24)
        if (bbcSession == null) {
            AppLog.add("[BBC] Session BBC tidak ditemukan — pastikan buka menu BBC dulu agar MLBB connect ke server BBC")
            return false
        }

        val senderUid = InjectionEngine.capturedBbcSenderUid.get()
        if (senderUid < 0) {
            AppLog.add("[BBC] Sender UID belum ter-capture — kirim BBC entity gift manual 1× dulu via UI MLBB")
            return false
        }

        val receiverUid = receiverIdStr.toLongOrNull()
        if (receiverUid == null || receiverUid <= 0) {
            AppLog.add("[BBC] Invalid receiver ID: '$receiverIdStr'")
            return false
        }

        AppLog.add("[BBC] Inject entity gift → receiver=$receiverIdStr type=$itemType qty=$qty sender=$senderUid")

        Thread {
            InjectionEngine.clearBbcGiftState()

            val setupPkt = InjectionEngine.craftBbcSetup(receiverUid, itemType, qty)
            if (!bbcSession.injectRaw(setupPkt)) {
                AppLog.add("[BBC] GAGAL: inject 7000bbea")
                return@Thread
            }
            AppLog.add("[BBC] 7000bbea dikirim — menunggu 7000bcea ACK...")

            var waited = 0
            while (waited < 5000 && !InjectionEngine.bbcGiftRefReceived.get()) {
                Thread.sleep(100); waited += 100
            }
            if (!InjectionEngine.bbcGiftRefReceived.get()) {
                AppLog.add("[BBC] TIMEOUT: 7000bcea tidak diterima dalam 5s")
                return@Thread
            }

            val giftRef = InjectionEngine.bbcGiftRef.get()
            AppLog.add("[BBC] 7000bcea gift_ref=$giftRef — kirim 7000b3ea confirm...")

            val confirmPkt = InjectionEngine.craftBbcConfirm(senderUid, receiverUid, giftRef, itemType, qty)
            if (!bbcSession.injectRaw(confirmPkt)) {
                AppLog.add("[BBC] GAGAL: inject 7000b3ea")
                return@Thread
            }
            AppLog.add("[BBC] 7000b3ea dikirim — menunggu 7000b4ea result...")

            waited = 0
            while (waited < 10000 && !InjectionEngine.bbcGiftResultReceived.get()) {
                Thread.sleep(200); waited += 200
            }
            if (InjectionEngine.bbcGiftResultReceived.get()) {
                AppLog.add("[BBC] BBC entity gift SUCCESS!")
            } else {
                AppLog.add("[BBC] TIMEOUT: 7000b4ea tidak diterima dalam 10s")
            }
        }.also { it.isDaemon = true }.start()

        return true
    }

    // ─── Internal ─────────────────────────────────────────────────────────

    private fun guardService(): MlbbVpnService? {
        val svc = MlbbVpnService.instance
        if (svc == null || !svc.isRunning()) {
            Log.w(TAG, "inject called but VPN not running")
            AppLog.add("[INJ] GAGAL: VPN belum aktif — tekan Mulai dulu")
            return null
        }
        return svc
    }
}
