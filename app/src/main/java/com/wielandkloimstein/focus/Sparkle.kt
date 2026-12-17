package com.wielandkloimstein.focus

import android.graphics.Bitmap

/**
 * Tonwert-Glitzer (4.8, ✅ 2026-11-30 20:19): statt flächigem Pulsieren rieseln einzelne Körner.
 * Jedes Bild zeigt nur einen zufälligen Teil der Stellen außerhalb des Tonwertumfangs:
 * Lichter als dunkle, Tiefen als helle Körner. Ein Bildpunkt der Maske = ein Korn.
 */
class Sparkle(val w: Int, val h: Int) {
    val bitmap: Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    private val px = IntArray(w * h)
    private var seed = 0x2545F491
    private var last = 0L

    /** Neues Korn-Muster aus der Maske (0 = ok, 1 = Lichter, 2 = Tiefen). Liefert true, wenn neu gezeichnet. */
    fun update(clip: ByteArray, now: Long): Boolean {
        if (now - last < Config.SPARKLE_MS) return false
        last = now
        var x = seed
        val n = minOf(clip.size, px.size)
        for (i in 0 until n) {
            val c = clip[i].toInt()
            if (c == 0) { px[i] = 0; continue }
            x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
            px[i] = when {
                (x and 0xFF) >= Config.SPARKLE_DENSITY -> 0
                c == 1 -> 0xFF000000.toInt()
                else -> 0xFFFFFFFF.toInt()
            }
        }
        seed = x
        bitmap.setPixels(px, 0, w, 0, 0, w, h)
        return true
    }
}
