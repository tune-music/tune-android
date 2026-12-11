package music.tune.android

import android.content.Context
import android.media.AudioAttributes as PlatformAudioAttributes
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class HapticMode(val id: Int, val title: String, val description: String) {
    COMBO(0, "Ритм и бас", "Чёткие отстукивания в такт ритму и мягкая волна на глубоком басе."),
    BEATS(1, "Только ритм", "Чёткие удары под бочку и рабочий барабан без реакции на бас и вокал."),
    BASS(2, "Глубокий бас", "Плавная тактильная волна только на низких частотах без реакции на вокал.");

    companion object {
        fun fromId(id: Int) = entries.firstOrNull { it.id == id } ?: COMBO
    }
}

private class BiquadFilter {
    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f
    private var z1 = 0f
    private var z2 = 0f

    fun configureLowPass(sampleRate: Float, freqHz: Float, q: Float = 0.7071f) {
        val w0 = (2.0 * PI * freqHz / sampleRate).toFloat()
        val cosW = cos(w0)
        val alpha = sin(w0) / (2f * q)
        val norm = 1f + alpha
        b0 = ((1f - cosW) * 0.5f) / norm
        b1 = (1f - cosW) / norm
        b2 = b0
        a1 = (-2f * cosW) / norm
        a2 = (1f - alpha) / norm
        reset()
    }

    fun configureHighPass(sampleRate: Float, freqHz: Float, q: Float = 0.7071f) {
        val w0 = (2.0 * PI * freqHz / sampleRate).toFloat()
        val cosW = cos(w0)
        val alpha = sin(w0) / (2f * q)
        val norm = 1f + alpha
        b0 = ((1f + cosW) * 0.5f) / norm
        b1 = -(1f + cosW) / norm
        b2 = b0
        a1 = (-2f * cosW) / norm
        a2 = (1f - alpha) / norm
        reset()
    }

    fun configureBandPass(sampleRate: Float, freqHz: Float, q: Float = 0.65f) {
        val w0 = (2.0 * PI * freqHz / sampleRate).toFloat()
        val cosW = cos(w0)
        val alpha = sin(w0) / (2f * q)
        val norm = 1f + alpha
        b0 = alpha / norm
        b1 = 0f
        b2 = -alpha / norm
        a1 = (-2f * cosW) / norm
        a2 = (1f - alpha) / norm
        reset()
    }

    fun reset() {
        z1 = 0f
        z2 = 0f
    }

    fun process(x: Float): Float {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }
}

/**
 * 100 Hz hop-based direct kick/snare transient peak detector and sustained sub-bass extractor.
 * Zero heap allocations per buffer call on the audio thread.
 */
internal class HapticBeatAnalyzer(sampleRate: Int) {
    private val rate = sampleRate.coerceAtLeast(8_000)
    private val rateFloat = rate.toFloat()
    private val hopSamples = (rate / HOP_RATE_HZ).coerceAtLeast(80)

    private val subLp1 = BiquadFilter().apply { configureLowPass(rateFloat, 85f, 0.7071f) }
    private val subLp2 = BiquadFilter().apply { configureLowPass(rateFloat, 85f, 0.7071f) }
    private val kickHp = BiquadFilter().apply { configureHighPass(rateFloat, 45f, 0.7071f) }
    private val kickLp = BiquadFilter().apply { configureLowPass(rateFloat, 125f, 0.7071f) }
    private val snareBp = BiquadFilter().apply { configureBandPass(rateFloat, minOf(2300f, rateFloat * 0.35f), 0.90f) }
    private val vocalBp = BiquadFilter().apply { configureBandPass(rateFloat, 850f, 0.70f) }

    private var hopCount = 0
    private var prevHopCount = 0
    private var sumTotalSq = 0.0
    private var sumSubSq = 0.0
    private var sumKickSq = 0.0
    private var prevSumKickSq = 0.0
    private var sumSnareSq = 0.0
    private var sumVocalSq = 0.0

