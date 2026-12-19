package com.wielandkloimstein.focus

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/** Alle Zahlenwerte der Spezifikation an einer Stelle. */
object Config {
    /**
     * 1.0.9: Korrekturtabellen Sucher ↔ Foto, gemessen mit dem Präzisions-Ausschnitt-Test (test-8, 2026-12-18 13:21).
     * Je Eintrag: Brennweite mm, Faktor auf den Foto-Zuschnitt, Mittenversatz x und y (% der Fotobreite/-höhe, Hochformat,
     * + = Suchermitte liegt rechts/unten). FAR bei ca. 2 m, NEAR bei ca. 40 cm; dazwischen nach Dioptrien.
     */
    val VF_FAR_DPT = 0.5f
    val VF_NEAR_DPT = 2.5f
    val VF_MAIN_FAR = floatArrayOf(24.37f, 1f, 0f, 0f, 25f, 1.0018f, 0f, 0f, 26f, 1.0008f, 0f, 0f, 27f, 1.0000f, 0f, 0f, 28f, 1.0006f, 0f, 0f, 29f, 1.0093f, 0f, 0f, 30f, 1.0190f, 0f, 0f, 31f, 1.0297f, 0f, 0f, 32f, 1.0394f, 0f, 0f, 33f, 1.0500f, 0f, 0f, 34f, 1.0563f, 0f, 0f, 35f, 1.0630f, 0f, 0f, 36f, 1.0693f, 0f, 0f, 37f, 1.0765f, 0f, 0f, 38f, 1.0850f, 0f, 0f, 39f, 1.0924f, 0f, 0f, 40f, 1.0915f, 0f, 0f, 41f, 1.0896f, 0f, 0f, 42f, 1.0892f, 0f, 0f, 43f, 1.0903f, 0f, 0f, 44f, 1.0924f, 0f, 0f, 45f, 1.0916f, 0f, 0f, 46f, 1.0895f, 0f, 0f, 47f, 1.0919f, 0f, 0f, 48f, 1.0913f, 0f, 0f)
    val VF_MAIN_NEAR = floatArrayOf(24.37f, 1f, 0f, 0f, 25f, 1.0020f, 0f, 0f, 26f, 1.0011f, 0f, 0f, 27f, 1.0000f, 0f, 0f, 28f, 0.9993f, 0f, 0f, 29f, 1.0007f, 0f, 0f, 30f, 1.0098f, 0f, 0f, 31f, 1.0206f, 0f, 0f, 32f, 1.0279f, 0f, 0f, 33f, 1.0380f, 0f, 0f, 34f, 1.0459f, 0f, 0f, 35f, 1.0527f, 0f, 0f, 36f, 1.0595f, 0f, 0f, 37f, 1.0667f, 0f, 0f, 38f, 1.0754f, 0f, 0f, 39f, 1.0834f, 0f, 0f, 40f, 1.0885f, 0f, 0f, 41f, 1.0901f, 0f, 0f, 42f, 1.0907f, 0f, 0f, 43f, 1.0889f, 0f, 0f, 44f, 1.0912f, 0f, 0f, 45f, 1.0918f, 0f, 0f, 46f, 1.0904f, 0f, 0f, 47f, 1.0904f, 0f, 0f, 48f, 1.0927f, 0f, 0f)
    val VF_UW_FAR = floatArrayOf(12.4f, 1.0004f, 0.01f, 0f, 13f, 1.0180f, 0.29f, 0f, 14f, 1.0447f, 0.66f, 0.01f, 15f, 1.0650f, 1.03f, 0.01f, 16f, 1.0856f, 1.36f, 0.07f, 17f, 1.1022f, 1.62f, 0.06f, 18f, 0.9744f, 1.94f, 0.01f, 19f, 0.9564f, 1.83f, 0.01f, 20f, 0.9559f, 1.94f, 0.02f, 21f, 0.9585f, 2.03f, 0.02f, 22f, 0.9546f, 2.13f, 0.05f, 23f, 0.9557f, 2.27f, 0.01f, 24f, 0.9572f, 2.34f, 0.02f)
    val VF_UW_NEAR = floatArrayOf(12.4f, 0.9997f, 0.01f, -0.08f, 13f, 1.0178f, 0.39f, -0.07f, 14f, 1.0454f, 0.91f, 0.02f, 15f, 1.0661f, 1.40f, 0f, 16f, 1.0869f, 1.67f, 0.05f, 17f, 1.1038f, 2.04f, 0.04f, 18f, 0.9807f, 2.31f, 0f, 19f, 0.9652f, 2.44f, 0.04f, 20f, 0.9644f, 3.21f, 0.02f, 21f, 0.9676f, 3.04f, 0.02f, 22f, 0.9623f, 2.48f, 0.07f, 23f, 0.9638f, 2.27f, 0.08f, 24f, 0.9648f, 2.32f, 0.04f)

