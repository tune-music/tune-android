package music.tune.android

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class AudioMood(val wire: String) {
    ACTIVE("active"),
    FUN("fun"),
    CALM("calm"),
    SAD("sad");

    companion object {
        fun fromWire(value: String?): AudioMood? = when (value?.lowercase(Locale.ROOT)) {
            "active" -> ACTIVE
            "fun" -> FUN
            "calm" -> CALM
            "sad" -> SAD
            else -> null
        }
    }
}

internal data class AudioProfile(
    val energy: Float,
    val bass: Float,
    val brightness: Float,
    val tempo: Float,
    val pulse: Float,
    val mood: AudioMood,
    val vocal: Float? = null,
    val timbre: FloatArray? = null,
) {
    fun toJson(): JSONObject {
        val round3 = { x: Float -> (x.coerceIn(0f, 1f) * 1000f).roundToInt() / 1000.0 }
        val round3s = { x: Float -> (x * 1000f).roundToInt() / 1000.0 }
        val t = (tempo.coerceIn(40f, 220f) * 10f).roundToInt() / 10.0
        return JSONObject()
            .put("v", 2)
            .put("energy", round3(energy))
            .put("bass", round3(bass))
            .put("brightness", round3(brightness))
            .put("tempo", t)
            .put("pulse", round3(pulse))
            .put("mood", mood.wire)
            .apply {
                vocal?.let { put("vocal", round3(it)) }
                timbre?.takeIf { it.size == 12 }?.let { arr ->
                    put("timbre", JSONArray(arr.map { round3s(it) }))
                }
            }
    }

    fun moodAffinity(target: AudioMood): Float {
        val tempoNorm = ((tempo - 95f) / 60f).coerceIn(0f, 1f)
        val raw = when (target) {
            AudioMood.SAD ->
                (1f - energy) * .45f + (1f - bass) * .30f + (1f - pulse) * .15f + (1f - brightness) * .10f
            AudioMood.CALM ->
                (1f - energy) * .50f + (1f - bass) * .25f + (1f - pulse) * .25f
            AudioMood.ACTIVE ->
                energy * .45f + pulse * .25f + bass * .20f + tempoNorm * .10f
            AudioMood.FUN ->
                energy * .35f + brightness * .30f + pulse * .25f + tempoNorm * .10f
        }
        return raw.coerceIn(0f, 1f)
    }

    fun bestMood(): AudioMood =
        AudioMood.entries.maxByOrNull { moodAffinity(it) } ?: AudioMood.CALM

    fun timbreSimilarity(other: AudioProfile): Float? {
        val a = timbre ?: return null
        val b = other.timbre ?: return null
        if (a.size != 12 || b.size != 12) return null
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in 0 until 12) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na) * sqrt(nb)
        if (denom < 1e-6f) return null
        return (dot / denom).coerceIn(-1f, 1f)
    }

    fun distance(other: AudioProfile): Float {
        val de = abs(energy - other.energy) * .36f
        val db = abs(bass - other.bass) * .34f
        val dp = abs(pulse - other.pulse) * .16f
        val dbr = abs(brightness - other.brightness) * .14f
        val scalar = (de + db + dp + dbr).coerceIn(0f, 1f)
        val sim = timbreSimilarity(other) ?: return scalar
        val timbreDist = ((1f - sim) * .5f).coerceIn(0f, 1f)
        return (.70f * scalar + .30f * timbreDist).coerceIn(0f, 1f)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioProfile) return false
        return energy == other.energy && bass == other.bass && brightness == other.brightness &&
            tempo == other.tempo && pulse == other.pulse && mood == other.mood &&
            vocal == other.vocal && (timbre contentEquals other.timbre)
    }

    override fun hashCode(): Int {
        var result = energy.hashCode()
        result = 31 * result + bass.hashCode()
        result = 31 * result + brightness.hashCode()
        result = 31 * result + tempo.hashCode()
        result = 31 * result + pulse.hashCode()
        result = 31 * result + mood.hashCode()
        result = 31 * result + (vocal?.hashCode() ?: 0)
        result = 31 * result + (timbre?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        fun fromJson(obj: JSONObject?): AudioProfile? {
            obj ?: return null
            if (!obj.has("energy") || !obj.has("bass")) return null
            val energy = obj.optDouble("energy", Double.NaN).toFloat()
            val bass = obj.optDouble("bass", Double.NaN).toFloat()
            if (!energy.isFinite() || !bass.isFinite()) return null
            val brightness = obj.optDouble("brightness", 0.5).toFloat().let { if (it.isFinite()) it else .5f }.coerceIn(0f, 1f)
            val tempo = obj.optDouble("tempo", 110.0).toFloat().let { if (it.isFinite()) it else 110f }.coerceIn(40f, 220f)
            val pulse = obj.optDouble("pulse", 0.35).toFloat().let { if (it.isFinite()) it else .35f }.coerceIn(0f, 1f)
            val vocal = if (obj.has("vocal")) {
                obj.optDouble("vocal", Double.NaN).toFloat().takeIf { it.isFinite() }?.coerceIn(0f, 1f)
            } else null
            val timbre = obj.optJSONArray("timbre")?.takeIf { it.length() == 12 }?.let { arr ->
                FloatArray(12) { i ->
                    val d = arr.optDouble(i, Double.NaN)
                    if (!d.isFinite()) return@let null
                    d.toFloat()
                }
            }
            val raw = AudioProfile(energy.coerceIn(0f, 1f), bass.coerceIn(0f, 1f), brightness, tempo, pulse, AudioMood.CALM, vocal, timbre)
            val mood = AudioMood.fromWire(obj.optString("mood", "")) ?: raw.bestMood()
            return raw.copy(mood = mood)
        }

        fun average(list: List<AudioProfile>): AudioProfile? {
            if (list.isEmpty()) return null
            val n = list.size.toFloat()
            val vocals = list.mapNotNull { it.vocal }
            val avgVocal = if (vocals.isNotEmpty()) vocals.sum() / vocals.size else null
            val timbres = list.mapNotNull { it.timbre?.takeIf { t -> t.size == 12 } }
            val avgTimbre = if (timbres.isNotEmpty()) {
                val sum = FloatArray(12)
                for (t in timbres) {
                    for (i in 0 until 12) sum[i] += t[i]
                }
                val norm = sqrt(sum.sumOf { (it * it).toDouble() }).toFloat()
                if (norm > 1e-6f) FloatArray(12) { sum[it] / norm } else null
            } else null
            val tmp = AudioProfile(
                energy = list.sumOf { it.energy.toDouble() }.toFloat() / n,
                bass = list.sumOf { it.bass.toDouble() }.toFloat() / n,
                brightness = list.sumOf { it.brightness.toDouble() }.toFloat() / n,
                tempo = list.sumOf { it.tempo.toDouble() }.toFloat() / n,
                pulse = list.sumOf { it.pulse.toDouble() }.toFloat() / n,
                mood = AudioMood.CALM,
                vocal = avgVocal,
                timbre = avgTimbre,
            )
            return tmp.copy(mood = tmp.bestMood())
        }
    }
}

