package com.wielandkloimstein.focus

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.PathMeasure
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zeichnet die Bedienzone und das, was auf dem Sucherbild liegen darf
 * (Fokus-Ring, Belichtungsrahmen). Alle Maße in Figma-Einheiten (E), siehe Spezifikation 3.1.
 */
class CameraOverlay(context: Context) : View(context), OverlayAccessibility.Source {

    interface Callbacks {
        fun onImageRect(px: RectF)
        fun onZoom(ratio: Float, byUser: Boolean)
        fun onEv(ev: Float)
        fun onShutter()
        fun onFocus(nx: Float, ny: Float)
        fun onHistogramToggle(active: Boolean)
        fun onSettings()
        /** AF-Lock an (true) oder aus (false); Ergebnis: ob es geklappt hat */
        fun onAfLock(lock: Boolean): Boolean
        /** Tipp aufs Vorschaubild: zuletzt gemachtes Foto in der Standard-Foto-App öffnen */
        fun onOpenGallery()
    }

    var callbacks: Callbacks? = null
    /** Selbsttest: fängt alle Berührungen ab (Berührung = Abbruch des Tests) */
    var touchInterceptor: (() -> Unit)? = null

    // ---------- Zustand ----------
    var ratio = 1f
        private set
    var ev = 0f
        private set
    var histActive = false
        private set
    var busy = false
        set(v) { field = v; invalidate() }
    var frameInfo: CameraController.FrameInfo? = null
        set(v) {
            field = v
            if (v != null) {
                shownTime.offer(Rules.formatTime(v.exposureNs.toDouble()))
                shownIso.offer("ISO ${Rules.roundIso(v.iso)}")
            }
            invalidate()
        }
    private val shownTime = SteadyLabel()
    private val shownIso = SteadyLabel()

    /** Zeigt einen neuen Wert erst, wenn er 0,4 s lang gleich bleibt. */
    private class SteadyLabel {
        var shown: String? = null
        private var candidate: String? = null
        private var since = 0L
        fun offer(v: String) {
            val now = SystemClock.uptimeMillis()
            if (shown == null || v == shown) { shown = v; candidate = null; return }
            if (v != candidate) { candidate = v; since = now; return }
            if (now - since >= 400L) { shown = v; candidate = null }
        }
    }
    var diagnose: String? = null
        set(v) { field = v; invalidate() }
    var minRatio = 0.51f
    var maxRatio = 30f
    val lensRatios = FloatArray(3) { Config.LENS_EQ[it] / Config.MAIN_EQ_MM }
    /**
     * Build 63 (✅ 2026-12-09 16:11): Solange das Foto noch nicht in voller Qualität aus der richtigen Linse käme, ist die MP-Zahl in der
     * Meldungszeile gedimmt und leuchtet beim Wechsel einmal voll auf. Der Auslöser-Ring und der Text darunter ändern sich nicht.
     */
    var optimizing = false
        set(v) {
            if (v == field) return
            field = v
            if (!v) mpGlowSince = SystemClock.uptimeMillis()
            invalidate()
        }
    /** Build 64: Nahbereich-Hinweis („Too close“) und Violett v2 an/aus (Entwicklungstests) */
    var nearHints = true
    var violetV2 = true
    private var tooCloseShown = false
    private var tooCloseSince = 0L
    private var tooCloseOffSince = 0L

    /** „Too close“: unscharf und Fokus am Nahanschlag der Foto-Linse, 0,5 s lang; geht erst nach 0,7 s ohne die Bedingung. true = noch in Bewegung (weiter zeichnen). */
    private fun updateTooClose(now: Long): Boolean {
        val cond = nearHints && sharpState == SharpnessMeter.UNSHARP && Rules.tooCloseFor(mm(), focusCmNow(), photoTwoXActive, mainHold)
        if (cond) {
            tooCloseOffSince = 0L
            if (tooCloseSince == 0L) tooCloseSince = now
            if (!tooCloseShown && now - tooCloseSince >= Config.TOO_CLOSE_ON_MS) tooCloseShown = true
        } else {
            tooCloseSince = 0L
            if (tooCloseShown) {
                if (tooCloseOffSince == 0L) tooCloseOffSince = now
                if (now - tooCloseOffSince >= Config.TOO_CLOSE_OFF_MS) { tooCloseShown = false; tooCloseOffSince = 0L }
            }
        }
        return cond != tooCloseShown
    }
    private var mpGlowSince = 0L
    private var mpAlpha = 0.85f
    private var mpTime = 0L

    // Meldungszeile (4.14): eine Meldung, die mit dem höchsten Rang gewinnt
    // Build 69: alle Meldungen weiß; die Dringlichkeit trägt das Warndreieck, nicht die Textfarbe
    private var message: String? = null          // Rang 1, kurz: Fehler beim Auslösen o. Ä.
    private var messageUntil = 0L
    private var shotMsg: String? = null          // Rang 2: Rückmeldung nach dem Auslösen
    private var shotMsgUntil = 0L
    private var status: String? = null
    private var statusUntil = 0L
    /** Farbraum der Aufnahme, als Kennzeichnung im Histogramm („P3“ oder „sRGB“) */
    var colorSpace = "sRGB"
        set(v) { if (v != field) { field = v; invalidate() } }
    private var shakeWarnRed = false
    private var histogram: FloatArray? = null   // 3 × 64 Werte 0..1
    private var clip: ByteArray? = null
    private val sparkle = Sparkle(240, 320)
    private var persistentMessage: String? = null
    private var focusX = 0f
    private var focusY = 0f
    private var focusUntil = 0L
    private var frameStart = 0L
    private var frameDuration = 0L
    private var frameRed = false
    private var pressed = false
    /** Dämpfung gegen Flackern der roten Striche (Index des Strichs → rot) */
    private val tickRed = HashMap<Int, Boolean>()

    // ---------- Geometrie ----------
    private var s = 1f            // Pixel pro E
    private var h = 1249f         // Höhe in E
    private var zy = 882f        // Zoom-Reihe: Kästchen zy−60 … zy
    private var ry = 992f        // Mitte des Auslöser-Rings
    private var msgBase = 779f   // Grundlinie der Meldungszeile
    private var zoomLabelBase = 810f
    private var blockTop = 952f
    private var blockBottom = 1152f
    private var titleMid = 36f
    private val cx = 280f
    private val img = RectF()

    override fun onSizeChanged(w: Int, hPx: Int, oldw: Int, oldh: Int) {
        s = w / Config.UNIT_WIDTH
        h = hPx / s
        val lay = Layout(h)
        img.set(lay.img)
        zy = lay.zy; ry = lay.ry; msgBase = lay.msgBase; zoomLabelBase = lay.zoomLabelBase
        blockTop = lay.blockTop; blockBottom = lay.blockBottom; titleMid = lay.titleMid
        callbacks?.onImageRect(RectF(img.left * s, img.top * s, img.right * s, img.bottom * s))
        // Zurück-Geste am Rand sperren, wo waagrecht gezogen wird: Zoom-Reihe und EV (System-UI, 21:27)
        val zoomPx = Rect(0, (boxTop() * s).toInt() - 8, w, ((zy + 8f) * s).toInt())
        val evPx = Rect(0, (evBox.top * s).toInt() - 8, (evBox.right * s).toInt(), (evBox.bottom * s).toInt() + 8)
        systemGestureExclusionRects = listOf(zoomPx, evPx)
    }

    // ---------- Farben ----------
    private val white = Color.WHITE
    private val gray = Color.rgb(0x64, 0x64, 0x64)
    // Ein Rot für Text und Striche: 8,3:1 auf Schwarz (✅ 2026-12-07: gleiches Rot, gut lesbar)
    private val red = Color.rgb(0xFF, 0x7A, 0x73)
    private val orange = Color.rgb(0xFF, 0xA7, 0x26)
    private val boxFill = Color.rgb(0x26, 0x26, 0x26)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val maskPaint = Paint()   // ohne Filter: scharfe Körner

    // ---------- Öffentliche Aktionen ----------

    fun showFocus(nx: Float, ny: Float) {
        focusX = img.left + nx * img.width()
        focusY = img.top + ny * img.height()
        focusUntil = SystemClock.uptimeMillis() + Config.FOCUS_RING_MS
        postInvalidateOnAnimation()
    }

    fun showFrame(durationMs: Long, isRed: Boolean) {
        frameStart = SystemClock.uptimeMillis()
        frameDuration = maxOf(Config.FRAME_MIN_MS, durationMs)
        frameRed = isRed
        postInvalidateOnAnimation()
    }

