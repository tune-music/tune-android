package music.tune.android

import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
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
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
internal class PlayerVideoBackdrop(
    private val context: Context,
    private val onVisibilityChanged: (Boolean) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: ExoPlayer? = null
    private var loadJob: Job? = null
    private var currentUrl: String? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var frameReady = false
    private var lastVisibleReported = false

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
        alpha = 0f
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
    ) {
        scrim.background = if (lyricsOpen) lyricsScrim else normalScrim
        if (!enabled || offline || !panelVisible || videoUrl.isNullOrBlank()) {
            loadJob?.cancel()
            loadJob = null
            if (currentUrl != null || frameReady) {
                currentUrl = null
                hideVideo()
                player?.pause()
                player?.clearMediaItems()
            }
            return
        }

        if (currentUrl == videoUrl && player != null) {
            player?.playWhenReady = audioPlaying && !lyricsOpen
            if (frameReady) showVideo()
            return
        }

        currentUrl = videoUrl
        hideVideo()
        loadJob?.cancel()
        loadJob = scope.launch {
            // Let the audio stream claim network and decoder priority first.
            delay(450)
            if (currentUrl != videoUrl) return@launch
            val exo = ensurePlayer()
            frameReady = false
            exo.setMediaItem(MediaItem.fromUri(videoUrl))
            exo.prepare()
            exo.playWhenReady = audioPlaying && !lyricsOpen
        }
    }

    fun setPlaying(playing: Boolean) {
        player?.playWhenReady = playing
    }

    fun release() {
        loadJob?.cancel()
        loadJob = null
        currentUrl = null
        frameReady = false
        reportVisible(false)
        view.animate().cancel()
        view.alpha = 0f
        view.visibility = View.GONE
        player?.setVideoTextureView(null)
        player?.release()
        player = null
        scope.cancel()
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2500, 8000, 900, 1500)
            .build()
        return ExoPlayer.Builder(context)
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

                    override fun onRenderedFirstFrame() {
                        if (currentUrl == null) return
                        frameReady = true
                        showVideo()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        frameReady = false
                        hideVideo()
                    }
                })
                player = instance
            }
    }

    private fun showVideo() {
        reportVisible(true)
        view.animate().cancel()
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.visibility = View.VISIBLE
        }
        view.animate().alpha(1f).setDuration(300).start()
    }

    private fun hideVideo() {
        frameReady = false
        reportVisible(false)
        view.animate().cancel()
        if (view.visibility == View.VISIBLE) {
            view.animate().alpha(0f).setDuration(200).withEndAction {
                if (!frameReady) view.visibility = View.GONE
            }.start()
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
