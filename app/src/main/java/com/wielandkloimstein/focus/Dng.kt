package com.wielandkloimstein.focus

import java.io.ByteArrayOutputStream

/** Kleine Nachbearbeitung der DNG-Datei (TIFF): Tags ergänzen, ohne die Bilddaten anzufassen. */
object Dng {
    private const val TAG_BASELINE_EXPOSURE = 50730
    private const val TYPE_SRATIONAL = 10

    /**
     * Fügt dem ersten IFD die DNG-Angabe BaselineExposure hinzu. Das IFD wird mit dem neuen
     * Eintrag ans Dateiende kopiert und der Kopf darauf umgestellt; alle anderen Daten bleiben, wo sie sind.
     */
    fun withBaselineExposure(dng: ByteArray, ev: Double): ByteArray {
        val le = dng[0] == 'I'.code.toByte()
        fun u16(p: Int) = if (le) (dng[p].toInt() and 0xFF) or ((dng[p + 1].toInt() and 0xFF) shl 8)
        else ((dng[p].toInt() and 0xFF) shl 8) or (dng[p + 1].toInt() and 0xFF)
        fun u32(p: Int): Long = if (le) (u16(p).toLong() or (u16(p + 2).toLong() shl 16))
        else ((u16(p).toLong() shl 16) or u16(p + 2).toLong())

        val ifd0 = u32(4).toInt()
        val n = u16(ifd0)
        val entries = ArrayList<Pair<Int, ByteArray>>()
        for (k in 0 until n) {
            val p = ifd0 + 2 + 12 * k
            val tag = u16(p)
            if (tag == TAG_BASELINE_EXPOSURE) return dng   // schon vorhanden
            entries += tag to dng.copyOfRange(p, p + 12)
        }
        val next = dng.copyOfRange(ifd0 + 2 + 12 * n, ifd0 + 2 + 12 * n + 4)

        val start = dng.size + (dng.size and 1)               // auf gerade Adresse
        val count = n + 1
        val valuePos = start + 2 + 12 * count + 4
        val out = ByteArrayOutputStream(valuePos + 8)
        out.write(dng)
        if (dng.size and 1 == 1) out.write(0)

        fun w16(v: Int) { if (le) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) } else { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) } }
        fun w32(v: Long) { if (le) { w16((v and 0xFFFF).toInt()); w16(((v shr 16) and 0xFFFF).toInt()) } else { w16(((v shr 16) and 0xFFFF).toInt()); w16((v and 0xFFFF).toInt()) } }

        val mine = ByteArrayOutputStream()
        entries += TAG_BASELINE_EXPOSURE to ByteArray(0)
        entries.sortBy { it.first }
        w16(count)
        for ((tag, bytes) in entries) {
            if (tag == TAG_BASELINE_EXPOSURE) {
                w16(tag); w16(TYPE_SRATIONAL); w32(1); w32(valuePos.toLong())
            } else {
                out.write(bytes)
            }
        }
        out.write(next)
        val num = Math.round(ev * 100).toInt()
        w32(num.toLong() and 0xFFFFFFFFL)
        w32(100)
        mine.close()

        val result = out.toByteArray()
        // Kopf: Zeiger auf das erste IFD umstellen
        val pos = start.toLong()
        if (le) {
            result[4] = (pos and 0xFF).toByte(); result[5] = ((pos shr 8) and 0xFF).toByte()
            result[6] = ((pos shr 16) and 0xFF).toByte(); result[7] = ((pos shr 24) and 0xFF).toByte()
        } else {
            result[4] = ((pos shr 24) and 0xFF).toByte(); result[5] = ((pos shr 16) and 0xFF).toByte()
            result[6] = ((pos shr 8) and 0xFF).toByte(); result[7] = (pos and 0xFF).toByte()
        }
        return result
    }
}