    fun showMessage(textValue: String, ms: Long = Config.MESSAGE_MS) {
        message = textValue
        messageUntil = SystemClock.uptimeMillis() + ms
        postInvalidateOnAnimation()
    }

    /** Zweite, ruhigere Zeile, z. B. „2 Fotos gespeichert“. */
    /** Hinweis im Histogramm-Modus, z. B. „Außerhalb: 3 % Lichter · 1 % Schatten“. */
    var clipInfo: String? = null
        set(v) { field = v; invalidate() }

    /** Anzahl Fotos, die gerade noch gespeichert werden (Ring zeigt das als laufenden Bogen). */
    var pendingSaves = 0
        set(v) { field = v; invalidate() }

    /** Rang 2: Rückmeldung nach dem Auslösen. */
    fun showShotMessage(textValue: String) {
        shotMsg = textValue
        shotMsgUntil = SystemClock.uptimeMillis() + Config.SHOT_MESSAGE_MS
        postInvalidateOnAnimation()
    }

    /** Linse, die bei diesem Zoom arbeitet (0 Ultraweit, 1 Haupt, 2 Tele); ein Wechsel löst AF-Lock. */
    private fun workingLens(): Int = Rules.lensIndexFor(mm())

    /** Build 56: Fokusentfernung (cm) aus dem Sucherbild; 0 = unbekannt oder weit */
    private fun focusCmNow(): Float = frameInfo?.let { if (it.focusDpt > 0.01f) 100f / it.focusDpt else 0f } ?: 0f