    const val UNIT_WIDTH = 560f          // Displaybreite in Figma-Einheiten (E)
    const val EDGE_E = 24f               // Seitenrand (✅ 21:32 Raster, durch 4 teilbar)
    const val TITLE_E = 72f              // Titelzeile oben (Frontkamera), Figma 460:1597
    const val BOX_H_E = 56f              // alle Kästchen gleich hoch
    const val GAP_E = 16f                // Abstand im Bedienblock
    const val COL_W_E = 144f             // linke Spalte (EV · Histogramm · AF-Lock) und Vorschaubild
    const val BLOCK_E = 3 * BOX_H_E + 2 * GAP_E   // 200
    const val AF_BLINK_PERIOD_MS = 1000L // ruhiger Takt
    const val EDGE_CELLS = 36            // Raster des violetten Rauschens im Fokus-Ring (je Punkt ca. 2 dp)
    const val EDGE_DENSITY = 0.7f        // Anteil der Kantenpunkte, der gerade leuchtet (✅ 2026-12-08: mehr, war 0,45)
    const val EDGE_MS = 70L              // Muster etwa 14-mal pro Sekunde neu (wie der Tonwert-Glitzer)
    const val GEAR_RIGHT_E = 48f         // ✅ 22:48 Zahnrad aus der Rundung der Displayecke nach links
    const val MAIN_EQ_MM = 24.37f        // KB-Brennweite der Hauptkamera (M0)

    // Linsen (M0): Anzeige-Wert und KB-Brennweite
    val LENS_LABEL = intArrayOf(12, 24, 110)
    val LENS_EQ = floatArrayOf(12.4f, 24.37f, 109.9f)
    val LENS_APERTURE = floatArrayOf(1.70f, 1.68f, 2.80f)

    const val E_PER_DOUBLING = 200f
    const val E_PER_STOP = 84f
    const val DRAG_START_E = 11f
    const val RING_RADIUS_E = 68f        // Ring 136 im variablen Raum 184 (Raster 21:32)
    const val RING_TOUCH_E = 88f
    const val BOTTOM_MARGIN_E = 94f      // unten frei (≈ 74 dp) über der Home-Geste
    const val CONTROLS_BELOW_IMAGE_E = 134f + BLOCK_E + BOTTOM_MARGIN_E  // Bedienzone unter dem Bild inkl. Rand unten
    // Auslöser-Ring (4.5, Build B)
    const val RING_FILL_FROM = 0.8f      // ruhige Füllung: bei kurzen Zeiten nur das letzte Stück
    const val RING_FILL_SHORT_MS = 400L  // bis zu dieser erwarteten Dauer beginnt die Füllung bei 80 %
    const val RING_FILL_END_MS = 160L    // Rest auffüllen, sobald die Kamera bereit ist
    // ✅ 17:56 Verschluss-Animation in voller Echtzeit (Auslesezeit + Belichtungszeit)
    const val SKEW_FALLBACK_NS = 10_000_000L
    const val SNAP_MAX_E = 93f
    const val SNAP_MS = 220L
    const val LENS_TAP_MS = 450L
    /** Build 50: 2×-Ausschnitt holen, wenn der Zoom so lange im 2×-Bereich ruht (Option B) */
    const val TWO_X_REST_MS = 500L
    /** Build 43: auf gleiche Helligkeit des neuen Bilds höchstens so lange warten, dann überblenden */
    const val LENS_LUM_WAIT_MS = 200L
    /** Sicherheitsnetz: Standbild spätestens nach dieser Zeit weg (je Wechsel eigenes Zeitlimit) */
    const val LENS_SWITCH_MAX_MS = 1500L
    const val EV_SNAP_MS = 150L
    const val EV_RESET_MS = 200L
    const val EV_MAX = 4f

    const val FOCUS_RING_MS = 1500L
    const val FOCUS_RING_DP = 72f
    const val FRAME_MIN_MS = 100L
    const val FRAME_SHRINK_FROM_MS = 1000L
    const val MESSAGE_MS = 3000L

    // Speicherort (App-Name „Focus“, ✅ 2026-11-30 20:30); die Galerie liest auch den früheren Ordner
    const val PHOTO_FOLDER = "DCIM/Focus"
    const val FILE_PREFIX = "Focus_"
    const val OLD_PHOTO_FOLDER = "DCIM/5D-Cam"
    const val OLD_FILE_PREFIX = "5DC_"

