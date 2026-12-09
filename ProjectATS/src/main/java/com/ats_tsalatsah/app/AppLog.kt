package com.ats_tsalatsah.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Simple timestamped in-memory log buffer.
 * Ported dari ui-klaim-kirim, tanpa file session (pakai log session RunnerService).
 */
object AppLog {
    private val buf = ArrayList<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun add(m: String) {
        val line = fmt.format(Date()) + " " + m
        buf.add(line)
        while (buf.size > 8000) buf.removeAt(0)
    }

    @Synchronized
    fun text(): String = if (buf.isEmpty()) "Belum ada log." else buf.joinToString("\n")

    @Synchronized
    fun clear() = buf.clear()
}