    /** Build 57: false, solange der 2×-Ausschnitt gewählt, aber noch nicht aktiv ist (Foto käme dann von der Sucher-Linse) */
    var photoTwoXActive = true
    /** Build 73: Nahhalt ab 110 mm aktiv (Foto aus dem Haupt-2×-Ausschnitt) */
    var mainHold = false
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }

    /** Build 58: KB-Brennweite der Sucher-Linse (0 = unbekannt oder 2×-Modus) */
    var viewLensEq = 0f

    /** Echte Foto-Auflösung für jetzt (MP) */
    fun shownMpNow(): Float = Rules.photoMp(mm(), focusCmNow(), photoTwoXActive, viewLensEq, mainHold)

    /** Build 64 (✅ 2026-12-09 16:20): Echte Auflösung des Fotos („12.5 MP“, „6 MP“, „0.3 MP“) immer. */
    fun mpTextNow(): String = Rules.formatMp(shownMpNow())

    /** Warnstufe Verwacklung für die aktive Brennweite: 0, 1 (prüfen), 2 (wahrscheinlich). */
    fun currentShakeLevel(): Int {
        val info = frameInfo ?: return 0
        return Rules.shakeWarnLevel(info.exposureNs.toDouble(), mm(), false)
    }

    fun clearStatus() {
        status = null
        statusUntil = 0L
        invalidate()
    }

    fun showStatus(textValue: String, ms: Long = 3500L) {
        status = textValue
        statusUntil = SystemClock.uptimeMillis() + ms
        postInvalidateOnAnimation()
    }

    /** clipData: 240 × 320, 0 = ok, 1 = Lichter, 2 = Tiefen (oder null) */
    fun setHistogram(data: FloatArray?, clipData: ByteArray?) {
        histogram = data
        clip = clipData
        invalidate()
    }


    // ---------- Vorschaubild (4.9, ✅ 2026-12-07: immer sichtbar, Einstieg in die Galerie) ----------
    private var thumb: Bitmap? = null
    private var oldThumb: Bitmap? = null
    private var thumbStart = 0L

    fun hasThumb() = thumb != null

    /** Neues Vorschaubild (schon richtig gedreht); das bisherige blendet weich über. */
    fun showThumb(b: Bitmap, animate: Boolean = true) {
        oldThumb = if (animate) thumb else null
        thumb = b
        thumbStart = if (animate) SystemClock.uptimeMillis() else 0L
        postInvalidateOnAnimation()
    }

    /** Rechte Spalte des Bedienblocks, so breit wie die linke (144): hoch 144 × 192, quer 144 × 108. */
    private fun thumbArea() = RectF(560f - Config.EDGE_E - Config.COL_W_E, blockTop, 560f - Config.EDGE_E, blockBottom)

    /** Build 56 (✅ 2026-12-09): Vorschaubild dreht mit dem Handy (Grad, Werte des Lagesensors 0/90/180/270); nur das Vorschaubild, alles andere bleibt starr */
    var thumbRotation = 0
        set(v) {
            if (v == field) return
            // Build 72: weich drehen statt springen (Config.THUMB_ROTATE_MS); Start ist der gerade gezeigte Winkel
            val now = SystemClock.uptimeMillis()
            rotFromDeg = shownThumbDeg(now)
            rotFromLayout = field
            rotStart = now
            field = v
            postInvalidateOnAnimation()
        }
    private var rotFromDeg = 0f
    private var rotFromLayout = 0
    private var rotStart = 0L

    /** Kürzester Weg von a nach b in Grad (−180..180). */
    private fun shortDelta(a: Float, b: Float): Float { var d = (b - a) % 360f; if (d > 180f) d -= 360f; if (d < -180f) d += 360f; return d }

    private fun rotProgress(now: Long): Float {
        if (rotStart == 0L) return 1f
        val t = ((now - rotStart) / Config.THUMB_ROTATE_MS.toFloat()).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t) // weich ein und aus
    }

    private fun shownThumbDeg(now: Long): Float {
        val p = rotProgress(now)
        return rotFromDeg + shortDelta(rotFromDeg, thumbRotation.toFloat()) * p
    }

    private fun thumbSideways() = thumbRotation == 90 || thumbRotation == 270

    /** Maßstab, mit dem das Bitmap bei Lage rot in den Platz passt. */
    private fun thumbScale(b: Bitmap, rot: Int): Float {
        val area = thumbArea()
        val side = rot == 90 || rot == 270
        val bw = if (side) b.height else b.width
        val bh = if (side) b.width else b.height
        return minOf(area.width() / bw, area.height() / bh)
    }

    private fun thumbRect(b: Bitmap): RectF {
        val area = thumbArea()
        val bw = if (thumbSideways()) b.height else b.width
        val bh = if (thumbSideways()) b.width else b.height
        val k = minOf(area.width() / bw, area.height() / bh)
        val w = bw * k
        val hh = bh * k
        val top = area.centerY() - hh / 2f
        val left = area.centerX() - w / 2f
        return RectF(left, top, left + w, top + hh)
    }

    /** Sichtbarer Bereich des Vorschaubilds (E), oder null. */
    private fun thumbClip(): RectF? = thumb?.let { thumbRect(it) }

    private val thumbPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /** Bitmap in das (ggf. gedrehte) Rechteck zeichnen: Inhalt um -Lage gedreht, damit er für den Nutzer aufrecht steht */
    private fun drawThumbBitmap(canvas: Canvas, b: Bitmap, r: RectF) {
        val now = SystemClock.uptimeMillis()
        val p = rotProgress(now)
        if (p < 1f) {
            // Während der Drehung: Winkel und Größe gleiten von der alten zur neuen Lage
            val deg = shownThumbDeg(now)
            val k = thumbScale(b, rotFromLayout) + (thumbScale(b, thumbRotation) - thumbScale(b, rotFromLayout)) * p
            val area = thumbArea()
            val cw = b.width * k
            val ch = b.height * k
            canvas.save()
            canvas.rotate(-deg, area.centerX(), area.centerY())
            canvas.drawBitmap(b, null, RectF(area.centerX() - cw / 2f, area.centerY() - ch / 2f, area.centerX() + cw / 2f, area.centerY() + ch / 2f), thumbPaint)
            canvas.restore()
            return
        }
        if (thumbRotation == 0) { canvas.drawBitmap(b, null, r, thumbPaint); return }
        val cxr = r.centerX()
        val cyr = r.centerY()
        val dw = if (thumbSideways()) r.height() else r.width()
        val dh = if (thumbSideways()) r.width() else r.height()
        canvas.save()
        canvas.rotate(-thumbRotation.toFloat(), cxr, cyr)
        canvas.drawBitmap(b, null, RectF(cxr - dw / 2f, cyr - dh / 2f, cxr + dw / 2f, cyr + dh / 2f), thumbPaint)
        canvas.restore()
    }

    private fun drawThumb(canvas: Canvas, now: Long): Boolean {
        val b = thumb ?: return false
        val t = if (thumbStart == 0L) 1f else ((now - thumbStart) / Config.THUMB_IN_MS.toFloat()).coerceIn(0f, 1f)
        val old = oldThumb
        if (old != null && t < 1f) {
            thumbPaint.alpha = 255
            drawThumbBitmap(canvas, old, thumbRect(old))
        }
        val r = thumbRect(b)
        if (old == null && t < 1f) {
            fill.color = Color.BLACK
            canvas.drawRect(r, fill)
        }
        thumbPaint.alpha = (t * 255).toInt()
        drawThumbBitmap(canvas, b, r)
        thumbPaint.alpha = 255
        if (t >= 1f) oldThumb = null
        return t < 1f || rotProgress(SystemClock.uptimeMillis()) < 1f
    }

    fun setPersistentMessage(textValue: String?) {
        persistentMessage = textValue
        invalidate()
    }

    fun mm() = ratio * Config.MAIN_EQ_MM

    // ---------- Zeichnen ----------

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.scale(s, s)
        val now = SystemClock.uptimeMillis()
        var animating = false
        checkHistogramTimeout(now)

        val c = clip
        if (histActive && c != null) {
            // Glitzer: zufällige Körner, rieseln laufend neu (kein Pulsieren)
            sparkle.update(c, now)
            maskPaint.alpha = 230
            canvas.drawBitmap(sparkle.bitmap, null, img, maskPaint)
            animating = true
        }
        drawFrame(canvas, now).also { if (it) animating = true }
        if (afLocked || now < focusUntil) {
            if (drawFocusEdges(canvas, now, if (afLocked) lockX else focusX, if (afLocked) lockY else focusY)) animating = true
        }
        if (afLocked) drawLockMarker(canvas)
        else if (now < focusUntil) {
            line.color = white
            line.strokeWidth = 2f
            line.pathEffect = null
            canvas.drawCircle(focusX, focusY, Config.FOCUS_RING_DP * resources.displayMetrics.density / s / 2f, line)
            animating = true
        }

        drawZoom(canvas)
        if (drawTitleBar(canvas, now)) animating = true
        drawHistogramBox(canvas)
        drawEv(canvas)
        drawAfLock(canvas)
        drawSettings(canvas)
        if (drawRing(canvas, now)) animating = true
        if (drawThumb(canvas, now)) animating = true

        // Meldungszeile (4.14): eine Meldung, die mit dem höchsten Rang gewinnt
        if (now < messageUntil || now < statusUntil || now < shotMsgUntil) animating = true
        if (updateTooClose(now)) animating = true
        val line1: String?
        val color1: Int
        val grayText = Color.rgb(0x9E, 0x9E, 0x9E)
        var withMp = true
        when {
            persistentMessage != null -> { line1 = persistentMessage; color1 = white; withMp = false }                       // 1 Fehler
            now < messageUntil && message != null -> { line1 = message; color1 = white; withMp = false }
            now < shotMsgUntil && shotMsg != null -> { line1 = shotMsg; color1 = white } // 2
            tooCloseShown -> { line1 = "Too close · min " + Rules.formatCm(Rules.nearLimitCm(mm(), photoTwoXActive, mainHold)); color1 = white } // 3 Build 64
            histActive && clipInfo != null -> { line1 = clipInfo; color1 = white }                         // 5 Clipping
            now < statusUntil && status != null -> { line1 = status; color1 = grayText }                   // 6 Speichern
            else -> { line1 = null; color1 = white }                                                       // 7 Ruhe: nur die MP-Zahl (Build 64: immer)
        }
        // TalkBack: Meldungen der Ränge 1–3 vorlesen, sobald sie erscheinen
        val urgent = if (line1 != null && line1 != clipInfo && !(now < statusUntil && line1 == status)) line1 else null
        if (urgent != lastAnnounced) { lastAnnounced = urgent; if (urgent != null) post { a11y.announce(urgent) } }
        // Build 62: Zeile mit zwei Teilen: links Meldung, rechts echte Foto-Größe (nur unter 8 MP, neutral weiß)
        var mp = if (withMp) mpTextNow() else null
        statusLine = listOfNotNull(line1, mp).joinToString(" · ")
        if (line1 != null || mp != null) {
            text.textAlign = Paint.Align.LEFT
            val sepStr = " · "
            fun widthAt(sz: Float, m: String?): Float {
                text.textSize = sz
                return (line1?.let { text.measureText(it) } ?: 0f) + (if (line1 != null && m != null) text.measureText(sepStr) else 0f) +
                    (m?.let { text.measureText(it) } ?: 0f)
            }
            // nicht in das Label „Zoom“ links laufen: höchstens 560 − 2 × 72 breit; erst Schrift stufenweise kleiner, dann MP weglassen
            var sz = 22f
            var fitted = false
            for (m in listOf(mp, null)) {
                for (cand in floatArrayOf(22f, 20f, 18f)) {
                    if (widthAt(cand, m) <= 416f) { sz = cand; mp = m; fitted = true; break }
                }
                if (fitted) break
            }
            if (!fitted) { val w = widthAt(18f, null); sz = 18f * 416f / w; mp = null }
            val total = widthAt(sz, mp)
            var x = cx - total / 2f
            text.textSize = sz
            if (line1 != null) {
                text.color = color1
                canvas.drawText(line1, x, msgBase, text)
                x += text.measureText(line1)
                if (mp != null) {
                    text.color = grayText
                    canvas.drawText(sepStr, x, msgBase, text)
                    x += text.measureText(sepStr)
                }
            }
            if (mp != null) {
                // gedimmt (40 %), solange die Auflösung noch verbessert wird; danach leuchtet die neue Zahl einmal voll auf (1 s) und beruhigt sich auf 85 %
                val dtM = (now - mpTime).coerceIn(0L, 60L)
                mpTime = now
                val tgt = if (optimizing) 0.4f else 0.85f
                mpAlpha += (tgt - mpAlpha) * (dtM / 120f).coerceAtMost(1f)
                if (abs(tgt - mpAlpha) < 0.01f) mpAlpha = tgt
                val g = ((now - mpGlowSince) / Config.MP_GLOW_MS.toFloat()).coerceIn(0f, 1f)
                val glowing = !optimizing && mpGlowSince > 0L && g < 1f
                val a = if (glowing) 1f - 0.15f * g else mpAlpha
                text.color = Color.argb((a * 255).toInt(), 255, 255, 255)
                if (glowing) text.setShadowLayer(10f * (1f - g), 0f, 0f, Color.WHITE)
                canvas.drawText(mp, x, msgBase, text)
                text.clearShadowLayer()
                if (glowing || abs(tgt - mpAlpha) > 0.01f) animating = true
            }
        }
        diagnose?.let { d ->
            // in Zeilen umbrechen (an „ · “), dunkel hinterlegt, damit lesbar
            text.textSize = 13f
            text.textAlign = Paint.Align.LEFT
            val parts = d.split(" · ")
            val lines = mutableListOf<String>()
            var cur = ""
            for (p in parts) {
                val next = if (cur.isEmpty()) p else "$cur · $p"
                if (text.measureText(next) > 530f && cur.isNotEmpty()) { lines += cur; cur = p } else cur = next
            }
            if (cur.isNotEmpty()) lines += cur
            fill.color = Color.argb(160, 0, 0, 0)
            canvas.drawRect(img.left, img.top, img.right, img.top + 8f + 17f * lines.size, fill)
            text.color = Color.rgb(0xDD, 0xDD, 0xDD)
            for ((i, l) in lines.withIndex()) canvas.drawText(l, img.left + 8f, img.top + 18f + 17f * i, text)
        }
        canvas.restore()
        if (animating) postInvalidateOnAnimation()
    }

    private fun drawFrame(canvas: Canvas, now: Long): Boolean {
        val elapsed = now - frameStart
        if (frameDuration <= 0 || elapsed > frameDuration) return false
        line.pathEffect = null
        line.strokeWidth = 7f
        line.color = if (frameRed) red else Color.argb(217, 255, 255, 255)
        val r = RectF(img.left + 3.5f, img.top + 3.5f, img.right - 3.5f, img.bottom - 3.5f)
        if (frameDuration < Config.FRAME_SHRINK_FROM_MS) {
            canvas.drawRect(r, line)
        } else {
            // ab Mitte oben im Uhrzeigersinn, Rest der Zeit als Rest des Rahmens
            val p = Path()
            p.moveTo(r.centerX(), r.top)
            p.lineTo(r.right, r.top); p.lineTo(r.right, r.bottom)
            p.lineTo(r.left, r.bottom); p.lineTo(r.left, r.top); p.lineTo(r.centerX(), r.top)
            val pm = PathMeasure(p, false)
            val len = pm.length
            val seg = Path()
            pm.getSegment(len * elapsed / frameDuration, len, seg, true)
            canvas.drawPath(seg, line)
        }
        return true
    }

    private fun log2(v: Float) = (ln(v.toDouble()) / ln(2.0)).toFloat()

    /** Walze: Lage eines Werts f (mm) beim aktuellen Zoom. */
    private fun walzeAngle(fMm: Float): Float = (0.8f * log2(fMm / mm())).coerceIn(-(PI / 2).toFloat(), (PI / 2).toFloat())
    private fun walzeX(fMm: Float): Float = cx + 250f * sin(walzeAngle(fMm))

    private class Box(val index: Int, val label: Int, val width: Float, var x: Float, var alpha: Float, var docked: Boolean = false)

    private fun onLensIndex(): Int {
        for (i in lensRatios.indices) {
            if (abs(log2(ratio / effectiveLensRatio(i))) < 0.003f) return i
        }
        return -1
    }

    private fun effectiveLensRatio(i: Int) = if (i == 0) maxOf(minRatio, lensRatios[0]) else lensRatios[i]

    private fun boxWidth(i: Int) = 48f   // Raster 21:32: durch 4 teilbar

    /**
     * Linsenkästchen (✅ 2026-12-07): alle Linsen immer sichtbar, an den Rändern angedockt
     * (links ab x 21, rechts bis x 542, Abstand 11 E). Nur die Linse, auf der der Zoom genau steht,
     * wird zur großen Zahl in der Mitte.
     */
    private fun boxes(): List<Box> {
        val onLens = onLensIndex()
        val all = (0..2).filter { it != onLens }.map {
            Box(it, Config.LENS_LABEL[it], boxWidth(it), walzeX(effectiveLensRatio(it) * Config.MAIN_EQ_MM), 1f)
        }
        val left = all.filter { it.x < cx }.sortedBy { it.index }
        val right = all.filter { it.x >= cx }.sortedBy { it.index }
        fun gap(a: Box, b: Box) = a.width / 2 + 12f + b.width / 2
        // links: äußerste auf x 21 (linke Kante), die weiteren rechts daneben
        val leftSlots = FloatArray(left.size)
        for (i in left.indices) leftSlots[i] = if (i == 0) Config.EDGE_E + left[0].width / 2 else leftSlots[i - 1] + gap(left[i - 1], left[i])
        for (i in left.indices.reversed()) {
            val b = left[i]
            if (b.x <= leftSlots[i]) { b.x = leftSlots[i]; b.docked = true }
            if (i < left.size - 1) {
                val limit = left[i + 1].x - gap(left[i + 1], b)
                if (b.x > limit) { b.x = limit; b.docked = left[i + 1].docked }
            }
        }
        // rechts: äußerste bündig mit x 542, die weiteren links daneben
        val rightSlots = FloatArray(right.size)
        for (i in right.indices.reversed()) {
            rightSlots[i] = if (i == right.size - 1) 560f - Config.EDGE_E - right[i].width / 2 else rightSlots[i + 1] - gap(right[i + 1], right[i])
        }
        for (i in right.indices) {
            val b = right[i]
            if (b.x >= rightSlots[i]) { b.x = rightSlots[i]; b.docked = true }
            if (i > 0) {
                val limit = right[i - 1].x + gap(right[i - 1], b)
                if (b.x < limit) { b.x = limit; b.docked = right[i - 1].docked }
            }
        }
        return all
    }

    private fun boxTop() = zy - Config.BOX_H_E

    private fun drawZoom(canvas: Canvas) {
        val bx = boxes()
        val onLens = onLensIndex()
        val maxMm = maxRatio * Config.MAIN_EQ_MM
        val ticks = mutableListOf<Float>()
        var k = 0
        while (true) {
            val f = 12f * 2f.pow(k / 4f)
            if (f > maxMm * 1.0001f) break
            ticks += f
            k++
        }
        ticks += maxMm
        var leftLimit = Config.EDGE_E
        var rightLimit = 560f - Config.EDGE_E
        for (b in bx) {
            if (!b.docked) continue
            if (b.x < cx) leftLimit = maxOf(leftLimit, b.x + b.width / 2 + 5f)
            else rightLimit = minOf(rightLimit, b.x - b.width / 2 - 5f)
        }
        // ✅ 2026-12-09 18:58: Striche weiß, im Bereich mit wahrscheinlicher Verwacklung im hellen Warn-Rot (wie Warndreieck, Warnton,
        // roter Rahmen); nie gestrichelt, kein Grau, kein Blinken. Crop zeigt nur die MP-Zahl.
        val info = frameInfo
        line.strokeWidth = 1.2f
        line.pathEffect = null
        for ((ti, f) in ticks.withIndex()) {
            val a = walzeAngle(f)
            if (abs(a) > 1.48f) continue
            val x = cx + 250f * sin(a)
            if (x <= leftLimit || x >= rightLimit) continue
            if (bx.any { abs(x - it.x) < it.width / 2 + 5f }) continue
            if (onLens >= 0 && abs(x - cx) < 44f) continue
            val alpha = if (abs(a) > 1.2f) 1f - (abs(a) - 1.2f) / (1.48f - 1.2f) * 0.55f else 1f
            val isRed = info != null && Rules.tickShakeRed(info.exposureNs.toDouble(), info.aperture, mm(), f, tickRed[ti] == true)
            tickRed[ti] = isRed
            line.color = if (isRed) red else white
            line.alpha = (alpha * 255).toInt()
            canvas.drawLine(x, boxTop() + 3f, x, zy - 3f, line)
        }
        line.alpha = 255
        line.pathEffect = null

        for (b in bx) {
            val r = RectF(b.x - b.width / 2, boxTop(), b.x + b.width / 2, zy)
            fill.color = boxFill
            canvas.drawRoundRect(r, 4f, 4f, fill)
            text.color = white
            text.textAlign = Paint.Align.CENTER
            text.textSize = 22f
            canvas.drawText(b.label.toString(), b.x, zy - 26f, text)
            text.textSize = 13f
            canvas.drawText("mm", b.x, zy - 9f, text)
        }
        if (onLens >= 0) {
            text.color = white
            text.textAlign = Paint.Align.CENTER
            text.textSize = 44f
            canvas.drawText(Config.LENS_LABEL[onLens].toString(), cx, zy - 20f, text)
            text.textSize = 13f
            canvas.drawText("mm", cx, zy - 3f, text)
        }

        // Label „Zoom“ (✅ 2026-12-07) und Zeiger: Spitze an der Oberkante der Striche,
        // nur sichtbar, wenn darunter Striche oder Leerraum sind (nicht über Kästchen oder großer Zahl)
        text.color = white
        text.textAlign = Paint.Align.LEFT
        text.textSize = 15f
        canvas.drawText("Zoom", Config.EDGE_E, zoomLabelBase, text)
        val covered = onLens >= 0 || bx.any { abs(cx - it.x) < it.width / 2 + 2f }
        if (!covered) {
            fill.color = white
            val tip = boxTop() - 2f
            canvas.drawPath(Path().apply { moveTo(cx - 6.5f, tip - 10f); lineTo(cx + 6.5f, tip - 10f); lineTo(cx, tip); close() }, fill)
        }
    }

    // ---------- Auslöser-Ring (4.5, Build B) ----------
    // Der Ring zeigt, ab wann wieder ausgelöst werden kann: beim Auslösen leert er sich auf 80 % (bei langen
    // Zeiten weniger) und füllt sich ruhig, bis die Kamera bereit ist. In der Fläche läuft der Schlitzverschluss.
    private var ringStart = 0L        // 0 = voll, bereit
    private var ringFrom = 1f
    private var ringExpectMs = 0L
    private var ringReadyAt = 0L
    private var ringReadyValue = 1f
    private var shutterStart = 0L
    private var shutterExpNs = 0L
    private var shutterSkewNs = 0L
    /** Richtung der Sensor-Auslese auf dem Bildschirm (Grad, 0 = von oben nach unten) */
    var readoutAngle = 90f

    /** Beim Auslösen: Ring leeren, Verschluss starten */
    fun startShot(exposureNs: Long, skewNs: Long) {
        val now = SystemClock.uptimeMillis()
        val skew = if (skewNs > 0) skewNs else Config.SKEW_FALLBACK_NS
        val expect = (exposureNs + skew) / 1_000_000 + 150L
        ringStart = now
        ringExpectMs = expect
        ringFrom = if (expect <= Config.RING_FILL_SHORT_MS) Config.RING_FILL_FROM
            else (Config.RING_FILL_FROM * Config.RING_FILL_SHORT_MS / expect).coerceAtLeast(0.05f)
        ringReadyAt = 0L
        shutterStart = now
        shutterDrawn = false
        shutterExpNs = exposureNs.coerceAtLeast(1L)
        shutterSkewNs = skew
        invalidate()
    }

    /** Kamera wieder bereit: Rest ruhig auffüllen */
    fun ringReady() {
        if (ringStart == 0L || ringReadyAt != 0L) return
        val now = SystemClock.uptimeMillis()
        ringReadyValue = ringValue(now)
        ringReadyAt = now
        invalidate()
    }

    private fun ringValue(now: Long): Float {
        if (ringStart == 0L) return 1f
        if (ringReadyAt != 0L) {
            val t = ((now - ringReadyAt).toFloat() / Config.RING_FILL_END_MS).coerceIn(0f, 1f)
            val e = 1f - (1f - t) * (1f - t)
            if (t >= 1f) { ringStart = 0L; return 1f }
            return ringReadyValue + (1f - ringReadyValue) * e
        }
        // noch nicht bereit: gleichmäßig bis kurz vor voll, dann warten
        val t = ((now - ringStart).toFloat() / ringExpectMs).coerceIn(0f, 1f)
        return ringFrom + (0.96f - ringFrom) * t
    }

    /** ✅ 17:56 Volle Echtzeit: Abspieldauer = Auslesezeit + Belichtungszeit. */
    private fun shutterDurationMs(): Long = maxOf(1L, (shutterExpNs + shutterSkewNs) / 1_000_000)
    /** Kurze Zeiten liegen unter einem Bildschirmbild: das Band wird dann wenigstens einmal gezeigt. */
    private var shutterDrawn = false

    /** Schlitzverschluss: Band der gerade belichteten Zeilen, von der Auslese-Richtung abhängig */
    private fun drawShutter(canvas: Canvas, now: Long, r: Float): Boolean {
        if (shutterStart == 0L) return false
        val play = shutterDurationMs()
        val el = now - shutterStart
        if (el > play && shutterDrawn) { shutterStart = 0L; return false }
        val total = (shutterExpNs + shutterSkewNs).toDouble()
        // Zeit im echten Ablauf (ns); schon vorbei, aber noch nie gezeigt: Mitte des Ablaufs einmal zeigen
        val tau = if (el > play) total / 2.0 else el.toDouble() / play * total
        shutterDrawn = true
        val a = ((tau - shutterExpNs) / shutterSkewNs).coerceIn(0.0, 1.0).toFloat()
        val b = (tau / shutterSkewNs).coerceIn(0.0, 1.0).toFloat()
        if (b <= a) return true
        canvas.save()
        val clip = android.graphics.Path().apply { addCircle(cx, ry, r, android.graphics.Path.Direction.CW) }
        canvas.clipPath(clip)
        canvas.rotate(readoutAngle, cx, ry)
        fill.color = Color.argb(215, 0xEE, 0xEE, 0xEE)
        canvas.drawRect(cx - r, ry - r + 2f * r * a, cx + r, ry - r + 2f * r * b, fill)
        canvas.restore()
        return true
    }

    private fun drawRing(canvas: Canvas, now: Long): Boolean {
        canvas.save()
        if (pressed) canvas.scale(0.95f, 0.95f, cx, ry)
        val rr = Config.RING_RADIUS_E
        fill.color = boxFill
        canvas.drawCircle(cx, ry, rr - 2f, fill)
        var anim = drawShutter(canvas, now, rr - 6f)
        line.pathEffect = null
        line.strokeWidth = 4f
        if (busy) {
            line.color = gray
            canvas.drawCircle(cx, ry, rr, line)
        } else {
            val v = ringValue(now)
            if (v >= 1f) {
                line.color = white
                line.alpha = 255
                canvas.drawCircle(cx, ry, rr, line)
            } else {
                anim = true
                line.color = Color.rgb(0x4A, 0x4A, 0x4A)
                canvas.drawCircle(cx, ry, rr, line)
                line.color = white
                canvas.drawArc(RectF(cx - rr, ry - rr, cx + rr, ry + rr), -90f, 360f * v, false, line)
            }
        }
        canvas.restore()
        return anim
    }

    // Linke Spalte des Bedienblocks (Raster 21:32): EV · Histogramm · AF-Lock, je 144 × 56
    private fun leftBox(i: Int) = RectF(Config.EDGE_E, blockTop + i * (Config.BOX_H_E + Config.GAP_E),
        Config.EDGE_E + Config.COL_W_E, blockTop + i * (Config.BOX_H_E + Config.GAP_E) + Config.BOX_H_E)
    // ✅ 22:04 Histogramm oben, EV darunter: beim Ziehen an EV verdeckt der Finger das Histogramm nicht
    private val histBox get() = leftBox(0)
    private val evBox get() = leftBox(1)
    private val afLockBox get() = leftBox(2)
    /** Einstellungen oben rechts: Tippfläche ist die ganze rechte Ecke der Titelzeile (✅ 22:48) */
    private val settingsBox get() = RectF(560f - Config.GEAR_RIGHT_E - 24f - 32f, 0f, 560f, titleMid * 2f)

    /**
     * Titelzeile (Raster 21:32): links der Frontkamera Zeit · Warnsymbol · ISO, rechts ● AF, jede Angabe an
     * fester Position. Der grüne Punkt leuchtet, wenn der AF scharf gestellt hat (oder AF-Lock gilt), und blinkt
     * ruhig, wenn er länger als 0,5 s nichts findet (Vorbild EOS). Ergebnis: true, solange geblinkt wird.
     */
    private fun drawTitleBar(canvas: Canvas, now: Long): Boolean {
        val info = frameInfo ?: return false
        val base = titleMid + 7f
        text.color = white
        text.textSize = 20f
        text.textAlign = Paint.Align.LEFT
        val t = shownTime.shown ?: Rules.formatTime(info.exposureNs.toDouble())
        canvas.drawText(t, Config.EDGE_E, base, text)
        val level = Rules.shakeWarnLevel(info.exposureNs.toDouble(), mm(), false, shakeWarnRed)
        shakeWarnRed = level == 2
        if (level > 0) {
            // Warndreieck an fester Stelle (x 92, Platz für 1/8000): orange bis eine Blende vor der Grenze, rot im Verwacklung-Rot
            val ix = 92f
            val top = titleMid - 9f
            val bot = titleMid + 8f
            fill.color = if (level == 2) red else orange
            canvas.drawPath(Path().apply { moveTo(ix + 9f, top); lineTo(ix + 18f, bot); lineTo(ix, bot); close() }, fill)
            fill.color = Color.BLACK
            canvas.drawRect(ix + 8.1f, top + 5f, ix + 9.9f, bot - 5f, fill)
            canvas.drawRect(ix + 8.1f, bot - 3.6f, ix + 9.9f, bot - 1.8f, fill)
        }
        canvas.drawText(shownIso.shown ?: "ISO ${info.iso}", 128f, base, text)
        // ● AF, endet bei x 488
        text.textAlign = Paint.Align.RIGHT
        val afRight = 560f - Config.GEAR_RIGHT_E - 24f - 24f   // 464: eine Rasterstufe Abstand zum Zahnrad
        canvas.drawText("AF", afRight, base, text)
        val afW = text.measureText("AF")
        val dotX = afRight - afW - 8f - 6f
        // Eigene Messung (✅ 22:48): grün = scharf, blinkend = unscharf, grau = zu wenig Struktur zum Messen
        when (sharpState) {
            SharpnessMeter.SHARP -> { fill.color = green; canvas.drawCircle(dotX, titleMid, 6f, fill); return false }
            SharpnessMeter.UNSHARP -> {
                if ((now / (Config.AF_BLINK_PERIOD_MS / 2)) % 2L == 0L) { fill.color = green; canvas.drawCircle(dotX, titleMid, 6f, fill) }
                return true
            }
            else -> { fill.color = gray; canvas.drawCircle(dotX, titleMid, 6f, fill); return false }
        }
    }
    /** Messbuild 36: Zustand der eigenen Schärfemessung (SharpnessMeter) und ob der Punkt danach geht */
    var sharpState = SharpnessMeter.UNKNOWN
    var sharpDiag = ""
    /** Kanten im Messfeld (EDGE_CELLS²) für das violette Rauschen, null = nichts scharf */
    var focusEdges: BooleanArray? = null
    private var edgeSeed = 0x1234567
    private var edgeAt = 0L
    private val green = Color.rgb(0x3D, 0xDC, 0x84)
    private val violet = Color.rgb(0xB0, 0x7C, 0xFF)

    // ---------- AF-Lock (✅ 19:39, Label „AF-Lock“ ✅ 21:32) ----------
    /** AF-Lock gilt: Fokusentfernung fest eingestellt */
    var afLocked = false
        private set
    private var lockX = 280f
    private var lockY = 400f
    private var lockLens = -1
    /** Ist gerade ein Tipp-Fokus aktiv? (von MainActivity gesetzt) */
    var focusActive: () -> Boolean = { true }

    private fun setAfLock(on: Boolean, reason: String? = null) {
        if (on == afLocked) return
        if (on) {
            if (callbacks?.onAfLock(true) != true) return
            afLocked = true
            lockLens = workingLens()
            // ✅ 2026-12-09 17:47: ohne aktiven Tipp-Fokus in der Bildmitte (Rules.afLockAnchor)
            val (ax, ay) = Rules.afLockAnchor(focusUntil != 0L && focusActive(), focusX, focusY, img.centerX(), img.centerY())
            lockX = ax; lockY = ay
        } else {
            afLocked = false
            callbacks?.onAfLock(false)
            reason?.let { showMessage(it) }
        }
        invalidate()
    }

    /** Linsenwechsel löst AF-Lock (✅ 19:39) */
    private fun checkLockLens() {
        if (afLocked && workingLens() != lockLens) setAfLock(false, "AF-Lock released · lens change")
    }

    /**
     * Violettes Rauschen (4.1, ✅ 19:33): im Fokus-Ring leuchten violette Punkte auf den harten Kanten,
     * die gerade scharf sind; das Muster wechselt laufend („tanzt“). Nichts scharf = Ring bleibt leer.
     */
    private fun drawFocusEdges(canvas: Canvas, now: Long, x: Float, y: Float): Boolean {
        val m = focusEdges ?: return false
        val n = Config.EDGE_CELLS
        val r = Config.FOCUS_RING_DP * resources.displayMetrics.density / s / 2f
        if (now - edgeAt >= Config.EDGE_MS) { edgeAt = now; edgeSeed = edgeSeed * 1103515245 + 12345 }
        var rnd = edgeSeed
        val cell = 2f * r / n
        // Build 64 (Violett v2, ✅ 2026-12-09 16:57): weniger Fläche (30 % statt 70 %), transparenter, kleinere Punkte
        val density = if (violetV2) Config.EDGE_DENSITY_V2 else Config.EDGE_DENSITY
        val dot = if (violetV2) Config.EDGE_DOT_V2 else 0.75f
        fill.color = violet
        if (violetV2) fill.alpha = Config.EDGE_ALPHA_V2
        for (j in 0 until n) for (i in 0 until n) {
            rnd = rnd xor (rnd shl 13); rnd = rnd xor (rnd ushr 17); rnd = rnd xor (rnd shl 5)
            if (!m[j * n + i]) continue
            if ((rnd and 0xFF) > (density * 255).toInt()) continue
            val cx0 = x - r + (i + 0.5f) * cell
            val cy0 = y - r + (j + 0.5f) * cell
            val dx = cx0 - x; val dy = cy0 - y
            if (dx * dx + dy * dy > (r - 2f) * (r - 2f)) continue
            canvas.drawCircle(cx0, cy0, cell * dot, fill)   // Build 41: größer (war 0,6)
        }
        fill.alpha = 255
        return true
    }

    /** Markierung des fixierten Fokus: violetter Ring mit kleinem Schloss, bleibt stehen */
    private fun drawLockMarker(canvas: Canvas) {
        val r = Config.FOCUS_RING_DP * resources.displayMetrics.density / s / 2f
        line.pathEffect = null
        line.color = violet
        line.strokeWidth = 2.5f
        canvas.drawCircle(lockX, lockY, r, line)
        drawLock(canvas, lockX + r * 0.72f, lockY - r * 0.72f, 14f, true, violet, true)
    }

    /** Schloss-Symbol, Mitte (x, y), Höhe size; zu oder offen */
    private fun drawLock(canvas: Canvas, x: Float, y: Float, size: Float, closed: Boolean, color: Int, backdrop: Boolean = false) {
        val w = size * 0.8f
        val bodyTop = y - size * 0.05f
        if (backdrop) { fill.color = Color.argb(170, 0, 0, 0); canvas.drawCircle(x, y, size * 0.85f, fill) }
        fill.color = color
        canvas.drawRoundRect(RectF(x - w / 2f, bodyTop, x + w / 2f, y + size / 2f), 2f, 2f, fill)
        line.pathEffect = null; line.color = color; line.strokeWidth = size * 0.13f
        val sw = w * 0.62f
        val arc = RectF(x - sw / 2f, y - size / 2f, x + sw / 2f, bodyTop + sw / 2f)
        if (closed) canvas.drawArc(arc, 180f, 180f, false, line)
        else canvas.drawArc(RectF(arc.left + sw * 0.55f, arc.top - size * 0.12f, arc.right + sw * 0.55f, arc.bottom - size * 0.12f), 180f, 180f, false, line)
        line.strokeWidth = size * 0.13f
        canvas.drawLine(arc.right, (arc.top + arc.bottom) / 2f, arc.right, bodyTop, line)
        if (closed) canvas.drawLine(arc.left, (arc.top + arc.bottom) / 2f, arc.left, bodyTop, line)
    }

    /** Knopf AF-Lock: aktiv = weißer Rand (wie EV und Histogramm) und geschlossenes Schloss */
    private fun drawAfLock(canvas: Canvas) {
        val r = afLockBox
        fill.color = boxFill
        canvas.drawRoundRect(r, 4f, 4f, fill)
        text.color = white
        text.textSize = 16f
        text.textAlign = Paint.Align.LEFT
        canvas.drawText("AF-Lock", r.left + 16f, r.centerY() + 6f, text)
        drawLock(canvas, r.right - 16f - 10f, r.centerY(), 20f, afLocked, white)
        if (afLocked) {
            line.pathEffect = null
            line.color = white
            line.strokeWidth = 3f
            canvas.drawRoundRect(RectF(r.left + 1.5f, r.top + 1.5f, r.right - 1.5f, r.bottom - 1.5f), 4f, 4f, line)
        }
    }

    private fun drawEv(canvas: Canvas) {
        val r = evBox
        val ix = r.centerX()
        fill.color = boxFill
        canvas.drawRoundRect(r, 4f, 4f, fill)
        canvas.save()
        canvas.clipRect(r)
        text.color = white
        text.textAlign = Paint.Align.CENTER
        line.pathEffect = null
        line.color = white
        line.strokeWidth = 1.2f
        for (k in -12..12) {
            val v = k / 3f
            val x = ix + (v - ev) * Config.E_PER_STOP
            if (x < r.left - 10f || x > r.right + 10f) continue
            val whole = k % 3 == 0
            canvas.drawLine(x, if (whole) r.bottom - 16f else r.bottom - 9f, x, r.bottom - 3f, line)
            if (whole) {
                val d = abs(v - ev)
                text.textSize = if (d < 1f / 3f) 28f - 14f * (d * 3f) else 14f
                val n = k / 3
                canvas.drawText(if (n > 0) "+$n" else n.toString(), x, r.bottom - 20f, text)
            }
        }
        canvas.restore()
        text.textAlign = Paint.Align.LEFT
        text.textSize = 13f
        canvas.drawText("EV", r.left + 6f, r.top + 15f, text)
        if (abs(ev) > 0.01f) {
            line.color = white
            line.strokeWidth = 3f
            canvas.drawRoundRect(RectF(r.left + 1.5f, r.top + 1.5f, r.right - 1.5f, r.bottom - 1.5f), 4f, 4f, line)
        }
        // Zeiger des EV-Felds: Dreieck über der Mitte (ersetzt das Dreieck unter dem Ring)
        fill.color = white
        canvas.drawPath(Path().apply {
            moveTo(ix - 6.5f, r.top - 11f); lineTo(ix + 6.5f, r.top - 11f); lineTo(ix, r.top - 1f); close()
        }, fill)
    }

    private fun drawHistogramBox(canvas: Canvas) {
        val r = histBox
        fill.color = boxFill
        canvas.drawRoundRect(r, 4f, 4f, fill)
        val data = histogram
        if (data != null) {
            val inner = RectF(r.left + 3f, r.top + 3f, r.right - 3f, r.bottom - 3f)
            canvas.saveLayer(inner, null)
            fill.color = boxFill
            canvas.drawRect(inner, fill)
            val colors = intArrayOf(Color.rgb(0xFF, 0x00, 0x08), Color.rgb(0x00, 0xFF, 0x35), Color.rgb(0x00, 0x4F, 0xFF))
            fill.blendMode = BlendMode.PLUS
            val bins = data.size / 3
            for (c in 0 until 3) {
                val p = Path()
                p.moveTo(inner.left, inner.bottom)
                for (b in 0 until bins) {
                    val x = inner.left + inner.width() * b / (bins - 1)
                    p.lineTo(x, inner.bottom - inner.height() * data[c * bins + b].coerceIn(0f, 1f))
                }
                p.lineTo(inner.right, inner.bottom)
                p.close()
                fill.color = colors[c]
                canvas.drawPath(p, fill)
            }
            fill.blendMode = null
            canvas.restore()
        }
        if (histActive) {
            line.pathEffect = null
            line.color = white
            line.strokeWidth = 3f
            canvas.drawRoundRect(RectF(r.left + 1.5f, r.top + 1.5f, r.right - 1.5f, r.bottom - 1.5f), 4f, 4f, line)
        }
        // Farbraum, damit klar ist, welchen Umfang das Histogramm zeigt (✅ 2026-12-07)
        text.color = white
        text.textSize = 13f
        text.setShadowLayer(2f, 0f, 0f, Color.BLACK)
        text.textAlign = Paint.Align.LEFT
        canvas.drawText(colorSpace, r.left + 6f, r.top + 15f, text)
        text.clearShadowLayer()
    }

    /** Einstellungen: nur das Zahnrad oben rechts in der Titelzeile (✅ 21:27) */
    private fun drawSettings(canvas: Canvas) {
        val gx = 560f - Config.GEAR_RIGHT_E - 12f
        val gy = titleMid
        line.pathEffect = null
        line.color = white
        line.strokeWidth = 2.2f
        canvas.drawCircle(gx, gy, 7f, line)
        canvas.drawCircle(gx, gy, 2.6f, line)
        line.strokeWidth = 3f
        for (i in 0 until 8) {
            val ang = i * PI / 4
            val c = kotlin.math.cos(ang).toFloat()
            val sn = kotlin.math.sin(ang).toFloat()
            canvas.drawLine(gx + 8f * c, gy + 8f * sn, gx + 11.5f * c, gy + 11.5f * sn, line)
        }
    }

    // ---------- Gesten ----------

    private enum class Zone { IMAGE, ZOOM, EV, BUTTONS, TITLE, THUMB, NONE }

    private var downX = 0f
    private var downY = 0f
    private var zone = Zone.NONE
    private var inRing = false
    private var dragging = false
    private var startRatio = 1f
    private var startEv = 0f
    private var startLensOffsets = FloatArray(3)
    private var pinching = false
    private var multiTouch = false
    private var velocity: VelocityTracker? = null

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean = pinching
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            setRatio(ratio * detector.scaleFactor, true)
            return true
        }
    })

    private fun inImage(x: Float, y: Float) = y < img.bottom && img.contains(x, y)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        touchInterceptor?.let { if (event.actionMasked == MotionEvent.ACTION_DOWN) it(); return true }
        val x = event.x / s
        val y = event.y / s
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animator?.cancel()
                downX = x; downY = y
                dragging = false
                multiTouch = false
                pinching = false
                inRing = hypot(x - cx, y - ry) <= Config.RING_TOUCH_E
                velocity?.recycle()
                velocity = VelocityTracker.obtain()
                val tc = thumbClip()
                zone = when {
                    tc != null && tc.contains(x, y) && !inRing -> Zone.THUMB
                    inImage(x, y) -> Zone.IMAGE
                    inRing -> Zone.NONE                 // Ring: nur Auslöser
                    y < img.top -> Zone.TITLE
                    y >= img.bottom && y < zy + 12f -> Zone.ZOOM
                    x <= evBox.right + 8f && y >= evBox.top - Config.GAP_E / 2f && y <= evBox.bottom + Config.GAP_E / 2f -> Zone.EV
                    x <= afLockBox.right + 8f && y >= histBox.top - 8f && y <= afLockBox.bottom + 8f -> Zone.BUTTONS
                    else -> Zone.NONE
                }
                pressed = inRing
                startRatio = ratio
                startEv = ev
                for (i in 0..2) startLensOffsets[i] = abs(walzeX(effectiveLensRatio(i) * Config.MAIN_EQ_MM) - cx)
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                pressed = false
                val ok = (0 until event.pointerCount).all { inImage(event.getX(it) / s, event.getY(it) / s) }
                pinching = ok && event.pointerCount == 2
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!multiTouch && !dragging && hypot(x - downX, y - downY) > Config.DRAG_START_E) {
                    dragging = true
                    pressed = false
                    invalidate()
                }
                if (dragging && !multiTouch) {
                    val dx = x - downX
                    when (zone) {
                        Zone.ZOOM -> setRatio(startRatio * 2f.pow(-dx / Config.E_PER_DOUBLING), true)
                        Zone.EV -> setEvValue((startEv - dx / Config.E_PER_STOP).coerceIn(-Config.EV_MAX, Config.EV_MAX))
                        else -> { }
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasPressed = pressed
                pressed = false
                velocity?.addMovement(event)
                velocity?.computeCurrentVelocity(1000)
                val vx = (velocity?.xVelocity ?: 0f) / s
                if (zone == Zone.THUMB && !multiTouch && !dragging) {
                    // Tipp aufs Vorschaubild öffnet die Foto-App (✅ 22:59)
                    callbacks?.onOpenGallery()
                    invalidate()
                    return true
                }
                if (!multiTouch) {
                    if (dragging) {
                        when (zone) {
                            Zone.ZOOM -> snapZoom()
                            Zone.EV -> animateEv(Rules.snapEv(ev), Config.EV_SNAP_MS)
                            else -> { }
                        }
                    } else if (inRing && wasPressed) {
                        callbacks?.onShutter()
                    } else {
                        tap(x, y)
                    }
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = false
                invalidate()
            }
        }
        if (event.actionMasked != MotionEvent.ACTION_UP) velocity?.addMovement(event)
        if (pinching) scaleDetector.onTouchEvent(event)
        return true
    }

    private fun tap(x: Float, y: Float) {
        when (zone) {
            Zone.IMAGE -> {
                val nx = (x - img.left) / img.width()
                val ny = (y - img.top) / img.height()
                // Neuer Tipp ins Bild löst AF-Lock (✅ 19:39)
                if (afLocked) setAfLock(false)
                showFocus(nx, ny)
                callbacks?.onFocus(nx, ny)
            }
            Zone.ZOOM -> {
                if (y < boxTop() - 8f || y > zy + 8f) return
                val hit = boxes().filter { it.alpha > 0.3f && abs(x - it.x) <= 33f }.minByOrNull { abs(x - it.x) }
                if (hit != null) animateRatio(effectiveLensRatio(hit.index), Config.LENS_TAP_MS)
            }
            Zone.EV -> animateEv(0f, Config.EV_RESET_MS)
            Zone.BUTTONS -> {
                // Tippflächen bis in die halben Abstände: 56 + 16 ≥ 48 dp
                if (y < evBox.top) toggleHistogram() else setAfLock(!afLocked)
            }
            Zone.TITLE -> if (settingsBox.contains(x, y)) callbacks?.onSettings()
            Zone.THUMB, Zone.NONE -> { }
        }
    }

    private fun toggleHistogram() {
        histActive = !histActive
        histSince = SystemClock.uptimeMillis()
        callbacks?.onHistogramToggle(histActive)
        invalidate()
    }

    /** Einschaltzeit des Histogramms (für das automatische Ausschalten) */
    private var histSince = 0L

    /** ✅ 2026-12-09 18:58: Histogramm (mit Tonwert-Glitzer) schaltet sich nach 5 min selbst aus, um den Akku zu schonen. */
    private fun checkHistogramTimeout(now: Long) {
        if (histActive && now - histSince >= Config.HIST_AUTO_OFF_MS) {
            toggleHistogram()
            showMessage("Histogram off after 5 min · battery")
        }
    }

    private fun snapZoom() {
        var best = -1
        var bestDist = Float.MAX_VALUE
        for (i in 0..2) {
            val d = abs(walzeX(effectiveLensRatio(i) * Config.MAIN_EQ_MM) - cx)
            if (d <= Config.SNAP_MAX_E && d < startLensOffsets[i] - 0.5f && d < bestDist) {
                best = i
                bestDist = d
            }
        }
        if (best >= 0) animateRatio(effectiveLensRatio(best), Config.SNAP_MS)
    }

    // ---------- Werte und Animationen ----------

    private var animator: ValueAnimator? = null
    private val cubic = PathInterpolator(0.65f, 0f, 0.35f, 1f)

    private fun setRatio(r: Float, byUser: Boolean) {
        post { checkLockLens() }
        ratio = r.coerceIn(minRatio, maxRatio)
        callbacks?.onZoom(ratio, byUser)
        invalidate()
    }

    private fun setEvValue(v: Float) {
        ev = v
        callbacks?.onEv(ev)
        invalidate()
    }

    private fun animateRatio(target: Float, ms: Long) {
        animator?.cancel()
        val from = ln(ratio)
        val to = ln(target.coerceIn(minRatio, maxRatio))
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = cubic
            addUpdateListener {
                val t = it.animatedValue as Float
                setRatio(kotlin.math.exp(from + (to - from) * t), true)
            }
            start()
        }
    }

    /** Selbsttest: Zoom direkt setzen wie ein ziehender Finger (unabhängig von der Animations-Einstellung des Systems) */
    fun setRatioExternal(r: Float) {
        animator?.cancel()
        setRatio(r, true)
    }

    private fun animateEv(target: Float, ms: Long) {
        animator?.cancel()
        val from = ev
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = cubic
            addUpdateListener {
                val t = it.animatedValue as Float
                setEvValue(from + (target - from) * t)
            }
            start()
        }
    }

    // ---------- TalkBack (✅ 2026-12-09 18:58, Barrierefreiheit 2.3) ----------

    private val a11y = OverlayAccessibility(this, this)
    private var lastAnnounced: String? = null
    /** Inhalt der Meldungszeile (für TalkBack) */
    private var statusLine = ""

    override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider = a11y

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = a11y.onHover(event) || super.dispatchHoverEvent(event)

    private fun px(r: RectF) = RectF(r.left * s, r.top * s, r.right * s, r.bottom * s)

    /** EV als Drittel: „0 EV“, „+1/3 EV“, „−1 2/3 EV“ */
    private fun evText(v: Float): String {
        val n = kotlin.math.round(v * 3f).toInt()
        if (n == 0) return "0 EV"
        val sign = if (n > 0) "+" else "−"
        val whole = kotlin.math.abs(n) / 3
        val rest = kotlin.math.abs(n) % 3
        val body = when {
            whole == 0 -> "$rest/3"
            rest == 0 -> "$whole"
            else -> "$whole $rest/3"
        }
        return "$sign$body EV"
    }

    private fun mmText(r: Float) = "${(r * Config.MAIN_EQ_MM).roundToInt()} mm"

    override fun a11yItems(): List<OverlayAccessibility.Item> {
        val list = mutableListOf<OverlayAccessibility.Item>()
        val info = frameInfo
        val title = buildString {
            if (info != null) {
                append("Shutter speed ").append(Rules.formatTimeUnit(info.exposureNs.toDouble()))
                append(", ISO ").append(Rules.roundIso(info.iso))
                when (Rules.shakeWarnLevel(info.exposureNs.toDouble(), mm(), false, shakeWarnRed)) {
                    2 -> append(", camera shake likely")
                    1 -> append(", watch for camera shake")
                }
            }
            append(when (sharpState) { SharpnessMeter.SHARP -> ", AF sharp"; SharpnessMeter.UNSHARP -> ", AF not sharp"; else -> ", AF no detail" })
        }
        list += OverlayAccessibility.Item(OverlayAccessibility.TITLE, px(RectF(0f, 0f, settingsBox.left, titleMid * 2f)), title.removePrefix(", "))
        list += OverlayAccessibility.Item(OverlayAccessibility.SETTINGS, px(settingsBox), "Settings", className = "android.widget.Button", clickable = true)
        list += OverlayAccessibility.Item(OverlayAccessibility.VIEWFINDER, px(img), "Viewfinder", "double-tap to focus on the center",
            clickable = true)
        list += OverlayAccessibility.Item(OverlayAccessibility.STATUS, px(RectF(Config.EDGE_E, img.bottom, 560f - Config.EDGE_E, boxTop() - 22f)),
            "Status", statusLine)
        list += OverlayAccessibility.Item(OverlayAccessibility.ZOOM, px(RectF(0f, boxTop() - 8f, 560f, zy + 8f)), "Zoom",
            "${mmText(ratio)}, ${mpTextNow()}", className = "android.widget.SeekBar", scrollable = true,
            customActions = Config.LENS_LABEL.indices.map { OverlayAccessibility.ACTION_LENS_BASE + it to "${Config.LENS_LABEL[it]} mm lens" })
        list += OverlayAccessibility.Item(OverlayAccessibility.HISTOGRAM, px(histBox), "Histogram", if (histActive) "on" else "off",
            className = "android.widget.Switch", clickable = true, checked = histActive)
        list += OverlayAccessibility.Item(OverlayAccessibility.EV, px(evBox), "Exposure compensation", evText(ev),
            className = "android.widget.SeekBar", clickable = true, scrollable = true)
        list += OverlayAccessibility.Item(OverlayAccessibility.AF_LOCK, px(afLockBox), "AF-Lock", if (afLocked) "on" else "off",
            className = "android.widget.Switch", clickable = true, checked = afLocked)
        val r = Config.RING_RADIUS_E
        list += OverlayAccessibility.Item(OverlayAccessibility.SHUTTER, px(RectF(cx - r, ry - r, cx + r, ry + r)), "Shutter",
            if (busy) "not ready" else null, className = "android.widget.Button", clickable = true)
        thumbClip()?.let { list += OverlayAccessibility.Item(OverlayAccessibility.THUMB, px(it), "Last photo", "opens in Photos",
            className = "android.widget.Button", clickable = true) }
        return list
    }

    override fun a11yAction(id: Int, action: Int): Boolean {
        val click = action == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
        val fwd = action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        val back = action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        when (id) {
            OverlayAccessibility.SHUTTER -> if (click) { callbacks?.onShutter(); return true }
            OverlayAccessibility.SETTINGS -> if (click) { callbacks?.onSettings(); return true }
            OverlayAccessibility.THUMB -> if (click) { callbacks?.onOpenGallery(); return true }
            OverlayAccessibility.VIEWFINDER -> if (click) {
                if (afLocked) setAfLock(false)
                showFocus(0.5f, 0.5f)
                callbacks?.onFocus(0.5f, 0.5f)
                a11y.announce("Focus on center")
                return true
            }
            OverlayAccessibility.HISTOGRAM -> if (click) { toggleHistogram(); a11y.announce(if (histActive) "Histogram on" else "Histogram off"); return true }
            OverlayAccessibility.AF_LOCK -> if (click) { setAfLock(!afLocked); a11y.announce(if (afLocked) "AF-Lock on" else "AF-Lock off"); return true }
            OverlayAccessibility.EV -> {
                val target = when {
                    click -> 0f
                    fwd -> Rules.snapEv(ev + 1f / 3f)
                    back -> Rules.snapEv(ev - 1f / 3f)
                    else -> return false
                }
                animateEv(target, Config.EV_SNAP_MS)
                a11y.announce(evText(target))
                return true
            }
            OverlayAccessibility.ZOOM -> {
                val lens = action - OverlayAccessibility.ACTION_LENS_BASE
                val target = when {
                    lens in Config.LENS_LABEL.indices -> effectiveLensRatio(lens)
                    fwd -> ratio * 2f.pow(0.25f)   // ein Skalenstrich (¼ Verdopplung)
                    back -> ratio / 2f.pow(0.25f)
                    else -> return false
                }.coerceIn(minRatio, maxRatio)
                animateRatio(target, if (lens in Config.LENS_LABEL.indices) Config.LENS_TAP_MS else Config.SNAP_MS)
                a11y.announce(mmText(target))
                return true
            }
        }
        return false
    }
}