    // Vorschaubild (4.9)
    const val THUMB_IN_MS = 250L         // neues Vorschaubild blendet weich über
    const val THUMB_ROTATE_MS = 200L     // Build 72: Vorschaubild dreht weich in die neue Lage
    const val ORIENT_SWITCH_DEG = 60     // Build 72: Lage wechselt erst ab 60° Abstand zur bisherigen Lage (statt 45°)
    const val ORIENT_STABLE_MS = 300L    // Build 72: neue Lage muss so lange anliegen
    // Build 73: Nahhalt ab 110 mm – Sucher bleibt auf dem Haupt-2×-Ausschnitt, damit die Kamera nicht zwischen Tele und Haupt springt
    const val NEAR_HOLD_ON_CM = 63f      // an: Fokus unter Tele-Nahgrenze (60 cm) × 1,05
    const val NEAR_HOLD_ON_MS = 300L     // … so lange stabil
    const val NEAR_HOLD_OFF_CM = 80f     // aus: Fokus mindestens so weit …
    const val NEAR_HOLD_OFF_MS = 1000L   // … so lange
    // Build 73: Ausrichtung beim Wechsel in den 2×-Ausschnitt (gemessener Versatz zum Bild davor)
    const val ALIGN_MIN_CONF = 0.5f      // Mindest-Verlässlichkeit des Bildvergleichs (1.0.11: vorher 0,25; test-10 übernahm +13,9 % bei 0,33)
    const val ALIGN_MAX_PCT = 6f         // 1.0.11: größere Versätze sind unplausibel (gleiche Linse, gleicher Bildwinkel) und werden verworfen
    const val ALIGN_MIN_PCT = 1.0f
    // Build 74: so lange startet der 2×-Ausschnitt mit Zeit und ISO des logischen Suchers, danach Automatik
    const val CARRY_AE_MS = 400L       // kleinere Versätze nicht ausgleichen (% der Bildbreite/-höhe)

    // Tonwert-Glitzer (4.8)
    const val HIST_AUTO_OFF_MS = 5 * 60 * 1000L   // ✅ 2026-12-09 18:58: Histogramm nach 5 min automatisch aus (Akku)
    const val SPARKLE_MS = 70L             // neues Korn-Muster etwa 14-mal pro Sekunde
    const val SPARKLE_DENSITY = 80         // Anteil sichtbarer Körner: 80/256 ≈ 31 %
    // Verwacklung (4.4)
    const val SHAKE_HYSTERESIS = 1.05f
    /** Warnsymbol hinter der Zeit: orange ab diesem Anteil des Verwacklungs-Grenzwerts (eine Blende davor) */
    const val SHAKE_WARN_FRACTION = 0.5

    // Meldungszeile (4.14)
    val LENS_MP = floatArrayOf(12.2f, 12.5f, 12.2f)   // Auflösung je Linse für fremde Apps (M0)
    const val SHOT_MESSAGE_MS = 3000L

    const val MIN_FREE_BYTES = 200L * 1024 * 1024
    const val MAX_SAVES_IN_FLIGHT = 10
    /** Build 56 (✅ 2026-12-09, gemessen: Tele fokussiert ab ca. 60 cm): Foto-Linse Tele ab 110 mm nur, wenn die Fokusentfernung mindestens so groß ist, sonst Haupt-Crop */
    const val TELE_PHOTO_MIN_CM = 60f
    /** Build 58: ab 24 mm kommt das Foto aus der Haupt, wenn die Fokusentfernung mindestens so groß ist (Haupt-Nahgrenze ca. 20 cm, gemessen), sonst von der Sucher-Linse */
    const val MAIN_PHOTO_MIN_CM = 20f

    // Build 56 (✅ 2026-12-09): Crop-Anzeige nach den echten Megapixeln des Fotos
    const val LENS_2X_EQ_MAIN = 48.74f   // Haupt-2×-Sensorausschnitt (Linse 5), KB-Brennweite
    const val LENS_2X_EQ_TELE = 219.8f   // Tele-2×-Sensorausschnitt (Linse 6)

    // Build 63 (✅ 2026-12-09 16:11): MP-Zahl leuchtet nach der Optimierung einmal auf
    const val MP_GLOW_MS = 1000L         // Aufleuchten der MP-Zahl nach dem Wechsel, dann zurück auf Ruhehelligkeit
    const val CAMERA_RETRY_MS = 2000L

