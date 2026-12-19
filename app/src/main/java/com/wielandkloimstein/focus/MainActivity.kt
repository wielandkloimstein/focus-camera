package com.wielandkloimstein.focus

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.widget.ImageView
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.graphics.Typeface
import android.widget.ScrollView
import android.widget.Toast
import android.provider.MediaStore
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Kamerabildschirm (M1a). */
class MainActivity : Activity(), CameraOverlay.Callbacks, CameraController.Listener {

    private lateinit var texture: TextureView
    private lateinit var overlay: CameraOverlay
    private lateinit var permissionPanel: LinearLayout
    private lateinit var freezeView: ImageView
    private lateinit var freezeBack: android.view.View
    private lateinit var controller: CameraController
    private lateinit var cameraLayer: FrameLayout
    /** Bildbereich: schneidet Sucher und Standbild hart ab, damit nichts in die Bedienung ragt */
    private lateinit var imageBox: FrameLayout
    private lateinit var store: PhotoStore
    private var resumed = false
    private var deviceOrientation = 0
    private var storageLow = false
    private var thermalText: String? = null
    private var cameraText: String? = null
    private var expectedWidth = 0
    private var expectedHeight = 0
    private var previewRunning = false
    private val ui = Handler(Looper.getMainLooper())
    private val analysisBitmap: Bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(240 * 320)
    private var smoothHist: FloatArray? = null
    private var analysisCount = 0
    // Eigene Schärfemessung an der AF-Stelle (Messbuild 36)
    private val sharpBitmap: Bitmap = Bitmap.createBitmap(720, 960, Bitmap.Config.ARGB_8888)
    /** Build 64 (Violett v2): Messbild in der Auflösung des Vorschau-Streams (1080 × 1440), damit unscharfe Kanten messbar werden */
    private val sharpBitmapHi: Bitmap by lazy { Bitmap.createBitmap(1080, 1440, Bitmap.Config.ARGB_8888) }
    private val sharpMeter = SharpnessMeter()
    private var focusNx = 0.5f
    private var focusNy = 0.5f
    private val shutterSound by lazy { ShutterSound(this) }
    private var pendingSoundExposureNs: Long? = null
    private var pendingSoundWarn = false