private data class FrameStat(
    val rms: Float,
    val bassRms: Float,
    val highRms: Float,
    val vocalRms: Float,
    val zcrHz: Float,
)

internal class StreamingAudioAnalyzer(channels: Int, sampleRate: Int) {
    private val chCount = channels.coerceAtLeast(1)
    private val rate = sampleRate.coerceAtLeast(8_000)
    private val frameSamples = (rate / FRAMES_PER_SEC).coerceAtLeast(1)
    private val alphaLp = (1.0 - exp(-2.0 * PI * 180.0 / rate)).toFloat()
    private val alphaHp = (1.0 - exp(-2.0 * PI * 2000.0 / rate)).toFloat()
    private val alphaVHp = (1.0 - exp(-2.0 * PI * 300.0 / rate)).toFloat()
    private val alphaVLp = (1.0 - exp(-2.0 * PI * 3400.0 / rate)).toFloat()

    private val timbreHann = FloatArray(TIMBRE_WIN) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (TIMBRE_WIN - 1)))).toFloat()
    }
    private val timbreCoeffs = FloatArray(12) { i ->
        val hz = TIMBRE_BANDS[i].coerceAtMost(rate * 0.47f)
        val k = kotlin.math.round(TIMBRE_WIN * hz / rate.toDouble())
        (2.0 * cos(2.0 * PI * k / TIMBRE_WIN)).toFloat()
    }
    private val timbreBuf = FloatArray(TIMBRE_WIN)
    private var timbrePos = 0
    private val timbreSums = DoubleArray(12)
    private var timbreBlocks = 0

    private var chAccum = 0f
    private var chIdx = 0
    private var lp1 = 0f
    private var lp2 = 0f
    private var lpHi = 0f
    private var vHpLp = 0f
    private var vLp = 0f
    private var prevX = 0f
    private var curCount = 0
    private var sumSq = 0f
    private var bassSq = 0f
    private var highSq = 0f
    private var vocalSq = 0f
    private var zcrCount = 0
    private val frames = ArrayList<FrameStat>(1800)

    fun pushSample(sample: Float) {
        if (frames.size >= MAX_FRAMES) return
        chAccum += sample
        chIdx++
        if (chIdx < chCount) return
        val x = (chAccum / chCount).coerceIn(-2f, 2f)
        chAccum = 0f
        chIdx = 0

        lp1 += alphaLp * (x - lp1)
        lp2 += alphaLp * (lp1 - lp2)
        val bass = lp2

        lpHi += alphaHp * (x - lpHi)
        val high = x - lpHi

        vHpLp += alphaVHp * (x - vHpLp)
        val vAfterHp = x - vHpLp
        vLp += alphaVLp * (vAfterHp - vLp)
        val vocal = vLp

        if ((prevX < 0f) != (x < 0f)) zcrCount++
        prevX = x

        sumSq += x * x
        bassSq += bass * bass
        highSq += high * high
        vocalSq += vocal * vocal
        curCount++

        timbreBuf[timbrePos++] = x
        if (timbrePos >= TIMBRE_WIN) {
            var blockSq = 0f
            for (s in timbreBuf) blockSq += s * s
            val blockRms = sqrt(blockSq / TIMBRE_WIN)
            if (blockRms > 0.003f) {
                for (b in 0 until 12) {
                    val coeff = timbreCoeffs[b]
                    var s1 = 0f
                    var s2 = 0f
                    for (i in 0 until TIMBRE_WIN) {
                        val s0 = (timbreBuf[i] * timbreHann[i]) + coeff * s1 - s2
                        s2 = s1
                        s1 = s0
                    }
                    val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0f) / TIMBRE_WIN
                    timbreSums[b] += log10(power.toDouble() + 1e-8)
                }
                timbreBlocks++
            }
            timbrePos = 0
        }

        if (curCount >= frameSamples) {
            val n = curCount.toFloat()
            val secs = n / rate.toFloat()
            frames.add(
                FrameStat(
                    rms = sqrt(sumSq / n),
                    bassRms = sqrt(bassSq / n),
                    highRms = sqrt(highSq / n),
                    vocalRms = sqrt(vocalSq / n),
                    zcrHz = (zcrCount / secs) * .5f,
                )
            )
            curCount = 0
            sumSq = 0f
            bassSq = 0f
            highSq = 0f
            vocalSq = 0f
            zcrCount = 0
        }
    }

    val ready: Boolean get() = frames.size >= TARGET_READY_FRAMES
    val hasMinimum: Boolean get() = frames.size >= MIN_FINALIZE_FRAMES

    private fun finalizeTimbre(): FloatArray? {
        if (timbreBlocks < 8) return null
        val vec = DoubleArray(12) { timbreSums[it] / timbreBlocks }
        val mean = vec.sum() / 12.0
        for (i in 0 until 12) vec[i] -= mean
        val norm = sqrt(vec.sumOf { it * it })
        if (norm < 1e-6) return null
        return FloatArray(12) { (vec[it] / norm).toFloat() }
    }

    fun finalizeProfile(): AudioProfile? {
        val active = frames.filter { it.rms > .003f }
        if (active.size < 8 * FRAMES_PER_SEC) return null

        val rmsP75 = percentile(active.map { it.rms }, .75f)
        val bassP85 = percentile(active.map { it.bassRms }, .85f)
        val bassRatioP75 = percentile(active.map { it.bassRms / it.rms.coerceAtLeast(1e-6f) }, .75f)
        val highRatioP50 = percentile(active.map { it.highRms / it.rms.coerceAtLeast(1e-6f) }, .50f)
        val vocalRatioP50 = percentile(active.map { it.vocalRms / it.rms.coerceAtLeast(1e-6f) }, .50f)
        val zcrP50 = percentile(active.map { it.zcrHz }, .50f)

        val rmsDb = 20f * log10(rmsP75.coerceAtLeast(1e-6f))
        val loudnessScore = ((rmsDb + 26f) / 21f).coerceIn(0f, 1f).toDouble().pow(1.15).toFloat()

        val bassDb = 20f * log10(bassP85.coerceAtLeast(1e-6f))
        val bassLevel = ((bassDb + 26f) / 18f).coerceIn(0f, 1f)
        val bassRatio = ((bassRatioP75 - .16f) / .54f).coerceIn(0f, 1f)
        val bass = (.55f * bassRatio + .45f * bassLevel).coerceIn(0f, 1f)

        val highScore = ((highRatioP50 - .08f) / .42f).coerceIn(0f, 1f)
        val zcrScore = ((zcrP50 - 180f) / 1800f).coerceIn(0f, 1f)
        val brightness = (.65f * highScore + .35f * zcrScore).coerceIn(0f, 1f)

        val (tempo, pulse, meanOnset) = estimateTempo(frames)
        val onsetNorm = (meanOnset / rmsP75.coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val onsetScore = ((onsetNorm - .04f) / .24f).coerceIn(0f, 1f)
        val energy = (.40f * loudnessScore + .25f * onsetScore + .20f * pulse + .15f * bass).coerceIn(0f, 1f)

        val modVals = if (active.size >= 5) {
            (0..active.size - 5).map { i ->
                val a = active[i].vocalRms
                val b = active[i + 4].vocalRms
                abs(b - a) / (a + b + 1e-4f)
            }
        } else emptyList()
        val modP75 = percentile(modVals, .75f)
        val modScore = ((modP75 - .05f) / .28f).coerceIn(0f, 1f)
        val vocalRatioScore = ((vocalRatioP50 - .15f) / .45f).coerceIn(0f, 1f)
        val vocal = (vocalRatioScore * (.20f + .80f * modScore)).coerceIn(0f, 1f)

        val base = AudioProfile(energy, bass, brightness, tempo, pulse, AudioMood.CALM, vocal, finalizeTimbre())
        return base.copy(mood = base.bestMood())
    }

    private fun percentile(values: List<Float>, q: Float): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val idx = ((sorted.size - 1) * q.coerceIn(0f, 1f)).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun estimateTempo(all: List<FrameStat>): Triple<Float, Float, Float> {
        if (all.size < 4 * FRAMES_PER_SEC) return Triple(100f, 0f, 0f)
        val onsets = FloatArray(all.size - 1)
        var sum = 0f
        for (i in onsets.indices) {
            val d = (all[i + 1].rms - all[i].rms).coerceAtLeast(0f) +
                .8f * (all[i + 1].bassRms - all[i].bassRms).coerceAtLeast(0f)
            onsets[i] = d
            sum += d
        }
        val mean = sum / onsets.size
        var denom = 0f
        for (i in onsets.indices) {
            val centered = (onsets[i] - mean).coerceAtLeast(0f)
            onsets[i] = centered
            denom += centered * centered
        }
        if (denom < 1e-6f) return Triple(90f, 0f, mean)
        var bestLag = 20
        var bestWeighted = 0f
        var bestCorr = 0f
        val maxLag = minOf(40, onsets.size / 2)
        for (lag in 12..maxLag) {
            var num = 0f
            for (i in 0 until onsets.size - lag) num += onsets[i] * onsets[i + lag]
            val corr = (num / denom).coerceIn(0f, 1f)
            val bpm = FRAMES_PER_SEC * 60f / lag
            val prior = exp(-0.5 * (ln((bpm / 118f).toDouble()) / 0.38).pow(2)).toFloat()
            val weighted = corr * prior
            if (weighted > bestWeighted) {
                bestWeighted = weighted
                bestCorr = corr
                bestLag = lag
            }
        }
        val tempo = (FRAMES_PER_SEC * 60f / bestLag).coerceIn(60f, 200f)
        val pulse = (bestCorr * 1.45f).coerceIn(0f, 1f)
        return Triple(tempo, pulse, mean)
    }

    companion object {
        private const val FRAMES_PER_SEC = 40
        private const val MIN_FINALIZE_FRAMES = 10 * FRAMES_PER_SEC
        private const val TARGET_READY_FRAMES = 45 * FRAMES_PER_SEC
        private const val MAX_FRAMES = 90 * FRAMES_PER_SEC
        private const val TIMBRE_WIN = 512
        private val TIMBRE_BANDS = floatArrayOf(
            55f, 85f, 130f, 200f, 310f, 480f, 740f, 1150f, 1780f, 2750f, 4200f, 5100f
        )
    }
}