    // Build 64 (✅ 2026-12-09 16:57): Nahbereich („Too close“) und Violett v2
    const val TOO_CLOSE_ON_MS = 500L     // „Too close“ erscheint, wenn unscharf und an der Nahgrenze so lange anhält
    const val TOO_CLOSE_OFF_MS = 700L    // und geht erst, wenn die Bedingung so lange nicht mehr gilt (Hysterese)
    const val NEAR_STOP_TOLERANCE = 1.03f // Fokusentfernung ≤ Nahgrenze × diesen Wert gilt als „am Anschlag“ (Tele meldet immer ca. 60 cm)
    const val UW_MIN_CM = 2f             // Nahgrenzen für die Foto-Linse (gemessen): Ultraweit 2, Haupt-2× 9, Haupt 20, Tele 60 cm
    const val MAIN_2X_MIN_CM = 9f
    const val EDGE_DENSITY_V2 = 0.8f     // Violett v2: nur ca. 80 % der dünnen Kanten der Kantenzellen leuchten (v1: 70 %)
    const val EDGE_ALPHA_V2 = 255        // Violett v2: transparenter (0–255)
    const val EDGE_DOT_V2 = 0.72f        // Violett v2: Punktgröße als Anteil der Zelle (v1: 0,75)
    // Violett v2: Kantenbreite in Sensorpixeln: scharf = 1,2 bis 5 Sensorpixel (breiter = unscharf, schmaler = Korn)
    const val SHARP_EDGE_MIN_SENSOR_PX = 1.2f
    const val SHARP_EDGE_MAX_SENSOR_PX = 5f
    const val SENSOR_LONG_PX = 4050f     // lange Sensorseite der Linsen (4032 bzw. 4080 px)
}

/** Rechenregeln ohne Android-Abhängigkeit (mit Tests). */
object Rules {
    /**
     * 1.0.6/1.0.9 (✅ 2026-12-18): Im logischen Sucher zoomt und verschiebt die Kamera beim Übergang zwischen den Linsen
     * anders, als CONTROL_ZOOM_RATIO meldet (Ausschnitt-Tests 2026-12-18). Ergebnis: [Faktor auf den Foto-Zuschnitt,
     * Mittenversatz x %, y % der Fotogröße (Hochformat)], damit das Foto dem Sucher entspricht. Zwischen den Messpunkten
     * linear, zwischen FAR (2 m) und NEAR (40 cm) nach Dioptrien; ungemessene Bereiche neutral.
     * 💡 Annahme (bei Problemen zuerst prüfen): Abhängig nur von Linse, Zoom und Entfernung; dpt 0 = unbekannt → wie FAR.
     */
    fun viewfinderFix(lensEq: Float, mm: Float, dpt: Float): FloatArray {
        val (far, near) = when {
            abs(lensEq - Config.LENS_EQ[0]) < 1f -> Config.VF_UW_FAR to Config.VF_UW_NEAR
            abs(lensEq - Config.LENS_EQ[1]) < 1f -> Config.VF_MAIN_FAR to Config.VF_MAIN_NEAR
            else -> return floatArrayOf(1f, 0f, 0f)
        }
        // über dem letzten Messpunkt: Haupt bis zum 2×-Modus (49 mm), Ultraweit nur knapp (ab 24,37 mm Haupt; nah ungemessen)
        val tail = if (far === Config.VF_MAIN_FAR) 1.0f else 0.3f
        val a = interp4(far, mm, tail) ?: return floatArrayOf(1f, 0f, 0f)
        val b = interp4(near, mm, tail) ?: return floatArrayOf(1f, 0f, 0f)
        val w = ((dpt - Config.VF_FAR_DPT) / (Config.VF_NEAR_DPT - Config.VF_FAR_DPT)).coerceIn(0f, 1f)
        return FloatArray(3) { a[it] + (b[it] - a[it]) * w }
    }

    /** Lineare Interpolation in einer Tabelle aus Vierergruppen (mm, Faktor, x, y); null außerhalb (bis tail mm über dem Ende gilt der letzte Wert) */
    private fun interp4(t: FloatArray, mm: Float, tail: Float): FloatArray? {
        val n = t.size / 4
        if (mm < t[0] - 0.01f || mm > t[(n - 1) * 4] + tail) return null
        if (mm <= t[0]) return floatArrayOf(t[1], t[2], t[3])
        for (i in 0 until n - 1) {
            val x0 = t[i * 4]; val x1 = t[(i + 1) * 4]
            if (mm <= x1) {
                val f = (mm - x0) / (x1 - x0)
                return FloatArray(3) { k -> t[i * 4 + 1 + k] + (t[(i + 1) * 4 + 1 + k] - t[i * 4 + 1 + k]) * f }
            }
        }
        return floatArrayOf(t[(n - 1) * 4 + 1], t[(n - 1) * 4 + 2], t[(n - 1) * 4 + 3])
    }

    /** 1.0.9: Mitte des Foto-Ausschnitts (Sensor-Bruchteile) für einen Mittenversatz (hx, hy % der Fotogröße, Hochformat) bei Ausschnitt k */
    fun shiftedCropCenter(hxPct: Float, hyPct: Float, k: Float, sensorOrientation: Int): Pair<Float, Float> =
        alignedCropCenter(-hxPct, -hyPct, k, sensorOrientation)


    private val shakeNormal = listOf(13f to 30f, 25f to 30f, 50f to 50f, 128f to 125f, 250f to 250f)
    private val shakeMacro = listOf(13f to 125f, 25f to 250f)

