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
import kotlin.math.sqrt

/**
 * Version 1.0.1: Ausschnitt-Test. Vergleicht je Zoomstufe das Sucherbild (genau der sichtbare Ausschnitt, kurz vor dem
 * Auslösen) mit dem gespeicherten Foto: Maßstab (zeigt das Foto mehr oder weniger als der Sucher?) und Versatz der Mitte.
 * Die Testfotos werden danach wieder gelöscht. Keine Annahme über die Ursache, nur Messung.
 */
class FrameTest(private val host: Host) {

    class Ready(val ready: Boolean, val viewLens: String, val shownMm: Float, val stab: String, val crop: String)

    interface Host {
        fun setMm(mm: Float)
        fun ask(answer: (NearTest.Answer) -> Unit)
        fun ready(): Ready?
        /** Der sichtbare Sucherausschnitt als Bitmap (hochkant, wie am Bildschirm) */
        fun viewfinder(): Bitmap?
        fun fire(): Boolean
        fun pendingSaves(): Int
        /** Foto verkleinert laden (Pixel wie gespeichert) und EXIF-Notiz; im Hintergrund aufrufen */
        fun loadPhoto(uri: Uri): Pair<Bitmap, String>?
        fun delete(names: List<String>): Int
        fun buildInfo(): String
        fun finished(report: String)
    }

    private class Row(
        val mm: Float, val ready: Ready?, val w: Int, val h: Int, val note: String,
        val scale: Float, val dx: Float, val dy: Float, val conf: Float, val rot: Int
    )

    companion object {
        val STOPS = floatArrayOf(12.4f, 14f, 16f, 18f, 20f, 22f, 24.4f, 27f, 30f, 33f, 36f, 39f, 42f, 44f, 46f, 47f, 48f, 49f, 60f, 80f, 109f, 110f, 150f, 220f, 400f)
        const val SETTLE_MS = 2500L
        const val READY_MAX_MS = 4000L
        const val FIRE_MAX_MS = 3000L
        const val SAVE_MAX_MS = 8000L
        const val PENDING_MAX_MS = 10000L
        private const val GW = 90
        private const val GH = 120
        private const val SHIFT = 15
        private const val SCALE_STEPS = 16
        private const val SCALE_STEP = 0.01f
    }

    private val ui = Handler(Looper.getMainLooper())
    private val rows = mutableListOf<Row>()
    private val taken = mutableListOf<String>()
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
        bannerText = "FRAMING TEST · waiting for you"
        host.ask { a ->
            if (!running) return@ask
            when (a) {
                NearTest.Answer.READY -> countdown(3)
                else -> { note = "stopped by user"; finish() }
            }
        }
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

    private fun countdown(n: Int) {
        if (!running) return
        if (n == 0) { host.setMm(STOPS[0]); ui.postDelayed({ next() }, 1500L); return }
        bannerText = "FRAMING TEST · hold still · starts in $n"
        ui.postDelayed({ countdown(n - 1) }, 1000L)
    }

    private fun next() {
        if (!running) return
        idx++
        if (idx >= STOPS.size) { finish(); return }
        val mm = STOPS[idx]
        host.setMm(mm)
        bannerText = "FRAMING TEST · ${mm.toInt()} mm · ${idx + 1}/${STOPS.size} · don't move"
        ui.postDelayed({
            if (!running) return@postDelayed
            waitUntil(READY_MAX_MS, { host.ready()?.ready ?: false }) { shoot(mm) }
        }, SETTLE_MS)
    }

    private fun shoot(mm: Float) {
        val st = host.ready()
        val view = host.viewfinder()?.let { gray(it) }
        savedUri = null
        savedName = ""
        awaiting = true
        waitUntil(FIRE_MAX_MS, { host.fire() }) { fired ->
            if (!fired) { awaiting = false; rows += empty(mm, st, "not fired"); next(); return@waitUntil }
            waitUntil(SAVE_MAX_MS, { savedUri != null }) { saved ->
                awaiting = false
                val uri = savedUri
                if (!saved || uri == null) { rows += empty(mm, st, "not saved"); waitPending { next() }; return@waitUntil }
                taken += savedName
                Thread {
                    val row = try { analyse(mm, st, view, uri) } catch (e: Exception) { empty(mm, st, "error ${e.message}") }
                    ui.post { rows += row; waitPending { next() } }
                }.start()
            }
        }
    }

    private fun empty(mm: Float, st: Ready?, why: String) = Row(mm, st, 0, 0, why, 0f, 0f, 0f, 0f, 0)

