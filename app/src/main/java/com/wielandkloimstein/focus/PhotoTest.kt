package com.wielandkloimstein.focus

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Build 55: Foto-Stichprobe. Wie die Messfahrt (NearTest), aber mit echten Testfotos: Je Zoomstufe und Abstand löst die App
 * selbst aus, liest aus der gespeicherten JPEG-Datei Auflösung, Dateigröße, EXIF-Kennung (Foto-Linse) und ein Schärfemaß
 * der Bildmitte und löscht die Testfotos danach wieder (nur die, die dieser Test selbst gemacht hat).
 * Prüft die Annahmen hinter den Anzeigen: Foto-Linse, echte MP, Schärfe. Alles auf dem UI-Thread, Dateianalyse im Hintergrund.
 */
class PhotoTest(private val host: Host) {

    class State(
        val mm: Float,
        val viewLens: String,
        val photoLens: String,
        val switching: Boolean,
        val twoXPending: Boolean,
        val af: Int,
        val focusCm: Float,
        val shownMp: Float
    )

    class Facts(
        val w: Int,
        val h: Int,
        val kb: Int,
        val note: String,
        val steep: Int,
        val edges: Int,
        val score: Float,
        val structure: Float,
        val sharp: Int
    )

    interface Host {
        fun setMm(mm: Float)
        fun ask(distanceCm: Int, number: Int, total: Int, answer: (NearTest.Answer) -> Unit)
        fun state(): State?
        /** Auslösen wie ein Tipp; true nur, wenn die Aufnahme gestartet wurde (sonst nichts getan) */
        fun fire(): Boolean
        fun pendingSaves(): Int
        fun analyze(uri: Uri, done: (Facts?) -> Unit)
        /** Löscht die Dateien (JPEG und DNG) der genannten Namen; Ergebnis: Anzahl gelöschter Dateien */
        fun delete(names: List<String>): Int
        fun buildInfo(): String
        fun finished(report: String, csv: String)
    }

    private class Row(
        val cm: Int,
        val setMm: Float,
        val ready: Boolean,
        val state: State?,
        val name: String,
        val facts: Facts?,
        val quick: Boolean = false
    ) {
        val mp: Float get() = facts?.let { it.w * it.h / 1_000_000f } ?: 0f
        val photoLensId: String get() = Regex("photo lens (\\S+) (\\S+)").find(facts?.note ?: "")?.groupValues?.get(1) ?: ""
        val photoLensRole: String get() = Regex("photo lens (\\S+) (\\S+)").find(facts?.note ?: "")?.groupValues?.get(2) ?: ""
        val viewLensId: String get() = state?.viewLens?.substringBefore(' ') ?: ""
        val code: Char get() = when {
            facts == null -> '-'
            facts.sharp == SharpnessMeter.SHARP -> 'S'
            facts.sharp == SharpnessMeter.UNSHARP -> 'u'
            else -> '?'
        }
    }

    companion object {
        // Build 57: „q“ = Schnellschuss direkt nach dem Zoomsprung, solange der 2×-Ausschnitt noch nicht aktiv ist
        val STOPS = floatArrayOf(12.4f, 24.4f, 70f, 49f, 70f, 110f, 160f, 220f, 220f, 730f)
        val QUICK = booleanArrayOf(false, false, true, false, false, false, false, true, false, false)
        const val QUICK_SETTLE_MS = 300L
        val DISTANCES = intArrayOf(100, 30, 10, 5)
        const val SETTLE_MS = 2500L
        const val READY_MAX_MS = 3000L
        const val FIRE_MAX_MS = 3000L
        const val SAVE_MAX_MS = 8000L
        const val PENDING_MAX_MS = 10000L
    }