internal class AudioProfileStore(
    context: Context,
    private val catalogProfile: (String) -> AudioProfile?,
) {
    private val file = File(context.filesDir, "audio-profiles.json")
    private val lock = Any()
    private var loaded = false
    private val profiles = mutableMapOf<String, AudioProfile>()
    private val failed = mutableSetOf<String>()
    private val busy = AtomicBoolean(false)

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (file.isFile) {
            optional {
                val obj = JSONObject(file.readText(Charsets.UTF_8))
                obj.keys().forEach { id ->
                    AudioProfile.fromJson(obj.optJSONObject(id))?.let { profiles[id] = it }
                }
            }
        }
    }

    fun get(trackId: String): AudioProfile? {
        val cached = synchronized(lock) {
            ensureLoadedLocked()
            profiles[trackId]
        }
        return cached ?: catalogProfile(trackId)
    }

    fun put(trackId: String, profile: AudioProfile) {
        val snapshot = synchronized(lock) {
            ensureLoadedLocked()
            failed.remove(trackId)
            profiles[trackId] = profile
            JSONObject().also { obj -> profiles.forEach { (id, p) -> obj.put(id, p.toJson()) } }
        }
        optional { writeFileAtomically(file, snapshot.toString()) }
    }

    fun ensureAnalyzed(ids: List<String>, scope: CoroutineScope, resolveUri: (String) -> android.net.Uri?) {
        if (ids.isEmpty() || busy.get()) return
        val need = synchronized(lock) {
            ensureLoadedLocked()
            ids.filter { it !in profiles && it !in failed && catalogProfile(it) == null }.take(4)
        }
        if (need.isEmpty() || !busy.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                for (id in need) {
                    val uri = optional { resolveUri(id) }
                    val profile = uri?.let { decodePcmAndAnalyze(it) }
                    if (profile != null) {
                        put(id, profile)
                    } else {
                        synchronized(lock) { failed.add(id) }
                    }
                    kotlinx.coroutines.delay(400)
                }
            } finally {
                busy.set(false)
            }
        }
    }

    private fun decodePcmAndAnalyze(uri: android.net.Uri): AudioProfile? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (uri.scheme == "file" && uri.path != null) {
                extractor.setDataSource(uri.path!!)
            } else {
                extractor.setDataSource(uri.toString(), mapOf("User-Agent" to "Yandex-Music-API"))
            }
            val trackIndex = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var rate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44_100
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var analyzer = StreamingAudioAnalyzer(channels, rate)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var pushedSamples = 0L
            val maxSamples = rate.toLong() * channels.coerceAtLeast(1) * 60L

            while (!outputDone && pushedSamples < maxSamples) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        val size = if (buf != null) extractor.readSampleData(buf, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        rate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        analyzer = StreamingAudioAnalyzer(channels, rate)
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.order(ByteOrder.nativeOrder())
                            while (outBuf.remaining() >= 2 && pushedSamples < maxSamples) {
                                analyzer.pushSample(outBuf.short / 32768f)
                                pushedSamples++
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
            return analyzer.finalizeProfile()
        } catch (_: Throwable) {
            return null
        } finally {
            optional { codec?.stop() }
            optional { codec?.release() }
            optional { extractor.release() }
        }
    }
}

