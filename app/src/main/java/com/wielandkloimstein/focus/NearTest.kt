package com.wielandkloimstein.focus

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Build 54: Messfahrt Nahbereich. Die App nennt einen Abstand, der Nutzer hält das Handy so vor eine flache, strukturierte
 * Fläche (Tastatur) und bestätigt. Dann springt der Zoom selbst durch alle Stufen (wie ein Nutzer, der hineinzoomt),
 * und die App schreibt je Stufe auf, welche Linse arbeitet, ob und wie schnell das Bild scharf wird, mit welcher Belichtung.
 * Ergebnis: Tabelle Zoom × Abstand. Alles auf dem UI-Thread.
 */
class NearTest(private val host: Host, private val dim: Boolean) {

    enum class Answer { READY, SKIP, STOP }

    class Sample(
        val mm: Float,
        val lens: String,
        val twoX: Boolean,
        val focusCm: Float,
        val af: Int,
        val sharp: Int,
        val score: Float,
        val steep: Int,
        val edges: Int,
        val structure: Float,
        val iso: Int,
        val exposureNs: Long,
        val switching: Boolean,
        val twoXPending: Boolean,
        val photoLens: String
    )

    interface Host {
        fun setMm(mm: Float)
        fun ask(distanceCm: Int, number: Int, total: Int, answer: (Answer) -> Unit)
        fun sample(): Sample?
        fun buildInfo(): String
        fun finished(report: String, csv: String)
    }

    private class Timed(val t: Long, val s: Sample)

    private class Row(
        val cm: Int,
        val setMm: Float,
        val last: Sample?,
        val lensesSeen: String,
        val n: Int,
        val sharpPct: Int,
        val afPct: Int,
        val unknownPct: Int,
        val switchPct: Int,
        val pendingPct: Int,
        val focusCm: Float,
        val timeToSharp: Long,
        val score: Float,
        val steep: Int,
        val edges: Int,
        val structure: Float
    ) {
        /** S scharf, u unscharf, ~ teils, ? keine Struktur / nicht messbar, - keine Daten */
        val code: Char get() = when {
            n == 0 -> '-'
            unknownPct >= 50 -> '?'
            sharpPct >= 80 -> 'S'
            sharpPct < 30 -> 'u'
            else -> '~'
        }
    }

    companion object {
        /** Zoomstufen in mm (KB), aufsteigend: so zoomt auch der Nutzer von nah hinein */
        val STOPS = floatArrayOf(12.4f, 18f, 24.4f, 35f, 49f, 70f, 100f, 110f, 125f, 160f, 220f, 350f, 730f)
        val DISTANCES_NORMAL = intArrayOf(100, 50, 30, 20, 10, 7, 5, 3, 2)
        val DISTANCES_DIM = intArrayOf(50, 20, 10, 5, 3)
        const val HOLD_MS = 3000L
        const val WINDOW_MS = 1500L
        const val SAMPLE_MS = 100L
        const val PREROLL_MS = 2500L
    }

    private val ui = Handler(Looper.getMainLooper())
    private val distances = if (dim) DISTANCES_DIM else DISTANCES_NORMAL
    private val results = mutableListOf<Pair<Int, List<Row>>>()
    private var curRows = mutableListOf<Row>()
    private var cur = ArrayList<Timed>()
    private var distIdx = -1
    private var stopIdx = -1
    private var stopStart = 0L
    private var sampling = false
    private var finishedFlag = false
    private var note = ""
    private var bannerText = ""
    var running = false
        private set

    fun banner(): String = bannerText

    fun totalSeconds(): Int = distances.size * ((STOPS.size * HOLD_MS + PREROLL_MS) / 1000).toInt()

    fun start() {
        running = true
        nextDistance()
    }

    fun abort(reason: String) {
        if (!running) return
        note = "aborted: $reason"
        finish()
    }

    private fun nextDistance() {
        if (!running) return
        curRows = mutableListOf()
        distIdx++
        if (distIdx >= distances.size) { finish(); return }
        bannerText = "NEAR TEST · waiting for you · ${distances[distIdx]} cm"
        host.ask(distances[distIdx], distIdx + 1, distances.size) { a ->
            if (!running) return@ask
            when (a) {
                Answer.STOP -> { note = "stopped by user"; finish() }
                Answer.SKIP -> nextDistance()
                Answer.READY -> countdown(3)
            }
        }
    }

