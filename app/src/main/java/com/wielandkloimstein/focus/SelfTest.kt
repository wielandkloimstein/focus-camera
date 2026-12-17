package com.wielandkloimstein.focus

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Selbsttest (Spezifikation 5.2, Build 42; Review: an die logische Kamera angepasst). Fährt den Zoom selbst durch und misst,
 * was beim Sitzungswechsel passiert (seit Build 49 nur noch beim 2×-Modus: Ruhe im 2×-Bereich und Verlassen), dazu Ruckler im
 * Sucher beim Zoomen und schnelle Folgen (Tipp auf eine Linse direkt nach dem 2×-Wechsel, Review H3): Dauer, Standbild,
 * Sprung von Maßstab und Lage, Helligkeit.
 * Ändert nichts am Verhalten der App, schaut nur zu. Alles auf dem UI-Thread, Bildvergleich im Hintergrund.
 */
class SelfTest(private val host: Host) {

    interface Host {
        /** Zoom direkt setzen (wie ein ziehender Finger) */
        fun setMm(mm: Float)
        fun currentMm(): Float
        /** Bildwinkel, den der Sucher gerade zeigt (aktive Linse × Ausschnitt) */
        fun displayedMm(): Float
        fun activeLens(): String
        fun lensSummary(): String
        fun buildInfo(): String
        fun finished(report: String)
    }

    private class Step(val name: String, val mm: Float, val ms: Long, val linear: Boolean, val holdMs: Long)

    private class Switch(val idx: Int, val step: String, val tStart: Long, val lenses: String, val mmStart: Float) {
        var cfgDone = -1L
        var cfgFailed = false
        var firstFrame = -1L
        var settled = -1L
        var freezeOn = -1L
        var freezeOff = -1L
        var endReason = ""
        var chained = false
        var mmFreeze = 0f
        var shownFreeze = 0f
        var mmEnd = 0f
        var before: FloatArray? = null
        var lumBefore = -1f
        var lumAfter = -1f
        var scaleExpected = 0f
        var scaleMeasured = 0f
        var dxPct = 0f
        var dyPct = 0f
        var confidence = 0f
        var measured = false
    }

    private class Stall(val t: Long, val gapMs: Long, val duringSwitch: Boolean, val step: String)

    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val started = Date()
    private val t0 = SystemClock.elapsedRealtime()
    private fun now() = SystemClock.elapsedRealtime() - t0

    private val steps = mutableListOf<Step>()
    private var stepIndex = -1
    private val switches = mutableListOf<Switch>()
    private val stalls = mutableListOf<Stall>()
    private val notes = mutableListOf<String>()
    private var lastFrame = -1L
    private var frames = 0
    private var pendingMeasures = 0
    var running = false
        private set
    private var abortReason: String? = null
    private var done = false