    /** Grenzwert als Nenner: rot, wenn die Zeit länger als 1/Nenner s ist. */
    fun shakeDenominator(mm: Float, macro: Boolean): Float {
        val t = if (macro) shakeMacro else shakeNormal
        if (mm <= t.first().first) return t.first().second
        if (mm >= t.last().first) return if (macro) 10f * mm else maxOf(mm, t.last().second)
        for (i in 0 until t.size - 1) {
            val (a, da) = t[i]
            val (b, db) = t[i + 1]
            if (mm <= b) return da + (db - da) * (mm - a) / (b - a)
        }
        return mm
    }

    fun shakeLimitNs(mm: Float, macro: Boolean): Double = 1e9 / shakeDenominator(mm, macro)

    /** Verwacklungs-Rot mit Flacker-Dämpfung (an ab 5 % über dem Grenzwert, aus bei Grenzwert). */
    fun isShakeRed(exposureNs: Double, mm: Float, macro: Boolean, wasRed: Boolean = false): Boolean {
        val limit = shakeLimitNs(mm, macro)
        return if (wasRed) exposureNs > limit else exposureNs > limit * Config.SHAKE_HYSTERESIS
    }

    /** Warnstufe für das Symbol hinter der Zeit: 0 keine, 1 orange (bis eine Blende vor der Grenze), 2 rot. */
    fun shakeWarnLevel(exposureNs: Double, mm: Float, macro: Boolean, wasRed: Boolean = false): Int = when {
        isShakeRed(exposureNs, mm, macro, wasRed) -> 2
        exposureNs > shakeLimitNs(mm, macro) * Config.SHAKE_WARN_FRACTION -> 1
        else -> 0
    }

    /** Foto-Linse (Ergebnis von photoLensChoice): die Linse, die der Sucher gerade nutzt */
    const val PHOTO_VIEW = 0
    const val PHOTO_MAIN = 1
    const val PHOTO_TELE = 2

    /**
     * Foto-Linse im logischen Sucher (Spezifikation 2.1). Build 52: ab der Tele-Brennweite kommt das Foto aus der Tele, auch wenn der
     * Sucher noch die Haupt zeigt, aber nur ab TELE_PHOTO_MIN_CM Fokusentfernung. Build 58: ab der Haupt-Brennweite aus der Haupt, ab
     * MAIN_PHOTO_MIN_CM. Sonst die Sucher-Linse. focusCm: Fokusentfernung (Float.MAX_VALUE = unbekannt/weit); mainEq/teleEq = null,
     * wenn die Linse fehlt. Review (M6): aus CameraController hierher gezogen, damit die Regel getestet ist.
     */
    fun photoLensChoice(mm: Float, focusCm: Float, viewIsTele: Boolean, mainEq: Float?, teleEq: Float?): Int {
        if (teleEq != null && mm >= teleEq * 0.999f) {
            if (viewIsTele) return PHOTO_VIEW
            return if (focusCm >= Config.TELE_PHOTO_MIN_CM) PHOTO_TELE else PHOTO_VIEW
        }
        if (mainEq != null && mm >= mainEq * 0.999f) {
            return if (focusCm >= Config.MAIN_PHOTO_MIN_CM) PHOTO_MAIN else PHOTO_VIEW
        }
        return PHOTO_VIEW
    }

    /**
     * Wert an Rang k (0-basiert) einer aufsteigend sortierten Liste, gegeben als Häufigkeiten je Wert (hist[v] = Anzahl von v).
     * Gleiches Ergebnis wie sorted[k], ohne zu sortieren (Review M5, RAW-Prüfung beim Speichern).
     */
    fun histValueAt(hist: IntArray, k: Int): Int {
        var acc = 0L
        for (v in hist.indices) {
            acc += hist[v]
            if (acc > k) return v
        }
        return hist.size - 1
    }

    /**
     * Lage des AF-Lock-Rings (4.1, ✅ 2026-12-09 17:47): mit aktivem Tipp-Fokus an der getippten Stelle, sonst in der Bildmitte.
     * Ergebnis: (x, y) in denselben Einheiten wie die Eingaben.
     */
    fun afLockAnchor(tapFocusActive: Boolean, focusX: Float, focusY: Float, centerX: Float, centerY: Float): Pair<Float, Float> =
        if (tapFocusActive) focusX to focusY else centerX to centerY

