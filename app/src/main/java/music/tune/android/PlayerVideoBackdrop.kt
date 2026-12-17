package music.tune.android

import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

internal object VideoTimelineSync {
    fun targetPositionMs(audioPositionMs: Long, videoDurationMs: Long): Long {
        if (videoDurationMs <= 0L) return 0L
        return audioPositionMs.coerceAtLeast(0L) % videoDurationMs
    }

    fun circularDriftMs(actualMs: Long, targetMs: Long, videoDurationMs: Long): Long {
        if (videoDurationMs <= 0L) return 0L
        val a = ((actualMs % videoDurationMs) + videoDurationMs) % videoDurationMs
        val t = ((targetMs % videoDurationMs) + videoDurationMs) % videoDurationMs
        val raw = abs(a - t)
        return minOf(raw, videoDurationMs - raw)
    }
}

@OptIn(UnstableApi::class)
internal class PlayerVideoBackdrop(
    private val context: Context,
    private val audioPositionProvider: () -> Long,
    private val onVisibilityChanged: (Boolean) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: ExoPlayer? = null
    private var loadJob: Job? = null
    private var syncFallbackJob: Job? = null
    private var hideJob: Job? = null
    private var currentUrl: String? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var frameReady = false
    private var lastVisibleReported = false
    private var currentSpeed = 1f
    private var initialSyncDone = false
    private var awaitingSyncSeek = false
    private var lastSeekElapsedMs = 0L
    private var lastShouldPlay = false

    private val texture = TextureView(context).apply {
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyCenterCrop() }
    }

    private val normalScrim = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0x8c000000.toInt(), 0x42000000, 0xd8000000.toInt()),
    )
    private val lyricsScrim = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0xb8000000.toInt(), 0xa6000000.toInt(), 0xe0000000.toInt()),
    )
    private val scrim = View(context).apply {
        background = normalScrim
    }

    val view: FrameLayout = FrameLayout(context).apply {
        visibility = View.GONE
        addView(texture, FrameLayout.LayoutParams(-1, -1))
        addView(scrim, FrameLayout.LayoutParams(-1, -1))
    }

    fun bind(
        videoUrl: String?,
        enabled: Boolean,
        audioPlaying: Boolean,
        panelVisible: Boolean,
        lyricsOpen: Boolean,
        offline: Boolean,
        playbackSpeed: Float = 1f,
    ) {
        val speed = playbackSpeed.coerceIn(0.5f, 2f)
        if (abs(currentSpeed - speed) > 0.01f) {
            currentSpeed = speed
            player?.setPlaybackSpeed(speed)
        }
        scrim.background = if (lyricsOpen) lyricsScrim else normalScrim
        val shouldPlay = audioPlaying

        if (!enabled || offline || !panelVisible || videoUrl.isNullOrBlank()) {
            loadJob?.cancel()
            loadJob = null
            syncFallbackJob?.cancel()
            syncFallbackJob = null
            if (currentUrl != null || frameReady || awaitingSyncSeek) {
                currentUrl = null
                initialSyncDone = false
                awaitingSyncSeek = false
                frameReady = false
                lastShouldPlay = false
                reportVisible(false)
                player?.pause()
                player?.clearMediaItems()
                scheduleHideView()
            } else {
                lastShouldPlay = false
            }
            return
        }

        hideJob?.cancel()
        hideJob = null
        // Keep TextureView VISIBLE before ExoPlayer starts so SurfaceTexture is always allocated.
        if (view.visibility != View.VISIBLE) {
            view.visibility = View.VISIBLE
        }

        if (currentUrl == videoUrl && player != null) {
            player?.playWhenReady = shouldPlay
            if (shouldPlay && !lastShouldPlay) {
                syncToAudio(audioPositionProvider(), speed, force = true)
            }
            lastShouldPlay = shouldPlay
            if (frameReady && !awaitingSyncSeek) {
                reportVisible(true)
            }
            return
        }

        syncFallbackJob?.cancel()
        syncFallbackJob = null
        loadJob?.cancel()
        currentUrl = videoUrl
        initialSyncDone = false
        awaitingSyncSeek = false
        frameReady = false
        lastShouldPlay = shouldPlay
        reportVisible(false)

        loadJob = scope.launch {
            // Let the audio stream claim network and decoder priority first.
            delay(450)
            if (currentUrl != videoUrl) return@launch
            val exo = ensurePlayer()
            frameReady = false
            exo.setPlaybackSpeed(currentSpeed)
            exo.setMediaItem(MediaItem.fromUri(videoUrl))
            exo.prepare()
            exo.playWhenReady = lastShouldPlay
        }
    }

    fun syncToAudio(audioPositionMs: Long, playbackSpeed: Float, force: Boolean = false) {
        val speed = playbackSpeed.coerceIn(0.5f, 2f)
        if (abs(currentSpeed - speed) > 0.01f) {
            currentSpeed = speed
            player?.setPlaybackSpeed(speed)
        }
        if (currentUrl == null || !initialSyncDone || awaitingSyncSeek) return
        val exo = player ?: return
        val dur = exo.duration.takeIf { it > 250L && it != C.TIME_UNSET } ?: return
        val target = VideoTimelineSync.targetPositionMs(audioPositionMs, dur)
        val drift = VideoTimelineSync.circularDriftMs(exo.currentPosition, target, dur)
        val now = SystemClock.elapsedRealtime()
        val threshold = if (force) 150L else 650L
        val cooldown = if (force) 120L else 800L
        if (drift > threshold && now - lastSeekElapsedMs >= cooldown) {
            lastSeekElapsedMs = now
            exo.seekTo(target)
        }
    }

    fun release() {
        loadJob?.cancel()
        loadJob = null
        syncFallbackJob?.cancel()
        syncFallbackJob = null
        hideJob?.cancel()
        hideJob = null
        currentUrl = null
        initialSyncDone = false
        awaitingSyncSeek = false
        frameReady = false
        lastShouldPlay = false
        reportVisible(false)
        view.visibility = View.GONE
        player?.setVideoTextureView(null)
        player?.release()
        player = null
        scope.cancel()
    }

    private fun scheduleHideView() {
        hideJob?.cancel()
        hideJob = scope.launch {
            delay(220)
            if (currentUrl == null) {
                view.visibility = View.GONE
            }
        }
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(15_000)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2500, 8000, 900, 1500)
            .build()
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                false,
            )
            .build()
            .also { instance ->
                instance.volume = 0f
                instance.repeatMode = Player.REPEAT_MODE_ONE
                instance.setVideoTextureView(texture)
                instance.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(size: VideoSize) {
                        videoWidth = size.width
                        videoHeight = size.height
                        applyCenterCrop()
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState != Player.STATE_READY || currentUrl == null) return
                        if (!initialSyncDone) {
                            initialSyncDone = true
                            val dur = instance.duration
                            val target = if (dur > 250L && dur != C.TIME_UNSET) {
                                VideoTimelineSync.targetPositionMs(audioPositionProvider(), dur)
                            } else {
                                0L
                            }
                            if (target > 150L) {
                                awaitingSyncSeek = true
                                lastSeekElapsedMs = SystemClock.elapsedRealtime()
                                instance.seekTo(target)
                                syncFallbackJob?.cancel()
                                syncFallbackJob = scope.launch {
                                    delay(650)
                                    if (awaitingSyncSeek && currentUrl != null) {
                                        awaitingSyncSeek = false
                                        if (frameReady) reportVisible(true)
                                    }
                                }
                            } else if (frameReady) {
                                reportVisible(true)
                            }
                        } else if (awaitingSyncSeek) {
                            awaitingSyncSeek = false
                            syncFallbackJob?.cancel()
                            syncFallbackJob = null
                            if (frameReady) reportVisible(true)
                        }
                    }

                    override fun onRenderedFirstFrame() {
                        if (currentUrl == null) return
                        applyCenterCrop()
                        frameReady = true
                        if (!awaitingSyncSeek) {
                            reportVisible(true)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        frameReady = false
                        awaitingSyncSeek = false
                        syncFallbackJob?.cancel()
                        syncFallbackJob = null
                        reportVisible(false)
                    }
                })
                player = instance
            }
    }

    private fun reportVisible(visible: Boolean) {
        if (lastVisibleReported == visible) return
        lastVisibleReported = visible
        onVisibilityChanged(visible)
    }

    private fun applyCenterCrop() {
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoWidth <= 0 || videoHeight <= 0) return
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val viewAspect = vw / vh
        var sx = 1f
        var sy = 1f
        if (videoAspect > viewAspect) {
            sx = videoAspect / viewAspect
        } else {
            sy = viewAspect / videoAspect
        }
        val matrix = Matrix().apply {
            setScale(sx, sy, vw / 2f, vh / 2f)
        }
        texture.setTransform(matrix)
    }
}
