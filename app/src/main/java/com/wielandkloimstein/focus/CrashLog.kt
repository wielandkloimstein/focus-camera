package com.wielandkloimstein.focus

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Build 47: Absturzprotokoll. Ein nicht abgefangener Fehler wird mit Stacktrace gespeichert,
 * beim nächsten Start angezeigt (zum Kopieren) und unter Download/Focus abgelegt.
 */
object CrashLog {
    @Volatile private var installed = false
    private const val FILE = "crash.txt"

    fun install(c: Context) {
        if (installed) return
        installed = true
        val app = c.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                val version = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName } catch (x: Exception) { "?" }
                val text = "Focus crash · $version · " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()) +
                    " · thread ${t.name}\n\n" + sw.toString()
                File(app.filesDir, FILE).writeText(text)
            } catch (x: Throwable) { }
            previous?.uncaughtException(t, e)
        }
    }

    /** Gespeicherter Absturz (und löschen), sonst null */
    fun take(c: Context): String? {
        val f = File(c.filesDir, FILE)
        if (!f.exists()) return null
        val text = try { f.readText() } catch (e: Exception) { null }
        f.delete()
        return text
    }

    /** Text als Datei unter Download/Focus; Ergebnis: Anzeigepfad oder null */
    fun saveToDownloads(c: Context, prefix: String, text: String): String? = try {
        val name = prefix + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Focus")
        }
        val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        uri?.let { u -> c.contentResolver.openOutputStream(u)?.use { it.write(text.toByteArray()) } }
        if (uri != null) "Download/Focus/$name" else null
    } catch (e: Exception) { null }
}
