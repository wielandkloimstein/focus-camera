package com.wielandkloimstein.focus

import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 1.0.8 (✅ 2026-12-18 12:58): Präzisions-Ausschnitt-Test. Je Zoomstufe: sichtbarer Sucherausschnitt kurz vor dem Auslösen
 * gegen das gespeicherte Foto. Grobsuche (1 % Raster), dann Feinmessung (Gauss-Newton auf 360 × 480, Maßstab x/y, Versatz,
 * Helligkeit) und je Kante eine eigene Feinmessung am Rand. Ergebnis je Kante in % sowie Bildschirm- und Foto-Pixeln:
 * + = das Foto zeigt dort mehr als der Sucher (etwas ragt herein), − = das Foto schneidet ab.
 * Die Messgenauigkeit wird je Stufe mit einem zweiten Sucherbild bestimmt. Grenze: 0,3 % je Kante.
 * Zwei Durchgänge (ca. 2 m, ca. 40 cm). Am Ende eine fertige Korrekturtabelle. Testfotos werden je Durchgang gelöscht.
 */
class FrameTest(private val host: Host) {

    class Ready(val ready: Boolean, val viewLens: String, val shownMm: Float, val stab: String, val crop: String)

    interface Host {
        fun setMm(mm: Float)
        fun ask(title: String, message: String, answer: (NearTest.Answer) -> Unit)
        fun ready(): Ready?
        /** Der sichtbare Sucherausschnitt als Bitmap (hochkant, wie am Bildschirm), möglichst volle Auflösung */
        fun viewfinder(): Bitmap?
        /** Größe des Suchers am Bildschirm in Pixeln (Breite, Höhe) */
        fun screenSize(): Pair<Int, Int>
        fun fire(): Boolean
        fun pendingSaves(): Int
        /** Foto verkleinert laden (Pixel wie gespeichert, lange Seite mind. ca. 1400 px), volle Größe und EXIF-Notiz; im Hintergrund */
        fun loadPhoto(uri: Uri): Triple<Bitmap, Pair<Int, Int>, String>?
        fun delete(names: List<String>): Int
        fun buildInfo(): String
        fun finished(report: String)
    }

    /** Kanten in % der Fotogröße: links, rechts, oben, unten (+ = Foto zeigt mehr) */
    private class Row(
        val pass: Int, val mm: Float, val ready: Ready?, val fullW: Int, val fullH: Int, val note: String,
        val conf: Float, val edges: DoubleArray?, val spread: Double, val scaleA: Double, val err: String = ""
    )

    companion object {
        val STOPS: FloatArray = run {
            val l = ArrayList<Float>()
            l += 12.4f
            for (m in 13..50) l += m.toFloat()
            for (m in 55..110 step 5) l += m.toFloat()
            for (m in 120..220 step 10) l += m.toFloat()
            l += listOf(250f, 300f, 350f, 400f)
            l.toFloatArray()
        }
        val PASSES = arrayOf("about 2 m", "about 40 cm")
        const val LIMIT_PCT = 0.3
        const val SETTLE_MS = 2500L
        const val READY_MAX_MS = 4000L
        const val FIRE_MAX_MS = 3000L
        const val SAVE_MAX_MS = 8000L
        const val PENDING_MAX_MS = 10000L
        // Grobsuche
        private const val GW = 90
        private const val GH = 120
        private const val SHIFT = 15
        private const val SCALE_STEPS = 16
        private const val SCALE_STEP = 0.01f
        // Feinmessung
        private const val FW = 360
        private const val FH = 480
    }

    private val ui = Handler(Looper.getMainLooper())
    private val rows = mutableListOf<Row>()
    private val taken = mutableListOf<String>()
    private var pass = -1
    private var idx = -1
    private var bannerText = ""
    private var note = ""
    private var deleted = 0
    private var finishedFlag = false
    private var savedUri: Uri? = null
    private var savedName = ""
    private var awaiting = false
    var running = false
        private set