    /**
     * Build 56: echte Megapixel des Fotos bei dieser Brennweite (KB-mm) und Fokusentfernung (cm, ≤ 0 = unbekannt/weit).
     * Mit 2×-Sensorausschnitten (Ruhezustand): 49–109 mm Haupt-2×, ab 220 mm Tele-2×; 110–219 mm Tele, bei Fokus unter
     * TELE_PHOTO_MIN_CM aber Haupt-Crop (so wählt auch die Foto-Linse). Werte: Messung 2026-12-09 (Foto-Stichprobe).
     */
    fun photoMp(mm: Float, focusCm: Float, twoXActive: Boolean = true, viewEq: Float = 0f, mainHold: Boolean = false): Float {
        // Build 73: Nahhalt ab 110 mm – das Foto kommt aus dem Haupt-2×-Ausschnitt
        if (mainHold && mm >= Config.LENS_EQ[2] - 0.01f) return cropMp(Config.LENS_MP[1], Config.LENS_2X_EQ_MAIN, mm)
        val nearMain = focusCm > 0f && focusCm < Config.MAIN_PHOTO_MIN_CM
        val nearTele = focusCm > 0f && focusCm < Config.TELE_PHOTO_MIN_CM
        // Foto von der Sucher-Linse (Build 58: echte Sucher-Linse, wenn bekannt); Ersatzwert, wenn sie nicht bekannt ist
        fun view(fallbackEq: Float): Pair<Float, Float> {
            val eq = if (viewEq > 0f) viewEq else fallbackEq
            val mp = when {
                eq < 18f -> Config.LENS_MP[0]
                eq < 60f -> Config.LENS_MP[1]
                else -> Config.LENS_MP[2]
            }
            return eq to mp
        }
        val main = Config.LENS_EQ[1] to Config.LENS_MP[1]
        val tele = Config.LENS_EQ[2] to Config.LENS_MP[2]
        val (eq, lensMp) = when {
            mm < Config.LENS_EQ[1] - 0.01f -> Config.LENS_EQ[0] to Config.LENS_MP[0]
            mm < Config.LENS_2X_EQ_MAIN - 0.01f -> if (nearMain) view(Config.LENS_EQ[0]) else main
            // solange der 2×-Ausschnitt noch nicht aktiv ist, kommt das Foto von der Haupt (oder bei Nähe von der Sucher-Linse)
            mm < Config.LENS_EQ[2] - 0.01f ->
                if (twoXActive) Config.LENS_2X_EQ_MAIN to Config.LENS_MP[1]
                else if (nearMain) view(Config.LENS_EQ[0]) else main
            mm < Config.LENS_2X_EQ_TELE - 0.01f -> if (nearTele) view(Config.LENS_EQ[1]) else tele
            else ->
                if (twoXActive) Config.LENS_2X_EQ_TELE to Config.LENS_MP[2]
                else if (nearTele) view(Config.LENS_EQ[1]) else tele
        }
        val dpt = if (focusCm > 0f) 100f / focusCm else 0f
        return cropMp(lensMp, eq / viewfinderFix(eq, mm, dpt)[0], mm)
    }

    /** Build 57: 2×-Zone einer Brennweite: 1 = 49–109 mm (Haupt-2×), 2 = ab 220 mm (Tele-2×), 0 = keine. */
    fun twoXZoneOf(mm: Float): Int = when {
        mm >= Config.LENS_2X_EQ_TELE - 0.01f -> 2
        mm >= Config.LENS_2X_EQ_MAIN - 0.01f && mm < Config.LENS_EQ[2] - 0.01f -> 1
        else -> 0
    }


    /** Geschätzte Zeit für eine andere Linse bei gleichem ISO (4.4 „Welche Zeit zählt“). */
    fun estimateExposureNs(activeNs: Double, activeAperture: Float, targetAperture: Float): Double =
        activeNs * (targetAperture / activeAperture) * (targetAperture / activeAperture)

    /**
     * ✅ 2026-12-09 18:58: Skalenstrich bei Brennweite f rot, wenn dort Verwacklung wahrscheinlich ist (dieselbe Stufe wie rotes
     * Warndreieck, Warnton und roter Rahmen). In der Linse des aktuellen Zooms gilt die gemessene Zeit, sonst die über die Blende
     * geschätzte (💡 Annahme: gleicher ISO; bei wechselndem Licht kann die Grenze wandern). wasRed = Dämpfung gegen Flackern.
     */
    fun tickShakeRed(exposureNs: Double, activeAperture: Float, mmNow: Float, f: Float, wasRed: Boolean): Boolean {
        if (exposureNs <= 0.0) return false
        val lens = lensIndexFor(f)
        val t = if (lens == lensIndexFor(mmNow)) exposureNs
            else estimateExposureNs(exposureNs, if (activeAperture > 0f) activeAperture else Config.LENS_APERTURE[lensIndexFor(mmNow)], Config.LENS_APERTURE[lens])
        return isShakeRed(t, f, false, wasRed)
    }

    /** Index der Linse, die eine Brennweite (mm) aufnimmt. */
    fun lensIndexFor(mm: Float): Int = when {
        mm < Config.LENS_EQ[1] - 0.01f -> 0
        mm < Config.LENS_EQ[2] - 0.01f -> 1
        else -> 2
    }


    private val standardDenominators = intArrayOf(
        4, 5, 6, 8, 10, 13, 15, 20, 25, 30, 40, 50, 60, 80, 100, 125, 160, 200, 250, 320, 400,
        500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000,
        12800, 16000, 20000, 25000, 32000, 40000
    )

