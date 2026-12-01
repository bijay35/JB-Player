package com.omniplay.player

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.MediaPlayer
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** Full-screen UI for [PlaybackService], which owns the actual player. */
class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_PLAYLIST = "playlist"
        private const val EXTRA_INDEX = "index"
        private const val ACTION_PIP_TOGGLE = "com.omniplay.player.PIP_TOGGLE"
        private const val ACTION_PIP_NEXT = "com.omniplay.player.PIP_NEXT"
        private const val ACTION_PIP_PREV = "com.omniplay.player.PIP_PREV"
        private const val SEEK_STEP = 10_000L
        private const val HIDE_DELAY = 3500L

        fun start(context: Context, playlist: List<String>, index: Int) {
            context.startActivity(
                Intent(context, PlayerActivity::class.java)
                    .putStringArrayListExtra(EXTRA_PLAYLIST, ArrayList(playlist))
                    .putExtra(EXTRA_INDEX, index)
            )
        }
    }

    private enum class GestureMode { NONE, VOLUME, BRIGHTNESS, SEEK }

    private val scaleModes = listOf(
        MediaPlayer.ScaleType.SURFACE_BEST_FIT to "Fit",
        MediaPlayer.ScaleType.SURFACE_FIT_SCREEN to "Crop",
        MediaPlayer.ScaleType.SURFACE_FILL to "Stretch",
        MediaPlayer.ScaleType.SURFACE_16_9 to "16:9",
        MediaPlayer.ScaleType.SURFACE_4_3 to "4:3",
        MediaPlayer.ScaleType.SURFACE_ORIGINAL to "100%",
    )
    private val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)

    private var svc: PlaybackService? = null
    private val player: MediaPlayer get() = svc!!.player
    private var bound = false
    private var pendingIntent: Intent? = null
    /** Playlist waiting for the video surface to be attached before it starts. */
    private var queuedRequest: Pair<List<String>, Int>? = null
    private var isStarted = false
    private var viewsAttached = false

    private lateinit var audioManager: AudioManager
    private val handler = Handler(Looper.getMainLooper())

    // Views
    private lateinit var root: View
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var controls: View
    private lateinit var titleView: TextView
    private lateinit var playButton: ImageButton
    private lateinit var prevButton: ImageButton
    private lateinit var nextButton: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var timeCurrent: TextView
    private lateinit var timeTotal: TextView
    private lateinit var speedButton: TextView
    private lateinit var aspectLabel: TextView
    private lateinit var repeatButton: ImageButton
    private lateinit var unlockButton: ImageButton
    private lateinit var buffering: ProgressBar
    private lateinit var gestureInfo: View
    private lateinit var gestureIcon: ImageView
    private lateinit var gestureText: TextView
    private lateinit var gestureBar: ProgressBar
    private lateinit var audioView: View
    private lateinit var audioArt: ImageView
    private lateinit var audioTitle: TextView
    private lateinit var audioArtist: TextView

    // UI state
    private var userSeeking = false
    private var locked = false
    private var controlsVisible = true
    private var scaleIndex = 0
    private var backgroundVideo = false
    private var shownKey = ""
    /** Android TV: remote-control navigation, no touch-only buttons. */
    private var tv = false
    // ExoPlayer output (see PlaybackService.chooseEngine)
    private lateinit var exoFrame: AspectRatioFrameLayout
    private lateinit var exoSurface: android.view.SurfaceView
    private lateinit var exoSubtitles: SubtitleView
    private val exoListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) = applyScale()
        override fun onCues(cueGroup: CueGroup) = exoSubtitles.setCues(cueGroup.cues)
    }

    // Gesture state
    private var gestureMode = GestureMode.NONE
    private var volumeAcc = 0f
    private var seekStartTime = 0L
    private var seekTarget = -1L
    private var fastForwarding = false

    private val hasVideo get() = svc?.hasVideo ?: true

    private val hideControlsRunnable = Runnable { hideControls() }
    private val hideGestureInfoRunnable = Runnable { gestureInfo.visibility = View.GONE }
    private val hideUnlockRunnable = Runnable { unlockButton.visibility = View.GONE }

    private val subtitlePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadExternalSubtitle(uri)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as PlaybackService.LocalBinder).service
            svc = s
            s.eventListener = ::onPlayerEvent
            s.nowPlayingListener = ::refreshNowPlaying
            s.finishedListener = { finish() }
            s.exo?.let {
                it.setVideoSurfaceView(exoSurface)
                it.addListener(exoListener)
            }
            applyExoSubtitleStyle()

            queuedRequest = pendingIntent?.let(::playlistFrom)
            pendingIntent = null
            if (queuedRequest == null && s.currentKey.isEmpty()) { toast("Nothing to play"); finish(); return }
            // No request = reopened from the notification: just show what's playing.
            // Otherwise playback starts in attachIfReady(), once the video surface exists.
            attachIfReady()
            refreshNowPlaying()
            refreshPlayState()
            speedButton.text = formatSpeed(s.rate)
            updateRepeatUi()
            controls.visibility = View.VISIBLE
            showControls(autoHide = s.isPlaying)
            if (tv) playButton.requestFocus()
        }

        override fun onServiceDisconnected(name: ComponentName?) { svc = null }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        Accent.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()

        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_MUSIC
        tv = isTv()
        bindViews()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) playButton.isFocusedByDefault = true
        adaptToScreen()
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Remote: first Back hides the controls, second Back leaves the player.
                if (tv && controlsVisible && svc?.hasVideo == true) hideControls() else finish()
            }
        })
        controls.visibility = View.INVISIBLE      // until the service is connected

        val prefs = getSharedPreferences("player", MODE_PRIVATE)
        scaleIndex = prefs.getInt("scale", 0).coerceIn(0, scaleModes.size - 1)
        backgroundVideo = prefs.getBoolean("bg_video", false)
        updateAspectLabel()

        ContextCompat.registerReceiver(
            this, pipReceiver,
            IntentFilter().apply { addAction(ACTION_PIP_TOGGLE); addAction(ACTION_PIP_NEXT); addAction(ACTION_PIP_PREV) },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        pendingIntent = intent
        val serviceIntent = Intent(this, PlaybackService::class.java)
        startService(serviceIntent)   // started (not just bound) so it can outlive this screen
        bound = bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val request = playlistFrom(intent) ?: return   // e.g. tapped the notification: keep playing
        val s = svc
        when {
            s == null -> pendingIntent = intent
            viewsAttached -> s.setPlaylist(request.first, request.second)
            else -> queuedRequest = request              // started by attachIfReady()
        }
    }

    override fun onStart() {
        super.onStart()
        isStarted = true
        backgroundVideo = AppSettings.backgroundVideo(this)
        attachIfReady()
    }

    override fun onStop() {
        super.onStop()
        isStarted = false
        val s = svc ?: return
        s.savePosition()
        val keepPlaying = s.isPlaying && (!s.hasVideo || backgroundVideo)
        if (!keepPlaying) s.pause()
        else if (s.hasVideo && !s.usingExo) {
            // Video continuing as audio only: stop decoding pictures nobody can see.
            s.player.setVideoTrackEnabled(false)
            s.videoDisabledForBackground = true
        }
        if (viewsAttached) {
            s.player.detachViews()
            viewsAttached = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(pipReceiver) } catch (_: Exception) { }
        svc?.let { s ->
            s.eventListener = null
            s.nowPlayingListener = null
            s.finishedListener = null
            s.exo?.let {
                it.removeListener(exoListener)
                it.clearVideoSurfaceView(exoSurface)
            }
            if (!s.isPlaying) s.stopPlayback()
        }
        if (bound) { unbindService(connection); bound = false }
        svc = null
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Home button while a video plays → keep watching in a floating window.
        val s = svc ?: return
        if (s.isPlaying && s.hasVideo) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPip, newConfig)
        if (isInPip) {
            handler.removeCallbacks(hideControlsRunnable)
            controls.visibility = View.GONE
            gestureInfo.visibility = View.GONE
            controlsVisible = false
        } else {
            showControls()
        }
    }

    // ------------------------------------------------------------------ ExoPlayer helpers

    /** Zoom modes for the ExoPlayer surface, mirroring libVLC's. */
    private fun applyExoScale() {
        val s = svc ?: return
        val exo = s.exo ?: return
        if (!s.usingExo) return
        val vs = exo.videoSize
        val natural = if (vs.width > 0 && vs.height > 0) vs.width * vs.pixelWidthHeightRatio / vs.height else 0f
        val (mode, aspect) = when (scaleIndex) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM to natural      // Crop
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL to natural      // Stretch
            3 -> AspectRatioFrameLayout.RESIZE_MODE_FIT to 16f / 9f
            4 -> AspectRatioFrameLayout.RESIZE_MODE_FIT to 4f / 3f
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT to natural    // Fit / 100%
        }
        exoFrame.resizeMode = mode
        exoFrame.setAspectRatio(aspect)
    }

    private fun applyExoSubtitleStyle() {
        val st = SubtitleStyle.load(this)
        val fg = 0xFF000000.toInt() or SubtitleStyle.COLORS[st.color]
        exoSubtitles.setStyle(
            CaptionStyleCompat(
                fg,
                if (st.background) 0xA0000000.toInt() else 0,
                0,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                0xFF000000.toInt(),
                if (st.bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            )
        )
        exoSubtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * SubtitleStyle.TEXT_SCALE[st.size] / 100f)
        exoSubtitles.setBottomPaddingFraction(if (st.raised) 0.16f else SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION)
    }

    /** Audio / subtitle track picker for ExoPlayer items. */
    private fun showExoTrackDialog(type: Int) {
        val s = svc ?: return
        val exo = s.exo ?: return
        val groups = exo.currentTracks.groups.filter { it.type == type && it.isSupported }
        val labels = groups.mapIndexed { i, g ->
            val f = g.getTrackFormat(0)
            listOfNotNull(
                f.label ?: f.language?.let { java.util.Locale(it).displayLanguage }?.takeIf { it.isNotBlank() } ?: "Track ${i + 1}",
                if (type == C.TRACK_TYPE_AUDIO && f.channelCount > 0) "${f.channelCount}ch" else null,
            ).joinToString(" · ")
        }.toMutableList()
        val textOff = type == C.TRACK_TYPE_TEXT && exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        var checked = if (textOff) -1 else groups.indexOfFirst { it.isSelected }
        if (type == C.TRACK_TYPE_TEXT) {
            labels.add(0, "Off")
            checked = if (checked < 0) 0 else checked + 1
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (type == C.TRACK_TYPE_AUDIO) "Audio track" else "Subtitles")
        if (type == C.TRACK_TYPE_TEXT) {
            builder.setPositiveButton("Load file…") { _, _ -> subtitlePicker.launch(arrayOf("*/*")) }
                .setNegativeButton("Style…") { _, _ -> showSubtitleStyleDialog() }
        }
        if (labels.isEmpty()) {
            builder.setMessage(if (type == C.TRACK_TYPE_AUDIO) "No audio tracks" else "No subtitles in this video.").show()
            return
        }
        builder.setSingleChoiceItems(labels.toTypedArray(), checked) { d, w ->
            val params = exo.trackSelectionParameters.buildUpon()
            val gi = if (type == C.TRACK_TYPE_TEXT) w - 1 else w
            if (gi < 0) params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            else params.setTrackTypeDisabled(type, false)
                .setOverrideForType(TrackSelectionOverride(groups[gi].mediaTrackGroup, 0))
            exo.trackSelectionParameters = params.build()
            d.dismiss()
        }.show()
    }

    private fun showExoMediaInfo() {
        val s = svc ?: return
        val exo = s.exo ?: return
        val info = StringBuilder().appendLine(s.title).appendLine()
        exo.videoFormat?.let { f ->
            info.appendLine("Video: ${f.codecs ?: f.sampleMimeType ?: "?"}  ${f.width}×${f.height}")
            if (f.frameRate > 0) info.appendLine(String.format(Locale.US, "   %.2f fps", f.frameRate))
            f.colorInfo?.let { c ->
                val hdr = when (c.colorTransfer) {
                    C.COLOR_TRANSFER_ST2084 -> "HDR10 (PQ)"
                    C.COLOR_TRANSFER_HLG -> "HLG"
                    else -> null
                }
                if (hdr != null) info.appendLine("   $hdr")
            }
            if (f.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION) info.appendLine("   Dolby Vision")
        }
        exo.audioFormat?.let { f ->
            info.appendLine("Audio: ${f.codecs ?: f.sampleMimeType ?: "?"}  ${f.channelCount}ch  ${f.sampleRate} Hz")
        }
        info.appendLine().appendLine("Length: ${formatTime(s.length)}")
        info.appendLine("Engine: Android (ExoPlayer) – hardware decoding")
        info.appendLine().append("Source: ${s.currentKey}")
        MaterialAlertDialogBuilder(this).setTitle("Media info").setMessage(info.toString())
            .setPositiveButton("OK", null).show()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        adaptToScreen()
    }

    /** Hide buttons that don't fit (narrow phones) or don't apply (TV has no touch or rotation). */
    private fun adaptToScreen() {
        val narrow = resources.configuration.screenWidthDp < 420
        findViewById<View>(R.id.btn_audio).visibility = if (narrow) View.GONE else View.VISIBLE
        findViewById<View>(R.id.aspect_label).visibility = if (narrow) View.GONE else View.VISIBLE
        if (tv) {
            findViewById<View>(R.id.btn_lock).visibility = View.GONE
            findViewById<View>(R.id.btn_rotate).visibility = View.GONE
        }
    }

    private fun attachIfReady() {
        val s = svc ?: return
        if (!isStarted || viewsAttached) return
        s.player.attachViews(videoLayout, null, true, false)
        viewsAttached = true
        if (s.videoDisabledForBackground) {
            s.player.setVideoTrackEnabled(true)
            s.videoDisabledForBackground = false
        }
        applyScale()
        queuedRequest?.let { (list, start) ->
            queuedRequest = null
            s.setPlaylist(list, start)
        }
        refreshPlayState()
    }

    // ------------------------------------------------------------------ views

    private fun bindViews() {
        root = findViewById(R.id.player_root)
        videoLayout = findViewById(R.id.video_layout)
        controls = findViewById(R.id.controls)
        titleView = findViewById(R.id.title)
        playButton = findViewById(R.id.btn_play)
        prevButton = findViewById(R.id.btn_prev)
        nextButton = findViewById(R.id.btn_next)
        seekBar = findViewById(R.id.seek_bar)
        timeCurrent = findViewById(R.id.time_current)
        timeTotal = findViewById(R.id.time_total)
        speedButton = findViewById(R.id.btn_speed)
        aspectLabel = findViewById(R.id.aspect_label)
        repeatButton = findViewById(R.id.btn_repeat)
        unlockButton = findViewById(R.id.btn_unlock)
        buffering = findViewById(R.id.buffering)
        gestureInfo = findViewById(R.id.gesture_info)
        gestureIcon = findViewById(R.id.gesture_icon)
        gestureText = findViewById(R.id.gesture_text)
        gestureBar = findViewById(R.id.gesture_bar)
        audioView = findViewById(R.id.audio_view)
        audioArt = findViewById(R.id.audio_art)
        audioTitle = findViewById(R.id.audio_title)
        audioArtist = findViewById(R.id.audio_artist)
        exoFrame = findViewById(R.id.exo_frame)
        exoSurface = findViewById(R.id.exo_surface)
        exoSubtitles = findViewById(R.id.exo_subtitles)
        // Keep ExoPlayer's picture above libVLC's (idle) video surface.
        exoSurface.setZOrderMediaOverlay(true)

        // The player is full-screen with system bars hidden, so the controls go right to the screen edges.
        // Only a camera notch/cutout is avoided (the bars, when swiped in, briefly overlay the controls).
        ViewCompat.setOnApplyWindowInsetsListener(controls) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            // TVs may crop the picture edges (overscan): keep controls inside the safe area.
            val extraH = if (tv) dp(40) else 0
            val extraV = if (tv) dp(20) else 0
            v.setPadding(i.left + extraH, i.top + extraV, i.right + extraH, i.bottom + extraV)
            insets
        }

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        playButton.setOnClickListener { togglePlay(); scheduleHide() }
        findViewById<View>(R.id.btn_rewind).setOnClickListener { seekBy(-SEEK_STEP); scheduleHide() }
        findViewById<View>(R.id.btn_forward).setOnClickListener { seekBy(SEEK_STEP); scheduleHide() }
        prevButton.setOnClickListener { svc?.previous() }
        nextButton.setOnClickListener { svc?.next(userInitiated = true) }
        speedButton.setOnClickListener { showSpeedDialog() }
        findViewById<View>(R.id.btn_audio).setOnClickListener { showAudioTrackDialog() }
        findViewById<View>(R.id.btn_subtitles).setOnClickListener { showSubtitleDialog() }
        findViewById<View>(R.id.btn_pip).setOnClickListener { enterPip() }
        findViewById<View>(R.id.btn_more).setOnClickListener { showMoreMenu(it) }
        findViewById<View>(R.id.btn_aspect).setOnClickListener { cycleScale() }
        findViewById<View>(R.id.btn_rotate).setOnClickListener { cycleRotation() }
        findViewById<View>(R.id.btn_lock).setOnClickListener { setLocked(true) }
        unlockButton.setOnClickListener { setLocked(false) }
        repeatButton.setOnClickListener { cycleRepeat() }

        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O
        ) findViewById<View>(R.id.btn_pip).visibility = View.GONE

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && svc != null) {
                    val t = svc!!.length * progress / 1000
                    timeCurrent.text = formatTime(t)
                    svc!!.time = t     // live scrubbing
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {
                userSeeking = true
                handler.removeCallbacks(hideControlsRunnable)
            }
            override fun onStopTrackingTouch(sb: SeekBar) {
                userSeeking = false
                svc?.let { if (it.length > 0) it.time = it.length * sb.progress / 1000 }
                scheduleHide()
            }
        })

        setupGestures()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val edge = 48 * resources.displayMetrics.density

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) {
                    unlockButton.visibility = View.VISIBLE
                    handler.removeCallbacks(hideUnlockRunnable)
                    handler.postDelayed(hideUnlockRunnable, 2500)
                } else if (controlsVisible) hideControls() else showControls()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val sv = svc ?: return
                if (locked || !sv.isPlaying || gestureMode != GestureMode.NONE) return
                // Hold to play fast; normal speed returns when the finger lifts.
                val fast = (sv.rate * 2).coerceIn(2f, 4f)
                sv.applyRate(fast)
                fastForwarding = true
                root.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                showInfo(R.drawable.ic_forward, "${formatSpeed(fast)}  ▶▶")
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) return true
                val w = root.width
                when {
                    e.x < w / 3f -> { seekBy(-SEEK_STEP); flashInfo(R.drawable.ic_rewind, "-10s") }
                    e.x > w * 2 / 3f -> { seekBy(SEEK_STEP); flashInfo(R.drawable.ic_forward, "+10s") }
                    else -> togglePlay()
                }
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (locked || e1 == null) return false
                if (e1.y < edge || e1.y > root.height - edge) return false   // leave system gestures alone
                if (gestureMode == GestureMode.NONE) {
                    val totalX = abs(e2.x - e1.x)
                    val totalY = abs(e2.y - e1.y)
                    if (totalX < 20 && totalY < 20) return false
                    gestureMode = when {
                        totalX > totalY && svc!!.isSeekable -> {
                            seekStartTime = svc!!.time; GestureMode.SEEK
                        }
                        totalY > totalX && e1.x < root.width / 2f -> GestureMode.BRIGHTNESS
                        totalY > totalX -> GestureMode.VOLUME
                        else -> GestureMode.NONE
                    }
                }
                when (gestureMode) {
                    GestureMode.VOLUME -> changeVolume(dy / root.height)
                    GestureMode.BRIGHTNESS -> changeBrightness(dy / root.height)
                    GestureMode.SEEK -> previewSeek((e2.x - e1.x) / root.width)
                    GestureMode.NONE -> {}
                }
                return true
            }
        })
        detector.setIsLongpressEnabled(true)

        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var total = 1f
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { total = 1f; return !locked }
            override fun onScale(d: ScaleGestureDetector): Boolean { total *= d.scaleFactor; return true }
            override fun onScaleEnd(d: ScaleGestureDetector) {
                // Pinch out → fill/crop the screen, pinch in → fit.
                scaleIndex = if (total > 1.1f) 1 else if (total < 0.9f) 0 else return
                applyScale(); saveScale()
                flashInfo(R.drawable.ic_aspect, scaleModes[scaleIndex].second)
            }
        })

        root.setOnTouchListener { _, ev ->
            if (svc == null) return@setOnTouchListener true
            scaleDetector.onTouchEvent(ev)
            if (!scaleDetector.isInProgress) detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (fastForwarding) {
                    fastForwarding = false
                    svc?.let { it.applyRate(it.rate) }
                    handler.postDelayed(hideGestureInfoRunnable, 300)
                }
                if (gestureMode == GestureMode.SEEK && seekTarget >= 0) {
                    svc!!.time = seekTarget
                    updateProgress(seekTarget, svc!!.length)
                }
                if (gestureMode != GestureMode.NONE) {
                    handler.removeCallbacks(hideGestureInfoRunnable)
                    handler.postDelayed(hideGestureInfoRunnable, 600)
                }
                gestureMode = GestureMode.NONE
                seekTarget = -1
                volumeAcc = 0f
            }
            true
        }
    }

    // ------------------------------------------------------------------ playlist

    /** Playlist + start index requested by an intent, or null if it doesn't ask to play anything. */
    private fun playlistFrom(intent: Intent): Pair<List<String>, Int>? {
        val list = intent.getStringArrayListExtra(EXTRA_PLAYLIST)
        if (!list.isNullOrEmpty()) {
            return list to intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, list.size - 1)
        }
        val location: String? = when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.toString()
                    ?: intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.let { text ->
                        Regex("[a-zA-Z][a-zA-Z0-9+.-]*://\\S+").find(text)?.value
                    }
            }
            else -> intent.data?.toString()
        }
        return location?.let { listOf(it) to 0 }
    }

    /** Called by the service whenever the current item or its tags/artwork change. */
    private fun refreshNowPlaying() {
        val s = svc ?: return
        if (s.currentKey != shownKey) {
            shownKey = s.currentKey
            // ExoPlayer draws on its own surface above libVLC's; show it only while it's in use.
            exoFrame.visibility = if (s.usingExo) View.VISIBLE else View.GONE
            exoSubtitles.visibility = if (s.usingExo) View.VISIBLE else View.GONE
            exoSubtitles.setCues(emptyList())
            scaleIndex = MediaSettings.scale(this, s.currentKey)?.coerceIn(0, scaleModes.size - 1)
                ?: getSharedPreferences("player", MODE_PRIVATE).getInt("scale", 0).coerceIn(0, scaleModes.size - 1)
            if (viewsAttached) applyScale() else updateAspectLabel()
            timeCurrent.text = formatTime(0)
            timeTotal.text = formatTime(0)
            seekBar.progress = 0
            audioArt.setImageDrawable(null)
        }
        titleView.text = s.title
        speedButton.text = formatSpeed(s.rate)
        audioTitle.text = s.title
        audioArtist.text = s.artist
        s.art?.let { audioArt.setImageBitmap(it) }
        audioView.visibility = if (s.hasVideo) View.GONE else View.VISIBLE
        layoutForAudio(!s.hasVideo)
        prevButton.alpha = if (s.index > 0) 1f else 0.35f
        nextButton.alpha = if (s.index < s.playlist.size - 1) 1f else 0.35f
        if (!s.hasVideo) showControls(autoHide = false)   // music: keep controls on screen
    }

    /**
     * Music: transport buttons sit just above the seek bar and the artwork is centred in the
     * space left between the top bar and those buttons (shrunk if that space is too small,
     * e.g. phones in landscape or a 540dp-tall TV screen).
     */
    private fun layoutForAudio(audioOnly: Boolean) {
        val center = findViewById<View>(R.id.center_controls)
        val bottomBar = findViewById<View>(R.id.bottom_bar)
        val topBar = findViewById<View>(R.id.top_bar)
        val lp = center.layoutParams as android.widget.FrameLayout.LayoutParams
        if (!audioOnly) {
            lp.gravity = Gravity.CENTER
            lp.bottomMargin = 0
            center.layoutParams = lp
            audioView.translationY = 0f
            audioView.scaleX = 1f
            audioView.scaleY = 1f
            return
        }
        bottomBar.post {
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            lp.bottomMargin = bottomBar.height
            center.layoutParams = lp
            center.post {
                // Coordinates of the free band, in the player root's space.
                val loc = IntArray(2)
                root.getLocationInWindow(loc)
                val rootY = loc[1]
                topBar.getLocationInWindow(loc)
                val freeTop = loc[1] - rootY + topBar.height - topBar.paddingBottom / 2
                center.getLocationInWindow(loc)
                val freeBottom = loc[1] - rootY
                val avail = (freeBottom - freeTop).coerceAtLeast(1)
                val h = audioView.height.coerceAtLeast(1)
                val scale = (avail.toFloat() / h).coerceAtMost(1f)
                audioView.pivotY = h / 2f
                audioView.scaleX = scale
                audioView.scaleY = scale
                // Move the view's centre to the band's centre.
                val viewCenter = audioView.top + h / 2f
                audioView.translationY = (freeTop + avail / 2f) - viewCenter
            }
        }
    }

    private fun refreshPlayState() {
        val s = svc ?: return
        playButton.setImageResource(if (s.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        updateProgress(s.time, s.length)
    }

    // ------------------------------------------------------------------ player events (UI only)

    private fun onPlayerEvent(event: PlayerEvent) {
        when (event) {
            PlayerEvent.Opening -> buffering.visibility = View.VISIBLE
            is PlayerEvent.Buffering ->
                buffering.visibility = if (event.percent < 100f) View.VISIBLE else View.GONE
            PlayerEvent.Playing -> {
                buffering.visibility = View.GONE
                playButton.setImageResource(R.drawable.ic_pause)
                scheduleHide()
                updatePipActions()
            }
            PlayerEvent.Paused -> {
                playButton.setImageResource(R.drawable.ic_play)
                showControls(autoHide = false)
                updatePipActions()
            }
            is PlayerEvent.Time ->
                if (!userSeeking && seekTarget < 0) updateProgress(event.ms, svc?.length ?: 0)
            is PlayerEvent.Length -> timeTotal.text = formatTime(event.ms)
            is PlayerEvent.Vout -> if (event.count > 0) audioView.visibility = View.GONE
            PlayerEvent.Ended -> playButton.setImageResource(R.drawable.ic_play)
            PlayerEvent.Error -> {
                buffering.visibility = View.GONE
                showControls(autoHide = false)
            }
            PlayerEvent.Stopped -> {}
        }
    }

    private fun updateProgress(time: Long, length: Long) {
        timeCurrent.text = formatTime(time)
        if (length > 0) {
            seekBar.progress = (time * 1000 / length).toInt()
            timeTotal.text = formatTime(length)
        }
    }

    // ------------------------------------------------------------------ transport

    private fun togglePlay() { svc?.togglePlay() }

    private fun seekBy(delta: Long) {
        val s = svc ?: return
        s.seekBy(delta)
        updateProgress(s.time, s.length)
    }

    // ------------------------------------------------------------------ gestures

    private fun changeVolume(fraction: Float) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        volumeAcc += fraction * max * 1.4f
        val steps = volumeAcc.toInt()
        if (steps != 0) {
            volumeAcc -= steps
            val v = (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) + steps).coerceIn(0, max)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
        }
        val pct = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max
        showInfo(R.drawable.ic_volume, "$pct%", pct)
    }

    private fun changeBrightness(fraction: Float) {
        val lp = window.attributes
        var current = lp.screenBrightness
        if (current < 0) {
            current = try {
                Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
            } catch (_: Exception) { 0.5f }
        }
        lp.screenBrightness = (current + fraction * 1.2f).coerceIn(0.01f, 1f)
        window.attributes = lp
        val pct = (lp.screenBrightness * 100).toInt()
        showInfo(R.drawable.ic_brightness, "$pct%", pct)
    }

    private fun previewSeek(fraction: Float) {
        val len = svc?.length ?: return
        if (len <= 0) return
        // A full-width swipe covers 2 minutes (or the whole file if shorter).
        val range = minOf(len, 120_000L)
        seekTarget = (seekStartTime + (fraction * range).toLong()).coerceIn(0, len)
        val diff = (seekTarget - seekStartTime) / 1000
        val sign = if (diff >= 0) "+" else "-"
        showInfo(
            if (diff >= 0) R.drawable.ic_forward else R.drawable.ic_rewind,
            "$sign${formatTime(abs(diff) * 1000)}\n${formatTime(seekTarget)} / ${formatTime(len)}",
            (seekTarget * 100 / len).toInt()
        )
        updateProgress(seekTarget, len)
    }

    private fun showInfo(icon: Int, text: String, progress: Int? = null) {
        handler.removeCallbacks(hideGestureInfoRunnable)
        gestureIcon.setImageResource(icon)
        gestureText.text = text
        gestureText.gravity = Gravity.CENTER
        gestureBar.visibility = if (progress != null) View.VISIBLE else View.GONE
        progress?.let { gestureBar.progress = it }
        gestureInfo.visibility = View.VISIBLE
    }

    private fun flashInfo(icon: Int, text: String) {
        showInfo(icon, text)
        handler.postDelayed(hideGestureInfoRunnable, 700)
    }

    // ------------------------------------------------------------------ controls UI

    private fun showControls(autoHide: Boolean = true) {
        if (locked || isInPipMode() || svc == null) return
        val wasHidden = !controlsVisible || controls.visibility != View.VISIBLE
        controls.animate().cancel()
        controls.visibility = View.VISIBLE
        controls.animate().alpha(1f).setDuration(150).start()
        controlsVisible = true
        // Remote: always land on Play/Pause (otherwise the first focusable is Back, top-left).
        if (tv && (wasHidden || controls.findFocus() == null)) playButton.requestFocus()
        if (autoHide) scheduleHide() else handler.removeCallbacks(hideControlsRunnable)
    }

    private fun hideControls() {
        if (userSeeking) return
        handler.removeCallbacks(hideControlsRunnable)
        controls.animate().alpha(0f).setDuration(200).withEndAction { controls.visibility = View.GONE }.start()
        controlsVisible = false
        hideSystemBars()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideControlsRunnable)
        val s = svc ?: return
        if (s.isPlaying && s.hasVideo) handler.postDelayed(hideControlsRunnable, HIDE_DELAY)
    }

    private fun setLocked(lock: Boolean) {
        locked = lock
        if (lock) {
            hideControls()
            unlockButton.visibility = View.VISIBLE
            handler.postDelayed(hideUnlockRunnable, 2000)
            toast("Screen locked – tap the lock to unlock")
        } else {
            unlockButton.visibility = View.GONE
            showControls()
        }
    }

    private fun hideSystemBars() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.hide(WindowInsetsCompat.Type.systemBars())
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    // ------------------------------------------------------------------ aspect / rotation / repeat

    private fun applyScale() {
        svc?.player?.videoScale = scaleModes[scaleIndex].first
        updateAspectLabel()
        applyExoScale()
    }

    private fun cycleScale() {
        scaleIndex = (scaleIndex + 1) % scaleModes.size
        applyScale(); saveScale()
        flashInfo(R.drawable.ic_aspect, scaleModes[scaleIndex].second)
        scheduleHide()
    }

    private fun saveScale() {
        getSharedPreferences("player", MODE_PRIVATE).edit().putInt("scale", scaleIndex).apply()
        svc?.currentKey?.takeIf { it.isNotEmpty() }?.let { MediaSettings.setScale(this, it, scaleIndex) }
    }

    private fun updateAspectLabel() { aspectLabel.text = scaleModes[scaleIndex].second }

    private fun cycleRotation() {
        val (mode, label) = when (requestedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, ActivityInfo.SCREEN_ORIENTATION_SENSOR,
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR, ActivityInfo.SCREEN_ORIENTATION_USER ->
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE to "Landscape"
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE ->
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT to "Portrait"
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED to "Auto-rotate"
        }
        requestedOrientation = mode
        flashInfo(R.drawable.ic_rotate, label)
        scheduleHide()
    }

    private fun cycleRepeat() {
        val s = svc ?: return
        s.repeat = RepeatMode.entries[(s.repeat.ordinal + 1) % RepeatMode.entries.size]
        updateRepeatUi()
        flashInfo(
            R.drawable.ic_repeat,
            when (s.repeat) { RepeatMode.OFF -> "Repeat off"; RepeatMode.ALL -> "Repeat all"; RepeatMode.ONE -> "Repeat one" }
        )
        scheduleHide()
    }

    private fun updateRepeatUi() {
        val r = svc?.repeat ?: RepeatMode.OFF
        repeatButton.alpha = if (r == RepeatMode.OFF) 0.5f else 1f
        repeatButton.setColorFilter(
            if (r == RepeatMode.ONE) accentColor() else 0xFFFFFFFF.toInt()
        )
    }

    // ------------------------------------------------------------------ dialogs

    private fun showSpeedDialog() {
        val s = svc ?: return
        val labels = speeds.map { formatSpeed(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Playback speed")
            .setSingleChoiceItems(labels, speeds.indexOfFirst { it == s.rate }) { d, which ->
                s.rate = speeds[which]
                speedButton.text = formatSpeed(s.rate)
                d.dismiss()
            }
            .show()
    }

    private fun formatSpeed(s: Float) =
        (if (s == s.toInt().toFloat()) "${s.toInt()}.0" else String.format(Locale.US, "%s", s)) + "x"

    private fun showAudioTrackDialog() {
        if (svc?.usingExo == true) { showExoTrackDialog(C.TRACK_TYPE_AUDIO); return }
        val tracks = player.audioTracks
        if (tracks.isNullOrEmpty()) { toast("No audio tracks"); return }
        val current = player.audioTrack
        MaterialAlertDialogBuilder(this)
            .setTitle("Audio track")
            .setSingleChoiceItems(tracks.map { it.name }.toTypedArray(), tracks.indexOfFirst { it.id == current }) { d, w ->
                player.setAudioTrack(tracks[w].id)
                MediaSettings.setAudioTrack(this, svc!!.currentKey, tracks[w].id)
                d.dismiss()
            }
            .setNeutralButton("Audio delay…") { _, _ -> showDelayDialog(audio = true) }
            .show()
    }

    private fun showSubtitleDialog() {
        if (svc?.usingExo == true) { showExoTrackDialog(C.TRACK_TYPE_TEXT); return }
        val tracks = player.spuTracks ?: emptyArray()
        val current = player.spuTrack
        val names = tracks.map { it.name }.toTypedArray()
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("Subtitles")
            .setPositiveButton("Load file…") { _, _ -> subtitlePicker.launch(arrayOf("*/*")) }
            .setNeutralButton("Sync…") { _, _ -> showDelayDialog(audio = false) }
            .setNegativeButton("Style…") { _, _ -> showSubtitleStyleDialog() }
        if (names.isEmpty()) builder.setMessage("This video has no built-in subtitles.\nYou can load an .srt, .ass, .ssa, .vtt or .sub file.")
        else builder.setSingleChoiceItems(names, tracks.indexOfFirst { it.id == current }) { d, w ->
            player.setSpuTrack(tracks[w].id)
            MediaSettings.setSpuTrack(this, svc!!.currentKey, tracks[w].id)
            d.dismiss()
        }
        builder.show()
    }

    private fun loadExternalSubtitle(uri: Uri) {
        lifecycleScope.launch {
            // libVLC reads subtitle slaves by path, so copy the picked document into our cache.
            val file = withContext(Dispatchers.IO) {
                try {
                    val name = displayNameFor(this@PlayerActivity, uri.toString()).replace('/', '_')
                    val dir = File(cacheDir, "subs").apply { mkdirs() }
                    val out = File(dir, name)
                    contentResolver.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } }
                    out
                } catch (_: Exception) { null }
            }
            val s = svc
            val ok = file != null && s != null &&
                (if (s.usingExo) s.exoAddSubtitle(file) else player.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(file), true))
            if (ok && file != null) {
                MediaSettings.setSubtitleFile(this@PlayerActivity, svc!!.currentKey, file.absolutePath)
                toast("Subtitle loaded: ${file.name}")
            } else toast("Couldn't load that subtitle file")
        }
    }

    private fun showDelayDialog(audio: Boolean) {
        if (svc?.usingExo == true) { toast("Sync adjustment isn't available for this video"); return }
        val label = TextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 24)
        }
        fun currentMs() = (if (audio) player.audioDelay else player.spuDelay) / 1000
        fun refresh() { label.text = String.format(Locale.US, "%+d ms", currentMs()) }
        fun adjust(ms: Long) {
            val us = if (ms == 0L) 0L else (currentMs() + ms) * 1000
            if (audio) player.setAudioDelay(us) else player.setSpuDelay(us)
            refresh()
        }
        refresh()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            listOf(-500L, -100L, 0L, 100L, 500L).forEach { step ->
                addView(Button(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = if (step == 0L) "Reset" else String.format(Locale.US, "%+d", step)
                    setOnClickListener { adjust(step) }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(6, 0, 6, 0) })
            }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 0)
            addView(label); addView(row)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (audio) "Audio delay" else "Subtitle delay")
            .setMessage(if (audio) "Positive = audio later" else "Positive = subtitles later")
            .setView(box)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showMoreMenu(anchor: View) {
        val s = svc ?: return
        PopupMenu(this, anchor).apply {
            val fav = Favorites.contains(this@PlayerActivity, s.currentKey)
            menu.add(0, 10, 0, if (fav) "Remove from favourites" else "Add to favourites")
            menu.add(0, 9, 0, "Audio track")
            menu.add(0, 1, 0, "Subtitle sync")
            menu.add(0, 2, 1, "Audio sync")
            menu.add(0, 8, 2, "Subtitle style")
            menu.add(0, 7, 2, "Keep playing videos in background").apply {
                isCheckable = true
                isChecked = backgroundVideo
            }
            menu.add(0, 3, 3, "Hardware decoding: " + if (s.hwDecoding) "On" else "Off")
            menu.add(
                0, 4, 4,
                if (s.sleepAt > 0) "Sleep timer (${formatTime(s.sleepAt - System.currentTimeMillis())} left)" else "Sleep timer"
            )
            menu.add(0, 5, 5, "Media info")
            menu.add(0, 6, 6, "Playlist (${s.index + 1}/${s.playlist.size})")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> showDelayDialog(audio = false)
                    2 -> showDelayDialog(audio = true)
                    3 -> toggleHardwareDecoding()
                    4 -> showSleepTimerDialog()
                    5 -> showMediaInfo()
                    6 -> showPlaylistDialog()
                    7 -> toggleBackgroundVideo()
                    8 -> showSubtitleStyleDialog()
                    9 -> showAudioTrackDialog()
                    10 -> {
                        val nowFav = Favorites.toggle(this@PlayerActivity, s.currentKey, s.title, s.hasVideo)
                        toast(if (nowFav) "Added to favourites" else "Removed from favourites")
                    }
                }
                true
            }
            show()
        }
    }

    private fun showSubtitleStyleDialog() {
        var style = SubtitleStyle.load(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad * 3 / 2, pad / 2, pad * 3 / 2, 0)
        }
        fun header(text: String) = box.addView(TextView(this).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setPadding(0, pad, 0, pad / 3)
        })
        fun choices(labels: Array<String>, selected: Int, onPick: (Int) -> Unit) {
            val group = com.google.android.material.chip.ChipGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
            labels.forEachIndexed { i, label ->
                group.addView(com.google.android.material.chip.Chip(this).apply {
                    text = label
                    isCheckable = true
                    isChecked = i == selected
                    setOnClickListener { onPick(i) }
                })
            }
            box.addView(group)
        }
        fun toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
            box.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
                text = label
                isChecked = checked
                setOnCheckedChangeListener { _, c -> onChange(c) }
            })

        header("Size")
        choices(SubtitleStyle.SIZE_LABELS, style.size) { style = style.copy(size = it) }
        header("Colour")
        choices(SubtitleStyle.COLOR_LABELS, style.color) { style = style.copy(color = it) }
        header("Options")
        toggle("Bold", style.bold) { style = style.copy(bold = it) }
        toggle("Dark background box", style.background) { style = style.copy(background = it) }
        toggle("Raise above the bottom edge", style.raised) { style = style.copy(raised = it) }

        MaterialAlertDialogBuilder(this)
            .setTitle("Subtitle style")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Apply") { _, _ ->
                if (style != SubtitleStyle.load(this)) {
                    style.save(this)
                    restartEngine()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Subtitle style is an engine option: rebuild libVLC and continue from the same spot. */
    private fun restartEngine() {
        val s = svc ?: return
        applyExoSubtitleStyle()
        if (viewsAttached) {
            s.player.detachViews()
            viewsAttached = false
        }
        s.rebuildPlayer()
        attachIfReady()
        if (!s.usingExo) s.playIndex(s.index)   // ExoPlayer applies the new style live
    }

    private fun toggleBackgroundVideo() {
        backgroundVideo = !backgroundVideo
        getSharedPreferences("player", MODE_PRIVATE).edit().putBoolean("bg_video", backgroundVideo).apply()
        toast(
            if (backgroundVideo) "Videos keep playing (sound only) when you leave the app"
            else "Videos pause when you leave the app (music always keeps playing)"
        )
    }

    private fun toggleHardwareDecoding() {
        val s = svc ?: return
        s.hwDecoding = !s.hwDecoding
        getSharedPreferences("player", MODE_PRIVATE).edit().putBoolean("hw", s.hwDecoding).apply()
        // Restart the current item at the same position with the new decoder.
        s.savePosition()
        s.playIndex(s.index)
        toast("Hardware decoding " + if (s.hwDecoding) "on" else "off (software – more compatible, uses more battery)")
    }

    private fun showSleepTimerDialog() {
        val s = svc ?: return
        val options = arrayOf("Off", "15 minutes", "30 minutes", "45 minutes", "1 hour", "2 hours")
        val minutes = intArrayOf(0, 15, 30, 45, 60, 120)
        MaterialAlertDialogBuilder(this)
            .setTitle("Sleep timer")
            .setItems(options) { _, w ->
                s.setSleepTimer(minutes[w])
                toast(if (minutes[w] == 0) "Sleep timer off" else "Will pause in ${options[w]}")
            }
            .show()
    }

    private fun showPlaylistDialog() {
        val s = svc ?: return
        if (s.playlist.size <= 1) { toast("Only one item in this playlist"); return }
        val names = s.playlist.map { displayNameFor(this, it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Playlist")
            .setSingleChoiceItems(names, s.index) { d, w ->
                d.dismiss()
                if (w != s.index) { s.savePosition(); s.playIndex(w) }
            }
            .show()
    }

    private fun showMediaInfo() {
        val s = svc ?: return
        if (s.usingExo) { showExoMediaInfo(); return }
        val media = player.media
        val info = StringBuilder()
        info.appendLine(s.title).appendLine()
        if (media != null) {
            for (i in 0 until media.trackCount) {
                when (val t = media.getTrack(i)) {
                    is IMedia.VideoTrack -> {
                        info.appendLine("Video: ${t.codec ?: "?"}  ${t.width}×${t.height}")
                        if (t.frameRateDen > 0) info.appendLine(String.format(Locale.US, "   %.2f fps", t.frameRateNum.toFloat() / t.frameRateDen))
                    }
                    is IMedia.AudioTrack ->
                        info.appendLine("Audio: ${t.codec ?: "?"}  ${t.channels}ch  ${t.rate} Hz" + (t.language?.let { "  [$it]" } ?: ""))
                    is IMedia.SubtitleTrack ->
                        info.appendLine("Subtitle: ${t.codec ?: "?"}" + (t.language?.let { "  [$it]" } ?: ""))
                }
            }
            media.release()
        }
        info.appendLine().appendLine("Length: ${formatTime(s.length)}")
        info.appendLine("Decoder: " + if (s.hwDecoding) "hardware (auto)" else "software")
        info.appendLine().append("Source: ${s.currentKey}")
        MaterialAlertDialogBuilder(this).setTitle("Media info").setMessage(info.toString())
            .setPositiveButton("OK", null).show()
    }

    // ------------------------------------------------------------------ picture-in-picture

    private fun isInPipMode() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    private fun pipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || svc == null) return null
        var ratio = Rational(16, 9)
        val exo = svc!!.exo
        if (svc!!.usingExo && exo != null) {
            val vs = exo.videoSize
            if (vs.width > 0 && vs.height > 0) ratio = Rational((vs.width * vs.pixelWidthHeightRatio).toInt(), vs.height)
        } else svc!!.player.currentVideoTrack?.let { t ->
            if (t.width > 0 && t.height > 0) {
                val w = if (t.sarDen > 0 && t.sarNum > 0) t.width * t.sarNum / t.sarDen else t.width
                ratio = Rational(w, t.height)
            }
        }
        // Android only accepts ratios between 1:2.39 and 2.39:1.
        val f = ratio.toFloat()
        if (f > 2.39f) ratio = Rational(239, 100) else if (f < 1 / 2.39f) ratio = Rational(100, 239)

        fun action(icon: Int, title: String, act: String, code: Int) = RemoteAction(
            Icon.createWithResource(this, icon), title, title,
            PendingIntent.getBroadcast(this, code, Intent(act).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        )
        val actions = listOf(
            action(R.drawable.ic_prev, "Previous", ACTION_PIP_PREV, 3),
            if (svc!!.isPlaying) action(R.drawable.ic_pause, "Pause", ACTION_PIP_TOGGLE, 1)
            else action(R.drawable.ic_play, "Play", ACTION_PIP_TOGGLE, 1),
            action(R.drawable.ic_next, "Next", ACTION_PIP_NEXT, 2),
        )
        return PictureInPictureParams.Builder().setAspectRatio(ratio).setActions(actions).build()
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        try { pipParams()?.let { enterPictureInPictureMode(it) } } catch (_: Exception) { }
    }

    private fun updatePipActions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPipMode()) {
            try { pipParams()?.let { setPictureInPictureParams(it) } } catch (_: Exception) { }
        }
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val s = svc ?: return
            when (i.action) {
                ACTION_PIP_TOGGLE -> s.togglePlay()
                ACTION_PIP_NEXT -> s.next(userInitiated = true)
                ACTION_PIP_PREV -> s.previous()
            }
        }
    }

    // ------------------------------------------------------------------ keyboard / remote

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Any remote/keyboard activity keeps visible controls on screen a little longer.
        if (event.action == KeyEvent.ACTION_DOWN && controlsVisible) scheduleHide()
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val s = svc ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> s.togglePlay()
            KeyEvent.KEYCODE_MEDIA_PLAY -> s.play()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> s.pause()
            KeyEvent.KEYCODE_MEDIA_REWIND -> remoteSeek(-SEEK_STEP)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> remoteSeek(SEEK_STEP)
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> s.next(userInitiated = true)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> s.previous()
            KeyEvent.KEYCODE_F -> cycleScale()
            KeyEvent.KEYCODE_CAPTIONS -> showSubtitleDialog()
            // D-pad: while controls are hidden, left/right seek and the other keys bring them up.
            // While they're visible, let the system move focus between buttons.
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (controlsVisible && !locked) return super.onKeyDown(keyCode, event)
                remoteSeek(if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -SEEK_STEP else SEEK_STEP)
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                if (controlsVisible) return super.onKeyDown(keyCode, event)
                if (locked) setLocked(false)
                showControls()
                playButton.requestFocus()
            }
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    private fun remoteSeek(delta: Long) {
        val s = svc ?: return
        if (!s.isSeekable) return
        seekBy(delta)
        flashInfo(
            if (delta < 0) R.drawable.ic_rewind else R.drawable.ic_forward,
            "${if (delta < 0) "-" else "+"}${delta.let { kotlin.math.abs(it) } / 1000}s\n${formatTime(s.time)} / ${formatTime(s.length)}"
        )
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
