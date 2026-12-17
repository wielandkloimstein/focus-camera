package com.wielandkloimstein.focus

import android.graphics.RectF

/**
 * Senkrechte Aufteilung des Bildschirms in Figma-Einheiten (E), Raster „Variante C“ (✅ 2026-12-07 21:32,
 * Figma 460:1597): alle Maße durch 4 teilbar, Ränder 24, Abstände im Bedienblock 16.
 * Titelzeile oben (Zeit · Warnsymbol · ISO links der Frontkamera, ● AF und Einstellungen rechts),
 * darunter das Bild, Statuszeile, Zoom-Reihe, Bedienblock (links EV · Histogramm · AF-Lock, Mitte Auslöser,
 * rechts Vorschaubild). B = Unterkante des Bildes.
 */
class Layout(h: Float) {
    /** Titelzeile 0 … titleBottom, Mittellinie titleMid */
    val titleBottom = Config.TITLE_E
    val titleMid = Config.TITLE_E / 2f
    /** Sucherbild 3:4 unter der Titelzeile. Fehlt Höhe, schrumpft nur das Bild. */
    val img: RectF
    /** Unterkante des Bildes */
    val b: Float
    /** Grundlinie der Meldungszeile */
    val msgBase: Float
    /** Grundlinie des Labels „Zoom“ */
    val zoomLabelBase: Float
    /** Zoom-Reihe: Kästchen zy−56 … zy */
    val zy: Float
    /** Bedienblock */
    val blockTop: Float
    val blockBottom: Float
    /** Mitte des Auslöser-Rings */
    val ry: Float
    /** Für die alte Galerie (wird ersetzt) */
    val ey: Float

    init {
        val imgH = minOf(746f, h - Config.TITLE_E - Config.CONTROLS_BELOW_IMAGE_E).coerceAtLeast(300f)
        val imgW = imgH * 0.75f
        img = RectF(280f - imgW / 2f, Config.TITLE_E, 280f + imgW / 2f, Config.TITLE_E + imgH)
        b = img.bottom
        // Statuszeile 820–856, Label „Zoom“ höher gerückt (Nutzer 21:39), Zoom-Kästchen 872–928, Block 952–1152
        msgBase = b + 27f
        zoomLabelBase = b + 42f
        zy = b + 110f
        blockTop = b + 134f
        blockBottom = blockTop + Config.BLOCK_E
        ry = (blockTop + blockBottom) / 2f
        ey = blockTop
    }
}
