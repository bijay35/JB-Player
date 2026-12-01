package com.omniplay.player

import android.app.Activity
import android.content.Context
import android.util.TypedValue

/** User-selectable accent colour, applied as a theme overlay ([R.style] Accent.N, generated in res/values/accents.xml). */
object Accent {
    data class Option(val name: String, val hex: String, val style: Int)

    val options = listOf(
        Option("Orange", "#FF6D00", R.style.Accent_0),
        Option("Deep Orange", "#FF5722", R.style.Accent_1),
        Option("Red", "#E53935", R.style.Accent_2),
        Option("Pink", "#EC407A", R.style.Accent_3),
        Option("Rose", "#F06292", R.style.Accent_4),
        Option("Purple", "#AB47BC", R.style.Accent_5),
        Option("Deep Purple", "#7E57C2", R.style.Accent_6),
        Option("Indigo", "#5C6BC0", R.style.Accent_7),
        Option("Blue", "#2196F3", R.style.Accent_8),
        Option("Light Blue", "#03A9F4", R.style.Accent_9),
        Option("Cyan", "#00BCD4", R.style.Accent_10),
        Option("Teal", "#009688", R.style.Accent_11),
        Option("Green", "#43A047", R.style.Accent_12),
        Option("Light Green", "#8BC34A", R.style.Accent_13),
        Option("Lime", "#CDDC39", R.style.Accent_14),
        Option("Amber", "#FFC107", R.style.Accent_15),
        Option("Brown", "#A1887F", R.style.Accent_16),
        Option("Silver", "#B0BEC5", R.style.Accent_17),
    )

    fun index(c: Context): Int =
        c.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("accent", 0).coerceIn(0, options.size - 1)

    fun set(c: Context, i: Int) {
        c.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putInt("accent", i).apply()
        updateLauncherIcon(c, i)
    }

    /**
     * Android can't recolour an app icon at runtime, so the manifest has one launcher alias per accent
     * (.LauncherAccentN, each with its own icon and TV banner). Enable the chosen one, disable the rest.
     */
    private fun updateLauncherIcon(c: Context, selected: Int) {
        val pm = c.packageManager
        // Enable first so there's never a moment with no launcher entry.
        val order = listOf(selected) + options.indices.filter { it != selected }
        for (i in order) {
            pm.setComponentEnabledSetting(
                android.content.ComponentName(c.packageName, "com.omniplay.player.LauncherAccent$i"),
                if (i == selected) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                android.content.pm.PackageManager.DONT_KILL_APP
            )
        }
    }

    /** Call in onCreate before setContentView. Returns the applied index (to detect later changes). */
    fun apply(a: Activity): Int = index(a).also { a.theme.applyStyle(options[it].style, true) }
}

/** The current accent colour as an ARGB int (resolved from the activity theme). */
fun Context.accentColor(): Int {
    val tv = TypedValue()
    theme.resolveAttribute(com.google.android.material.R.attr.colorPrimary, tv, true)
    return tv.data
}