@OptIn(UnstableApi::class)
internal class AudioProfileProcessor(
    private val store: AudioProfileStore,
    private val scope: CoroutineScope,
    private val currentTrackId: () -> String?,
) : BaseAudioProcessor() {
    private var activeId: String? = null
    private var analyzer: StreamingAudioAnalyzer? = null
    private var saved = false

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) inputAudioFormat else AudioFormat.NOT_SET

    private fun flushAnalyzer(force: Boolean) {
        val id = activeId ?: return
        val current = analyzer ?: return
        if (saved) return
        if (current.ready || (force && current.hasMinimum)) {
            val profile = current.finalizeProfile() ?: return
            saved = true
            scope.launch(Dispatchers.IO) { optional { store.put(id, profile) } }
        }
    }

    override fun onFlush() {
        optional {
            flushAnalyzer(force = true)
            val id = currentTrackId()
            activeId = id
            saved = id != null && store.get(id) != null
            analyzer = if (id != null && !saved && inputAudioFormat.channelCount > 0 && inputAudioFormat.sampleRate > 0) {
                StreamingAudioAnalyzer(inputAudioFormat.channelCount, inputAudioFormat.sampleRate)
            } else null
        }
    }

    override fun onReset() {
        optional { flushAnalyzer(force = true) }
        activeId = null
        analyzer = null
        saved = false
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        optional {
            val cur = currentTrackId()
            if (cur != activeId) {
                flushAnalyzer(force = true)
                activeId = cur
                saved = cur != null && store.get(cur) != null
                analyzer = if (cur != null && !saved && inputAudioFormat.channelCount > 0 && inputAudioFormat.sampleRate > 0) {
                    StreamingAudioAnalyzer(inputAudioFormat.channelCount, inputAudioFormat.sampleRate)
                } else null
            }
            val a = analyzer
            if (a != null && !saved) {
                val dup = inputBuffer.duplicate().order(ByteOrder.nativeOrder())
                while (dup.remaining() >= 2) {
                    a.pushSample(dup.short / 32768f)
                    if (a.ready) {
                        flushAnalyzer(force = false)
                        break
                    }
                }
            }
        }
        val output = replaceOutputBuffer(inputBuffer.remaining())
        output.put(inputBuffer)
        output.flip()
    }
}

internal enum class WaveDiversity { ANY, FAVORITE, DISCOVER, POPULAR }
internal enum class WaveLanguage {
    RUSSIAN, FOREIGN, INSTRUMENTAL;
    companion object {
        fun fromWire(value: String?): WaveLanguage? = when (value?.trim()?.lowercase(Locale.ROOT)) {
            "russian" -> RUSSIAN
            "foreign" -> FOREIGN
            "instrumental" -> INSTRUMENTAL
            else -> null
        }
    }
}

