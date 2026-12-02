package music.tune.android

import android.content.Context
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class HapticMode(val id: Int, val title: String, val description: String) {
    COMBO(0, "Ритм и бас", "Чёткие акценты на ударах бочки и мягкий отклик в такт глубокому басу."),
    BEATS(1, "Только биты", "Короткие точные импульсы на ритмических акцентах и ударах."),
    BASS(2, "Глубокий бас", "Плавная тактильная волна, повторяющая насыщенность низких частот.");

    companion object {
        fun fromId(id: Int) = entries.firstOrNull { it.id == id } ?: COMBO
    }
}

internal data class HapticFrame(
    val beatStrength: Float,
    val beatSharpness: Float,
    val bassLevel: Float,
)

/**
 * Zero-allocation PCM beat and bass envelope analyzer called from the audio processor thread.
 */
internal class HapticBeatAnalyzer(sampleRate: Int) {
    private val effectiveRate = (sampleRate.coerceAtLeast(8_000) / STRIDE).toFloat()
    private val bassAlpha = minOf(.5f, (2.0 * PI * 120.0 / effectiveRate).toFloat())
    private val midAlpha = minOf(.5f, (2.0 * PI * 260.0 / effectiveRate).toFloat())
    private val fastBassAttack = 1f - exp(-1f / (effectiveRate * .003f))
    private val fastBassRelease = 1f - exp(-1f / (effectiveRate * .042f))
    private val slowBassAlpha = 1f - exp(-1f / (effectiveRate * .36f))
    private val fastPunchAttack = 1f - exp(-1f / (effectiveRate * .003f))
    private val fastPunchRelease = 1f - exp(-1f / (effectiveRate * .035f))
    private val slowPunchAlpha = 1f - exp(-1f / (effectiveRate * .32f))
    private val peakDecay = exp(-1f / (effectiveRate * 2.5f))
    private val minBeatGap = (effectiveRate * .145f).toInt().coerceAtLeast(1)

    private var lp1 = 0f
    private var lp2 = 0f
    private var midLp = 0f
    private var fastBass = 0f
    private var slowBass = .015f
    private var fastPunch = 0f
    private var slowPunch = .015f
    private var bassPeak = .14f
    private var beatCooldown = 0

    fun reset() {
        lp1 = 0f
        lp2 = 0f
        midLp = 0f
        fastBass = 0f
        slowBass = .015f
        fastPunch = 0f
        slowPunch = .015f
        bassPeak = .14f
        beatCooldown = 0
    }

    fun analyzePcm16(buffer: ByteBuffer, channels: Int, mode: HapticMode, sensitivity: Float): HapticFrame {
        if (channels <= 0 || !buffer.hasRemaining()) return HapticFrame(0f, 0f, 0f)
        val copy = buffer.duplicate().order(ByteOrder.nativeOrder())
        val frameBytes = channels * 2
        val totalFrames = copy.remaining() / frameBytes
        if (totalFrames <= 0) return HapticFrame(0f, 0f, 0f)

        val sens = sensitivity.coerceIn(.1f, 1f)
        val bassThreshold = 1.85f - sens * .60f
        val punchThreshold = 2.05f - sens * .65f

        var peakBeatStrength = 0f
        var peakBeatSharpness = 0f
        var bassSq = 0.0
        var count = 0
        var frameIndex = 0

        while (frameIndex < totalFrames) {
            val bytePos = copy.position() + frameIndex * frameBytes
            var mono = 0f
            for (ch in 0 until channels) {
                mono += copy.getShort(bytePos + ch * 2) / 32768f
            }
            mono /= channels

            lp1 += (mono - lp1) * bassAlpha
            lp2 += (lp1 - lp2) * bassAlpha
            midLp += (mono - midLp) * midAlpha

            val subBass = abs(lp2)
            val punch = abs(midLp - lp2)

            fastBass += (subBass - fastBass) * (if (subBass > fastBass) fastBassAttack else fastBassRelease)
            slowBass += (subBass - slowBass) * slowBassAlpha
            fastPunch += (punch - fastPunch) * (if (punch > fastPunch) fastPunchAttack else fastPunchRelease)
            slowPunch += (punch - slowPunch) * slowPunchAlpha

            bassPeak = maxOf(.14f, maxOf(subBass, bassPeak * peakDecay))
            bassSq += (lp2 * lp2).toDouble()
            count++

            if (beatCooldown > 0) {
                beatCooldown -= 1
            } else if (mode != HapticMode.BASS) {
                if (fastBass > .022f && fastBass > slowBass * bassThreshold) {
                    val ratio = fastBass / maxOf(.010f, slowBass)
                    val gate = (fastBass * 5.5f).coerceIn(.25f, 1f)
                    val strength = (((ratio - bassThreshold) * 1.35f + .35f).coerceIn(.2f, 1f)) * gate
                    if (strength > peakBeatStrength) {
                        peakBeatStrength = strength
                        peakBeatSharpness = .22f + .12f * strength
                    }
                    beatCooldown = minBeatGap
                } else if (fastPunch > .028f && fastPunch > slowPunch * punchThreshold) {
                    val punchRatio = fastPunch / maxOf(.010f, slowPunch)
                    val gate = (fastPunch * 4.5f).coerceIn(.25f, 1f)
                    val strength = (((punchRatio - punchThreshold) * 1.15f + .25f).coerceIn(.18f, .85f)) * gate
                    if (strength > peakBeatStrength) {
                        peakBeatStrength = strength
                        peakBeatSharpness = .72f
                    }
                    beatCooldown = minBeatGap
                }
            }
            frameIndex += STRIDE
        }

        if (count == 0) return HapticFrame(0f, 0f, 0f)
        val bassRms = sqrt(bassSq / count).toFloat()
        val normalized = ((bassRms - .022f) / maxOf(.08f, bassPeak * .65f)).coerceIn(0f, 1f)
        val bassLevel = (normalized.pow(1.35f) * (.75f + .35f * sens)).coerceIn(0f, 1f)

        return HapticFrame(
            beatStrength = if (mode == HapticMode.BASS) 0f else peakBeatStrength,
            beatSharpness = peakBeatSharpness,
            bassLevel = if (mode == HapticMode.BEATS) 0f else bassLevel,
        )
    }

