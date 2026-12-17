package com.wielandkloimstein.focus

import android.content.Context

/** Dauerhafte Einstellungen (Spezifikation 4.11). */
object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("focus", Context.MODE_PRIVATE)

    /** Auslösegeräusch (4.5, ✅ 19:28 nur Aus/An), Vorgabe aus */
    fun shutterSound(c: Context) = p(c).getInt("shutterSound", 0) > 0
    fun setShutterSound(c: Context, v: Boolean) = p(c).edit().putInt("shutterSound", if (v) 1 else 0).apply()

    /** ✅ 17:56 Einstellung „EIS bei 110 mm“ (sonst überall aus), Vorgabe aus */
    fun teleEis(c: Context) = p(c).getBoolean("teleEis", false)
    fun setTeleEis(c: Context, v: Boolean) = p(c).edit().putBoolean("teleEis", v).apply()

    // ---- Entwicklungstests (zugeklappt in den Einstellungen) ----

    /** Diagnose-Zeile über dem Sucherbild */
    fun diagnose(c: Context) = p(c).getBoolean("diagnose", false)
    fun setDiagnose(c: Context, v: Boolean) = p(c).edit().putBoolean("diagnose", v).apply()

    /** Selbsttest Linsenwechsel beim nächsten Kamerastart ausführen (5.2) */
    fun selfTestPending(c: Context) = p(c).getBoolean("selfTestPending", false)
    fun setSelfTestPending(c: Context, v: Boolean) = p(c).edit().putBoolean("selfTestPending", v).apply()


    /** Build 54: Messfahrt Nahbereich beim nächsten Kamerastart: 0 aus, 1 normales Licht, 2 wenig Licht */
    fun nearTestPending(c: Context) = p(c).getInt("nearTestPending", 0)
    fun setNearTestPending(c: Context, v: Int) = p(c).edit().putInt("nearTestPending", v).apply()

    /** Build 64: Nahbereich-Hinweis („Too close“ in der Meldungszeile), Vorgabe an */
    fun nearHints(c: Context) = p(c).getBoolean("nearHints", true)
    fun setNearHints(c: Context, v: Boolean) = p(c).edit().putBoolean("nearHints", v).apply()

    /** Build 64: Violett v2 (Kantenbreite in Sensorpixeln, weniger Fläche, transparenter), Vorgabe an; aus = Verhalten bis Build 63 */
    fun violetV2(c: Context) = p(c).getBoolean("violetV2", true)
    fun setVioletV2(c: Context, v: Boolean) = p(c).edit().putBoolean("violetV2", v).apply()
}
