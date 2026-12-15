package music.tune.android

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

internal data class FadeWindow(val start: Long, val end: Long, val incomingStart: Long, val incomingEnd: Long)

private fun Double.toMillis(): Long = (this * 1000.0).roundToLong()

internal fun fadeWindow(
    current: Track,
    next: Track,
    duration: Long,
    setting: Int,
    mix: Boolean,
    ignoreCurrentFade: Boolean = false,
    ignoreNextFade: Boolean = false,
): FadeWindow? {
    if (setting == 0 || listOf(current.mediaType, next.mediaType, current.album?.releaseType, next.album?.releaseType)
            .any { it in setOf("podcast", "audiobook", "podcast_episode", "audiobook_chapter") }) return null
    val currentLength = (duration.takeIf { it > 0 } ?: current.duration) / 1000.0
    if (currentLength < 30.0) return null
    val nextLength = next.duration / 1000.0
    if (nextLength > 0.0 && nextLength < 30.0) return null
    val currentMismatch = duration > 0 && current.duration > 0 && abs(duration - current.duration) > 2_500L
    val currentFade = if (ignoreCurrentFade || currentMismatch) null else current.fade
    val currentMixFade = if (ignoreCurrentFade || currentMismatch) null else current.mixFade
    val nextFade = if (ignoreNextFade) null else next.fade
    val nextMixFade = if (ignoreNextFade) null else next.mixFade

    if (setting > 0) {
        val span = setting.coerceIn(1, 12).toDouble()
        val outEnd = currentFade?.outStop?.takeIf {
            it >= currentLength * 0.5 && it <= currentLength && currentLength - it <= 15.0
        } ?: currentLength
        val rawInStart = (nextFade?.inStart ?: 0.0).coerceIn(0.0, 2.5)
        val inStart = if (rawInStart < 0.08 || (nextLength > 0.0 && rawInStart >= nextLength * 0.15)) 0.0 else rawInStart
        val outStart = maxOf(0.0, outEnd - span)
        if (outEnd - outStart < 0.3 || outStart < currentLength * 0.5) return null
        val inEnd = inStart + (outEnd - outStart)
        return FadeWindow(outStart.toMillis(), outEnd.toMillis(), inStart.toMillis(), inEnd.toMillis())
    }

    if (mix) {
        val marked = currentMixFade ?: currentFade
        val incoming = nextMixFade ?: nextFade
        if (marked != null) {
            val outEnd = marked.outStop.coerceIn(0.0, currentLength)
            val outStart = marked.outStart.coerceIn(0.0, outEnd)
            if (outEnd - outStart < 0.3 || outStart < currentLength * 0.5) return null
            val rawInStart = maxOf(0.0, incoming?.inStart ?: 0.0)
            val inStart = if (rawInStart < 0.08) 0.0 else rawInStart
            if (nextLength > 0.0 && inStart >= nextLength) return null
            val outSpan = outEnd - outStart
            val rawInSpan = incoming?.let { it.inStop - it.inStart }
            val inSpan = if (rawInSpan != null && rawInSpan >= 0.4) minOf(rawInSpan, maxOf(outSpan, 12.0)) else outSpan
            return FadeWindow(outStart.toMillis(), outEnd.toMillis(), inStart.toMillis(), (inStart + inSpan).toMillis())
        }
    }

    val marked = currentFade
    val incoming = nextFade
    val outEnd = if (marked != null && marked.outStop >= currentLength * 0.5) minOf(marked.outStop, currentLength) else currentLength
    val rawOut = if (marked != null) maxOf(0.0, outEnd - marked.outStart) else 4.0
    val baseOut = rawOut.coerceIn(0.4, 6.0)
    val rawInStart = (incoming?.inStart ?: 0.0).coerceIn(0.0, 2.5)
    val inStart = if (rawInStart < 0.08 || (nextLength > 0.0 && rawInStart >= nextLength * 0.15)) 0.0 else rawInStart
    val rawIn = incoming?.let { maxOf(0.0, it.inStop - it.inStart) }
    val outSpan: Double
    val inSpan: Double
    if (rawIn != null) {
        outSpan = minOf(baseOut, maxOf(rawIn + 1.2, 1.5))
        inSpan = rawIn.coerceIn(minOf(outSpan, 0.5), minOf(outSpan + 1.0, 6.0))
    } else {
        outSpan = minOf(baseOut, 4.0)
        inSpan = outSpan
    }
    val outStart = maxOf(0.0, outEnd - outSpan)
    if (outEnd - outStart < 0.3 || outStart < currentLength * 0.5) return null
    val inEnd = inStart + inSpan
    return FadeWindow(outStart.toMillis(), outEnd.toMillis(), inStart.toMillis(), inEnd.toMillis())
}