    fun banner(): String = bannerText

    fun start() {
        running = true
        nextPass()
    }

    fun abort(reason: String) {
        if (!running) return
        note = "aborted: $reason"
        finish()
    }

    fun onSaved(uri: Uri, name: String) {
        if (!running || !awaiting) return
        savedUri = uri
        savedName = name
    }

    private fun waitUntil(maxMs: Long, cond: () -> Boolean, then: (Boolean) -> Unit) {
        val start = SystemClock.uptimeMillis()
        val r = object : Runnable {
            override fun run() {
                if (!running) return
                if (cond()) { then(true); return }
                if (SystemClock.uptimeMillis() - start >= maxMs) { then(false); return }
                ui.postDelayed(this, 100L)
            }
        }
        r.run()
    }

    private fun nextPass() {
        if (!running) return
        pass++
        if (pass >= PASSES.size) { finish(); return }
        bannerText = "FRAMING TEST · waiting for you · pass ${pass + 1}"
        val minutes = (STOPS.size * 5.5f / 60f).toInt() + 1
        host.ask(
            "Framing test · pass ${pass + 1} of ${PASSES.size}: ${PASSES[pass]}",
            "Rest the phone upright (portrait) so it can't move. Point it at a scene with lots of detail, ${PASSES[pass]} away " +
                "(the whole picture should be about that distance, e.g. a shelf, a wall with a pattern, a newspaper). " +
                "Tap Ready and don't touch it for about $minutes min. The app zooms by itself, takes ${STOPS.size} test photos and deletes them afterwards."
        ) { a ->
            if (!running) return@ask
            when (a) {
                NearTest.Answer.READY -> countdown(3)
                NearTest.Answer.SKIP -> nextPass()
                NearTest.Answer.STOP -> { note = "stopped by user"; finish() }
            }
        }
    }

    private fun countdown(n: Int) {
        if (!running) return
        if (n == 0) { idx = -1; host.setMm(STOPS[0]); ui.postDelayed({ next() }, 1500L); return }
        bannerText = "FRAMING TEST · pass ${pass + 1} · hold still · starts in $n"
        ui.postDelayed({ countdown(n - 1) }, 1000L)
    }

    private fun next() {
        if (!running) return
        idx++
        if (idx >= STOPS.size) { endPass(); return }
        val mm = STOPS[idx]
        host.setMm(mm)
        bannerText = "FRAMING TEST · pass ${pass + 1} · ${mmLabel(mm)} mm · ${idx + 1}/${STOPS.size} · don't move"
        ui.postDelayed({
            if (!running) return@postDelayed
            waitUntil(READY_MAX_MS, { host.ready()?.ready ?: false }) { shoot(mm) }
        }, SETTLE_MS)
    }

    private fun endPass() {
        waitPending {
            deleted += host.delete(taken.toList())
            taken.clear()
            nextPass()
        }
    }

    private fun shoot(mm: Float) {
        val st = host.ready()
        val v1 = host.viewfinder()
        // zweites Sucherbild für die Messgenauigkeit (ca. 0,15 s später, nächstes Bild des Suchers)
        ui.postDelayed({
            if (!running) return@postDelayed
            val v2 = host.viewfinder()
            savedUri = null
            savedName = ""
            awaiting = true
            val p = pass
            waitUntil(FIRE_MAX_MS, { host.fire() }) { fired ->
                if (!fired) { awaiting = false; rows += empty(p, mm, st, "not fired"); next(); return@waitUntil }
                waitUntil(SAVE_MAX_MS, { savedUri != null }) { saved ->
                    awaiting = false
                    val uri = savedUri
                    if (!saved || uri == null) { rows += empty(p, mm, st, "not saved"); waitPending { next() }; return@waitUntil }
                    taken += savedName
                    Thread {
                        val row = try { analyse(p, mm, st, v1, v2, uri) } catch (e: Throwable) { empty(p, mm, st, "error ${e.javaClass.simpleName} ${e.message}") }
                        v1?.recycle(); v2?.recycle()
                        ui.post { rows += row; waitPending { next() } }
                    }.start()
                }
            }
        }, 150L)
    }

