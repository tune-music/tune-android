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
import kotlin.math.roundToInt
import kotlin.math.sin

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
    }

    @Test
    fun hapticAnalyzerIgnoresSilence() {
        val analyzer = HapticBeatAnalyzer(44100)
        val silence = pcm(4410 * 2).apply {
            while (hasRemaining()) putShort(0)
            flip()
        }
        var beats = 0
        var maxBass = 0f
        analyzer.analyzePcm16(silence, 2, 0L, HapticMode.COMBO, 0.75f,
            onBeat = { _, _, _, _ -> beats++ },
            onBass = { _, b -> maxBass = maxOf(maxBass, b) })
        assertEquals(0, beats)
        assertEquals(0f, maxBass, .0001f)
    }

    @Test
    fun hapticAnalyzerRejectsMidrangeVocals() {
        val rate = 44100
        val analyzer = HapticBeatAnalyzer(rate)
        val chunkFrames = 1024
        var beats = 0
        var maxBass = 0f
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
                onBass = { _, b -> maxBass = maxOf(maxBass, b) })
        }
        assertTrue("Expected vocal rejection, got $beats beats", beats <= 1)
        assertTrue("Expected zero bass on midrange vocals, got $maxBass", maxBass < 0.05f)
    }

    @Test
    fun hapticAnalyzerLocksOntoRhythmAndSeparatesKicksFromSnares() {
        val rate = 44100
        val analyzer = HapticBeatAnalyzer(rate)
        val chunkFrames = 1024
        var kickBeats = 0
        var snareBeats = 0
        var maxBass = 0f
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
                onBass = { _, b -> maxBass = maxOf(maxBass, b) })
        }
        assertTrue("Expected kick beats, got $kickBeats", kickBeats >= 3)
        assertTrue("Expected snare/high rhythm accents, got $snareBeats", snareBeats >= 2)
        assertTrue("Short dry kicks should not produce heavy continuous rumble, got $maxBass", maxBass < 0.45f)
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
                onBass = { _, b -> maxBass = maxOf(maxBass, b) })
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
                onBass = null)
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
        val processor = SoundProcessor(
            onHapticBass = { _, bass -> bassSamples.add(bass) },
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
        assertTrue("Expected elevated sustained sub-bass, got $lastBass", lastBass > .3f)
    }

    private fun pcm(samples: Int) = ByteBuffer.allocateDirect(samples * 2).order(ByteOrder.nativeOrder())
}
