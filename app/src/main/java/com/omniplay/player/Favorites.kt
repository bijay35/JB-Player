package com.omniplay.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** User's favourite videos/songs, newest first. Keyed by location like resume positions. */
object Favorites {
    data class Fav(val location: String, val title: String, val isVideo: Boolean, val added: Long)

    private fun prefs(c: Context) = c.getSharedPreferences("favorites", Context.MODE_PRIVATE)

    /** In-memory copy: the library checks every visible item while scrolling. */
    @Volatile private var cache: List<Fav>? = null
    @Volatile private var locations: Set<String> = emptySet()

    fun all(c: Context): List<Fav> {
        cache?.let { return it }
        val raw = prefs(c).getString("list", null)
        val list = if (raw == null) emptyList() else try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Fav(o.getString("l"), o.optString("t"), o.optBoolean("v", true), o.optLong("ts"))
            }
        } catch (_: Exception) { emptyList() }
        cache = list
        locations = list.mapTo(HashSet()) { it.location }
        return list
    }

    fun contains(c: Context, location: String): Boolean {
        if (cache == null) all(c)
        return location in locations
    }

    /** Adds or removes; returns true if it's now a favourite. */
    fun toggle(c: Context, location: String, title: String, isVideo: Boolean): Boolean {
        val list = all(c)
        return if (list.any { it.location == location }) {
            save(c, list.filterNot { it.location == location }); false
        } else {
            save(c, listOf(Fav(location, title, isVideo, System.currentTimeMillis())) + list); true
        }
    }

    fun remove(c: Context, location: String) = save(c, all(c).filterNot { it.location == location })

    /** Keep a favourite when its file is renamed. */
    fun move(c: Context, from: String, to: String, newTitle: String) =
        save(c, all(c).map { if (it.location == from) it.copy(location = to, title = newTitle) else it })

    private fun save(c: Context, list: List<Fav>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("l", it.location).put("t", it.title).put("v", it.isVideo).put("ts", it.added)) }
        prefs(c).edit().putString("list", arr.toString()).apply()
        cache = list
        locations = list.mapTo(HashSet()) { it.location }
    }
}