    private var prevKickLog = 0f
    private var prev2KickLog = 0f
    private var prevSnareLog = 0f
    private var prev2SnareLog = 0f
    private var prevVocalLog = 0f

    private var kickSlow = 0f
    private var snareSlow = 0f
    private var kickMean = 0.02f
    private var kickDev = 0.02f
    private var kickPeakRef = 0.35f
    private var snareMean = 0.02f
    private var snareDev = 0.02f
    private var snarePeakRef = 0.30f

    private var pendingKind = 0 // 0 = none, 1 = kick, 2 = snare
    private var pendingNovelty = 0f
    private var pendingStrength = 0f
    private var pendingMediaUs = 0L
    private var pendingWaitHops = 0
    private var cooldownHops = 0
    private var lastBeatWasKick = true

    private var sustainedSubEnv = 0f
    private var subPeak = 0.12f
    private var bassEmitCounter = 0

    private val subAttackAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.095f))
    private val subReleaseAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.110f))
    private val subPeakDecay = exp(-1f / (HOP_RATE_HZ * 2.5f))
    private val kickSlowAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.11f))
    private val snareSlowAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.09f))
    private val statsAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 1.5f))
    private val peakRefDecay = exp(-1f / (HOP_RATE_HZ * 2.2f))

    fun reset() {
        subLp1.reset()
        subLp2.reset()
        kickHp.reset()
        kickLp.reset()
        snareBp.reset()
        vocalBp.reset()
        hopCount = 0
        prevHopCount = 0
        sumTotalSq = 0.0
        sumSubSq = 0.0
        sumKickSq = 0.0
        prevSumKickSq = 0.0
        sumSnareSq = 0.0
        sumVocalSq = 0.0
        prevKickLog = 0f
        prev2KickLog = 0f
        prevSnareLog = 0f
        prev2SnareLog = 0f
        prevVocalLog = 0f
        kickSlow = 0f
        snareSlow = 0f
        kickMean = 0.02f
        kickDev = 0.02f
        kickPeakRef = 0.35f
        snareMean = 0.02f
        snareDev = 0.02f
        snarePeakRef = 0.30f
        pendingKind = 0
        pendingNovelty = 0f
        pendingStrength = 0f
        pendingMediaUs = 0L
        pendingWaitHops = 0
        cooldownHops = 0
        lastBeatWasKick = true
        sustainedSubEnv = 0f
        subPeak = 0.12f
        bassEmitCounter = 0
    }

    fun analyzePcm16(
        buffer: ByteBuffer,
        channels: Int,
        bufferStartMediaUs: Long,
        mode: HapticMode,
        sensitivity: Float,
        onBeat: ((mediaTimeUs: Long, strength: Float, sharpness: Float, isKick: Boolean) -> Unit)?,
        onBass: ((mediaTimeUs: Long, bassLevel: Float) -> Unit)?,
    ) {
        if (channels <= 0 || !buffer.hasRemaining()) return
        val copy = buffer.duplicate().order(ByteOrder.nativeOrder())
        val frameBytes = channels * 2
        val totalFrames = copy.remaining() / frameBytes
        if (totalFrames <= 0) return

        val sens = sensitivity.coerceIn(0.1f, 1f)
        val basePos = copy.position()

        for (frameIndex in 0 until totalFrames) {
            val bytePos = basePos + frameIndex * frameBytes
            var mono = 0f
            for (ch in 0 until channels) {
                mono += copy.getShort(bytePos + ch * 2) / 32768f
            }
            mono /= channels

            val sub = subLp2.process(subLp1.process(mono))
            val kick = kickLp.process(kickHp.process(mono))
            val snare = snareBp.process(mono)
            val vocal = vocalBp.process(mono)

            sumTotalSq += (mono * mono).toDouble()
            sumSubSq += (sub * sub).toDouble()
            sumKickSq += (kick * kick).toDouble()
            sumSnareSq += (snare * snare).toDouble()
            sumVocalSq += (vocal * vocal).toDouble()
            hopCount++

            if (hopCount >= hopSamples) {
                val frameMediaUs = bufferStartMediaUs + frameIndex.toLong() * 1_000_000L / rate
                processHop(frameMediaUs, mode, sens, onBeat, onBass)
                prevSumKickSq = sumKickSq
                prevHopCount = hopCount
                sumTotalSq = 0.0
                sumSubSq = 0.0
                sumKickSq = 0.0
                sumSnareSq = 0.0
                sumVocalSq = 0.0
                hopCount = 0
            }
        }
    }

    private fun processHop(
        hopMediaUs: Long,
        mode: HapticMode,
        sens: Float,
        onBeat: ((Long, Float, Float, Boolean) -> Unit)?,
        onBass: ((Long, Float) -> Unit)?,
    ) {
        val invN = 1.0 / hopCount
        val totalRms = sqrt(sumTotalSq * invN).toFloat()
        val subRms = sqrt(sumSubSq * invN).toFloat()
        val kickRms = sqrt((sumKickSq + prevSumKickSq) / (hopCount + prevHopCount)).toFloat()
        val snareRms = sqrt(sumSnareSq * invN).toFloat()
        val vocalRms = sqrt(sumVocalSq * invN).toFloat()

        val kickLog = ln(1f + 35f * kickRms)
        val snareLog = ln(1f + 35f * snareRms)
        val vocalLog = ln(1f + 30f * vocalRms)

        val kickRise = if (kickLog > prevKickLog) kickLog - minOf(prevKickLog, prev2KickLog) else 0f
        val snareRise = if (snareLog > prevSnareLog) snareLog - minOf(prevSnareLog, prev2SnareLog) else 0f
        val vocalRise = maxOf(0f, vocalLog - prevVocalLog)

        val kickLift = maxOf(0f, kickLog - kickSlow)
        val snareLift = maxOf(0f, snareLog - snareSlow)

        val kickNoveltyRaw = minOf(kickRise, kickLift)
        val snareNoveltyRaw = minOf(snareRise, snareLift)

        prev2KickLog = prevKickLog
        prevKickLog = kickLog
        prev2SnareLog = prevSnareLog
        prevSnareLog = snareLog
        prevVocalLog = vocalLog
        kickSlow += (kickLog - kickSlow) * kickSlowAlpha
        snareSlow += (snareLog - snareSlow) * snareSlowAlpha

        val kickNovelty = if (totalRms < 0.022f || kickRms < 0.032f || kickRms < vocalRms * 0.42f) {
            0f
        } else {
            kickNoveltyRaw
        }
        val snareNovelty = if (
            totalRms < 0.022f ||
            snareRms < 0.022f ||
            vocalRms > snareRms * 2.5f ||
            (vocalRms > snareRms * 1.9f && vocalRise >= snareRise * 0.55f)
        ) {
            0f
        } else {
            snareNoveltyRaw
        }

        kickMean += (kickNovelty - kickMean) * statsAlpha
        kickDev += (abs(kickNovelty - kickMean) - kickDev) * statsAlpha
        kickPeakRef = maxOf(0.35f, maxOf(kickNovelty, kickPeakRef * peakRefDecay))

        snareMean += (snareNovelty - snareMean) * statsAlpha
        snareDev += (abs(snareNovelty - snareMean) - snareDev) * statsAlpha
        snarePeakRef = maxOf(0.30f, maxOf(snareNovelty, snarePeakRef * peakRefDecay))

        val kickStatThresh = kickMean + kickDev * (2.2f - sens * 1.0f) + 0.16f
        val kickFloorThresh = kickPeakRef * (0.48f - sens * 0.22f)
        val kickThresh = maxOf(kickStatThresh, kickFloorThresh)

        val snareStatThresh = snareMean + snareDev * (2.4f - sens * 1.0f) + 0.18f
        val snareFloorThresh = snarePeakRef * (0.52f - sens * 0.24f)
        val snareThresh = maxOf(snareStatThresh, snareFloorThresh)

        if (cooldownHops > 0) cooldownHops--

        if (mode != HapticMode.BASS) {
            val kickHit = kickNovelty > kickThresh
            val snareHit = snareNovelty > snareThresh
            val canKick = cooldownHops == 0 || (!lastBeatWasKick && cooldownHops <= 4)
            val canSnare = cooldownHops == 0

            val kickStrength = if (kickHit) {
                val norm = ((kickNovelty - kickMean) / maxOf(0.15f, kickThresh)).coerceIn(0f, 1.5f)
                (0.44f + norm * 0.42f).coerceIn(0.38f, 1f)
            } else {
                0f
            }
            val snareStrength = if (snareHit) {
                val norm = ((snareNovelty - snareMean) / maxOf(0.15f, snareThresh)).coerceIn(0f, 1.5f)
                (0.32f + norm * 0.36f).coerceIn(0.28f, 0.82f)
            } else {
                0f
            }

            if (pendingKind != 0) {
                if (kickHit && canKick && (pendingKind == 2 || kickNovelty > pendingNovelty)) {
                    pendingKind = 1
                    pendingNovelty = kickNovelty
                    pendingStrength = kickStrength
                    pendingMediaUs = hopMediaUs
                    pendingWaitHops = 1
                } else if (pendingKind == 2 && snareHit && canSnare && snareNovelty > pendingNovelty) {
                    pendingNovelty = snareNovelty
                    pendingStrength = snareStrength
                    pendingMediaUs = hopMediaUs
                    pendingWaitHops = 1
                } else {
                    pendingWaitHops--
                    val currentNovelty = if (pendingKind == 1) kickNovelty else snareNovelty
                    if (pendingWaitHops <= 0 || currentNovelty < pendingNovelty * 0.5f) {
                        val isKick = pendingKind == 1
                        onBeat?.invoke(pendingMediaUs, pendingStrength, if (isKick) 0.24f else 0.76f, isKick)
                        cooldownHops = if (isKick) 11 else 10
                        lastBeatWasKick = isKick
                        pendingKind = 0
                    }
                }
            } else {
                if (kickHit && canKick) {
                    pendingKind = 1
                    pendingNovelty = kickNovelty
                    pendingStrength = kickStrength
                    pendingMediaUs = hopMediaUs
                    pendingWaitHops = 2
                } else if (snareHit && canSnare) {
                    pendingKind = 2
                    pendingNovelty = snareNovelty
                    pendingStrength = snareStrength
                    pendingMediaUs = hopMediaUs
                    pendingWaitHops = 2
                }
            }
        } else {
            pendingKind = 0
        }

        if (mode != HapticMode.BEATS) {
            val targetSub = if (subRms < 0.028f || subRms < vocalRms * 0.22f) 0f else subRms
            val envAlpha = if (targetSub > sustainedSubEnv) subAttackAlpha else subReleaseAlpha
            sustainedSubEnv += (targetSub - sustainedSubEnv) * envAlpha
            subPeak = maxOf(0.12f, maxOf(targetSub, subPeak * subPeakDecay))

            bassEmitCounter++
            if (bassEmitCounter >= BASS_EMIT_HOPS) {
                bassEmitCounter = 0
                val norm = ((sustainedSubEnv - 0.022f) / maxOf(0.08f, subPeak * 0.65f)).coerceIn(0f, 1f)
                val bassLevel = (norm.pow(1.3f) * (0.75f + 0.35f * sens)).coerceIn(0f, 1f)
                onBass?.invoke(hopMediaUs, bassLevel)
            }
        }
    }

    private companion object {
        const val HOP_RATE_HZ = 100
        const val BASS_EMIT_HOPS = 3
    }
}