    private companion object {
        const val STRIDE = 2
    }
}

internal class MusicHaptics(context: Context) {
    private val appContext = context.applicationContext
    private val vibrator = resolveVibrator(appContext)
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val hasVibrator = vibrator?.hasVibrator() == true
    private val hasAmplitude = hasVibrator && vibrator?.hasAmplitudeControl() == true
    private val supportsThud: Boolean
    private val supportsLowTick: Boolean
    private val supportsClick: Boolean

    private val thread = HandlerThread("tune-haptics", Process.THREAD_PRIORITY_MORE_FAVORABLE).apply { start() }
    private val handler = Handler(thread.looper)

    private val ringLock = Any()
    private val beatTimesMs = LongArray(RING_CAPACITY)
    private val beatStrengths = FloatArray(RING_CAPACITY)
    private val beatSharpness = FloatArray(RING_CAPACITY)
    private var ringHead = 0
    private var ringCount = 0

    @Volatile private var latestBassLevel = 0f
    @Volatile private var lastSampleMs = 0L

    @Volatile private var enabled = false
    @Volatile private var mode = HapticMode.COMBO
    @Volatile private var intensity = .65f
    @Volatile private var playing = false
    @Volatile private var tickerRunning = false

    private var cachedDelayMs = WIRED_OUTPUT_DELAY_MS
    private var lastRouteCheckMs = 0L
    private var lastBeatPlayedMs = 0L
    private var lastBassPlayedMs = 0L
    private var lastFallbackPulseMs = 0L

    init {
        var thud = false
        var lowTick = false
        var click = false
        if (hasVibrator && vibrator != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val supported = vibrator.arePrimitivesSupported(
                    VibrationEffect.Composition.PRIMITIVE_THUD,
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                )
                thud = supported.getOrElse(0) { false }
                lowTick = supported.getOrElse(1) { false }
                click = supported.getOrElse(2) { false }
            } catch (_: Throwable) {
            }
        }
        supportsThud = thud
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

