package com.omniplay.player

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/** Frame rate per video, detected in the background and cached on disk. */
object VideoInfo {
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val memory = ConcurrentHashMap<String, Float>()     // <= 0 means "unknown"
    private val pending = ConcurrentHashMap.newKeySet<String>()

    private fun key(item: MediaItem) = "fps|${item.location}|${item.size}"

    /** Cached frame rate, 0 if known to be unavailable, or null if not looked up yet. */
    fun cachedFps(context: Context, item: MediaItem): Float? {
        val k = key(item)
        memory[k]?.let { return it }
        val p = context.getSharedPreferences("video_info", Context.MODE_PRIVATE)
        if (!p.contains(k)) return null
        return p.getFloat(k, 0f).also { memory[k] = it }
    }

    /** Detect in the background; [onResult] runs on the main thread. */
    fun loadFps(context: Context, item: MediaItem, onResult: (Float) -> Unit) {
        val k = key(item)
        if (!pending.add(k)) return
        val app = context.applicationContext
        executor.execute {
            val fps = try { detect(app, item.location) } catch (_: Throwable) { 0f }
            memory[k] = fps
            app.getSharedPreferences("video_info", Context.MODE_PRIVATE).edit().putFloat(k, fps).apply()
            pending.remove(k)
            main.post { onResult(fps) }
        }
    }

    private fun detect(context: Context, location: String): Float {
        val uri = Uri.parse(location)
        if (!(uri.scheme.isNullOrEmpty() || uri.scheme == "file" || uri.scheme == "content")) return 0f
        val ex = MediaExtractor()
        try {
            if (uri.scheme.isNullOrEmpty()) ex.setDataSource(location) else ex.setDataSource(context, uri, null)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return 0f
            val format = ex.getTrackFormat(track)
            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                val fps = try { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                catch (_: Exception) { format.getFloat(MediaFormat.KEY_FRAME_RATE) }
                if (fps in 1f..1000f) return fps
            }
            // No declared rate (common in MKV): estimate from the spacing of the first frames.
            ex.selectTrack(track)
            val times = ArrayList<Long>()
            while (times.size < 60) {
                val t = ex.sampleTime
                if (t < 0) break
                times += t
                if (!ex.advance()) break
            }
            if (times.size < 3) return 0f
            times.sort()                                   // decode order → presentation order
            val deltas = times.zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
            if (deltas.isEmpty()) return 0f
            val median = deltas[deltas.size / 2]
            return (1_000_000f / median).takeIf { it in 1f..1000f } ?: 0f
        } finally {
            ex.release()
        }
    }

    /** "30 fps", "23.98 fps", "59.94 fps". */
    fun format(fps: Float): String {
        val rounded = fps.roundToInt()
        return if (abs(fps - rounded) < 0.05f) "$rounded fps"
        else String.format(Locale.US, "%.2f fps", fps)
    }
}