    private fun empty(p: Int, mm: Float, st: Ready?, why: String) = Row(p, mm, st, 0, 0, "", 0f, null, 0.0, 0.0, why)

    // ---------- Auswertung ----------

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

    private fun grayOf(b: Bitmap, w: Int, h: Int, blur: Boolean): FloatArray? {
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

    private fun analyse(p: Int, mm: Float, st: Ready?, v1b: Bitmap?, v2b: Bitmap?, uri: Uri): Row {
        val (photo, full, exif) = host.loadPhoto(uri) ?: return empty(p, mm, st, "photo not readable")
        if (v1b == null) { photo.recycle(); return empty(p, mm, st, "no viewfinder image") }
        // Sucher ist hochkant; passende Drehung des Fotos über die Grobsuche wählen
        val w = photo.width; val h = photo.height
        val rots = if (w > h) intArrayOf(90, 270) else intArrayOf(0, 180)
        val vCoarse = grayOf(v1b, GW, GH, false) ?: run { photo.recycle(); return empty(p, mm, st, "no structure in viewfinder") }
        var best: FloatArray? = null
        var bestBmp: Bitmap? = null
        for (r in rots) {
            val bmp = if (r == 0) photo else Bitmap.createBitmap(photo, 0, 0, w, h, Matrix().apply { postRotate(r.toFloat()) }, true)
            val pc = grayOf(bmp, GW, GH, false)
            val m = if (pc == null) floatArrayOf(1f, 0f, 0f, 0f) else coarse(pc, vCoarse)
            if (best == null || m[3] > best[3]) { bestBmp?.let { if (it !== photo) it.recycle() }; best = m; bestBmp = bmp } else if (bmp !== photo) bmp.recycle()
        }
        val b = best!!
        val pb = bestBmp!!
        val fullW = minOf(full.first, full.second)
        val fullH = maxOf(full.first, full.second)
        val pImg = grayOf(pb, FW, FH, true)?.let { Img(FW, FH, it) }
        if (pb !== photo) pb.recycle()
        photo.recycle()
        if (pImg == null) return Row(p, mm, st, fullW, fullH, exif, b[3], null, 0.0, 0.0, "no structure in photo")
        // Startwerte aus der Grobsuche (Koordinaten im Feinraster)
        val init = doubleArrayOf(1.0 / b[0], 1.0 / b[0], b[1] / 100.0 * FW, b[2] / 100.0 * FH, 1.0, 0.0)
        val e1 = edgesOf(pImg, v1b, init) ?: return Row(p, mm, st, fullW, fullH, exif, b[3], null, 0.0, 0.0, "fine fit failed")
        val e2 = v2b?.let { edgesOf(pImg, it, init) }
        var spread = 0.0
        if (e2 != null) for (i in 0 until 4) spread = max(spread, abs(e1.first[i] - e2.first[i]))
        return Row(p, mm, st, fullW, fullH, exif, b[3], e1.first, if (e2 == null) -1.0 else spread, e1.second)
    }

    /** Kanten (links, rechts, oben, unten, % der Fotogröße, + = Foto zeigt mehr) und mittlerer Maßstab a (Sucher deckt a des Fotos) */
    private fun edgesOf(p: Img, vb: Bitmap, init: DoubleArray): Pair<DoubleArray, Double>? {
        val vv = grayOf(vb, FW, FH, true) ?: return null
        val v = Img(FW, FH, vv)
        val all = booleanArrayOf(true, true, true, true, true, true)
        var g = fit(p, v, init, all, 0, 0, FW, FH, 4) ?: return null
        g = fit(p, v, g, all, 0, 0, FW, FH, 2) ?: return null
        val cx = FW / 2.0; val cy = FH / 2.0
        // je Kante eigene Feinmessung am Rand (Streifen 18 %), Maßstab fest, Versatz frei
        val sx = (FW * 0.18).toInt(); val sy = (FH * 0.18).toInt()
        val tOnly = booleanArrayOf(false, false, true, true, true, true)
        val left = fit(p, v, g, tOnly, 0, sy, sx, FH - sy, 1) ?: g
        val right = fit(p, v, g, tOnly, FW - sx, sy, FW, FH - sy, 1) ?: g
        val top = fit(p, v, g, tOnly, sx, 0, FW - sx, sy, 1) ?: g
        val bottom = fit(p, v, g, tOnly, sx, FH - sy, FW - sx, FH, 1) ?: g
        fun xp(q: DoubleArray, x: Double) = q[0] * (x - cx) + cx + q[2]
        fun yp(q: DoubleArray, y: Double) = q[1] * (y - cy) + cy + q[3]
        val e = doubleArrayOf(
            xp(left, 0.0) / FW * 100.0,
            (FW - xp(right, FW.toDouble())) / FW * 100.0,
            yp(top, 0.0) / FH * 100.0,
            (FH - yp(bottom, FH.toDouble())) / FH * 100.0
        )
        return e to (g[0] + g[1]) / 2.0
    }

    /**
     * Gauss-Newton: Sucher v(x) ≈ gain · Foto p(c + a·(x − c) + t) + offset. Parameter [ax, ay, tx, ty, gain, offset].
     * Nur Punkte im Bereich [x0, x1) × [y0, y1) des Suchers, Schrittweite step. null, wenn zu wenige Punkte.
     */
    private fun fit(p: Img, v: Img, start: DoubleArray, free: BooleanArray, x0: Int, y0: Int, x1: Int, y1: Int, step: Int): DoubleArray? {
        val q = start.copyOf()
        val idxs = (0 until 6).filter { free[it] }
        val n = idxs.size
        val cx = FW / 2.0; val cy = FH / 2.0
        val j = DoubleArray(6)
        for (iter in 0 until 25) {
            val hm = Array(n) { DoubleArray(n) }
            val bv = DoubleArray(n)
            var cnt = 0
            var y = maxOf(y0, 2)
            while (y < minOf(y1, FH - 2)) {
                var x = maxOf(x0, 2)
                while (x < minOf(x1, FW - 2)) {
                    val xp = q[0] * (x - cx) + cx + q[2]
                    val yp = q[1] * (y - cy) + cy + q[3]
                    if (xp >= 1.0 && yp >= 1.0 && xp < FW - 2.0 && yp < FH - 2.0) {
                        val pv = bilinear(p.v, FW, xp, yp).toDouble()
                        val px = bilinear(p.gx, FW, xp, yp).toDouble()
                        val py = bilinear(p.gy, FW, xp, yp).toDouble()
                        val r = q[4] * pv + q[5] - v.v[y * FW + x]
                        j[0] = q[4] * px * (x - cx); j[1] = q[4] * py * (y - cy)
                        j[2] = q[4] * px; j[3] = q[4] * py; j[4] = pv; j[5] = 1.0
                        for (a in 0 until n) {
                            val ja = j[idxs[a]]
                            bv[a] += ja * r
                            for (c in a until n) hm[a][c] += ja * j[idxs[c]]
                        }
                        cnt++
                    }
                    x += step
                }
                y += step
            }
            if (cnt < 400) return null
            for (a in 0 until n) for (c in 0 until a) hm[a][c] = hm[c][a]
            val d = solve(hm, bv) ?: return null
            var change = 0.0
            for (a in 0 until n) { q[idxs[a]] -= d[a]; change = max(change, abs(d[a])) }
            if (abs(q[0] - start[0]) > 0.3 || abs(q[1] - start[1]) > 0.3) return null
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

    /** Grobsuche wie bisher: [s, dx %, dy %, Verlässlichkeit]; Sucher b(x) ≈ Foto a(c + (x − c)/s + d) */
    private fun coarse(a: FloatArray, b: FloatArray): FloatArray {
        val cx = GW / 2f
        val cy = GH / 2f
        val costs = ArrayList<Float>()
        var best = Float.MAX_VALUE
        var bs = 1f; var bdx = 0; var bdy = 0
        for (k in -SCALE_STEPS..SCALE_STEPS) {
            val s = exp(k * SCALE_STEP)
            for (dy in -SHIFT..SHIFT) for (dx in -SHIFT..SHIFT) {
                var sum = 0f
                var n = 0
                var y = 14
                while (y < GH - 14) {
                    val ay = (cy + (y - cy) / s + dy).toInt()
                    if (ay in 0 until GH) {
                        var x = 10
                        while (x < GW - 10) {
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

    private fun waitPending(then: () -> Unit) {
        waitUntil(PENDING_MAX_MS, { host.pendingSaves() == 0 }) { then() }
    }

    private fun finish() {
        if (finishedFlag) return
        finishedFlag = true
        awaiting = false
        running = false
        ui.removeCallbacksAndMessages(null)
        val start = SystemClock.uptimeMillis()
        val r = object : Runnable {
            override fun run() {
                if (host.pendingSaves() > 0 && SystemClock.uptimeMillis() - start < PENDING_MAX_MS) { ui.postDelayed(this, 200L); return }
                deleted += host.delete(taken.toList())
                taken.clear()
                host.finished(report())
            }
        }
        r.run()
    }

    // ---------- Bericht ----------

    private fun mmLabel(mm: Float) = if (mm < 100f && mm != mm.toInt().toFloat()) String.format(Locale.US, "%.1f", mm) else mm.toInt().toString()

    private fun verdict(r: Row): String {
        val e = r.edges ?: return "-"
        if (r.conf < 0.25f) return "?"
        val worst = e.maxOf { abs(it) }
        return when {
            worst <= LIMIT_PCT -> "ok"
            r.spread > LIMIT_PCT -> "?"
            else -> "!!"
        }
    }

    private fun lensOf(r: Row): String = Regex("photo lens \\S+ (\\S+)").find(r.note)?.groupValues?.get(1) ?: ""

    private fun report(): String {
        val sb = StringBuilder()
        fun line(s: String = "") { sb.append(s).append('\n') }
        val (sw, sh) = host.screenSize()
        line("Precision framing test · ${host.buildInfo()} · " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
        if (note.isNotEmpty()) line("Note: $note")
        line("Edges L R T B = how much more the PHOTO shows than the viewfinder at that edge, in % of the photo (+ = something extra sticks in, − = cut off).")
        line("Limit ${LIMIT_PCT} % per edge. scr = worst edge in screen pixels (viewfinder ${sw}×${sh}), photo = in photo pixels. ± = measurement repeatability (2nd viewfinder frame), in %.")
        line("chk: ok = all edges within limit; !! = outside; ? = unreliable (conf < 0.25 or ± larger than the limit). Test photos deleted: $deleted.")
        for (p in PASSES.indices) {
            val rs = rows.filter { it.pass == p }
            if (rs.isEmpty()) continue
            line()
            val ok = rs.count { verdict(it) == "ok" }
            val bad = rs.count { verdict(it) == "!!" }
            line("PASS ${p + 1}: ${PASSES[p]} · $ok ok, $bad outside limit, ${rs.size - ok - bad} unreliable/no data")
            line(String.format(Locale.US, "%-5s %-3s %6s %6s %6s %6s %5s %5s %5s %5s %-14s", "mm", "chk", "L", "R", "T", "B", "scr", "photo", "±", "conf", "lens"))
            for (r in rs) {
                val e = r.edges
                if (e == null) { line(String.format(Locale.US, "%-5s %-3s %s", mmLabel(r.mm), "-", r.err)); continue }
                val worstI = (0 until 4).maxByOrNull { abs(e[it]) } ?: 0
                val scr = abs(e[worstI]) / 100.0 * (if (worstI < 2) sw else sh)
                val ph = abs(e[worstI]) / 100.0 * (if (worstI < 2) r.fullW else r.fullH)
                line(String.format(
                    Locale.US, "%-5s %-3s %+6.2f %+6.2f %+6.2f %+6.2f %5.1f %5.0f %5s %5.2f %-14s",
                    mmLabel(r.mm), verdict(r), e[0], e[1], e[2], e[3], scr, ph,
                    if (r.spread < 0) "-" else String.format(Locale.US, "%.2f", r.spread), r.conf,
                    (lensOf(r) + if (r.note.contains("2x mode")) " 2x" else "").take(14)
                ))
            }
        }
        // Korrekturtabelle je Durchgang (Durchgang 1 → FAR, 2 → NEAR): nur Stufen, bei denen Focus im logischen Sucher selbst
        // zuschneidet (Haupt/UW, ohne 2×-Modus). Neu = angewandte Korrektur (aus der EXIF-Kennung) plus gemessener Rest.
        line()
        line("SUGGESTED CORRECTION TABLES (mm, crop factor, centre x %, centre y %)")
        val fixRe = Regex("vf fix ([\\d.]+) ([+-][\\d.]+)/([+-][\\d.]+) @ ([\\d.]+) dpt")
        for (p in PASSES.indices) {
            val tag = if (p == 0) "FAR" else "NEAR"
            val dpts = rows.filter { it.pass == p }.mapNotNull { fixRe.find(it.note)?.groupValues?.get(4)?.toFloatOrNull() }.sorted()
            if (dpts.isNotEmpty()) line(String.format(Locale.US, "pass %d focus: median %.2f dpt (%.0f cm), range %.2f–%.2f dpt", p + 1, dpts[dpts.size / 2], if (dpts[dpts.size / 2] > 0.01f) 100f / dpts[dpts.size / 2] else 0f, dpts.first(), dpts.last()))
            for ((lens, name) in listOf("main" to "VF_MAIN_$tag", "UW" to "VF_UW_$tag")) {
                val pts = rows.filter { it.pass == p && it.edges != null && it.conf >= 0.25f && lensOf(it) == lens && !it.note.contains("2x mode") }
                if (pts.isEmpty()) continue
                val parts = pts.map { r ->
                    val e = r.edges!!
                    val m = fixRe.find(r.note)
                    val f0 = m?.groupValues?.get(1)?.toDouble() ?: 1.0
                    val x0 = m?.groupValues?.get(2)?.toDouble() ?: 0.0
                    val y0 = m?.groupValues?.get(3)?.toDouble() ?: 0.0
                    val a = 1.0 - (e[0] + e[1] + e[2] + e[3]) / 200.0
                    String.format(Locale.US, "%sf, %.4ff, %.2ff, %.2ff", mmLabel(r.mm), f0 / a, x0 + (e[0] - e[1]) / 2, y0 + (e[2] - e[3]) / 2)
                }
                line("val $name = floatArrayOf(" + parts.joinToString(", ") + ")")
            }
        }
        line()
        line("Viewfinder / camera data per stop")
        for (r in rows) r.ready?.let { line("P${r.pass + 1} ${mmLabel(r.mm)} mm · ${it.viewLens}${if (!it.ready) " wait" else ""} · ${it.stab} · ${it.crop}") }
        line()
        line("EXIF notes")
        for (r in rows) line("P${r.pass + 1} ${mmLabel(r.mm)} mm · ${r.note}")
        return sb.toString()
    }
}
