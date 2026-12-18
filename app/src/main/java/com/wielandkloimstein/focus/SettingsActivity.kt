package com.wielandkloimstein.focus

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/** Einstellungen: schlichte Liste, jede Einstellung mit Beschreibung (Spezifikation 4.11). */
class SettingsActivity : Activity() {

    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        val pad = dp(20)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, pad)
        }
        // Kopf: Zurück-Pfeil oben links nach Material (✅ 2026-12-08 11:49, Build 64) und Titel; zurück auch per „Apply“ oder Zurück-Geste
        // Build 72: echtes Material-Symbol „arrow_back“ (24 dp, weiß) statt Textzeichen
        val back = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            scaleType = android.widget.ImageView.ScaleType.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = "Back to camera"
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.argb(80, 255, 255, 255)), null,
                android.graphics.drawable.ShapeDrawable(android.graphics.drawable.shapes.OvalShape()))
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "Settings"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), pad, dp(8))
            addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(title, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(8) })
        }
        val scroll = ScrollView(this).apply { addView(list) }
        // Fuß: „Übernehmen“ (✅ 17:11) – zurück zur Kamera, die mit den neuen Einstellungen neu startet
        // ✅ 22:45 gut sichtbar, weiße Schrift, 52 hoch; ✅ 23:47 Farbe #2C1758
        val apply = TextView(this).apply {
            text = "Apply"
            textSize = 17f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = "Apply and return to camera"
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.argb(80, 255, 255, 255)),
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.rgb(0x2C, 0x17, 0x58)); cornerRadius = dp(4).toFloat()
                }, null)
            setOnClickListener { finish() }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(apply, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply {
                setMargins(pad, dp(8), pad, dp(16))
            })
        }
        setContentView(root)
        build()
    }

    /** „Entwicklungstests“ ist zugeklappt (✅ 2026-12-08 07:09: sichtbar nur der Ton) */
    private var testsOpen = false

    private fun build() {
        list.removeAllViews()

        // ✅ 07:09 einzige Alltags-Einstellung, ohne lange Beschreibung
        list.addView(Switch(this).apply {
            text = "Shutter sound"
            setTextColor(Color.WHITE)
            textSize = 17f
            minHeight = dp(56)
            setPadding(0, dp(16), 0, 0)
            isChecked = Prefs.shutterSound(this@SettingsActivity)
            setOnCheckedChangeListener { _, v ->
                Prefs.setShutterSound(this@SettingsActivity, v)
                if (v) preview()
            }
        })

        // ---- Entwicklungstests: zugeklappt ----
        list.addView(TextView(this).apply {
            text = (if (testsOpen) "▾  " else "▸  ") + "Development tests"
            setTextColor(Color.rgb(0xB0, 0xB0, 0xB0))
            textSize = 16f
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(0, dp(32), 0, 0)
            isClickable = true
            isFocusable = true
            contentDescription = if (testsOpen) "Collapse development tests" else "Expand development tests"
            setOnClickListener { testsOpen = !testsOpen; build() }
        })
        if (testsOpen) {
            description("Changes apply when you return to the camera with “Apply” or the back gesture; the camera restarts.")

            heading("Near-range hints")
            description("“Too close · min 60 cm” in the message line when the picture is unsharp at the lens’s minimum focus distance, and bracket-shaped zoom ticks (with serifs) for focal lengths that cannot focus at the current distance. Default: on.")
            list.addView(Switch(this).apply {
                text = "Near-range hints"
                setTextColor(Color.WHITE)
                textSize = 15f
                isChecked = Prefs.nearHints(this@SettingsActivity)
                setOnCheckedChangeListener { _, v -> Prefs.setNearHints(this@SettingsActivity, v) }
            })

            heading("Sharpness signal v2")
            description("Violet noise on sharp edges: measures edge width in sensor pixels (blurred edges and grain do not count), fewer dots, more transparent. Off = behaviour up to build 63. Default: on.")
            list.addView(Switch(this).apply {
                text = "Sharpness signal v2"
                setTextColor(Color.WHITE)
                textSize = 15f
                isChecked = Prefs.violetV2(this@SettingsActivity)
                setOnCheckedChangeListener { _, v -> Prefs.setVioletV2(this@SettingsActivity, v) }
            })

            heading("Image stabilisation (EIS) at 110 mm")
            description(
                "OIS of the main and tele cameras always works. Electronic stabilisation (EIS) is off on all lenses because it cuts off image edge " +
                    "to compensate. At 110 mm it can calm the viewfinder, at the price of a slightly narrower field of view. Default: off. (Currently without effect in the new build.)"
            )
            list.addView(Switch(this).apply {
                text = "EIS at 110 mm"
                setTextColor(Color.WHITE)
                textSize = 15f
                isChecked = Prefs.teleEis(this@SettingsActivity)
                setOnCheckedChangeListener { _, v -> Prefs.setTeleEis(this@SettingsActivity, v) }
            })

            heading("Diagnostics line")
            description("Shows active lens, zoom factor, exposure time, ISO, AF state with focus distance, sharpness measurement (edge steepness), colour space and stabilisation above the viewfinder.")
            list.addView(Switch(this).apply {
                text = "Show diagnostics line"
                setTextColor(Color.WHITE)
                textSize = 15f
                isChecked = Prefs.diagnose(this@SettingsActivity)
                setOnCheckedChangeListener { _, v -> Prefs.setDiagnose(this@SettingsActivity, v) }
            })

            heading("Self-test: zoom and 2× mode")
            description(
                "Place the phone still, e.g. against a bookshelf 1–2 m away. The camera then zooms by itself across all lenses and in and out of " +
                    "the 2× sensor crops (about 1.5 min) and measures session switches, still-image time, stalls, jumps in scale and position, and brightness. " +
                    "Don't touch the screen; a touch aborts. At the end: report to copy, also saved under Download/Focus."
            )
            list.addView(TextView(this).apply {
                text = "Run self-test"
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                minHeight = dp(48)
                isClickable = true
                isFocusable = true
                background = android.graphics.drawable.GradientDrawable().apply {
                    setStroke(dp(1), Color.WHITE); cornerRadius = dp(4).toFloat()
                }
                setOnClickListener {
                    Prefs.setSelfTestPending(this@SettingsActivity, true)
                    finish()
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(8) })

            heading("Close-range measurement")
            description(
                "Measures at which zoom and distance the picture stays sharp, which lens works, and how fast focus returns. " +
                    "The app tells you each distance (100, 50, 30, 20, 10, 7, 5, 3, 2 cm); you hold the phone at that distance " +
                    "above a flat, textured surface such as a keyboard and tap Ready. Then the zoom runs by itself (about 40 s per distance). " +
                    "Run it once in normal light and once in dim light. The photo measurement does the same at 100, 30, 10 and 5 cm but takes a real photo " +
                    "at 8 zoom steps (32 photos, deleted again by the app) and reports megapixels, lens used and sharpness of the saved file. " +
                    "The framing test compares each edge of the viewfinder with the saved photo at 66 zoom steps, in two passes (about 2 m and 40 cm), and suggests a correction table (photos deleted again). " +
                    "Report: copy it, also saved under Download/Focus (text and CSV)."
            )
            for ((label, mode) in listOf("Run measurement (normal light)" to 1, "Run measurement (dim light)" to 2, "Run photo measurement (real test photos)" to 3, "Run framing test (viewfinder vs photo)" to 4)) {
                list.addView(TextView(this).apply {
                    text = label
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    isClickable = true
                    isFocusable = true
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setStroke(dp(1), Color.WHITE); cornerRadius = dp(4).toFloat()
                    }
                    setOnClickListener {
                        Prefs.setNearTestPending(this@SettingsActivity, mode)
                        finish()
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(8) })
            }

            val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
            description("\nVersion $version")
        }
    }

    private val sound by lazy { ShutterSound(this) }

    /** Probe (✅ 07:09): nur der klassische Klang, wenn alles klappt (1/125 s, ohne Warnung) */
    private fun preview() {
        sound.enabled = true
        if (!sound.audible()) {
            Toast.makeText(this, "Phone is on silent or vibrate – no sound check", Toast.LENGTH_SHORT).show()
            return
        }
        sound.play(8_000_000L, false)
    }

    override fun onDestroy() {
        sound.release()
        super.onDestroy()
    }

    private fun heading(t: String) = list.addView(TextView(this).apply {
        text = t
        setTextColor(Color.WHITE)
        textSize = 18f
        setPadding(0, dp(24), 0, dp(4))
    })

    private fun description(t: String) = list.addView(TextView(this).apply {
        text = t
        setTextColor(Color.rgb(0xB0, 0xB0, 0xB0))
        textSize = 14f
        setPadding(0, 0, 0, dp(8))
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    })

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
}
