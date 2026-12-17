package com.wielandkloimstein.focus

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Eigene Schärfemessung an der AF-Stelle (✅ Go 2026-12-07 22:28, Messbuild 36).
 * Grund: Der AF-Zustand des Geräts ist kein Schärfemesser („habe zuletzt fertig gesucht“), er bleibt
 * „scharf“, bis das Pixel selbst neu sucht. Hier wird der Kantenkontrast im Sucherbild gemessen und mit dem
 * besten Wert verglichen, der an dieser Stelle erreicht wurde. Ohne Android-Abhängigkeit, mit Tests.
 */
class SharpnessMeter {
    companion object {
        const val UNKNOWN = 0   // zu wenig Struktur: niemand kann hier Schärfe messen
        const val SHARP = 1
        const val UNSHARP = 2
        /** Mindest-Streuung der Helligkeit (0–255), darunter „keine Struktur“ 💡 */
        const val STRUCT_MIN = 6f
        /** Anteil des besten Werts, ab dem „scharf“ gilt 💡 */
        const val SHARP_REL = 0.75f
        /** Ohne Tipp: bester Wert verfällt langsam, damit er sich neuen Motiven anpasst 💡 (nach Tipp kein Verfall) */
        const val PEAK_DECAY = 0.995f
        /** Helligkeitssprung im Messfeld, der als neues Motiv gilt (Anteil) 💡 */
        const val SCENE_JUMP = 0.25f
        /** Kante: Helligkeitsänderung über 2 Pixel mindestens so groß (0–255) 💡 Build 41: 12 statt 24 (Fingernagel),
         *  bei Bildrauschen automatisch höher (4 × geschätztes Rauschen) */
        const val EDGE_MIN = 12f
        /** Helligkeitsumfang quer zur Kante mindestens (0–255), sonst gilt es als Rauschen 💡 (≥ 6 × Rauschen) */
        const val RANGE_MIN = 14
        /** Build 40: Steilheit = Gradient / Helligkeitsumfang ±4 Pixel quer zur Kante. 1 = Sprung in 1–2 Pixeln,
         *  0,25 = über 8 Pixel verwaschen. Ab diesem Wert gilt eine Kante als scharf 💡 */
        const val STEEP_MIN = 0.5f
        /** Mindestanzahl steiler Kantenpixel: ein Viertel der Feldbreite, mindestens 8 💡 */
        const val STEEP_COUNT_DIV = 4
        private const val REACH = 4
    }

    var score = 0f; private set      // Kantenkontrast, helligkeitsbereinigt
    var peak = 0f; private set       // bester Wert an dieser Stelle
    var structure = 0f; private set  // Streuung der Helligkeit
    var steepCount = 0; private set  // Anzahl steiler (scharfer) Kantenpixel
    var edgeCount = 0; private set   // Anzahl Kantenpixel überhaupt
    var state = UNKNOWN; private set
    /** true nach Tipp-Fokus: Bestwert verfällt nicht (Schwenk nach AF-Lock → unscharf) */
    var anchored = false; private set
    private var lastMean = -1f

    /** Build 64 (Violett v2): Fenster der Steilheit und Reichweite; Voreinstellung = Verhalten bis Build 63 */
    var steepMin = STEEP_MIN; private set
    var steepMax = Float.MAX_VALUE; private set
    var reach = REACH; private set

    /** Fenster setzen (Rules.sharpWindow) oder mit legacy() zurück auf das alte Verhalten */
    fun window(min: Float, max: Float, reach: Int) { steepMin = min; steepMax = max; this.reach = reach }
    fun legacy() { steepMin = STEEP_MIN; steepMax = Float.MAX_VALUE; reach = REACH }
    private fun isSteep(s: Float) = s >= steepMin && s <= steepMax

    /**
     * Review (M2): update() und edgeMask() bekommen dasselbe Messfeld. Rauschen und „steile Kante“ je Pixel werden in update()
     * einmal gerechnet und in edgeMask() wiederverwendet (gleiches Feld, gleiches Fenster → gleiches Ergebnis wie vorher).
     */
    private var cacheLum: IntArray? = null
    private var cacheNoise = 0f
    private var cacheSteep: BooleanArray? = null
    private var cacheWindow = Triple(0f, 0f, 0)
    private fun cacheValid(lum: IntArray) = lum === cacheLum && cacheWindow == Triple(steepMin, steepMax, reach)