    init {
        fun add(name: String, mm: Float, ms: Long, linear: Boolean, hold: Long) { steps += Step(name, mm, ms, linear, hold) }
        val uw = 12.4f; val main = Config.MAIN_EQ_MM; val tele = 109.9f; val max = 730f
        add("start 24 mm", main, 300, false, 2500)
        add("to 12 mm", uw, 1200, false, 2000)
        add("slow sweep 12→730 mm", max, 14000, true, 2500)
        add("slow sweep 730→12 mm", uw, 14000, true, 2500)
        repeat(2) {
            add("fast sweep 12→300 mm", 300f, 1500, true, 1200)
            add("fast sweep 300→12 mm", uw, 1500, true, 1500)
        }
        for ((label, mm) in listOf("tap 24" to main, "tap 110" to tele, "tap 12" to uw, "tap 110" to tele, "tap 24" to main)) {
            add(label, mm, Config.LENS_TAP_MS, false, 2000)
        }
        for ((lo, hi) in listOf(22f to 27f, 45f to 54f, 100f to 121f, 200f to 242f)) {
            val name = "back and forth ${lo.toInt()}↔${hi.toInt()} mm"
            add(name, lo, 600, false, 1500)
            repeat(4) {
                add(name, hi, 300, true, 250)
                add(name, lo, 300, true, 250)
            }
            add(name, lo, 0, true, 1500)
        }
        // Review: 2×-Modus. Ruhe im 2×-Bereich (2×-Ausschnitt nach 0,5 s), dann verlassen; und schnelle Folge: Tipp auf eine Linse
        // kurz nach dem Start des 2×-Wechsels (H3: der Sucher darf nicht im 2×-Bild hängen bleiben)
        for (mm in listOf(61f, 300f)) {
            add("2x rest ${mm.toInt()} mm", mm, Config.LENS_TAP_MS, false, 2500)
            add("2x leave ${mm.toInt()} mm", mm * 1.1f, 300, true, 1500)
        }
        repeat(3) {
            add("2x then tap 24", 61f, Config.LENS_TAP_MS, false, Config.TWO_X_REST_MS + 60)
            add("2x then tap 24", main, Config.LENS_TAP_MS, false, 1500)
        }
        add("end 24 mm", main, Config.LENS_TAP_MS, false, 1500)
    }

    fun totalSeconds(): Int = ((steps.sumOf { it.ms + it.holdMs }) / 1000).toInt()

    fun start() {
        running = true
        next()
    }

    private fun stepName() = steps.getOrNull(stepIndex)?.name ?: "-"

    private val nextRunnable = Runnable { next() }

    private fun next() {
        if (!running) return
        stepIndex++
        val s = steps.getOrNull(stepIndex) ?: run { finish(); return }
        if (s.ms > 0) drive(s.mm, s.ms, s.linear) else host.setMm(s.mm)
        ui.postDelayed(nextRunnable, s.ms + s.holdMs)
    }

