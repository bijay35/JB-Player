package com.omniplay.player

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class RecentEntry(val location: String, val title: String, val isVideo: Boolean, val time: Long)

/** Remembers resume positions and recently played items. */
object PlaybackStore {
    private const val MAX_RECENT = 60

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("playback", Context.MODE_PRIVATE)

    fun savePosition(c: Context, key: String, position: Long, length: Long) {
        if (length <= 0) return
        // Treat "almost finished" as finished so it starts from the beginning next time.
        if (position < 3000 || length - position < 5000) { clearPosition(c, key); return }
        prefs(c).edit().putLong("pos:$key", position).putLong("len:$key", length).apply()
    }

    fun position(c: Context, key: String): Long = prefs(c).getLong("pos:$key", 0)

    /** Watched fraction 0..1, or -1 if nothing saved. */
    fun progress(c: Context, key: String): Float {
        val p = prefs(c)
        val pos = p.getLong("pos:$key", 0)
        val len = p.getLong("len:$key", 0)
        return if (pos > 0 && len > 0) (pos.toFloat() / len).coerceIn(0f, 1f) else -1f
    }

    fun clearPosition(c: Context, key: String) {
        prefs(c).edit().remove("pos:$key").remove("len:$key").apply()
    }

    fun addRecent(c: Context, entry: RecentEntry) {
        NewMedia.markPlayed(c, entry.location)
        val list = recents(c).filterNot { it.location == entry.location }.toMutableList()
        list.add(0, entry)
        val arr = JSONArray()
        list.take(MAX_RECENT).forEach {
            arr.put(JSONObject().put("l", it.location).put("t", it.title).put("v", it.isVideo).put("ts", it.time))
        }
        prefs(c).edit().putString("recent", arr.toString()).apply()
    }

    fun removeRecent(c: Context, location: String) {
        val arr = JSONArray()
        recents(c).filterNot { it.location == location }.forEach {
            arr.put(JSONObject().put("l", it.location).put("t", it.title).put("v", it.isVideo).put("ts", it.time))
        }
        prefs(c).edit().putString("recent", arr.toString()).apply()
    }

    fun clearRecents(c: Context) { prefs(c).edit().remove("recent").apply() }

    fun recents(c: Context): List<RecentEntry> {
        val raw = prefs(c).getString("recent", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                RecentEntry(o.getString("l"), o.optString("t"), o.optBoolean("v", true), o.optLong("ts"))
            }
        } catch (_: Exception) { emptyList() }
    }
}