    fun update(tuning: PcmTuning) {
        enabled = tuning.haptics && hasVibrator
        mode = tuning.hapticsMode
        intensity = tuning.hapticsIntensity.coerceIn(.1f, 1f)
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
            ringHead = 0
            ringCount = 0
        }
        latestBassLevel = 0f
        lastSampleMs = 0L
        handler.post {
            cancelVibrator()
        }
    }

    fun onFrame(frame: HapticFrame) {
        if (!enabled || !playing) return
        val now = SystemClock.uptimeMillis()
        latestBassLevel = frame.bassLevel
        lastSampleMs = now
        if (frame.beatStrength > 0f) {
            val dueAt = now + outputDelayMs(now)
            synchronized(ringLock) {
                val tail = if (ringCount < RING_CAPACITY) {
                    (ringHead + ringCount++).rem(RING_CAPACITY)
                } else {
                    val slot = ringHead
                    ringHead = (ringHead + 1).rem(RING_CAPACITY)
                    slot
                }
                beatTimesMs[tail] = dueAt
                beatStrengths[tail] = frame.beatStrength
                beatSharpness[tail] = frame.beatSharpness
            }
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
            ringHead = 0
            ringCount = 0
        }
        latestBassLevel = 0f
        lastSampleMs = 0L
        cancelVibrator()
    }

    private fun step(now: Long) {
        if (!enabled || !playing) return
        var dueStrength = 0f
        var dueSharpness = 0f
        synchronized(ringLock) {
            while (ringCount > 0) {
                val time = beatTimesMs[ringHead]
                if (time > now) break
                val strength = beatStrengths[ringHead]
                val sharpness = beatSharpness[ringHead]
                ringHead = (ringHead + 1).rem(RING_CAPACITY)
                ringCount--
                if (now - time <= STALE_BEAT_MS && strength >= dueStrength) {
                    dueStrength = strength
                    dueSharpness = sharpness
                }
            }
        }

        if (dueStrength > 0f) {
            playBeat(dueStrength, dueSharpness, intensity, now)
            return
        }

        val currentMode = mode
        val bass = latestBassLevel
        if (currentMode != HapticMode.BEATS &&
            now - lastBeatPlayedMs >= 70L &&
            now - lastBassPlayedMs >= 50L &&
            now - lastSampleMs < 250L &&
            bass > .16f
        ) {
            playBass(bass, intensity, now)
        }
    }

    private fun playBeat(strength: Float, sharpness: Float, userIntensity: Float, now: Long) {
        val scaled = (strength * userIntensity).coerceIn(.08f, 1f)
        val isKick = sharpness < .5f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val primitive = when {
                isKick && supportsThud -> VibrationEffect.Composition.PRIMITIVE_THUD
                !isKick && supportsLowTick -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                !isKick && supportsClick -> VibrationEffect.Composition.PRIMITIVE_CLICK
                isKick && supportsLowTick -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                else -> -1
            }
            if (primitive != -1) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(primitive, scaled)
                    .compose()
                vibrate(effect)
                lastBeatPlayedMs = now
                return
            }
        }

        if (hasAmplitude) {
            val amp = (scaled * 255f).roundToInt().coerceIn(28, 255)
            val effect = if (isKick) {
                val tail = (amp * .45f).roundToInt().coerceIn(1, 255)
                VibrationEffect.createWaveform(longArrayOf(16L, 26L), intArrayOf(amp, tail), -1)
            } else {
                VibrationEffect.createOneShot(18L, amp)
            }
            vibrate(effect)
            lastBeatPlayedMs = now
        } else if (now - lastFallbackPulseMs >= 180L) {
            vibrate(VibrationEffect.createOneShot(if (isKick) 32L else 18L, VibrationEffect.DEFAULT_AMPLITUDE))
            lastFallbackPulseMs = now
            lastBeatPlayedMs = now
        }
    }

    private fun playBass(bassLevel: Float, userIntensity: Float, now: Long) {
        if (hasAmplitude) {
            val amp = (bassLevel * userIntensity * 175f).roundToInt().coerceIn(18, 195)
            vibrate(VibrationEffect.createOneShot(55L, amp))
            lastBassPlayedMs = now
        } else if (bassLevel * userIntensity > .50f && now - lastFallbackPulseMs >= 180L) {
            vibrate(VibrationEffect.createOneShot(20L, VibrationEffect.DEFAULT_AMPLITUDE))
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

    private fun outputDelayMs(now: Long): Long {
        if (now - lastRouteCheckMs >= ROUTE_REFRESH_MS) {
            lastRouteCheckMs = now
            val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            val bluetooth = devices.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
            cachedDelayMs = if (bluetooth) BLUETOOTH_OUTPUT_DELAY_MS else WIRED_OUTPUT_DELAY_MS
        }
        return cachedDelayMs
    }

    companion object {
        private const val RING_CAPACITY = 8
        private const val TICK_MS = 25L
        private const val STALE_BEAT_MS = 140L
        private const val ROUTE_REFRESH_MS = 2_000L
        private const val WIRED_OUTPUT_DELAY_MS = 90L
        private const val BLUETOOTH_OUTPUT_DELAY_MS = 155L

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
