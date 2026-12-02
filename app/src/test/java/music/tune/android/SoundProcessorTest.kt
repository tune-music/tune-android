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
        val halfBeatSamples = rate / 4 // 120 BPM (500 ms beat, 250 ms alternating kick / snare)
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
                onBeat = { _, _, _, isKick -> if (isKick) kickBeats++ else snareBeats++ },
                onBass = { _, b -> maxBass = maxOf(maxBass, b) })
        }
        assertTrue("Expected kick beats, got $kickBeats", kickBeats >= 3)
        assertTrue("Expected snare/high rhythm accents, got $snareBeats", snareBeats >= 2)
        assertTrue("Short dry kicks should not produce heavy continuous rumble, got $maxBass", maxBass < 0.45f)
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