@OptIn(UnstableApi::class)
internal class AudioClockSink(delegate: AudioSink) : ForwardingAudioSink(delegate) {
    @Volatile var lastInputPresentationUs: Long = C.TIME_UNSET
        private set
    @Volatile private var audiblePositionUs: Long = AudioSink.CURRENT_POSITION_NOT_SET
    @Volatile private var audibleUptimeMs: Long = 0L
    @Volatile private var playbackSpeed: Float = 1f

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (presentationTimeUs != C.TIME_UNSET) {
            lastInputPresentationUs = presentationTimeUs
        }
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val pos = super.getCurrentPositionUs(sourceEnded)
        if (pos != AudioSink.CURRENT_POSITION_NOT_SET) {
            audiblePositionUs = pos
            audibleUptimeMs = SystemClock.uptimeMillis()
        }
        return pos
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        playbackSpeed = playbackParameters.speed.coerceIn(0.5f, 2f)
        super.setPlaybackParameters(playbackParameters)
    }

    override fun flush() {
        lastInputPresentationUs = C.TIME_UNSET
        audiblePositionUs = AudioSink.CURRENT_POSITION_NOT_SET
        super.flush()
    }

    override fun reset() {
        lastInputPresentationUs = C.TIME_UNSET
        audiblePositionUs = AudioSink.CURRENT_POSITION_NOT_SET
        super.reset()
    }

    fun audibleNowUs(nowMs: Long): Long {
        val pos = audiblePositionUs
        if (pos == AudioSink.CURRENT_POSITION_NOT_SET) return C.TIME_UNSET
        val elapsedMs = (nowMs - audibleUptimeMs).coerceIn(0L, 600L)
        return pos + (elapsedMs * 1000.0 * playbackSpeed).toLong()
    }
}