    private val ui = Handler(Looper.getMainLooper())
    private val rows = mutableListOf<Row>()
    private val taken = mutableListOf<String>()
    private var distIdx = -1
    private var stopIdx = -1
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
        nextDistance()
    }

    fun abort(reason: String) {
        if (!running) return
        note = "aborted: $reason"
        finish()
    }

    /** Aus MainActivity.onPhotoSaved: die gespeicherte JPEG-Datei dieser Aufnahme */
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

    private fun nextDistance() {
        if (!running) return
        distIdx++
        if (distIdx >= DISTANCES.size) { finish(); return }
        bannerText = "PHOTO TEST · waiting for you · ${DISTANCES[distIdx]} cm"
        host.ask(DISTANCES[distIdx], distIdx + 1, DISTANCES.size) { a ->
            if (!running) return@ask
            when (a) {
                NearTest.Answer.STOP -> { note = "stopped by user"; finish() }
                NearTest.Answer.SKIP -> nextDistance()
                NearTest.Answer.READY -> countdown(3)
            }
        }
    }

    private fun countdown(n: Int) {
        if (!running) return
        if (n == 0) { beginSweep(); return }
        bannerText = "PHOTO TEST · ${DISTANCES[distIdx]} cm · hold still · starts in $n"
        ui.postDelayed({ countdown(n - 1) }, 1000L)
    }

    private fun beginSweep() {
        stopIdx = -1
        bannerText = "PHOTO TEST · ${DISTANCES[distIdx]} cm · getting ready"
        host.setMm(STOPS[0])
        ui.postDelayed({ nextStop() }, 2500L)
    }

    private fun nextStop() {
        if (!running) return
        stopIdx++
        if (stopIdx >= STOPS.size) { endDistance(); return }
        val mm = STOPS[stopIdx]
        host.setMm(mm)
        bannerText = "PHOTO TEST · ${DISTANCES[distIdx]} cm · ${mm.toInt()} mm · ${stopIdx + 1}/${STOPS.size} · don't move"
        if (QUICK[stopIdx]) {
            ui.postDelayed({
                if (!running) return@postDelayed
                shootNow(mm, host.state()?.let { !it.switching && !it.twoXPending } ?: false)
            }, QUICK_SETTLE_MS)
            return
        }
        ui.postDelayed({
            if (!running) return@postDelayed
            waitUntil(READY_MAX_MS, { host.state()?.let { !it.switching && !it.twoXPending } ?: false }) { ready ->
                shootNow(mm, ready)
            }
        }, SETTLE_MS)
    }

    private fun mkRow(mm: Float, ready: Boolean, st: State?, name: String, facts: Facts?) =
        Row(DISTANCES[distIdx], mm, ready, st, name, facts, QUICK[stopIdx])

    private fun shootNow(mm: Float, ready: Boolean) {
        val st = host.state()
        savedUri = null
        savedName = ""
        awaiting = true
        waitUntil(FIRE_MAX_MS, { host.fire() }) { fired ->
            if (!fired) {
                awaiting = false
                rows += mkRow(mm, ready, st, "", null)
                nextStop()
                return@waitUntil
            }
            waitUntil(SAVE_MAX_MS, { savedUri != null }) { saved ->
                awaiting = false
                val uri = savedUri
                if (!saved || uri == null) {
                    rows += mkRow(mm, ready, st, "", null)
                    waitPending { nextStop() }
                    return@waitUntil
                }
                taken += savedName
                host.analyze(uri) { facts ->
                    rows += mkRow(mm, ready, st, savedName, facts)
                    waitPending { nextStop() }
                }
            }
        }
    }

    /** Warten, bis alle Speichervorgänge (auch das DNG) fertig sind */
    private fun waitPending(then: () -> Unit) {
        waitUntil(PENDING_MAX_MS, { host.pendingSaves() == 0 }) { then() }
    }

    private fun endDistance() {
        waitPending {
            deleted += host.delete(taken.toList())
            taken.clear()
            nextDistance()
        }
    }

    private fun finish() {
        if (finishedFlag) return
        finishedFlag = true
        awaiting = false
        // laufende Abläufe beenden, dann aufräumen und berichten
        running = false
        ui.removeCallbacksAndMessages(null)
        val start = SystemClock.uptimeMillis()
        val r = object : Runnable {
            override fun run() {
                if (host.pendingSaves() > 0 && SystemClock.uptimeMillis() - start < PENDING_MAX_MS) {
                    ui.postDelayed(this, 200L)
                    return
                }
                deleted += host.delete(taken.toList())
                taken.clear()
                val (txt, csv) = buildReport()
                host.finished(txt, csv)
            }
        }
        r.run()
    }

    // ---------- Bericht ----------

    private fun stopLabel(i: Int) = mmLabel(STOPS[i]) + (if (QUICK[i]) "q" else "")
    private fun mmLabel(mm: Float) = if (mm < 100f) String.format(Locale.US, "%.1f", mm) else mm.toInt().toString()
    private fun mpText(mp: Float) = if (mp <= 0f) "-" else if (mp >= 2f) String.format(Locale.US, "%.1f", mp) else String.format(Locale.US, "%.2f", mp)

    /** Anzeige gegen echtes Foto: „ok“ bei höchstens 15 % Abweichung, sonst „!!“ */
    private fun check(r: Row): String {
        val st = r.state ?: return "-"
        if (r.facts == null) return "-"
        val real = r.mp
        val shown = st.shownMp
        return if (abs(real - shown) <= 0.15f * maxOf(real, shown) + 0.02f) "ok" else "!!"
    }

    private fun buildReport(): Pair<String, String> {
        val sb = StringBuilder()
        fun line(s: String = "") { sb.append(s).append('\n') }
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        line("Photo measurement · ${host.buildInfo()} · $date")
        if (note.isNotEmpty()) line("Note: $note")
        line("Method: zoom jump to each stop, wait 2.5 s, wait until no lens switch / 2x crop pending (max 3 s), then one real photo; stops marked q are quick shots 0.3 s after the jump (2x crop still pending); JPEG analysed (size, EXIF note, centre 256 px sharpness), test files deleted afterwards ($deleted files).")
        line("Code: S sharp, u unsharp, ? no structure, - no photo. Lens: * = photo lens differs from viewfinder lens. 'wait' = not ready when the photo was taken.")
        line()
        val dists = rows.map { it.cm }.distinct()
        fun cell(cm: Int, i: Int): Row? = rows.filter { it.cm == cm }.getOrNull(i)
        line("MEGAPIXELS of the saved JPEG (rows: zoom mm, columns: distance cm)")
        line(String.format(Locale.US, "%-7s", "mm") + dists.joinToString("") { String.format(Locale.US, "%7d", it) })
        for (i in STOPS.indices) line(String.format(Locale.US, "%-7s", stopLabel(i)) + dists.joinToString("") { String.format(Locale.US, "%7s", cell(it, i)?.let { r -> mpText(r.mp) } ?: " ") })
        line()
        line("SHARPNESS of the saved JPEG (centre)")
        line(String.format(Locale.US, "%-7s", "mm") + dists.joinToString("") { String.format(Locale.US, "%7d", it) })
        for (i in STOPS.indices) line(String.format(Locale.US, "%-7s", stopLabel(i)) + dists.joinToString("") { String.format(Locale.US, "%7s", cell(it, i)?.code?.toString() ?: " ") })
        line()
        val checked = rows.filter { it.facts != null && it.state != null }
        val bad = checked.filter { check(it) == "!!" }
        line("DISPLAY CHECK: shown MP vs real MP of the saved JPEG (±15 %): ${checked.size - bad.size} of ${checked.size} match")
        for (r in bad) line("  MISMATCH ${r.cm} cm · ${mmLabel(r.setMm)}${if (r.quick) "q" else ""} mm: shown ${mpText(r.state!!.shownMp)} MP, real ${mpText(r.mp)} MP, photo lens ${r.photoLensId} ${r.photoLensRole}")
        line()
        line("PHOTO LENS from EXIF (id role; * = differs from viewfinder lens)")
        for (cm in dists) {
            line("$cm cm: " + STOPS.indices.joinToString(" | ") { i ->
                val r = cell(cm, i)
                stopLabel(i) + "=" + (if (r == null || r.photoLensId.isEmpty()) "-" else r.photoLensId + " " + r.photoLensRole + (if (r.viewLensId.isNotEmpty() && r.viewLensId != r.photoLensId) "*" else ""))
            })
        }
        line()
        line("DETAIL per distance")
        for (cm in dists) {
            line()
            line("$cm cm")
            line(String.format(Locale.US, "%-6s %-4s %6s %6s %-4s %-11s %6s %-16s %-14s %-5s %4s %5s %7s %6s", "mm", "code", "MP", "shown", "chk", "w×h", "KB", "viewfinder", "photo lens", "wait", "AF", "focus", "steep/e", "score"))
            for (r in rows.filter { it.cm == cm }) {
                val f = r.facts
                line(String.format(
                    Locale.US, "%-6s %-4s %6s %6s %-4s %-11s %6s %-16s %-14s %-5s %4s %5s %7s %6s",
                    (if (r.quick) mmLabel(r.setMm) + "q" else mmLabel(r.setMm)), r.code.toString(), mpText(r.mp),
                    r.state?.let { mpText(it.shownMp) } ?: "-", check(r),
                    if (f == null) "-" else "${f.w}×${f.h}",
                    f?.kb?.toString() ?: "-",
                    (r.state?.viewLens ?: "-").take(16),
                    (if (r.photoLensId.isEmpty()) "-" else r.photoLensId + " " + r.photoLensRole).take(14),
                    if (r.quick) "quick" else if (r.ready) "" else "wait",
                    r.state?.af?.toString() ?: "-",
                    r.state?.let { if (it.focusCm > 0f) String.format(Locale.US, "%.0f", it.focusCm) else "inf" } ?: "-",
                    if (f == null) "-" else "${f.steep}/${f.edges}",
                    if (f == null) "-" else String.format(Locale.US, "%.1f", f.score)
                ))
            }
        }
        line()
        line("EXIF notes (as written by the app)")
        for (r in rows) r.facts?.let { line("${r.cm} cm · ${mmLabel(r.setMm)} mm · ${it.note}") }

        val csv = StringBuilder()
        csv.append("cm,set_mm,quick,shown_mp,ready,code,mp,width,height,kb,viewfinder_lens,photo_lens_id,photo_lens_role,af,focus_cm,steep,edges,score,structure\n")
        for (r in rows) {
            val f = r.facts
            csv.append(String.format(
                Locale.US, "%d,%.1f,%s,%.3f,%s,%s,%.3f,%d,%d,%d,%s,%s,%s,%s,%.1f,%d,%d,%.2f,%.1f\n",
                r.cm, r.setMm, if (r.quick) "yes" else "no", r.state?.shownMp ?: 0f, if (r.ready) "yes" else "no", r.code, r.mp, f?.w ?: 0, f?.h ?: 0, f?.kb ?: 0,
                (r.state?.viewLens ?: "").replace(',', ';'), r.photoLensId, r.photoLensRole.replace(',', ';'),
                r.state?.af?.toString() ?: "", r.state?.focusCm ?: 0f,
                f?.steep ?: 0, f?.edges ?: 0, f?.score ?: 0f, f?.structure ?: 0f
            ))
        }
        return sb.toString() to csv.toString()
    }
}