    private fun countdown(n: Int) {
        if (!running) return
        if (n == 0) { beginSweep(); return }
        bannerText = "NEAR TEST · ${distances[distIdx]} cm · hold still · starts in $n"
        ui.postDelayed({ countdown(n - 1) }, 1000L)
    }

    private fun beginSweep() {
        curRows = mutableListOf()
        stopIdx = -1
        bannerText = "NEAR TEST · ${distances[distIdx]} cm · getting ready"
        host.setMm(STOPS[0])
        ui.postDelayed({ nextStop() }, PREROLL_MS)
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!running || !sampling) return
            host.sample()?.let { cur.add(Timed(SystemClock.uptimeMillis() - stopStart, it)) }
            ui.postDelayed(this, SAMPLE_MS)
        }
    }

    private fun nextStop() {
        if (!running) return
        stopIdx++
        if (stopIdx >= STOPS.size) {
            results += distances[distIdx] to curRows.toList()
            nextDistance()
            return
        }
        val mm = STOPS[stopIdx]
        cur = ArrayList()
        stopStart = SystemClock.uptimeMillis()
        host.setMm(mm)
        bannerText = "NEAR TEST · ${distances[distIdx]} cm · ${mm.toInt()} mm · ${stopIdx + 1}/${STOPS.size} · don't move"
        sampling = true
        ui.post(poll)
        ui.postDelayed({ endStop(mm) }, HOLD_MS)
    }

    private fun endStop(mm: Float) {
        if (!running) return
        sampling = false
        ui.removeCallbacks(poll)
        curRows.add(summarize(distances[distIdx], mm, cur))
        nextStop()
    }

    private fun summarize(cm: Int, mm: Float, all: List<Timed>): Row {
        val win = all.filter { it.t >= HOLD_MS - WINDOW_MS }
        if (win.isEmpty()) return Row(cm, mm, null, "", 0, 0, 0, 0, 0, 0, 0f, -1L, 0f, 0, 0, 0f)
        fun pct(f: (Sample) -> Boolean) = (win.count { f(it.s) } * 100f / win.size).toInt()
        val focus = win.map { it.s.focusCm }.filter { it > 0f }.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }
        fun med(f: (Sample) -> Float) = win.map { f(it.s) }.sorted()[win.size / 2]
        val seen = win.map { it.s.lens }.distinct().joinToString("/")
        // Zeit bis scharf: erstes Mal, dass „scharf“ und AF fokussiert mindestens 300 ms anhalten
        var tSharp = -1L
        var runStart = -1L
        for (x in all) {
            val ok = x.s.sharp == SharpnessMeter.SHARP && (x.s.af == 2 || x.s.af == 4)
            if (ok) {
                if (runStart < 0) runStart = x.t
                if (x.t - runStart >= 300L) { tSharp = runStart; break }
            } else runStart = -1L
        }
        return Row(
            cm, mm, win.last().s, seen, win.size,
            pct { it.sharp == SharpnessMeter.SHARP },
            pct { it.af == 2 || it.af == 4 },
            pct { it.sharp == SharpnessMeter.UNKNOWN },
            pct { it.switching },
            pct { it.twoXPending },
            focus, tSharp,
            med { it.score }, med { it.steep.toFloat() }.toInt(), med { it.edges.toFloat() }.toInt(), med { it.structure }
        )
    }

    private fun finish() {
        if (finishedFlag) return
        finishedFlag = true
        running = false
        sampling = false
        ui.removeCallbacksAndMessages(null)
        if (curRows.isNotEmpty() && (results.isEmpty() || results.last().first != distances.getOrElse(distIdx) { -1 })) {
            if (distIdx in distances.indices) results += distances[distIdx] to curRows.toList()
        }
        val (txt, csv) = buildReport()
        host.finished(txt, csv)
    }

    // ---------- Bericht ----------

    private fun mmLabel(mm: Float) = if (mm < 100f) String.format(Locale.US, "%.1f", mm) else mm.toInt().toString()

    private fun buildReport(): Pair<String, String> {
        val sb = StringBuilder()
        fun line(s: String = "") { sb.append(s).append('\n') }
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        line("Close-range measurement · ${host.buildInfo()} · ${if (dim) "DIM light" else "normal light"} · $date")
        if (note.isNotEmpty()) line("Note: $note")
        line("Method: zoom jumps 12→730 mm in ${STOPS.size} stops (like zooming in by hand), ${HOLD_MS / 1000} s per stop, last ${WINDOW_MS / 1000.0} s evaluated.")
        line("Distance = lens to surface, flat textured surface (keyboard). Autofocus as in normal use, no tap.")
        line("Code: S sharp (≥80 % of samples), u unsharp (<30 %), ~ partly, ? no structure, - no data.")
        line()

        val dists = results.map { it.first }
        line("SHARPNESS  (rows: zoom mm, columns: distance cm)")
        line(String.format(Locale.US, "%-7s", "mm") + dists.joinToString("") { String.format(Locale.US, "%5d", it) })
        for (i in STOPS.indices) {
            line(String.format(Locale.US, "%-7s", mmLabel(STOPS[i])) + results.joinToString("") { r ->
                String.format(Locale.US, "%5s", r.second.getOrNull(i)?.code?.toString() ?: " ")
            })
        }
        line()
        line("TIME TO SHARP in ms (- = never within ${HOLD_MS} ms)")
        line(String.format(Locale.US, "%-7s", "mm") + dists.joinToString("") { String.format(Locale.US, "%6d", it) })
        for (i in STOPS.indices) {
            line(String.format(Locale.US, "%-7s", mmLabel(STOPS[i])) + results.joinToString("") { r ->
                val t = r.second.getOrNull(i)?.timeToSharp ?: -1L
                String.format(Locale.US, "%6s", if (t < 0) "-" else t.toString())
            })
        }
        line()
        line("VIEWFINDER LENS in the window (id; 2x = sensor crop mode)")
        for (r in results) {
            line("${r.first} cm: " + STOPS.indices.joinToString(" | ") { i ->
                val row = r.second.getOrNull(i)
                mmLabel(STOPS[i]) + "=" + (row?.lensesSeen?.ifEmpty { "-" } ?: "-")
            })
        }
        line()
        line("DETAIL per distance")
        for (r in results) {
            line()
            line("${r.first} cm")
            line(String.format(Locale.US, "%-6s %-4s %-14s %5s %5s %5s %5s %6s %5s %6s %5s %5s %-12s", "mm", "code", "lens", "focus", "AF%", "shrp%", "unk%", "t_shp", "ISO", "exp", "sw%", "pend%", "photo lens"))
            for (row in r.second) {
                val s = row.last
                line(String.format(
                    Locale.US, "%-6s %-4s %-14s %5s %5d %5d %5d %6s %5s %6s %5d %5d %-12s",
                    mmLabel(row.setMm), row.code.toString(),
                    row.lensesSeen.ifEmpty { "-" }.take(14),
                    if (row.focusCm > 0f) String.format(Locale.US, "%.0f", row.focusCm) else "inf",
                    row.afPct, row.sharpPct, row.unknownPct,
                    if (row.timeToSharp < 0) "-" else row.timeToSharp.toString(),
                    s?.iso?.toString() ?: "-",
                    s?.let { Rules.formatTime(it.exposureNs.toDouble()) } ?: "-",
                    row.switchPct, row.pendingPct,
                    (s?.photoLens ?: "-").take(12)
                ))
            }
        }
        // Belichtung je Abstand: zeigt, wie hell die Szene war
        line()
        line("LIGHT: ISO / exposure at the first stop (12 mm) of each distance")
        for (r in results) {
            val s = r.second.firstOrNull()?.last
            line("${r.first} cm: " + (s?.let { "ISO ${it.iso} · ${Rules.formatTime(it.exposureNs.toDouble())}" } ?: "-"))
        }

        val csv = StringBuilder()
        csv.append("light,cm,set_mm,code,lens,focus_cm,af_ok_pct,sharp_pct,unknown_pct,time_to_sharp_ms,iso,exposure_ns,switching_pct,pending_pct,photo_lens,score,steep,edges,structure\n")
        for (r in results) for (row in r.second) {
            val s = row.last
            csv.append(String.format(
                Locale.US, "%s,%d,%.1f,%s,%s,%.1f,%d,%d,%d,%d,%d,%d,%d,%d,%s,%.2f,%d,%d,%.1f\n",
                if (dim) "dim" else "normal", row.cm, row.setMm, row.code, row.lensesSeen.replace(',', ';'),
                row.focusCm, row.afPct, row.sharpPct, row.unknownPct, row.timeToSharp,
                s?.iso ?: 0, s?.exposureNs ?: 0L, row.switchPct, row.pendingPct, (s?.photoLens ?: "").replace(',', ';'),
                row.score, row.steep, row.edges, row.structure
            ))
        }
        return sb.toString() to csv.toString()
    }
}
