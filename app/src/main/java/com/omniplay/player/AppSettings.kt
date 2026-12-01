package com.omniplay.player

import android.content.Context

/** App-wide preferences shown on the Settings page. Defaults can differ per device type. */
object AppSettings {
    private const val PREFS = "settings"

    /** Mini-player bar in the library: on for phones/tablets, off by default on TV. */
    fun showMiniPlayer(c: Context): Boolean =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("mini_player", !c.isTv())

    fun setShowMiniPlayer(c: Context, on: Boolean) =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("mini_player", on).apply()

    // These two live in the "player" prefs because the player's ⋮ menu also toggles them.
    fun hardwareDecoding(c: Context) = c.getSharedPreferences("player", Context.MODE_PRIVATE).getBoolean("hw", true)
    fun setHardwareDecoding(c: Context, on: Boolean) =
        c.getSharedPreferences("player", Context.MODE_PRIVATE).edit().putBoolean("hw", on).apply()

    fun backgroundVideo(c: Context) = c.getSharedPreferences("player", Context.MODE_PRIVATE).getBoolean("bg_video", false)
    fun setBackgroundVideo(c: Context, on: Boolean) =
        c.getSharedPreferences("player", Context.MODE_PRIVATE).edit().putBoolean("bg_video", on).apply()
}
