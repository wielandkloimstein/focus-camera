package com.wielandkloimstein.focus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {

    private fun ns(den: Double) = 1e9 / den

    @Test
    fun tableValues() {
        assertEquals(30f, Rules.shakeDenominator(13f, false), 0.01f)
        assertEquals(50f, Rules.shakeDenominator(50f, false), 0.01f)
        assertEquals(125f, Rules.shakeDenominator(128f, false), 0.01f)
        assertEquals(400f, Rules.shakeDenominator(400f, false), 0.01f)
        assertEquals(250f, Rules.shakeDenominator(25f, true), 0.01f)
        assertEquals(400f, Rules.shakeDenominator(40f, true), 0.01f)
    }

    @Test
    fun example60() {
        // Spezifikation 4.4: 1/60 s → Verwacklungs-Rot ab etwa 60 mm
        assertFalse(Rules.isShakeRed(ns(60.0), 50f, false))
        assertTrue(Rules.isShakeRed(ns(60.0), 70f, false))
    }

    @Test
    fun example20() {
        // 1/20 s → ganze Skala rot
        assertTrue(Rules.isShakeRed(ns(20.0), 12f, false))
    }

    @Test
    fun example500() {
        // 1/500 s → bis 250 mm keine Verwacklungswarnung
        for (mm in listOf(12f, 24f, 50f, 100f, 110f, 250f)) assertFalse(Rules.isShakeRed(ns(500.0), mm, false))
    }

    @Test
    fun hysteresis() {
        val limit = ns(30.0)
        assertFalse(Rules.isShakeRed(limit * 1.03, 24f, false, wasRed = false))
        assertTrue(Rules.isShakeRed(limit * 1.03, 24f, false, wasRed = true))
    }

    @Test
    fun timeFormat() {
        assertEquals("1/125", Rules.formatTime(ns(120.0)))
        assertEquals("0.5 s", Rules.formatTime(0.5e9))
        assertEquals("2 s", Rules.formatTime(2e9))
    }

    @Test
    fun evSnap() {
        assertEquals(1f / 3f, Rules.snapEv(0.4f), 0.001f)
        assertEquals(4f, Rules.snapEv(5f), 0.001f)
    }

    @Test
    fun messageTexts() {
        // Spezifikation 4.14
        assertEquals("10.5 cm", Rules.formatCm(10.5f))
        assertEquals("2 cm", Rules.formatCm(2.02f))
        assertEquals("30 cm", Rules.formatCm(29.8f))
        assertEquals("3 MP", Rules.formatMp(3.05f))
        assertEquals("0.8 MP", Rules.formatMp(0.8f))
        assertEquals(3.05f, Rules.cropMp(12.2f, 12.4f, 24.8f), 0.01f)
        assertEquals("1/20 s · AF not confirmed" to true, Rules.shotMessage("1/20 s", 2, true))
        assertEquals("1/30 s" to false, Rules.shotMessage("1/30 s", 1, false))
        assertEquals("1/20 s" to true, Rules.shotMessage("1/20 s", 2, false))
        assertEquals("AF not confirmed" to true, Rules.shotMessage("1/500 s", 0, true))
        assertEquals(null, Rules.shotMessage("1/500 s", 0, false))
    }

    @Test
    fun photoMpUndStufen() {
        assertEquals(12.2f, Rules.photoMp(12.4f, 100f), 0.1f)
        assertEquals(12.5f, Rules.photoMp(24.4f, 100f), 0.1f)
        assertEquals(6.1f, Rules.photoMp(70f, 0f), 0.1f)
        assertEquals(5.7f, Rules.photoMp(160f, 100f), 0.1f)
        assertEquals(0.61f, Rules.photoMp(110f, 30f), 0.02f)   // Tele zu nah: Haupt-Crop
        assertEquals(12.2f, Rules.photoMp(220f, 100f), 0.1f)
        assertEquals(1.1f, Rules.photoMp(730f, 0f), 0.05f)
    }

    @Test
    fun photoMpSolangeZweiXWartet() {
        assertEquals(1.52f, Rules.photoMp(70f, 0f, false), 0.03f)    // Haupt-Crop statt Haupt-2×
        assertEquals(3.05f, Rules.photoMp(220f, 100f, false), 0.05f) // Tele-Crop statt Tele-2×
        assertEquals(0.28f, Rules.photoMp(730f, 100f, false), 0.02f)
        assertEquals(12.5f, Rules.photoMp(49f, 0f, true), 0.2f)
        assertEquals(1, Rules.twoXZoneOf(70f))
        assertEquals(2, Rules.twoXZoneOf(300f))
        assertEquals(0, Rules.twoXZoneOf(160f))
    }

    @Test
    fun photoMpMitSucherLinse() {
        assertEquals(12.5f, Rules.photoMp(24.4f, 100f, true, 12.4f), 0.1f)   // ab 24 mm Haupt, auch wenn der Sucher Ultraweit zeigt
        assertEquals(3.15f, Rules.photoMp(24.4f, 10f, true, 12.4f), 0.05f)   // nah: Ultraweit-Crop
        assertEquals(0.073f, Rules.photoMp(160f, 10f, true, 12.4f), 0.01f)
        assertEquals(3.05f, Rules.photoMp(220f, 59.9f, false, 109.9f), 0.05f) // Sucher ist schon Tele
        assertEquals(1.52f, Rules.photoMp(70f, 100f, false, 12.4f), 0.03f)    // wartet: Haupt-Crop statt Ultraweit-Crop
    }

    @Test
    fun mpFormatShowsRealSizeAlways() {
        // Build 64: Größe immer; ab 10 MP eine Nachkommastelle (12,5 darf nicht „13 MP“ werden)
        assertEquals("12.5 MP", Rules.formatMp(12.5f))
        assertEquals("12.2 MP", Rules.formatMp(12.2f))
        assertEquals("6 MP", Rules.formatMp(6.1f))
        assertEquals("1.5 MP", Rules.formatMp(1.5f))
    }

    @Test
    fun nearLimitsAndTooClose() {
        assertEquals(2f, Rules.nearLimitCm(12f, false), 0.01f)
        assertEquals(20f, Rules.nearLimitCm(30f, false), 0.01f)
        assertEquals(9f, Rules.nearLimitCm(60f, true), 0.01f)
        assertEquals(20f, Rules.nearLimitCm(60f, false), 0.01f)
        assertEquals(60f, Rules.nearLimitCm(125f, true), 0.01f)
        assertEquals(60f, Rules.nearLimitCm(300f, true), 0.01f)
        assertEquals(true, Rules.tooCloseFor(125f, 40f, true))
        assertEquals(true, Rules.tooCloseFor(300f, 60f, true))      // Tele meldet am Anschlag immer ca. 60 cm
        assertEquals(false, Rules.tooCloseFor(125f, 80f, true))
        assertEquals(false, Rules.tooCloseFor(125f, 0f, true))      // 0 = unbekannt/weit
        assertEquals(false, Rules.tooCloseFor(30f, 40f, true))
        assertEquals(true, Rules.tooCloseFor(30f, 15f, true))
    }

    @Test
    fun sharpWindowFollowsPixelScale() {
        // Sensorpixel je Bitmap-Pixel: Haupt bei 24 mm, Bitmap 1440 lang: 4050 / 1440
        assertEquals(2.8125f, Rules.sensorPxPerBitmapPx(24.37f, 24.37f, 1440), 0.01f)
        assertEquals(1.40625f, Rules.sensorPxPerBitmapPx(48.74f, 24.37f, 1440), 0.01f)
        // stark hineingezoomt: Sucherpixel feiner als Sensorpixel → enges Fenster, oben begrenzt (Korn)
        val (lo, hi, reach) = Rules.sharpWindow(0.35f)
        assertEquals(0.14f, lo, 0.01f)
        assertEquals(0.583f, hi, 0.01f)
        assertEquals(14, reach)
        // weit: Auflösung des Vorschaubilds begrenzt, Untergrenze höchstens 0,7, keine Obergrenze
        val (lo2, hi2, reach2) = Rules.sharpWindow(4.25f)
        assertEquals(0.7f, lo2, 0.001f)
        assertEquals(Float.MAX_VALUE, hi2, 0f)
        assertEquals(4, reach2)
    }

    // ---------- Review (M6): Regeln aus dem Kamera-Code ----------

    private val far = Float.MAX_VALUE

    @Test
    fun photoLensFromTeleFocalLength() {
        // Spezifikation 2.1: ab 110 mm Tele, auch wenn der Sucher noch die Haupt zeigt, aber nur ab 60 cm Fokus
        assertEquals(Rules.PHOTO_TELE, Rules.photoLensChoice(110f, far, false, 24.37f, 109.9f))
        assertEquals(Rules.PHOTO_TELE, Rules.photoLensChoice(160f, 60f, false, 24.37f, 109.9f))
        assertEquals(Rules.PHOTO_VIEW, Rules.photoLensChoice(160f, 59.9f, false, 24.37f, 109.9f))   // zu nah: Sucher-Linse (Haupt-Crop)
        assertEquals(Rules.PHOTO_VIEW, Rules.photoLensChoice(160f, 30f, true, 24.37f, 109.9f))     // Sucher ist schon Tele
        assertEquals(Rules.PHOTO_VIEW, Rules.photoLensChoice(109.7f, far, false, null, 109.9f))    // knapp darunter, keine Haupt
    }

    @Test
    fun photoLensFromMainFocalLength() {
        // Build 58: ab 24 mm Haupt (auch wenn der Sucher bei 1,0× noch Ultraweit zeigt), nur ab 20 cm Fokus
        assertEquals(Rules.PHOTO_MAIN, Rules.photoLensChoice(24.37f, far, false, 24.37f, 109.9f))
        assertEquals(Rules.PHOTO_MAIN, Rules.photoLensChoice(70f, 20f, false, 24.37f, 109.9f))
        assertEquals(Rules.PHOTO_VIEW, Rules.photoLensChoice(70f, 19.9f, false, 24.37f, 109.9f))
        assertEquals(Rules.PHOTO_VIEW, Rules.photoLensChoice(20f, far, false, 24.37f, 109.9f))     // unter 24 mm: Ultraweit
        assertEquals(Rules.PHOTO_VIEW, Rules.photoLensChoice(70f, far, false, null, null))         // Linsen fehlen
    }

    @Test
    fun histogramRankEqualsSortedValue() {
        // Review (M5): Häufigkeiten statt Sortieren beim Speichern des RAW, gleiches Ergebnis
        val rnd = java.util.Random(7)
        val values = IntArray(5000) { if (it % 10 == 0) 65535 else 64 + rnd.nextInt(1000) }
        val hist = IntArray(65536)
        for (v in values) hist[v]++
        val sorted = values.sortedArray()
        for (k in listOf(0, 1, 5, (values.size * 0.001).toInt(), 2500, (values.size * 0.999).toInt(), values.size - 1)) {
            assertEquals(sorted[k], Rules.histValueAt(hist, k))
        }
    }

    @Test
    fun afLockRingWithoutTapFocusSitsInTheCenter() {
        // ✅ 2026-12-09 17:47 (4.1): ohne aktiven Tipp-Fokus in der Bildmitte, sonst an der getippten Stelle
        assertEquals(280f to 445f, Rules.afLockAnchor(false, 100f, 200f, 280f, 445f))
        assertEquals(100f to 200f, Rules.afLockAnchor(true, 100f, 200f, 280f, 445f))
    }

    @Test
    fun redTicksMeanLikelyShakeOnly() {
        // ✅ 2026-12-09 18:58: Strich rot = Verwacklung wahrscheinlich (wie rotes Warndreieck); 1/60 s bei der Haupt (f/1,68)
        val t = ns(60.0)
        assertFalse(Rules.tickShakeRed(t, 1.68f, 50f, 50f, false))     // 50 mm: Grenze 1/50 s
        assertTrue(Rules.tickShakeRed(t, 1.68f, 50f, 70f, false))      // 70 mm: rot (wie Beispiel 4.4)
        // Tele (f/2,8) geschätzt: 1/60 s × (2,8/1,68)² ≈ 1/22 s → bei 128 mm rot
        assertTrue(Rules.tickShakeRed(t, 1.68f, 50f, 128f, false))
        // kurze Zeit: nirgends rot, auch nicht wegen Crop (Crop zeigt nur die MP-Zahl)
        for (f in listOf(12f, 24f, 110f, 250f, 730f)) assertFalse(Rules.tickShakeRed(ns(2000.0), 1.68f, 24f, f, false))
        assertFalse(Rules.tickShakeRed(0.0, 1.68f, 24f, 300f, false))  // unbekannte Zeit
    }

    @Test
    fun englishNumberFormat() {
        // ✅ 2026-12-09 18:58: App-Texte englisch, Punkt als Dezimalzeichen
        assertEquals("0.5 s", Rules.formatTimeUnit(0.5e9))
        assertEquals("1.5 s", Rules.formatTime(1.5e9))
        assertEquals("12.5 MP", Rules.formatMp(12.5f))
    }

    @Test
    fun stableOrientationHasHysteresis() {
        // bei 45° kein Wechsel, erst über 60°
        assertEquals(0, Rules.stableOrientation(0, 45))
        assertEquals(0, Rules.stableOrientation(0, 60))
        assertEquals(90, Rules.stableOrientation(0, 61))
        assertEquals(270, Rules.stableOrientation(0, 299))
        assertEquals(0, Rules.stableOrientation(0, 330))
        // zurück erst unter 30°
        assertEquals(90, Rules.stableOrientation(90, 35))
        assertEquals(0, Rules.stableOrientation(90, 29))
        assertEquals(180, Rules.stableOrientation(90, 151))
    }

    @Test
    fun nearHoldNeedsTimeBothWays() {
        assertFalse(Rules.nearHold(false, 100L, 0L))
        assertTrue(Rules.nearHold(false, 300L, 0L))
        assertTrue(Rules.nearHold(true, 0L, 900L))
        assertFalse(Rules.nearHold(true, 0L, 1000L))
    }

    @Test
    fun mainHoldUsesMain2xMp() {
        // 110 mm im Nahhalt: Haupt-2× (49 mm, 12,5 MP) um 110/49 beschnitten ≈ 2,5 MP statt 0,6 MP Haupt-Crop
        val mp = Rules.photoMp(110f, 40f, true, 0f, mainHold = true)
        assertTrue(mp > 2.3f && mp < 2.7f)
        assertEquals(Config.MAIN_2X_MIN_CM, Rules.nearLimitCm(110f, true, mainHold = true), 0.01f)
    }

    @Test
    fun alignedCropCenterFollowsViewShift() {
        // ohne Versatz mittig
        val c0 = Rules.alignedCropCenter(0f, 0f, 2f, 90)
        assertEquals(0.5f, c0.first, 1e-4f); assertEquals(0.5f, c0.second, 1e-4f)
        // Sucher nach rechts verschoben (+10 % bei k=2): sichtbare Mitte liegt links (nx 0,45) → Sensor y = 1 − nx = 0,55
        val c = Rules.alignedCropCenter(10f, 0f, 2f, 90)
        assertEquals(0.5f, c.first, 1e-4f); assertEquals(0.55f, c.second, 1e-4f)
        // nie außerhalb des Sensors
        val e = Rules.alignedCropCenter(80f, 80f, 1.2f, 90)
        assertTrue(e.first >= 0.5f / 1.2f - 1e-4f && e.second <= 1f - 0.5f / 1.2f + 1e-4f)
        assertEquals(10f, Rules.maxAlignPct(1.2f), 1e-3f)
    }

    @Test
    fun viewfinderFixFollowsMeasurement() {
        assertEquals(1f, Rules.viewfinderFix(24.37f, 24.37f, 0.5f)[0], 1e-4f)
        assertEquals(1.0500f, Rules.viewfinderFix(24.37f, 33f, 0.5f)[0], 1e-4f)
        assertEquals(1.0380f, Rules.viewfinderFix(24.37f, 33f, 2.5f)[0], 1e-4f)
        assertEquals(1.0440f, Rules.viewfinderFix(24.37f, 33f, 1.5f)[0], 1e-4f)   // halb zwischen FAR und NEAR
        assertEquals(1.0500f, Rules.viewfinderFix(24.37f, 33f, 0f)[0], 1e-4f)     // unbekannt → wie FAR
        assertEquals(1.94f, Rules.viewfinderFix(12.4f, 20f, 0.5f)[1], 1e-3f)
        assertEquals(1f, Rules.viewfinderFix(24.37f, 70f, 0.5f)[0], 1e-4f)        // ungemessen: neutral
        assertEquals(1f, Rules.viewfinderFix(12.4f, 30f, 3f)[0], 1e-4f)
        assertEquals(1f, Rules.viewfinderFix(49f, 60f, 0.5f)[0], 1e-4f)
        assertEquals(1f, Rules.viewfinderFix(109.9f, 150f, 0.5f)[0], 1e-4f)
        // Versatz nach rechts im Hochformat → Sensor-Mitte (Sensor 90° gedreht) bewegt sich in y nach oben
        val c = Rules.shiftedCropCenter(2f, 0f, 1.5f, 90)
        assertEquals(0.5f, c.first, 1e-4f)
        assertEquals(0.5f - 0.02f / 1.5f, c.second, 1e-4f)
    }
}
