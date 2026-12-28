package music.tune.android

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

@OptIn(UnstableApi::class)
class SoundProcessorTest {
    @Test
    fun reverbCanBeEnabledDuringPlaybackAndAddsAStereoTail() {
        var tuning = PcmTuning()
        val processor = SoundProcessor { tuning }
        processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        processor.queueInput(AudioProcessor.EMPTY_BUFFER)
        assertEquals(0, processor.output.remaining())
        processor.queueInput(pcm(2).apply { putShort(1234); putShort(-1234); flip() })
        val dry = processor.output
        assertEquals(1234, dry.short.toInt())
        assertEquals(-1234, dry.short.toInt())

        tuning = PcmTuning(reverb = 1f)
        processor.queueInput(AudioProcessor.EMPTY_BUFFER)
        assertEquals(0, processor.output.remaining())
        val impulse = pcm(8192)
        impulse.putShort(24000)
        while (impulse.hasRemaining()) impulse.putShort(0)
        impulse.flip()
        processor.queueInput(impulse)
        val output = processor.output
        assertEquals(14400, output.short.toInt())
        assertEquals(0, output.short.toInt())
        var wet = false
        var stereoSpread = false
        while (output.remaining() >= 4) {
            val left = output.short
            val right = output.short
            wet = wet || left != 0.toShort() || right != 0.toShort()
            stereoSpread = stereoSpread || left != right
        }
        assertTrue(wet && stereoSpread)
    }

    @Test
    fun equalizerTargetsItsFrequencyAndLevelUsesHeadroom() {
        val gains = MutableList(SoundSettings.bands.size) { 0f }.apply { this[4] = 12f }
        fun measure(freq: Int): Float {
            val dsp = SoundDsp(48000, 1).apply { update(PcmTuning(gains)) }
            val frame = FloatArray(1)
            var max = 0f
            repeat(4800) { index ->
                frame[0] = (sin(index * 2 * PI * freq / 48000) * .3).toFloat()
                dsp.process(frame)
                if (index > 3000) max = maxOf(max, abs(frame[0]))
            }
            return max
        }
        assertTrue(measure(1000) > measure(8000) * 3)
        val frame = floatArrayOf(.9f, -.9f)
        SoundDsp(44100, 2).apply { update(PcmTuning(preamp = 1.5f)) }.process(frame)
        assertEquals(1f, frame[0], .001f)
        assertEquals(-1f, frame[1], .001f)
    }

    @Test
    fun spatial8DRotatesStereoChannelsAndSupportsSmoothness() {
        val smooth = Spatial8D.shapedPan(PI.toFloat() * .25f, smoothness = 1f, depth = 1f)
        val sharp = Spatial8D.shapedPan(PI.toFloat() * .25f, smoothness = 0f, depth = 1f)
        assertTrue(sharp > smooth)
        assertEquals(0f, Spatial8D.shapedPan(PI.toFloat() * .5f, smoothness = 1f, depth = 0f), .0001f)

        val dsp = SoundDsp(44100, 2).apply {
            update(PcmTuning(eightD = true, eightDMode = EightDMode.FIXED, eightDPeriod = 2f, eightDSmoothness = 1f, eightDDepth = 1f))
        }
        val diff = mutableListOf<Float>()
        repeat(44100 * 2) {
            val frame = floatArrayOf(.5f, .5f)
            dsp.process(frame)
            if (it % 4410 == 0) diff.add(frame[0] - frame[1])
        }
        assertTrue(diff.any { it > .15f } && diff.any { it < -.15f })
    }