internal fun waveGenreFamily(code: String): String = when (code.trim().lowercase(Locale.ROOT)) {
    "rusrock", "rock", "allrock", "punk", "indie", "local-indie", "metal", "alternative",
    "postpunk", "grunge", "hardrock", "hard-rock", "progrock", "folkrock", "newwave", "stonerrock" -> "rock"
    "rap", "rusrap", "foreignrap", "hiphop", "hip-hop", "trap", "phonk" -> "rap"
    "pop", "ruspop", "dance", "disco", "kpop", "estrada", "rusestrada", "shanson" -> "pop"
    "electronics", "electronic", "house", "techno", "edm", "dnb", "trance", "dubstep",
    "ambient", "lofi", "lo-fi", "synthpop", "idm", "breakbeat" -> "electronic"
    "jazz", "blues", "soul", "rnb", "funk" -> "jazz_soul"
    "classical", "neoclassical", "soundtrack", "instrumental", "classic" -> "classical"
    "folk", "rusfolk", "ethnic", "bard" -> "folk"
    else -> "other"
}

internal data class WaveContext(
    val targetMood: AudioMood? = null,
    val diversity: WaveDiversity = WaveDiversity.ANY,
    val focusArtist: String? = null,
    val blockedWave: Boolean = false,
    val centroid: AudioProfile? = null,
    val targetGenres: Set<String> = emptySet(),
    val targetLanguage: WaveLanguage? = null,
    val targetEpoch: IntRange? = null,
    val recentGenres: Map<String, Float> = emptyMap(),
    val recentGenreTracks: Int = 0,
    val yandexEnergy: Float? = null,
    val yandexBpm: Float? = null,
    val repelledArtists: Set<String> = emptySet(),
    val repelledGenres: Set<String> = emptySet(),
) {
    companion object {
        fun fromSeeds(
            seeds: List<String>,
            recentProfiles: List<AudioProfile>,
            recentTracks: List<Track> = emptyList(),
            repelledArtists: Set<String> = emptySet(),
            repelledGenres: Set<String> = emptySet(),
        ): WaveContext {
            var mood: AudioMood? = null
            var diversity = WaveDiversity.ANY
            var focusArtist: String? = null
            var blocked = false
            val targetGenres = linkedSetOf<String>()
            var targetLanguage: WaveLanguage? = null
            var targetEpoch: IntRange? = null
            for (seed in seeds) {
                when (seed) {
                    "settingMoodEnergy:sad", "mood:sad" -> mood = AudioMood.SAD
                    "settingMoodEnergy:calm", "activity:fall-asleep", "activity:work-background", "mood:calm", "mood:chill" -> mood = AudioMood.CALM
                    "settingMoodEnergy:active", "activity:workout", "activity:wake-up", "mood:energetic", "mood:workout" -> mood = AudioMood.ACTIVE
                    "settingMoodEnergy:fun", "activity:road-trip", "mood:happy", "mood:party" -> mood = AudioMood.FUN
                    "settingDiversity:favorite" -> diversity = WaveDiversity.FAVORITE
                    "settingDiversity:discover" -> diversity = WaveDiversity.DISCOVER
                    "settingDiversity:popular" -> diversity = WaveDiversity.POPULAR
                    "settingLanguage:russian" -> targetLanguage = WaveLanguage.RUSSIAN
                    "settingLanguage:not-russian" -> targetLanguage = WaveLanguage.FOREIGN
                    "settingLanguage:without-words" -> targetLanguage = WaveLanguage.INSTRUMENTAL
                    "epoch:seventies" -> targetEpoch = 1970..1979
                    "epoch:eighties" -> targetEpoch = 1980..1989
                    "epoch:nineties" -> targetEpoch = 1990..1999
                    "epoch:twothousands" -> targetEpoch = 2000..2009
                    "epoch:twenty-tens" -> targetEpoch = 2010..2019
                    "epoch:twenty-twenties" -> targetEpoch = 2020..2029
                    "epoch:new" -> targetEpoch = 2023..2100
                    else -> when {
                        seed.startsWith("artist:") -> focusArtist = seed.removePrefix("artist:").takeIf(String::isNotBlank)
                        seed.startsWith("genre:") -> seed.removePrefix("genre:").trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty)?.let(targetGenres::add)
                        seed.contains("children") || seed.contains("podcast") || seed.contains("audiobook") -> blocked = true
                        seed.startsWith("mix-by-mood:") -> {
                            val part = seed.removePrefix("mix-by-mood:")
                            when {
                                "sad" in part -> mood = AudioMood.SAD
                                "calm" in part || "chill" in part -> mood = AudioMood.CALM
                                "fun" in part || "happy" in part -> mood = AudioMood.FUN
                                "active" in part || "energetic" in part -> mood = AudioMood.ACTIVE
                            }
                        }
                    }
                }
            }
            val recentGenres = linkedMapOf<String, Float>()
            var recentGenreTracks = 0
            var eSum = 0f
            var eCnt = 0
            var bSum = 0f
            var bCnt = 0
            recentTracks.forEachIndexed { idx, t ->
                val recency = 0.6f + 0.4f * ((idx + 1).toFloat() / recentTracks.size.coerceAtLeast(1))
                if (t.genres.isNotEmpty()) {
                    recentGenreTracks++
                    for (g in t.genres) {
                        val code = g.trim().lowercase(Locale.ROOT)
                        if (code.isNotEmpty()) recentGenres[code] = (recentGenres[code] ?: 0f) + recency
                    }
                }
                t.waveEnergy?.takeIf { it.isFinite() }?.let { eSum += it; eCnt++ }
                t.waveBpm?.takeIf { it in 30f..240f }?.let { bSum += it; bCnt++ }
            }
            return WaveContext(
                targetMood = mood,
                diversity = diversity,
                focusArtist = focusArtist,
                blockedWave = blocked,
                centroid = AudioProfile.average(recentProfiles),
                targetGenres = targetGenres,
                targetLanguage = targetLanguage,
                targetEpoch = targetEpoch,
                recentGenres = recentGenres,
                recentGenreTracks = recentGenreTracks,
                yandexEnergy = if (eCnt > 0) (eSum / eCnt).coerceIn(0f, 1f) else null,
                yandexBpm = if (bCnt > 0) (bSum / bCnt) else null,
                repelledArtists = repelledArtists,
                repelledGenres = repelledGenres,
            )
        }
    }
}