internal class MusicHaptics(context: Context) {
    private val appContext = context.applicationContext
    private val vibrator = resolveVibrator(appContext)
    private val hasVibrator = vibrator?.hasVibrator() == true
    private val hasAmplitude = hasVibrator && vibrator?.hasAmplitudeControl() == true
    private val supportsThud: Boolean
    private val supportsTick: Boolean
    private val supportsLowTick: Boolean
    private val supportsClick: Boolean

    private val thread = HandlerThread("tune-haptics", Process.THREAD_PRIORITY_MORE_FAVORABLE).apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var clockSink: AudioClockSink? = null

    private val ringLock = Any()
    private val beatMediaUs = LongArray(RING_CAPACITY)
    private val beatStrengths = FloatArray(RING_CAPACITY)
    private val beatSharpness = FloatArray(RING_CAPACITY)
    private val beatIsKick = BooleanArray(RING_CAPACITY)
    private var beatHead = 0
    private var beatCount = 0

    private val bassMediaUs = LongArray(RING_CAPACITY)
    private val bassLevels = FloatArray(RING_CAPACITY)
    private var bassHead = 0
    private var bassCount = 0

    @Volatile private var currentBassLevel = 0f
    @Volatile private var lastSampleUptimeMs = 0L

    @Volatile private var enabled = false
    @Volatile private var mode = HapticMode.COMBO
    @Volatile private var intensity = 0.65f
    @Volatile private var playing = false
    @Volatile private var tickerRunning = false

