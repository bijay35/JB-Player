package com.omniplay.player

import android.content.Context
import android.content.SharedPreferences

/**
 * Settings remembered per media item (keyed by location): speed, chosen tracks,
 * an external subtitle file and the zoom mode.
 */
object MediaSettings {
    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("media_settings", Context.MODE_PRIVATE)

    private fun k(name: String, location: String) = "$name|$location"

    fun rate(c: Context, location: String): Float = prefs(c).getFloat(k("rate", location), 1f)
    fun setRate(c: Context, location: String, rate: Float) {
        val e = prefs(c).edit()
        if (rate == 1f) e.remove(k("rate", location)) else e.putFloat(k("rate", location), rate)
        e.apply()
    }

    /** null = never chosen for this item. */
    fun audioTrack(c: Context, location: String): Int? =
        prefs(c).getInt(k("audio", location), Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
    fun setAudioTrack(c: Context, location: String, id: Int) =
        prefs(c).edit().putInt(k("audio", location), id).apply()

    /** null = never chosen; -1 = subtitles turned off. */
    fun spuTrack(c: Context, location: String): Int? =
        prefs(c).getInt(k("spu", location), Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
    fun setSpuTrack(c: Context, location: String, id: Int) =
        prefs(c).edit().putInt(k("spu", location), id).apply()

    fun subtitleFile(c: Context, location: String): String? = prefs(c).getString(k("subfile", location), null)
    fun setSubtitleFile(c: Context, location: String, path: String) =
        prefs(c).edit().putString(k("subfile", location), path).remove(k("spu", location)).apply()

    /** Index into the player's zoom modes, or null to use the global default. */
    fun scale(c: Context, location: String): Int? =
        prefs(c).getInt(k("scale", location), -1).takeIf { it >= 0 }
    fun setScale(c: Context, location: String, index: Int) =
        prefs(c).edit().putInt(k("scale", location), index).apply()

    /** Carry everything over when a file is renamed. */
    fun move(c: Context, from: String, to: String) {
        val p = prefs(c)
        val e = p.edit()
        for ((key, value) in p.all) {
            val sep = key.indexOf('|')
            if (sep < 0 || key.substring(sep + 1) != from) continue
            val newKey = key.substring(0, sep + 1) + to
            when (value) {
                is Int -> e.putInt(newKey, value)
                is Float -> e.putFloat(newKey, value)
                is String -> e.putString(newKey, value)
            }
            e.remove(key)
        }
        e.apply()
    }

    fun clear(c: Context, location: String) {
        val p = prefs(c)
        val e = p.edit()
        p.all.keys.filter { it.substringAfter('|') == location }.forEach { e.remove(it) }
        e.apply()
    }
}

/** Global subtitle appearance. libVLC reads these when the player engine is created. */
data class SubtitleStyle(
    val size: Int = 1,          // 0 small, 1 normal, 2 large, 3 extra large
    val color: Int = 0,         // index into COLORS
    val bold: Boolean = false,
    val background: Boolean = false,
    val raised: Boolean = false,
) {
    companion object {
        val SIZE_LABELS = arrayOf("Small", "Normal", "Large", "Extra large")
        val TEXT_SCALE = intArrayOf(75, 100, 140, 190)   // percent of the engine's default size
        val COLOR_LABELS = arrayOf("White", "Yellow", "Cyan", "Green")
        val COLORS = intArrayOf(0xFFFFFF, 0xFFEB3B, 0x4DD0E1, 0x76FF03)

        fun load(c: Context): SubtitleStyle {
            val p = c.getSharedPreferences("player", Context.MODE_PRIVATE)
            return SubtitleStyle(
                p.getInt("sub_size", 1).coerceIn(0, 3),
                p.getInt("sub_color", 0).coerceIn(0, COLORS.size - 1),
                p.getBoolean("sub_bold", false),
                p.getBoolean("sub_bg", false),
                p.getBoolean("sub_raised", false),
            )
        }
    }

    fun save(c: Context) {
        c.getSharedPreferences("player", Context.MODE_PRIVATE).edit()
            .putInt("sub_size", size).putInt("sub_color", color)
            .putBoolean("sub_bold", bold).putBoolean("sub_bg", background).putBoolean("sub_raised", raised)
            .apply()
    }

    /** Text size has to be set per media: libVLC ignores it as an engine option on Android. */
    fun mediaOptions(): List<String> = listOf(":sub-text-scale=${TEXT_SCALE[size]}")

    fun libVlcOptions(): List<String> = buildList {
        add("--freetype-color=${COLORS[color]}")
        if (bold) add("--freetype-bold")
        add("--freetype-background-opacity=${if (background) 160 else 0}")
        add("--freetype-background-color=0")
        if (raised) add("--sub-margin=80")
    }
}
