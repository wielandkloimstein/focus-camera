package com.wielandkloimstein.focus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharpnessMeterTest {
    private fun edge(side: Int, blur: Int) = IntArray(side * side) { i ->
        val x = i % side
        val d = x - side / 2
        when {
            blur == 0 -> if (d < 0) 40 else 200
            d <= -blur -> 40
            d >= blur -> 200
            else -> 40 + (160 * (d + blur)) / (2 * blur)
        }
    }

    @Test
    fun sharpThenBlurredBlinks() {
        val m = SharpnessMeter()
        assertEquals(SharpnessMeter.SHARP, m.update(edge(40, 0), 40))
        assertEquals(SharpnessMeter.UNSHARP, m.update(edge(40, 8), 40))
        assertEquals(SharpnessMeter.SHARP, m.update(edge(40, 0), 40))
    }

    @Test
    fun flatAreaIsUnknown() {
        val m = SharpnessMeter()
        assertEquals(SharpnessMeter.UNKNOWN, m.update(IntArray(1600) { 128 }, 40))
    }

    @Test
    fun edgeMaskMarksTheEdgeOnly() {
        val m = SharpnessMeter()
        val img = edge(40, 0)
        val mask = m.edgeMask(img, 40, 10)
        // Kante liegt in der Mitte (Spalte 4 bzw. 5 von 10), Ränder bleiben leer
        assertEquals(true, mask[5 * 10 + 4] || mask[5 * 10 + 5])
        assertEquals(false, mask[5 * 10 + 0])
        assertEquals(false, mask[5 * 10 + 9])
    }

    @Test
    fun blurredStaysUnsharpOverTime() {
        // Build 40: früher galt ein dauerhaft unscharfes Bild nach einigen Sekunden als „scharf“ (Bestwert verfiel)
        val m = SharpnessMeter()
        repeat(300) { assertEquals(SharpnessMeter.UNSHARP, m.update(edge(40, 8), 40)) }
    }

    @Test
    fun anchoredPeakDoesNotDecay() {
        val m = SharpnessMeter()
        m.reset(anchored = true)
        m.update(edge(40, 0), 40)
        val p = m.peak
        repeat(100) { m.update(edge(40, 1), 40) }
        assertEquals(p, m.peak, 0.001f)
    }

    @Test
    fun blurredEdgeGetsNoVioletDots() {
        val m = SharpnessMeter()
        val mask = m.edgeMask(edge(40, 8), 40, 10)
        assertEquals(false, mask.any { it })
    }

    @Test
    fun lowContrastSharpEdgeCounts() {
        // Build 41: Fingernagel – scharfe Kante mit wenig Kontrast (40 → 62) gilt als scharf
        val m = SharpnessMeter()
        val img = IntArray(1600) { i -> if (i % 40 < 20) 40 else 62 }
        assertEquals(SharpnessMeter.SHARP, m.update(img, 40))
        assertEquals(true, m.edgeMask(img, 40, 10).any { it })
    }

    @Test
    fun windowRejectsWideEdges() {
        // Build 64: bei feiner Auflösung zählt eine 4 Pixel breite Rampe (Steilheit 0,5) nicht mehr als scharf
        val m = SharpnessMeter()
        m.window(0.7f, Float.MAX_VALUE, 4)
        assertEquals(SharpnessMeter.SHARP, m.update(edge(40, 0), 40))
        assertEquals(SharpnessMeter.UNSHARP, m.update(edge(40, 2), 40))
    }

    @Test
    fun windowRejectsGrainAtHighZoom() {
        // Build 64: eine Kante, die schärfer ist als die Optik sie liefern kann (Steilheit 1,0 bei hoher Vergrößerung), ist Korn
        val m = SharpnessMeter()
        m.window(0.14f, 0.58f, 14)
        assertEquals(SharpnessMeter.UNSHARP, m.update(edge(40, 0), 40))
        assertEquals(false, m.edgeMask(edge(40, 0), 40, 10, fillNeighbors = false).any { it })
    }

    @Test fun thinMaskKeepsLineAndDropsSpeck() {
        val side = 60
        val lum = IntArray(side * side) { if ((it % side) >= 30) 220 else 20 }
        lum[10 * side + 10] = 255
        val m = SharpnessMeter().edgeMask(lum, side, 12, fillNeighbors = false, thin = true)
        assertTrue(m.count { it } in 6..24)
        assertFalse(m[(10 * 12 / side) * 12 + (10 * 12 / side)])
    }

    @Test fun maskAfterUpdateEqualsFreshMask() {
        // Review (M2): edgeMask nutzt Rauschen und Steilheit aus update(); das Ergebnis muss gleich bleiben
        val side = 60
        val rnd = java.util.Random(3)
        val lum = IntArray(side * side) { (if ((it % side) >= 30) 200 else 40) + rnd.nextInt(9) - 4 }
        for (thin in listOf(false, true)) {
            val fresh = SharpnessMeter().apply { window(0.3f, 2f, 6) }.edgeMask(lum, side, 12, fillNeighbors = !thin, thin = thin)
            val m = SharpnessMeter().apply { window(0.3f, 2f, 6) }
            m.update(lum, side)
            val cached = m.edgeMask(lum, side, 12, fillNeighbors = !thin, thin = thin)
            assertTrue(fresh.contentEquals(cached))
        }
    }
}