    private fun applyThumbRotation() { if (::overlay.isInitialized) overlay.thumbRotation = deviceOrientation }

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            // Build 72: Hysterese (Wechsel erst ab 60°) und 0,3 s Ruhe, sonst sprang das Vorschaubild bei 45° hin und her.
            // Flach liegend meldet der Sensor ORIENTATION_UNKNOWN: dann bleibt die Lage. Dieselbe Lage gilt für das Foto.
            private var pending = -1
            private var pendingSince = 0L
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) { pending = -1; return }
                val target = Rules.stableOrientation(deviceOrientation, o)
                if (target == deviceOrientation) { pending = -1; return }
                val now = android.os.SystemClock.uptimeMillis()
                if (target != pending) { pending = target; pendingSince = now; return }
                if (now - pendingSince < Config.ORIENT_STABLE_MS) return
                pending = -1
                deviceOrientation = target
                applyThumbRotation()
            }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        thermalText = if (status >= PowerManager.THERMAL_STATUS_SEVERE) "Phone very hot – camera keeps running" else null
        updatePersistentMessage()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        CrashLog.install(this)
        controller = CameraController(this, this)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        cameraLayer = FrameLayout(this)
        store = PhotoStore(this)
        texture = TextureView(this)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = startCameraIfReady()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = startCameraIfReady()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = textureFrame()
        }
        overlay = CameraOverlay(this)
        overlay.callbacks = this
        imageBox = FrameLayout(this).apply {
            clipChildren = true
            clipToOutline = false
            setBackgroundColor(Color.BLACK)
        }
        imageBox.addView(texture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // Standbild beim Linsenwechsel: letztes Bild bleibt stehen und blendet weich über
        freezeView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            visibility = android.view.View.GONE
        }
        // Build 44: Schwarz hinter dem (evtl. verkleinerten) Standbild – darunter liegt sonst ein altes Sucherbild
        freezeBack = android.view.View(this).apply { setBackgroundColor(Color.BLACK); visibility = android.view.View.GONE }
        imageBox.addView(freezeBack, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        imageBox.addView(freezeView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        cameraLayer.addView(imageBox, FrameLayout.LayoutParams(1, 1))
        cameraLayer.addView(overlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(cameraLayer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        permissionPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            visibility = android.view.View.GONE
            addView(TextView(context).apply {
                text = "Focus needs access to the camera."
                setTextColor(Color.WHITE)
                textSize = 18f
                gravity = Gravity.CENTER
                setPadding(48, 0, 48, 32)
            })
            addView(Button(context).apply {
                text = "Open app settings"
                setOnClickListener {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
            })
        }
        root.addView(permissionPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)

        if (!hasCameraPermission()) requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        hideSystemBars()
        orientationListener.enable()
        getSystemService(PowerManager::class.java).addThermalStatusListener(mainExecutor, thermalListener)
        shutterSound.enabled = Prefs.shutterSound(this)
        overlay.nearHints = Prefs.nearHints(this)
        overlay.focusActive = { controller.hasFocusRegion() }
        overlay.violetV2 = Prefs.violetV2(this)
        overlay.diagnose = null
        checkStorage()
        startCameraIfReady()
        loadLatestThumb()
        // Build 47: Absturz beim letzten Mal? Fehlertext zeigen und ablegen
        CrashLog.take(this)?.let { text ->
            val file = CrashLog.saveToDownloads(this, "Focus_crash_", text)
            showText("Focus crashed last time", text, file)
        }
        pendingText?.let { (title, text, file) -> pendingText = null; showText(title, text, file) }
    }

    /** Vorschaubild ist immer da (✅ 2026-12-07): beim Start das neueste gespeicherte Foto. */
    private fun loadLatestThumb() {
        if (overlay.hasThumb()) return
        store.load { list ->
            val p = list.firstOrNull() ?: return@load
            if (overlay.hasThumb()) return@load
            store.thumb(p) { store.peekThumb(p)?.let { if (!overlay.hasThumb()) overlay.showThumb(it, animate = false) } }
                ?.let { overlay.showThumb(it, animate = false) }
        }
    }

    override fun onPause() {
        selfTest?.abort("app paused")
        nearTest?.abort("app paused")
        photoTest?.abort("app paused")
        frameTest?.abort("app paused")
        queuedShot = false
        pendingSoundExposureNs = null
        resumed = false
        previewRunning = false
        ui.removeCallbacks(analysis)
        orientationListener.disable()
        getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener)
        // Review (M1): ein gerade ausgelöstes Foto noch ankommen lassen (höchstens 1 s), dann Kamera schließen
        controller.closeSoon()
        super.onPause()
    }

    override fun onDestroy() {
        shutterSound.release()
        controller.release()
        store.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) startCameraIfReady()
    }

    private fun startCameraIfReady() {
        if (!resumed) return
        if (!hasCameraPermission()) {
            permissionPanel.visibility = android.view.View.VISIBLE
            return
        }
        permissionPanel.visibility = android.view.View.GONE
        val st = texture.surfaceTexture ?: return
        // Das Sucherfeld muss seine endgültige Größe haben, bevor die Kamera startet,
        // sonst setzt Android die Puffergröße zurück und das Bild wird verzerrt.
        if (expectedWidth == 0 || texture.width != expectedWidth || texture.height != expectedHeight) return
        controller.close()
        controller.open(st)
    }

    // ---------- Overlay ----------

    override fun onImageRect(px: RectF) {
        expectedWidth = px.width().toInt()
        expectedHeight = px.height().toInt()
        imageBox.layoutParams = FrameLayout.LayoutParams(px.width().toInt(), px.height().toInt()).apply {
            leftMargin = px.left.toInt()
            topMargin = px.top.toInt()
        }
        imageBox.clipBounds = null
    }

    override fun onZoom(ratio: Float, byUser: Boolean) {
        // Während des Linsenwechsels zoomt das Standbild mit, damit der Zoom nicht stockt
        // Build 43: Standbild mit echtem Bildwinkel; darf beim Herauszoomen kleiner werden (schwarzer Rand statt Sprung)
        if (freezeView.visibility == android.view.View.VISIBLE && freezeMm > 0f) setFreezeScale(ratio * Config.MAIN_EQ_MM)
        controller.setZoom(ratio)
        if (byUser) { controller.resetFocus(); sharpMeter.reset() }
    }

    override fun onEv(ev: Float) = controller.setEv(ev)

    override fun onShutter() = shoot()

    override fun onFocus(nx: Float, ny: Float) {
        focusNx = nx; focusNy = ny
        sharpMeter.reset(anchored = true)
        controller.focusAt(nx, ny)
    }

    override fun onAfLock(lock: Boolean): Boolean = if (lock) {
        // ✅ 2026-12-09 17:47: ohne aktiven Tipp-Fokus gilt die Bildmitte (Ring und Schärfemessung)
        if (!controller.hasFocusRegion()) { focusNx = 0.5f; focusNy = 0.5f; sharpMeter.reset(anchored = true) }
        controller.lockFocus()
    } else { controller.unlockFocus(); true }

    override fun onHistogramToggle(active: Boolean) {
        // Histogramm und Blinken folgen in M2
    }

    override fun onSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun shoot() {
        if (storageLow) {
            overlay.showMessage("Storage almost full – shutter disabled")
            return
        }
        // ✅ Auslöser nie gesperrt: während eines Sitzungswechsels (2×-Modus) den Tipp merken (Build 43)
        if (controller.isSwitching()) {
            queuedShot = true
            return
        }
        // ✅ 2026-12-07: Auslöser nie gesperrt – noch nicht bereit: Tipp merken
        if (!controller.canShoot()) {
            queuedShot = true
            return
        }
        val shakeLevel = overlay.currentShakeLevel()
        // 1.0.11: sichtbaren Sucherausschnitt für die Ausrichtung je Foto mitgeben
        val view = shownBitmap(controller.crop > 1.5f)
        val early = controller.capture(deviceOrientation, view) ?: run {
            view?.recycle()
            overlay.showMessage("Camera not ready yet")
            return
        }
        overlay.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        // Build 52: Vorschaubild erst, wenn das JPEG gespeichert ist (onPhotoSaved); bis dahin bleibt das alte Bild
        overlay.showStatus(savingText(), 5000L)
        val exposureNs = overlay.frameInfo?.exposureNs ?: 0L
        overlay.startShot(exposureNs, controller.skewNs)
        overlay.showFrame(exposureNs / 1_000_000, early || shakeLevel == 2)
        // 4.14 Rang 2 (Build 62): „1/20 s · AF not confirmed“, die MP-Zahl hängt die Anzeige an; die Verwacklungsstufe zeigt das Dreieck
        Rules.shotMessage(Rules.formatTimeUnit(exposureNs.toDouble()), shakeLevel, early)?.let { (t, _) ->
            overlay.showShotMessage(t)
        }
        // Auslösegeräusch (4.5): beginnt, wenn die Belichtung wirklich beginnt; Warnklang bei Verwacklungs-Rot oder AF nicht bestätigt
        pendingSoundExposureNs = exposureNs
        pendingSoundWarn = shakeLevel == 2 || early
        overlay.pendingSaves = controller.pendingSaves()
    }

    private var lastThumbName = ""

    /** Build 52 (✅ 08:30, 4.9): Vorschaubild aus der gespeicherten JPEG-Datei, weich überblendet. */
    override fun onPhotoSaved(uri: android.net.Uri, name: String) {
        photoTest?.onSaved(uri, name)
        frameTest?.onSaved(uri, name)
        store.thumbFromFile(uri) { b ->
            if (b != null && name >= lastThumbName) {
                lastThumbName = name
                overlay.showThumb(b)
            }
        }
    }

    // ---------- Fotos ansehen (✅ 2026-12-07 22:59: Standard-Foto-App statt eigener Galerie) ----------

    /** Tipp aufs Vorschaubild: das zuletzt gemachte Foto in der Standard-Foto-App öffnen. */
    override fun onOpenGallery() {
        store.load { list ->
            val uri = list.firstOrNull()?.let { it.jpeg ?: it.dng }
            if (uri == null) { overlay.showMessage("No photo yet"); return@load }
            // ACTION_REVIEW: Foto-App zeigt das Foto mit den anderen Kamerafotos zum Blättern; sonst einfach anzeigen
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            val review = Intent(MediaStore.ACTION_REVIEW).setDataAndType(uri, "image/jpeg").addFlags(flags)
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg").addFlags(flags)
            try { startActivity(review) } catch (e: Exception) {
                try { startActivity(view) } catch (e2: Exception) { overlay.showMessage("No photo app found") }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount == 0) shoot()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return true
        return super.onKeyUp(keyCode, event)
    }

    // ---------- Kamera ----------

    /** Bildwinkel (KB-mm), den das Standbild zeigt */
    private var freezeMm = 0f
    private var freezeBitmap: Bitmap? = null
    /** Build 43: jedes Sicherheitsnetz gehört zu genau einem Wechsel */
    private var switchToken = 0
    private var newLensOnScreenAt = 0L

    private fun setFreezeScale(mm: Float) {
        val s = (mm / freezeMm).coerceIn(0.02f, 60f)   // Build 44: keine 8×-Grenze mehr
        freezeView.scaleX = s
        freezeView.scaleY = s
    }

    override fun onLensChanging(shownMm: Float) {
        updateOptimizing()
        if (!texture.isAvailable) return
        // Folgewechsel, während das Standbild noch steht: Standbild behalten (das Bild darunter ist noch nicht fertig)
        if (switchPending && freezeView.visibility == android.view.View.VISIBLE && freezeBitmap != null) {
            freezeView.animate().cancel()
            freezeView.alpha = 1f
            freezeBack.animate().cancel()
            freezeBack.alpha = 1f
            freezeBitmap?.let { selfTest?.onFreeze(it, chained = true, shownMm = freezeMm) }
            framesOfNewLens = -1
            newLensOnScreen = false
            newLensExposed = false
            val my = ++switchToken
            ui.postDelayed({ if (switchPending && switchToken == my) endSwitch("timeout") }, Config.LENS_SWITCH_MAX_MS)
            return
        }
        try {
            val full = texture.bitmap ?: return
            // getBitmap liefert das Bild ohne Vergrößerung: den sichtbaren Ausschnitt selbst herausschneiden
            val k = controller.crop.coerceAtLeast(1f)
            val cw = (full.width / k).toInt().coerceIn(1, full.width)
            val ch = (full.height / k).toInt().coerceIn(1, full.height)
            val still = if (k > 1.001f) Bitmap.createBitmap(full, (full.width - cw) / 2, (full.height - ch) / 2, cw, ch) else full
            freezeMm = shownMm
            freezeBitmap = still
            selfTest?.onFreeze(still, chained = false, shownMm = shownMm)
            freezeLum = try {
                val small = Bitmap.createScaledBitmap(still, 24, 32, true)
                meanLum(small)
            } catch (e: Exception) { -1f }
            freezeView.animate().cancel()
            setFreezeScale(overlay.mm())
            freezeView.setImageBitmap(still)
            freezeView.scaleType = ImageView.ScaleType.FIT_XY
            freezeView.alpha = 1f
            freezeView.visibility = android.view.View.VISIBLE
            freezeBack.animate().cancel()
            freezeBack.alpha = 1f
            freezeBack.visibility = android.view.View.VISIBLE
            switchPending = true
            framesOfNewLens = -1
            newLensOnScreen = false
            newLensExposed = false
            // Sicherheitsnetz: spätestens nach 1,5 s weiter – nur für diesen Wechsel (Build 43)
            val my = ++switchToken
            ui.postDelayed({ if (switchPending && switchToken == my) endSwitch("timeout") }, Config.LENS_SWITCH_MAX_MS)
        } catch (e: Exception) { }
    }

    // ---- Linsenwechsel: Standbild erst ausblenden, wenn Bilder der neuen Linse wirklich im Sucher sind ----
    private var switchPending = false
    private var framesOfNewLens = -1
    private var newLensOnScreen = false
    private var newLensExposed = false
    private var pendingCrop = 1f

    override fun onLensConfigured() {
        sharpMeter.reset()
        if (switchPending) framesOfNewLens = 0
        updateOptimizing()
        overlay.readoutAngle = controller.sensorOrientation.toFloat()
        checkReady()
    }

    /** Ein Tipp vor dem Füllen des Rings wird gemerkt (höchstens einer) und ausgelöst, sobald es geht (4.5). */
    private var queuedShot = false

    private fun checkReady() {
        if (!controller.canShoot()) return
        overlay.ringReady()
        if (queuedShot) {
            queuedShot = false
            shoot()
        }
    }

    override fun onShotDone() = checkReady()

    private var freezeLum = -1f
    private val lumProbe: Bitmap = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888)

    private fun meanLum(b: Bitmap): Float {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        var sum = 0L
        for (c in px) sum += ((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)
        return sum / (px.size * 10f)
    }

    private fun textureFrame() {
        selfTest?.onTextureFrame()
        if (!switchPending || framesOfNewLens < 0) return
        framesOfNewLens++
        if (framesOfNewLens >= 2 && !newLensOnScreen) {
            newLensOnScreen = true
            newLensOnScreenAt = android.os.SystemClock.uptimeMillis()
            applyCrop(pendingCrop)
        }
        // Erst überblenden, wenn die neue Linse ungefähr so hell ist wie das Standbild – aber höchstens kurz warten
        // (Build 43: bei anderem Bildausschnitt wird die Helligkeit nie gleich; sonst stand das Bild bis 1,5 s)
        if (newLensOnScreen && newLensExposed && freezeLum > 0f &&
            android.os.SystemClock.uptimeMillis() - newLensOnScreenAt < Config.LENS_LUM_WAIT_MS) {
            val lum = try { meanLum(texture.getBitmap(lumProbe)) } catch (e: Exception) { freezeLum }
            if (kotlin.math.abs(lum - freezeLum) > maxOf(8f, freezeLum * 0.12f)) return
        }
        maybeEndSwitch()
    }

    private fun maybeEndSwitch() {
        if (!switchPending || !newLensOnScreen || !newLensExposed) return
        endSwitch("normal")
    }

    /** Build 73: Ausrichtung des 2×-Ausschnitts im Sucher (% der sichtbaren Breite/Höhe), 0 = mittig */
    private var alignDxPct = 0f
    private var alignDyPct = 0f
    private var alignDiag = ""

    /**
     * Build 73: Beim Wechsel vom logischen Sucher in den 2×-Ausschnitt (gleicher Bildwinkel) den Versatz zum Standbild messen und
     * Sucher und JPEG-Ausschnitt um genau diesen Betrag verschieben, damit das Motiv an seinem Platz bleibt (Sucher = Foto).
     */
    private fun alignTwoX(after: Bitmap?) {
        alignDxPct = 0f; alignDyPct = 0f
        if (controller.twoXActive == null) { alignDiag = ""; return }
        val before = freezeBitmap ?: return
        if (after == null || freezeMm <= 0f || abs(controller.displayedMm() / freezeMm - 1f) > 0.03f) return
        val r = try { Align.shift(Align.gray(before), Align.gray(after)) } catch (e: Exception) { return }
        val k = pendingCrop.coerceAtLeast(1f)
        val lim = Rules.maxAlignPct(k)
        val ok = r[2] >= Config.ALIGN_MIN_CONF && abs(r[0]) <= Config.ALIGN_MAX_PCT && abs(r[1]) <= Config.ALIGN_MAX_PCT &&
            (abs(r[0]) >= Config.ALIGN_MIN_PCT || abs(r[1]) >= Config.ALIGN_MIN_PCT)
        if (ok) {
            alignDxPct = r[0].coerceIn(-lim, lim)
            alignDyPct = r[1].coerceIn(-lim, lim)
            controller.alignCenter = Rules.alignedCropCenter(alignDxPct, alignDyPct, k, controller.sensorOrientation)
        }
        alignDiag = String.format(Locale.US, " · 2x align %+.1f/%+.1f %% (conf %.2f%s)", r[0], r[1], r[2], if (ok) "" else ", not applied")
    }

    private fun endSwitch(reason: String) {
        val afterBmp = visibleBitmap(pendingCrop)
        selfTest?.let { t -> if (t.running) t.onUnfreeze(reason, afterBmp) }
        alignTwoX(afterBmp)
        switchPending = false
        updateOptimizing()
        framesOfNewLens = -1
        applyCrop(pendingCrop)
        if (freezeBack.visibility == android.view.View.VISIBLE) {
            freezeBack.animate().alpha(0f).setDuration(150).withEndAction { freezeBack.visibility = android.view.View.GONE }.start()
        }
        if (freezeView.visibility == android.view.View.VISIBLE) {
            freezeView.animate().alpha(0f).setDuration(150).withEndAction {
                freezeView.visibility = android.view.View.GONE
                freezeView.setImageBitmap(null)
                freezeBitmap = null
            }.start()
        }
    }

    override fun onCropChanged(crop: Float) {
        pendingCrop = crop
        // Während des Wechsels gilt die neue Vergrößerung erst, wenn die neue Linse im Sucher ist
        if (!switchPending || newLensOnScreen) applyCrop(crop)
    }

    private fun applyCrop(crop: Float) {
        val w = texture.width.toFloat()
        val h = texture.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val m = Matrix()
        m.setScale(crop, crop, w / 2f, h / 2f)
        // Build 73: Ausrichtung im 2×-Modus (siehe alignTwoX)
        if (controller.twoXActive != null) m.postTranslate(alignDxPct / 100f * w, alignDyPct / 100f * h) else { alignDxPct = 0f; alignDyPct = 0f }
        texture.setTransform(m)
    }

    override fun onPreviewRunning() {
        maybeStartSelfTest()
        maybeStartNearTest()
        checkReady()
        newLensExposed = true
        if (freezeLum <= 0f) maybeEndSwitch()
        previewRunning = true
        ui.removeCallbacks(analysis)
        ui.post(analysis)
        overlay.minRatio = controller.zoomRange.start
        overlay.maxRatio = controller.zoomRange.endInclusive
    }

    override fun onCameraProblem(text: String?) {
        cameraText = text
        updatePersistentMessage()
    }

    override fun onFrame(info: CameraController.FrameInfo) {
        overlay.colorSpace = controller.colorSpaceName
        overlay.frameInfo = info
        updateOptimizing()
        selfTest?.let { if (it.running) { overlay.diagnose = it.banner(); return } }
        nearTest?.let { if (it.running) { overlay.diagnose = it.banner(); return } }
        photoTest?.let { if (it.running) { overlay.diagnose = it.banner(); return } }
        frameTest?.let { if (it.running) { overlay.diagnose = it.banner(); return } }
        if (Prefs.diagnose(this)) {
            val lens = info.physicalId?.let { "Lens $it (${controller.physicalEq[it] ?: "?"} mm)" } ?: "Lens ?"
            val forced = String.format(Locale.US, " · crop %.2f×", controller.crop)
            val focus = if (info.focusDpt > 0.01f) String.format(Locale.US, "%.0f cm", 100f / info.focusDpt) else "∞"
            overlay.diagnose = String.format(
                Locale.US, "%s%s · %.2f× · %s · ISO %d · AF %s %s%s",
                lens, forced, info.zoom, Rules.formatTime(info.exposureNs.toDouble()), info.iso, afName(info.afState), focus, ""
            ) + " · ${overlay.sharpDiag}" + " · ${controller.colorSpaceName} · distortion ${distName(controller.distortionInResult)} · ${controller.stabText} · ${controller.resultCropText}"
        }
    }

    /**
     * Optimierung läuft: Sitzungswechsel (2×-Modus) oder der 2×-Ausschnitt steht aus. Build 63 (✅ 2026-12-09 16:11): Ring und Text
     * ändern sich nicht; nur die MP-Zahl ist gedimmt und leuchtet beim Wechsel einmal auf. Das Tele-Foto bei zeigender Haupt
     * (110–119 mm, 12 MP) bekommt keinen Hinweis (✅ 2026-12-09 10:13).
     */
    private fun updateOptimizing() {
        val pending = controller.twoXPending()
        overlay.photoTwoXActive = !pending
        overlay.mainHold = controller.mainHoldActive()
        overlay.viewLensEq = controller.viewLensEqMm()
        overlay.optimizing = controller.isSwitching() || switchPending || pending
    }

    private fun distName(m: Int) = when (m) {
        0 -> "off"
        1 -> "fast"
        2 -> "HQ"
        else -> "?"
    }

    private fun afName(state: Int) = when (state) {
        0 -> "off"
        1 -> "searching"
        2 -> "sharp"
        3 -> "searching (tap)"
        4 -> "sharp (tap)"
        5 -> "unsharp (tap)"
        6 -> "unsharp"
        else -> state.toString()
    }

    override fun onCaptureStarted(latencyMs: Long?) {
        pendingSoundExposureNs?.let { shutterSound.play(it, pendingSoundWarn) }
        pendingSoundExposureNs = null
    }

    /** 4.14 Rang 6: „Saving …“, bei mehreren offenen Fotos mit Anzahl */
    private fun savingText(): String =
        if (controller.pendingSaves() > 1) "Saving … ${controller.pendingSaves()} left" else "Saving …"

    override fun onSaved(info: String, ok: Boolean) {
        // ✅ 2026-12-09 18:58: keine Erfolgsmeldung mehr („Foto gespeichert“); die Bestätigung ist das neue Vorschaubild.
        // Fehler bleiben eine Meldung; mit Diagnosezeile steht die Speicher-Info kurz in der Statuszeile.
        if (!ok) overlay.showMessage("Photo not saved", 4000L)
        overlay.pendingSaves = controller.pendingSaves()
        if (controller.pendingSaves() == 0) {
            if (Prefs.diagnose(this)) overlay.showStatus(info, 4000L) else overlay.clearStatus()
        } else {
            overlay.showStatus(savingText(), 5000L)
        }
        checkStorage()
        checkReady()
    }

    override fun onBusyChanged(busy: Boolean) {
        overlay.busy = busy || storageLow
    }

    private val analysis = object : Runnable {
        override fun run() {
            if (!resumed || !previewRunning) return
            try {
                analyse()
            } catch (e: Exception) {
                // Sucherbild gerade nicht verfügbar
            }
            // mit Tonwert-Glitzer schneller (15/s), sonst 10/s
            ui.postDelayed(this, if (overlay.histActive) 66L else 100L)
        }
    }

    /** Review (M2): Rechenzeit der Auswertung im Hauptthread (gleitender Mittelwert, ms), für die Diagnosezeile */
    private var analyseMs = 0f
    private var sharpCopyMs = 0f
    private fun smooth(old: Float, ns: Long) = if (old == 0f) ns / 1e6f else old * 0.9f + ns / 1e6f * 0.1f

    private fun analyse() {
        if (!texture.isAvailable) return
        val t0 = System.nanoTime()
        texture.getBitmap(analysisBitmap)
        analysisBitmap.getPixels(pixels, 0, 240, 0, 0, 240, 320)
        val bins = 64
        val counts = IntArray(3 * bins)
        // Tonwerte außerhalb: bei jeder Auswertung neu (zeitnah); nur der Text 2-mal pro Sekunde
        val withMask = overlay.histActive
        val withText = withMask && analysisCount % 5 == 0
        analysisCount++
        val clip = if (withMask) ByteArray(pixels.size) else null
        var hi = 0
        var lo = 0
        for (i in pixels.indices) {
            val c = pixels[i]
            val rr = (c shr 16) and 0xFF
            val gg = (c shr 8) and 0xFF
            val bb = c and 0xFF
            counts[rr shr 2]++
            counts[bins + (gg shr 2)]++
            counts[2 * bins + (bb shr 2)]++
            if (clip != null) {
                val mx = maxOf(rr, gg, bb)
                if (mx >= 250) { clip[i] = 1; hi++ } else if (mx <= 5) { clip[i] = 2; lo++ }
            }
        }
        var max = 1
        for (ch in 0 until 3) for (b in 1 until bins - 1) max = maxOf(max, counts[ch * bins + b])
        val fresh = FloatArray(3 * bins) { counts[it].toFloat() / max }
        // sanft glätten: schnelle Reaktion, aber kein Flimmern
        val old = smoothHist
        val data = if (old == null) fresh else FloatArray(fresh.size) { old[it] * 0.6f + fresh[it] * 0.4f }
        smoothHist = data
        if (withText) {
            val total = pixels.size.toFloat()
            val hiPct = (hi * 100f / total).roundToInt()
            val loPct = (lo * 100f / total).roundToInt()
            overlay.clipInfo = when {
                hi == 0 && lo == 0 -> null
                else -> buildList {
                    if (hi > 0) add("${maxOf(1, hiPct)} % hi")
                    if (lo > 0) add("${maxOf(1, loPct)} % lo")
                    // Build 62: „Clipping 3 % hi · 1 % lo“ (die MP-Zahl hängt die Anzeige an)
                }.joinToString(" · ", prefix = "Clipping ")
            }
        }
        if (!withMask) overlay.clipInfo = null
        overlay.setHistogram(data, clip)
        measureSharpness()
        analyseMs = smooth(analyseMs, System.nanoTime() - t0)
    }

    /** Kantenkontrast im Messfeld an der AF-Stelle (so groß wie der Fokus-Ring), im ganzen Bild der Linse */
    private fun measureSharpness() {
        val v2 = overlay.violetV2
        val bmp = if (v2) sharpBitmapHi else sharpBitmap
        val tCopy = System.nanoTime()
        texture.getBitmap(bmp)
        sharpCopyMs = smooth(sharpCopyMs, System.nanoTime() - tCopy)
        val w = bmp.width
        val h = bmp.height
        if (v2) {
            // Kantenbreite in Sensorpixeln statt fester Steilheit in Bitmap-Pixeln (Nutzerbeobachtung: unscharfe Objekte funkeln violett)
            val pxScale = Rules.sensorPxPerBitmapPx(overlay.mm(), controller.viewLensEqMm(), h)
            val (lo, hi, reach) = Rules.sharpWindow(pxScale)
            sharpMeter.window(lo, hi, reach)
        } else sharpMeter.legacy()
        val k = controller.crop.coerceAtLeast(1f)
        val fx = 0.5f + (focusNx - 0.5f) / k
        val fy = 0.5f + (focusNy - 0.5f) / k
        val side = (w * Config.FOCUS_RING_DP / 443f / k).toInt().coerceIn(16, 240)
        val x0 = (fx * w - side / 2f).toInt().coerceIn(0, w - side)
        val y0 = (fy * h - side / 2f).toInt().coerceIn(0, h - side)
        val px = IntArray(side * side)
        bmp.getPixels(px, 0, side, x0, y0, side, side)
        val lum = IntArray(px.size) { val c = px[it]; (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10 }
        overlay.sharpState = sharpMeter.update(lum, side)
        // Violettes Rauschen im Fokus-Ring: nur wo wirklich scharf (✅ 22:45)
        overlay.focusEdges = if (overlay.sharpState == SharpnessMeter.SHARP) sharpMeter.edgeMask(lum, side, Config.EDGE_CELLS, fillNeighbors = !v2, thin = v2) else null
        overlay.sharpDiag = String.format(Locale.US, "sharpness %d %% (%.1f/%.1f) · steep %d/%d (min %d) · structure %.0f" + (if (v2) " · v2 %.2f–%.2f R%d" else ""),
            (sharpMeter.relative * 100).roundToInt(), sharpMeter.score, sharpMeter.peak,
            sharpMeter.steepCount, sharpMeter.edgeCount, maxOf(8, side / SharpnessMeter.STEEP_COUNT_DIV), sharpMeter.structure,
            *(if (v2) arrayOf<Any>(sharpMeter.steepMin, minOf(sharpMeter.steepMax, 9.99f), sharpMeter.reach) else emptyArray())) +
            String.format(Locale.US, " · main thread %.1f ms (copy %.1f ms)", analyseMs, sharpCopyMs) + alignDiag + controller.awbDiag() +
            (if (controller.mainHoldActive()) " · near hold" else "")
    }

    private fun checkStorage() {
        storageLow = try {
            StatFs(Environment.getExternalStorageDirectory().path).availableBytes < Config.MIN_FREE_BYTES
        } catch (e: Exception) {
            false
        }
        overlay.busy = storageLow || controller.isBusy()
        updatePersistentMessage()
    }

    private fun updatePersistentMessage() {
        overlay.setPersistentMessage(
            cameraText ?: (if (storageLow) "Storage almost full – shutter disabled" else null) ?: thermalText
        )
    }

    // ---------- Selbsttest Linsenwechsel (5.2) ----------

    private var selfTest: SelfTest? = null

    /** Sichtbarer Bildausschnitt des Suchers (ohne Vergrößerung von getBitmap, darum selbst zuschneiden) */
    private fun visibleBitmap(k0: Float): Bitmap? = try {
        val full = texture.getBitmap(270, 360)
        if (full == null) null else {
            val k = k0.coerceAtLeast(1f)
            val cw = (full.width / k).toInt().coerceIn(1, full.width)
            val ch = (full.height / k).toInt().coerceIn(1, full.height)
            if (k > 1.001f) Bitmap.createBitmap(full, (full.width - cw) / 2, (full.height - ch) / 2, cw, ch) else full
        }
    } catch (e: Exception) { null }

    private val selfTestHost = object : SelfTest.Host {
        override fun setMm(mm: Float) = overlay.setRatioExternal(mm / Config.MAIN_EQ_MM)
        override fun currentMm() = overlay.mm()
        override fun displayedMm() = controller.displayedMm()
        override fun activeLens() = controller.lensName(controller.activeLens ?: controller.liveLens)
        override fun lensSummary() = controller.lensSummary()
        override fun buildInfo(): String = try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            val anim = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            "build ${pi.longVersionCode} (${pi.versionName}) · ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} · animations ${if (anim == 0f) "off" else "×$anim"}"
        } catch (e: Exception) { "build ?" }
        override fun finished(report: String) {
            controller.trace = null
            overlay.touchInterceptor = null
            overlay.diagnose = null
            selfTest = null
            val file = saveReport(report)
            showText("Self-test report", report, file)
        }
    }

    private fun maybeStartSelfTest() {
        if (selfTest != null || !Prefs.selfTestPending(this)) return
        Prefs.setSelfTestPending(this, false)
        val t = SelfTest(selfTestHost)
        selfTest = t
        overlay.touchInterceptor = { t.abort("screen touched") }
        overlay.showMessage("Self-test starts in 3 s · ${t.totalSeconds()} s · don't touch", 3000L)
        ui.postDelayed({
            if (!resumed || selfTest !== t) return@postDelayed
            controller.trace = { k, d -> t.onTrace(k, d) }
            t.start()
        }, 3000L)
    }

    /** Bericht zusätzlich als Datei unter Download/Focus (ohne Berechtigung über MediaStore) */
    private fun saveReport(report: String): String? = try {
        val name = "Focus_selftest_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date()) + ".txt"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Focus")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        uri?.let { u -> contentResolver.openOutputStream(u)?.use { it.write(report.toByteArray()) } }
        if (uri != null) "Download/Focus/$name" else null
    } catch (e: Exception) { null }

    // ---------- Messfahrt Nahbereich (Build 54) ----------

    private var nearTest: NearTest? = null

    private val nearTestHost = object : NearTest.Host {
        override fun setMm(mm: Float) = overlay.setRatioExternal(mm / Config.MAIN_EQ_MM)
        override fun buildInfo() = selfTestHost.buildInfo()
        override fun sample(): NearTest.Sample? {
            val info = overlay.frameInfo ?: return null
            val id = info.physicalId
            return NearTest.Sample(
                mm = controller.displayedMm(),
                lens = ((id ?: "?") + " " + controller.lensRole(id)).take(16),
                twoX = controller.twoXActive != null,
                focusCm = if (info.focusDpt > 0.01f) 100f / info.focusDpt else 0f,
                af = info.afState,
                sharp = sharpMeter.state,
                score = sharpMeter.score,
                steep = sharpMeter.steepCount,
                edges = sharpMeter.edgeCount,
                structure = sharpMeter.structure,
                iso = info.iso,
                exposureNs = info.exposureNs,
                switching = controller.isSwitching() || switchPending,
                twoXPending = controller.twoXPending(),
                photoLens = controller.lensRole(controller.photoLensNow())
            )
        }
        override fun ask(distanceCm: Int, number: Int, total: Int, answer: (NearTest.Answer) -> Unit) {
            if (!resumed || isFinishing || isDestroyed) { answer(NearTest.Answer.STOP); return }
            AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Distance $number of $total: $distanceCm cm")
                .setMessage(
                    "Hold the phone $distanceCm cm from a flat, textured surface (keyboard), measured from the camera lens to the surface. " +
                        "Keep it parallel and still. Tap Ready, then hold still for about 45 s."
                )
                .setCancelable(false)
                .setPositiveButton("Ready") { _, _ -> answer(NearTest.Answer.READY) }
                .setNeutralButton("Skip") { _, _ -> answer(NearTest.Answer.SKIP) }
                .setNegativeButton("Stop") { _, _ -> answer(NearTest.Answer.STOP) }
                .show()
        }
        override fun finished(report: String, csv: String) {
            overlay.touchInterceptor = null
            overlay.diagnose = null
            nearTest = null
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
            val file = saveDownload("Focus_neartest_$stamp.txt", "text/plain", report)
            saveDownload("Focus_neartest_$stamp.csv", "text/csv", csv)
            showText("Close-range report", report, file)
        }
    }

    private fun maybeStartNearTest() {
        if (nearTest != null || photoTest != null || selfTest != null || frameTest != null) return
        val mode = Prefs.nearTestPending(this)
        if (mode == 0) return
        Prefs.setNearTestPending(this, 0)
        if (mode == 3) { startPhotoTest(); return }
        if (mode == 4) { startFrameTest(); return }
        val t = NearTest(nearTestHost, dim = mode == 2)
        nearTest = t
        overlay.touchInterceptor = { }
        overlay.showMessage("Close-range measurement starts in 2 s", 2000L)
        ui.postDelayed({
            if (!resumed || nearTest !== t) return@postDelayed
            t.start()
        }, 2000L)
    }

    /** Datei unter Download/Focus (ohne Berechtigung über MediaStore); Ergebnis: Pfad oder null */
    private fun saveDownload(name: String, mime: String, content: String): String? = try {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Focus")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        uri?.let { u -> contentResolver.openOutputStream(u)?.use { it.write(content.toByteArray()) } }
        if (uri != null) "Download/Focus/$name" else null
    } catch (e: Exception) { null }

    // ---------- Foto-Stichprobe (Build 55) ----------

    private var photoTest: PhotoTest? = null

    private fun startPhotoTest() {
        val t = PhotoTest(photoTestHost)
        photoTest = t
        overlay.touchInterceptor = { }
        overlay.showMessage("Photo measurement starts in 2 s", 2000L)
        ui.postDelayed({
            if (!resumed || photoTest !== t) return@postDelayed
            t.start()
        }, 2000L)
    }

    private val photoTestHost = object : PhotoTest.Host {
        override fun setMm(mm: Float) = overlay.setRatioExternal(mm / Config.MAIN_EQ_MM)
        override fun buildInfo() = selfTestHost.buildInfo()
        override fun state(): PhotoTest.State? {
            val info = overlay.frameInfo ?: return null
            val id = info.physicalId
            return PhotoTest.State(
                mm = controller.displayedMm(),
                viewLens = ((id ?: "?") + " " + controller.lensRole(id)).take(16),
                photoLens = controller.lensRole(controller.photoLensNow()),
                switching = controller.isSwitching() || switchPending,
                twoXPending = controller.twoXPending(),
                af = info.afState,
                focusCm = if (info.focusDpt > 0.01f) 100f / info.focusDpt else 0f,
                shownMp = overlay.shownMpNow()
            )
        }
        override fun fire(): Boolean {
            if (storageLow || !controller.canShoot() || controller.isSwitching() || switchPending) return false
            this@MainActivity.shoot()
            return true
        }
        override fun pendingSaves() = controller.pendingSaves()
        override fun ask(distanceCm: Int, number: Int, total: Int, answer: (NearTest.Answer) -> Unit) {
            if (!resumed || isFinishing || isDestroyed) { answer(NearTest.Answer.STOP); return }
            AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Distance $number of $total: $distanceCm cm")
                .setMessage(
                    "Hold the phone $distanceCm cm from a flat, textured surface (keyboard), measured from the camera lens to the surface. " +
                        "Keep it parallel and still. Tap Ready, then hold still for about 1 min; the app takes 8 test photos and deletes them afterwards."
                )
                .setCancelable(false)
                .setPositiveButton("Ready") { _, _ -> answer(NearTest.Answer.READY) }
                .setNeutralButton("Skip") { _, _ -> answer(NearTest.Answer.SKIP) }
                .setNegativeButton("Stop") { _, _ -> answer(NearTest.Answer.STOP) }
                .show()
        }
        override fun analyze(uri: android.net.Uri, done: (PhotoTest.Facts?) -> Unit) {
            Thread {
                val f = try { analyzeJpeg(uri) } catch (e: Exception) { null }
                ui.post { done(f) }
            }.start()
        }
        override fun delete(names: List<String>): Int {
            var n = 0
            val col = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            for (name in names) {
                n += try {
                    contentResolver.delete(
                        col, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                        arrayOf("$name.%", Config.PHOTO_FOLDER + "%")
                    )
                } catch (e: Exception) { 0 }
            }
            return n
        }
        override fun finished(report: String, csv: String) {
            overlay.touchInterceptor = null
            overlay.diagnose = null
            photoTest = null
            queuedShot = false
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
            val file = saveDownload("Focus_phototest_$stamp.txt", "text/plain", report)
            saveDownload("Focus_phototest_$stamp.csv", "text/csv", csv)
            showText("Photo measurement report", report, file)
        }
    }

    // ---------- Ausschnitt-Test (1.0.1) ----------

    private var frameTest: FrameTest? = null

    private fun startFrameTest() {
        val t = FrameTest(frameTestHost)
        frameTest = t
        overlay.touchInterceptor = { }
        overlay.showMessage("Framing test starts in 2 s", 2000L)
        ui.postDelayed({
            if (!resumed || frameTest !== t) return@postDelayed
            t.start()
        }, 2000L)
    }

    /** Genau der sichtbare Sucherausschnitt: Vergrößerung und (im 2×-Modus) Ausrichtung wie in applyCrop */
    private fun shownBitmap(hi: Boolean = true): Bitmap? = try {
        val full = if (hi) texture.bitmap else texture.getBitmap(540, 720)
        if (full == null) null else {
            val k = controller.crop.coerceAtLeast(1f)
            val tx = if (controller.twoXActive != null) alignDxPct / 100f else 0f
            val ty = if (controller.twoXActive != null) alignDyPct / 100f else 0f
            val cw = (full.width / k).toInt().coerceIn(1, full.width)
            val ch = (full.height / k).toInt().coerceIn(1, full.height)
            val cxp = (0.5f - tx / k) * full.width
            val cyp = (0.5f - ty / k) * full.height
            val left = (cxp - cw / 2f).roundToInt().coerceIn(0, full.width - cw)
            val top = (cyp - ch / 2f).roundToInt().coerceIn(0, full.height - ch)
            if (k > 1.001f || left != 0 || top != 0) Bitmap.createBitmap(full, left, top, cw, ch) else full
        }
    } catch (e: Exception) { null }

    private val frameTestHost = object : FrameTest.Host {
        override fun setMm(mm: Float) = overlay.setRatioExternal(mm / Config.MAIN_EQ_MM)
        override fun buildInfo() = selfTestHost.buildInfo()
        override fun ready(): FrameTest.Ready? {
            val info = overlay.frameInfo ?: return null
            val id = info.physicalId
            return FrameTest.Ready(
                ready = !controller.isSwitching() && !switchPending && !controller.twoXPending(),
                viewLens = (id ?: "?") + " " + controller.lensRole(id) + (if (controller.twoXActive != null) " 2x" else ""),
                shownMm = controller.displayedMm(),
                stab = controller.stabText,
                crop = controller.resultCropText + " · " + controller.focalText + alignDiag + String.format(Locale.US, " · focus %.2f dpt", info.focusDpt)
            )
        }
        override fun viewfinder(): Bitmap? = shownBitmap()
        override fun screenSize(): Pair<Int, Int> = texture.width to texture.height
        override fun fire(): Boolean {
            if (storageLow || !controller.canShoot() || controller.isSwitching() || switchPending) return false
            this@MainActivity.shoot()
            return true
        }
        override fun pendingSaves() = controller.pendingSaves()
        override fun ask(title: String, message: String, answer: (NearTest.Answer) -> Unit) {
            if (!resumed || isFinishing || isDestroyed) { answer(NearTest.Answer.STOP); return }
            AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton("Ready") { _, _ -> answer(NearTest.Answer.READY) }
                .setNeutralButton("Skip") { _, _ -> answer(NearTest.Answer.SKIP) }
                .setNegativeButton("Stop") { _, _ -> answer(NearTest.Answer.STOP) }
                .show()
        }
        override fun loadPhoto(uri: android.net.Uri): Triple<Bitmap, Pair<Int, Int>, String>? {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
            val long = maxOf(bounds.outWidth, bounds.outHeight)
            if (long <= 0) return null
            var sample = 1
            while (long / (sample * 2) >= 1400) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) } ?: return null
            val note = try {
                contentResolver.openInputStream(uri)?.use { android.media.ExifInterface(it).getAttribute(android.media.ExifInterface.TAG_IMAGE_DESCRIPTION) }
            } catch (e: Exception) { null } ?: ""
            return Triple(bmp, bounds.outWidth to bounds.outHeight, note)
        }
        override fun delete(names: List<String>): Int = photoTestHost.delete(names)
        override fun finished(report: String) {
            overlay.touchInterceptor = null
            overlay.diagnose = null
            frameTest = null
            queuedShot = false
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
            val file = saveDownload("Focus_framingtest_$stamp.txt", "text/plain", report)
            showText("Framing test report", report, file)
        }
    }

    /** Größe, EXIF-Kennung und Schärfemaß (Bildmitte, 256 px im Originalmaßstab) einer gespeicherten JPEG-Datei */
    private fun analyzeJpeg(uri: android.net.Uri): PhotoTest.Facts? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var bytes = 0L
        contentResolver.openInputStream(uri)?.use { s ->
            val buf = ByteArray(65536)
            while (true) { val r = s.read(buf); if (r < 0) break; bytes += r }
        }
        val note = try {
            contentResolver.openInputStream(uri)?.use { android.media.ExifInterface(it).getAttribute(android.media.ExifInterface.TAG_IMAGE_DESCRIPTION) }
        } catch (e: Exception) { null } ?: ""
        val side = minOf(256, w, h)
        val left = (w - side) / 2
        val top = (h - side) / 2
        val bmp = contentResolver.openInputStream(uri)?.use { s ->
            val dec = android.graphics.BitmapRegionDecoder.newInstance(s)
            try { dec?.decodeRegion(android.graphics.Rect(left, top, left + side, top + side), null) } finally { dec?.recycle() }
        } ?: return PhotoTest.Facts(w, h, (bytes / 1024).toInt(), note, 0, 0, 0f, 0f, SharpnessMeter.UNKNOWN)
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val s2 = minOf(bmp.width, bmp.height)
        val lum = IntArray(s2 * s2)
        for (y in 0 until s2) for (x in 0 until s2) {
            val c = px[y * bmp.width + x]
            lum[y * s2 + x] = (((c shr 16) and 0xFF) * 3 + ((c shr 8) and 0xFF) * 6 + (c and 0xFF)) / 10
        }
        val meter = SharpnessMeter()
        val state = meter.update(lum, s2)
        return PhotoTest.Facts(w, h, (bytes / 1024).toInt(), note, meter.steepCount, meter.edgeCount, meter.score, meter.structure, state)
    }

    /** Text anzeigen (Bericht, Absturz); ist die App gerade nicht vorn, beim nächsten Fortsetzen */
    private var pendingText: Triple<String, String, String?>? = null

    private fun showText(title: String, report: String, file: String?) {
        if (!resumed || isFinishing || isDestroyed) { pendingText = Triple(title, report, file); return }
        val tv = TextView(this).apply {
            text = report
            typeface = Typeface.MONOSPACE
            textSize = 9f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setHorizontallyScrolling(true)
            setPadding(24, 16, 24, 16)
        }
        val scroll = ScrollView(this).apply {
            addView(android.widget.HorizontalScrollView(this@MainActivity).apply { addView(tv) })
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setMessage(if (file != null) "Saved to $file" else "Not saved as file")
            .setView(scroll)
            .setPositiveButton("Copy report") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Focus $title", report))
                Toast.makeText(this, "Report copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    companion object {
        private const val REQ_CAMERA = 1
    }
}