    private fun analyse(mm: Float, st: Ready?, view: FloatArray?, uri: Uri): Row {
        val (photo, exif) = host.loadPhoto(uri) ?: return empty(mm, st, "photo not readable")
        val w = photo.width
        val h = photo.height
        if (view == null) return Row(mm, st, w, h, exif, 0f, 0f, 0f, 0f, 0)
        // Sucher ist hochkant; Foto-Pixel je nach Lage gedreht → passende Drehungen probieren, beste nehmen
        val rots = if (w > h) intArrayOf(90, 270) else intArrayOf(0, 180)
        var best: FloatArray? = null
        var bestRot = 0
        for (r in rots) {
            val bmp = if (r == 0) photo else Bitmap.createBitmap(photo, 0, 0, w, h, Matrix().apply { postRotate(r.toFloat()) }, true)
            val m = match(gray(bmp), view)
            if (best == null || m[3] > best[3]) { best = m; bestRot = r }
        }
        val b = best!!
        return Row(mm, st, w, h, exif, b[0], b[1], b[2], b[3], bestRot)
    }

    private fun gray(b: Bitmap): FloatArray {
        val s = Bitmap.createScaledBitmap(b, GW, GH, true)
        val px = IntArray(GW * GH)
        s.getPixels(px, 0, GW, 0, 0, GW, GH)
        return FloatArray(px.size) { val c = px[it]; (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10f }
    }

    /**
     * Sucher b(x) ≈ Foto a(c + (x − c)/s + d). s > 1: das Foto zeigt mehr als der Sucher; d: Lage der Suchermitte im Foto.
     * Ergebnis: [s, dx %, dy % (der Bildbreite/-höhe), Verlässlichkeit 0..1]
     */
    private fun match(a: FloatArray, b: FloatArray): FloatArray {
        val an = normalize(a) ?: return floatArrayOf(0f, 0f, 0f, 0f)
        val bn = normalize(b) ?: return floatArrayOf(0f, 0f, 0f, 0f)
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
                            if (ax in 0 until GW) { sum += abs(bn[y * GW + x] - an[ay * GW + ax]); n++ }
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

    private fun normalize(v: FloatArray): FloatArray? {
        val m = v.average().toFloat()
        var q = 0f
        for (x in v) q += (x - m) * (x - m)
        val sd = sqrt(q / v.size)
        if (sd < 4f) return null
        return FloatArray(v.size) { (v[it] - m) / sd }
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

    private fun verdict(r: Row): String = when {
        r.conf <= 0f -> "-"
        r.conf < 0.25f -> "?"
        abs(r.scale - 1f) <= 0.025f && abs(r.dx) <= 2.3f && abs(r.dy) <= 1.7f -> "ok"
        else -> "!!"
    }

    private fun report(): String {
        val sb = StringBuilder()
        fun line(s: String = "") { sb.append(s).append('\n') }
        line("Framing test · ${host.buildInfo()} · " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
        if (note.isNotEmpty()) line("Note: $note")
        line("Method: per zoom stop the visible viewfinder is grabbed just before a real photo; the saved photo is matched against it.")
        line("more = how much more the photo shows than the viewfinder (+10 % = photo wider). x/y = where the viewfinder centre sits in the photo, % of photo width/height (portrait view: x right, y down).")
        line("conf = match reliability (below 0.25 unreliable). ok = within ±2.5 % size and ±1 grid step. Test photos deleted: $deleted.")
        line()
        line(String.format(Locale.US, "%-6s %-3s %6s %6s %6s %5s %-10s %-24s %s", "mm", "chk", "more", "x", "y", "conf", "photo", "viewfinder", "stabilisation / crop"))
        for (r in rows) {
            val st = r.ready
            line(String.format(
                Locale.US, "%-6s %-3s %6s %6s %6s %5s %-10s %-24s %s",
                if (r.mm < 100f) String.format(Locale.US, "%.1f", r.mm) else r.mm.toInt().toString(),
                verdict(r),
                if (r.conf > 0f) String.format(Locale.US, "%+.1f%%", (r.scale - 1f) * 100f) else "-",
                if (r.conf > 0f) String.format(Locale.US, "%+.1f", r.dx) else "-",
                if (r.conf > 0f) String.format(Locale.US, "%+.1f", r.dy) else "-",
                if (r.conf > 0f) String.format(Locale.US, "%.2f", r.conf) else "-",
                if (r.w > 0) "${r.w}×${r.h}" else "-",
                ((st?.viewLens ?: "?") + String.format(Locale.US, " %.0fmm", st?.shownMm ?: 0f) + if (st?.ready == false) " wait" else "").take(24),
                (st?.stab ?: "") + " · " + (st?.crop ?: "")
            ))
        }
        line()
        line("EXIF notes (as written by the app)")
        for (r in rows) line("${r.mm} mm · rot ${r.rot} · ${r.note}")
        return sb.toString()
    }
}
