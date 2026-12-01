package com.omniplay.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File
import java.util.concurrent.Executors
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.MediaItem as ExoMediaItem

enum class RepeatMode { OFF, ALL, ONE }

/** Which decoder stack plays the current item. */
enum class Engine { VLC, EXO }

/** Engine-neutral playback events delivered to the UI. */
sealed class PlayerEvent {
    object Opening : PlayerEvent()
    data class Buffering(val percent: Float) : PlayerEvent()
    object Playing : PlayerEvent()
    object Paused : PlayerEvent()
    object Stopped : PlayerEvent()
    data class Time(val ms: Long) : PlayerEvent()
    data class Length(val ms: Long) : PlayerEvent()
    data class Vout(val count: Int) : PlayerEvent()
    object Ended : PlayerEvent()
    object Error : PlayerEvent()
}

/**
 * Owns the player engines and the playlist. libVLC plays everything by default; on devices whose
 * hardware decoder libVLC drives incorrectly (Realtek TV chips), rotated and Dolby Vision video
 * goes through ExoPlayer instead ([Engine.EXO]), which configures the decoder the way Android
 * expects. Runs as a foreground "media playback" service while something is playing, so audio continues with the screen off or while other apps are open.
 * [PlayerActivity] binds to it and is only the on-screen UI.
 */
class PlaybackService : Service() {

    companion object {
        const val ACTION_TOGGLE = "com.omniplay.player.action.TOGGLE"
        const val ACTION_NEXT = "com.omniplay.player.action.NEXT"
        const val ACTION_PREV = "com.omniplay.player.action.PREV"
        const val ACTION_STOP = "com.omniplay.player.action.STOP"
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 42
    }

    inner class LocalBinder : Binder() {
        val service: PlaybackService get() = this@PlaybackService
    }

    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    lateinit var libVLC: LibVLC
        private set
    lateinit var player: MediaPlayer
        private set
    /** Created only on devices that need it ([hasRealtekVideoDecoder]). */
    var exo: ExoPlayer? = null
        private set
    var engine = Engine.VLC
        private set
    val usingExo get() = engine == Engine.EXO
    private lateinit var session: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager

    // Playlist / now playing
    var playlist = ArrayList<String>()
        private set
    var index = 0
        private set
    var currentKey = ""
        private set
    var title = ""
        private set
    var artist = ""
        private set
    var art: Bitmap? = null
        private set
    /** False once we've detected that the current item has no picture (music). */
    var hasVideo = true
        private set

    var repeat = RepeatMode.OFF
    /** Current speed; remembered per media item. */
    var rate = 1f
        set(value) {
            field = value
            applyRate(value)
            if (currentKey.isNotEmpty()) MediaSettings.setRate(this, currentKey, value)
            updateSessionState()
        }
    var hwDecoding = true
    var sleepAt = 0L
        private set
    /** Set by the activity when it turns video decoding off while playing in the background. */
    var videoDisabledForBackground = false

    // Callbacks to the bound activity (UI thread)
    var eventListener: ((PlayerEvent) -> Unit)? = null
    var nowPlayingListener: (() -> Unit)? = null
    var finishedListener: (() -> Unit)? = null

    private var pfd: ParcelFileDescriptor? = null
    private var startedCurrent = false
    private var lastSave = 0L
    private var lastSessionUpdate = 0L
    private var isForeground = false
    private var resumeOnFocusGain = false
    private var noisyRegistered = false

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        hwDecoding = getSharedPreferences("player", MODE_PRIVATE).getBoolean("hw", true)

        createPlayer()
        if (hasRealtekVideoDecoder) createExo()

