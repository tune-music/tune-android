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
import kotlin.math.tanh

internal enum class HapticMode(val id: Int, val title: String, val description: String) {
    FULL(3, "Весь трек", "Полная динамика трека: вокал, инструменты, бас и ударные с передачей тембра и акцентов."),
    COMBO(0, "Ритм и бас", "Живая тактильная текстура ударных с акцентами и плавная волна глубокого баса."),
    BEATS(1, "Только ритм", "Плавная тактильная текстура барабанов с чёткими акцентами без реакции на вокал и гитары."),
    BASS(2, "Глубокий бас", "Плавная тактильная волна только на низких частотах без реакции на вокал.");

    companion object {
        fun fromId(id: Int) = entries.firstOrNull { it.id == id } ?: FULL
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
 * 100 Hz 23-band causal HPSS + Log-SuperFlux percussive onset & continuous tactile texture detector
 * combined with a sustained sub-bass extractor. Zero heap allocations per buffer call on the audio thread.
 */
internal class HapticBeatAnalyzer(sampleRate: Int) {
    private val rate = sampleRate.coerceAtLeast(8_000)
    private val rateFloat = rate.toFloat()
    private val hopSamples = (rate / HOP_RATE_HZ).coerceAtLeast(80)
    private val fftCenterOffsetUs = (FFT_SIZE / 2).toLong() * 1_000_000L / rate

    private val subLp1 = BiquadFilter().apply { configureLowPass(rateFloat, 85f, 0.7071f) }
    private val subLp2 = BiquadFilter().apply { configureLowPass(rateFloat, 85f, 0.7071f) }
    private val vocalBp = BiquadFilter().apply { configureBandPass(rateFloat, 850f, 0.70f) }

    private val fftRing = FloatArray(FFT_SIZE)
    private var fftRingPos = 0
    private val hannWindow = FloatArray(FFT_SIZE)
    private val bitRev = IntArray(FFT_SIZE)
    private val cosTable = FloatArray(FFT_HALF)
    private val sinTable = FloatArray(FFT_HALF)
    private val fftRe = FloatArray(FFT_SIZE)
    private val fftIm = FloatArray(FFT_SIZE)

    private val bandLo = IntArray(NUM_BANDS)
    private val bandHi = IntArray(NUM_BANDS)
    private val bandSharpTable = FloatArray(NUM_BANDS)
    private val bandPitchWeight = FloatArray(NUM_BANDS)
    private val bandRms = FloatArray(NUM_BANDS)
    private val bandLog = FloatArray(NUM_BANDS)
    private val fullPrevLog = FloatArray(NUM_BANDS)
    private val prevBandLog1 = FloatArray(NUM_BANDS)
    private val prevBandLog2 = FloatArray(NUM_BANDS)
    private val bandHist = FloatArray(NUM_BANDS * H_WIN)
    private val bandMed = FloatArray(NUM_BANDS)
    private val medianScratch = FloatArray(H_WIN)
    private var bandHistIdx = 0
    private var bandHistFilled = 0
    private val bandFlux = FloatArray(NUM_BANDS)

    private val onsetHistory = FloatArray(ONSET_HISTORY_LEN)
    private var historyIndex = 0
    private var historyFilled = 0
    private var hopCounter = 0

    private var hopCount = 0
    private var sumTotalSq = 0.0
    private var sumSubSq = 0.0
    private var sumVocalSq = 0.0

    private var kickMean = 0.015f
    private var kickDev = 0.015f
    private var kickPeakRef = 0.28f
    private var snareMean = 0.010f
    private var snareDev = 0.010f
    private var snarePeakRef = 0.14f

    private var beatPeriod = 50f
    private var beatPhase = 0f
    private var tempoConfidence = 0f

    private var pendingKind = 0 // 0 = none, 1 = kick, 2 = snare
    private var pendingScore = 0f
    private var pendingStrength = 0f
    private var pendingMediaUs = 0L
    private var pendingWaitHops = 0
    private var cooldownHops = 0
    private var lastBeatWasKick = true

    private var sustainedSubEnv = 0f
    private var subPeak = 0.12f
    private var kickTexEnv = 0f
    private var snareTexEnv = 0f
    private var shimmerTexEnv = 0f
    private var recentDrumHops = 0
    private var shimmerGrooveHops = 0
    private var texPeakRef = 0.30f
    private var texSharpSmooth = 0.22f
    private var fullFastEnv = 0f
    private var fullMedEnv = 0f
    private var fullLongRms = 0.12f
    private var fullPeakRms = 0.18f
    private var fullLevelSmooth = 0f
    private var fullSharpSmooth = 0.30f
    private var fullSharpMean = 0.35f
    private var fullSharpDev = 0.10f
    private var textureEmitCounter = 0

    private val subAttackAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.095f))
    private val subReleaseAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.110f))
    private val subPeakDecay = exp(-1f / (HOP_RATE_HZ * 2.5f))
    private val kickTexDecay = exp(-1f / (HOP_RATE_HZ * 0.080f))
    private val snareTexDecay = exp(-1f / (HOP_RATE_HZ * 0.055f))
    private val shimmerDecay = exp(-1f / (HOP_RATE_HZ * 0.032f))
    private val texPeakDecay = exp(-1f / (HOP_RATE_HZ * 2.4f))
    private val texSharpAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.024f))
    private val fullFastAttack = 1f - exp(-1f / (HOP_RATE_HZ * 0.015f))
    private val fullFastRelease = 1f - exp(-1f / (HOP_RATE_HZ * 0.065f))
    private val fullMedAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.35f))
    private val fullLongAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 3.5f))
    private val fullPeakDecay = exp(-1f / (HOP_RATE_HZ * 4.0f))
    private val fullOutAttack = 1f - exp(-1f / (HOP_RATE_HZ * 0.016f))
    private val fullOutRelease = 1f - exp(-1f / (HOP_RATE_HZ * 0.065f))
    private val fullSharpAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 0.014f))
    private val fullSharpStatsAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 3.0f))
    private val statsAlpha = 1f - exp(-1f / (HOP_RATE_HZ * 1.5f))
    private val peakRefDecay = exp(-1f / (HOP_RATE_HZ * 2.6f))

    init {
        for (i in 0 until FFT_SIZE) {
            hannWindow[i] = (0.5 * (1.0 - cos(2.0 * PI * i / FFT_SIZE))).toFloat()
            var r = 0
            var x = i
            for (b in 0 until FFT_LOG2) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = r
        }
        for (k in 0 until FFT_HALF) {
            val angle = -2.0 * PI * k / FFT_SIZE
            cosTable[k] = cos(angle).toFloat()
            sinTable[k] = sin(angle).toFloat()
        }
        val binHz = rateFloat / FFT_SIZE
        for (b in 0 until NUM_BANDS) {
            val lo = (BAND_EDGES[b] / binHz).roundToInt().coerceIn(1, FFT_HALF - 1)
            val hi = maxOf(lo, ((BAND_EDGES[b + 1] / binHz).roundToInt() - 1).coerceIn(1, FFT_HALF - 1))
            bandLo[b] = lo
            bandHi[b] = hi
            val u = b.toFloat() / (NUM_BANDS - 1)
            bandSharpTable[b] = 0.02f + 0.96f * u.pow(0.82f)
            // Compensate music's 1/f spectral tilt so vocals/melodies aren't drowned by bass without letting hiss dominate.
            bandPitchWeight[b] = if (b <= 20) 0.55f + 1.15f * u.pow(0.65f) else 0.75f
        }
    }

    fun reset() {
        subLp1.reset()
        subLp2.reset()
        vocalBp.reset()
        fftRing.fill(0f)
        fftRingPos = 0
        prevBandLog1.fill(0f)
        prevBandLog2.fill(0f)
        fullPrevLog.fill(0f)
        bandHist.fill(0f)
        bandMed.fill(0f)
        medianScratch.fill(0f)
        bandHistIdx = 0
        bandHistFilled = 0
        onsetHistory.fill(0f)
        historyIndex = 0
        historyFilled = 0
        hopCounter = 0
        hopCount = 0
        sumTotalSq = 0.0
        sumSubSq = 0.0
        sumVocalSq = 0.0
        kickMean = 0.015f
        kickDev = 0.015f
        kickPeakRef = 0.28f
        snareMean = 0.010f
        snareDev = 0.010f
        snarePeakRef = 0.14f
        beatPeriod = 50f
        beatPhase = 0f
        tempoConfidence = 0f
        pendingKind = 0
        pendingScore = 0f
        pendingStrength = 0f
        pendingMediaUs = 0L
        pendingWaitHops = 0
        cooldownHops = 0
        lastBeatWasKick = true
        sustainedSubEnv = 0f
        subPeak = 0.12f
        kickTexEnv = 0f
        snareTexEnv = 0f
        shimmerTexEnv = 0f
        recentDrumHops = 0
        shimmerGrooveHops = 0
        texPeakRef = 0.30f
        texSharpSmooth = 0.22f
        fullFastEnv = 0f
        fullMedEnv = 0f
        fullLongRms = 0.12f
        fullPeakRms = 0.18f
        fullLevelSmooth = 0f
        fullSharpSmooth = 0.30f
        fullSharpMean = 0.35f
        fullSharpDev = 0.10f
        textureEmitCounter = 0
    }

    fun analyzePcm16(
        buffer: ByteBuffer,
        channels: Int,
        bufferStartMediaUs: Long,
        mode: HapticMode,
        sensitivity: Float,
        onBeat: ((mediaTimeUs: Long, strength: Float, sharpness: Float, isKick: Boolean) -> Unit)?,
        onTexture: ((mediaTimeUs: Long, level: Float, sharpness: Float) -> Unit)?,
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

            fftRing[fftRingPos] = mono
            fftRingPos = (fftRingPos + 1) and FFT_MASK

            val sub = subLp2.process(subLp1.process(mono))
            val vocal = vocalBp.process(mono)

            sumTotalSq += (mono * mono).toDouble()
            sumSubSq += (sub * sub).toDouble()
            sumVocalSq += (vocal * vocal).toDouble()
            hopCount++

            if (hopCount >= hopSamples) {
                val frameMediaUs = bufferStartMediaUs + frameIndex.toLong() * 1_000_000L / rate
                processHop(frameMediaUs, mode, sens, onBeat, onTexture)
                sumTotalSq = 0.0
                sumSubSq = 0.0
                sumVocalSq = 0.0
                hopCount = 0
            }
        }
    }

    private fun computeFft() {
        for (i in 0 until FFT_SIZE) {
            val srcIdx = (fftRingPos + i) and FFT_MASK
            val rev = bitRev[i]
            fftRe[rev] = fftRing[srcIdx] * hannWindow[i]
            fftIm[rev] = 0f
        }
        var size = 2
        while (size <= FFT_SIZE) {
            val half = size ushr 1
            val step = FFT_SIZE / size
            var start = 0
            while (start < FFT_SIZE) {
                for (k in 0 until half) {
                    val twIdx = k * step
                    val wr = cosTable[twIdx]
                    val wi = sinTable[twIdx]
                    val idx1 = start + k
                    val idx2 = idx1 + half
                    val ur = fftRe[idx1]
                    val ui = fftIm[idx1]
                    val vr = fftRe[idx2]
                    val vi = fftIm[idx2]
                    val tr = wr * vr - wi * vi
                    val ti = wr * vi + wi * vr
                    fftRe[idx1] = ur + tr
                    fftIm[idx1] = ui + ti
                    fftRe[idx2] = ur - tr
                    fftIm[idx2] = ui - ti
                }
                start += size
            }
            size = size shl 1
        }
    }

    private fun processHop(
        hopMediaUs: Long,
        mode: HapticMode,
        sens: Float,
        onBeat: ((Long, Float, Float, Boolean) -> Unit)?,
        onTexture: ((Long, Float, Float) -> Unit)?,
    ) {
        val invN = 1.0 / hopCount
        val totalRms = sqrt(sumTotalSq * invN).toFloat()
        val subRms = sqrt(sumSubSq * invN).toFloat()
        val vocalBpRms = sqrt(sumVocalSq * invN).toFloat()
        val fftMediaUs = maxOf(0L, hopMediaUs - fftCenterOffsetUs)

        var kickNovelty = 0f
        var snareNovelty = 0f
        var shimmerFlux = 0f

        if (mode != HapticMode.BASS) {
            if (recentDrumHops > 0) recentDrumHops--
            if (shimmerGrooveHops > 0) shimmerGrooveHops--
            computeFft()

            val magScale = 2f / FFT_SIZE
            for (b in 0 until NUM_BANDS) {
                var sq = 0f
                for (k in bandLo[b]..bandHi[b]) {
                    val re = fftRe[k]
                    val im = fftIm[k]
                    sq += re * re + im * im
                }
                val r = sqrt(sq) * magScale
                bandRms[b] = r
                bandLog[b] = ln(1f + 25f * r)
            }

            // Causal HPSS temporal median harmonic floor per band (no heap allocations)
            val hCount = minOf(H_WIN, bandHistFilled + 1)
            for (b in 0 until NUM_BANDS) {
                val base = b * H_WIN
                bandHist[base + bandHistIdx] = bandLog[b]
                for (k in 0 until hCount) {
                    val v = bandHist[base + k]
                    var p = k
                    while (p > 0 && medianScratch[p - 1] > v) {
                        medianScratch[p] = medianScratch[p - 1]
                        p--
                    }
                    medianScratch[p] = v
                }
                bandMed[b] = medianScratch[hCount ushr 1]
            }
            bandHistIdx = (bandHistIdx + 1) % H_WIN
            if (bandHistFilled < H_WIN) bandHistFilled++

            for (b in 0 until NUM_BANDS) {
                val b0 = maxOf(0, b - 1)
                val b1 = minOf(NUM_BANDS - 1, b + 1)
                var refShort = 0f
                var refHarm = 0f
                for (nb in b0..b1) {
                    val p1 = prevBandLog1[nb]
                    val p2 = prevBandLog2[nb]
                    val hm = bandMed[nb]
                    if (p1 > refShort) refShort = p1
                    if (p2 > refShort) refShort = p2
                    if (hm > refHarm) refHarm = hm
                }
                val cur = bandLog[b]
                val rise = maxOf(0f, cur - refShort)
                val lift = maxOf(0f, cur - refHarm * 1.03f)
                bandFlux[b] = minOf(rise, lift)
            }

            for (b in 0 until NUM_BANDS) {
                prevBandLog2[b] = prevBandLog1[b]
                prevBandLog1[b] = bandLog[b]
            }

            var kickSq = 0f
            for (b in 0..2) kickSq += bandRms[b] * bandRms[b]
            val kickRms = sqrt(kickSq)

            var snareBodySq = 0f
            for (b in 3..4) snareBodySq += bandRms[b] * bandRms[b]
            val snareBodyRms = sqrt(snareBodySq)

            var vocalSq = 0f
            for (b in 5..11) vocalSq += bandRms[b] * bandRms[b]
            val vocalRms = sqrt(vocalSq)

            var snareSq = 0f
            for (b in 12..20) snareSq += bandRms[b] * bandRms[b]
            val snareRms = sqrt(snareSq)

            var hiHatSq = 0f
            for (b in 21..22) hiHatSq += bandRms[b] * bandRms[b]
            val hiHatRms = sqrt(hiHatSq)

            val kickFluxMax = maxOf(bandFlux[0], maxOf(bandFlux[1], bandFlux[2]))
            val kickFluxAvg = (bandFlux[0] + bandFlux[1] + bandFlux[2]) / 3f
            val kickFlux = kickFluxMax * 0.65f + kickFluxAvg * 0.35f

            var vocalFluxSum = 0f
            var vocalMaxFlux = 0f
            for (b in 5..11) {
                val f = bandFlux[b]
                vocalFluxSum += f
                if (f > vocalMaxFlux) vocalMaxFlux = f
            }
            val vocalFlux = vocalFluxSum / 7f

            var snareFluxSum = 0f
            var snareActive = 0
            var t1 = 0f
            var t2 = 0f
            var t3 = 0f
            for (b in 12..20) {
                val f = bandFlux[b]
                snareFluxSum += f
                if (f > 0.035f) snareActive++
                if (f > t1) {
                    t3 = t2
                    t2 = t1
                    t1 = f
                } else if (f > t2) {
                    t3 = t2
                    t2 = f
                } else if (f > t3) {
                    t3 = f
                }
            }
            val snareMeanFlux = snareFluxSum / 9f
            val snareTop3 = (t1 + t2 + t3) / 3f
            val snareBodyFlux = maxOf(bandFlux[3], bandFlux[4])

            kickNovelty = if (
                totalRms < 0.022f ||
                kickRms < 0.035f ||
                kickRms < vocalRms * 0.38f ||
                vocalFlux > kickFlux * 0.70f ||
                (snareActive >= 6 && snareMeanFlux > kickFlux * 0.65f && kickRms < snareRms * 0.90f)
            ) {
                0f
            } else {
                kickFlux
            }

            snareNovelty = if (
                totalRms < 0.022f ||
                snareRms < 0.026f ||
                (hiHatRms > snareRms * 1.25f && snareBodyRms < snareRms * 0.50f)
            ) {
                0f
            } else if (snareActive >= 3 && snareMeanFlux > vocalFlux * 1.35f) {
                val spreadFactor = minOf(1.30f, 0.75f + (snareActive / 9f) * 0.55f)
                (snareMeanFlux * 0.70f + snareTop3 * 0.30f + snareBodyFlux * 0.12f) * spreadFactor
            } else if (snareRms > vocalRms * 1.8f && vocalMaxFlux < snareTop3 * 0.35f && snareTop3 > 0.12f) {
                snareTop3 * 0.55f
            } else {
                0f
            }
            shimmerFlux = (bandFlux[21] + bandFlux[22]) * 0.5f + snareMeanFlux * 0.35f

            val combinedOnset = kickNovelty + snareNovelty * 2.2f
            onsetHistory[historyIndex] = combinedOnset
            historyIndex = (historyIndex + 1) % ONSET_HISTORY_LEN
            if (historyFilled < ONSET_HISTORY_LEN) historyFilled++
            hopCounter++

            if (hopCounter % TEMPO_UPDATE_HOPS == 0 && historyFilled >= MIN_TEMPO_HOPS) {
                updateTempoEstimate()
            }

            kickMean += (kickNovelty - kickMean) * statsAlpha
            kickDev += (abs(kickNovelty - kickMean) - kickDev) * statsAlpha
            snareMean += (snareNovelty - snareMean) * statsAlpha
            snareDev += (abs(snareNovelty - snareMean) - snareDev) * statsAlpha
            if (hopCounter > 2) {
                kickPeakRef = maxOf(0.28f, maxOf(kickNovelty, kickPeakRef * peakRefDecay))
                snarePeakRef = maxOf(0.10f, maxOf(snareNovelty, snarePeakRef * peakRefDecay))
            }

            beatPhase = (beatPhase + 1f / beatPeriod) % 1f
            val phaseDist = minOf(beatPhase, 1f - beatPhase)
            val tempoMult = if (tempoConfidence >= 0.30f) {
                val d = phaseDist / 0.16f
                val onBeat = exp(-0.5f * d * d)
                1f + tempoConfidence * (0.50f - 0.78f * onBeat)
            } else {
                1f
            }

            val kickThresh = maxOf(
                kickMean + kickDev * (2.3f - sens) + 0.15f,
                kickPeakRef * (0.50f - sens * 0.22f),
            ) * tempoMult
            val snareThresh = maxOf(
                snareMean + snareDev * (2.4f - sens) + 0.048f,
                snarePeakRef * (0.50f - sens * 0.22f),
            ) * tempoMult

            if (cooldownHops > 0) cooldownHops--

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
                val norm = ((snareNovelty - snareMean) / maxOf(0.05f, snareThresh)).coerceIn(0f, 1.5f)
                (0.32f + norm * 0.36f).coerceIn(0.28f, 0.82f)
            } else {
                0f
            }

            if (pendingKind != 0) {
                if (kickHit && canKick && (pendingKind == 2 || kickNovelty > pendingScore)) {
                    pendingKind = 1
                    pendingScore = kickNovelty
                    pendingStrength = kickStrength
                    pendingMediaUs = fftMediaUs
                    pendingWaitHops = 1
                } else if (pendingKind == 2 && snareHit && canSnare && snareNovelty > pendingScore) {
                    pendingScore = snareNovelty
                    pendingStrength = snareStrength
                    pendingMediaUs = fftMediaUs
                    pendingWaitHops = 1
                } else {
                    pendingWaitHops--
                    val currentNovelty = if (pendingKind == 1) kickNovelty else snareNovelty
                    if (pendingWaitHops <= 0 || currentNovelty < pendingScore * 0.5f) {
                        val isKick = pendingKind == 1
                        val beatSharp = if (mode == HapticMode.FULL) {
                            if (isKick) 0.10f else 0.92f
                        } else {
                            if (isKick) 0.24f else 0.76f
                        }
                        onBeat?.invoke(pendingMediaUs, pendingStrength, beatSharp, isKick)
                        if (recentDrumHops > 0) shimmerGrooveHops = 140
                        recentDrumHops = 120
                        val err = if (beatPhase < 0.5f) beatPhase else beatPhase - 1f
                        beatPhase = (beatPhase - err * 0.35f + 1f) % 1f
                        cooldownHops = if (isKick) 11 else 10
                        lastBeatWasKick = isKick
                        pendingKind = 0
                    }
                }
            } else {
                if (kickHit && canKick) {
                    pendingKind = 1
                    pendingScore = kickNovelty
                    pendingStrength = kickStrength
                    pendingMediaUs = fftMediaUs
                    pendingWaitHops = 2
                } else if (snareHit && canSnare) {
                    pendingKind = 2
                    pendingScore = snareNovelty
                    pendingStrength = snareStrength
                    pendingMediaUs = fftMediaUs
                    pendingWaitHops = 2
                }
            }
        } else {
            pendingKind = 0
            kickTexEnv = 0f
            snareTexEnv = 0f
            shimmerTexEnv = 0f
            recentDrumHops = 0
            shimmerGrooveHops = 0
        }

        var percTexLevel = 0f
        if (mode != HapticMode.BASS) {
            kickTexEnv = maxOf(kickTexEnv * kickTexDecay, kickNovelty * 1.10f)
            snareTexEnv = maxOf(snareTexEnv * snareTexDecay, snareNovelty * 2.15f)
            val instTex = sqrt(kickTexEnv * kickTexEnv + snareTexEnv * snareTexEnv)
            texPeakRef = maxOf(0.30f, maxOf(instTex, texPeakRef * texPeakDecay))
            val rawNorm = (instTex / maxOf(0.28f, texPeakRef * 0.82f)).coerceIn(0f, 1f)
            val gate = 0.14f - sens * 0.06f
            percTexLevel = if (rawNorm <= gate) 0f else ((rawNorm - gate) / (1f - gate)).pow(0.76f)
            if (kickTexEnv + snareTexEnv > 0.02f) {
                val targetSharp = ((0.14f * kickTexEnv + 0.82f * snareTexEnv) / (kickTexEnv + snareTexEnv)).coerceIn(0.10f, 0.88f)
                texSharpSmooth += (targetSharp - texSharpSmooth) * texSharpAlpha
            }
            val shimmerTarget = if (shimmerGrooveHops > 0 && totalRms >= 0.025f) {
                minOf(0.24f, shimmerFlux * 0.85f)
            } else {
                0f
            }
            shimmerTexEnv = maxOf(shimmerTexEnv * shimmerDecay, shimmerTarget)

            if (mode == HapticMode.FULL) {
                var wSumSq = 0f
                var salSum = 0f
                var salSharpNum = 0f
                var fluxSum = 0f
                var attSum = 0f
                var attSharpNum = 0f
                for (b in 0 until NUM_BANDS) {
                    val bw = when {
                        b <= 2 -> 1.35f
                        b <= 4 -> 1.05f
                        b <= 11 -> 0.95f
                        b <= 20 -> 0.78f
                        else -> 0.45f
                    }
                    val wr = bandRms[b] * bw
                    wSumSq += wr * wr
                    val p = bandRms[b] * bandPitchWeight[b]
                    val sal = p * p
                    salSum += sal
                    salSharpNum += sal * bandSharpTable[b]
                    val curLog = bandLog[b]
                    val d = maxOf(0f, curLog - fullPrevLog[b])
                    fullPrevLog[b] = curLog
                    fluxSum += d * bw
                    val attW = d * sqrt(d) * bandPitchWeight[b]
                    attSum += attW
                    attSharpNum += attW * bandSharpTable[b]
                }
                val bandEnergy = sqrt(wSumSq)
                val fastAlpha = if (bandEnergy > fullFastEnv) fullFastAttack else fullFastRelease
                fullFastEnv += (bandEnergy - fullFastEnv) * fastAlpha
                fullMedEnv += (bandEnergy - fullMedEnv) * fullMedAlpha
                if (bandEnergy > 0.015f) {
                    fullLongRms += (bandEnergy - fullLongRms) * fullLongAlpha
                }
                fullPeakRms = maxOf(0.10f, maxOf(bandEnergy, fullPeakRms * fullPeakDecay))
                val ref = maxOf(0.08f, fullPeakRms * 0.65f + fullLongRms * 0.35f)
                val targetLevel = if (bandEnergy < 0.012f) {
                    0f
                } else {
                    val macro = (fullFastEnv / ref).coerceIn(0f, 1f).pow(0.90f) * 0.40f
                    val dynLift = ((fullFastEnv - fullMedEnv * 0.94f) / maxOf(0.035f, ref * 0.38f)).coerceIn(0f, 1f) * 0.46f
                    val micro = (fluxSum / 5.5f).coerceIn(0f, 1f) * 0.56f
                    ((macro + dynLift + micro) * (0.74f + 0.36f * sens)).coerceIn(0f, 1f)
                }
                val outAlpha = if (targetLevel > fullLevelSmooth) fullOutAttack else fullOutRelease
                fullLevelSmooth += (targetLevel - fullLevelSmooth) * outAlpha
                if (salSum > 1e-6f) {
                    val bedSharp = salSharpNum / salSum
                    val rawSharp = if (attSum > 0.18f) {
                        val attSharp = attSharpNum / attSum
                        val blend = minOf(0.62f, attSum / 2.6f)
                        bedSharp * (1f - blend) + attSharp * blend
                    } else {
                        bedSharp
                    }
                    if (bandEnergy > 0.025f) {
                        fullSharpMean += (rawSharp - fullSharpMean) * fullSharpStatsAlpha
                        fullSharpDev += (abs(rawSharp - fullSharpMean) - fullSharpDev) * fullSharpStatsAlpha
                    }
                    val delta = rawSharp - fullSharpMean
                    val normDelta = delta / maxOf(0.055f, fullSharpDev * 1.15f)
                    val expanded = (rawSharp + 0.44f * tanh(normDelta)).coerceIn(0.02f, 0.99f)
                    fullSharpSmooth += (expanded - fullSharpSmooth) * fullSharpAlpha
                }
            }
        }

        var bassLevel = 0f
        if (mode != HapticMode.BEATS) {
            val targetSub = if (subRms < 0.028f || subRms < vocalBpRms * 0.22f) 0f else subRms
            val envAlpha = if (targetSub > sustainedSubEnv) subAttackAlpha else subReleaseAlpha
            sustainedSubEnv += (targetSub - sustainedSubEnv) * envAlpha
            subPeak = maxOf(0.12f, maxOf(targetSub, subPeak * subPeakDecay))
            val norm = ((sustainedSubEnv - 0.022f) / maxOf(0.08f, subPeak * 0.65f)).coerceIn(0f, 1f)
            bassLevel = (norm.pow(1.3f) * (0.75f + 0.35f * sens)).coerceIn(0f, 1f)
        }

        textureEmitCounter++
        if (textureEmitCounter >= TEXTURE_EMIT_HOPS) {
            textureEmitCounter = 0
            when (mode) {
                HapticMode.FULL -> {
                    val lvl = maxOf(fullLevelSmooth, percTexLevel * 0.92f)
                    onTexture?.invoke(fftMediaUs, lvl, fullSharpSmooth)
                }
                HapticMode.BASS -> {
                    val sharp = (0.10f + bassLevel * 0.08f).coerceIn(0.08f, 0.22f)
                    onTexture?.invoke(hopMediaUs, bassLevel, sharp)
                }
                HapticMode.BEATS -> {
                    val finalLevel = maxOf(percTexLevel, shimmerTexEnv)
                    val finalSharp = if (percTexLevel >= shimmerTexEnv) texSharpSmooth else maxOf(texSharpSmooth, 0.86f)
                    onTexture?.invoke(fftMediaUs, finalLevel, finalSharp)
                }
                HapticMode.COMBO -> {
                    val bassPart = bassLevel * 0.78f
                    val percPart = maxOf(percTexLevel * 0.95f, shimmerTexEnv)
                    val percSharp = if (percTexLevel * 0.95f >= shimmerTexEnv) texSharpSmooth else 0.86f
                    val hi = maxOf(bassPart, percPart)
                    val lo = minOf(bassPart, percPart)
                    val combinedLevel = (hi + lo * 0.25f).coerceIn(0f, 1f)
                    val combinedSharp = if (bassPart + percPart > 0.005f) {
                        ((bassPart * 0.10f + percPart * percSharp) / (bassPart + percPart)).coerceIn(0.08f, 0.88f)
                    } else {
                        0.12f
                    }
                    onTexture?.invoke(fftMediaUs, combinedLevel, combinedSharp)
                }
            }
        }
    }

    private fun updateTempoEstimate() {
        val len = historyFilled
        if (len < MIN_TEMPO_HOPS) return
        var energy = 0f
        for (i in 0 until len) {
            val v = onsetHistory[i]
            energy += v * v
        }
        if (energy < 0.03f) {
            tempoConfidence *= 0.8f
            return
        }

        var bestLag = 50
        var bestScore = 0f
        var sumScores = 0f
        var lagCount = 0

        for (lag in MIN_LAG..MAX_LAG) {
            if (lag >= len - 10) break
            var ac = 0f
            val samples = len - lag
            for (i in 0 until samples) {
                val idxA = (historyIndex - 1 - i + ONSET_HISTORY_LEN) % ONSET_HISTORY_LEN
                val idxB = (historyIndex - 1 - i - lag + ONSET_HISTORY_LEN) % ONSET_HISTORY_LEN
                ac += onsetHistory[idxA] * onsetHistory[idxB]
            }
            val diff = (lag - 52f) / 26f
            val score = (ac / maxOf(1, samples)) * exp(-0.5f * diff * diff)
            sumScores += score
            lagCount++
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }

        if (lagCount == 0 || sumScores <= 1e-6f) {
            tempoConfidence *= 0.8f
            return
        }
        val avgScore = sumScores / lagCount
        val rawConf = ((bestScore / maxOf(1e-6f, avgScore) - 1.35f) / 1.8f).coerceIn(0f, 1f)
        tempoConfidence += (rawConf - tempoConfidence) * 0.35f
        if (tempoConfidence > 0.25f) {
            beatPeriod += (bestLag.toFloat() - beatPeriod) * 0.22f
            beatPeriod = beatPeriod.coerceIn(MIN_LAG.toFloat(), MAX_LAG.toFloat())
        }
    }

    private companion object {
        const val HOP_RATE_HZ = 100
        const val TEXTURE_EMIT_HOPS = 2
        const val H_WIN = 13
        const val FFT_SIZE = 1024
        const val FFT_MASK = FFT_SIZE - 1
        const val FFT_HALF = FFT_SIZE / 2
        const val FFT_LOG2 = 10
        const val ONSET_HISTORY_LEN = 300
        const val MIN_TEMPO_HOPS = 120
        const val TEMPO_UPDATE_HOPS = 25
        const val MIN_LAG = 32
        const val MAX_LAG = 95
        const val NUM_BANDS = 23
        val BAND_EDGES = floatArrayOf(
            40f, 75f, 110f, 145f,
            215f, 300f,
            400f, 520f, 660f, 820f, 1020f, 1250f, 1500f,
            1850f, 2250f, 2750f, 3350f, 4050f, 4900f, 5900f, 7100f, 8500f,
            10000f, 11800f,
        )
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

    private val texMediaUs = LongArray(RING_CAPACITY)
    private val texLevels = FloatArray(RING_CAPACITY)
    private val texSharpness = FloatArray(RING_CAPACITY)
    private var texHead = 0
    private var texCount = 0

    @Volatile private var currentTexLevel = 0f
    @Volatile private var currentTexSharpness = 0.20f
    @Volatile private var lastSampleUptimeMs = 0L

    @Volatile private var enabled = false
    @Volatile private var mode = HapticMode.FULL
    @Volatile private var intensity = 0.65f
    @Volatile private var playing = false
    @Volatile private var tickerRunning = false

    private var nextTextureAllowedMs = 0L
    private var textureEndMs = 0L
    private var lastFallbackPulseMs = 0L
    private val batchLevels = FloatArray(MAX_TEX_BATCH)
    private val batchSharps = FloatArray(MAX_TEX_BATCH)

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
            texHead = 0
            texCount = 0
        }
        currentTexLevel = 0f
        currentTexSharpness = 0.20f
        lastSampleUptimeMs = 0L
        nextTextureAllowedMs = 0L
        textureEndMs = 0L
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

    fun onTexture(mediaTimeUs: Long, level: Float, sharpness: Float) {
        if (!enabled || !playing) return
        lastSampleUptimeMs = SystemClock.uptimeMillis()
        synchronized(ringLock) {
            val tail = if (texCount < RING_CAPACITY) {
                (texHead + texCount++) % RING_CAPACITY
            } else {
                val slot = texHead
                texHead = (texHead + 1) % RING_CAPACITY
                slot
            }
            texMediaUs[tail] = mediaTimeUs
            texLevels[tail] = level
            texSharpness[tail] = sharpness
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
            texHead = 0
            texCount = 0
        }
        currentTexLevel = 0f
        currentTexSharpness = 0.20f
        lastSampleUptimeMs = 0L
        nextTextureAllowedMs = 0L
        textureEndMs = 0L
        cancelVibrator()
    }

    @OptIn(UnstableApi::class)
    private fun step(now: Long) {
        if (!enabled || !playing) return
        val audibleUs = clockSink?.audibleNowUs(now) ?: C.TIME_UNSET
        if (audibleUs == C.TIME_UNSET) return

        val currentMode = mode
        val minLevel = when (currentMode) {
            HapticMode.BASS -> 0.20f
            HapticMode.FULL -> 0.06f
            else -> 0.08f
        }
        var dueStrength = 0f
        var dueIsKick = true
        var batchCount = 0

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
            while (texCount > 0) {
                val sampleUs = texMediaUs[texHead]
                if (sampleUs > audibleUs + TEX_LEAD_US) break
                currentTexLevel = texLevels[texHead]
                currentTexSharpness = texSharpness[texHead]
                texHead = (texHead + 1) % RING_CAPACITY
                texCount--
            }

            if ((dueStrength == 0f || currentMode == HapticMode.BASS) &&
                now >= nextTextureAllowedMs &&
                now >= textureEndMs - 14L &&
                now - lastSampleUptimeMs < 350L
            ) {
                val nextBeatUs = if (beatCount > 0) beatMediaUs[beatHead] else Long.MAX_VALUE
                if (currentTexLevel > minLevel) {
                    batchLevels[batchCount] = currentTexLevel
                    batchSharps[batchCount] = currentTexSharpness
                    batchCount++
                }
                while (batchCount < MAX_TEX_BATCH && texCount > 0) {
                    val sampleUs = texMediaUs[texHead]
                    if (sampleUs > audibleUs + TEX_LOOKAHEAD_US) break
                    if (currentMode != HapticMode.BASS && sampleUs >= nextBeatUs - 15_000L) break
                    val lvl = texLevels[texHead]
                    val shp = texSharpness[texHead]
                    if (lvl <= minLevel && batchCount > 0) break
                    currentTexLevel = lvl
                    currentTexSharpness = shp
                    texHead = (texHead + 1) % RING_CAPACITY
                    texCount--
                    if (lvl > minLevel) {
                        batchLevels[batchCount] = lvl
                        batchSharps[batchCount] = shp
                        batchCount++
                    }
                }
            }
        }

        if (dueStrength > 0f && currentMode != HapticMode.BASS) {
            playBeat(dueStrength, dueIsKick, intensity, now)
            nextTextureAllowedMs = now + if (dueIsKick) 44L else 26L
            textureEndMs = 0L
            return
        }

        if (batchCount > 0) {
            playTextureBatch(batchCount, currentMode, intensity, now)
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
                val pScale = if (isKick) scaled else (scaled * 0.90f).coerceIn(0.10f, 1f)
                vibrate(VibrationEffect.startComposition().addPrimitive(primitive, pScale).compose())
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
        } else if (now - lastFallbackPulseMs >= 160L) {
            vibrate(VibrationEffect.createOneShot(if (isKick) 18L else 12L, VibrationEffect.DEFAULT_AMPLITUDE))
            lastFallbackPulseMs = now
        }
    }

    private fun playTextureBatch(count: Int, currentMode: HapticMode, userIntensity: Float, now: Long) {
        if (hasAmplitude) {
            val maxAmp = when (currentMode) {
                HapticMode.FULL -> 180f
                HapticMode.BASS -> 185f
                HapticMode.BEATS -> 165f
                HapticMode.COMBO -> 175f
            }
            val timings = LongArray(count * 2 + 1)
            val amps = IntArray(count * 2 + 1)
            var outIdx = 0
            var lastAmp = 14
            for (i in 0 until count) {
                val sharp = batchSharps[i].coerceIn(0f, 1f)
                val sharpGain = when (currentMode) {
                    HapticMode.BASS -> 1f
                    HapticMode.FULL -> 0.90f + sharp * 0.22f
                    else -> 0.90f + sharp * 0.16f
                }
                val maxCap = if (currentMode == HapticMode.FULL) 225 else 215
                val amp = (batchLevels[i] * userIntensity * maxAmp * sharpGain).roundToInt().coerceIn(14, maxCap)
                lastAmp = amp
                if (currentMode == HapticMode.FULL && sharp >= 0.42f && amp >= 24) {
                    val grain = ((sharp - 0.42f) / 0.58f).coerceIn(0f, 1f)
                    val dipAmp = (amp * (1f - grain * 0.56f)).roundToInt().coerceAtLeast(10)
                    timings[outIdx] = 12L
                    amps[outIdx] = amp
                    outIdx++
                    timings[outIdx] = 8L
                    amps[outIdx] = dipAmp
                    outIdx++
                } else {
                    timings[outIdx] = TEX_STEP_MS
                    amps[outIdx] = amp
                    outIdx++
                }
            }
            timings[outIdx] = TEX_STEP_MS
            amps[outIdx] = (lastAmp * 0.42f).roundToInt().coerceAtLeast(1)
            outIdx++
            vibrate(VibrationEffect.createWaveform(timings.copyOf(outIdx), amps.copyOf(outIdx), -1))
            textureEndMs = now + count * TEX_STEP_MS
        } else if (currentMode == HapticMode.BASS && batchLevels[0] * userIntensity > 0.55f && now - lastFallbackPulseMs >= 200L) {
            vibrate(VibrationEffect.createOneShot(18L, VibrationEffect.DEFAULT_AMPLITUDE))
            lastFallbackPulseMs = now
            textureEndMs = now + 20L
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
        private const val TEX_LEAD_US = 15_000L
        private const val TEX_LOOKAHEAD_US = 110_000L
        private const val STALE_WINDOW_US = 120_000L
        private const val MAX_TEX_BATCH = 5
        private const val TEX_STEP_MS = 20L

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
