package com.wielandkloimstein.focus

import org.junit.Assert.assertEquals
import org.junit.Test

class DngTest {
    private fun le16(b: ByteArray, p: Int) = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, p: Int) = le16(b, p) or (le16(b, p + 2) shl 16)

    @Test
    fun addsBaselineExposureSorted() {
        // Minimal-TIFF: Kopf + IFD mit 2 Einträgen (256 Breite, 51000 erfunden), nächstes IFD 0
        val t = ByteArray(8 + 2 + 24 + 4)
        "II".forEachIndexed { i, c -> t[i] = c.code.toByte() }
        t[2] = 42; t[4] = 8
        t[8] = 2
        t[10] = 0x00; t[11] = 0x01; t[12] = 3; t[14] = 1; t[18] = 100     // Tag 256
        t[22] = (51000 and 0xFF).toByte(); t[23] = (51000 shr 8).toByte(); t[24] = 3; t[26] = 1; t[30] = 7
        val out = Dng.withBaselineExposure(t, 2.5)
        val ifd = le32(out, 4)
        assertEquals(3, le16(out, ifd))
        assertEquals(256, le16(out, ifd + 2))
        assertEquals(50730, le16(out, ifd + 14))
        assertEquals(51000, le16(out, ifd + 26))
        val vp = le32(out, ifd + 14 + 8)
        assertEquals(250, le32(out, vp))
        assertEquals(100, le32(out, vp + 4))
    }
}