    // Eigener Antrieb je Bildschirmbild (Build 43): unabhängig von „Animationen entfernen“
    private var driveFrom = 0f
    private var driveTo = 0f
    private var driveStart = 0L
    private var driveMs = 0L
    private var driveLinear = true
    private var driving = false
    private val frameCallback = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running || !driving) return
            val p = ((SystemClock.uptimeMillis() - driveStart).toFloat() / driveMs).coerceIn(0f, 1f)
            val e = if (driveLinear) p else if (p < 0.5f) 4 * p * p * p else 1 - (-2 * p + 2).let { it * it * it } / 2
            host.setMm(kotlin.math.exp(driveFrom + (driveTo - driveFrom) * e))
            if (p < 1f) android.view.Choreographer.getInstance().postFrameCallback(this) else driving = false
        }
    }

    private fun drive(mm: Float, ms: Long, linear: Boolean) {
        driveFrom = kotlin.math.ln(host.currentMm())
        driveTo = kotlin.math.ln(mm)
        driveStart = SystemClock.uptimeMillis()
        driveMs = ms
        driveLinear = linear
        if (!driving) { driving = true; android.view.Choreographer.getInstance().postFrameCallback(frameCallback) }
    }

    fun banner(): String = String.format(
        Locale.US, "SELF-TEST · %s · step %d/%d · %s · lens %s · %.1f mm · don't touch",
        host.buildInfo(), stepIndex + 1, steps.size, stepName(), host.activeLens(), host.currentMm()
    )

    fun abort(reason: String) {
        if (!running) return
        abortReason = reason
        finish()
    }

    // ---------- Ereignisse ----------

    /** Vom Kamera-Thread (CameraController.trace). Zeit sofort nehmen, auswerten auf dem UI-Thread. */
    fun onTrace(kind: String, detail: String) {
        val t = now()
        ui.post { handleTrace(t, kind, detail) }
    }

    private fun handleTrace(t: Long, kind: String, detail: String) {
        if (!running) return
        val cur = switches.lastOrNull()
        when (kind) {
            "cfg_start" -> switches += Switch(switches.size + 1, stepName(), t, detail, host.currentMm())
            "cfg_done" -> cur?.let { if (it.cfgDone < 0) it.cfgDone = t }
            "cfg_fail" -> cur?.cfgFailed = true
            "first_frame" -> cur?.let { if (it.firstFrame < 0) it.firstFrame = t }
            "settled" -> cur?.let { if (it.settled < 0) it.settled = t }
            else -> notes += String.format(Locale.US, "%6.2f s  %s %s", t / 1000f, kind, detail)
        }
    }

    /** Standbild erscheint (MainActivity.onLensChanging). still = sichtbares Bild, chained = altes Standbild noch da */
    fun onFreeze(still: Bitmap, chained: Boolean, shownMm: Float) {
        if (!running) return
        val t = now()
        val sw = switches.lastOrNull() ?: return
        switches.getOrNull(switches.size - 2)?.let { prev ->
            if (prev.freezeOn >= 0 && prev.freezeOff < 0) { prev.freezeOff = t; prev.endReason = "superseded" }
        }
        sw.freezeOn = t
        sw.chained = chained
        sw.mmFreeze = host.currentMm()
        sw.shownFreeze = shownMm
        sw.before = gray(still)
        sw.lumBefore = sw.before?.average()?.toFloat() ?: -1f
    }

    /** Standbild geht weg (MainActivity.endSwitch). after = jetzt sichtbares Bild der neuen Linse */
    fun onUnfreeze(reason: String, after: Bitmap?) {
        if (!running) return
        val t = now()
        val sw = switches.lastOrNull { it.freezeOn >= 0 && it.freezeOff < 0 } ?: return
        sw.freezeOff = t
        sw.endReason = reason
        sw.mmEnd = host.currentMm()
        val a = sw.before ?: return
        val b = after?.let { gray(it) } ?: return
        sw.lumAfter = b.average().toFloat()
        // Standbild zeigt shownFreeze, danach zeigt der Sucher displayedMm: so viel müsste sich das Motiv vergrößern
        sw.scaleExpected = if (sw.shownFreeze > 0f) host.displayedMm() / sw.shownFreeze else 1f
        pendingMeasures++
        worker.execute {
            val r = match(a, b, sw.scaleExpected)
            ui.post {
                sw.scaleMeasured = r[0]; sw.dxPct = r[1]; sw.dyPct = r[2]; sw.confidence = r[3]; sw.measured = true
                pendingMeasures--
                if (done && pendingMeasures == 0 && probeDone) report()
            }
        }
    }

    fun onTextureFrame() {
        if (!running) return
        val t = now()
        frames++
        if (lastFrame >= 0 && t - lastFrame > STALL_MS) {
            val during = switches.any { it.freezeOn in 0..t && (it.freezeOff < 0 || it.freezeOff >= lastFrame) }
            stalls += Stall(lastFrame, t - lastFrame, during, stepName())
        }
        lastFrame = t
    }

    /** Selbsttest ist fertig gefahren (Bericht folgt, sobald die Bildvergleiche fertig sind) */
    private var probeDone = false

    private fun finish() {
        if (done) return
        running = false
        done = true
        driving = false
        ui.removeCallbacks(nextRunnable)
        // Bericht, sobald laufende Bildvergleiche fertig sind (höchstens 8 s warten)
        probeDone = true
        if (pendingMeasures == 0) report()
        ui.postDelayed({ pendingMeasures = 0; report() }, 8_000)
    }

    private var reported = false

    // ---------- Bildvergleich ----------

    private fun gray(b: Bitmap): FloatArray {
        val s = Bitmap.createScaledBitmap(b, GW, GH, true)
        val px = IntArray(GW * GH)
        s.getPixels(px, 0, GW, 0, 0, GW, GH)
        if (s !== b) s.recycle()
        return FloatArray(px.size) { val c = px[it]; (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10f }
    }

    /**
     * Sucht Maßstab und Versatz, mit dem das Bild nach dem Wechsel (b) zum Standbild davor (a) passt.
     * Ergebnis: [Maßstab, Versatz x %, Versatz y %, Verlässlichkeit 0..1]. Maßstab > 1 = neues Bild zeigt das Motiv größer.
     */
    private fun match(a: FloatArray, b: FloatArray, expected: Float): FloatArray {
        val an = normalize(a) ?: return floatArrayOf(0f, 0f, 0f, 0f)
        val bn = normalize(b) ?: return floatArrayOf(0f, 0f, 0f, 0f)
        val cx = GW / 2f
        val cy = GH / 2f
        val costs = ArrayList<Float>()
        var best = Float.MAX_VALUE
        var bs = 1f; var bdx = 0; var bdy = 0
        for (k in -SCALE_STEPS..SCALE_STEPS) {
            val s = expected * exp(k * 0.02f)
            for (dy in -SHIFT..SHIFT) for (dx in -SHIFT..SHIFT) {
                var sum = 0f
                var n = 0
                var y = 16
                while (y < GH - 16) {
                    var x = 12
                    while (x < GW - 12) {
                        val ax = (cx + (x - cx) / s + dx).toInt()
                        val ay = (cy + (y - cy) / s + dy).toInt()
                        if (ax in 0 until GW && ay in 0 until GH) {
                            sum += abs(bn[y * GW + x] - an[ay * GW + ax]); n++
                        }
                        x += 2
                    }
                    y += 2
                }
                if (n < 200) continue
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
        if (sd < 4f) return null   // keine Struktur
        return FloatArray(v.size) { (v[it] - m) / sd }
    }

    // ---------- Bericht ----------

    private fun report() {
        if (reported) return
        reported = true
        worker.shutdown()
        val sb = StringBuilder()
        fun line(s: String = "") { sb.append(s).append('\n') }
        fun ms(v: Long) = if (v < 0) "  –" else String.format(Locale.US, "%4d", v)
        fun median(l: List<Long>) = l.sorted().let { if (it.isEmpty()) -1L else it[it.size / 2] }
        val endT = now()
        line("Focus self-test · session switches (2× mode) and zoom")
        line("${host.buildInfo()} · " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(started) +
            String.format(Locale.US, " · %.0f s", endT / 1000f) + (abortReason?.let { " · ABORTED: $it" } ?: " · complete"))
        line("Lenses: ${host.lensSummary()}")
        line(String.format(Locale.US, "Steps done: %d/%d · preview frames: %d (%.1f fps)", (stepIndex + 1).coerceAtMost(steps.size), steps.size,
            frames, if (endT > 0) frames * 1000f / endT else 0f))
        line()
        val sw = switches
        val freeze = sw.filter { it.freezeOn >= 0 && it.freezeOff >= 0 }.map { it.freezeOff - it.freezeOn }
        val cfg = sw.filter { it.cfgDone >= 0 }.map { it.cfgDone - it.tStart }
        val first = sw.filter { it.firstFrame >= 0 }.map { it.firstFrame - it.tStart }
        val settled = sw.filter { it.settled >= 0 }.map { it.settled - it.tStart }
        val meas = sw.filter { it.measured && it.confidence >= 0.15f && it.scaleExpected > 0f }
        val scaleErr = meas.map { abs(it.scaleMeasured / it.scaleExpected - 1f) * 100f }
        val offset = meas.map { sqrt(it.dxPct * it.dxPct + it.dyPct * it.dyPct) }
        line("SUMMARY")
        line("Session switches: ${sw.size} · chained (new switch while still image shown): ${sw.count { it.chained }} · failed: ${sw.count { it.cfgFailed }}")
        line("Session ready ms: median ${median(cfg)}, max ${cfg.maxOrNull() ?: -1}")
        line("First frame ms: median ${median(first)}, max ${first.maxOrNull() ?: -1}")
        line("Exposure settled ms: median ${median(settled)}, max ${settled.maxOrNull() ?: -1}")
        line("Still image ms: median ${median(freeze)}, max ${freeze.maxOrNull() ?: -1} · ended by timeout: ${sw.count { it.endReason == "timeout" }} · superseded: ${sw.count { it.endReason == "superseded" }}")
        line(String.format(Locale.US, "Jump at switch (reliable %d of %d): scale error median %.1f %%, max %.1f %% · offset median %.1f %%, max %.1f %%",
            meas.size, sw.count { it.measured },
            scaleErr.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }, scaleErr.maxOrNull() ?: 0f,
            offset.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }, offset.maxOrNull() ?: 0f))
        val lumJumps = sw.filter { it.lumBefore >= 0f && it.lumAfter >= 0f }.map { abs(it.lumAfter - it.lumBefore) }
        line(String.format(Locale.US, "Brightness jump (0–255): median %.0f, max %.0f",
            lumJumps.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }, lumJumps.maxOrNull() ?: 0f))
        line("Preview stalls > $STALL_MS ms: ${stalls.size} (during switch ${stalls.count { it.duringSwitch }}, outside ${stalls.count { !it.duringSwitch }}), longest ${stalls.maxOfOrNull { it.gapMs } ?: 0} ms")
        line()
        line("SWITCHES (times in ms after switch start; scale = measured/expected; offset in % of image)")
        line("  #     t s  lens from>to          mm     ready first settl  still  end         scale    offset x/y     lum   conf  step")
        for (s in sw) {
            val still = if (s.freezeOn >= 0 && s.freezeOff >= 0) s.freezeOff - s.freezeOn else -1L
            val scale = if (s.measured && s.scaleExpected > 0f) String.format(Locale.US, "%5.2f", s.scaleMeasured / s.scaleExpected) else "    –"
            val off = if (s.measured) String.format(Locale.US, "%+5.1f/%+5.1f", s.dxPct, s.dyPct) else "     –/–    "
            val lum = if (s.lumBefore >= 0f && s.lumAfter >= 0f) String.format(Locale.US, "%3.0f>%3.0f", s.lumBefore, s.lumAfter) else "   –   "
            line(String.format(Locale.US, "%3d %7.2f  %-20s %5.0f>%-5.0f %s %s %s  %s  %-10s %s  %s  %s  %4.2f  %s%s%s",
                s.idx, s.tStart / 1000f, s.lenses, s.mmStart, if (s.mmEnd > 0f) s.mmEnd else host.currentMm(),
                ms(if (s.cfgDone >= 0) s.cfgDone - s.tStart else -1), ms(if (s.firstFrame >= 0) s.firstFrame - s.tStart else -1),
                ms(if (s.settled >= 0) s.settled - s.tStart else -1), ms(still), s.endReason.ifEmpty { "–" },
                scale, off, lum, s.confidence, s.step, if (s.chained) " [chained]" else "", if (s.cfgFailed) " [FAILED]" else ""))
        }
        if (stalls.isNotEmpty()) {
            line()
            line("STALLS")
            for (st in stalls) line(String.format(Locale.US, "%7.2f s  %4d ms  %s  %s", st.t / 1000f, st.gapMs, if (st.duringSwitch) "switch " else "no switch", st.step))
        }
        if (notes.isNotEmpty()) {
            line()
            line("OTHER EVENTS")
            for (n in notes) line(n)
        }
        line()
        line("Steps: " + steps.distinctBy { it.name }.joinToString(" | ") { it.name })
        host.finished(sb.toString())
    }

    companion object {
        const val STALL_MS = 150L
        private const val GW = 72
        private const val GH = 96
        private const val SCALE_STEPS = 12
        private const val SHIFT = 9
    }
}