    private var lastBeatPlayedMs = 0L
    private var lastBassPlayedMs = 0L
    private var lastFallbackPulseMs = 0L

    init {
        var thud = false
        var tickSupport = false
        var lowTick = false
        var click = false
        if (hasVibrator && vibrator != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val supported = vibrator.arePrimitivesSupported(
                    VibrationEffect.Composition.PRIMITIVE_THUD,
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                )
                thud = supported.getOrElse(0) { false }
                tickSupport = supported.getOrElse(1) { false }
                lowTick = supported.getOrElse(2) { false }
                click = supported.getOrElse(3) { false }
            } catch (_: Throwable) {
            }
        }
        supportsThud = thud
        supportsTick = tickSupport
        supportsLowTick = lowTick
        supportsClick = click
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!tickerRunning) return
            step(SystemClock.uptimeMillis())
            if (tickerRunning) handler.postDelayed(this, TICK_MS)
        }
    }

    @OptIn(UnstableApi::class)
    fun attachClock(sink: AudioClockSink) {
        clockSink = sink
    }

    fun update(tuning: PcmTuning) {
        enabled = tuning.haptics && hasVibrator
        mode = tuning.hapticsMode
        intensity = tuning.hapticsIntensity.coerceIn(0.1f, 1f)
        handler.post {
            syncTicker()
            if (!enabled) clearAndCancel()
        }
    }

    fun setPlaying(active: Boolean) {
        playing = active
        handler.post {
            syncTicker()
            if (!active) clearAndCancel()
        }
    }

    fun flush() {
        synchronized(ringLock) {
            beatHead = 0
            beatCount = 0
            bassHead = 0
            bassCount = 0
        }
        currentBassLevel = 0f
        lastSampleUptimeMs = 0L
        handler.post {
            cancelVibrator()
        }
    }

    fun onBeat(mediaTimeUs: Long, strength: Float, sharpness: Float, isKick: Boolean) {
        if (!enabled || !playing || strength <= 0f) return
        lastSampleUptimeMs = SystemClock.uptimeMillis()
        synchronized(ringLock) {
            val tail = if (beatCount < RING_CAPACITY) {
                (beatHead + beatCount++) % RING_CAPACITY
            } else {
                val slot = beatHead
                beatHead = (beatHead + 1) % RING_CAPACITY
                slot
            }
            beatMediaUs[tail] = mediaTimeUs
            beatStrengths[tail] = strength
            beatSharpness[tail] = sharpness
            beatIsKick[tail] = isKick
        }
    }

    fun onBass(mediaTimeUs: Long, bassLevel: Float) {
        if (!enabled || !playing) return
        lastSampleUptimeMs = SystemClock.uptimeMillis()
        synchronized(ringLock) {
            val tail = if (bassCount < RING_CAPACITY) {
                (bassHead + bassCount++) % RING_CAPACITY
            } else {
                val slot = bassHead
                bassHead = (bassHead + 1) % RING_CAPACITY
                slot
            }
            bassMediaUs[tail] = mediaTimeUs
            bassLevels[tail] = bassLevel
        }
    }

    fun release() {
        tickerRunning = false
        handler.removeCallbacksAndMessages(null)
        clearAndCancel()
        thread.quitSafely()
    }

    private fun syncTicker() {
        val shouldRun = enabled && playing && hasVibrator
        if (shouldRun && !tickerRunning) {
            tickerRunning = true
            handler.removeCallbacks(tick)
            handler.post(tick)
        } else if (!shouldRun && tickerRunning) {
            tickerRunning = false
            handler.removeCallbacks(tick)
        }
    }

    private fun clearAndCancel() {
        synchronized(ringLock) {
            beatHead = 0
            beatCount = 0
            bassHead = 0
            bassCount = 0
        }
        currentBassLevel = 0f
        lastSampleUptimeMs = 0L
        cancelVibrator()
    }

    @OptIn(UnstableApi::class)
    private fun step(now: Long) {
        if (!enabled || !playing) return
        val audibleUs = clockSink?.audibleNowUs(now) ?: C.TIME_UNSET
        if (audibleUs == C.TIME_UNSET) return

        var dueStrength = 0f
        var dueIsKick = true

        synchronized(ringLock) {
            while (beatCount > 0) {
                val eventUs = beatMediaUs[beatHead]
                if (eventUs > audibleUs + LEAD_WINDOW_US) break
                val strength = beatStrengths[beatHead]
                val isKick = beatIsKick[beatHead]
                beatHead = (beatHead + 1) % RING_CAPACITY
                beatCount--
                if (audibleUs - eventUs <= STALE_WINDOW_US &&
                    (dueStrength == 0f || (isKick && !dueIsKick) || (isKick == dueIsKick && strength >= dueStrength))
                ) {
                    dueStrength = strength
                    dueIsKick = isKick
                }
            }
            while (bassCount > 0) {
                val sampleUs = bassMediaUs[bassHead]
                if (sampleUs > audibleUs + BASS_LEAD_US) break
                currentBassLevel = bassLevels[bassHead]
                bassHead = (bassHead + 1) % RING_CAPACITY
                bassCount--
            }
        }

        if (dueStrength > 0f && mode != HapticMode.BASS) {
            playBeat(dueStrength, dueIsKick, intensity, now)
            return
        }

        val currentMode = mode
        val bass = currentBassLevel
        if (currentMode != HapticMode.BEATS &&
            now - lastBeatPlayedMs >= 80L &&
            now - lastBassPlayedMs >= 45L &&
            now - lastSampleUptimeMs < 350L &&
            bass > 0.20f
        ) {
            playBass(bass, currentMode, intensity, now)
        }
    }

    private fun playBeat(strength: Float, isKick: Boolean, userIntensity: Float, now: Long) {
        val scaled = (strength * userIntensity).coerceIn(0.10f, 1f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val primitive = when {
                isKick && supportsThud -> VibrationEffect.Composition.PRIMITIVE_THUD
                !isKick && supportsTick -> VibrationEffect.Composition.PRIMITIVE_TICK
                !isKick && supportsClick -> VibrationEffect.Composition.PRIMITIVE_CLICK
                !isKick && supportsLowTick -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                isKick && supportsLowTick -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                else -> -1
            }
            if (primitive != -1) {
                val pScale = if (isKick) scaled else (scaled * 0.88f).coerceIn(0.10f, 1f)
                vibrate(VibrationEffect.startComposition().addPrimitive(primitive, pScale).compose())
                lastBeatPlayedMs = now
                return
            }
        }

        if (hasAmplitude) {
            val amp = (scaled * 255f).roundToInt().coerceIn(28, 255)
            val effect = if (isKick) {
                VibrationEffect.createOneShot(20L, amp)
            } else {
                VibrationEffect.createOneShot(12L, (amp * 0.85f).roundToInt().coerceIn(22, 255))
            }
            vibrate(effect)
            lastBeatPlayedMs = now
        } else if (now - lastFallbackPulseMs >= 160L) {
            vibrate(VibrationEffect.createOneShot(if (isKick) 18L else 12L, VibrationEffect.DEFAULT_AMPLITUDE))
            lastFallbackPulseMs = now
            lastBeatPlayedMs = now
        }
    }

    private fun playBass(bassLevel: Float, currentMode: HapticMode, userIntensity: Float, now: Long) {
        if (hasAmplitude) {
            val maxAmp = if (currentMode == HapticMode.COMBO) 125f else 180f
            val amp = (bassLevel * userIntensity * maxAmp).roundToInt().coerceIn(16, 190)
            vibrate(VibrationEffect.createOneShot(45L, amp))
            lastBassPlayedMs = now
        } else if (currentMode == HapticMode.BASS && bassLevel * userIntensity > 0.55f && now - lastFallbackPulseMs >= 200L) {
            vibrate(VibrationEffect.createOneShot(18L, VibrationEffect.DEFAULT_AMPLITUDE))
            lastFallbackPulseMs = now
            lastBassPlayedMs = now
        }
    }

    private fun vibrate(effect: VibrationEffect) {
        val activeVibrator = vibrator ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_MEDIA)
                    .build()
                activeVibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                val attrs = PlatformAudioAttributes.Builder()
                    .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                    .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                @Suppress("DEPRECATION")
                activeVibrator.vibrate(effect, attrs)
            }
        } catch (_: Throwable) {
        }
    }

    private fun cancelVibrator() {
        try {
            vibrator?.cancel()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val RING_CAPACITY = 256
        private const val TICK_MS = 8L
        private const val LEAD_WINDOW_US = 20_000L
        private const val BASS_LEAD_US = 15_000L
        private const val STALE_WINDOW_US = 120_000L

        fun isSupported(context: Context): Boolean =
            resolveVibrator(context.applicationContext)?.hasVibrator() == true

        private fun resolveVibrator(context: Context): Vibrator? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            }
    }
}