        session = MediaSessionCompat(this, "JB Player").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onSkipToNext() { next(userInitiated = true) }
                override fun onSkipToPrevious() = previous()
                override fun onStop() = stopPlayback()
                override fun onSeekTo(pos: Long) { time = pos; updateSessionState() }
                override fun onFastForward() = seekBy(10_000)
                override fun onRewind() = seekBy(-10_000)
            })
            setSessionActivity(openPlayerIntent())
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Media controls while JB Player is playing"
                    setShowBadge(false)
                }
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> togglePlay()
            ACTION_NEXT -> next(userInitiated = true)
            ACTION_PREV -> previous()
            ACTION_STOP -> stopPlayback()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // App swiped away from recents: keep music going, stop if nothing is playing.
        if (!isPlaying) stopPlayback()
    }

    override fun onDestroy() {
        savePosition()
        released = true
        notifyUi()
        uiListeners.clear()
        handler.removeCallbacksAndMessages(null)
        unregisterNoisy()
        abandonAudioFocus()
        player.setEventListener(null)
        player.stop()
        player.release()
        libVLC.release()
        exo?.release()
        session.release()
        closeFd()
        notificationManager.cancel(NOTIFICATION_ID)
        io.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ engine

    private fun createPlayer() {
        val base = arrayListOf(
            "--audio-time-stretch",     // keep voice pitch when changing speed
            "--http-reconnect",
            "--network-caching=1500",
            "--subsdec-encoding=",      // auto-detect subtitle charset
            "-v",
        )
        libVLC = try {
            LibVLC(this, ArrayList(base + SubtitleStyle.load(this).libVlcOptions()))
        } catch (e: Exception) {
            LibVLC(this, base)          // never let a bad style option break playback
        }
        player = MediaPlayer(libVLC)
        player.setEventListener(::onEvent)
    }

    /**
     * Recreates libVLC so engine-level options (subtitle style) take effect. Views must be
     * detached first; the caller re-attaches and then calls [playIndex] to resume.
     */
    fun rebuildPlayer() {
        savePosition()
        player.setEventListener(null)
        player.stop()
        player.release()
        libVLC.release()
        closeFd()
        createPlayer()
        startedCurrent = false
    }

    // ------------------------------------------------------------------ engine-neutral controls

    val isPlaying: Boolean get() = if (usingExo) exo?.isPlaying == true else player.isPlaying

    /** Current position in ms; setting it seeks. */
    var time: Long
        get() = if (usingExo) exo?.currentPosition ?: 0 else player.time
        set(value) { if (usingExo) exo?.seekTo(value) else player.time = value }

    /** Duration in ms, or <= 0 if unknown. */
    val length: Long
        get() = if (usingExo) exo?.duration?.takeIf { it != C.TIME_UNSET } ?: -1 else player.length

    val isSeekable: Boolean get() = if (usingExo) exo?.isCurrentMediaItemSeekable == true else player.isSeekable

    /** Apply a speed without remembering it (used for hold-to-fast-forward). */
    fun applyRate(r: Float) { if (usingExo) exo?.setPlaybackSpeed(r) else player.rate = r }

    private fun setVolumePercent(p: Int) { if (usingExo) exo?.volume = p / 100f else player.volume = p }

    /**
     * Dolby Vision file the TV's DV decoder can't handle (e.g. 4K at 120 fps): make ExoPlayer decode the
     * HEVC base layer with the regular HEVC decoder instead (iPhone DV is profile 8, HEVC-compatible).
     */
    private var exoDvAsHevc = false

    private fun createExo() {
        val selector = androidx.media3.exoplayer.mediacodec.MediaCodecSelector { mime, secure, tunneling ->
            val useMime = if (exoDvAsHevc && mime == MimeTypes.VIDEO_DOLBY_VISION) MimeTypes.VIDEO_H265 else mime
            androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(useMime, secure, tunneling)
        }
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true).setMediaCodecSelector(selector)
        exo = ExoPlayer.Builder(this, renderers).build().apply {
            // Audio focus and "becoming noisy" are handled by this service for both engines.
            setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, false)
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    if (!usingExo) return
                    if (playing) { handler.post(exoTicker); handle(PlayerEvent.Playing); return }
                    handler.removeCallbacks(exoTicker)
                    // Not playing because of a seek/rebuffer is not a pause (libVLC doesn't report one either).
                    if (!playWhenReady && playbackState != Player.STATE_ENDED) handle(PlayerEvent.Paused)
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (!usingExo) return
                    when (state) {
                        Player.STATE_BUFFERING -> handle(PlayerEvent.Buffering(0f))
                        Player.STATE_READY -> { handle(PlayerEvent.Buffering(100f)); handle(PlayerEvent.Length(length)) }
                        Player.STATE_ENDED -> handle(PlayerEvent.Ended)
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (!usingExo) return
                    // The failing track's format travels with the error (videoFormat may not be set yet).
                    errorFormat = (error as? androidx.media3.exoplayer.ExoPlaybackException)?.rendererFormat
                    handle(PlayerEvent.Error)
                }
                override fun onRenderedFirstFrame() { if (usingExo) handle(PlayerEvent.Vout(1)) }
            })
        }
    }

    private val exoTicker = object : Runnable {
        override fun run() {
            if (!usingExo) return
            handle(PlayerEvent.Time(time))
            handler.postDelayed(this, 500)
        }
    }

    /**
     * ExoPlayer only where libVLC drives this device's decoder wrongly: rotated video (portrait
     * phone footage) and Dolby Vision, on local files.
     */
    private fun chooseEngine(location: String): Engine {
        if (exo == null) return Engine.VLC
        val uri = Uri.parse(location)
        if (!(uri.scheme.isNullOrEmpty() || uri.scheme == "file" || uri.scheme == "content")) return Engine.VLC
        var rotated: Boolean
        val mmr = MediaMetadataRetriever()
        try {
            if (uri.scheme.isNullOrEmpty()) mmr.setDataSource(location) else mmr.setDataSource(this, uri)
            if (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") return Engine.VLC
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            rotated = rot % 180 != 0
        } catch (_: Exception) {
            return Engine.VLC
        } finally {
            try { mmr.release() } catch (_: Exception) { }
        }
        val dv = dolbyVisionSupport(uri, location)
        exoDvAsHevc = dv == DvSupport.UNSUPPORTED
        return when {
            rotated -> Engine.EXO                  // libVLC can't drive this decoder's rotation
            dv != DvSupport.NOT_DV -> Engine.EXO   // DV decoder if it fits, else HEVC base layer; clear error if neither
            else -> Engine.VLC
        }
    }

    private enum class DvSupport { NOT_DV, SUPPORTED, UNSUPPORTED }

    /** Is this Dolby Vision, and does a DV decoder accept its exact size and frame rate? */
    private fun dolbyVisionSupport(uri: Uri, location: String): DvSupport {
        val ex = android.media.MediaExtractor()
        return try {
            if (uri.scheme.isNullOrEmpty()) ex.setDataSource(location) else ex.setDataSource(this, uri, null)
            val format = (0 until ex.trackCount).map { ex.getTrackFormat(it) }.firstOrNull {
                it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith(MimeTypes.VIDEO_DOLBY_VISION) == true
            } ?: return DvSupport.NOT_DV
            val decoder = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            if (decoder != null) DvSupport.SUPPORTED else DvSupport.UNSUPPORTED
        } catch (_: Exception) { DvSupport.NOT_DV } finally { ex.release() }
    }

    private fun exoItem(location: String, extraSub: File? = null): ExoMediaItem {
        val uri = Uri.parse(location).let { if (it.scheme.isNullOrEmpty()) Uri.fromFile(File(location)) else it }
        val sub = extraSub ?: MediaSettings.subtitleFile(this, location)?.let(::File)?.takeIf { it.exists() }
        val builder = ExoMediaItem.Builder().setUri(uri)
        if (sub != null) builder.setSubtitleConfigurations(listOf(subtitleConfig(sub)))
        return builder.build()
    }

    private fun subtitleConfig(file: File) = ExoMediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file))
        .setMimeType(
            when (file.extension.lowercase()) {
                "vtt" -> MimeTypes.TEXT_VTT
                "ass", "ssa" -> MimeTypes.TEXT_SSA
                "ttml", "xml", "dfxp" -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.APPLICATION_SUBRIP
            }
        )
        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
        .build()

    /** Side-load an external subtitle into the ExoPlayer item, keeping the position. */
    fun exoAddSubtitle(file: File): Boolean {
        val e = exo ?: return false
        if (!usingExo) return false
        val pos = e.currentPosition
        val wasPlaying = e.playWhenReady
        e.setMediaItem(exoItem(currentKey, file), pos)
        e.prepare()
        e.playWhenReady = wasPlaying
        return true
    }

    // ------------------------------------------------------------------ UI listeners

    private val uiListeners = LinkedHashSet<() -> Unit>()
    /** True once the service is shutting down; listeners should hide any "now playing" UI. */
    var released = false
        private set

    fun addUiListener(l: () -> Unit) { uiListeners += l }
    fun removeUiListener(l: () -> Unit) { uiListeners -= l }
    private fun notifyUi() = uiListeners.toList().forEach { it() }

    // ------------------------------------------------------------------ playlist

    fun setPlaylist(list: List<String>, startIndex: Int) {
        savePosition()
        playlist = ArrayList(list)
        playIndex(startIndex.coerceIn(0, list.size - 1))
    }

    fun playIndex(i: Int) {
        if (i !in playlist.indices) return
        index = i
        currentKey = playlist[i]
        startedCurrent = false
        hasVideo = true
        videoDisabledForBackground = false
        art = null
        artist = ""
        closeFd()
        handler.removeCallbacks(exoTicker)

        hwDecoding = AppSettings.hardwareDecoding(this)   // may have changed on the Settings page
        // Software decoding (user's choice) always goes through libVLC.
        engine = if (hwDecoding) chooseEngine(currentKey) else Engine.VLC
        if (usingExo) {
            player.stop()
            exo!!.setMediaItem(exoItem(currentKey))
            exo!!.prepare()
        } else {
            exo?.stop()
            val media = try { createMedia(currentKey) } catch (e: Exception) { null }
            if (media == null) {
                toast("Can't open this file")
                return
            }
            media.setHWDecoderEnabled(hwDecoding, false)
            SubtitleStyle.load(this).mediaOptions().forEach(media::addOption)
            val scheme = Uri.parse(currentKey).scheme
            if (scheme != null && scheme !in setOf("file", "content")) media.addOption(":network-caching=2000")
            player.media = media
            media.release()
        }

        title = displayNameFor(this, currentKey)
        PlaybackStore.addRecent(this, RecentEntry(currentKey, title, !looksLikeAudio(title), System.currentTimeMillis()))
        updateMetadata()
        nowPlayingListener?.invoke()
        notifyUi()
        play()
    }

    /** @return true if another item started. */
    fun next(userInitiated: Boolean): Boolean {
        return when {
            index < playlist.size - 1 -> { savePosition(); playIndex(index + 1); true }
            repeat == RepeatMode.ALL && playlist.isNotEmpty() -> { savePosition(); playIndex(0); true }
            else -> { if (userInitiated) toast("End of playlist"); false }
        }
    }

    fun previous() {
        if (time > 5000 || index == 0) {
            time = 0
            updateSessionState()
        } else {
            savePosition()
            playIndex(index - 1)
        }
    }

    private fun createMedia(location: String): Media {
        val uri = Uri.parse(location)
        return when (uri.scheme) {
            null, "" -> Media(libVLC, location)                // plain file path
            "content" -> {
                val fd = contentResolver.openFileDescriptor(uri, "r") ?: throw IllegalStateException("No descriptor")
                pfd = fd
                Media(libVLC, fd.fileDescriptor)
            }
            else -> Media(libVLC, uri)                         // file://, http(s), rtsp, smb, …
        }
    }

    private fun closeFd() {
        try { pfd?.close() } catch (_: Exception) { }
        pfd = null
    }

    // ------------------------------------------------------------------ transport

    fun play() {
        if (currentKey.isEmpty()) return
        val finished = if (usingExo) {
            exo?.playbackState == Player.STATE_ENDED || exo?.playbackState == Player.STATE_IDLE && startedCurrent
        } else player.playerState.let {
            it == org.videolan.libvlc.interfaces.IMedia.State.Ended ||
                it == org.videolan.libvlc.interfaces.IMedia.State.Stopped && startedCurrent
        }
        if (finished) { playIndex(index); return }
        // Started service so we outlive the activity; promoted to foreground once playing.
        try { startService(Intent(this, PlaybackService::class.java)) } catch (_: Exception) { }
        requestAudioFocus()
        registerNoisy()
        session.isActive = true
        if (usingExo) exo?.play() else player.play()
    }

    /** Playing, or about to (ExoPlayer rebuffering after a seek counts as "on"). */
    private val wantsToPlay: Boolean
        get() = if (usingExo) exo?.let { it.playWhenReady && it.playbackState != Player.STATE_ENDED } == true
        else player.isPlaying

    fun pause() {
        if (!wantsToPlay) return
        if (usingExo) exo?.pause() else player.pause()
    }

    fun togglePlay() { if (wantsToPlay) pause() else play() }

    fun seekBy(delta: Long) {
        if (!isSeekable) return
        val len = length
        time = (time + delta).coerceIn(0, if (len > 0) len - 500 else Long.MAX_VALUE)
        updateSessionState()
    }

    fun stopPlayback() {
        savePosition()
        cancelSleepTimer()
        handler.removeCallbacks(exoTicker)
        player.stop()
        exo?.stop()
        session.isActive = false
        abandonAudioFocus()
        unregisterNoisy()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
        notificationManager.cancel(NOTIFICATION_ID)
        currentKey = ""
        notifyUi()
        finishedListener?.invoke()
        stopSelf()
    }

    fun savePosition() {
        if (currentKey.isEmpty() || !::player.isInitialized) return
        PlaybackStore.savePosition(this, currentKey, time, length)
    }

    // ------------------------------------------------------------------ sleep timer

    private val sleepRunnable = Runnable {
        sleepAt = 0
        pause()
        toast("Sleep timer: paused")
    }

    fun setSleepTimer(minutes: Int) {
        handler.removeCallbacks(sleepRunnable)
        if (minutes <= 0) { sleepAt = 0; return }
        val ms = minutes * 60_000L
        sleepAt = System.currentTimeMillis() + ms
        handler.postDelayed(sleepRunnable, ms)
    }

    private fun cancelSleepTimer() = setSleepTimer(0)

    // ------------------------------------------------------------------ events

    /** libVLC events → engine-neutral events (ignored while ExoPlayer owns the item). */
    private fun onEvent(event: MediaPlayer.Event) {
        if (usingExo) return
        val e = when (event.type) {
            MediaPlayer.Event.Opening -> PlayerEvent.Opening
            MediaPlayer.Event.Buffering -> PlayerEvent.Buffering(event.buffering)
            MediaPlayer.Event.Playing -> PlayerEvent.Playing
            MediaPlayer.Event.Paused -> PlayerEvent.Paused
            MediaPlayer.Event.Stopped -> PlayerEvent.Stopped
            MediaPlayer.Event.TimeChanged -> PlayerEvent.Time(event.timeChanged)
            MediaPlayer.Event.LengthChanged -> PlayerEvent.Length(event.lengthChanged)
            MediaPlayer.Event.Vout -> PlayerEvent.Vout(event.voutCount)
            MediaPlayer.Event.EndReached -> PlayerEvent.Ended
            MediaPlayer.Event.EncounteredError -> PlayerEvent.Error
            else -> return
        }
        handle(e)
    }

    private fun handle(e: PlayerEvent) {
        when (e) {
            PlayerEvent.Playing -> {
                if (!startedCurrent) onStartedPlaying()
                updateSessionState()
                showNotification(foreground = true)
            }
            PlayerEvent.Paused -> {
                savePosition()
                updateSessionState()
                showNotification(foreground = false)
            }
            is PlayerEvent.Time -> {
                val now = System.currentTimeMillis()
                if (now - lastSave > 5000) { lastSave = now; savePosition() }
                if (now - lastSessionUpdate > 5000) updateSessionState()
            }
            is PlayerEvent.Length -> updateMetadata()
            is PlayerEvent.Vout -> if (e.count > 0) hasVideo = true
            PlayerEvent.Ended -> {
                PlaybackStore.clearPosition(this, currentKey)
                if (repeat == RepeatMode.ONE) playIndex(index)
                else if (!next(userInitiated = false)) {
                    updateSessionState()
                    showNotification(foreground = false)
                    if (finishedListener != null) finishedListener?.invoke() else stopPlayback()
                }
            }
            PlayerEvent.Error -> {
                toastLong(errorMessage())
                updateSessionState()
            }
            else -> {}
        }
        eventListener?.invoke(e)
        when (e) {
            PlayerEvent.Playing, PlayerEvent.Paused, PlayerEvent.Stopped, PlayerEvent.Ended -> notifyUi()
            else -> {}
        }
    }

    private fun onStartedPlaying() {
        startedCurrent = true
        // Per-item speed (new items start at normal speed).
        rate = MediaSettings.rate(this, currentKey)
        handler.postDelayed({ applySavedTracks(currentKey) }, 400)

        // Resume where we left off.
        val saved = PlaybackStore.position(this, currentKey)
        val len = length
        if (saved > 5000 && (len <= 0 || saved < len - 10_000)) {
            time = saved
            toast("Resumed from ${formatTime(saved)}")
        }

        // Detect audio-only media and fetch its cover art / tags.
        val key = currentKey
        handler.postDelayed({
            if (key == currentKey && !usingExo && player.videoTracksCount == 0) {
                hasVideo = false
                nowPlayingListener?.invoke()
            }
            loadTags(key)
        }, 700)
    }

    /** Re-select the audio/subtitle tracks (and external subtitle file) chosen last time. */
    private fun applySavedTracks(key: String) {
        if (key != currentKey || usingExo) return   // ExoPlayer: the subtitle file is part of the item
        MediaSettings.audioTrack(this, key)?.let { id ->
            if (player.audioTracks?.any { it.id == id } == true) player.setAudioTrack(id)
        }
        val subFile = MediaSettings.subtitleFile(this, key)?.let { java.io.File(it) }
        if (subFile != null && subFile.exists()) {
            player.addSlave(org.videolan.libvlc.interfaces.IMedia.Slave.Type.Subtitle, Uri.fromFile(subFile), true)
        } else {
            MediaSettings.spuTrack(this, key)?.let { id ->
                if (id == -1 || player.spuTracks?.any { it.id == id } == true) player.setSpuTrack(id)
            }
        }
        nowPlayingListener?.invoke()
    }

    private fun loadTags(key: String) {
        io.execute {
            val cover = ThumbnailLoader.coverArt(this, key)
            var tagTitle: String? = null
            var tagArtist: String? = null
            try {
                val mmr = MediaMetadataRetriever()
                val uri = Uri.parse(key)
                if (uri.scheme.isNullOrEmpty()) mmr.setDataSource(key)
                else if (uri.scheme == "content" || uri.scheme == "file") mmr.setDataSource(this, uri)
                else { mmr.release(); throw IllegalArgumentException() }
                tagTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                tagArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                mmr.release()
            } catch (_: Exception) { }
            handler.post {
                if (key != currentKey) return@post
                art = cover
                if (!hasVideo && !tagTitle.isNullOrBlank()) title = tagTitle
                artist = tagArtist.orEmpty()
                updateMetadata()
                if (isPlaying || isForeground) showNotification(foreground = isPlaying)
                nowPlayingListener?.invoke()
                notifyUi()
            }
        }
    }

    // ------------------------------------------------------------------ media session + notification

    private fun updateMetadata() {
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, length.coerceAtLeast(0))
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                .build()
        )
    }

    private fun updateSessionState() {
        lastSessionUpdate = System.currentTimeMillis()
        val state = when {
            isPlaying -> PlaybackStateCompat.STATE_PLAYING
            currentKey.isEmpty() -> PlaybackStateCompat.STATE_NONE
            else -> PlaybackStateCompat.STATE_PAUSED
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SEEK_TO or
                        PlaybackStateCompat.ACTION_STOP or PlaybackStateCompat.ACTION_FAST_FORWARD or
                        PlaybackStateCompat.ACTION_REWIND
                )
                .setState(state, time.coerceAtLeast(0), if (state == PlaybackStateCompat.STATE_PLAYING) rate else 0f)
                .build()
        )
    }

    private fun openPlayerIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, PlayerActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun actionIntent(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, PlaybackService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildNotification(): Notification {
        val playing = isPlaying
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(artist.ifBlank { if (hasVideo) "Video" else getString(R.string.app_name) })
            .setLargeIcon(art)
            .setContentIntent(openPlayerIntent())
            .setDeleteIntent(actionIntent(ACTION_STOP, 4))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(playing)
            .addAction(R.drawable.ic_prev, "Previous", actionIntent(ACTION_PREV, 1))
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) "Pause" else "Play", actionIntent(ACTION_TOGGLE, 2)
            )
            .addAction(R.drawable.ic_next, "Next", actionIntent(ACTION_NEXT, 3))
            .addAction(R.drawable.ic_close, "Stop", actionIntent(ACTION_STOP, 4))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun showNotification(foreground: Boolean) {
        val n = buildNotification()
        if (foreground) {
            try {
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, n,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
                )
                isForeground = true
            } catch (_: Exception) {
                notificationManager.notify(NOTIFICATION_ID, n)
            }
        } else {
            if (isForeground) {
                // Paused: notification stays (swipe it away to stop) but the service may be stopped by the system.
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                isForeground = false
            }
            notificationManager.notify(NOTIFICATION_ID, n)
        }
    }

    // ------------------------------------------------------------------ audio focus / headphones

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = pause()   // headphones unplugged / BT disconnected
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_EXPORTED
        )
        noisyRegistered = true
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        try { unregisterReceiver(noisyReceiver) } catch (_: Exception) { }
        noisyRegistered = false
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> { resumeOnFocusGain = false; pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { resumeOnFocusGain = isPlaying; pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> setVolumePercent(40)
            AudioManager.AUDIOFOCUS_GAIN -> {
                setVolumePercent(100)
                if (resumeOnFocusGain) { resumeOnFocusGain = false; play() }
            }
        }
    }

    private var focusRequest: AudioFocusRequest? = null

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
                )
                .setOnAudioFocusChangeListener(focusListener, handler)
                .build().also { focusRequest = it }
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        else @Suppress("DEPRECATION") audioManager.abandonAudioFocus(focusListener)
    }

    /** Explain hardware decoder refusals (e.g. 4K portrait 60 fps Dolby Vision on a TV chip) instead of a generic error. */
    private var errorFormat: androidx.media3.common.Format? = null

    private fun errorMessage(): String {
        val f = if (usingExo) errorFormat ?: exo?.videoFormat else null
        if (f == null || f.width <= 0) return "Playback error: this media can't be played"
        val parts = mutableListOf("${f.width}×${f.height}")
        if (f.frameRate > 0) parts += VideoInfo.format(f.frameRate)
        when {
            f.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION -> parts += "Dolby Vision"
            f.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_H265 -> parts += "HEVC"
            f.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_AV1 -> parts += "AV1"
        }
        return "This device's hardware can't decode this video (${parts.joinToString(" · ")})"
    }

    private fun toastLong(msg: String) = handler.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    private fun toast(msg: String) = handler.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
}
