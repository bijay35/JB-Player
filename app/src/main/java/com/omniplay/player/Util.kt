package com.omniplay.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.util.Locale

fun formatTime(ms: Long): String {
    if (ms <= 0) return "0:00"
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%d:%02d", m, s)
}

fun formatSize(bytes: Long): String {
    if (bytes <= 0) return ""
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i <= 1) String.format(Locale.US, "%.0f %s", v, units[i])
    else String.format(Locale.US, "%.1f %s", v, units[i])
}

fun resolutionLabel(w: Int, h: Int): String {
    val short = minOf(w, h)
    return when {
        short <= 0 -> ""
        short >= 2000 -> "4K"
        short >= 1400 -> "1440p"
        short >= 1000 -> "1080p"
        short >= 700 -> "720p"
        short >= 470 -> "480p"
        else -> "${short}p"
    }
}

private val AUDIO_EXT = setOf(
    "mp3", "flac", "wav", "ogg", "oga", "opus", "m4a", "aac", "wma", "ape", "alac", "aiff", "aif",
    "mka", "ac3", "dts", "amr", "mid", "midi", "wv", "tta", "dsf", "dff", "mpc", "spx", "xm", "mod", "s3m", "it"
)

fun looksLikeAudio(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase(Locale.US) in AUDIO_EXT

/** Human readable name for anything we can be asked to play: path, file://, content:// or a URL. */
fun displayNameFor(context: Context, location: String): String {
    val uri = Uri.parse(location)
    when (uri.scheme) {
        null, "", "file" -> return (uri.path ?: location).substringAfterLast('/')
        "content" -> {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0)?.let { return it } }
            } catch (_: Exception) { }
            return uri.lastPathSegment?.substringAfterLast('/') ?: location
        }
        else -> {
            val last = uri.lastPathSegment
            return if (!last.isNullOrBlank()) Uri.decode(last) else (uri.host ?: location)
        }
    }
}

/** True on Android TV / Google TV (remote control, no touch). */
fun Context.isTv(): Boolean {
    val ui = getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager
    return ui.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
        packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

/**
 * Realtek hardware video decoders (common in TCL/Google TV boxes) mishandle rotated video: they
 * report swapped/square frame sizes, so the picture comes out stretched. Detected once per process.
 */
val hasRealtekVideoDecoder: Boolean by lazy {
    try {
        android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any {
            !it.isEncoder && it.name.contains("realtek", ignoreCase = true) &&
                it.supportedTypes.any { t -> t.startsWith("video/") }
        }
    } catch (_: Exception) { false }
}
