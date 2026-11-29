package com.kriptoalarm.app

import android.content.Context

object Config {
    private fun p(c: Context) = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    fun minutes(c: Context): Double = p(c).getString("min", null)?.toDoubleOrNull() ?: 5.0
    fun pct(c: Context): Double = p(c).getString("pct", null)?.toDoubleOrNull() ?: 3.0
    fun midas(c: Context): String =
        p(c).getString("midas", null)?.takeIf { it.isNotBlank() } ?: Defaults.MIDAS

    fun save(c: Context, minutes: Double, pct: Double, midas: String) {
        val e = p(c).edit()
        if (minutes.isFinite() && minutes >= 1.0 && minutes <= 60.0) e.putString("min", minutes.toString())
        if (pct.isFinite() && pct > 0.0) e.putString("pct", pct.toString())
        if (midas.isNotBlank()) e.putString("midas", midas)
        e.apply()
    }

    fun dexLines(c: Context): List<String> =
        (p(c).getString("dex", "") ?: "").split("\n").filter { it.isNotBlank() }

    fun saveDex(c: Context, s: String) {
        p(c).edit().putString("dex", s).apply()
    }

    fun running(c: Context): Boolean = p(c).getBoolean("running", true)
    fun setRunning(c: Context, v: Boolean) {
        p(c).edit().putBoolean("running", v).apply()
    }

    fun seeded(c: Context): Boolean = p(c).getBoolean("seeded", false)
    fun setSeeded(c: Context) {
        p(c).edit().putBoolean("seeded", true).apply()
    }

    @Synchronized
    fun logAlert(c: Context, line: String) {
        val old = (p(c).getString("alerts", "") ?: "").split("\n").filter { it.isNotBlank() }
        val all = (listOf(line) + old).take(60)
        p(c).edit().putString("alerts", all.joinToString("\n")).apply()
    }

    fun alerts(c: Context): String = p(c).getString("alerts", "") ?: ""
}