internal fun writeFileAtomically(target: File, content: String) {
    val parent = target.parentFile
    if (parent != null && !parent.exists()) parent.mkdirs()
    val tmp = File(parent, "${target.name}.tmp")
    tmp.writeText(content, Charsets.UTF_8)
    if (!tmp.renameTo(target)) {
        target.writeText(content, Charsets.UTF_8)
        tmp.delete()
    }
}

internal class WaveTaste(filesDir: File) {
    constructor(context: Context) : this(context.filesDir)

    private val file = File(filesDir, "wave-taste.json")
    private val lock = Any()
    private var loaded = false
    private val artistIds = mutableMapOf<String, Pair<Double, Long>>()
    private val artistNames = mutableMapOf<String, Pair<Double, Long>>()
    private val trackScores = mutableMapOf<String, Pair<Double, Long>>()
    private val similar = mutableMapOf<String, Pair<Long, Set<String>>>()
    private val simBusy = AtomicBoolean(false)
    private val sessionRepelledArtists = mutableSetOf<String>()
    private val sessionRepelledGenres = mutableSetOf<String>()

    fun resetWaveSession() {
        synchronized(lock) {
            sessionRepelledArtists.clear()
            sessionRepelledGenres.clear()
        }
    }

    fun sessionRepelled(): Pair<Set<String>, Set<String>> = synchronized(lock) {
        sessionRepelledArtists.toSet() to sessionRepelledGenres.toSet()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        optional {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            readMap(root.optJSONObject("artistIds"), artistIds)
            readMap(root.optJSONObject("artistNames"), artistNames)
            readMap(root.optJSONObject("tracks"), trackScores)
            val sim = root.optJSONObject("similar")
            sim?.keys()?.forEach { id ->
                val e = sim.optJSONObject(id) ?: return@forEach
                val at = e.optLong("at", 0L)
                val ids = e.arr("ids").items().mapNotNull { it.asId() }.toSet()
                similar[id] = at to ids
            }
        }
    }

    private fun readMap(obj: JSONObject?, dst: MutableMap<String, Pair<Double, Long>>) {
        obj ?: return
        obj.keys().forEach { k ->
            val arr = obj.optJSONArray(k) ?: return@forEach
            if (arr.length() >= 2) {
                val s = arr.optDouble(0, 0.0)
                val ts = arr.optLong(1, 0L)
                if (s.isFinite() && ts > 0L) dst[k] = s to ts
            }
        }
    }

    private fun saveLocked() {
        val writeMap = { m: Map<String, Pair<Double, Long>> ->
            JSONObject().apply {
                m.forEach { (k, v) -> put(k, org.json.JSONArray(listOf(v.first, v.second))) }
            }
        }
        val simObj = JSONObject().apply {
            similar.forEach { (id, v) ->
                put(id, JSONObject().put("at", v.first).put("ids", org.json.JSONArray(v.second.toList())))
            }
        }
        val root = JSONObject()
            .put("artistIds", writeMap(artistIds))
            .put("artistNames", writeMap(artistNames))
            .put("tracks", writeMap(trackScores))
            .put("similar", simObj)
        optional { writeFileAtomically(file, root.toString()) }
    }

    private fun nowSec() = System.currentTimeMillis() / 1000L

    private fun decay(score: Double, since: Long, at: Long): Double =
        score * Math.pow(0.5, (at - since).coerceAtLeast(0L) / (HALF_LIFE * DAY))

    private fun bump(map: MutableMap<String, Pair<Double, Long>>, key: String, change: Double, at: Long) {
        val prev = map[key]?.let { (s, since) -> decay(s, since, at) } ?: 0.0
        map[key] = (prev + change).coerceIn(TASTE_MIN, TASTE_MAX) to at
    }

