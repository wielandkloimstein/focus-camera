package com.wielandkloimstein.focus

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 1.0.11 (✅ 2026-12-19 11:48): Ausrichtung je Foto. Das Sucherbild vom Moment des Auslösens wird im ganzen Linsenbild
 * gesucht (Grobsuche um die Erwartung, dann Feinmessung wie im Präzisions-Ausschnitt-Test), und genau dieser Ausschnitt wird
 * zugeschnitten. Ersetzt die Transformation, mit der die Kamera den Sucher beim Linsenübergang verschiebt und die eine App
 * nicht auslesen kann. Bei zu wenig Struktur oder unsicherem Ergebnis gilt die Erwartung (Korrekturtabelle bzw. 2×-Ausrichtung).
 */
object FrameAlign {

    /** Ausschnitt im JPEG (Pixel wie gespeichert): Faktor k und Mitte (Bruchteile) */
    class Result(val k: Float, val cx: Float, val cy: Float, val note: String)

    private const val FW = 360
    private const val FH = 480
    private const val GW = 90
    private const val GH = 120
    private const val MARGIN = 1.25f
    const val MIN_CONF = 0.35f
    const val MAX_K_DEV = 0.12f
    const val MAX_CENTER_DEV = 0.06f

    /**
     * jpeg: das ganze Linsenbild; view: sichtbarer Sucherausschnitt (hochkant); expK/expCx/expCy: erwarteter Ausschnitt im JPEG.
     * Gibt immer ein Ergebnis zurück: gemessen oder die Erwartung mit Grund im Vermerk.
     */
    fun locate(jpeg: ByteArray, view: Bitmap, expK: Float, expCx: Float, expCy: Float): Result {
        fun fallback(why: String) = Result(expK, expCx, expCy, " | align fallback ($why)")
        return try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return fallback("decode")
            try { run(full, view, expK, expCx, expCy) ?: fallback("unsure") } finally { full.recycle() }
        } catch (e: Throwable) {
            fallback(e.javaClass.simpleName)
        }
    }

    private class Cand(val rot: Int, val p0: Float, val q0: Float, val rw: Float, val region: Bitmap, val coarse: FloatArray)

    private fun run(full: Bitmap, view: Bitmap, expK: Float, expCx: Float, expCy: Float): Result? {
        val w = full.width; val h = full.height
        val vCoarse = gray(view, GW, GH, false) ?: return null
        val rots = if ((w > h) != (view.width > view.height)) intArrayOf(90, 270) else intArrayOf(0, 180)
        val k0 = expK.coerceAtLeast(1f)
        val rw = (MARGIN / k0).coerceAtMost(1f)           // Suchbereich (Anteil des Bildes, beide Richtungen gleich)
        var best: Cand? = null
        for (rot in rots) {
            // erwartete Mitte im gedrehten (hochkant) Bild
            val (pc, qc) = toRot(rot, expCx, expCy)
            val p0 = (pc - rw / 2f).coerceIn(0f, 1f - rw)
            val q0 = (qc - rw / 2f).coerceIn(0f, 1f - rw)
            // Bereich im ungedrehten Bild ausschneiden und drehen
            val (u0, v0, u1, v1) = rectFromRot(rot, p0, q0, rw)
            val left = (u0 * w).toInt().coerceIn(0, w - 2)
            val top = (v0 * h).toInt().coerceIn(0, h - 2)
            val cw = ((u1 - u0) * w).toInt().coerceIn(2, w - left)
            val ch = ((v1 - v0) * h).toInt().coerceIn(2, h - top)
            val region = Bitmap.createBitmap(full, left, top, cw, ch, Matrix().apply { postRotate(rot.toFloat()) }, true)
            val rg = gray(region, GW, GH, false)
            if (rg == null) { region.recycle(); continue }
            // erwartete Vergrößerung des Suchers gegenüber dem Suchbereich
            val s0 = rw * k0
            val cExp = coarse(rg, vCoarse, s0, (pc - p0 - rw / 2f) / rw, (qc - q0 - rw / 2f) / rw)
            if (best == null || cExp[3] > best.coarse[3]) { best?.region?.recycle(); best = Cand(rot, p0, q0, rw, region, cExp) } else region.recycle()
        }
        val b = best ?: return null
        try {
            if (b.coarse[3] < MIN_CONF) return null
            val pImg = gray(b.region, FW, FH, true)?.let { Img(FW, FH, it) } ?: return null
            val vImg = gray(view, FW, FH, true)?.let { Img(FW, FH, it) } ?: return null
            val s = b.coarse[0].toDouble()
            val init = doubleArrayOf(1.0 / s, 1.0 / s, b.coarse[1] / 100.0 * FW, b.coarse[2] / 100.0 * FH, 1.0, 0.0)
            val all = booleanArrayOf(true, true, true, true, true, true)
            var g = fit(pImg, vImg, init, all, 4) ?: return null
            g = fit(pImg, vImg, g, all, 2) ?: return null
            if (abs(g[0] / g[1] - 1.0) > 0.03) return null      // Sucher und Foto müssen gleich gestreckt sein
            val a = ((g[0] + g[1]) / 2.0).toFloat()               // Anteil des Suchbereichs, den der Sucher zeigt
            val pc = b.p0 + ((FW / 2.0 + g[2]) / FW).toFloat() * b.rw
            val qc = b.q0 + ((FH / 2.0 + g[3]) / FH).toFloat() * b.rw
            val k = (1f / (a * b.rw)).coerceAtLeast(1f)
            val (cx, cy) = fromRot(b.rot, pc, qc)
            if (abs(k / k0 - 1f) > MAX_K_DEV || abs(cx - expCx) > MAX_CENTER_DEV || abs(cy - expCy) > MAX_CENTER_DEV) return null
            val half = 0.5f / k
            return Result(k, cx.coerceIn(half, 1f - half), cy.coerceIn(half, 1f - half),
                String.format(Locale.US, " | align img k %.4f (exp %.4f) c %.4f/%.4f (exp %.4f/%.4f) conf %.2f", k, expK, cx, cy, expCx, expCy, b.coarse[3]))
        } finally {
            b.region.recycle()
        }
    }

    // Drehung (im Uhrzeigersinn) normierter Koordinaten: ungedreht (u, v) → gedreht (p, q)
    private fun toRot(rot: Int, u: Float, v: Float): Pair<Float, Float> = when (rot) {
        90 -> (1f - v) to u
        270 -> v to (1f - u)
        180 -> (1f - u) to (1f - v)
        else -> u to v
    }

    private fun fromRot(rot: Int, p: Float, q: Float): Pair<Float, Float> = when (rot) {
        90 -> q to (1f - p)
        270 -> (1f - q) to p
        180 -> (1f - p) to (1f - q)
        else -> p to q
    }

    /** Quadrat-Bereich (p0, q0, Größe rw) im gedrehten Bild → Rechteck (u0, v0, u1, v1) im ungedrehten */
    private fun rectFromRot(rot: Int, p0: Float, q0: Float, rw: Float): FloatArray {
        val (ua, va) = fromRot(rot, p0, q0)
        val (ub, vb) = fromRot(rot, p0 + rw, q0 + rw)
        return floatArrayOf(minOf(ua, ub), minOf(va, vb), maxOf(ua, ub), maxOf(va, vb))
    }

    private operator fun FloatArray.component4() = this[3]

    // ---------- Bildvergleich (wie FrameTest) ----------

    private class Img(val w: Int, val h: Int, val v: FloatArray) {
        val gx = FloatArray(w * h)
        val gy = FloatArray(w * h)
        init {
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                gx[i] = (v[i + 1] - v[i - 1]) * 0.5f
                gy[i] = (v[i + w] - v[i - w]) * 0.5f
            }
        }
    }

    private fun bilinear(a: FloatArray, w: Int, x: Double, y: Double): Float {
        val x0 = x.toInt(); val y0 = y.toInt()
        val fx = (x - x0).toFloat(); val fy = (y - y0).toFloat()
        val i = y0 * w + x0
        val top = a[i] + (a[i + 1] - a[i]) * fx
        val bot = a[i + w] + (a[i + w + 1] - a[i + w]) * fx
        return top + (bot - top) * fy
    }

    private fun gray(b: Bitmap, w: Int, h: Int, blur: Boolean): FloatArray? {
        val s = Bitmap.createScaledBitmap(b, w, h, true)
        val px = IntArray(w * h)
        s.getPixels(px, 0, w, 0, 0, w, h)
        if (s !== b) s.recycle()
        var g = FloatArray(px.size) { val c = px[it]; (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10f }
        if (blur) { g = box(g, w, h); g = box(g, w, h) }
        val m = g.average().toFloat()
        var q = 0f
        for (x in g) q += (x - m) * (x - m)
        val sd = sqrt(q / g.size)
        if (sd < 3f) return null
        return FloatArray(g.size) { (g[it] - m) / sd }
    }

    private fun box(a: FloatArray, w: Int, h: Int): FloatArray {
        val o = a.copyOf()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            o[i] = (a[i - w - 1] + a[i - w] + a[i - w + 1] + a[i - 1] + a[i] + a[i + 1] + a[i + w - 1] + a[i + w] + a[i + w + 1]) / 9f
        }
        return o
    }

    /** Grobsuche um die Erwartung: Vergrößerung s0 · e^(±12 %), Mitte ex/ey (Anteil des Bereichs) ± 15 %. [s, dx %, dy %, Verlässlichkeit] */
    private fun coarse(a: FloatArray, b: FloatArray, s0: Float, ex: Float, ey: Float): FloatArray {
        val cx = GW / 2f
        val cy = GH / 2f
        val ox = (ex * GW).toInt(); val oy = (ey * GH).toInt()
        val costs = ArrayList<Float>()
        var best = Float.MAX_VALUE
        var bs = s0; var bdx = ox; var bdy = oy
        for (k in -12..12) {
            val s = s0 * exp(k * 0.01f)
            for (dy in oy - 15..oy + 15) for (dx in ox - 12..ox + 12) {
                var sum = 0f
                var n = 0
                var y = 6
                while (y < GH - 6) {
                    val ay = (cy + (y - cy) / s + dy).toInt()
                    if (ay in 0 until GH) {
                        var x = 4
                        while (x < GW - 4) {
                            val ax = (cx + (x - cx) / s + dx).toInt()
                            if (ax in 0 until GW) { sum += abs(b[y * GW + x] - a[ay * GW + ax]); n++ }
                            x += 2
                        }
                    }
                    y += 2
                }
                if (n < 300) continue
                val c = sum / n
                costs += c
                if (c < best) { best = c; bs = s; bdx = dx; bdy = dy }
            }
        }
        costs.sort()
        val median = costs.getOrNull(costs.size / 2) ?: best
        val conf = if (median > 0f) ((median - best) / median).coerceIn(0f, 1f) else 0f
        return floatArrayOf(bs, bdx * 100f / GW, bdy * 100f / GH, conf)
    }

    /** Gauss-Newton wie FrameTest: Sucher v(x) ≈ gain · Bereich p(c + a·(x − c) + t) + offset; [ax, ay, tx, ty, gain, offset] */
    private fun fit(p: Img, v: Img, start: DoubleArray, free: BooleanArray, step: Int): DoubleArray? {
        val q = start.copyOf()
        val idxs = (0 until 6).filter { free[it] }
        val n = idxs.size
        val cx = FW / 2.0; val cy = FH / 2.0
        val j = DoubleArray(6)
        for (iter in 0 until 25) {
            val hm = Array(n) { DoubleArray(n) }
            val bv = DoubleArray(n)
            var cnt = 0
            var y = 2
            while (y < FH - 2) {
                var x = 2
                while (x < FW - 2) {
                    val xp = q[0] * (x - cx) + cx + q[2]
                    val yp = q[1] * (y - cy) + cy + q[3]
                    if (xp >= 1.0 && yp >= 1.0 && xp < FW - 2.0 && yp < FH - 2.0) {
                        val pv = bilinear(p.v, FW, xp, yp).toDouble()
                        val px = bilinear(p.gx, FW, xp, yp).toDouble()
                        val py = bilinear(p.gy, FW, xp, yp).toDouble()
                        val r = q[4] * pv + q[5] - v.v[y * FW + x]
                        j[0] = q[4] * px * (x - cx); j[1] = q[4] * py * (y - cy)
                        j[2] = q[4] * px; j[3] = q[4] * py; j[4] = pv; j[5] = 1.0
                        for (aa in 0 until n) {
                            val ja = j[idxs[aa]]
                            bv[aa] += ja * r
                            for (c in aa until n) hm[aa][c] += ja * j[idxs[c]]
                        }
                        cnt++
                    }
                    x += step
                }
                y += step
            }
            if (cnt < 400) return null
            for (aa in 0 until n) for (c in 0 until aa) hm[aa][c] = hm[c][aa]
            val d = solve(hm, bv) ?: return null
            var change = 0.0
            for (aa in 0 until n) { q[idxs[aa]] -= d[aa]; change = max(change, abs(d[aa])) }
            if (abs(q[0] - start[0]) > 0.3 * start[0] || abs(q[1] - start[1]) > 0.3 * start[1]) return null
            if (change < 1e-4) break
        }
        return q
    }

    private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val m = Array(n) { i -> DoubleArray(n + 1) { k -> if (k < n) a[i][k] else b[i] } }
        for (c in 0 until n) {
            var piv = c
            for (r in c + 1 until n) if (abs(m[r][c]) > abs(m[piv][c])) piv = r
            if (abs(m[piv][c]) < 1e-12) return null
            val t = m[c]; m[c] = m[piv]; m[piv] = t
            for (r in 0 until n) if (r != c) {
                val f = m[r][c] / m[c][c]
                for (k in c..n) m[r][k] -= f * m[c][k]
            }
        }
        return DoubleArray(n) { m[it][n] / m[it][it] }
    }
}
