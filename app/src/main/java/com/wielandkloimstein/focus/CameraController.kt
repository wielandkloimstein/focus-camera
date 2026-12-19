package com.wielandkloimstein.focus

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Kamera-Technik (Camera2). Seit Build 49 läuft der Sucher über die logische Kamera (Zoomfaktor; sie wählt die Linse selbst).
 * In derselben Sitzung liegen JPEG und RAW von Ultraweit, Haupt und Tele bereit. Ruht der Zoom im 2×-Bereich, wird die Sitzung
 * an den 2×-Sensorausschnitt gebunden (Option B, configurePhysical). Zoom innerhalb einer Linse = Ausschnitt: im JPEG einmal
 * zugeschnitten, das RAW (DNG) enthält immer den ganzen Sensor der Foto-Linse.
 */
class CameraController(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onPreviewRunning()
        /** Wechsel beginnt; shownMm = Bildwinkel (KB-mm), den der Sucher bis jetzt zeigte */
        fun onLensChanging(shownMm: Float)
        fun onLensConfigured()
        fun onCropChanged(crop: Float)
        fun onCameraProblem(text: String?)
        fun onFrame(info: FrameInfo)
        fun onCaptureStarted(latencyMs: Long?)
        fun onSaved(info: String, ok: Boolean)
        fun onBusyChanged(busy: Boolean)
        /** Belichtung eines Fotos abgeschlossen (oder fehlgeschlagen): Auslöser evtl. wieder bereit */
        fun onShotDone()
        /** Build 52: JPEG ist vollständig gespeichert (Datei und EXIF fertig); auf dem Hauptthread */
        fun onPhotoSaved(uri: Uri, name: String) {}
    }

    data class FrameInfo(
        val exposureNs: Long,
        val iso: Int,
        val aperture: Float,
        val afState: Int,
        val physicalId: String?,
        val zoom: Float,
        /** Fokus-Entfernung in Dioptrien (1/m), 0 = unendlich */
        val focusDpt: Float = 0f
    )

    /** Bildverarbeitung des JPEG: 0 = aus, 1 = gering, 2 = Standard */
    /** ✅ 2026-12-07 23:47 fest „gering“ (Einstellung entfernt): 0 = aus, 1 = gering, 2 = Standard */
    var processing = 1

    var zoomRange = 0.51f..30f
        private set
    var evStep = 1f / 6f
        private set
    val physicalEq = mutableMapOf<String, Int>()
    private val physicalEqF = mutableMapOf<String, Float>()

    /** Build 49: JPEG- und RAW-Leser je Basislinse in der logischen Sitzung */
    private val photoReaders = mutableMapOf<String, Pair<ImageReader, ImageReader?>>()
    /** Linse, die die logische Kamera gerade für den Sucher nutzt */
    @Volatile var liveLens: String? = null
        private set
    private fun closePhotoReaders() {
        photoReaders.values.forEach { (j, r) -> try { j.close() } catch (e: Exception) { }; try { r?.close() } catch (e: Exception) { } }
        photoReaders.clear()
    }
    /** Ausschnitt des Fotos innerhalb einer Linse (JPEG wird so zugeschnitten) */
    fun photoCropFor(lens: String?): Float = (zoomMm / eqOf(lens) * vfFix(lens)[0]).coerceAtLeast(1f)

    /** 1.0.9: aktuelle Fokusentfernung in Dioptrien (0 = unbekannt) */
    private fun focusDptNow(): Float = lockedFocusDpt ?: lastResult?.let { lensResult(it).get(CaptureResult.LENS_FOCUS_DISTANCE) } ?: 0f

    /** 1.0.9: Korrektur Sucher ↔ Foto für die Foto-Linse beim aktuellen Zoom und Fokus (Rules.viewfinderFix) */
    fun vfFix(lens: String?): FloatArray = Rules.viewfinderFix(eqOf(lens), zoomMm, focusDptNow())

    /**
     * Build 52 (✅ 2026-12-09 08:51): Ab 110 mm kommt das Foto aus der Tele, auch wenn die Kamera im Sucher noch die Haupt zeigt
     * (sie wechselt erst bei ca. 4,95×; 110 mm wäre sonst ein Haupt-Crop mit 0,6 MP).
     * 💡 Nur wenn die Fokusentfernung mindestens TELE_PHOTO_MIN_CM beträgt, sonst bleibt es die Sucher-Linse (Haupt-Crop).
     * Läuft im logischen Sucher; Ergebnis = Linse, aus der ein Foto jetzt käme.
     */
    private fun choosePhotoLens(): String? {
        val view = liveLens?.takeIf { it in photoReaders } ?: lensMain
        val dpt = lockedFocusDpt ?: lastResult?.let { lensResult(it).get(CaptureResult.LENS_FOCUS_DISTANCE) } ?: 0f
        val cm = if (dpt > 0.01f) 100f / dpt else Float.MAX_VALUE
        // Review: Regel in Rules.photoLensChoice (ohne Android, mit Tests); hier nur die Zuordnung zu den Linsen
        val t = lensTele?.takeIf { it in photoReaders }
        val m = lensMain?.takeIf { it in photoReaders }
        return when (Rules.photoLensChoice(zoomMm, cm, view != null && view == t, m?.let { eqOf(it) }, t?.let { eqOf(it) })) {
            Rules.PHOTO_TELE -> t
            Rules.PHOTO_MAIN -> m
            else -> view
        }
    }

    /** Build 58: KB-Brennweite der Linse, die der Sucher gerade nutzt (0 im 2×-Modus) */
    fun viewLensEqMm(): Float { val l = liveLens; val t = twoXActive; return if (t != null) eqOf(t) else if (l != null) eqOf(l) else 0f }

    // ---------- Build 74: Farbe und Belichtung beim Wechsel in den 2×-Ausschnitt übernehmen ----------
    private class Carry(val gains: android.hardware.camera2.params.RggbChannelVector?, val transform: android.hardware.camera2.params.ColorSpaceTransform?,
                        val expNs: Long, val iso: Int, val frameNs: Long)
    @Volatile private var lastLogical: Carry? = null
    /** Werte des logischen Suchers, die der 2×-Ausschnitt übernimmt (null im logischen Sucher) */
    @Volatile private var carry: Carry? = null
    /** Bis zu diesem Zeitpunkt (uptime ms) startet der 2×-Ausschnitt mit Zeit und ISO des logischen Suchers */
    @Volatile private var carryAeUntil = 0L
    /** Diagnose: Farbverstärkung R/B vorher (logisch) und jetzt */
    fun awbDiag(): String {
        val c = carry ?: return ""
        val g = c.gains ?: return ""
        val now = lastResult?.let { lensResult(it).get(CaptureResult.COLOR_CORRECTION_GAINS) }
        return String.format(Locale.US, " · awb carry R %.2f B %.2f → R %.2f B %.2f%s", g.red, g.blue,
            now?.red ?: 0f, now?.blue ?: 0f, if (android.os.SystemClock.uptimeMillis() < carryAeUntil) " · ae carry" else "")
    }

    /** Build 73: Ausrichtung des 2×-Ausschnitts an das Bild davor (Mitte des Ausschnitts in Sensor-Bruchteilen), null = mittig */
    @Volatile var alignCenter: Pair<Float, Float>? = null

    /** Build 73: Nahhalt aktiv: ab 110 mm zeigt der Sucher den Haupt-2×-Ausschnitt statt der logischen Kamera */
    fun mainHoldActive(): Boolean {
        val t = lensTele ?: return false
        val m2 = lensMain?.let { twoX[it] } ?: return false
        return twoXActive == m2 && zoomMm >= eqOf(t) * 0.999f
    }

    /** Build 54 (Messfahrt): Linse, aus der ein Foto jetzt käme */
    fun photoLensNow(): String? =
        if (twoXActive == null && session != null) choosePhotoLens() else (activeLens ?: liveLens)

    private val buildNumber: Long by lazy {
        try { context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode } catch (e: Exception) { 0L }
    }

    fun lensRole(id: String?): String {
        if (id == null) return "?"
        if (id == lensUw) return "UW"
        if (id == lensMain) return "main"
        if (id == lensTele) return "tele"
        return if (twoX.containsValue(id)) "2x-crop of ${lensRole(baseOf(id))}" else "?"
    }

    /** Build 52: EXIF-Kennung (ASCII), damit jede Prüfung eindeutig ist: Foto-Linse, Sucher-Linse, Zoom, Grundbrennweite */
    private fun exifNote(shot: Shot): String {
        val base = eqOf(shot.lens)
        fun l(id: String?) = if (id == null) "?" else "$id ${lensRole(id)} ${physicalEq[id] ?: "?"}mm"
        return String.format(
            Locale.US, "Focus build %d | photo lens %s | viewfinder lens %s | zoom %d mm (%.2fx) | base %d mm | crop %.2fx%s",
            buildNumber, l(shot.lens), l(shot.viewLens), shot.mm.roundToInt(), shot.mm / Config.MAIN_EQ_MM,
            base.roundToInt(), shot.crop, if (shot.twoXMode) " | 2x mode" else ""
        ) + shot.vfNote + shot.alignNote
    }

    /** 2×-Ausschnitt, an den die Streams gerade gebunden sind (null = logischer Sucher) */
    @Volatile var activeLens: String? = null
        private set
    /** Ausschnittsfaktor innerhalb der aktiven Linse (≥ 1; im logischen Sucher 1) */
    @Volatile var crop = 1f
        private set
    /** Farbraum der laufenden Sitzung: „P3“ oder „sRGB“ (Kennzeichnung am Histogramm) */
    @Volatile var colorSpaceName = "sRGB"
        private set
    /** Meldet das Gerät Display P3 für Sucher und JPEG? (null = noch unbekannt) */
    var p3Supported: Boolean? = null
        private set
    /** P3 wurde versucht und die Sitzung ließ sich damit nicht einrichten (z. B. zusammen mit RAW) */
    var p3Failed = false
        private set
    /** Bildstabilisierung laut Ergebnis der Kamera (Fehlersuche Ultraweit) */
    @Volatile var stabText = ""
        private set
    /** Ausschnitt und Zoom, die die aktive Linse im Ergebnis meldet */
    @Volatile var resultCropText = ""
    @Volatile var focalText = ""
        private set
    /** Entzerrung, die die Linse gerade wirklich anwendet (aus dem Ergebnis), −1 = unbekannt */
    @Volatile var distortionInResult = -1
        private set

    private val manager = context.getSystemService(CameraManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val saver = Executors.newFixedThreadPool(2)

    private var chars: CameraCharacteristics? = null
    private val physicalChars = mutableMapOf<String, CameraCharacteristics>()
    private var lensUw: String? = null
    private var lensMain: String? = null
    private var lensTele: String? = null
    /** ✅ 2026-12-08 07:04: 2×-Sensorausschnitte (Linse 9, 5, 6 am Pixel 10 Pro XL) – volle 12 MP aus der Sensormitte.
     *  Basislinse → ihr 2×-Partner. Ab der Brennweite des Partners nimmt Focus ihn statt eines Crops. */
    private val twoX = mutableMapOf<String, String>()
    val hasTwoX: Boolean get() = twoX.isNotEmpty()
    /** Zu welcher echten Linse gehört eine (Partner-)Linse? */
    private fun baseOf(l: String?): String? = l?.let { id -> twoX.entries.firstOrNull { it.value == id }?.key ?: id }

    // Review (M4): Zustände, die Haupt- und Kamera-Thread lesen, sind @Volatile
    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var texture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var rawReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var sessionChars: CameraCharacteristics? = null
    private var activeArray = Rect()
    var sensorOrientation = 90
        private set
    private var timestampRealtime = false

    @Volatile private var zoomMm = Config.MAIN_EQ_MM
    @Volatile private var switching = false
    private var evIndex = 0
    private var focusRegion: MeteringRectangle? = null
    /** AF-Lock: fest eingestellte Fokusentfernung (Dioptrien), sonst null */
    @Volatile private var lockedFocusDpt: Float? = null
    @Volatile private var lastResult: TotalCaptureResult? = null
    private var firstFrame = true
    private var framesSinceConfigure = 0
    @Volatile private var closed = true

    // Bilddaten werden sofort kopiert, damit die ImageReader nie volllaufen.
    private class Copied(val isRaw: Boolean, val bytes: ByteArray?, val buffer: ByteBuffer?, val width: Int, val height: Int)

    private class Shot(
        val name: String, val orientation: Int, val tapNs: Long,
        val lens: String?, val crop: Float, val mm: Float,
        /** Build 52: Linse, die der Sucher bei der Aufnahme zeigte (für die EXIF-Kennung) */
        val viewLens: String? = null, val twoXMode: Boolean = false,
        /** Build 73: Mitte des JPEG-Ausschnitts (Bruchteil, 0,5 = mittig), angeglichen an den Sucher im 2×-Modus */
        val cx: Float = 0.5f, val cy: Float = 0.5f,
        /** 1.0.9: angewandte Sucher-Korrektur (für die EXIF-Kennung) */
        val vfNote: String = "",
        /** 1.0.11: sichtbarer Sucherausschnitt beim Auslösen (für die Ausrichtung je Foto), wird nach dem Speichern freigegeben */
        @Volatile var view: Bitmap? = null
    ) {
        @Volatile var alignNote = ""
        var raw: Copied? = null
        var jpeg: Copied? = null
        var result: TotalCaptureResult? = null
        val finished = AtomicBoolean(false)
        val captureDone = AtomicBoolean(false)
        var started = false
        /** Build 49: RAW erwartet (je Aufnahme, weil die Foto-Linse wechseln kann) */
        var expectRaw = true
    }
    private val shotsByTimestamp = mutableMapOf<Long, Shot>()
    private val waitingImages = mutableMapOf<Long, MutableList<Copied>>()
    private val capturing = AtomicInteger(0)   // Aufnahmen, deren Bilddaten noch nicht vollständig da sind
    private fun releaseCapture(shot: Shot) { if (shot.captureDone.compareAndSet(false, true)) capturing.decrementAndGet() }
    private var inFlight = 0         // Aufnahmen, die noch nicht gespeichert sind

    fun isBusy() = inFlight >= Config.MAX_SAVES_IN_FLIGHT
    private val exposing = AtomicInteger(0)    // Aufnahmen, deren Belichtung noch läuft
    /** Auslöser bereit: Kamera läuft, keine Belichtung offen, Puffer nicht voll, kein Linsenwechsel */
    fun canShoot() = session != null && !switching && exposing.get() == 0 && !isBusy()
    /** Auslesezeit des Sensors (Rolling Shutter) aus dem Sucher, 0 = unbekannt */
    @Volatile var skewNs = 0L
        private set
    fun pendingSaves() = inFlight

    /** Review (N3): Speicher-Threads beenden, wenn die Activity endet (laufende Fotos werden noch fertig gespeichert). */
    fun release() { saver.shutdown() }
    fun isSwitching() = switching

    /** Selbsttest (5.2): Ereignisse rund um den Linsenwechsel. Aufruf auf dem Kamera-Thread. */
    @Volatile var trace: ((String, String) -> Unit)? = null
    private fun tr(kind: String, detail: String = "") { trace?.invoke(kind, detail) }
    fun lensName(id: String?): String = id?.let { "$it(${physicalEq[it] ?: "?"}mm)" } ?: "logical"
    /** Linsen für den Bericht: echte Linsen und ihre 2×-Partner */
    fun lensSummary(): String =
        "UW ${lensName(lensUw)}, main ${lensName(lensMain)}, tele ${lensName(lensTele)}; 2× " +
            twoX.entries.joinToString(", ") { "${lensName(it.key)}→${lensName(it.value)}" }

    // ---------- Öffnen und Schließen ----------

    @SuppressLint("MissingPermission")
    fun open(tex: SurfaceTexture) {
        closeToken++   // eine noch wartende verzögerte Schließung gilt nicht mehr
        closed = false
        lockedFocusDpt = null   // neue Kamera-Sitzung: AF-Lock gilt nicht mehr (wie bisher)
        texture = tex
        val t = HandlerThread("kamera").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        h.post {
            try {
                val id = manager.cameraIdList.firstOrNull {
                    manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                } ?: run { problem("No rear camera found – retrying …"); scheduleRetry(); return@post }
                val c = manager.getCameraCharacteristics(id)
                chars = c
                readCharacteristics(c)
                manager.openCamera(id, deviceCallback, h)
            } catch (e: SecurityException) {
                problem(null)
            } catch (e: Exception) {
                problem("Camera could not be opened – retrying …")
                scheduleRetry()
            }
        }
    }

    private fun scheduleRetry() {
        main.postDelayed({
            val tex = texture
            if (!closed && device == null && tex != null) {
                close()
                open(tex)
            }
        }, Config.CAMERA_RETRY_MS)
    }

    /** Wartende verzögerte Schließung (closeSoon); jede andere Schließung oder Öffnung macht sie hinfällig */
    private var closeToken = 0

    /**
     * Review (M1): App geht in den Hintergrund. Wartet eine Aufnahme noch auf Bilddaten, bleibt die Kamera bis zu maxWaitMs offen,
     * damit das gerade ausgelöste Foto noch ankommt; dann schließen. Hauptthread.
     */
    fun closeSoon(maxWaitMs: Long = 1000L) {
        val my = ++closeToken
        val until = SystemClock.uptimeMillis() + maxWaitMs
        main.removeCallbacks(twoXRest)
        fun step() {
            if (my != closeToken) return
            if (capturing.get() == 0 || SystemClock.uptimeMillis() >= until) close() else main.postDelayed({ step() }, 50L)
        }
        step()
    }

    fun close() {
        closeToken++
        closed = true
        main.removeCallbacks(twoXRest)
        twoXActive = null
        try { session?.close() } catch (e: Exception) { }
        try { device?.close() } catch (e: Exception) { }
        session = null
        device = null
        rawReader?.close(); rawReader = null
        jpegReader?.close(); jpegReader = null
        previewSurface?.release(); previewSurface = null
        thread?.quitSafely()
        thread = null
        handler = null
        shotsByTimestamp.clear()
        waitingImages.clear()
        closePhotoReaders()
        liveLens = null
        capturing.set(0)
        exposing.set(0)
        activeLens = null
        switching = false
    }

    private fun readCharacteristics(c: CameraCharacteristics) {
        p3Supported = try {
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
            val prof = c.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES)
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_COLOR_SPACE_PROFILES in caps && prof != null &&
                android.graphics.ColorSpace.Named.DISPLAY_P3 in prof.getSupportedColorSpaces(ImageFormat.JPEG) &&
                android.graphics.ColorSpace.Named.DISPLAY_P3 in prof.getSupportedColorSpaces(ImageFormat.PRIVATE)
        } catch (e: Exception) { false }
        c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { zoomRange = it.lower..it.upper }
        c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { evStep = it.toFloat() }
        timestampRealtime = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        physicalChars.clear()
        physicalEq.clear()
        physicalEqF.clear()
        for (pid in c.physicalCameraIds) {
            try {
                val pc = manager.getCameraCharacteristics(pid)
                physicalChars[pid] = pc
                val f = pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val s = pc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                if (f != null && s != null) {
                    val diag = sqrt(s.width * s.width + s.height * s.height)
                    val eq = f * 43.267f / diag
                    physicalEqF[pid] = eq
                    physicalEq[pid] = eq.roundToInt()
                }
            } catch (e: Exception) { }
        }
        // Die drei echten Linsen: je Zielbrennweite die nächstliegende physische Kamera
        fun nearest(target: Float): String? = physicalEqF.minByOrNull { abs(it.value - target) }?.key
        lensUw = nearest(Config.LENS_EQ[0])
        lensMain = nearest(Config.LENS_EQ[1])
        lensTele = nearest(Config.LENS_EQ[2])
        twoX.clear()
        val bases = setOfNotNull(lensUw, lensMain, lensTele)
        for (b in bases) {
            val eb = physicalEqF[b] ?: continue
            physicalEqF.entries
                .filter { it.key !in bases && abs(it.value / eb - 2f) < 0.25f }
                .minByOrNull { abs(it.value / eb - 2f) }
                ?.let { twoX[b] = it.key }
        }
        zoomRange = (eqOf(lensUw) / Config.MAIN_EQ_MM).coerceAtMost(zoomRange.start)..zoomRange.endInclusive
    }

    private fun eqOf(lens: String?): Float = lens?.let { physicalEqF[it] } ?: Config.MAIN_EQ_MM

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            device = camera
            configureLogical()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            device = null
            problem("Camera in use by another app – retrying …")
            scheduleRetry()
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            device = null
            val text = when (error) {
                ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "Camera in use by another app – retrying …"
                ERROR_CAMERA_DISABLED -> "Camera disabled by the system"
                else -> "Camera error ($error) – retrying …"
            }
            problem(text)
            scheduleRetry()
        }
    }

    // ---------- Build 50: 2×-Modus (Option B, ✅ 23:01: Auslösen und Bildqualität vor ruckelfreiem Zoom) ----------

    /** 2×-Ausschnitt, auf den die Sitzung gerade gebunden ist (sonst null = logischer Sucher) */
    @Volatile var twoXActive: String? = null
        private set
    /** Logischer Sucher aktiv (nicht im 2×-Modus) */
    private val inLogical get() = twoXActive == null

    /** Welcher 2×-Ausschnitt gehört zur Brennweite? Haupt-2× von ihrer Brennweite bis unter die Tele, Tele-2× darüber. */
    private fun twoXZone(mm: Float): String? {
        val m = lensMain; val t = lensTele
        val p5 = m?.let { twoX[it] }; val p6 = t?.let { twoX[it] }
        return when {
            // Build 73: Nahhalt – ab der Tele-Brennweite in der Nähe der Haupt-2×-Ausschnitt (keine Sprünge Tele ↔ Haupt)
            nearHold && p5 != null && t != null && mm >= eqOf(t) * 0.999f -> p5
            p6 != null && mm >= eqOf(p6) * 0.999f -> p6
            p5 != null && mm >= eqOf(p5) * 0.999f && (t == null || mm < eqOf(t) * 0.999f) -> p5
            else -> null
        }
    }

    /** Optimierung läuft (MP-Zahl gedimmt): Zoom steht im 2×-Bereich, der 2×-Ausschnitt ist aber (noch) nicht aktiv */
    fun twoXPending(): Boolean { val z = twoXZone(zoomMm); return z != null && twoXActive != z }

    /** Review (H2): Wartet eine Aufnahme noch auf Bilddaten? Dann keinen Sitzungswechsel (er schlösse ihre Leser, das Foto ginge verloren). */
    private fun busyCapturing() = capturing.get() > 0

    private val twoXRest = object : Runnable {
        override fun run() {
            val self = this
            val z = twoXZone(zoomMm)
            if (closed || z == null || twoXActive != null) return
            // Build 55: läuft gerade ein Wechsel (z. B. Rückkehr aus dem 2×-Modus), kurz später erneut versuchen; Review (H2): ebenso während einer Aufnahme
            if (switching || session == null || busyCapturing()) { main.postDelayed(self, 150L); return }
            handler?.post {
                if (busyCapturing()) { main.postDelayed(self, 100L); return@post }
                if (!switching && twoXActive == null && twoXZone(zoomMm) == z) { twoXActive = z; twoXZoomMm = zoomMm; tr("twoX_on", lensName(z)); configurePhysical(z) }
            }
        }
    }

    /** Hat sich der Zoom seit dem Einschalten des 2×-Modus bewegt? */
    private fun twoXMoved(): Boolean = twoXActive != null && abs(zoomMm - twoXZoomMm) > twoXZoomMm * 0.002f

    /**
     * Build 50: jede Zoom-Bewegung verlässt den 2×-Modus (zurück zum logischen Sucher). Kamera-Thread.
     * Review (H2, H3): wartet, bis keine Aufnahme mehr auf Bilddaten wartet und ein laufender Wechsel fertig ist; vorher ging
     * die Bewegung während des Einrichtens verloren und der Sucher blieb im 2×-Bild stehen.
     */
    private fun leaveTwoXIfMoved() {
        val h = handler ?: return
        if (closed || !twoXMoved()) return
        if (switching || busyCapturing()) { h.postDelayed({ leaveTwoXIfMoved() }, 50L); return }
        configureLogical()
    }

    private fun configurePhysical(lens: String?) {
        val camera = device ?: return
        val h = handler ?: return
        val tex = texture ?: return
        tr("cfg_start", "${lensName(activeLens)}>${lensName(lens)}")
        alignCenter = null
        // Build 74: Farbe und Belichtung des logischen Suchers mitnehmen (nur logisch → 2×)
        if (activeLens == null && lens != null) {
            carry = lastLogical
            carryAeUntil = Long.MAX_VALUE   // bis das Einrichten fertig ist (dann CARRY_AE_MS)
        } else if (lens == null) carry = null
        val shownMm = if (activeLens == null) zoomMm else eqOf(activeLens) * crop
        switching = true
        main.post { listener.onLensChanging(shownMm) }
        try { session?.close() } catch (e: Exception) { }
        session = null
        rawReader?.close(); rawReader = null
        jpegReader?.close(); jpegReader = null
        previewSurface?.release(); previewSurface = null

        val c = lens?.let { physicalChars[it] } ?: chars!!
        sessionChars = c
        activeLens = lens
        activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4080, 3072)
        sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val previewSize = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
            .maxByOrNull { it.width } ?: Size(1440, 1080)
        tex.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface = Surface(tex)
        val jpegSize = map.getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width * it.height }!!
        val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
        jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 5).also {
            it.setOnImageAvailableListener({ r -> acquire(r) }, h)
        }
        rawReader = rawSize?.let { s ->
            ImageReader.newInstance(s.width, s.height, ImageFormat.RAW_SENSOR, 5).also {
                it.setOnImageAvailableListener({ r -> acquire(r) }, h)
            }
        }
        fun out(s: Surface) = OutputConfiguration(s).apply { lens?.let { setPhysicalCameraId(it) } }
        val outputs = mutableListOf(out(previewSurface!!), out(jpegReader!!.surface))
        rawReader?.let { outputs += out(it.surface) }
        firstFrame = true
        framesSinceConfigure = 0
        focusRegion = null
        // Review (H1): AF-Lock bleibt beim Wechsel in den 2×-Ausschnitt (gleiche Linse, gleiche Fokusentfernung); Linsenwechsel löst ihn in der Anzeige
        var useP3 = p3Supported == true && !p3Failed
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            { r -> h.post(r) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    tr("cfg_done")
                    problem(null)
                    main.post { listener.onLensConfigured() }
                    // Build 74: Belichtung des logischen Suchers nur für die ersten Bilder, dann wieder Automatik
                    if (carry != null) {
                        carryAeUntil = android.os.SystemClock.uptimeMillis() + Config.CARRY_AE_MS
                        h.postDelayed({ if (session === s && !switching) updatePreview() }, Config.CARRY_AE_MS + 20L)
                    }
                    updatePreview()
                    switching = false
                    applyCrop()
                    // Review (H3): Wurde während des Einrichtens gezoomt, sofort zurück zum logischen Sucher
                    leaveTwoXIfMoved()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    tr("cfg_fail")
                    switching = false
                    if (useP3) {
                        // P3 geht hier nicht (z. B. zusammen mit RAW): ohne P3 noch einmal
                        p3Failed = true
                        h.post { configurePhysical(lens) }
                        return
                    }
                    problem("Lens ${lens ?: "?"} could not be set up")
                }
            }
        )
        if (useP3) {
            try { config.setColorSpace(android.graphics.ColorSpace.Named.DISPLAY_P3) } catch (e: Exception) { useP3 = false }
        }
        colorSpaceName = if (useP3) "P3" else "sRGB"
        try {
            camera.createCaptureSession(config)
        } catch (e: Exception) {
            if (useP3) {
                p3Failed = true
                switching = false
                h.post { configurePhysical(lens) }
            } else {
                switching = false
                problem("Lens ${lens ?: "?"} could not be set up")
            }
        }
    }

    /** Build 49: eine Sitzung – logischer Sucher (Zoomfaktor) + JPEG/RAW je Basislinse. Läuft auf dem Kamera-Thread. */
    private fun configureLogical() {
        val camera = device ?: return
        val h = handler ?: return
        val tex = texture ?: return
        tr("cfg_start", "logical")
        alignCenter = null
        carry = null
        val shownMm = if (activeLens == null) zoomMm else eqOf(activeLens) * crop
        twoXActive = null
        switching = true
        main.post { listener.onLensChanging(shownMm) }
        try { session?.close() } catch (e: Exception) { }
        session = null
        closePhotoReaders()
        rawReader?.close(); rawReader = null
        jpegReader?.close(); jpegReader = null
        previewSurface?.release(); previewSurface = null
        val c = chars ?: return
        sessionChars = c
        activeLens = null
        liveLens = null
        activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4080, 3072)
        sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val previewSize = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
            .maxByOrNull { it.width } ?: Size(1440, 1080)
        tex.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface = Surface(tex)
        val outputs = mutableListOf(OutputConfiguration(previewSurface!!))
        for (id in listOfNotNull(lensUw, lensMain, lensTele).distinct()) {
            val pm = physicalChars[id]?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val js = pm.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height } ?: continue
            val rs = pm.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
            val jr = ImageReader.newInstance(js.width, js.height, ImageFormat.JPEG, 3).also { it.setOnImageAvailableListener({ r -> acquire(r) }, h) }
            val rr = rs?.let { z -> ImageReader.newInstance(z.width, z.height, ImageFormat.RAW_SENSOR, 3).also { it.setOnImageAvailableListener({ r -> acquire(r) }, h) } }
            photoReaders[id] = jr to rr
            outputs += OutputConfiguration(jr.surface).apply { setPhysicalCameraId(id) }
            rr?.let { outputs += OutputConfiguration(it.surface).apply { setPhysicalCameraId(id) } }
        }
        firstFrame = true
        framesSinceConfigure = 0
        focusRegion = null
        // Review (H1): AF-Lock bleibt beim Verlassen des 2×-Modus (gleiche Linse); beim Öffnen der Kamera wird er gelöst (open)
        colorSpaceName = "sRGB"
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, { r -> h.post(r) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    tr("cfg_done")
                    problem(null)
                    main.post { listener.onLensConfigured() }
                    updatePreview()
                    switching = false
                    applyCrop()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    tr("cfg_fail")
                    switching = false
                    problem("Camera could not be set up")
                }
            })
        try { camera.createCaptureSession(config) } catch (e: Exception) {
            switching = false
            problem("Camera could not be set up")
        }
    }

    private fun problem(text: String?) {
        main.post { listener.onCameraProblem(text) }
    }

    // ---------- Sucher ----------

    private fun baseRequest(template: Int): CaptureRequest.Builder {
        val camera = device!!
        val lens = activeLens
        val b = if (lens != null) camera.createCaptureRequest(template, setOf(lens)) else camera.createCaptureRequest(template)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
        if (lens != null) try { b.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex, lens) } catch (e: Exception) { }
        // Keine digitale Aufhellung nach dem RAW: sonst ist das DNG dunkler als Sucher und JPEG
        val boost = (sessionChars?.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
            ?: chars?.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE))?.lower
        if (boost != null) {
            b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, boost)
            if (lens != null) try { b.setPhysicalCameraKey(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, boost, lens) } catch (e: Exception) { }
        }
        b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_DISABLED)
        // Build 74: im 2×-Ausschnitt Weißabgleich des logischen Suchers festhalten, Belichtung kurz übernehmen
        val c = carry
        if (lens != null && c != null) {
            fun <T> both(k: CaptureRequest.Key<T>, v: T) { b.set(k, v); try { b.setPhysicalCameraKey(k, v, lens) } catch (e: Exception) { } }
            val g = c.gains; val tf = c.transform
            if (g != null && tf != null) {
                both(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                both(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                both(CaptureRequest.COLOR_CORRECTION_GAINS, g)
                both(CaptureRequest.COLOR_CORRECTION_TRANSFORM, tf)
            }
            if (c.expNs > 0L && c.iso > 0 && android.os.SystemClock.uptimeMillis() < carryAeUntil) {
                both(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                both(CaptureRequest.SENSOR_EXPOSURE_TIME, c.expNs)
                both(CaptureRequest.SENSOR_SENSITIVITY, c.iso)
                if (c.frameNs > 0L) both(CaptureRequest.SENSOR_FRAME_DURATION, c.frameNs)
            }
        }
        // Build 49: logische Kamera, Zoom über CONTROL_ZOOM_RATIO (die Kamera wählt die Linse selbst)
        if (lens == null) {
            val lr = chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val zr = zoomMm / Config.MAIN_EQ_MM
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, if (lr != null) zr.coerceIn(lr.lower, lr.upper) else zr)
        }
        // Elektronische Stabilisierung ausdrücklich aus (Ursache des engen Ultraweit-Bilds, 2026-12-07).
        // Ohne Angabe schaltet das Pixel sie ein und schneidet Rand ab. Optische Stabilisierung bleibt unberührt.
        // Test Tele-Vergleich: bei der Tele auf Wunsch an.
        val eis = if (Prefs.teleEis(context) && lens != null && baseOf(lens) == lensTele)
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eis)
        if (lens != null) try { b.setPhysicalCameraKey(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eis, lens) } catch (e: Exception) { }
        val region = focusRegion
        val locked = lockedFocusDpt
        if (locked != null) {
            // AF-Lock: Autofokus aus, Entfernung fest (✅ 19:39)
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, locked)
            if (lens != null) {
                try { b.setPhysicalCameraKey(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF, lens) } catch (e: Exception) { }
                try { b.setPhysicalCameraKey(CaptureRequest.LENS_FOCUS_DISTANCE, locked, lens) } catch (e: Exception) { }
            }
            if (region != null) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
        } else if (region != null) {
            // ✅ 22:04 Tipp setzt nur die Stelle; der AF bleibt dort aktiv und meldet laufend, ob scharf ist.
            // Fixieren macht nur AF-Lock.
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            if (lens != null) {
                try { b.setPhysicalCameraKey(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region), lens) } catch (e: Exception) { }
                try { b.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region), lens) } catch (e: Exception) { }
            }
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        return b
    }

    private fun updatePreview() {
        val s = session ?: return
        try {
            val b = baseRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            // Sitzung wird gerade geschlossen
        }
    }

    /** Ergebnis der aktiven Linse (bei gebundenen Streams genauer als das logische). */
    private fun lensResult(result: TotalCaptureResult): CaptureResult {
        val lens = activeLens ?: liveLens ?: return result
        return try { result.physicalCameraTotalResults[lens] ?: result } catch (e: Exception) { result }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            // Review (N3): ein Fehler beim Auswerten eines Sucherbilds darf die App nicht beenden
            try { onPreviewResult(result) } catch (e: Exception) { }
        }
    }

    private fun onPreviewResult(result: TotalCaptureResult) {
        run {   // Kamera-Thread
            lastResult = result
            if (activeLens == null) try {
                lastLogical = Carry(result.get(CaptureResult.COLOR_CORRECTION_GAINS), result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM),
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L, result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                    result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L)
            } catch (e: Exception) { }
            updateNearHold(lockedFocusDpt ?: (lensResult(result).get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f))
            val id = try { result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) } catch (e: Exception) { null }
            if (id != null && id != liveLens) { liveLens = id; tr("active", lensName(id)) }
            val r = lensResult(result)
            distortionInResult = r.get(CaptureResult.DISTORTION_CORRECTION_MODE) ?: result.get(CaptureResult.DISTORTION_CORRECTION_MODE) ?: -1
            val cr = r.get(CaptureResult.SCALER_CROP_REGION)
            val zr = r.get(CaptureResult.CONTROL_ZOOM_RATIO)
            val lzr = result.get(CaptureResult.CONTROL_ZOOM_RATIO)
            val vs = r.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE) ?: result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
            val ois = r.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE) ?: result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
            skewNs = r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
            stabText = "EIS " + when (vs) { 0 -> "off"; 1 -> "ON"; 2 -> "ON (preview)"; null -> "?"; else -> "$vs" } +
                " · OIS " + when (ois) { 0 -> "off"; 1 -> "on"; null -> "?"; else -> "$ois" }
            resultCropText = "Crop ${cr?.left},${cr?.top} ${cr?.width()}×${cr?.height()} · ZR ${zr ?: "?"} (log. ${lzr ?: "?"})"
            // 1.0.6: Brennweiten und logische Crop-Region (Doku: Bildwinkel = f(Crop, Sensor, Zoom, Brennweite))
            val lcr = result.get(CaptureResult.SCALER_CROP_REGION)
            focalText = "f ${r.get(CaptureResult.LENS_FOCAL_LENGTH) ?: "?"} (log. ${result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: "?"}) · log. crop ${lcr?.left},${lcr?.top} ${lcr?.width()}×${lcr?.height()}"
            val info = FrameInfo(
                exposureNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                aperture = r.get(CaptureResult.LENS_APERTURE) ?: result.get(CaptureResult.LENS_APERTURE) ?: 1.68f,
                afState = r.get(CaptureResult.CONTROL_AF_STATE) ?: result.get(CaptureResult.CONTROL_AF_STATE)
                    ?: CaptureResult.CONTROL_AF_STATE_INACTIVE,
                physicalId = activeLens ?: result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID),
                zoom = crop,
                focusDpt = r.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
            )
            // Neue Linse erst zeigen, wenn ihre Belichtung eingeschwungen ist (kein dunkles Zwischenbild)
            framesSinceConfigure++
            if (framesSinceConfigure == 1) tr("first_frame")
            val ae = r.get(CaptureResult.CONTROL_AE_STATE) ?: result.get(CaptureResult.CONTROL_AE_STATE)
            val settled = ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                ae == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                framesSinceConfigure >= 12
            val announce = firstFrame && settled
            if (announce) { firstFrame = false; tr("settled", "ae=$ae frames=$framesSinceConfigure") }
            main.post {
                if (announce) listener.onPreviewRunning()
                listener.onFrame(info)
            }
        }
    }

    // ---------- Build 73: Nahhalt ab 110 mm ----------
    @Volatile var nearHold = false
        private set
    private var belowOnSince = 0L
    private var aboveOffSince = 0L

    /** Kamera-Thread, je Sucherbild. 💡 Annahme: Die Tele meldet unter ihrer Nahgrenze 60 cm, die Haupt die echte Entfernung. */
    private fun updateNearHold(dpt: Float) {
        val t = lensTele ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val tele = zoomMm >= eqOf(t) * 0.999f
        val cm = if (dpt > 0.01f) 100f / dpt else Float.MAX_VALUE
        if (!tele) { belowOnSince = 0L; aboveOffSince = 0L; if (nearHold) nearHold = false; return }
        belowOnSince = if (cm < Config.NEAR_HOLD_ON_CM) (if (belowOnSince == 0L) now else belowOnSince) else 0L
        aboveOffSince = if (cm >= Config.NEAR_HOLD_OFF_CM) (if (aboveOffSince == 0L) now else aboveOffSince) else 0L
        val was = nearHold
        nearHold = Rules.nearHold(was, if (belowOnSince == 0L) 0L else now - belowOnSince, if (aboveOffSince == 0L) 0L else now - aboveOffSince)
        if (nearHold && !was) {
            tr("near_hold", "on ${cm.roundToInt()} cm")
            main.post { if (twoXActive == null) { main.removeCallbacks(twoXRest); main.postDelayed(twoXRest, Config.TWO_X_REST_MS) } }
        } else if (!nearHold && was) {
            tr("near_hold", "off ${cm.roundToInt()} cm")
            leaveNearHold()
        }
    }

    /** Nahhalt endet (Fokus wieder weit): zurück zur logischen Kamera, sobald nichts mehr läuft. Kamera-Thread. */
    private fun leaveNearHold() {
        val h = handler ?: return
        if (closed || nearHold || !mainHoldActive()) return
        if (switching || busyCapturing()) { h.postDelayed({ leaveNearHold() }, 50L); return }
        configureLogical()
    }

    /** Zoom, bei dem der 2×-Modus eingeschaltet wurde */
    @Volatile private var twoXZoomMm = 0f

    /** Zoom (Faktor zur Hauptkamera). Im logischen Sucher wählt die Kamera die Linse; im 2×-Bereich nach Ruhe der 2×-Ausschnitt. */
    fun setZoom(ratio: Float) {
        if (twoXActive == null) twoXZoomMm = ratio * Config.MAIN_EQ_MM
        zoomMm = ratio * Config.MAIN_EQ_MM
        main.removeCallbacks(twoXRest)
        if (twoXActive != null) {
            // Build 50: jede Zoom-Bewegung verlässt den 2×-Modus (zurück zum logischen Sucher)
            if (twoXMoved()) {
                handler?.post { leaveTwoXIfMoved() }
                // Build 55 (Fix): nach dem Verlassen neu auf Ruhe warten, sonst bleibt der 2×-Ausschnitt aus (Messfahrt 2026-12-09: 70 und 350 mm)
                if (twoXZone(zoomMm) != null) main.postDelayed(twoXRest, Config.TWO_X_REST_MS)
            }
            return
        }
        handler?.post { if (!switching) updatePreview() }
        applyCrop()
        if (twoXZone(zoomMm) != null) main.postDelayed(twoXRest, Config.TWO_X_REST_MS)
    }

    /** Bildwinkel (KB-mm), den der Sucher gerade zeigt: Brennweite der aktiven Linse × Ausschnitt */
    fun displayedMm(): Float = if (inLogical) zoomMm else eqOf(activeLens) * crop

    private fun applyCrop() {
        val eq = eqOf(activeLens)
        val k = if (inLogical) 1f else (zoomMm / eq).coerceAtLeast(1f)
        crop = k
        main.post { listener.onCropChanged(k) }
    }

    fun setEv(ev: Float) {
        val idx = (ev / evStep).roundToInt()
        // Bereich der Kamera (die einzelne Linse meldet hier teils 0…0)
        val range = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            ?.takeIf { it.upper > it.lower } ?: sessionChars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val newIndex = if (range != null) idx.coerceIn(range.lower, range.upper) else idx
        if (newIndex == evIndex) return
        evIndex = newIndex
        handler?.post { updatePreview() }
    }

    /** Tipp-Fokus: nx, ny = Stelle im Sucherbild (0..1, Hochformat, mit Ausschnitt). */
    fun focusAt(nxView: Float, nyView: Float) {
        val h = handler ?: return
        // Stelle im Sucher → Stelle im ganzen Bild der Linse
        val k = crop
        val nx = 0.5f + (nxView - 0.5f) / k
        val ny = 0.5f + (nyView - 0.5f) / k
        h.post {
            val s = session ?: return@post
            val (sx, sy) = when (sensorOrientation) {
                270 -> (1f - ny) to nx
                180 -> (1f - nx) to (1f - ny)
                0 -> nx to ny
                else -> ny to (1f - nx)
            }
            val w = activeArray.width()
            val hgt = activeArray.height()
            val half = (minOf(w, hgt) * 0.05f / k).roundToInt().coerceAtLeast(16)
            val cx = (sx * w).roundToInt().coerceIn(half, w - half)
            val cy = (sy * hgt).roundToInt().coerceIn(half, hgt - half)
            focusRegion = MeteringRectangle(cx - half, cy - half, half * 2, half * 2, MeteringRectangle.METERING_WEIGHT_MAX)
            try {
                val cancel = baseRequest(CameraDevice.TEMPLATE_PREVIEW)
                cancel.addTarget(previewSurface!!)
                cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(cancel.build(), null, h)
                updatePreview()
            } catch (e: Exception) { }
        }
    }

    /** AF-Lock: aktuelle Fokusentfernung fest einstellen. Ergebnis false, wenn keine Entfernung bekannt ist. */
    fun lockFocus(): Boolean {
        val d = lastResult?.let { lensResult(it).get(CaptureResult.LENS_FOCUS_DISTANCE) } ?: return false
        lockedFocusDpt = d
        handler?.post { updatePreview() }
        return true
    }

    fun hasFocusRegion(): Boolean = focusRegion != null

    fun unlockFocus() {
        if (lockedFocusDpt == null) return
        lockedFocusDpt = null
        focusRegion = null
        handler?.post { updatePreview() }
    }

    /** Zurück zum Dauer-Autofokus (nach Zoom oder Linsenwechsel). */
    fun resetFocus() {
        if (focusRegion == null) return
        focusRegion = null
        handler?.post { updatePreview() }
    }

    // ---------- Aufnahme ----------

    /** Löst sofort aus (Auslösepriorität). Ergebnis: vor dem Scharfstellen ja/nein, oder null, wenn gerade nicht möglich. */
    fun capture(deviceOrientation: Int, view: Bitmap? = null): Boolean? {
        val s = session ?: return null
        val h = handler ?: return null
        if (isBusy()) return null
        // Review (H2): erst als „wartet auf Bilddaten“ zählen, dann auf einen Sitzungswechsel prüfen; ein 2×-Wechsel wartet ab jetzt auf dieses Foto
        capturing.incrementAndGet()
        if (switching || session !== s) { capturing.decrementAndGet(); return null }
        val tapNs = SystemClock.elapsedRealtimeNanos()
        val af = lastResult?.let { lensResult(it).get(CaptureResult.CONTROL_AF_STATE) }
        val early = lockedFocusDpt == null && (af == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN ||
            af == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN ||
            af == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED ||
            af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
        val jpegOrientation = (sensorOrientation + deviceOrientation + 360) % 360
        val name = Config.FILE_PREFIX + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        // Build 49: Foto aus der Linse, die der Sucher gerade zeigt
        // Build 52: ab 110 mm Tele, auch wenn der Sucher noch die Haupt zeigt (choosePhotoLens)
        val viewLens = if (inLogical) (liveLens?.takeIf { it in photoReaders } ?: lensMain) else activeLens
        val photoLens = if (inLogical) choosePhotoLens() else activeLens
        val readers = if (inLogical) photoLens?.let { photoReaders[it] } else jpegReader?.let { it to rawReader }
        if (readers == null) { capturing.decrementAndGet(); return null }
        // 1.0.9: im logischen Sucher Mittenversatz aus der Korrekturtabelle, im 2×-Modus die gemessene Ausrichtung
        val fix = if (inLogical) vfFix(photoLens) else null
        val k = if (inLogical) photoCropFor(photoLens) else crop
        val center = if (inLogical) fix?.let { f -> if (abs(f[1]) > 0.005f || abs(f[2]) > 0.005f) Rules.shiftedCropCenter(f[1], f[2], k, sensorOrientation) else null } else alignCenter
        val shot = Shot(name, jpegOrientation, tapNs, photoLens, k, zoomMm, viewLens, !inLogical,
            center?.first ?: 0.5f, center?.second ?: 0.5f,
            fix?.let { String.format(Locale.US, " | vf fix %.4f %+.2f/%+.2f @ %.2f dpt", it[0], it[1], it[2], focusDptNow()) } ?: "", view)
        shot.expectRaw = readers.second != null
        inFlight++
        exposing.incrementAndGet()
        val exposed = AtomicBoolean(false)
        fun exposureDone() { if (exposed.compareAndSet(false, true)) { exposing.decrementAndGet(); main.post { listener.onShotDone() } } }
        notifyBusy()
        // Review (N3): Wächter = 10 s plus Belichtungszeit (bei sehr langen Zeiten sonst „nicht gespeichert“, obwohl das Foto noch kommt)
        val expMs = (lastResult?.let { lensResult(it).get(CaptureResult.SENSOR_EXPOSURE_TIME) } ?: 0L) / 1_000_000
        main.postDelayed({
            exposureDone()
            if (!shot.finished.get()) {
                h.post {
                    shotsByTimestamp.entries.removeAll { it.value === shot }
                    releaseCapture(shot)
                }
                done(shot, "Photo not saved (camera did not deliver all data)", false)
            }
        }, 10_000L + expMs)
        h.post {
            try {
                val b = baseRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                if (inLogical) {
                    // Build 51: Die logische Kamera schneidet auch die Linsen-Streams auf den Zoom zu (und rechnet hoch).
                    // Für das Foto den Zoom auf die Grundbrennweite der Foto-Linse setzen → ganzes Bild der Linse,
                    // Focus schneidet genau einmal zu, ohne Hochrechnen. Sucher nicht als Ziel (er zoomt nicht mit).
                    val lr = chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                    val native = eqOf(photoLens) / Config.MAIN_EQ_MM
                    b.set(CaptureRequest.CONTROL_ZOOM_RATIO, if (lr != null) native.coerceIn(lr.lower, lr.upper) else native)
                } else {
                    b.addTarget(previewSurface!!)
                }
                b.addTarget(readers.first.surface)
                readers.second?.let { b.addTarget(it.surface) }
                b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                applyProcessing(b)
                s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                        shot.started = true
                        shotsByTimestamp[timestamp] = shot
                        waitingImages.remove(timestamp)?.forEach { attach(shot, it) }
                        val latency = if (timestampRealtime) (timestamp - shot.tapNs) / 1_000_000 else null
                        main.post { listener.onCaptureStarted(latency) }
                    }

                    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        shot.result = result
                        exposureDone()
                        tryFinish(shot)
                    }

                    override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                        exposureDone()
                        shotsByTimestamp.entries.removeAll { it.value === shot }
                        releaseCapture(shot)
                        done(shot, "Aufnahme fehlgeschlagen", false)
                    }
                }, h)
            } catch (e: Exception) {
                exposureDone()
                releaseCapture(shot)
                done(shot, "Aufnahme fehlgeschlagen: ${e.message}", false)
            }
        }
        return early
    }

    private fun applyProcessing(b: CaptureRequest.Builder) {
        val c = sessionChars ?: chars ?: return
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty()
        val edge = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList().orEmpty()
        fun pick(available: List<Int>, vararg wanted: Int): Int? = wanted.firstOrNull { it in available }
        val nrMode: Int?
        val edgeMode: Int?
        when (processing) {
            0 -> {
                nrMode = pick(nr, CameraMetadata.NOISE_REDUCTION_MODE_OFF, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                edgeMode = pick(edge, CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST)
            }
            1 -> {
                nrMode = pick(nr, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                edgeMode = pick(edge, CameraMetadata.EDGE_MODE_FAST, CameraMetadata.EDGE_MODE_OFF)
            }
            else -> {
                nrMode = pick(nr, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                edgeMode = pick(edge, CameraMetadata.EDGE_MODE_HIGH_QUALITY, CameraMetadata.EDGE_MODE_FAST)
            }
        }
        val lens = activeLens
        nrMode?.let {
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, it)
            if (lens != null) try { b.setPhysicalCameraKey(CaptureRequest.NOISE_REDUCTION_MODE, it, lens) } catch (e: Exception) { }
        }
        edgeMode?.let {
            b.set(CaptureRequest.EDGE_MODE, it)
            if (lens != null) try { b.setPhysicalCameraKey(CaptureRequest.EDGE_MODE, it, lens) } catch (e: Exception) { }
        }
    }

    private fun acquire(reader: ImageReader) {
        val img = try { reader.acquireNextImage() } catch (e: Exception) { null } ?: return
        val ts = img.timestamp
        val copied = try { copy(img) } catch (e: Exception) { null } finally { img.close() }
        copied ?: return
        val shot = shotsByTimestamp[ts]
        if (shot == null) {
            waitingImages.getOrPut(ts) { mutableListOf() } += copied
            return
        }
        attach(shot, copied)
    }

    private fun copy(img: Image): Copied {
        val plane = img.planes[0]
        val src = plane.buffer
        if (img.format == ImageFormat.JPEG) {
            val bytes = ByteArray(src.remaining())
            src.get(bytes)
            return Copied(false, bytes, null, img.width, img.height)
        }
        // RAW16: Zeilen dicht gepackt kopieren (DngCreator erwartet Zeilenlänge = Breite × 2)
        val rowBytes = img.width * 2
        val dst = ByteBuffer.allocateDirect(rowBytes * img.height)
        val rowStride = plane.rowStride
        if (rowStride == rowBytes) {
            src.limit(minOf(src.capacity(), rowBytes * img.height))
            dst.put(src)
        } else {
            val row = ByteArray(rowBytes)
            for (y in 0 until img.height) {
                src.position(y * rowStride)
                src.get(row, 0, rowBytes)
                dst.put(row)
            }
        }
        dst.rewind()
        return Copied(true, null, dst, img.width, img.height)
    }

    private fun attach(shot: Shot, c: Copied) {
        if (c.isRaw) shot.raw = c else shot.jpeg = c
        tryFinish(shot)
    }

    private fun tryFinish(shot: Shot) {
        val needRaw = shot.expectRaw
        if (shot.jpeg == null || shot.result == null || (needRaw && shot.raw == null)) return
        if (!shotsByTimestamp.entries.removeAll { it.value === shot }) return
        releaseCapture(shot)
        val result = shot.result!!
        val jpeg = shot.jpeg!!
        val raw = shot.raw
        val lensChars = shot.lens?.let { physicalChars[it] }
        try { saver.execute { save(shot, jpeg, raw, result, lensChars) } }
        catch (e: java.util.concurrent.RejectedExecutionException) { done(shot, "Photo not saved (app closed)", false) }
    }

    private fun save(shot: Shot, jpeg: Copied, raw: Copied?, result: TotalCaptureResult, lensChars: CameraCharacteristics?) {
        val name = shot.name
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val notes = mutableListOf<String>()
        var ok = true
        val lensResult: CaptureResult = shot.lens?.let {
            try { result.physicalCameraTotalResults[it] } catch (e: Exception) { null }
        } ?: result

        // JPEG: bei Ausschnitt zuschneiden (ohne Hochrechnen, nur echte Pixel)
        try {
            var bytes = jpeg.bytes!!
            var w = jpeg.width
            var hgt = jpeg.height
            // 1.0.11: Ausschnitt am Sucherbild ausrichten (Erwartung: Tabelle bzw. 2×-Ausrichtung)
            var k = shot.crop; var cx = shot.cx; var cy = shot.cy
            shot.view?.let { v ->
                val r = FrameAlign.locate(bytes, v, k, cx, cy)
                k = r.k; cx = r.cx; cy = r.cy
                shot.alignNote = r.note
                shot.view = null
                v.recycle()
            }
            val doCrop = k > 1.005f || abs(cx - 0.5f) > 0.001f || abs(cy - 0.5f) > 0.001f
            if (doCrop) {
                val cropped = cropJpeg(bytes, k.coerceAtLeast(1f), cx, cy)
                bytes = cropped.first
                w = cropped.second.width
                hgt = cropped.second.height
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Config.PHOTO_FOLDER)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: error("JPEG not created")
            resolver.openOutputStream(uri)!!.use { it.write(bytes) }
            if (doCrop) copyExif(jpeg.bytes!!, uri, shot) else setEq35(uri, shot)
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            // Build 52: Vorschaubild wird aus genau dieser gespeicherten Datei erzeugt (✅ 2026-12-09 08:30)
            main.post { listener.onPhotoSaved(uri, name) }
            notes += "JPEG ${w}×${hgt}"
        } catch (e: Exception) {
            ok = false
            notes += "JPEG error: ${e.message}"
        }

        var baselineEv = 0.0
        var fileBlack = 0f
        var fileWhite = 0
        if (raw != null) {
            // Wertebereich prüfen: Liegen die Daten deutlich unter dem gemeldeten Schwarzwert, passen
            // Daten und Angaben nicht zusammen (z. B. 10-bit-Daten, 14-bit-Angaben) → Daten hochschieben.
            try {
                val c0 = lensChars ?: chars
                val dyn = lensResult.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                val black = dyn?.average()?.toFloat()
                    ?: c0?.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.getOffsetForIndex(0, 0)?.toFloat() ?: 0f
                val white = lensResult.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                    ?: c0?.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 0
                val sb = raw.buffer!!.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val n = sb.remaining()
                // Review (M5): Häufigkeiten statt Sortieren (jeder 7. Wert, wie bisher); gleiche Werte für 0,1 % und 99,9 %, viel schneller
                val hist = IntArray(65536)
                var j = 0
                var i = 0
                while (i < n) { hist[sb.get(i).toInt() and 0xFFFF]++; j++; i += 7 }
                val low = Rules.histValueAt(hist, (j * 0.001).toInt())
                val high = Rules.histValueAt(hist, (j * 0.999).toInt().coerceAtMost(j - 1))
                var shift = 0
                if (black > 32f && low < black * 0.5f) {
                    shift = kotlin.math.round(kotlin.math.ln(black / maxOf(low, 1)) / kotlin.math.ln(2.0)).toInt().coerceIn(1, 6)
                    val wb = raw.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val cap = if (white > 0) white else 65535
                    for (k in 0 until n) {
                        val v = (wb.get(k).toInt() and 0xFFFF) shl shift
                        wb.put(k, minOf(v, cap).toShort())
                    }
                }
                // DngCreator schreibt die festen Schwarz-/Weißwerte der Linse. Weichen die vom
                // tatsächlichen Bereich dieses Bildes ab, Daten linear auf die festen Werte umrechnen.
                val pattern = c0?.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                val bs = if (pattern != null) (0..3).map { pattern.getOffsetForIndex(it % 2, it / 2) }.average().toFloat() else black
                val ws = c0?.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: white
                val bd = black * (1 shl shift)
                val wd = (if (white > 0) white else 65535).toFloat()
                var remap = ""
                if (abs(ws - wd) > 1f || abs(bs - bd) > 1f) {
                    val k = (ws - bs) / (wd - bd)
                    val wb = raw.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    for (q in 0 until n) {
                        val v = (wb.get(q).toInt() and 0xFFFF).toFloat()
                        val o = ((v - bd) * k + bs).roundToInt().coerceIn(0, ws)
                        wb.put(q, o.toShort())
                    }
                    remap = String.format(Locale.US, " · remapped ×%.2f", k)
                }
                fileBlack = bs
                fileWhite = ws
                notes += "RAW image B/W ${black.roundToInt()}/$white · file B/W ${bs.roundToInt()}/$ws · data ${low}…${high}" +
                    (if (shift > 0) " · shifted ×${1 shl shift}" else "") + remap
            } catch (e: Exception) {
                notes += "RAW check: ${e.message}"
            }
            // Grundbelichtung: so viel heller, wie die JPEG-Verarbeitung das Bild gemacht hat
            try {
                baselineEv = estimateBaselineEv(jpeg.bytes!!, raw, fileBlack, fileWhite)
                if (baselineEv > 0.05) notes += String.format(Locale.US, "baseline exposure +%.1f EV", baselineEv)
            } catch (e: Exception) { }
            val candidates = listOfNotNull(lensChars?.let { it to lensResult }, chars?.let { it to (result as CaptureResult) })
            var written = false
            var lastError: Exception? = null
            for ((c, r) in candidates) {
                if (written) break
                try {
                    val creator = DngCreator(c, r)
                    creator.setOrientation(exifOrientation(shot.orientation))
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.dng")
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Config.PHOTO_FOLDER)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(collection, values) ?: error("DNG not created")
                    try {
                        raw.buffer!!.rewind()
                        val mem = ByteArrayOutputStream(raw.width * raw.height * 2 + 1_000_000)
                        creator.writeByteBuffer(mem, Size(raw.width, raw.height), raw.buffer, 0)
                        // Review (M5): ohne Grundbelichtung direkt aus dem Puffer schreiben (eine Kopie von ca. 25 MB weniger)
                        resolver.openOutputStream(uri)!!.use { out ->
                            if (baselineEv > 0.05) {
                                val dng = mem.toByteArray()
                                out.write(try { Dng.withBaselineExposure(dng, baselineEv) } catch (e: Exception) { dng })
                            } else mem.writeTo(out)
                        }
                        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                        written = true
                        notes += "DNG ${raw.width}×${raw.height}"
                    } catch (e: Exception) {
                        resolver.delete(uri, null, null)
                        throw e
                    } finally {
                        creator.close()
                    }
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (!written) {
                ok = false
                notes += "DNG error: ${lastError?.message}"
            }
        } else {
            notes += "no RAW"
        }
        val lens = shot.lens?.let { "Lens $it (${physicalEq[it] ?: "?"} mm)" } ?: "Lens ?"
        val cropText = if (shot.crop > 1.01f) String.format(Locale.US, " · crop %.1f×", shot.crop) else ""
        done(shot, "$lens$cropText · " + notes.joinToString(" · "), ok)
    }

    /** Helligkeitsunterschied JPEG zu RAW in Blenden (linear gemittelt), 0…5. */
    private fun estimateBaselineEv(jpegBytes: ByteArray, raw: Copied, black: Float, white: Int): Double {
        if (white <= 0 || white <= black) return 0.0
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 16 }
        val bmp = android.graphics.BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return 0.0
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        bmp.recycle()
        fun lin(v: Int): Double { val c = v / 255.0; return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4) }
        var js = 0.0
        for (c in px) js += (lin((c shr 16) and 0xFF) + lin((c shr 8) and 0xFF) + lin(c and 0xFF)) / 3.0
        val jMean = js / px.size
        val sb = raw.buffer!!.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val n = sb.remaining()
        var rs = 0.0
        var cnt = 0
        var i = 0
        val range = white - black
        while (i < n) {
            val v = ((sb.get(i).toInt() and 0xFFFF) - black) / range
            rs += v.coerceIn(0f, 1f)
            cnt++
            i += 13
        }
        val rMean = rs / cnt
        if (rMean <= 0.0 || jMean <= 0.0) return 0.0
        return (Math.log(jMean / rMean) / Math.log(2.0)).coerceIn(0.0, 5.0)
    }

    /** Mittiger Zuschnitt des JPEG um den Faktor k, ohne Hochrechnen. */
    private fun cropJpeg(bytes: ByteArray, k: Float, cx: Float = 0.5f, cy: Float = 0.5f): Pair<ByteArray, Size> {
        val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
        try {
            val w = decoder.width
            val h = decoder.height
            val cw = (w / k).roundToInt().coerceIn(16, w)
            val ch = (h / k).roundToInt().coerceIn(16, h)
            // Build 73: Mitte wie der Sucher (Ausrichtung im 2×-Modus), sonst mittig
            val left = ((cx * w) - cw / 2f).roundToInt().coerceIn(0, w - cw)
            val top = ((cy * h) - ch / 2f).roundToInt().coerceIn(0, h - ch)
            val bmp = decoder.decodeRegion(Rect(left, top, left + cw, top + ch), null)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            bmp.recycle()
            return out.toByteArray() to Size(cw, ch)
        } finally {
            decoder.recycle()
        }
    }

    /** Build 40: auch ohne Crop die KB-Brennweite eintragen, damit Foto-Apps einheitlich KB zeigen (24, 49, 110 mm …). */
    private fun setEq35(uri: Uri, shot: Shot) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val dst = ExifInterface(pfd.fileDescriptor)
                dst.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, shot.mm.roundToInt().toString())
                dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Focus")
                setNote(dst, shot)
                dst.saveAttributes()
            }
        } catch (e: Exception) { }
    }

    /** Build 52: Kennung als Kommentar und Bildbeschreibung (Foto-Apps zeigen meist die Beschreibung) */
    private fun setNote(dst: ExifInterface, shot: Shot) {
        val note = try { exifNote(shot) } catch (e: Exception) { return }
        try { dst.setAttribute(ExifInterface.TAG_USER_COMMENT, note) } catch (e: Exception) { }
        try { dst.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, note) } catch (e: Exception) { }
    }

    /** Aufnahmedaten aus dem Original-JPEG in das zugeschnittene übernehmen. */
    private fun copyExif(original: ByteArray, uri: Uri, shot: Shot) {
        try {
            val src = ExifInterface(ByteArrayInputStream(original))
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val dst = ExifInterface(pfd.fileDescriptor)
                val tags = listOf(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
                    ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
                    ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
                    ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_APERTURE_VALUE,
                    ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH,
                    ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_WHITE_BALANCE,
                    ExifInterface.TAG_FLASH, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_EXPOSURE_PROGRAM,
                    ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_COLOR_SPACE
                )
                for (t in tags) src.getAttribute(t)?.let { dst.setAttribute(t, it) }
                dst.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, shot.mm.roundToInt().toString())
                dst.setAttribute(ExifInterface.TAG_DIGITAL_ZOOM_RATIO, String.format(Locale.US, "%d/100", (shot.crop * 100).roundToInt()))
                dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Focus")
                setNote(dst, shot)
                dst.saveAttributes()
            }
        } catch (e: Exception) {
            // Bild bleibt gültig, nur ohne übernommene Aufnahmedaten
        }
    }

    private fun exifOrientation(deg: Int) = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun done(shot: Shot, info: String, ok: Boolean) {
        if (!shot.finished.compareAndSet(false, true)) return
        main.post {
            inFlight = (inFlight - 1).coerceAtLeast(0)
            notifyBusy()
            listener.onSaved(info, ok)
        }
    }

    private var lastBusy = false
    private fun notifyBusy() {
        val b = isBusy()
        if (b != lastBusy) {
            lastBusy = b
            main.post { listener.onBusyChanged(b) }
        }
    }
}
