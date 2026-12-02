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
        val silence = pcm(4096).apply {
            while (hasRemaining()) putShort(0)
            flip()
        }
        val frame = analyzer.analyzePcm16(silence, 2, HapticMode.COMBO, sensitivity = .75f)
        assertEquals(0f, frame.beatStrength, .0001f)
        assertEquals(0f, frame.bassLevel, .0001f)
    }

    @Test
    fun hapticAnalyzerDetectsBassKicksAndRespectsCooldown() {
        val rate = 44100
        val analyzer = HapticBeatAnalyzer(rate)
        val chunkFrames = 1024
        val detectedBeats = mutableListOf<Int>()
        val totalChunks = 45
        for (chunk in 0 until totalChunks) {
            val buffer = pcm(chunkFrames * 2)
            for (i in 0 until chunkFrames) {
                val globalFrame = chunk * chunkFrames + i
                val posInBeat = globalFrame % (rate * 4 / 10)
                val env = if (posInBeat < rate / 10) {
                    1f - (posInBeat.toFloat() / (rate / 10))
                } else {
                    0f
                }
                val sample = (sin(globalFrame * 2 * PI * 75 / rate) * 26000 * env).roundToInt()
                    .coerceIn(-32768, 32767).toShort()
                buffer.putShort(sample)
                buffer.putShort(sample)
            }
            buffer.flip()
            val frame = analyzer.analyzePcm16(buffer, 2, HapticMode.BEATS, sensitivity = .8f)
            if (frame.beatStrength > 0f) detectedBeats.add(chunk)
            assertEquals(0f, frame.bassLevel, .0001f)
        }
        assertTrue("Expected at least 2 beats, got $detectedBeats", detectedBeats.size >= 2)
        for (i in 1 until detectedBeats.size) {
            val gapMs = (detectedBeats[i] - detectedBeats[i - 1]) * chunkFrames * 1000f / rate
            assertTrue("Cooldown violated: gap=${gapMs}ms", gapMs >= 110f)
        }
    }

    @Test
    fun hapticAnalyzerTracksSustainedBassAndLeavesDryPcmUntouched() {
        val framesOut = mutableListOf<HapticFrame>()
        val processor = SoundProcessor(
            tuning = { PcmTuning(haptics = true, hapticsMode = HapticMode.BASS, hapticsSensitivity = .7f) },
            hapticsSink = { framesOut.add(it) },
        )
        processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_16BIT))
        processor.flush()

        val input = pcm(4096)
        val expected = ShortArray(4096)
        for (i in 0 until 2048) {
            val sample = (sin(i * 2 * PI * 70 / 44100) * 20000).roundToInt().toShort()
            expected[i * 2] = sample
            expected[i * 2 + 1] = sample
            input.putShort(sample)
            input.putShort(sample)
        }
        input.flip()
        processor.queueInput(input)
        val output = processor.output
        assertEquals(4096 * 2, output.remaining())
        for (value in expected) assertEquals(value, output.short)
        assertTrue(framesOut.isNotEmpty())
        val last = framesOut.last()
        assertEquals(0f, last.beatStrength, .0001f)
        assertTrue("Expected elevated bass level, got ${last.bassLevel}", last.bassLevel > .2f)
    }

    private fun pcm(samples: Int) = ByteBuffer.allocateDirect(samples * 2).order(ByteOrder.nativeOrder())
}