    /** Neue Stelle oder neue Linse: bester Wert gilt nicht mehr. anchored = nach Tipp-Fokus. */
    fun reset(anchored: Boolean = false) { peak = 0f; lastMean = -1f; state = UNKNOWN; this.anchored = anchored }

    val relative: Float get() = if (peak > 0f) score / peak else 0f

    /** Steilheit einer Kante an Pixel i: Gradient über 2 Pixel / Helligkeitsumfang ±REACH quer zur Kante. */
    private fun steepness(lum: IntArray, side: Int, x: Int, y: Int, gx: Int, gy: Int, rangeMin: Int): Float {
        val horizontal = abs(gx) >= abs(gy)
        var lo = 255; var hi = 0
        for (d in -reach..reach) {
            val xx = if (horizontal) (x + d).coerceIn(0, side - 1) else x
            val yy = if (horizontal) y else (y + d).coerceIn(0, side - 1)
            val v = lum[yy * side + xx]
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        val range = hi - lo
        if (range <= 0 || range < rangeMin) return 0f
        return maxOf(abs(gx), abs(gy)).toFloat() / range
    }

    /** Rauschen des Sucherbilds im Feld: Median der Nachbar-Differenzen (in glatten Flächen ≈ Rauschen). */
    private fun noise(lum: IntArray, side: Int): Float {
        val hist = IntArray(256)
        var n = 0
        for (y in 0 until side) for (x in 0 until side - 1) {
            val i = y * side + x
            hist[abs(lum[i + 1] - lum[i]).coerceAtMost(255)]++; n++
        }
        var acc = 0
        for (v in 0..255) { acc += hist[v]; if (acc * 2 >= n) return v.toFloat() }
        return 0f
    }

    private fun edgeMin(nz: Float) = maxOf(EDGE_MIN, 4f * nz)
    private fun rangeMin(nz: Float) = maxOf(RANGE_MIN, (6f * nz).toInt())

    /**
     * Violettes Rauschen (4.1): Raster cells × cells, true wo eine steile (scharfe) Kante liegt.
     * Kante = Gradient ≥ 35 % des stärksten im Feld und ≥ EDGE_MIN, und steil (≥ STEEP_MIN) 💡.
     */
    fun edgeMask(lum: IntArray, side: Int, cells: Int, fillNeighbors: Boolean = true, thin: Boolean = false): BooleanArray {
        // Build 41: kein Bezug mehr auf die stärkste Kante im Feld – sonst überstrahlt der Fingerrand den Nagel.
        // Maßstab ist allein die Steilheit (kontrastunabhängig); Rauschen hebt die Schwellen.
        val cached = cacheValid(lum)
        val nz = if (cached) cacheNoise else noise(lum, side)
        val eMin = edgeMin(nz)
        val rMin = rangeMin(nz)
        val steepAt = if (cached) cacheSteep else null
        val m = BooleanArray(cells * cells)
        if (thin) return thinMask(lum, side, cells, eMin, rMin, steepAt)
        for (y in 1 until side - 1) for (x in 1 until side - 1) {
            val i = y * side + x
            val gx = lum[i + 1] - lum[i - 1]
            val gy = lum[i + side] - lum[i - side]
            if (maxOf(abs(gx), abs(gy)) < eMin) continue
            val steep = steepAt?.get(i) ?: isSteep(steepness(lum, side, x, y, gx, gy, rMin))
            if (steep) m[(y * cells / side) * cells + (x * cells / side)] = true
        }
        // etwas kräftiger: jede Kantenzelle färbt ihre Nachbarn mit (✅ 07:25 „zu schüchtern“)
        if (!fillNeighbors) return m
        val out = m.copyOf()
        for (j in 0 until cells) for (i in 0 until cells) if (m[j * cells + i]) {
            if (i > 0) out[j * cells + i - 1] = true
            if (i < cells - 1) out[j * cells + i + 1] = true
            if (j > 0) out[(j - 1) * cells + i] = true
            if (j < cells - 1) out[(j + 1) * cells + i] = true
        }
        return out
    }

    /**
     * Build 66 (Violett v2, dünn): nur der stärkste Pixel quer zur Kante zählt (Non-Maximum-Suppression wie bei Canny),
     * eine Zelle braucht mindestens 2 solcher Pixel und einen Nachbarn in der Umgebung; lose Punkte in der Fläche entfallen.
     */
    private fun thinMask(lum: IntArray, side: Int, cells: Int, eMin: Float, rMin: Int, steepAt: BooleanArray?): BooleanArray {
        val mag = IntArray(side * side)
        for (y in 1 until side - 1) for (x in 1 until side - 1) {
            val i = y * side + x
            mag[i] = abs(lum[i + 1] - lum[i - 1]) + abs(lum[i + side] - lum[i - side])
        }
        val cnt = IntArray(cells * cells)
        for (y in 2 until side - 2) for (x in 2 until side - 2) {
            val i = y * side + x
            val gx = lum[i + 1] - lum[i - 1]
            val gy = lum[i + side] - lum[i - side]
            if (maxOf(abs(gx), abs(gy)) < eMin) continue
            val horiz = abs(gx) >= abs(gy)
            val a = if (horiz) mag[i - 1] else mag[i - side]
            val b = if (horiz) mag[i + 1] else mag[i + side]
            if (mag[i] < a || mag[i] <= b) continue
            val steep = steepAt?.get(i) ?: isSteep(steepness(lum, side, x, y, gx, gy, rMin))
            if (steep) cnt[(y * cells / side) * cells + (x * cells / side)]++
        }
        val on = BooleanArray(cells * cells) { cnt[it] >= 2 }
        val out = BooleanArray(cells * cells)
        for (j in 0 until cells) for (i in 0 until cells) if (on[j * cells + i]) {
            var nb = false
            for (dj in -1..1) for (di in -1..1) {
                if (di == 0 && dj == 0) continue
                val ii = i + di; val jj = j + dj
                if (ii in 0 until cells && jj in 0 until cells && on[jj * cells + ii]) nb = true
            }
            if (nb) out[j * cells + i] = true
        }
        return out
    }

    /** lum: Helligkeit 0–255 eines quadratischen Messfelds der Seite side. Ergebnis: neuer Zustand. */
    fun update(lum: IntArray, side: Int): Int {
        val n = side * side
        if (side < 5 || lum.size < n) { state = UNKNOWN; return state }
        var sum = 0.0
        var sum2 = 0.0
        for (i in 0 until n) { val v = lum[i].toDouble(); sum += v; sum2 += v * v }
        val mean = (sum / n).toFloat()
        structure = sqrt(maxOf(0.0, sum2 / n - (sum / n) * (sum / n))).toFloat()
        var g = 0.0
        var steep = 0
        var edges = 0
        val nz = noise(lum, side)
        val eMin = edgeMin(nz)
        val rMin = rangeMin(nz)
        val steepAt = BooleanArray(n)
        for (y in 1 until side - 1) for (x in 1 until side - 1) {
            val i = y * side + x
            val gx = lum[i + 1] - lum[i - 1]
            val gy = lum[i + side] - lum[i - side]
            g += (gx * gx + gy * gy).toDouble()
            if (maxOf(abs(gx), abs(gy)) >= eMin) {
                edges++
                if (isSteep(steepness(lum, side, x, y, gx, gy, rMin))) { steep++; steepAt[i] = true }
            }
        }
        cacheLum = lum; cacheNoise = nz; cacheSteep = steepAt; cacheWindow = Triple(steepMin, steepMax, reach)
        steepCount = steep
        edgeCount = edges
        score = (sqrt(g / ((side - 2) * (side - 2))) / (mean + 10.0) * 100.0).toFloat()
        if (lastMean >= 0f && abs(mean - lastMean) > SCENE_JUMP * lastMean + 8f) peak = 0f
        lastMean = mean
        peak = maxOf(if (anchored) peak else peak * PEAK_DECAY, score)
        val steepOk = steep >= maxOf(8, side / STEEP_COUNT_DIV)
        state = when {
            structure < STRUCT_MIN -> UNKNOWN
            steepOk && score >= SHARP_REL * peak -> SHARP
            else -> UNSHARP
        }
        return state
    }
}
