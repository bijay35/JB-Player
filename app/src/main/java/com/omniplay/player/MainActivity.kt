package com.omniplay.player

import android.Manifest
import android.app.RecoverableSecurityException
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaScannerConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import java.io.File
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ActionMode
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class Tab { VIDEOS, MUSIC, FOLDERS, RECENT, FAVORITES }
    private enum class Sort(val label: String) { NAME("Name"), DATE("Date added"), SIZE("Size"), DURATION("Length") }
    private enum class Filter(val label: String) {
        ALL("All videos"), NEW("New"), UNWATCHED("Not watched yet"), IN_PROGRESS("Continue watching"),
        UHD("4K"), FHD("1080p and above"), HDR("HDR"), PORTRAIT("Portrait"), LANDSCAPE("Landscape")
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var tabs: TabLayout
    private lateinit var contentFrame: View
    private lateinit var list: RecyclerView
    private lateinit var refresh: SwipeRefreshLayout
    private lateinit var emptyView: View
    private lateinit var emptyText: TextView
    private lateinit var emptyIcon: ImageView
    private lateinit var grantButton: MaterialButton
    private lateinit var adapter: MediaAdapter
    private lateinit var layoutManager: GridLayoutManager

    private var videos: List<MediaItem> = emptyList()
    private var audio: List<MediaItem> = emptyList()
    private var tab = Tab.VIDEOS
    private var openFolder: Entry.Folder? = null
    private var query = ""
    private var sort = Sort.DATE
    private var sortDescending = true
    private var filter = Filter.ALL
    /** Showing the PIN-protected list of hidden folders and files instead of the tabs. */
    private var showingHidden = false
    /** Set while the player is opened from the hidden view, so leaving for it doesn't re-lock. */
    private var openingPlayerFromHidden = false
    private var actionMode: ActionMode? = null
    private val selected = LinkedHashSet<String>()
    /** Locations played before (recents), refreshed on every render for the "not watched" filter. */
    private var recentLocations: Set<String> = emptySet()

    private val mediaPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { loadLibrary() }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) { }
        PlayerActivity.start(this, listOf(uri.toString()), 0)
    }

    // ---------- Mini player state ----------
    private var playback: PlaybackService? = null
    private var playbackBound = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var miniPlayer: View
    private lateinit var miniProgress: ProgressBar
    private lateinit var miniPlay: ImageButton
    private lateinit var miniArt: ImageView
    private lateinit var miniTitle: TextView
    private lateinit var miniSubtitle: TextView
    private val miniListener: () -> Unit = { updateMiniPlayer() }
    private val miniTicker = object : Runnable {
        override fun run() {
            val p = playback
            if (p != null && !p.released && p.length > 0) miniProgress.progress = (p.time * 1000 / p.length).toInt()
            handler.postDelayed(this, 1000)
        }
    }
    private val playbackConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as PlaybackService.LocalBinder).service
            playback = s
            s.addUiListener(miniListener)
            updateMiniPlayer()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            playback = null
            updateMiniPlayer()
        }
    }

    // ---------- Pending file edits (Android asks the user before we may change media) ----------
    private var pendingEdit: (() -> Unit)? = null
    private val writeRequest = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val action = pendingEdit
        pendingEdit = null
        if (r.resultCode == RESULT_OK) action?.invoke()
    }

    private val backFromFolder = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeFolder()
    }

    /** Accent applied when this screen was created; if Settings changes it, recreate on return. */
    private var appliedAccent = -1

    // ---- Swipe left/right on the library to change tabs (touch screens) ----

    private var swipeTracking = false
    private var swipeActive = false
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeStartTime = 0L
    private val swipeSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop * 2 }

    /**
     * Watches every touch before the list sees it. Once a drag is clearly horizontal, the children
     * get ACTION_CANCEL (so the card under the finger isn't clicked or long-pressed) and the rest
     * of the gesture is ours. On release, a long enough or fast enough swipe switches tabs.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeActive = false
                swipeTracking = !isTv() && ev.pointerCount == 1 && actionMode == null && !showingHidden &&
                    isInside(contentFrame, ev)
                swipeStartX = ev.rawX; swipeStartY = ev.rawY; swipeStartTime = ev.eventTime
            }
            MotionEvent.ACTION_POINTER_DOWN -> swipeTracking = false
            MotionEvent.ACTION_MOVE -> if (swipeTracking && !swipeActive) {
                val dx = ev.rawX - swipeStartX
                val dy = ev.rawY - swipeStartY
                if (Math.abs(dy) > swipeSlop && Math.abs(dy) > Math.abs(dx)) swipeTracking = false   // vertical scroll
                else if (Math.abs(dx) > swipeSlop && Math.abs(dx) > Math.abs(dy) * 2) {
                    swipeActive = true
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            MotionEvent.ACTION_UP -> if (swipeActive) {
                swipeActive = false; swipeTracking = false
                val dx = ev.rawX - swipeStartX
                val elapsed = (ev.eventTime - swipeStartTime).coerceAtLeast(1)
                val fast = Math.abs(dx) / elapsed > 0.5f   // px per ms
                if (Math.abs(dx) > dp(80) || (fast && Math.abs(dx) > dp(40))) switchTab(if (dx < 0) 1 else -1)
                return true
            }
            MotionEvent.ACTION_CANCEL -> if (swipeActive) { swipeActive = false; swipeTracking = false; return true }
        }
        if (swipeActive) return true
        return super.dispatchTouchEvent(ev)
    }

    private fun isInside(view: View, ev: MotionEvent): Boolean {
        if (!view.isShown) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return ev.rawX >= loc[0] && ev.rawX < loc[0] + view.width && ev.rawY >= loc[1] && ev.rawY < loc[1] + view.height
    }

    /** Moves one tab left (-1) or right (+1) and slides the new content in from that side. */
    private fun switchTab(step: Int) {
        val target = tabs.selectedTabPosition + step
        if (target !in 0 until tabs.tabCount) return
        tabs.getTabAt(target)?.select()
        contentFrame.animate().cancel()
        contentFrame.translationX = step * dp(48).toFloat()
        contentFrame.alpha = 0f
        contentFrame.animate().translationX(0f).alpha(1f).setDuration(180).start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedAccent = Accent.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        NewMedia.init(this)

        toolbar = findViewById(R.id.toolbar)
        tabs = findViewById(R.id.tabs)
        contentFrame = findViewById(R.id.content_frame)
        list = findViewById(R.id.list)
        refresh = findViewById(R.id.refresh)
        emptyView = findViewById(R.id.empty_view)
        emptyText = findViewById(R.id.empty_text)
        emptyIcon = findViewById(R.id.empty_icon)
        grantButton = findViewById(R.id.grant_button)
        setupMiniPlayer()
        if (isTv()) {
            // TV overscan-safe margins.
            findViewById<View>(R.id.root).setPadding(dp(40), dp(20), dp(40), dp(16))
        }

        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        sort = Sort.entries.getOrElse(prefs.getInt("sort", Sort.DATE.ordinal)) { Sort.DATE }
        sortDescending = prefs.getBoolean("sortDesc", true)
        filter = Filter.entries.getOrElse(prefs.getInt("filter", 0)) { Filter.ALL }

        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { closeFolder() }
        onBackPressedDispatcher.addCallback(this, backFromFolder)

        adapter = MediaAdapter(::onEntryClick, ::onEntryLongClick)
        layoutManager = GridLayoutManager(this, 2)
        list.layoutManager = layoutManager
        list.adapter = adapter
        list.setHasFixedSize(true)

        listOf(R.string.tab_videos, R.string.tab_music, R.string.tab_folders, R.string.tab_recent, R.string.tab_favorites).forEach {
            tabs.addTab(tabs.newTab().setText(it))
        }
        // Remote/keyboard: switch tabs as soon as one gets focus (like other TV apps), so ▼ then
        // goes into that tab's list instead of the previously selected one.
        for (i in 0 until tabs.tabCount) {
            tabs.getTabAt(i)?.view?.setOnFocusChangeListener { _, focused ->
                if (focused && tabs.selectedTabPosition != i) tabs.getTabAt(i)?.select()
            }
        }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(t: TabLayout.Tab) {
                tab = Tab.entries[t.position]
                actionMode?.finish()
                openFolder = null
                render()
                list.scrollToPosition(0)
            }
            override fun onTabUnselected(t: TabLayout.Tab) {}
            override fun onTabReselected(t: TabLayout.Tab) { list.smoothScrollToPosition(0) }
        })

        refresh.setColorSchemeColors(accentColor())
        refresh.setOnRefreshListener { loadLibrary() }

        findViewById<ExtendedFloatingActionButton>(R.id.fab_open).setOnClickListener { v ->
            PopupMenu(this, v).apply {
                menu.add(0, 1, 0, R.string.open_file).setIcon(R.drawable.ic_folder)
                menu.add(0, 2, 1, R.string.open_url).setIcon(R.drawable.ic_link)
                setForceShowIcon(true)
                setOnMenuItemClickListener {
                    if (it.itemId == 1) openFilePicker() else showUrlDialog()
                    true
                }
                show()
            }
        }

        grantButton.setOnClickListener {
            if (mediaPermissions.any { p -> shouldShowRequestPermissionRationale(p) } || !askedBefore()) {
                markAsked()
                permissionLauncher.launch(mediaPermissions)
            } else {
                // Permanently denied: send the user to the app settings page.
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        }

        if (hasPermission()) loadLibrary() else {
            markAsked()
            permissionLauncher.launch(mediaPermissions)
        }
    }

    override fun onStart() {
        super.onStart()
        // Flag 0: connect only while the service already exists; never start it just for the bar.
        playbackBound = bindService(Intent(this, PlaybackService::class.java), playbackConnection, 0)
        handler.post(miniTicker)
    }

    override fun onStop() {
        super.onStop()
        // Leaving the app re-locks the hidden view (opening a video from it doesn't).
        if (showingHidden && !openingPlayerFromHidden && Hidden.hasPin(this)) {
            showingHidden = false
            openFolder = null
            render()
        }
        openingPlayerFromHidden = false
        handler.removeCallbacks(miniTicker)
        playback?.removeUiListener(miniListener)
        playback = null
        if (playbackBound) { unbindService(playbackConnection); playbackBound = false }
    }

    override fun onResume() {
        super.onResume()
        if (appliedAccent != Accent.index(this)) { recreate(); return }
        updateSpanCount()
        // Refresh "continue watching" progress bars and the Recent tab.
        if (::adapter.isInitialized) render()
        if (::miniPlayer.isInitialized) updateMiniPlayer()   // the setting may have changed
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        updateSpanCount()
    }

    // ---------- Menu ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        val search = menu.findItem(R.id.action_search).actionView as SearchView
        search.queryHint = "Search media"
        search.maxWidth = Int.MAX_VALUE
        search.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?) = true
            override fun onQueryTextChange(q: String?): Boolean {
                query = q.orEmpty().trim()
                render()
                return true
            }
        })
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.action_filter)?.isVisible = !showingHidden && (openFolder != null || tab == Tab.VIDEOS)
        menu.findItem(R.id.action_hidden)?.isVisible = !showingHidden
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_sort -> showSortDialog()
            R.id.action_filter -> showFilterDialog()
            R.id.action_hidden -> Hidden.unlock(this) {
                actionMode?.finish()
                showingHidden = true
                openFolder = null
                render()
                list.scrollToPosition(0)
            }
            R.id.action_open_url -> showUrlDialog()
            R.id.action_settings -> startActivity(Intent(this, SettingsActivity::class.java))
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ---------- Data ----------

    private fun hasPermission() = mediaPermissions.any {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun askedBefore() = getSharedPreferences("ui", MODE_PRIVATE).getBoolean("asked", false)
    private fun markAsked() = getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("asked", true).apply()

    private fun loadLibrary() {
        if (!hasPermission()) {
            refresh.isRefreshing = false
            render()
            return
        }
        refresh.isRefreshing = true
        lifecycleScope.launch {
            val (v, a) = withContext(Dispatchers.IO) {
                MediaRepository.loadVideos(this@MainActivity) to MediaRepository.loadAudio(this@MainActivity)
            }
            videos = v
            audio = a
            // An open folder holds its own item list: swap in the fresh one (or leave if it's gone).
            openFolder = openFolder?.let { old -> MediaRepository.folders(v + a).find { it.path == old.path } }
            refresh.isRefreshing = false
            render()
        }
    }

    private fun sorted(items: List<MediaItem>): List<MediaItem> {
        val base = when (sort) {
            Sort.NAME -> items.sortedBy { it.title.lowercase() }
            Sort.DATE -> items.sortedBy { it.dateAdded }
            Sort.SIZE -> items.sortedBy { it.size }
            Sort.DURATION -> items.sortedBy { it.durationMs }
        }
        return if (sortDescending) base.reversed() else base
    }

    private fun matches(item: MediaItem) = query.isEmpty() ||
        item.title.contains(query, true) || item.artist.contains(query, true) ||
        item.album.contains(query, true) || item.folderName.contains(query, true)

    private fun visible(items: List<MediaItem>) = items.filterNot { Hidden.isHidden(this, it) }

    private fun passesFilter(item: MediaItem): Boolean {
        if (filter == Filter.ALL) return true
        if (!item.isVideo) return false
        val short = minOf(item.width, item.height)
        return when (filter) {
            Filter.ALL -> true
            Filter.NEW -> NewMedia.isNew(this, item)
            Filter.UNWATCHED -> !NewMedia.wasPlayed(this, item.location) && item.location !in recentLocations &&
                PlaybackStore.progress(this, item.location) < 0f
            Filter.IN_PROGRESS -> PlaybackStore.progress(this, item.location) > 0f
            Filter.UHD -> short >= 2000
            Filter.FHD -> short >= 1000
            Filter.HDR -> item.hdr
            Filter.PORTRAIT -> item.width > 0 && item.isPortrait
            Filter.LANDSCAPE -> item.width > 0 && !item.isPortrait
        }
    }

    private fun render() {
        val folder = openFolder
        val hiddenView = showingHidden
        backFromFolder.isEnabled = folder != null || hiddenView
        tabs.visibility = if (hiddenView) View.GONE else View.VISIBLE
        when {
            folder != null -> { toolbar.title = folder.name; toolbar.setNavigationIcon(R.drawable.ic_back) }
            hiddenView -> { toolbar.title = "Hidden items"; toolbar.setNavigationIcon(R.drawable.ic_back) }
            else -> { toolbar.setTitle(R.string.app_name); toolbar.navigationIcon = null }
        }
        val filtering = !hiddenView && filter != Filter.ALL && (folder != null || tab == Tab.VIDEOS)
        toolbar.subtitle = if (filtering) "Showing: ${filter.label}" else null
        invalidateOptionsMenu()
        recentLocations = PlaybackStore.recents(this).mapTo(HashSet()) { it.location }
        val all = videos + audio

        val entries: List<Entry>
        val grid: Boolean
        when {
            folder != null -> {
                val shown = if (hiddenView) folder.items else visible(folder.items)
                val items = sorted(shown.filter { matches(it) && (hiddenView || passesFilter(it)) })
                entries = items.map { Entry.Media(it) }
                grid = items.any { it.isVideo }
            }
            hiddenView -> {
                val folders = MediaRepository.folders(all).filter { Hidden.isFolderHidden(this, it.path) }
                    .filter { query.isEmpty() || it.name.contains(query, true) || it.items.any(::matches) }
                val hiddenItems = all.filter { it.location in Hidden.items(this) && matches(it) }
                entries = folders + sorted(hiddenItems).map { Entry.Media(it) }
                grid = false
            }
            tab == Tab.VIDEOS -> {
                entries = sorted(visible(videos).filter { matches(it) && passesFilter(it) }).map { Entry.Media(it) }
                grid = true
            }
            tab == Tab.MUSIC -> { entries = sorted(visible(audio).filter(::matches)).map { Entry.Media(it) }; grid = false }
            tab == Tab.FOLDERS -> {
                entries = MediaRepository.folders(visible(all))
                    .filter { query.isEmpty() || it.name.contains(query, true) || it.items.any(::matches) }
                grid = false
            }
            tab == Tab.FAVORITES -> {
                val known = all.associateBy { it.location }
                entries = Favorites.all(this).map { f ->
                    Entry.Media(known[f.location] ?: MediaItem(f.location, null, f.title, f.isVideo))
                }.filter { matches(it.item) && !Hidden.isHidden(this, it.item.location, it.item.folderPath) }
                // Grid when there's any video; songs-only favourites read better as rows.
                grid = entries.any { (it as Entry.Media).item.isVideo }
            }
            else -> {
                val known = all.associateBy { it.location }
                entries = PlaybackStore.recents(this).map { r ->
                    Entry.Media(known[r.location] ?: MediaItem(r.location, null, r.title, r.isVideo))
                }.filter { matches(it.item) && !Hidden.isHidden(this, it.item.location, it.item.folderPath) }
                grid = true
            }
        }
        // Remote control: a full redraw drops focus, so put it back on the same card afterwards.
        val focusedPos = list.focusedChild?.let { list.getChildAdapterPosition(it) } ?: RecyclerView.NO_POSITION
        adapter.selection = if (actionMode != null) selected else null
        adapter.submit(entries, grid)
        updateSpanCount()
        if (focusedPos != RecyclerView.NO_POSITION) focusListItem(focusedPos)

        val needsPermission = !hasPermission() && tab != Tab.RECENT && tab != Tab.FAVORITES
        emptyView.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        grantButton.visibility = if (needsPermission) View.VISIBLE else View.GONE
        emptyText.text = when {
            needsPermission -> getString(R.string.permission_needed)
            query.isNotEmpty() -> "No results for \"$query\""
            hiddenView && folder == null -> "Nothing is hidden.\nLong-press a video, song or folder and choose \"Hide\"."
            filtering -> "No videos match \"${filter.label}\""
            tab == Tab.RECENT -> getString(R.string.empty_recent)
            tab == Tab.FAVORITES -> "No favourites yet.\nLong-press a video or song and choose \"Add to favourites\"."
            tab == Tab.MUSIC -> "No music found on this device"
            else -> "No videos found on this device"
        }
        emptyIcon.setImageResource(
            if (hiddenView) R.drawable.ic_visibility_off else when (tab) {
                Tab.MUSIC -> R.drawable.ic_music
                Tab.FOLDERS -> R.drawable.ic_folder
                Tab.RECENT -> R.drawable.ic_history
                Tab.FAVORITES -> R.drawable.ic_favorite_border
                else -> R.drawable.ic_movie
            }
        )
    }

    private fun updateSpanCount() {
        if (!::layoutManager.isInitialized) return
        val widthDp = resources.configuration.screenWidthDp
        // Narrow phones: drop "previous" from the mini player so the title keeps some room.
        if (::miniPlayer.isInitialized) findViewById<View>(R.id.mini_prev).visibility =
            if (widthDp < 400) View.GONE else View.VISIBLE
        layoutManager.spanCount = if (adapter.gridMode) (widthDp / 230).coerceIn(2, 8)
        else (widthDp / 420).coerceIn(1, 3)
    }

    // ---------- Actions ----------

    private fun onEntryClick(entry: Entry, position: Int) {
        if (actionMode != null) {
            if (entry is Entry.Media) toggleSelection(entry.item, position)
            return
        }
        when (entry) {
            is Entry.Folder -> {
                openFolder = entry
                render()
                list.scrollToPosition(0)
            }
            is Entry.Media -> {
                // Build a playlist of the same kind of media around the tapped item (next/previous work).
                val media = adapter.entries.filterIsInstance<Entry.Media>().map { it.item }
                    .filter { tab == Tab.RECENT || tab == Tab.FAVORITES || it.isVideo == entry.item.isVideo }
                val index = media.indexOf(entry.item).coerceAtLeast(0)
                openingPlayerFromHidden = showingHidden
                PlayerActivity.start(this, media.map { it.location }, index)
            }
        }
    }

    private fun onEntryLongClick(entry: Entry) {
        if (entry is Entry.Folder) { onFolderLongClick(entry); return }
        val item = (entry as? Entry.Media)?.item ?: return
        if (actionMode != null) {
            toggleSelection(item, adapter.entries.indexOf(entry))
            return
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += "Play" to {
            openingPlayerFromHidden = showingHidden
            PlayerActivity.start(this, listOf(item.location), 0)
        }
        actions += "Select" to { startSelection(item) }
        if (PlaybackStore.progress(this, item.location) > 0f) actions += "Play from start" to {
            PlaybackStore.clearPosition(this, item.location)
            PlayerActivity.start(this, listOf(item.location), 0)
        }
        if (item.contentUri != null || File(item.location).exists()) {
            actions += "Share" to { share(item) }
            actions += "Rename" to { showRenameDialog(item) }
            actions += "Delete" to { confirmDelete(item) }
        }
        if (tab == Tab.RECENT) actions += "Remove from Recent" to {
            PlaybackStore.removeRecent(this, item.location)
            render()
        }
        val isFav = Favorites.contains(this, item.location)
        actions += (if (isFav) "Remove from favourites" else "Add to favourites") to {
            val nowFav = Favorites.toggle(this, item.location, item.title, item.isVideo)
            toast(if (nowFav) "Added to favourites" else "Removed from favourites")
            render()
        }
        when {
            item.location in Hidden.items(this) -> actions += "Unhide" to {
                Hidden.unhideItem(this, item.location); toast("Visible in the library again"); render()
            }
            !Hidden.isHidden(this, item) -> actions += "Hide" to { hide(listOf(item)) }
        }
        actions += "Details" to { showDetails(item) }

        MaterialAlertDialogBuilder(this)
            .setTitle(item.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, w -> actions[w].second() }
            .show()
    }

    private fun onFolderLongClick(folder: Entry.Folder) {
        if (actionMode != null) return
        val hidden = Hidden.isFolderHidden(this, folder.path)
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += "Open" to { onEntryClick(folder, -1) }
        actions += (if (hidden) "Unhide folder" else "Hide folder") to {
            if (hidden) {
                Hidden.unhideFolder(this, folder.path); toast("Folder visible in the library again")
            } else {
                Hidden.hideFolder(this, folder.path); toastHidden("Folder hidden")
            }
            render()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(folder.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, w -> actions[w].second() }
            .show()
    }

    private fun hide(items: List<MediaItem>) {
        Hidden.hideItems(this, items.map { it.location })
        toastHidden(if (items.size == 1) "Hidden" else "${items.size} items hidden")
        render()
    }

    private fun toastHidden(what: String) =
        toast("$what. Find it under ⋮ → Hidden items" + if (Hidden.hasPin(this)) "" else " (set a PIN in Settings)")

    // ---------- Selection mode ----------

    private fun startSelection(first: MediaItem) {
        selected.clear()
        selected += first.location
        actionMode = startSupportActionMode(selectionCallback)
        // The selection bar covers the toolbar; keep the remote from moving focus onto hidden buttons.
        // Block the tabs too: on TV, focusing a tab switches to it, which would end the selection.
        toolbar.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        tabs.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        tabs.isFocusable = false   // the strip itself is a focusable scroll view
        updateSelectionTitle()
        render()
        focusListItem(adapter.entries.indexOfFirst { it is Entry.Media && it.item.location == first.location })
    }

    private fun focusListItem(position: Int) {
        if (position < 0) return
        list.post { layoutManager.findViewByPosition(position)?.requestFocus() }
    }

    private fun toggleSelection(item: MediaItem, position: Int) {
        if (!selected.remove(item.location)) selected += item.location
        if (selected.isEmpty()) { actionMode?.finish(); return }
        updateSelectionTitle()
        if (position >= 0) adapter.notifyItemChanged(position) else adapter.notifyDataSetChanged()
    }

    private fun updateSelectionTitle() {
        actionMode?.title = "${selected.size} selected"
        actionMode?.invalidate()
    }

    private fun selectedItems(): List<MediaItem> =
        adapter.entries.filterIsInstance<Entry.Media>().map { it.item }.filter { it.location in selected }

    private val selectionCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            mode.menuInflater.inflate(R.menu.selection_menu, menu)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            val items = selectedItems()
            val allFav = items.isNotEmpty() && items.all { Favorites.contains(this@MainActivity, it.location) }
            menu.findItem(R.id.sel_favorite).apply {
                setIcon(if (allFav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
                title = if (allFav) "Remove from favourites" else "Add to favourites"
            }
            menu.findItem(R.id.sel_hide).title = if (showingHidden) "Unhide" else "Hide"
            menu.findItem(R.id.sel_share).isVisible = items.any { it.contentUri != null }
            menu.findItem(R.id.sel_delete).isVisible = items.any { it.contentUri != null || File(it.location).exists() }
            return true
        }

        override fun onActionItemClicked(mode: ActionMode, menuItem: MenuItem): Boolean {
            val items = selectedItems()
            when (menuItem.itemId) {
                R.id.sel_all -> {
                    val all = adapter.entries.filterIsInstance<Entry.Media>().map { it.item.location }
                    if (selected.size == all.size) selected.clear() else selected.addAll(all)
                    if (selected.isEmpty()) mode.finish() else { updateSelectionTitle(); render() }
                    return true
                }
                R.id.sel_favorite -> {
                    val allFav = items.all { Favorites.contains(this@MainActivity, it.location) }
                    items.forEach {
                        if (Favorites.contains(this@MainActivity, it.location) == allFav)
                            Favorites.toggle(this@MainActivity, it.location, it.title, it.isVideo)
                    }
                    toast(if (allFav) "Removed from favourites" else "Added ${items.size} to favourites")
                }
                R.id.sel_share -> shareAll(items)
                R.id.sel_hide -> if (showingHidden) {
                    val own = items.filter { it.location in Hidden.items(this@MainActivity) }
                    own.forEach { Hidden.unhideItem(this@MainActivity, it.location) }
                    val inFolder = items.size - own.size
                    toast(if (inFolder > 0) "${own.size} unhidden. $inFolder are in a hidden folder: unhide the folder instead"
                    else "${own.size} visible in the library again")
                } else hide(items)
                R.id.sel_delete -> { confirmDeleteAll(items); mode.finish(); return true }
                else -> return false
            }
            mode.finish()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            toolbar.descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
            tabs.descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
            tabs.isFocusable = true
            selected.clear()
            render()
        }
    }

    private fun shareAll(items: List<MediaItem>) {
        val uris = ArrayList(items.mapNotNull { it.contentUri })
        if (uris.isEmpty()) { toast("These files can't be shared"); return }
        if (uris.size == 1) { share(items.first { it.contentUri != null }); return }
        val type = when {
            items.all { it.isVideo } -> "video/*"
            items.none { it.isVideo } -> "audio/*"
            else -> "*/*"
        }
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).setType(type)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share ${uris.size} files"))
    }

    private fun confirmDeleteAll(items: List<MediaItem>) {
        val deletable = items.filter { it.contentUri != null || File(it.location).exists() }
        if (deletable.isEmpty()) return
        if (deletable.size == 1) { confirmDelete(deletable[0]); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // One system dialog for all of them; it deletes the files itself.
            val uris = deletable.mapNotNull { it.contentUri }
            pendingEdit = { afterDelete(deletable.filter { it.contentUri != null }) }
            writeRequest.launch(IntentSenderRequest.Builder(
                MediaStore.createDeleteRequest(contentResolver, uris).intentSender).build())
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete ${deletable.size} files?")
            .setMessage("They will be permanently deleted from this device.")
            .setPositiveButton("Delete") { _, _ ->
                val done = deletable.filter { item ->
                    try {
                        (item.contentUri?.let { contentResolver.delete(it, null, null) > 0 } ?: false) ||
                            File(item.location).delete()
                    } catch (_: SecurityException) { false }
                }
                if (done.size < deletable.size) toast("Couldn't delete ${deletable.size - done.size} files")
                afterDelete(done)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDetails(item: MediaItem) {
        val details = buildString {
            if (item.durationMs > 0) appendLine("Length: ${formatTime(item.durationMs)}")
            if (item.width > 0) appendLine("Resolution: ${item.width} × ${item.height}")
            if (item.size > 0) appendLine("Size: ${formatSize(item.size)}")
            if (item.artist.isNotBlank()) appendLine("Artist: ${item.artist}")
            if (item.album.isNotBlank()) appendLine("Album: ${item.album}")
            appendLine("Location: ${item.location}")
        }
        MaterialAlertDialogBuilder(this).setTitle(item.title).setMessage(details)
            .setPositiveButton("OK", null).show()
    }

    // ---------- Share / rename / delete ----------

    private fun share(item: MediaItem) {
        val uri = item.contentUri ?: run { toast("This file can't be shared"); return }
        val send = Intent(Intent.ACTION_SEND)
            .setType(if (item.isVideo) "video/*" else "audio/*")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share ${item.title}"))
    }

    /**
     * Runs [action], first asking Android for write access to [uri] when required
     * (Android 11+ always asks; Android 10 asks only if the action is refused).
     */
    private fun withWriteAccess(uri: Uri?, forDelete: Boolean, action: () -> Unit) {
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sender = if (forDelete) MediaStore.createDeleteRequest(contentResolver, listOf(uri))
            else MediaStore.createWriteRequest(contentResolver, listOf(uri))
            pendingEdit = action
            writeRequest.launch(IntentSenderRequest.Builder(sender.intentSender).build())
            return
        }
        try {
            action()
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && e is RecoverableSecurityException) {
                pendingEdit = action
                writeRequest.launch(IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build())
            } else toast("Permission denied")
        }
    }

    private fun confirmDelete(item: MediaItem) {
        val doDelete = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // The system delete dialog already removed the file.
                afterDelete(listOf(item))
            } else {
                val ok = item.contentUri?.let { contentResolver.delete(it, null, null) > 0 } ?: false
                if (ok || File(item.location).delete()) afterDelete(listOf(item)) else toast("Couldn't delete the file")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && item.contentUri != null) {
            withWriteAccess(item.contentUri, forDelete = true, doDelete)   // system shows its own confirmation
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle("Delete file?")
                .setMessage("\"${item.title}\" will be permanently deleted from this device.")
                .setPositiveButton("Delete") { _, _ -> withWriteAccess(item.contentUri, forDelete = true, doDelete) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun afterDelete(items: List<MediaItem>) {
        if (items.isEmpty()) return
        items.forEach { item ->
            PlaybackStore.clearPosition(this, item.location)
            PlaybackStore.removeRecent(this, item.location)
            MediaSettings.clear(this, item.location)
            Favorites.remove(this, item.location)
            Hidden.unhideItem(this, item.location)
        }
        toast(if (items.size == 1) "Deleted" else "Deleted ${items.size} files")
        loadLibrary()
    }

    private fun showRenameDialog(item: MediaItem) {
        val currentName = File(item.location).name.takeIf { !item.location.contains("://") } ?: item.title
        val ext = currentName.substringAfterLast('.', "")
        val base = if (ext.isNotEmpty()) currentName.removeSuffix(".$ext") else currentName
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = TextInputEditText(this).apply { setText(base); isSingleLine = true; selectAll() }
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(TextInputLayout(this@MainActivity).apply {
                suffixText = if (ext.isNotEmpty()) ".$ext" else null
                addView(input)
            })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename")
            .setView(container)
            .setPositiveButton("Rename") { _, _ ->
                val newBase = input.text?.toString()?.trim().orEmpty()
                if (newBase.isEmpty() || newBase.contains('/')) { toast("Invalid name"); return@setPositiveButton }
                val newName = if (ext.isNotEmpty()) "$newBase.$ext" else newBase
                if (newName != currentName) rename(item, newName)
            }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }

    private fun rename(item: MediaItem, newName: String) {
        val oldFile = File(item.location)
        val newFile = File(oldFile.parentFile, newName)
        if (newFile.exists()) { toast("A file with that name already exists"); return }
        withWriteAccess(item.contentUri, forDelete = false) {
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && item.contentUri != null) {
                contentResolver.update(
                    item.contentUri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, newName) }, null, null
                ) > 0
            } else {
                oldFile.renameTo(newFile).also {
                    if (it) MediaScannerConnection.scanFile(this, arrayOf(oldFile.path, newFile.path), null, null)
                }
            }
            if (ok) {
                // Keep resume position and per-video settings under the new name.
                val pos = PlaybackStore.position(this, item.location)
                if (pos > 0) PlaybackStore.savePosition(this, newFile.path, pos, item.durationMs)
                PlaybackStore.clearPosition(this, item.location)
                PlaybackStore.removeRecent(this, item.location)
                MediaSettings.move(this, item.location, newFile.path)
                Favorites.move(this, item.location, newFile.path, newFile.name)
                Hidden.move(this, item.location, newFile.path)
                toast("Renamed")
                handler.postDelayed({ loadLibrary() }, 300)
            } else toast("Couldn't rename the file")
        }
    }

    // ---------- Mini player ----------

    private fun setupMiniPlayer() {
        miniPlayer = findViewById(R.id.mini_player)
        miniProgress = findViewById(R.id.mini_progress)
        miniPlay = findViewById(R.id.mini_play)
        miniArt = findViewById(R.id.mini_art)
        miniTitle = findViewById(R.id.mini_title)
        miniSubtitle = findViewById(R.id.mini_subtitle)
        findViewById<View>(R.id.mini_body).setOnClickListener {
            // No playlist extras: the player just re-attaches to what's playing.
            startActivity(Intent(this, PlayerActivity::class.java))
        }
        miniPlay.setOnClickListener { playback?.togglePlay() }
        findViewById<View>(R.id.mini_prev).setOnClickListener { playback?.previous() }
        findViewById<View>(R.id.mini_next).setOnClickListener { playback?.next(userInitiated = true) }
        findViewById<View>(R.id.mini_close).setOnClickListener { playback?.stopPlayback() }
    }

    private fun updateMiniPlayer() {
        val s = playback
        if (s == null || s.released || s.currentKey.isEmpty() || !AppSettings.showMiniPlayer(this)) {
            miniPlayer.visibility = View.GONE
            return
        }
        miniPlayer.visibility = View.VISIBLE
        miniTitle.text = s.title
        miniSubtitle.text = s.artist.ifBlank { if (s.hasVideo) "Video" else "Music" }
        miniPlay.setImageResource(if (s.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        val art = s.art
        if (art != null) miniArt.setImageBitmap(art) else miniArt.setImageDrawable(null)
        findViewById<ImageView>(R.id.mini_placeholder)
            .setImageResource(if (s.hasVideo) R.drawable.ic_movie else R.drawable.ic_music)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Back/up: leave an open folder first, then the hidden view. */
    private fun closeFolder() {
        if (openFolder != null) openFolder = null else showingHidden = false
        render()
    }

    private fun openFilePicker() {
        try {
            openDocument.launch(arrayOf("*/*"))
        } catch (_: android.content.ActivityNotFoundException) {
            // Many Android TV devices ship without a system file picker.
            toast("No file picker on this device – use the Folders tab instead")
        }
    }

    private fun showSortDialog() {
        val labels = Sort.entries.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Sort by")
            .setSingleChoiceItems(labels, sort.ordinal) { d, which ->
                sort = Sort.entries[which]
                saveSort(); render(); d.dismiss()
            }
            .setPositiveButton(if (sortDescending) "Descending ✓" else "Descending") { _, _ ->
                sortDescending = true; saveSort(); render()
            }
            .setNegativeButton(if (!sortDescending) "Ascending ✓" else "Ascending") { _, _ ->
                sortDescending = false; saveSort(); render()
            }
            .show()
    }

    private fun showFilterDialog() {
        val labels = Filter.entries.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Show")
            .setSingleChoiceItems(labels, filter.ordinal) { d, which ->
                filter = Filter.entries[which]
                getSharedPreferences("ui", MODE_PRIVATE).edit().putInt("filter", filter.ordinal).apply()
                render()
                list.scrollToPosition(0)
                d.dismiss()
            }
            .show()
    }

    private fun saveSort() {
        getSharedPreferences("ui", MODE_PRIVATE).edit()
            .putInt("sort", sort.ordinal).putBoolean("sortDesc", sortDescending).apply()
    }

    private fun showUrlDialog() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = TextInputEditText(this).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_CLASS_TEXT
            hint = "https://, rtsp://, rtmp://, smb://, udp://…"
            isSingleLine = true
        }
        val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
        if (clip != null && Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://\\S+$").matches(clip)) input.setText(clip)

        val layout = TextInputLayout(this).apply { addView(input) }
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(layout)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.open_url)
            .setView(container)
            .setPositiveButton("Play") { _, _ ->
                val url = input.text?.toString()?.trim().orEmpty()
                if (url.isNotEmpty()) PlayerActivity.start(this, listOf(url), 0)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