    fun formatTime(ns: Double): String {
        val s = ns / 1e9
        if (s <= 0) return "–"
        if (s < 0.3) {
            val d = 1 / s
            val best = standardDenominators.minByOrNull { abs(ln(it / d)) } ?: d.roundToInt()
            return "1/$best"
        }
        if (s < 1) return String.format(Locale.US, "%.1f s", s)
        val r = s.roundToInt()
        return if (abs(s - r) < 0.05) "$r s" else String.format(Locale.US, "%.1f s", s)
    }

    private val standardIso = intArrayOf(
        16, 20, 25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000,
        1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 20000
    )

    /** ISO auf übliche Drittelstufen runden (ruhigere Anzeige). */
    fun roundIso(iso: Int): Int {
        if (iso <= 0) return iso
        return standardIso.minByOrNull { abs(ln(it.toDouble() / iso)) } ?: iso
    }

    /** Zeit mit Einheit für Meldungen: „1/30 s“, „0.5 s“, „2 s“ (✅ 2026-12-09 18:58: englisches Zahlenformat) */
    fun formatTimeUnit(ns: Double): String = formatTime(ns).let { if (it.startsWith("1/")) "$it s" else it }

    /** Nahgrenze für die Meldungszeile: „10.5 cm“, „2 cm“, „30 cm“ (unter 20 cm auf 0,5 cm, sonst auf 1 cm). */
    fun formatCm(cm: Float): String {
        if (cm <= 0f) return "–"
        val v = if (cm < 20f) (cm * 2f).roundToInt() / 2f else cm.roundToInt().toFloat()
        return if (abs(v - v.roundToInt()) < 0.01f) "${v.roundToInt()} cm"
            else String.format(Locale.US, "%.1f cm", v)
    }

    /** Auflösung nach Crop: „3 MP“, unter 2 MP mit einer Nachkommastelle („0,8 MP“). */
    fun formatMp(mp: Float): String =
        if (mp >= 10f || mp < 2f) String.format(Locale.US, "%.1f MP", mp) else "${mp.roundToInt()} MP"

    /** Auflösung eines Crops: Linsen-Auflösung geteilt durch das Quadrat des Crop-Faktors. */
    fun cropMp(lensMp: Float, lensEqMm: Float, mm: Float): Float {
        val k = (mm / lensEqMm).coerceAtLeast(1f)
        return lensMp / (k * k)
    }

    /**
     * Rückmeldung nach dem Auslösen (4.14, Build 62): Zeit nur bei Verwacklungswarnung (das Dreieck in der Titelzeile zeigt die Stufe),
     * dazu „AF not confirmed“. Die MP-Zahl hängt die Anzeige selbst an. Zweiter Wert: true = rot, false = orange. null = nichts zu melden.
     */
    fun shotMessage(time: String, shakeLevel: Int, afUnconfirmed: Boolean): Pair<String, Boolean>? {
        val parts = mutableListOf<String>()
        if (shakeLevel > 0) parts += time
        if (afUnconfirmed) parts += "AF not confirmed"
        if (parts.isEmpty()) return null
        return parts.joinToString(" · ") to (shakeLevel == 2 || afUnconfirmed)
    }

    /** Build 64: Nahgrenze (cm) der Linse, die bei dieser Brennweite fotografiert; twoXActive = 2×-Ausschnitt gilt (Haupt-2× 9 statt Haupt 20 cm). */
    fun nearLimitCm(mm: Float, twoXActive: Boolean, mainHold: Boolean = false): Float = when {
        mainHold && mm >= Config.LENS_EQ[2] - 0.01f -> Config.MAIN_2X_MIN_CM
        mm >= Config.LENS_EQ[2] - 0.01f -> Config.TELE_PHOTO_MIN_CM
        mm >= Config.LENS_2X_EQ_MAIN - 0.01f -> if (twoXActive) Config.MAIN_2X_MIN_CM else Config.MAIN_PHOTO_MIN_CM
        mm >= Config.LENS_EQ[1] - 0.01f -> Config.MAIN_PHOTO_MIN_CM
        else -> Config.UW_MIN_CM
    }

    /** Build 64: Fokusentfernung (cm, ≤ 0 = unbekannt) liegt an oder unter der Nahgrenze dieser Brennweite („zu nah“, Klammer-Strich). */
    fun tooCloseFor(mm: Float, focusCm: Float, twoXActive: Boolean, mainHold: Boolean = false): Boolean =
        focusCm > 0f && focusCm <= nearLimitCm(mm, twoXActive, mainHold) * Config.NEAR_STOP_TOLERANCE

