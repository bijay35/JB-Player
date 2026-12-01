package com.omniplay.player

import android.content.Context

/**
 * "NEW" badge: a file added in the last 30 days that hasn't been played yet. Files that were already
 * on the device when this feature first ran never count as new, so an existing library isn't all badged.
 */
object NewMedia {
    private const val MAX_AGE_S = 30L * 24 * 3600

    @Volatile private var baseline = -1L
    @Volatile private var played: MutableSet<String>? = null

    private fun prefs(c: Context) = c.getSharedPreferences("playback", Context.MODE_PRIVATE)

    /** Call at startup so the cut-off is the first launch, not the first time a video is drawn. */
    fun init(c: Context) { baseline(c) }

    /** MediaStore date_added (seconds) after which files can be "new". */
    private fun baseline(c: Context): Long {
        if (baseline < 0) {
            val p = prefs(c)
            baseline = p.getLong("new_since", 0L).takeIf { it > 0 } ?: (System.currentTimeMillis() / 1000).also {
                p.edit().putLong("new_since", it).apply()
            }
        }
        return baseline
    }

    private fun played(c: Context): MutableSet<String> =
        played ?: HashSet(prefs(c).getStringSet("played", null) ?: emptySet<String>()).also { played = it }

    fun isNew(c: Context, item: MediaItem): Boolean {
        val added = item.dateAdded
        if (added <= baseline(c) || System.currentTimeMillis() / 1000 - added > MAX_AGE_S) return false
        return item.location !in played(c)
    }

    /** Called whenever something starts playing. */
    fun markPlayed(c: Context, location: String) {
        val set = played(c)
        if (set.add(location)) prefs(c).edit().putStringSet("played", HashSet(set)).apply()
    }

    fun wasPlayed(c: Context, location: String) = location in played(c)
}
