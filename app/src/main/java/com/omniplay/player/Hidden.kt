package com.omniplay.player

import android.app.Activity
import android.content.Context
import android.text.InputType
import android.widget.FrameLayout
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Folders and files the user hid from the library. They only show up in the "Hidden items" view,
 * which asks for a PIN when one is set. Stored in SharedPreferences "hidden" (PIN as salted SHA-256).
 */
object Hidden {
    private fun prefs(c: Context) = c.getSharedPreferences("hidden", Context.MODE_PRIVATE)

    @Volatile private var folders: Set<String>? = null
    @Volatile private var items: Set<String>? = null

    fun folders(c: Context): Set<String> = folders ?: (prefs(c).getStringSet("folders", null)?.toSet() ?: emptySet()).also { folders = it }
    fun items(c: Context): Set<String> = items ?: (prefs(c).getStringSet("items", null)?.toSet() ?: emptySet()).also { items = it }

    fun isEmpty(c: Context) = folders(c).isEmpty() && items(c).isEmpty()

    /** Hidden on its own, or inside a hidden folder. */
    fun isHidden(c: Context, item: MediaItem) = isHidden(c, item.location, item.folderPath)

    fun isHidden(c: Context, location: String, folderPath: String? = null): Boolean {
        if (location in items(c)) return true
        val parent = folderPath?.takeIf { it.isNotEmpty() } ?: if (location.contains("://")) null else File(location).parent
        return parent != null && parent in folders(c)
    }

    fun isFolderHidden(c: Context, path: String) = path in folders(c)

    fun hideItems(c: Context, locations: Collection<String>) = saveItems(c, items(c) + locations)
    fun unhideItem(c: Context, location: String) = saveItems(c, items(c) - location)
    fun hideFolder(c: Context, path: String) = saveFolders(c, folders(c) + path)
    fun unhideFolder(c: Context, path: String) = saveFolders(c, folders(c) - path)

    /** Keep a hidden file hidden after it's renamed. */
    fun move(c: Context, from: String, to: String) {
        if (from in items(c)) saveItems(c, items(c) - from + to)
    }

    private fun saveItems(c: Context, set: Set<String>) {
        items = set
        prefs(c).edit().putStringSet("items", HashSet(set)).apply()
    }

    private fun saveFolders(c: Context, set: Set<String>) {
        folders = set
        prefs(c).edit().putStringSet("folders", HashSet(set)).apply()
    }

    // ------------------------------------------------------------------ PIN

    fun hasPin(c: Context) = prefs(c).contains("pin_hash")

    fun checkPin(c: Context, pin: String): Boolean {
        val p = prefs(c)
        val salt = p.getString("pin_salt", null) ?: return false
        return hash(salt, pin) == p.getString("pin_hash", null)
    }

    fun setPin(c: Context, pin: String?) {
        if (pin == null) { prefs(c).edit().remove("pin_hash").remove("pin_salt").apply(); return }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        prefs(c).edit().putString("pin_salt", salt).putString("pin_hash", hash(salt, pin)).apply()
    }

    private fun hash(salt: String, pin: String) =
        MessageDigest.getInstance("SHA-256").digest("$salt:$pin".toByteArray()).joinToString("") { "%02x".format(it) }

    /** Runs [onOk] right away when no PIN is set, otherwise after the right PIN is entered. */
    fun unlock(activity: Activity, onOk: () -> Unit) {
        if (!hasPin(activity)) { onOk(); return }
        pinDialog(activity, "Enter PIN") { pin ->
            if (checkPin(activity, pin)) { onOk(); true }
            else { Toast.makeText(activity, "Wrong PIN", Toast.LENGTH_SHORT).show(); false }
        }
    }

    /** Asks for a new PIN twice, then saves it. */
    fun choosePin(activity: Activity, onDone: () -> Unit) {
        pinDialog(activity, "New PIN (4–8 digits)") { first ->
            if (first.length !in 4..8) {
                Toast.makeText(activity, "Use 4 to 8 digits", Toast.LENGTH_SHORT).show(); return@pinDialog false
            }
            pinDialog(activity, "Enter the PIN again") { second ->
                if (second == first) {
                    setPin(activity, first)
                    Toast.makeText(activity, "PIN set", Toast.LENGTH_SHORT).show()
                    onDone()
                } else Toast.makeText(activity, "PINs don't match", Toast.LENGTH_SHORT).show()
                true
            }
            true
        }
    }

    /** [onEntered] returns false to keep the dialog's input cleared for another try. */
    private fun pinDialog(activity: Activity, title: String, onEntered: (String) -> Boolean) {
        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input = TextInputEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            isSingleLine = true
        }
        val container = FrameLayout(activity).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(TextInputLayout(activity).apply { addView(input) })
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(container)
            .setPositiveButton("OK") { _, _ -> onEntered(input.text?.toString().orEmpty()) }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }
}