    fun react(kind: String, track: Track, playedSec: Double? = null) {
        val len = track.duration / 1000.0
        val aDelta = when (kind) {
            "trackFinished" -> if (len <= 0.0 || (playedSec ?: len) / len >= 0.7) 1.0 else 0.0
            "skip" -> if (playedSec != null && playedSec < 30.0) -1.0 else 0.0
            "like" -> 3.0
            "unlike" -> -3.0
            "dislike" -> -5.0
            "undislike" -> 5.0
            else -> 0.0
        }
        val tDelta = when (kind) {
            "trackFinished" -> if (len <= 0.0 || (playedSec ?: len) / len >= 0.7) 1.5 else 0.0
            "skip" -> if (playedSec != null && playedSec < 30.0) -2.0 else 0.0
            "like" -> 4.0
            "unlike" -> -3.0
            "dislike" -> -8.0
            "undislike" -> 5.0
            else -> 0.0
        }
        if (aDelta == 0.0 && tDelta == 0.0) return
        val ids = track.artists.map { it.id }.filter { it.isNotBlank() && !AlternateVersions.isSyntheticArtistId(it) }
        val allArtistIds = track.artists.map { it.id }.filter(String::isNotBlank)
        val names = track.artists.map { normName(it.title) }.filter(String::isNotEmpty)
        val trackGenres = track.genres.map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty)
        val isFastSkip = kind == "skip" && playedSec != null && playedSec < 30.0
        synchronized(lock) {
            ensureLoadedLocked()
            if (kind == "dislike" || isFastSkip) {
                sessionRepelledArtists.addAll(allArtistIds)
                sessionRepelledArtists.addAll(names)
                sessionRepelledGenres.addAll(trackGenres)
            } else if (kind == "like" || kind == "undislike") {
                sessionRepelledArtists.removeAll(allArtistIds)
                sessionRepelledArtists.removeAll(names)
                sessionRepelledGenres.removeAll(trackGenres)
            }
            val at = nowSec()
            if (aDelta != 0.0) {
                ids.forEach { bump(artistIds, it, aDelta, at) }
                names.forEach { bump(artistNames, it, aDelta, at) }
            }
            if (tDelta != 0.0 && track.id.isNotBlank()) bump(trackScores, track.id, tDelta, at)
            saveLocked()
        }
    }

    fun likedArtists(): List<String> = synchronized(lock) {
        ensureLoadedLocked()
        val at = nowSec()
        artistIds.entries
            .map { (id, v) -> id to decay(v.first, v.second, at) }
            .filter { it.second >= 1.0 }
            .sortedByDescending { it.second }
            .take(20)
            .map { it.first }
    }

    fun loadSimilar(seeds: List<String>, scope: CoroutineScope, fetchSimilar: suspend (String) -> List<String>) {
        val need = synchronized(lock) {
            ensureLoadedLocked()
            val at = nowSec()
            seeds.filter { id ->
                id.isNotBlank() && !AlternateVersions.isSyntheticArtistId(id) &&
                    similar[id]?.let { (since, _) -> at - since > 7 * DAY.toLong() } != false
            }.take(3)
        }
        if (need.isEmpty() || !simBusy.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                for (id in need) {
                    val fetched = optional { fetchSimilar(id) } ?: continue
                    synchronized(lock) {
                        ensureLoadedLocked()
                        similar[id] = nowSec() to fetched.toSet()
                        saveLocked()
                    }
                }
            } finally {
                simBusy.set(false)
            }
        }
    }

    fun scoreWaveCandidate(
        track: Track,
        likedTrack: Boolean,
        inHistory: Boolean,
        isUgc: Boolean,
        profile: AudioProfile?,
        ctx: WaveContext,
        recentArtistIds: Set<String>,
        recentArtistNames: Set<String>,
        likedArtistIds: List<String>,
    ): Double? = synchronized(lock) {
        ensureLoadedLocked()
        scoreWaveCandidateLocked(
            at = nowSec(),
            trackId = track.id,
            artistIdList = track.artists.map { it.id }.filter(String::isNotBlank),
            artistNameList = track.artists.map { it.title }.filter(String::isNotBlank),
            likedTrack = likedTrack,
            inHistory = inHistory,
            isUgc = isUgc,
            profile = profile,
            ctx = ctx,
            recentArtistIds = recentArtistIds,
            recentArtistNames = recentArtistNames,
            likedArtistIds = likedArtistIds,
            genres = track.genres,
            language = track.language,
            year = track.year,
            similarArtists = track.similarArtists,
        )
    }

    internal fun setScoreForTest(trackId: String? = null, artistId: String? = null, artistName: String? = null, score: Double) {
        synchronized(lock) {
            ensureLoadedLocked()
            val at = nowSec()
            trackId?.let { trackScores[it] = score to at }
            artistId?.let { artistIds[it] = score to at }
            artistName?.let { artistNames[normName(it)] = score to at }
        }
    }

    private fun genresMatchTarget(candGenres: List<String>, targetGenres: Set<String>): Boolean {
        if (candGenres.isEmpty()) return false
        return candGenres.any { g ->
            val code = g.trim().lowercase(Locale.ROOT)
            if (code in targetGenres) return@any true
            val fam = waveGenreFamily(code)
            fam != "other" && targetGenres.any { waveGenreFamily(it) == fam }
        }
    }

    internal fun scoreWaveCandidateLocked(
        at: Long,
        trackId: String,
        artistIdList: List<String>,
        artistNameList: List<String>,
        likedTrack: Boolean,
        inHistory: Boolean,
        isUgc: Boolean,
        profile: AudioProfile?,
        ctx: WaveContext,
        recentArtistIds: Set<String>,
        recentArtistNames: Set<String>,
        likedArtistIds: List<String>,
        genres: List<String> = emptyList(),
        language: String? = null,
        year: Int? = null,
        similarArtists: List<String> = emptyList(),
    ): Double? {
        if (ctx.blockedWave) return null
        if (ctx.diversity == WaveDiversity.FAVORITE && !likedTrack && !inHistory) return null
        if (ctx.diversity == WaveDiversity.DISCOVER && (likedTrack || inHistory)) return null
        ctx.focusArtist?.let { focus ->
            val direct = focus in artistIdList
            val sim = similar[focus]?.second?.any { it in artistIdList } == true || focus in similarArtists
            if (!direct && !sim) return null
        }
        if (ctx.targetGenres.isNotEmpty() && !genresMatchTarget(genres, ctx.targetGenres)) return null
        ctx.targetLanguage?.let { targetLang ->
            val candLang = WaveLanguage.fromWire(language)
            when (targetLang) {
                WaveLanguage.INSTRUMENTAL -> {
                    val acousticInst = profile?.vocal?.let { it < 0.22f } == true
                    if (candLang != WaveLanguage.INSTRUMENTAL && !acousticInst) return null
                }
                WaveLanguage.RUSSIAN, WaveLanguage.FOREIGN -> {
                    if (candLang != targetLang) return null
                }
            }
        }
        ctx.targetEpoch?.let { range ->
            val y = year ?: return null
            if (y !in range) return null
        }

        val trTaste = trackScores[trackId]?.let { (s, since) -> decay(s, since, at) } ?: 0.0
        if (trTaste <= TASTE_BLOCK) return null

        val idTastes = artistIdList.map { id -> artistIds[id]?.let { (s, since) -> decay(s, since, at) } ?: 0.0 }
        if (idTastes.any { it <= TASTE_BLOCK }) return null

        val normNames = artistNameList.map(::normName).filter(String::isNotEmpty)
        val nameTastes = normNames.map { n -> artistNames[n]?.let { (s, since) -> decay(s, since, at) } ?: 0.0 }
        if (nameTastes.any { it <= TASTE_BLOCK }) return null

        if (artistIdList.any { it in ctx.repelledArtists } || normNames.any { it in ctx.repelledArtists }) {
            return null
        }

        var moodBonus = 0.0
        ctx.targetMood?.let { target ->
            val p = profile ?: return null
            when (target) {
                AudioMood.SAD, AudioMood.CALM -> if (p.bass > .52f || p.energy > .58f || p.pulse > .68f) return null
                AudioMood.ACTIVE -> if (p.energy < .35f) return null
                AudioMood.FUN -> if (p.energy < .25f) return null
            }
            val aff = p.moodAffinity(target)
            if (aff < .45f) return null
            moodBonus += (aff - .45f) * 4.0
        }
        ctx.yandexEnergy?.let { ye ->
            if (profile != null) {
                if ((ye < .40f && profile.energy > .72f) || (ye > .76f && profile.energy < .25f)) return null
                val eClose = (1f - abs(profile.energy - ye) / .45f).coerceIn(0f, 1f)
                moodBonus += eClose * .8
                ctx.yandexBpm?.let { ybpm ->
                    val diff = minOf(abs(profile.tempo - ybpm), minOf(abs(profile.tempo - ybpm * .5f), abs(profile.tempo * .5f - ybpm)))
                    moodBonus += (1f - diff / 35f).coerceIn(0f, 1f) * .4
                }
            } else if (ye < .38f) {
                return null
            }
        }
        ctx.centroid?.let { centroid ->
            if (profile != null) {
                val dist = profile.distance(centroid)
                if (dist > .46f || (centroid.bass < .38f && profile.bass > .62f) || (centroid.energy < .40f && profile.energy > .70f)) {
                    return null
                }
                moodBonus += (1f - (dist / .46f)).coerceIn(0f, 1f) * 1.5
                profile.timbreSimilarity(centroid)?.let { sim ->
                    moodBonus += sim.coerceIn(0f, 1f) * .8
                }
            } else if (centroid.energy < .42f && centroid.bass < .42f) {
                return null
            }
        }

        val sameRecentArtist = artistIdList.any { it in recentArtistIds } || normNames.any { it in recentArtistNames }
        fun similarTo(seed: String) = similar[seed]?.second?.any { it in artistIdList } == true
        val simRecentCount = recentArtistIds.count(::similarTo) + similarArtists.count { it in recentArtistIds }
        val simLikedCount = likedArtistIds.count(::similarTo) + similarArtists.count { it in likedArtistIds }

        var genreBonus = 0.0
        if (ctx.recentGenres.isNotEmpty() && genres.isNotEmpty()) {
            val totalW = ctx.recentGenres.values.sum().coerceAtLeast(1e-3f)
            var exactW = 0f
            var famW = 0f
            for (g in genres) {
                val code = g.trim().lowercase(Locale.ROOT)
                exactW += ctx.recentGenres[code] ?: 0f
                val fam = waveGenreFamily(code)
                if (fam != "other") {
                    ctx.recentGenres.forEach { (rg, rw) -> if (waveGenreFamily(rg) == fam) famW += rw }
                }
            }
            if (exactW == 0f && famW == 0f && ctx.recentGenreTracks >= 3 && !sameRecentArtist && simRecentCount == 0 && !likedTrack) {
                return null
            }
            genreBonus += (exactW / totalW).coerceIn(0f, 1f) * 1.8 + (famW / totalW).coerceIn(0f, 1f) * 0.9
        }
        if (ctx.repelledGenres.isNotEmpty() && genres.isNotEmpty()) {
            val repelledFams = ctx.repelledGenres.map(::waveGenreFamily).filter { it != "other" }.toSet()
            val normGenres = genres.map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty)
            fun isRepelled(code: String) = code in ctx.repelledGenres || waveGenreFamily(code) in repelledFams
            if (normGenres.isNotEmpty() && normGenres.all(::isRepelled) && !likedTrack) {
                return null
            } else if (normGenres.any(::isRepelled)) {
                genreBonus -= 1.2
            }
        }

        var total = 0.0
        if (likedTrack) total += 2.0
        if (inHistory) total += 1.0
        if (isUgc && likedTrack && ctx.targetMood == null && ctx.centroid == null) total += 0.5
        total += trTaste.coerceIn(-3.0, 3.0)

        if (sameRecentArtist) {
            total += 2.0
        }
        val bestIdTaste = idTastes.maxOrNull() ?: Double.NEGATIVE_INFINITY
        val bestNameTaste = nameTastes.maxOrNull() ?: Double.NEGATIVE_INFINITY
        val bestArtistTaste = maxOf(bestIdTaste, bestNameTaste)
        if (bestArtistTaste.isFinite()) total += bestArtistTaste.coerceIn(-2.0, 3.0)

        val simScore = simLikedCount * 2.0 + simRecentCount
        total += minOf(simScore, 2.5)
        total += moodBonus + genreBonus
        return total
    }

    companion object {
        const val WAVE_PASS = 2.0
        private const val TASTE_MIN = -10.0
        private const val TASTE_MAX = 10.0
        private const val TASTE_BLOCK = -3.0
        private const val DAY = 86_400.0
        private const val HALF_LIFE = 60.0

        fun normName(name: String): String =
            name.trim().lowercase(Locale.ROOT).replace('ё', 'е')

        fun pickWeighted(scores: List<Double>, random: Double): Int? {
            val total = scores.sum()
            if (scores.isEmpty() || total <= 0.0) return null
            var at = random.coerceIn(0.0, 0.999999) * total
            scores.forEachIndexed { index, score ->
                at -= score
                if (at < 0.0) return index
            }
            return scores.lastIndex
        }
    }
}
