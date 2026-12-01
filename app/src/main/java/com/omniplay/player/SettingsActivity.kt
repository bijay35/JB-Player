package com.omniplay.player

import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File

/** Simple settings list that works with touch and with a TV remote (each row is one focusable item). */
class SettingsActivity : AppCompatActivity() {

    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        Accent.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.settings_toolbar).setNavigationOnClickListener { finish() }
        if (isTv()) findViewById<View>(R.id.settings_root).setPadding(dp(40), dp(20), dp(40), dp(16))
        list = findViewById(R.id.settings_list)

        header("Appearance")
        accentRow()

        header("Library")
        switchRow(
            "Mini player",
            "Show a \"now playing\" bar at the bottom of the library while something plays in the background",
            AppSettings.showMiniPlayer(this),
        ) { AppSettings.setShowMiniPlayer(this, it) }

        header("Playback")
        switchRow(
            "Hardware decoding",
            "Faster and uses less battery. Turn off only if a video shows a green or corrupted picture",
            AppSettings.hardwareDecoding(this),
        ) { AppSettings.setHardwareDecoding(this, it) }
        switchRow(
            "Keep playing videos in background",
            "When you leave the player, a video keeps playing as audio only (music always does)",
            AppSettings.backgroundVideo(this),
        ) { AppSettings.setBackgroundVideo(this, it) }

        header("Privacy")
        actionRow("PIN for hidden items", pinSummary()) { sub -> managePin(sub) }

        header("Storage")
        actionRow("Clear thumbnail cache", thumbnailCacheSummary()) { row -> confirmClearThumbnails(row) }

        header("About")
        actionRow(
            "${getString(R.string.app_name)} ${BuildConfig.VERSION_NAME} · build ${BuildConfig.VERSION_CODE}",
            "Built ${BuildConfig.BUILD_DATE} · No ads, no tracking · Engine: libVLC" +
                if (hasRealtekVideoDecoder) " + ExoPlayer (TV)" else ""
        ) {}

        // Remote control: start on the first setting, not the toolbar's back arrow.
        (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.isFocusable }?.let { first ->
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) first.isFocusedByDefault = true
            first.post { first.requestFocus() }
        }
    }

    private fun header(text: String) {
        list.addView(TextView(this).apply {
            this.text = text
            setTextColor(accentColor())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(16), dp(20), dp(16), dp(6))
        })
    }

    private fun row(title: String, summary: String): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundResource(R.drawable.bg_focus_rect)
            isFocusable = true
            isClickable = true
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        })
        val sub = TextView(this).apply {
            text = summary
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(2), 0, 0)
        }
        texts.addView(sub)
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        list.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return row to sub
    }

    private fun switchRow(title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        val (row, _) = row(title, summary)
        val sw = MaterialSwitch(this).apply {
            isChecked = checked
            // The whole row is the focus target, so the remote never lands on the bare switch.
            isFocusable = false
            isClickable = false
        }
        row.addView(sw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = dp(16) })
        row.setOnClickListener {
            sw.isChecked = !sw.isChecked
            onChange(sw.isChecked)
        }
    }

    private fun actionRow(title: String, summary: String, onClick: (TextView) -> Unit) {
        val (row, sub) = row(title, summary)
        row.setOnClickListener { onClick(sub) }
    }

    // ------------------------------------------------------------------ hidden-items PIN

    private fun pinSummary() = if (Hidden.hasPin(this))
        "On · Hidden items (library ⋮ menu) ask for the PIN"
    else "Off · Anyone can open Hidden items from the library ⋮ menu"

    private fun managePin(summary: TextView) {
        if (!Hidden.hasPin(this)) { Hidden.choosePin(this) { summary.text = pinSummary() }; return }
        Hidden.unlock(this) {
            MaterialAlertDialogBuilder(this)
                .setTitle("PIN for hidden items")
                .setItems(arrayOf("Change PIN", "Remove PIN")) { _, which ->
                    if (which == 0) Hidden.choosePin(this) { summary.text = pinSummary() }
                    else {
                        Hidden.setPin(this, null)
                        summary.text = pinSummary()
                        Toast.makeText(this, "PIN removed", Toast.LENGTH_SHORT).show()
                    }
                }
                .show()
        }
    }

    // ------------------------------------------------------------------ accent colour

    private fun accentRow() {
        val current = Accent.options[Accent.index(this)]
        val (row, _) = row("Accent colour", "${current.name} · ${current.hex}")
        row.addView(swatch(android.graphics.Color.parseColor(current.hex), dp(32), selected = false),
            LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginStart = dp(16) })
        row.setOnClickListener { showAccentPicker() }
    }

    /** Round colour dot; a white ring marks the selected one. */
    private fun swatch(color: Int, size: Int, selected: Boolean) = View(this).apply {
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(color)
            if (selected) setStroke(dp(3), 0xFFFFFFFF.toInt())
        }
        minimumWidth = size
        minimumHeight = size
    }

    private fun showAccentPicker() {
        val currentIndex = Accent.index(this)
        val columns = if (resources.configuration.screenWidthDp >= 600) 6 else 4
        val grid = android.widget.GridLayout(this).apply {
            columnCount = columns
            setPadding(dp(12), dp(8), dp(12), 0)
        }
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        Accent.options.forEachIndexed { i, opt ->
            val color = android.graphics.Color.parseColor(opt.hex)
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(6), dp(8), dp(6), dp(8))
                setBackgroundResource(R.drawable.bg_focus_rect)
                isFocusable = true
                isClickable = true
                contentDescription = "${opt.name} ${opt.hex}"
                addView(swatch(color, dp(44), selected = i == currentIndex), LinearLayout.LayoutParams(dp(44), dp(44)))
                addView(TextView(context).apply {
                    text = opt.hex
                    setTextColor(if (i == currentIndex) 0xFFFFFFFF.toInt() else ContextCompat.getColor(context, R.color.text_secondary))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = android.graphics.Typeface.MONOSPACE
                    setPadding(0, dp(4), 0, 0)
                })
                setOnClickListener {
                    dialog.dismiss()
                    if (i != currentIndex) {
                        Accent.set(this@SettingsActivity, i)
                        recreate()   // other screens pick it up when you return to them
                    }
                }
            }
            grid.addView(cell, android.widget.GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
            })
            if (i == currentIndex) cell.post { cell.requestFocus() }
        }
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Accent colour")
            .setMessage("Also changes the app icon (your launcher may take a moment to update it).")
            .setView(android.widget.ScrollView(this).apply { addView(grid) })
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    private fun thumbsDir() = File(cacheDir, "thumbs")

    private fun thumbnailCacheSummary(): String {
        val files = thumbsDir().listFiles()?.filter { it.length() > 0 } ?: emptyList()
        return if (files.isEmpty()) "No saved thumbnails"
        else "${files.size} saved thumbnails · ${formatSize(files.sumOf { it.length() })}. They'll be recreated when needed"
    }

    private fun confirmClearThumbnails(summary: TextView) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear thumbnail cache?")
            .setMessage("Thumbnails will be created again the next time you open the library. This may take a moment on a TV.")
            .setPositiveButton("Clear") { _, _ ->
                thumbsDir().deleteRecursively()
                ThumbnailLoader.clearMemory()
                summary.text = thumbnailCacheSummary()
                Toast.makeText(this, "Thumbnail cache cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
