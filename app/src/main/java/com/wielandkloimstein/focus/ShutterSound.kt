package com.wielandkloimstein.focus

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * Auslösegeräusch (Spezifikation 4.5). ✅ 22:12 Werte aus dem Klanglabor (Artifact 8d0a3898…):
 * funktionell und immer ähnlich; ein Klick beim Öffnen, ein heller Klick beim Schließen.
 * Damit 1/1000, 1/250, 1/30 und 1/15 s unterscheidbar sind, wird der Abstand unter 1/4 s logarithmisch
 * gedehnt (35 ms bei 1/1000 s), ab 1/4 s gilt Echtzeit. Bei einem Problem (Verwacklungs-Rot oder AF nicht
 * bestätigt) liegt beim Schließen zusätzlich ein leiser heller Ton darüber.
 * Gleiche Rechnung wie im Klanglabor. Still bei stumm/Vibration; Lautstärke = Medienlautstärke.
 */
class ShutterSound(private val context: Context) {

    /** Werte aus dem Klanglabor (✅ Nutzer 2026-12-07 22:12) */
    object Lab {
        const val CLICK_HZ = 2200f
        const val CLICK_MS = 4.9f
        const val NOISE = 0.76f
        const val CLOSE_RATIO = 1.21f
        const val LEVEL = 0.7f
        const val BODY = 0.2f
        const val BODY_HZ = 160f
        const val BODY_MS = 13f
        const val GAP_MIN_MS = 35f
        const val REAL_FROM_S = 0.25
        const val WARN_HZ = 3800f
        const val WARN_MS = 100f
        const val WARN_LEVEL = 0.11f
    }

    companion object {
        private const val SR = 44_100

        /** Hörbarer Abstand zwischen Öffnen und Schließen (s): unter 1/4 s gedehnt, sonst Echtzeit. */
        fun gapSeconds(t: Double): Double {
            val r = Lab.REAL_FROM_S
            val g0 = maxOf(Lab.GAP_MIN_MS / 1000.0, 0.0005)
            if (t >= r || g0 >= r) return t
            val a = maxOf(0.0, (ln(t) - ln(1.0 / 1000)) / (ln(r) - ln(1.0 / 1000)))
            return maxOf(t, exp(ln(g0) + a * (ln(r) - ln(g0))))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var open: AudioTrack? = null
    private var close: AudioTrack? = null
    private var warnTone: AudioTrack? = null
    private var closeTask: Runnable? = null

    var enabled: Boolean = false
        set(v) {
            field = v
            if (v && open == null) build() else if (!v) release()
        }

    /** Ist das Handy laut geschaltet? Sonst bleibt die App still. */
    fun audible(): Boolean =
        context.getSystemService(AudioManager::class.java)?.ringerMode == AudioManager.RINGER_MODE_NORMAL

    /** Zu Beginn der Belichtung aufrufen. */
    fun play(exposureNs: Long, warning: Boolean) {
        if (!enabled || !audible()) return
        val o = open ?: return
        closeTask?.let { main.removeCallbacks(it) }
        restart(o)
        val delayMs = (gapSeconds(exposureNs / 1e9) * 1000).toLong()
        val task = Runnable {
            closeTask = null
            close?.let { restart(it) }
            if (warning) warnTone?.let { restart(it) }
        }
        closeTask = task
        main.postDelayed(task, delayMs)
    }

    fun release() {
        closeTask?.let { main.removeCallbacks(it) }
        closeTask = null
        listOf(open, close, warnTone).forEach { runCatching { it?.release() } }
        open = null; close = null; warnTone = null
    }

    private fun restart(t: AudioTrack) {
        runCatching {
            if (t.playState != AudioTrack.PLAYSTATE_STOPPED) t.stop()
            t.reloadStaticData()
            t.play()
        }
    }

    // ---------- Klänge erzeugen (wie im Klanglabor) ----------

    private fun build() {
        release()
        open = track(buf(120) { b ->
            click(b, 0f, Lab.CLICK_HZ, Lab.CLICK_MS, Lab.NOISE, Lab.LEVEL, 11)
            body(b, 0f, Lab.BODY_HZ, Lab.BODY_MS, Lab.BODY * Lab.LEVEL)
        })
        close = track(buf(120) { b ->
            click(b, 0f, Lab.CLICK_HZ * Lab.CLOSE_RATIO, Lab.CLICK_MS, Lab.NOISE, Lab.LEVEL * 0.9f, 13)
            body(b, 0f, Lab.BODY_HZ * 0.95f, Lab.BODY_MS, Lab.BODY * Lab.LEVEL * 0.9f)
        })
        warnTone = track(buf(Lab.WARN_MS.toInt() + 5) { b -> tone(b, Lab.WARN_HZ, Lab.WARN_MS, Lab.WARN_LEVEL) })
    }

    private fun buf(ms: Int, fill: (FloatArray) -> Unit): FloatArray = FloatArray(SR * ms / 1000).also(fill)

    /** Klick: Sinus mit kurzem Abklingen plus gefiltertes Rauschen (gleicher Zufallsgenerator wie im Labor) */
    private fun click(b: FloatArray, atS: Float, f: Float, ms: Float, noise: Float, amp: Float, seed: Long) {
        val s0 = (atS * SR).toInt()
        var r = seed
        var prev = 0f
        var y = 0f
        for (i in s0 until b.size) {
            val t = (i - s0).toFloat() / SR
            if (t > 0.06f) break
            val env = exp(-t * 1000f / ms) * minOf(1f, t * 1000f / 0.2f)
            r = (r * 16807) % 2147483647
            val n = (r / 1073741823.5 - 1).toFloat()
            val hp = n - prev
            prev = n
            y += 0.6f * (hp - y)
            b[i] += amp * env * ((1 - noise) * sin(2.0 * PI * f * t).toFloat() + noise * 1.6f * y)
        }
    }

    /** Kurzer Gehäuseklang: vier gedämpfte Eigenschwingungen */
    private fun body(b: FloatArray, atS: Float, f0: Float, ms: Float, amp: Float) {
        if (amp <= 0f) return
        val s0 = (atS * SR).toInt()
        val m = floatArrayOf(1f, 1.56f, 2.29f, 3.3f)
        val g = floatArrayOf(1f, 0.7f, 0.45f, 0.25f)
        for (i in s0 until b.size) {
            val t = (i - s0).toFloat() / SR
            if (t > ms * 6 / 1000f) break
            var v = 0f
            for (k in 0 until 4) v += g[k] * exp(-t * 1000f / (ms / (1 + k * 0.35f))) * sin(2.0 * PI * f0 * m[k] * t + k).toFloat()
            b[i] += amp * 0.5f * v * minOf(1f, t * 1000f)
        }
    }

    /** Warnton: kurzer heller Sinus mit weichem Ein- und Ausblenden */
    private fun tone(b: FloatArray, f: Float, ms: Float, amp: Float) {
        val n = (ms / 1000f * SR).toInt()
        for (i in 0 until minOf(n, b.size)) {
            val t = i.toFloat() / SR
            val e = minOf(1f, i / (SR * 0.003f)) * minOf(1f, (n - i) / (SR * 0.008f))
            b[i] += amp * 0.6f * e * sin(2.0 * PI * f * t).toFloat()
        }
    }

    private fun track(data: FloatArray): AudioTrack? = runCatching {
        val pcm = ShortArray(data.size) { (data[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        t.write(pcm, 0, pcm.size)
        t
    }.getOrNull()
}
