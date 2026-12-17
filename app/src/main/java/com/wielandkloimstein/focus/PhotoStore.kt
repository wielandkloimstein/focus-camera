package com.wielandkloimstein.focus

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import java.util.concurrent.Executors

/** Ein Foto der App: JPEG und DNG mit gleichem Namen sind ein Eintrag. */
data class Photo(val name: String, val jpeg: Uri?, val dng: Uri?)

/** Fotos aus DCIM/Focus (und dem früheren Ordner DCIM/5D-Cam) finden und Vorschaubilder aus der JPEG-Datei laden. */
class PhotoStore(private val context: Context) {

    private companion object { const val THUMB_SIDE = 480 }

    private val resolver = context.contentResolver
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newFixedThreadPool(2)
    private val thumbs = LruCache<String, Bitmap>(8)
    private val loading = mutableSetOf<String>()

    /** Neueste zuerst. Läuft im Hintergrund, Ergebnis auf dem Hauptthread. */
    fun load(done: (List<Photo>) -> Unit) {
        background {
            val list = try { query() } catch (e: Exception) { emptyList() }
            main.post { done(list) }
        }
    }

    private fun query(): List<Photo> {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        val jpegs = mutableMapOf<String, Uri>()
        val dngs = mutableMapOf<String, Uri>()
        resolver.query(
            collection, projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf("${Config.PHOTO_FOLDER}%", "${Config.OLD_PHOTO_FOLDER}%"), null
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            while (c.moveToNext()) {
                val name = c.getString(nameCol) ?: continue
                if (!name.startsWith(Config.FILE_PREFIX) && !name.startsWith(Config.OLD_FILE_PREFIX)) continue
                val uri = ContentUris.withAppendedId(collection, c.getLong(idCol))
                val base = name.substringBeforeLast('.')
                when (name.substringAfterLast('.').lowercase()) {
                    "jpg", "jpeg" -> jpegs[base] = uri
                    "dng" -> dngs[base] = uri
                }
            }
        }
        // nach Aufnahmezeit (Teil nach dem Präfix), neueste zuerst; alte und neue Namen gemischt
        return (jpegs.keys + dngs.keys).distinct().sortedByDescending { it.substringAfter('_') }.map { Photo(it, jpegs[it], dngs[it]) }
    }

    /** Vorschaubild aus dem Zwischenspeicher, sonst null und Laden anstoßen. Build 52: aus der JPEG-Datei selbst. */
    fun thumb(p: Photo, ready: () -> Unit): Bitmap? {
        thumbs.get(p.name)?.let { return it }
        val uri = p.jpeg ?: return null
        if (p.name in loading) return null
        loading += p.name
        background {
            val b = decodeThumb(uri)
            main.post {
                loading -= p.name
                if (b != null) thumbs.put(p.name, b)
                ready()
            }
        }
        return null
    }

    /** Build 52 (✅ 2026-12-09 08:30): Vorschaubild des gerade gespeicherten Fotos, aus der JPEG-Datei selbst (nie aus dem Sucherbild). */
    fun thumbFromFile(uri: Uri, done: (Bitmap?) -> Unit) {
        background {
            val b = decodeThumb(uri)
            main.post { done(b) }
        }
    }

    /** Verkleinertes JPEG (längste Kante mindestens THUMB_SIDE), gedreht nach EXIF, wie es die Foto-App zeigt. */
    private fun decodeThumb(uri: Uri): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / (sample * 2) >= THUMB_SIDE) sample *= 2
        val bmp = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        }
        val rot = resolver.openInputStream(uri)?.use { s ->
            when (ExifInterface(s).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } ?: 0
        if (bmp != null && rot != 0) Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, true) else bmp
    } catch (e: Throwable) {
        null
    }

    /** Vorschaubild nur aus dem Zwischenspeicher, ohne Laden. */
    fun peekThumb(p: Photo): Bitmap? = thumbs.get(p.name)

    /** Review (N3): Lade-Threads beenden, wenn die Activity endet. */
    fun release() { loader.shutdown() }

    /** Im Hintergrund ausführen; nach release() still nichts tun (ein spätes Speicher-Ereignis darf nicht abstürzen). */
    private fun background(task: () -> Unit) {
        try { loader.execute(task) } catch (e: java.util.concurrent.RejectedExecutionException) { }
    }
}
