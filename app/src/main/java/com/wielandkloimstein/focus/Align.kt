package com.wielandkloimstein.focus

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Build 73: Versatz zwischen zwei Sucherbildern gleichen Bildwinkels (letztes Bild des logischen Suchers, erstes Bild
 * des 2×-Ausschnitts). Gleiche Methode wie der Selbsttest (SelfTest.match), aber ohne Maßstabssuche.
 * 💡 Annahme (bei Problemen zuerst prüfen): Der Sprung beim Wechsel in den 2×-Ausschnitt ist ein reiner Versatz
 * (die Kamera verschiebt ihren logischen Sucher selbst; der 2×-Ausschnitt ist mittig), kein Maßstab.
 */
object Align {
    private const val GW = 72
    private const val GH = 96
    private const val SHIFT = 12

    fun gray(b: Bitmap): FloatArray {
        val s = Bitmap.createScaledBitmap(b, GW, GH, true)
        val px = IntArray(GW * GH)
        s.getPixels(px, 0, GW, 0, 0, GW, GH)
        if (s !== b) s.recycle()
        return FloatArray(px.size) { val c = px[it]; (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10f }
    }

    /** Ergebnis: [Versatz x %, Versatz y %, Verlässlichkeit 0..1]; neues Bild b(x) ≈ altes Bild a(x + d). */
    fun shift(a: FloatArray, b: FloatArray): FloatArray {
        val an = normalize(a) ?: return floatArrayOf(0f, 0f, 0f)
        val bn = normalize(b) ?: return floatArrayOf(0f, 0f, 0f)
        val costs = ArrayList<Float>()
        var best = Float.MAX_VALUE
        var bdx = 0; var bdy = 0
        for (dy in -SHIFT..SHIFT) for (dx in -SHIFT..SHIFT) {
            var sum = 0f
            var n = 0
            var y = 16
            while (y < GH - 16) {
                var x = 14
                while (x < GW - 14) {
                    val ax = x + dx
                    val ay = y + dy
                    if (ax in 0 until GW && ay in 0 until GH) { sum += abs(bn[y * GW + x] - an[ay * GW + ax]); n++ }
                    x += 2
                }
                y += 2
            }
            if (n < 150) continue
            val c = sum / n
            costs += c
            if (c < best) { best = c; bdx = dx; bdy = dy }
        }
        costs.sort()
        val median = costs.getOrNull(costs.size / 2) ?: best
        val conf = if (median > 0f) ((median - best) / median).coerceIn(0f, 1f) else 0f
        return floatArrayOf(bdx * 100f / GW, bdy * 100f / GH, conf)
    }

    private fun normalize(v: FloatArray): FloatArray? {
        val m = v.average().toFloat()
        var q = 0f
        for (x in v) q += (x - m) * (x - m)
        val sd = sqrt(q / v.size)
        if (sd < 4f) return null
        return FloatArray(v.size) { (v[it] - m) / sd }
    }
}