@OptIn(UnstableApi::class)
internal class Crossfade(
    private val main: ExoPlayer,
    private val scope: CoroutineScope,
    private val create: () -> ExoPlayer,
    private val setting: () -> Int,
    private val gain: (Track) -> Float,
    private val restoreGain: () -> Unit,
    private val warm: (MediaItem) -> Unit = {},
    private val sleepAtEnd: () -> Boolean = { false },
    private val ignoreFade: (Track) -> Boolean = { false },
) : Player.Listener {
    private var running: Job? = null
    private var auxiliary: ExoPlayer? = null
    private var handingOff = false
    private var attempted: Pair<MediaItem, Int>? = null
    private var scheduledDuration: Long = C.TIME_UNSET
    private var activeTarget: MediaItem? = null
    var mixing: Boolean = false
        private set
    var transitioning: Boolean = false
        private set

    init { main.addListener(this) }

    fun schedule() {
        if (!main.isPlaying || setting() == 0 || running?.isActive == true || main.repeatMode == Player.REPEAT_MODE_ONE) return
        val from = main.currentMediaItem ?: return
        val nextIndex = main.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET && it != main.currentMediaItemIndex } ?: return
        val to = main.getMediaItemAt(nextIndex)
        if (attempted == (from to nextIndex)) return
        if ((main.duration <= 0L || main.duration == C.TIME_UNSET) && main.playbackState != Player.STATE_READY) return
        val current = QueueItems.track(from) ?: return
        val next = QueueItems.track(to) ?: return
        val context = QueueItems.context(from)
        val mix = context.kind == "radio" && context.item?.split(',')?.any { it.startsWith("mix-") } == true
        val actualDuration = main.duration
        val window = fadeWindow(
            current,
            next,
            actualDuration,
            setting(),
            mix,
            ignoreCurrentFade = ignoreFade(current),
            ignoreNextFade = ignoreFade(next),
        ) ?: return
        if (main.currentPosition > window.end - 500) return
        scheduledDuration = actualDuration
        running = scope.launch {
            val job = currentCoroutineContext()[Job]
            var reschedule = false
            var warmFrom: Job? = null
            var warmTo: Job? = null
            try {
                while (isActive && stillOn(from, to, nextIndex) && main.currentPosition < window.start - 12_000) {
                    val waitMs = ((window.start - 12_000 - main.currentPosition) / main.playbackParameters.speed)
                        .toLong().coerceIn(60L, 1_000L)
                    delay(waitMs)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd()) return@launch
                attempted = from to nextIndex
                warmFrom = scope.launch(Dispatchers.IO) { optional { warm(from) } }
                warmTo = scope.launch(Dispatchers.IO) { optional { warm(to) } }
                while (isActive && stillOn(from, to, nextIndex) && main.currentPosition < window.start - 5_000) {
                    val waitMs = ((window.start - 5_000 - main.currentPosition) / main.playbackParameters.speed)
                        .toLong().coerceIn(50L, 1_000L)
                    delay(waitMs)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd()) return@launch
                warmFrom.join()
                if (!stillOn(from, to, nextIndex) || sleepAtEnd()) return@launch
                val outgoing = create().also { auxiliary = it }
                outgoing.volume = 0f
                outgoing.playbackParameters = main.playbackParameters
                val preRollAt = (window.start - 1_500L).coerceAtLeast(main.currentPosition + 500L).coerceAtMost(window.end - 400L)
                outgoing.setMediaItem(from, preRollAt)
                outgoing.prepare()
                while (isActive && stillOn(from, to, nextIndex) && !sleepAtEnd() && main.currentPosition < window.end - 300) {
                    if (outgoing.playerError != null) return@launch
                    if (outgoing.playbackState == Player.STATE_READY && main.currentPosition >= preRollAt - 150L) break
                    delay(if (preRollAt - main.currentPosition <= 250L) 15L else 40L)
                }
                if (!stillOn(from, to, nextIndex) || sleepAtEnd() ||
                    outgoing.playbackState != Player.STATE_READY || main.currentPosition >= window.end - 300) return@launch
                val outGain = main.volume
                val inGain = gain(next)
                outgoing.volume = 0f
                outgoing.play()
                val readyDeadline = SystemClock.elapsedRealtime() + 600L
                while (isActive && stillOn(from, to, nextIndex) && !sleepAtEnd() &&
                    !outgoing.isPlaying && SystemClock.elapsedRealtime() < readyDeadline) {
                    if (outgoing.playerError != null || outgoing.playbackState == Player.STATE_ENDED) return@launch
                    delay(10)
                }
                while (isActive && stillOn(from, to, nextIndex) && !sleepAtEnd() && main.currentPosition < window.start) {
                    if (outgoing.playerError != null || outgoing.playbackState == Player.STATE_ENDED) return@launch
                    val drift = main.currentPosition - outgoing.currentPosition
                    if (abs(drift) > 350L) {
                        outgoing.playbackParameters = main.playbackParameters
                        outgoing.seekTo((main.currentPosition + 120L).coerceAtMost(window.end - 350L))
                        delay(80L)
                    } else if (abs(drift) > 20L) {
                        val factor = 1f + (drift / 400f).coerceIn(-0.08f, 0.08f)
                        outgoing.playbackParameters = PlaybackParameters(main.playbackParameters.speed * factor, main.playbackParameters.pitch)
                        delay(25L)
                    } else {
                        if (outgoing.playbackParameters != main.playbackParameters) {
                            outgoing.playbackParameters = main.playbackParameters
                        }
                        delay(if (window.start - main.currentPosition <= 150L) 15L else 25L)
                    }
                }
                outgoing.playbackParameters = main.playbackParameters
                if (!stillOn(from, to, nextIndex) || sleepAtEnd() || !outgoing.isPlaying ||
                    main.currentPosition >= window.end - 300) return@launch
                mixing = true
                activeTarget = to
                handingOff = true
                transitioning = true
                for (step in 1..3) {
                    val frac = step / 3f
                    outgoing.volume = outGain * frac
                    main.volume = outGain * (1f - frac)
                    if (step < 3) delay(12L)
                }
                val outBase = outgoing.currentPosition.coerceIn(window.start, window.end - 250L)
                val fadeStart = SystemClock.elapsedRealtime()
                val fadeSpan = (window.end - outBase).coerceAtLeast(300L)
                val inSpan = (window.incomingEnd - window.incomingStart).coerceAtLeast(300L)
                if (window.incomingStart > 0) main.seekTo(nextIndex, window.incomingStart) else main.seekToNextMediaItem()
                transitioning = false
                handingOff = false
                var outDone = false
                var inDone = false
                var inStartedAt: Long? = null
                while (isActive && main.currentMediaItem == to && main.playWhenReady) {
                    if (main.playerError != null) break
                    val elapsed = ((SystemClock.elapsedRealtime() - fadeStart) * main.playbackParameters.speed).toLong().coerceAtLeast(0L)
                    val outPos = if (outgoing.currentPosition >= outBase) outgoing.currentPosition - outBase else elapsed
                    val outPart = if (outDone || outgoing.playbackState == Player.STATE_ENDED || outgoing.playerError != null) 1f
                    else (maxOf(outPos, elapsed).toFloat() / fadeSpan).coerceIn(0f, 1f)
                    if (!outDone) {
                        if (outPart >= 1f) {
                            outDone = true
                            outgoing.volume = 0f
                            outgoing.pause()
                        } else {
                            outgoing.volume = outGain * easeOut(outPart)
                        }
                    }
                    if (main.isPlaying || main.currentPosition > window.incomingStart + 25L) {
                        if (inStartedAt == null) inStartedAt = SystemClock.elapsedRealtime()
                    }
                    val inPos = inStartedAt?.let { started ->
                        val inElapsed = ((SystemClock.elapsedRealtime() - started) * main.playbackParameters.speed).toLong().coerceAtLeast(0L)
                        maxOf((main.currentPosition - window.incomingStart).coerceAtLeast(0L), inElapsed)
                    } ?: 0L
                    val inPart = if (inDone) 1f else (inPos.toFloat() / inSpan).coerceIn(0f, 1f)
                    main.volume = inGain * easeIn(inPart)
                    if (inPart >= 1f) inDone = true
                    if (outDone && inDone) break
                    if (elapsed > maxOf(fadeSpan, inSpan) + 3_000L) break
                    delay(20)
                }
                reschedule = isActive && main.currentMediaItem == to && main.playWhenReady
            } finally {
                warmFrom?.cancel()
                warmTo?.cancel()
                auxiliary?.release()
                auxiliary = null
                val restore = mixing
                mixing = false
                handingOff = false
                transitioning = false
                activeTarget = null
                if (running === job) running = null
                if (restore) restoreGain()
                if (reschedule) scope.launch { schedule() }
            }
        }
    }

    private fun easeOut(progress: Float): Float {
        val c = cos(PI * progress.coerceIn(0f, 1f) / 2.0)
        return (c * c).toFloat()
    }

    private fun easeIn(progress: Float): Float {
        val s = sin(PI * progress.coerceIn(0f, 1f) / 2.0)
        return (s * s).toFloat()
    }

    private fun stillOn(from: MediaItem, to: MediaItem, nextIndex: Int) =
        main.isPlaying && main.currentMediaItem == from && nextIndex == main.nextMediaItemIndex &&
            nextIndex in 0 until main.mediaItemCount && main.getMediaItemAt(nextIndex) == to

    private fun cancel(reset: Boolean = true) {
        if (reset) {
            attempted = null
            scheduledDuration = C.TIME_UNSET
        }
        val previous = running
        previous?.cancel()
        scope.launch {
            previous?.join()
            if (running === previous || running == null) {
                running = null
                schedule()
            }
        }
    }

    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (handingOff) return
        if (mixing && main.currentMediaItem == activeTarget && reason != Player.DISCONTINUITY_REASON_SEEK) return
        cancel()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (handingOff) return
        when (reason) {
            Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED -> cancel()
            Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE -> {
                if (mixing) return
                val liveDuration = main.duration
                if (liveDuration > 0L && liveDuration != C.TIME_UNSET &&
                    (running == null || scheduledDuration <= 0L || abs(liveDuration - scheduledDuration) > 1_000L)
                ) {
                    cancel()
                }
            }
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && !main.playWhenReady) auxiliary?.pause()
        if (handingOff) return
        if (mixing) {
            val targetChanged = main.currentMediaItem != activeTarget
            val stopped = !main.playWhenReady
            val modeChanged = events.containsAny(
                Player.EVENT_REPEAT_MODE_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
            )
            if (targetChanged || stopped || modeChanged) cancel()
            return
        }
        if (events.containsAny(
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_REPEAT_MODE_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
            )) {
            cancel()
        } else if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
            if (main.isPlaying) schedule() else {
                auxiliary?.pause()
                cancel(reset = false)
            }
        } else if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) &&
            main.isPlaying && main.playbackState == Player.STATE_READY
        ) {
            val liveDuration = main.duration
            if (running == null || (liveDuration > 0L && liveDuration != C.TIME_UNSET &&
                    (scheduledDuration <= 0L || abs(liveDuration - scheduledDuration) > 1_000L))
            ) {
                cancel()
            }
        }
    }

    fun settingsChanged() = cancel()

    fun release() {
        main.removeListener(this)
        running?.cancel()
        running = null
        auxiliary?.release()
        auxiliary = null
        mixing = false
        handingOff = false
        transitioning = false
        activeTarget = null
    }
}