    /** Build 64: Sensorpixel je Pixel des Sucher-Bitmaps (lange Seite) bei dieser Brennweite und Sucher-Linse (viewEq ≤ 0 = unbekannt → nach Zone). */
    fun sensorPxPerBitmapPx(mm: Float, viewEq: Float, bitmapLongPx: Int): Float {
        val eq = when {
            viewEq > 0f -> viewEq
            twoXZoneOf(mm) == 2 -> Config.LENS_2X_EQ_TELE
            twoXZoneOf(mm) == 1 -> Config.LENS_2X_EQ_MAIN
            else -> Config.LENS_EQ[lensIndexFor(mm)]
        }
        val k = (mm / eq).coerceAtLeast(1f)
        return Config.SENSOR_LONG_PX / k / bitmapLongPx
    }

    /**
     * Build 64: Fenster für „scharfe Kante“ im Sucher-Bitmap: Steilheit (Gradient über 2 Pixel / Helligkeitsumfang) zwischen min und max,
     * und Reichweite quer zur Kante. Kantenbreite 1,2–5 Sensorpixel; engere Kanten sind Korn, breitere unscharf.
     * Breite in Bitmap-Pixeln = Sensorbreite / pxScale; Steilheit = 2 / Breite. Untergrenze ≤ 0,7 und ≥ 0,1 (Auflösung des Vorschaubilds).
     */
    fun sharpWindow(pxScale: Float): Triple<Float, Float, Int> {
        val lo = (2f * pxScale / Config.SHARP_EDGE_MAX_SENSOR_PX).coerceIn(0.1f, 0.7f)
        val hiRaw = 2f * pxScale / Config.SHARP_EDGE_MIN_SENSOR_PX
        val hi = if (hiRaw >= 1.2f) Float.MAX_VALUE else hiRaw.coerceAtLeast(lo + 0.05f)
        val reach = (Config.SHARP_EDGE_MAX_SENSOR_PX / pxScale).roundToInt().coerceIn(4, 14)
        return Triple(lo, hi, reach)
    }

    fun snapEv(ev: Float): Float = ((ev * 3f).roundToInt() / 3f).coerceIn(-Config.EV_MAX, Config.EV_MAX)

    /**
     * Build 72: beruhigte Lage aus dem Sensorwinkel (0..359). Die bisherige Lage bleibt, solange der Winkel
     * höchstens ORIENT_SWITCH_DEG von ihr entfernt ist; erst darüber gilt die nächstliegende Vierteldrehung.
     * Zwischen 30° und 60° bleibt also die alte Lage (Hysterese gegen Hin- und Herspringen bei 45°).
     */
    fun stableOrientation(current: Int, sensorDeg: Int): Int {
        val a = ((sensorDeg % 360) + 360) % 360
        var d = Math.abs(a - current) % 360
        if (d > 180) d = 360 - d
        if (d <= Config.ORIENT_SWITCH_DEG) return current
        return ((a + 45) / 90 * 90) % 360
    }

    /**
     * Build 73: Nahhalt-Zustand. near = bisheriger Zustand, cm = Fokusentfernung (≤ 0 unbekannt), msOnBelow/msAtOrAbove =
     * wie lange der Fokus schon unter ON bzw. mindestens OFF liegt. Ein bei unbekannter Entfernung, aus erst nach OFF_MS weit.
     */
    fun nearHold(near: Boolean, msBelowOn: Long, msAtOrAboveOff: Long): Boolean =
        if (!near) msBelowOn >= Config.NEAR_HOLD_ON_MS else msAtOrAboveOff < Config.NEAR_HOLD_OFF_MS

    /**
     * Build 73: Mitte des Foto-Ausschnitts (Bruchteil der Sensorbreite/-höhe, 0,5 = mittig), wenn der Sucher um
     * (dxPct, dyPct) % der sichtbaren Breite/Höhe (Hochformat) verschoben angezeigt wird. Sensor um 90° gedreht wie am Pixel.
     * Der Ausschnitt bleibt innerhalb des Sensors.
     */
    fun alignedCropCenter(dxPct: Float, dyPct: Float, k: Float, sensorOrientation: Int): Pair<Float, Float> {
        val kk = k.coerceAtLeast(1f)
        val nx = 0.5f - dxPct / 100f / kk
        val ny = 0.5f - dyPct / 100f / kk
        val (sx, sy) = when (sensorOrientation) {
            270 -> (1f - ny) to nx
            180 -> (1f - nx) to (1f - ny)
            0 -> nx to ny
            else -> ny to (1f - nx)
        }
        val half = 0.5f / kk
        return sx.coerceIn(half, 1f - half) to sy.coerceIn(half, 1f - half)
    }

    /** Build 73: größte Verschiebung (% der sichtbaren Breite), die bei Ausschnitt k noch kein Schwarz zeigt. */
    fun maxAlignPct(k: Float): Float = ((k.coerceAtLeast(1f) - 1f) / 2f * 100f)
}
