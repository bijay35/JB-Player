package com.omniplay.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.View
import android.widget.ImageView
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors

/**
 * Async thumbnail loader: memory cache → disk cache → MediaStore thumbnailer →
 * MediaMetadataRetriever → [FrameGrabber] (hardware decode to a surface; needed on some TVs).
 */
object ThumbnailLoader {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val missing = Collections.synchronizedSet(HashSet<String>())
    private val executor = Executors.newFixedThreadPool(3)
    /** The GPU fallback decodes one video at a time so it doesn't swamp a weak TV chip. */
    private val heavyExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun load(view: ImageView, location: String, contentUri: Uri?, isVideo: Boolean, placeholder: View?) {
        val key = contentUri?.toString() ?: location
        view.tag = key
        cache.get(key)?.let { show(view, placeholder, it); return }
        view.setImageDrawable(null)
        placeholder?.visibility = View.VISIBLE
        val scheme = Uri.parse(location).scheme
        val isLocal = scheme.isNullOrEmpty() || scheme == "file" || scheme == "content"
        if (key in missing || !isLocal) return
        val appContext = view.context.applicationContext
        executor.execute {
            val disk = diskFile(appContext, key)
            if (disk.exists() && disk.length() == 0L) { missing += key; return@execute }   // known failure
            var bmp = if (disk.exists()) BitmapFactory.decodeFile(disk.path) else null
            if (bmp == null) bmp = try { create(appContext, location, contentUri, isVideo) } catch (_: Throwable) { null }
            if (bmp != null) {
                deliver(view, placeholder, key, bmp)
                if (!disk.exists()) saveToDisk(disk, bmp)
            } else if (isVideo) {
                heavyExecutor.execute {
                    val grabbed = FrameGrabber.grab(appContext, location)
                    if (grabbed != null) {
                        deliver(view, placeholder, key, grabbed)
                        saveToDisk(disk, grabbed)
                    } else {
                        missing += key
                        try { disk.parentFile?.mkdirs(); disk.createNewFile() } catch (_: Exception) { }
                    }
                }
            } else missing += key
        }
    }

    /** Forget in-memory thumbnails and known failures (after the disk cache is cleared). */
    fun clearMemory() {
        cache.evictAll()
        missing.clear()
    }

    /** Synchronous helper (call off the main thread) used by the player for cover art. */
    fun coverArt(context: Context, location: String): Bitmap? = try {
        retrieve(context, location, false)
    } catch (_: Throwable) { null }

    private fun deliver(view: ImageView, placeholder: View?, key: String, bmp: Bitmap) {
        cache.put(key, bmp)
        main.post { if (view.tag == key) show(view, placeholder, bmp) }
    }

    private fun show(view: ImageView, placeholder: View?, bmp: Bitmap) {
        view.setImageBitmap(bmp)
        placeholder?.visibility = View.GONE
    }

    private fun diskFile(context: Context, key: String): File {
        val hash = MessageDigest.getInstance("MD5").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(context.cacheDir, "thumbs"), "$hash.jpg")
    }

    private fun saveToDisk(file: File, bmp: Bitmap) {
        try {
            file.parentFile?.mkdirs()
            file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        } catch (_: Exception) { }
    }

    private fun create(context: Context, location: String, contentUri: Uri?, isVideo: Boolean): Bitmap? {
        if (contentUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return context.contentResolver.loadThumbnail(contentUri, Size(480, 270), null)
            } catch (_: Exception) { /* fall through */ }
        }
        if (contentUri != null && isVideo && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            MediaStore.Video.Thumbnails.getThumbnail(
                context.contentResolver, contentUri.lastPathSegment?.toLongOrNull() ?: -1,
                MediaStore.Video.Thumbnails.MINI_KIND, null
            )?.let { return it }
        }
        return retrieve(context, location, isVideo)
    }

    private fun retrieve(context: Context, location: String, isVideo: Boolean): Bitmap? {
        val mmr = MediaMetadataRetriever()
        try {
            val uri = Uri.parse(location)
            when (uri.scheme) {
                null, "" -> mmr.setDataSource(File(location).absolutePath)
                else -> mmr.setDataSource(context, uri)
            }
            mmr.embeddedPicture?.let { bytes ->
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
            if (!isVideo) return null
            val frame = mmr.getFrameAtTime(5_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.frameAtTime ?: return null
            val w = 480
            val h = (frame.height * w / frame.width.coerceAtLeast(1)).coerceAtLeast(1)
            return Bitmap.createScaledBitmap(frame, w, h, true).also { if (it != frame) frame.recycle() }
        } finally {
            try { mmr.release() } catch (_: Exception) { }
        }
    }
}