    @Test
    fun audioMeterSamplesDryPcmWithoutAlteringOutput() {
        AudioMeter.reset()
        AudioMeter.addConsumer()
        try {
            val processor = SoundProcessor { PcmTuning() }
            processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_16BIT))
            processor.flush()
            val input = pcm(2048)
            val expected = ShortArray(2048)
            for (i in 0 until 1024) {
                val sample = (sin(i * 2 * PI * 90 / 44100) * 18000).roundToInt().toShort()
                expected[i * 2] = sample
                expected[i * 2 + 1] = sample
                input.putShort(sample)
                input.putShort(sample)
            }
            input.flip()
            processor.queueInput(input)
            val output = processor.output
            assertEquals(2048 * 2, output.remaining())
            for (value in expected) assertEquals(value, output.short)
            val (level, bass, live) = AudioMeter.snapshot()
            assertTrue(live)
            assertTrue(level > .1f)
            assertTrue(bass > .05f)
        } finally {
            AudioMeter.removeConsumer()
        }
    }

    @Test
    fun hapticAnalyzerIgnoresSilence() {
        val analyzer = HapticBeatAnalyzer(44100)
        val silence = pcm(4410 * 2).apply {
            while (hasRemaining()) putShort(0)
            flip()
        }
        var beats = 0
        var maxTex = 0f
        analyzer.analyzePcm16(silence, 2, 0L, HapticMode.COMBO, 0.75f,
            onBeat = { _, _, _, _ -> beats++ },
            onTexture = { _, level, _ -> maxTex = maxOf(maxTex, level) })
        assertEquals(0, beats)
        assertEquals(0f, maxTex, .0001f)
    }

    @Test
    fun hapticAnalyzerRejectsMidrangeVocals() {
        val rate = 44100
        val analyzer = HapticBeatAnalyzer(rate)
        val chunkFrames = 1024
        var beats = 0
        var maxTex = 0f
        for (chunk in 0 until 80) {
            val buffer = pcm(chunkFrames * 2)
            for (i in 0 until chunkFrames) {
                val frame = chunk * chunkFrames + i
                // Syllabic vocal-like phrasing at 750 Hz with sharp amplitude modulation
                val phrase = ((frame % (rate / 3)) < (rate / 5)).let { if (it) 1f else 0.1f }
                val sample = (sin(frame * 2 * PI * 750 / rate) * 20000 * phrase).roundToInt()
                    .coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = chunk.toLong() * chunkFrames * 1_000_000L / rate
            analyzer.analyzePcm16(buffer, 2, startUs, HapticMode.COMBO, 0.75f,
                onBeat = { _, _, _, _ -> beats++ },
                onTexture = { _, level, _ -> maxTex = maxOf(maxTex, level) })
        }
        assertTrue("Expected vocal rejection, got $beats beats", beats <= 1)
        assertTrue("Expected near-zero texture on midrange vocals, got $maxTex", maxTex < 0.05f)
    }

    @Test
    fun hapticAnalyzerLocksOntoRhythmAndSeparatesKicksFromSnares() {
        val rate = 44100
        val analyzer = HapticBeatAnalyzer(rate)
        val chunkFrames = 1024
        var kickBeats = 0
        var snareBeats = 0
        var maxTex = 0f
        val maxTimingErrorsUs = mutableListOf<Long>()
        val halfBeatSamples = rate / 4 // 120 BPM (500 ms beat, 250 ms alternating kick / snare)
        val halfBeatUs = halfBeatSamples.toLong() * 1_000_000L / rate
        for (chunk in 0 until 140) {
            val buffer = pcm(chunkFrames * 2)
            for (i in 0 until chunkFrames) {
                val frame = chunk * chunkFrames + i
                val slot = frame / halfBeatSamples
                val pos = frame % halfBeatSamples
                val signal = if (pos < rate / 22) {
                    val env = 1f - pos.toFloat() / (rate / 22)
                    if (slot % 2 == 0) {
                        sin(frame * 2 * PI * 65 / rate) * 24000 * env
                    } else {
                        sin(frame * 2 * PI * 3500 / rate) * 18000 * env
                    }
                } else {
                    0.0
                }
                val sample = signal.roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = chunk.toLong() * chunkFrames * 1_000_000L / rate
            analyzer.analyzePcm16(buffer, 2, startUs, HapticMode.COMBO, 0.75f,
                onBeat = { mediaTimeUs, _, _, isKick ->
                    if (isKick) kickBeats++ else snareBeats++
                    val nearestSlot = ((mediaTimeUs + halfBeatUs / 2) / halfBeatUs)
                    val expectedUs = nearestSlot * halfBeatUs
                    maxTimingErrorsUs.add(abs(mediaTimeUs - expectedUs))
                },
                onTexture = { _, level, _ -> maxTex = maxOf(maxTex, level) })
        }
        assertTrue("Expected kick beats, got $kickBeats", kickBeats >= 3)
        assertTrue("Expected snare/high rhythm accents, got $snareBeats", snareBeats >= 2)
        assertTrue("Expected percussive texture response on drums, got $maxTex", maxTex >= 0.40f)
        val maxErr = maxTimingErrorsUs.maxOrNull() ?: Long.MAX_VALUE
        assertTrue("Expected beat timestamps within 30ms of attack, max error was ${maxErr}us", maxErr <= 30_000L)
    }

    @Test
    fun hapticAnalyzerIgnoresSustainedBassAndHiHatsForBeats() {
        val rate = 44100
        val analyzer = HapticBeatAnalyzer(rate)
        val chunkFrames = 1024
        var beats = 0
        var maxBass = 0f
        val totalFrames = rate * 2 // 2 seconds
        val hatPeriod = rate / 8 // 8 Hz hi-hat ticks
        var frame = 0
        while (frame < totalFrames) {
            val frames = minOf(chunkFrames, totalFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val globalFrame = frame + i
                // Smooth swell into sustained 60 Hz sub-bass + quiet 9 kHz hi-hat ticks
                val swell = minOf(1.0, globalFrame / (rate * 0.35))
                val bass = sin(globalFrame * 2 * PI * 60 / rate) * 19000 * swell
                val hatPos = globalFrame % hatPeriod
                val hat = if (hatPos < rate / 80) {
                    val env = 1.0 - hatPos.toDouble() / (rate / 80)
                    sin(globalFrame * 2 * PI * 9000 / rate) * 3500 * env
                } else {
                    0.0
                }
                val sample = (bass + hat).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            analyzer.analyzePcm16(buffer, 2, startUs, HapticMode.COMBO, 0.75f,
                onBeat = { _, _, _, _ -> beats++ },
                onTexture = { _, level, _ -> maxBass = maxOf(maxBass, level) })
            frame += frames
        }
        assertTrue("Expected <= 1 beat on sustained bass and quiet hi-hats, got $beats", beats <= 1)
        assertTrue("Expected sustained sub-bass envelope > 0.3, got $maxBass", maxBass > 0.3f)
    }

    @Test
    fun hapticAnalyzerTracksTempoChangesWithoutPhantomBeats() {
        val rate = 44100
        val analyzer = HapticBeatAnalyzer(rate)
        val chunkFrames = 1024
        val kickTimesSec = listOf(
            0.20, 0.80, 1.40,       // 100 BPM (600 ms)
            1.76, 2.12, 2.48,       // ~167 BPM (360 ms)
            3.70, 4.15, 4.60,       // 1.22s silence, then ~133 BPM (450 ms)
        )
        val kickFrames = kickTimesSec.map { (it * rate).roundToInt() }
        val kickLen = rate / 20
        val totalFrames = (5.0 * rate).toInt()
        val detectedTimesUs = mutableListOf<Long>()

        var frame = 0
        while (frame < totalFrames) {
            val frames = minOf(chunkFrames, totalFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val globalFrame = frame + i
                var signal = 0.0
                for (kf in kickFrames) {
                    val pos = globalFrame - kf
                    if (pos in 0 until kickLen) {
                        val env = 1.0 - pos.toDouble() / kickLen
                        signal += sin(globalFrame * 2 * PI * 70 / rate) * 24000 * env
                    }
                }
                val sample = signal.roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            analyzer.analyzePcm16(buffer, 2, startUs, HapticMode.BEATS, 0.75f,
                onBeat = { mediaTimeUs, _, _, _ -> detectedTimesUs.add(mediaTimeUs) },
                onTexture = null)
            frame += frames
        }

        // Verify zero phantom beats during the 1.2s pause (2.60s..3.60s)
        val phantomInPause = detectedTimesUs.filter { it in 2_600_000L..3_600_000L }
        assertTrue("Expected no phantom beats during silence, got $phantomInPause", phantomInPause.isEmpty())

        // Verify every true kick has a detected beat within +-30ms
        for (tSec in kickTimesSec) {
            val targetUs = (tSec * 1_000_000.0).toLong()
            val minErr = detectedTimesUs.minOfOrNull { abs(it - targetUs) } ?: Long.MAX_VALUE
            assertTrue("Expected kick at ${tSec}s within 30ms, min error was ${minErr}us", minErr <= 30_000L)
        }
    }

    @Test
    fun hapticAnalyzerTracksSustainedSubBassAndLeavesDryPcmUntouched() {
        val bassSamples = mutableListOf<Float>()
        val sharpSamples = mutableListOf<Float>()
        val processor = SoundProcessor(
            onHapticTexture = { _, level, sharp ->
                bassSamples.add(level)
                sharpSamples.add(sharp)
            },
            tuning = { PcmTuning(haptics = true, hapticsMode = HapticMode.BASS, hapticsSensitivity = .7f) },
        )
        processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_16BIT))
        processor.flush()

        val chunkFrames = 2048
        repeat(8) { chunk ->
            val input = pcm(chunkFrames * 2)
            val expected = ShortArray(chunkFrames * 2)
            for (i in 0 until chunkFrames) {
                val globalFrame = chunk * chunkFrames + i
                val sample = (sin(globalFrame * 2 * PI * 55 / 44100) * 20000).roundToInt().toShort()
                expected[i * 2] = sample
                expected[i * 2 + 1] = sample
                input.putShort(sample)
                input.putShort(sample)
            }
            input.flip()
            processor.queueInput(input)
            val output = processor.output
            assertEquals(chunkFrames * 4, output.remaining())
            for (value in expected) assertEquals(value, output.short)
        }
        assertTrue(bassSamples.isNotEmpty())
        val lastBass = bassSamples.last()
        val lastSharp = sharpSamples.last()
        assertTrue("Expected elevated sustained sub-bass, got $lastBass", lastBass > .3f)
        assertTrue("Expected low sharpness on sub-bass, got $lastSharp", lastSharp < 0.25f)
    }

    @Test
    fun hapticAnalyzerRejectsRichHarmonicRockVocalsAndGuitarStrums() {
        val rate = 44100
        val chunkFrames = 1024

        // 1. Loud multi-harmonic rock vocal (330..2640 Hz with vibrato and syllabic attack)
        val vocalAnalyzer = HapticBeatAnalyzer(rate)
        var vocalBeats = 0
        var vocalMaxTex = 0f
        var phase = 0.0
        var frame = 0
        val vocalTotal = rate * 3
        while (frame < vocalTotal) {
            val frames = minOf(chunkFrames, vocalTotal - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val t = g.toDouble() / rate
                val pos = g % (rate / 3)
                val env = if (pos < rate / 5) {
                    minOf(1.0, pos / (rate * 0.015))
                } else {
                    maxOf(0.08, 1.0 - (pos - rate / 5) / (rate * 0.03))
                }
                val f0 = 330.0 * (1.0 + 0.03 * sin(2.0 * PI * 5.5 * t))
                phase += 2.0 * PI * f0 / rate
                val signal = (
                    0.45 * sin(phase) +
                        0.35 * sin(2.0 * phase) +
                        0.30 * sin(4.0 * phase) +
                        0.25 * sin(6.0 * phase) +
                        0.20 * sin(8.0 * phase)
                    ) * env * 0.45 * 32767.0
                val sample = signal.roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            vocalAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.BEATS, 0.70f,
                onBeat = { _, _, _, _ -> vocalBeats++ },
                onTexture = { _, level, _ -> if (frame > rate / 3) vocalMaxTex = maxOf(vocalMaxTex, level) })
            frame += frames
        }
        assertTrue("Expected <= 1 beat on rock vocal, got $vocalBeats", vocalBeats <= 1)
        assertTrue("Expected quiet BEATS texture on rock vocal, got $vocalMaxTex", vocalMaxTex < 0.15f)

        // 2. Sharp acoustic guitar / piano chord strums without drums
        val strumAnalyzer = HapticBeatAnalyzer(rate)
        var strumBeats = 0
        var strumMaxTex = 0f
        val chords = arrayOf(
            doubleArrayOf(110.0, 165.0, 220.0),
            doubleArrayOf(146.8, 220.0, 293.6),
            doubleArrayOf(130.8, 196.0, 261.6),
            doubleArrayOf(98.0, 146.8, 196.0),
        )
        frame = 0
        val strumTotal = rate * 3
        while (frame < strumTotal) {
            val frames = minOf(chunkFrames, strumTotal - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val t = g.toDouble() / rate
                val pos = g % (rate / 2)
                val env = exp(-pos / (rate * 0.18))
                val chord = chords[(g / (rate / 2)) % chords.size]
                var signal = 0.0
                for (f in chord) {
                    signal += 0.4 * sin(2.0 * PI * f * 2 * t) +
                        0.3 * sin(2.0 * PI * f * 3 * t) +
                        0.2 * sin(2.0 * PI * f * 5 * t) +
                        0.1 * sin(2.0 * PI * f * 7 * t)
                }
                val sample = (signal * env * 0.22 * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            strumAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.BEATS, 0.70f,
                onBeat = { _, _, _, _ -> strumBeats++ },
                onTexture = { _, level, _ -> if (frame > rate / 3) strumMaxTex = maxOf(strumMaxTex, level) })
            frame += frames
        }
        assertTrue("Expected <= 1 beat on guitar/piano strums, got $strumBeats", strumBeats <= 1)
        assertTrue("Expected quiet BEATS texture on guitar strums, got $strumMaxTex", strumMaxTex < 0.15f)
    }

    @Test
    fun hapticAnalyzerTracksDrumsInsideDirtyGrungeMix() {
        val rate = 44100
        val analyzer = HapticBeatAnalyzer(rate)
        val chunkFrames = 1024
        val rng = Random(42)
        val chords = arrayOf(
            doubleArrayOf(110.0, 165.0, 220.0),
            doubleArrayOf(146.8, 220.0, 293.6),
            doubleArrayOf(130.8, 196.0, 261.6),
            doubleArrayOf(98.0, 146.8, 196.0),
        )
        var kickBeats = 0
        var snareBeats = 0
        var maxGrungeTex = 0f
        val beatTimesUs = mutableListOf<Long>()
        var phase = 0.0
        val totalFrames = rate * 4
        var frame = 0
        while (frame < totalFrames) {
            val frames = minOf(chunkFrames, totalFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val t = g.toDouble() / rate
                // Off-beat distorted power chords every 0.75s
                val chord = chords[(g / (rate * 3 / 4)) % chords.size]
                var chordSum = 0.0
                for (f in chord) chordSum += sin(2.0 * PI * f * t)
                val guitar = tanh(chordSum * 6.0) * 0.30

                // Off-beat multi-harmonic vocal syllables every 0.33s
                val vocPos = g % (rate / 3)
                val vocEnv = if (vocPos < rate / 5) {
                    minOf(1.0, vocPos / (rate * 0.015))
                } else {
                    maxOf(0.10, 1.0 - (vocPos - rate / 5) / (rate * 0.03))
                }
                val f0 = 370.0 * (1.0 + 0.025 * sin(2.0 * PI * 6.0 * t))
                phase += 2.0 * PI * f0 / rate
                val vocal = (
                    0.35 * sin(phase) +
                        0.30 * sin(2.0 * phase) +
                        0.25 * sin(5.0 * phase) +
                        0.20 * sin(7.0 * phase)
                    ) * vocEnv * 0.25

                // Cymbal wash
                val wash = (rng.nextDouble() * 2.0 - 1.0) * 0.08

                // 120 BPM alternating kick (0, 1, 2, 3s) and snare (0.5, 1.5, 2.5, 3.5s)
                val beatPos = g % (rate / 2)
                val beatIdx = g / (rate / 2)
                val drum = if (beatPos < rate / 18) {
                    val env = exp(-beatPos / (rate * 0.025))
                    if (beatIdx % 2 == 0) {
                        val kf = 55.0 + 65.0 * exp(-beatPos / (rate * 0.015))
                        sin(2.0 * PI * kf * beatPos / rate) * 0.65 * env
                    } else {
                        (sin(2.0 * PI * 190.0 * beatPos / rate) * 0.35 + (rng.nextDouble() * 2.0 - 1.0) * 0.55) * env
                    }
                } else {
                    0.0
                }
                val sample = (tanh((guitar + vocal + wash + drum) * 1.4) * 32767.0)
                    .roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            analyzer.analyzePcm16(buffer, 2, startUs, HapticMode.COMBO, 0.70f,
                onBeat = { mediaTimeUs, _, _, isKick ->
                    if (isKick) kickBeats++ else snareBeats++
                    beatTimesUs.add(mediaTimeUs)
                },
                onTexture = { _, level, _ -> maxGrungeTex = maxOf(maxGrungeTex, level) })
            frame += frames
        }

        assertTrue("Expected >= 3 kick beats in grunge mix, got $kickBeats", kickBeats >= 3)
        assertTrue("Expected >= 3 snare beats in grunge mix, got $snareBeats", snareBeats >= 3)
        assertTrue("Expected strong percussive texture in grunge mix, got $maxGrungeTex", maxGrungeTex >= 0.45f)
        val onGridCount = beatTimesUs.count { tUs ->
            val nearest = ((tUs + 250_000L) / 500_000L) * 500_000L
            abs(tUs - nearest) <= 35_000L
        }
        assertTrue(
            "Expected >= 80% beats within 35ms of 500ms drum grid, got $onGridCount / ${beatTimesUs.size} ($beatTimesUs)",
            beatTimesUs.isNotEmpty() && onGridCount * 100 >= beatTimesUs.size * 80,
        )
    }

    @Test
    fun hapticAnalyzerBeatsModeShapesContinuousSharpnessAndRejectsSubBassHiHat() {
        val rate = 44100
        val chunkFrames = 1024
        val rng = Random(99)

        // 1. Clean alternating kicks (sharpness < 0.35) & snares (sharpness > 0.55) in BEATS mode
        val drumAnalyzer = HapticBeatAnalyzer(rate)
        var peakTex = 0f
        val kickSharps = mutableListOf<Float>()
        val snareSharps = mutableListOf<Float>()
        val halfBeatSamples = rate / 2 // 1000ms kick, 500ms snare -> slow enough for sharpness to settle cleanly
        val halfBeatUs = halfBeatSamples.toLong() * 1_000_000L / rate
        var frame = 0
        val totalDrumFrames = rate * 4
        while (frame < totalDrumFrames) {
            val frames = minOf(chunkFrames, totalDrumFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val slot = g / halfBeatSamples
                val pos = g % halfBeatSamples
                val signal = if (pos < rate / 16) {
                    val env = exp(-pos / (rate * 0.032))
                    if (slot % 2 == 0) {
                        val kf = 55.0 + 75.0 * exp(-pos / (rate * 0.016))
                        sin(2.0 * PI * kf * pos / rate) * 24000 * env
                    } else {
                        (sin(2.0 * PI * 200.0 * pos / rate) * 0.35 + (rng.nextDouble() * 2.0 - 1.0) * 0.60) * 20000 * env
                    }
                } else {
                    0.0
                }
                val sample = signal.roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            drumAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.BEATS, 0.70f,
                onBeat = null,
                onTexture = { mediaUs, level, sharp ->
                    peakTex = maxOf(peakTex, level)
                    if (level > 0.25f) {
                        val slot = (mediaUs / halfBeatUs).toInt()
                        val offsetInSlotUs = mediaUs % halfBeatUs
                        if (offsetInSlotUs in 25_000L..120_000L) {
                            if (slot % 2 == 0) kickSharps.add(sharp) else snareSharps.add(sharp)
                        }
                    }
                })
            frame += frames
        }
        assertTrue("Expected BEATS percussive texture peak >= 0.45, got $peakTex", peakTex >= 0.45f)
        assertTrue("Expected kick texture samples, got none", kickSharps.isNotEmpty())
        assertTrue("Expected snare texture samples, got none", snareSharps.isNotEmpty())
        val minKickSharp = kickSharps.minOrNull() ?: 1f
        val maxSnareSharp = snareSharps.maxOrNull() ?: 0f
        assertTrue("Expected low sharpness on kicks (< 0.35), got min=$minKickSharp", minKickSharp < 0.35f)
        assertTrue("Expected high sharpness on snares (> 0.55), got max=$maxSnareSharp", maxSnareSharp > 0.55f)

        // 2. Sustained 60 Hz sub-bass + 9 kHz hi-hat should stay quiet in BEATS texture
        val bassHatAnalyzer = HapticBeatAnalyzer(rate)
        var maxBassHatTex = 0f
        val hatPeriod = rate / 8
        frame = 0
        val totalBassHatFrames = rate * 2
        while (frame < totalBassHatFrames) {
            val frames = minOf(chunkFrames, totalBassHatFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val swell = minOf(1.0, g / (rate * 0.35))
                val bass = sin(g * 2.0 * PI * 60.0 / rate) * 19000 * swell
                val hatPos = g % hatPeriod
                val hat = if (hatPos < rate / 80) {
                    sin(g * 2.0 * PI * 9000.0 / rate) * 3500 * (1.0 - hatPos.toDouble() / (rate / 80))
                } else {
                    0.0
                }
                val sample = (bass + hat).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            bassHatAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.BEATS, 0.75f,
                onBeat = null,
                onTexture = { _, level, _ -> if (frame > rate / 3) maxBassHatTex = maxOf(maxBassHatTex, level) })
            frame += frames
        }
        assertTrue("Expected quiet BEATS texture on sustained sub-bass + hi-hat, got $maxBassHatTex", maxBassHatTex < 0.15f)
    }

    @Test
    fun hapticAnalyzerFullModeCapturesVocalsInstrumentsDynamicsAndTimbre() {
        val rate = 44100
        val chunkFrames = 1024
        val rng = Random(123)

        // 1. Silence stays silent
        val silenceAnalyzer = HapticBeatAnalyzer(rate)
        var silenceMax = 0f
        val silence = pcm(4410 * 2).apply {
            while (hasRemaining()) putShort(0)
            flip()
        }
        silenceAnalyzer.analyzePcm16(silence, 2, 0L, HapticMode.FULL, 0.70f,
            onBeat = null,
            onTexture = { _, level, _ -> silenceMax = maxOf(silenceMax, level) })
        assertEquals(0f, silenceMax, .0001f)

        // 2. Solo vocal with breathing pauses -> expressive dynamic phrasing & midrange sharpness
        val vocalAnalyzer = HapticBeatAnalyzer(rate)
        val vocalLevels = mutableListOf<Float>()
        val vocalSharps = mutableListOf<Float>()
        val totalFrames = rate * 4
        var frame = 0
        while (frame < totalFrames) {
            val frames = minOf(chunkFrames, totalFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val t = g.toDouble() / rate
                val cyc = t % 1.2
                val env = if (cyc < 0.8) sin(PI * cyc / 0.8) else 0.0
                val f0 = 330.0 + 30.0 * sin(2.0 * PI * 0.9 * t) + 6.0 * sin(2.0 * PI * 5.5 * t)
                val sig = env * 0.28 * (
                    0.45 * sin(2.0 * PI * f0 * t) +
                        0.35 * sin(2.0 * PI * 2 * f0 * t) +
                        0.25 * sin(2.0 * PI * 3 * f0 * t) +
                        0.15 * sin(2.0 * PI * 5 * f0 * t)
                    )
                val sample = (sig * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            vocalAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.FULL, 0.65f,
                onBeat = null,
                onTexture = { _, level, sharp ->
                    if (frame > rate / 4) {
                        vocalLevels.add(level)
                        if (level > 0.15f) vocalSharps.add(sharp)
                    }
                })
            frame += frames
        }
        val vocMin = vocalLevels.minOrNull() ?: 1f
        val vocMax = vocalLevels.maxOrNull() ?: 0f
        assertTrue("Expected FULL mode vocal to breathe down near silence (< 0.12), got min=$vocMin", vocMin < 0.12f)
        assertTrue("Expected FULL mode vocal peak >= 0.45, got max=$vocMax", vocMax >= 0.45f)
        assertTrue("Expected midrange vocal sharpness (0.22..0.70), got $vocalSharps",
            vocalSharps.isNotEmpty() && vocalSharps.average() in 0.22..0.70)

        // 3. Acoustic guitar strums -> strong strum pulses with natural decay
        val gtrAnalyzer = HapticBeatAnalyzer(rate)
        val gtrLevels = mutableListOf<Float>()
        val chords = arrayOf(
            doubleArrayOf(110.0, 165.0, 220.0),
            doubleArrayOf(146.8, 220.0, 293.6),
            doubleArrayOf(130.8, 196.0, 261.6),
            doubleArrayOf(98.0, 146.8, 196.0),
        )
        frame = 0
        while (frame < totalFrames) {
            val frames = minOf(chunkFrames, totalFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val t = g.toDouble() / rate
                val pos = g % (rate / 2)
                val env = exp(-pos / (rate * 0.18))
                val chord = chords[(g / (rate / 2)) % chords.size]
                var sig = 0.0
                for (f in chord) {
                    sig += 0.4 * sin(2.0 * PI * f * 2 * t) +
                        0.3 * sin(2.0 * PI * f * 3 * t) +
                        0.2 * sin(2.0 * PI * f * 5 * t)
                }
                val sample = (sig * env * 0.22 * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            gtrAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.FULL, 0.65f,
                onBeat = null,
                onTexture = { _, level, _ -> if (frame > rate / 4) gtrLevels.add(level) })
            frame += frames
        }
        assertTrue("Expected FULL mode guitar peak >= 0.45, got ${gtrLevels.maxOrNull()}", (gtrLevels.maxOrNull() ?: 0f) >= 0.45f)
        assertTrue("Expected FULL mode guitar decay (< 0.20), got ${gtrLevels.minOrNull()}", (gtrLevels.minOrNull() ?: 1f) < 0.20f)

        // 4. Deep 60 Hz sub-bass -> warm low sharpness (< 0.22) and elevated response (>= 0.35)
        val bassAnalyzer = HapticBeatAnalyzer(rate)
        val bassLevels = mutableListOf<Float>()
        val bassSharps = mutableListOf<Float>()
        frame = 0
        while (frame < totalFrames) {
            val frames = minOf(chunkFrames, totalFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val sample = (sin(g * 2.0 * PI * 60.0 / rate) * 0.55 * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            bassAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.FULL, 0.65f,
                onBeat = null,
                onTexture = { _, level, sharp ->
                    if (frame > rate / 2) {
                        bassLevels.add(level)
                        bassSharps.add(sharp)
                    }
                })
            frame += frames
        }
        assertTrue("Expected FULL mode bass >= 0.35, got ${bassLevels.maxOrNull()}", (bassLevels.maxOrNull() ?: 0f) >= 0.35f)
        assertTrue("Expected warm sub-bass sharpness (< 0.22), got ${bassSharps.maxOrNull()}", (bassSharps.maxOrNull() ?: 1f) < 0.22f)

        // 5. Dirty compressed grunge mix -> maintains dynamic breathing (>= 0.25) AND catches drum accents
        val grungeAnalyzer = HapticBeatAnalyzer(rate)
        val grungeLevels = mutableListOf<Float>()
        var grungeBeats = 0
        frame = 0
        while (frame < totalFrames) {
            val frames = minOf(chunkFrames, totalFrames - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val t = g.toDouble() / rate
                val chord = chords[(g / (rate * 3 / 4)) % chords.size]
                var chordSum = 0.0
                for (f in chord) chordSum += sin(2.0 * PI * f * t)
                val gtr = tanh(chordSum * 6.0) * 0.30
                val voc = 0.20 * (0.5 + 0.5 * sin(2.0 * PI * 1.5 * t)) * (sin(2.0 * PI * 370.0 * t) + 0.6 * sin(2.0 * PI * 740.0 * t))
                val bpos = g % (rate / 2)
                val bidx = g / (rate / 2)
                val drum = if (bpos < rate / 18) {
                    val denv = exp(-bpos / (rate * 0.025))
                    if (bidx % 2 == 0) {
                        sin(2.0 * PI * (55.0 + 65.0 * exp(-bpos / (rate * 0.015))) * bpos / rate) * 0.70 * denv
                    } else {
                        (0.35 * sin(2.0 * PI * 190.0 * bpos / rate) + 0.55 * (rng.nextDouble() * 2.0 - 1.0)) * denv
                    }
                } else {
                    0.0
                }
                val sample = (tanh((gtr + voc + drum) * 1.4) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            grungeAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.FULL, 0.65f,
                onBeat = { _, _, _, _ -> grungeBeats++ },
                onTexture = { _, level, _ -> if (frame > rate / 2) grungeLevels.add(level) })
            frame += frames
        }
        val grungeRange = (grungeLevels.maxOrNull() ?: 0f) - (grungeLevels.minOrNull() ?: 1f)
        assertTrue("Expected dynamic range >= 0.25 in dirty grunge mix, got $grungeRange", grungeRange >= 0.25f)
        assertTrue("Expected >= 5 drum beats in FULL mode grunge mix, got $grungeBeats", grungeBeats >= 5)
    }

    @Test
    fun hapticAnalyzerFullModeExpressesMelodicPitchAndTimbreContrast() {
        val rate = 44100
        val chunkFrames = 1024

        // 1. Pure 60 Hz bass vs pure 2800 Hz bright synth
        val bassAnalyzer = HapticBeatAnalyzer(rate)
        val bassSharps = mutableListOf<Float>()
        val totalPure = rate * 2
        var frame = 0
        while (frame < totalPure) {
            val frames = minOf(chunkFrames, totalPure - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val sample = (sin(g * 2.0 * PI * 60.0 / rate) * 0.50 * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            bassAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.FULL, 0.65f,
                onBeat = null,
                onTexture = { _, level, sharp -> if (frame > rate / 2 && level > 0.1f) bassSharps.add(sharp) })
            frame += frames
        }

        val brightAnalyzer = HapticBeatAnalyzer(rate)
        val brightSharps = mutableListOf<Float>()
        frame = 0
        while (frame < totalPure) {
            val frames = minOf(chunkFrames, totalPure - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val sample = (sin(g * 2.0 * PI * 2800.0 / rate) * 0.45 * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            brightAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.FULL, 0.65f,
                onBeat = null,
                onTexture = { _, level, sharp -> if (frame > rate / 2 && level > 0.1f) brightSharps.add(sharp) })
            frame += frames
        }

        val avgBassSharp = bassSharps.average().toFloat()
        val avgBrightSharp = brightSharps.average().toFloat()
        assertTrue("Expected clean warm 60 Hz sharpness in 0.12..0.22, got $avgBassSharp", bassSharps.isNotEmpty() && avgBassSharp in 0.12f..0.22f)
        assertTrue("Expected clean bright 2800 Hz sharpness in 0.80..0.92, got $avgBrightSharp", brightSharps.isNotEmpty() && avgBrightSharp in 0.80f..0.92f)
        assertTrue("Expected sharpness span >= 0.65, got ${avgBrightSharp - avgBassSharp}", avgBrightSharp - avgBassSharp >= 0.65f)

        // 2. Monotonic continuous melody tracking inside a full mix (65 Hz bass + chord pad + 5-step melody)
        val mixAnalyzer = HapticBeatAnalyzer(rate)
        val seg1 = mutableListOf<Float>()
        val seg2 = mutableListOf<Float>()
        val seg3 = mutableListOf<Float>()
        val seg4 = mutableListOf<Float>()
        val seg5 = mutableListOf<Float>()
        val totalMix = rate * 5
        frame = 0
        while (frame < totalMix) {
            val frames = minOf(chunkFrames, totalMix - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val t = g.toDouble() / rate
                val bass = sin(2.0 * PI * 65.0 * t) * 0.30
                val bed = (sin(2.0 * PI * 130.8 * t) + 0.7 * sin(2.0 * PI * 196.0 * t)) * 0.12
                val melHz = when {
                    t < 1.0 -> 180.0
                    t < 2.0 -> 360.0
                    t < 3.0 -> 720.0
                    t < 4.0 -> 1440.0
                    else -> 360.0
                }
                val melody = sin(2.0 * PI * melHz * t) * 0.24
                val sample = ((bass + bed + melody) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            mixAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.FULL, 0.65f,
                onBeat = null,
                onTexture = { mediaUs, level, sharp ->
                    if (level > 0.1f) {
                        when (mediaUs) {
                            in 350_000L..950_000L -> seg1.add(sharp)
                            in 1_250_000L..1_950_000L -> seg2.add(sharp)
                            in 2_250_000L..2_950_000L -> seg3.add(sharp)
                            in 3_250_000L..3_950_000L -> seg4.add(sharp)
                            in 4_250_000L..4_950_000L -> seg5.add(sharp)
                        }
                    }
                })
            frame += frames
        }

        val s1 = seg1.average().toFloat()
        val s2 = seg2.average().toFloat()
        val s3 = seg3.average().toFloat()
        val s4 = seg4.average().toFloat()
        val s5 = seg5.average().toFloat()
        assertTrue("Expected monotonic rise 180->360->720->1440 Hz without railing (s1=$s1, s2=$s2, s3=$s3, s4=$s4, s5=$s5)",
            seg1.isNotEmpty() && seg2.isNotEmpty() && seg3.isNotEmpty() && seg4.isNotEmpty() && seg5.isNotEmpty() &&
                s2 > s1 + 0.04f && s3 > s2 + 0.05f && s4 > s3 + 0.05f && s5 < s4 - 0.12f)
        assertTrue("Expected non-railing intermediate registers (s1=$s1, s2=$s2, s3=$s3, s4=$s4)",
            s1 >= 0.14f && s2 in 0.22f..0.68f && s3 in 0.30f..0.78f && s4 <= 0.88f)

        // 3. Realistic broadband full-mix glide across 3 distinct musical sections with pink-noise shimmer wash
        val broadAnalyzer = HapticBeatAnalyzer(rate)
        val rngBroad = Random(77)
        val secA = mutableListOf<Float>()
        val secB = mutableListOf<Float>()
        val secC = mutableListOf<Float>()
        var pinkState = 0.0
        val totalBroad = (rate * 4.5).roundToInt()
        frame = 0
        while (frame < totalBroad) {
            val frames = minOf(chunkFrames, totalBroad - frame)
            val buffer = pcm(frames * 2)
            for (i in 0 until frames) {
                val g = frame + i
                val t = g.toDouble() / rate
                pinkState = pinkState * 0.96 + (rngBroad.nextDouble() * 2.0 - 1.0) * 0.04
                val wash = pinkState * 0.12
                val musical = when {
                    t < 1.5 -> (sin(2.0 * PI * 60.0 * t) * 0.42 + sin(2.0 * PI * 95.0 * t) * 0.28)
                    t < 3.0 -> (
                        sin(2.0 * PI * 75.0 * t) * 0.14 +
                            sin(2.0 * PI * 420.0 * t) * 0.26 +
                            sin(2.0 * PI * 680.0 * t) * 0.22
                        )
                    else -> (
                        sin(2.0 * PI * 75.0 * t) * 0.12 +
                            sin(2.0 * PI * 2400.0 * t) * 0.24 +
                            sin(2.0 * PI * 4100.0 * t) * 0.20
                        )
                }
                val sample = ((musical + wash) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val startUs = frame.toLong() * 1_000_000L / rate
            broadAnalyzer.analyzePcm16(buffer, 2, startUs, HapticMode.FULL, 0.65f,
                onBeat = null,
                onTexture = { mediaUs, level, sharp ->
                    if (level > 0.1f) {
                        when (mediaUs) {
                            in 350_000L..1_450_000L -> secA.add(sharp)
                            in 1_850_000L..2_950_000L -> secB.add(sharp)
                            in 3_350_000L..4_450_000L -> secC.add(sharp)
                        }
                    }
                })
            frame += frames
        }

        val avgA = secA.average().toFloat()
        val avgB = secB.average().toFloat()
        val avgC = secC.average().toFloat()
        assertTrue(
            "Expected broadband glide across bass (<0.30), mids (0.34..0.66), highs (0.64..0.88): avgA=$avgA, avgB=$avgB, avgC=$avgC",
            secA.isNotEmpty() && secB.isNotEmpty() && secC.isNotEmpty() &&
                avgA < 0.30f &&
                avgB in 0.34f..0.66f && avgB > avgA + 0.14f &&
                avgC in 0.64f..0.88f && avgC > avgB + 0.14f,
        )
    }

    private fun pcm(samples: Int) = ByteBuffer.allocateDirect(samples * 2).order(ByteOrder.nativeOrder())
}
