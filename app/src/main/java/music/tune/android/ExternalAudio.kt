package music.tune.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.OutputStream
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.ceil

internal enum class ExternalAudioSource(val shortName: String, val displayName: String) {
    MP3UK("MP3uk", "MP3uk"),
    HITMOTOP("Hitmotop", "Hitmotop"),
    LMUSIC("LMusic", "LMusic"),
    MP3PM("MP3.pm", "MP3.pm"),
    JIOSAAVN("JioSaavn", "JioSaavn"),
    SOUNDCLOUD("SoundCloud", "SoundCloud"),
    YOUTUBE_MUSIC("YT Music", "YouTube Music"),
    AUDIUS("Audius", "Audius"),
    INVIDIOUS("Invidious", "Invidious"),
}

internal data class ExternalAudioCandidate(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val source: ExternalAudioSource,
    val streamUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val isHls: Boolean = false,
)

internal data class ExternalAudioHit(
    val source: ExternalAudioSource,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val title: String = "",
    val artist: String = "",
    val durationMs: Long = 0,
    val isHls: Boolean = false,
    val supportsRange: Boolean = true,
    val fetchedAtMs: Long = System.currentTimeMillis(),
)

internal data class StreamProbeResult(val ok: Boolean, val supportsRange: Boolean)

internal data class SoundCloudTranscoding(
    val url: String,
    val isHls: Boolean,
    val priority: Int,
)

private val HLS_MAP_URI_RE = Regex("""URI="([^"]+)"|URI=([^,\s]+)""")
private val SC_CLIENT_ID_JSON_RE = Regex("""client_id\s*:\s*"([a-zA-Z0-9]{32})"""")
private val SC_CLIENT_ID_QUERY_RE = Regex("""client_id=([a-zA-Z0-9]{32})""")

internal fun resolveHttpsUrl(raw: String, baseUrl: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val resolved = if (trimmed.startsWith("https://")) {
        trimmed
    } else {
        try {
            java.net.URI(baseUrl).resolve(trimmed).toString()
        } catch (_: Exception) {
            return null
        }
    }
    return resolved.takeIf { it.startsWith("https://") }
}

internal fun parseHlsStreamUrls(m3u8: String, baseUrl: String): List<String> {
    val lines = m3u8.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    if (lines.any { it.startsWith("#EXT-X-KEY") && "METHOD=NONE" !in it.uppercase(Locale.ROOT) }) {
        return emptyList()
    }
    val urls = mutableListOf<String>()
    for (line in lines) {
        if (line.startsWith("#EXT-X-MAP")) {
            val match = HLS_MAP_URI_RE.find(line)
            val rawUri = match?.groupValues?.getOrNull(1)?.takeIf(String::isNotEmpty)
                ?: match?.groupValues?.getOrNull(2)?.takeIf(String::isNotEmpty)
            if (rawUri != null) {
                resolveHttpsUrl(rawUri, baseUrl)?.let(urls::add)
            }
            break
        }
    }
    for (line in lines) {
        if (line.startsWith('#')) continue
        resolveHttpsUrl(line, baseUrl)?.let(urls::add)
    }
    return urls
}

internal fun selectSoundCloudTranscodings(item: JSONObject): List<SoundCloudTranscoding> {
    val transcodings = item.obj("media").arr("transcodings").objects()
    return transcodings.mapNotNull { entry ->
        if (entry.optBoolean("snipped", false)) return@mapNotNull null
        val url = entry.text("url")?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
        val fmt = entry.obj("format")
        val proto = fmt.text("protocol").orEmpty()
        val mime = fmt.text("mime_type").orEmpty().lowercase(Locale.ROOT)
        val quality = entry.text("quality").orEmpty().lowercase(Locale.ROOT)
        val (priority, isHls) = when {
            proto == "progressive" && ("audio/mpeg" in mime || "audio/mp4" in mime) -> 0 to false
            proto == "hls" && mime.startsWith("audio/mpeg") && "mpegurl" !in mime -> 1 to true
            proto == "hls" && "audio/mp4" in mime && quality == "sq" -> 2 to true
            proto == "hls" && "audio/mp4" in mime -> 3 to true
            proto == "hls" && "audio/ogg" in mime -> 4 to true
            proto == "hls" && "audio/mpegurl" in mime -> 5 to true
            else -> return@mapNotNull null
        }
        SoundCloudTranscoding(url = url, isHls = isHls, priority = priority)
    }.sortedBy { it.priority }
}

private val AUDIO_NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
private val PARENS_SUFFIX = Regex("\\s*[(\\[]([^)\\]]*)[)\\]]")
private val HTML_NUMERIC_ENTITY = Regex("&#(x?[0-9a-fA-F]+);")
private val UNWANTED_VARIANT_TOKENS = listOf(
    "cover", "live", "karaoke", "instrumental", "remix", "slowed", "reverb",
    "sped up", "nightcore", "8d", "bass boosted", "кавер", "минус", "ремикс",
    "замедлен", "концерт"
)

private val LMUSIC_CARD_SPLIT = Regex("class=\"c-card-mp3\\s")
private val LMUSIC_ID_RE = Regex("data-mp3_id=\"([^\"]+)\"")
private val LMUSIC_ARTIST_RE = Regex("data-artist_name=\"([^\"]*)\"")
private val LMUSIC_TITLE_RE = Regex("data-song_name=\"([^\"]*)\"")
private val LMUSIC_SRC_RE = Regex("data-src_url=\"([^\"]*)\"")
private val LMUSIC_DUR_RE = Regex("c-card-mp3__duration[^>]*>\\s*([0-9:]+)\\s*<")

private val MP3PM_ITEM_RE = Regex("<li class=\"cplayer-sound-item\"[\\s\\S]*?</li>")
private val MP3PM_ID_RE = Regex("data-sound-id=\"([^\"]+)\"")
private val MP3PM_URL_RE = Regex("data-sound-url=\"([^\"]+)\"")
private val MP3PM_ARTIST_RE = Regex("cplayer-data-sound-author[^>]*>([^<]*)<")
private val MP3PM_TITLE_RE = Regex("cplayer-data-sound-title[^>]*>([^<]*)<")
private val MP3PM_DUR_RE = Regex("cplayer-data-sound-time[^>]*>([^<]*)<")

private val MP3UK_ITEM_SPLIT = Regex("class=\"track-item\\s")
private val MP3UK_TRACK_RE = Regex("data-track=\"([^\"]+)\"")
private val MP3UK_TITLE_RE = Regex("data-title=\"([^\"]*)\"")
private val MP3UK_ARTIST_RE = Regex("data-artist=\"([^\"]*)\"")
private val MP3UK_DUR_RE = Regex("track-time[^>]*>\\s*([0-9:]+)\\s*<")

private val HITMOTOP_ITEM_SPLIT = Regex("class=\"tracks__item")
private val HITMOTOP_META_SINGLE_RE = Regex("data-musmeta='([^']+)'")
private val HITMOTOP_META_DOUBLE_RE = Regex("data-musmeta=\"([^\"]+)\"")
private val HITMOTOP_DUR_RE = Regex("track__fulltime[^>]*>\\s*([0-9:]+)\\s*<")

private const val JIOSAAVN_DES_KEY = "38346591"

internal fun unescapeHtml(text: String): String {
    if ('&' !in text) return text
    val basic = text
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
    return HTML_NUMERIC_ENTITY.replace(basic) { match ->
        val raw = match.groupValues[1]
        val code = if (raw.startsWith("x", ignoreCase = true)) {
            raw.substring(1).toIntOrNull(16)
        } else {
            raw.toIntOrNull(10)
        }
        if (code != null && code in 1..0x10FFFF) String(Character.toChars(code)) else match.value
    }
}

private val COMBINING_MARKS = Regex("\\p{M}+")

internal fun normalizeAudioText(text: String): String =
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
        .lowercase(Locale.ROOT)
        .replace('ё', 'е')
        .replace(COMBINING_MARKS, "")
        .replace(AUDIO_NON_ALNUM, " ")
        .trim()

internal fun stripTrackParens(text: String): String =
    text.replace(PARENS_SUFFIX, " ").replace(Regex("\\s+"), " ").trim()

internal fun parseDurationTextMs(text: String?): Long {
    val parts = text?.trim()?.split(':')?.mapNotNull { it.trim().toLongOrNull() } ?: return 0L
    if (parts.size !in 2..3) return 0L
    val seconds = parts.fold(0L) { acc, v -> acc * 60L + v }
    return (seconds * 1000L).coerceAtLeast(0L)
}

internal fun parseLMusicHtml(html: String): List<ExternalAudioCandidate> {
    val chunks = html.split(LMUSIC_CARD_SPLIT)
    if (chunks.size <= 1) return emptyList()
    return chunks.drop(1).mapNotNull { block ->
        val id = LMUSIC_ID_RE.find(block)?.groupValues?.getOrNull(1)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val artist = LMUSIC_ARTIST_RE.find(block)?.groupValues?.getOrNull(1)?.let(::unescapeHtml).orEmpty().trim()
        val title = LMUSIC_TITLE_RE.find(block)?.groupValues?.getOrNull(1)?.let(::unescapeHtml)?.trim()
            ?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val rawSrc = LMUSIC_SRC_RE.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val url = when {
            rawSrc.startsWith("https://") -> rawSrc
            rawSrc.startsWith("/") -> "https://lmusic.kz$rawSrc"
            else -> "https://lmusic.kz/api/stream/$id"
        }
        val durationMs = parseDurationTextMs(LMUSIC_DUR_RE.find(block)?.groupValues?.getOrNull(1))
        ExternalAudioCandidate(
            id = id,
            title = title,
            artist = artist,
            durationMs = durationMs,
            source = ExternalAudioSource.LMUSIC,
            streamUrl = url,
        )
    }
}

internal fun parseMp3PmHtml(html: String): List<ExternalAudioCandidate> {
    return MP3PM_ITEM_RE.findAll(html).mapNotNull { match ->
        val item = match.value
        val id = MP3PM_ID_RE.find(item)?.groupValues?.getOrNull(1)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val url = MP3PM_URL_RE.find(item)?.groupValues?.getOrNull(1)?.let(::unescapeHtml)?.trim()
            ?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
        val artist = MP3PM_ARTIST_RE.find(item)?.groupValues?.getOrNull(1)?.let(::unescapeHtml).orEmpty().trim()
        val title = MP3PM_TITLE_RE.find(item)?.groupValues?.getOrNull(1)?.let(::unescapeHtml)?.trim()
            ?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val durationMs = parseDurationTextMs(MP3PM_DUR_RE.find(item)?.groupValues?.getOrNull(1))
        ExternalAudioCandidate(
            id = id,
            title = title,
            artist = artist,
            durationMs = durationMs,
            source = ExternalAudioSource.MP3PM,
            streamUrl = url,
        )
    }.toList()
}

internal fun parseMp3UkHtml(html: String, baseUrl: String): List<ExternalAudioCandidate> {
    val chunks = html.split(MP3UK_ITEM_SPLIT)
    if (chunks.size <= 1) return emptyList()
    return chunks.drop(1).mapNotNull { block ->
        val rawTrack = MP3UK_TRACK_RE.find(block)?.groupValues?.getOrNull(1)?.let(::unescapeHtml)?.trim()
            ?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val url = resolveHttpsUrl(rawTrack, baseUrl) ?: return@mapNotNull null
        val title = MP3UK_TITLE_RE.find(block)?.groupValues?.getOrNull(1)?.let(::unescapeHtml)?.trim()
            ?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val artist = MP3UK_ARTIST_RE.find(block)?.groupValues?.getOrNull(1)?.let(::unescapeHtml).orEmpty().trim()
        val durationMs = parseDurationTextMs(MP3UK_DUR_RE.find(block)?.groupValues?.getOrNull(1))
        ExternalAudioCandidate(
            id = rawTrack,
            title = title,
            artist = artist,
            durationMs = durationMs,
            source = ExternalAudioSource.MP3UK,
            streamUrl = url,
        )
    }
}

internal fun parseHitmotopHtml(html: String): List<ExternalAudioCandidate> {
    val chunks = html.split(HITMOTOP_ITEM_SPLIT)
    if (chunks.size <= 1) return emptyList()
    return chunks.drop(1).mapNotNull { block ->
        val rawMeta = HITMOTOP_META_SINGLE_RE.find(block)?.groupValues?.getOrNull(1)
            ?: HITMOTOP_META_DOUBLE_RE.find(block)?.groupValues?.getOrNull(1)
            ?: return@mapNotNull null
        val json = optional { JSONObject(unescapeHtml(rawMeta)) } ?: return@mapNotNull null
        val rawUrl = json.text("url")?.trim().orEmpty()
        val url = resolveHttpsUrl(rawUrl, "https://rus.hitmotop.com/") ?: return@mapNotNull null
        val title = json.text("title")?.let(::unescapeHtml)?.trim()
            ?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val artist = json.text("artist")?.let(::unescapeHtml).orEmpty().trim()
        val id = json.text("id")?.takeIf(String::isNotBlank) ?: url
        val durationMs = parseDurationTextMs(HITMOTOP_DUR_RE.find(block)?.groupValues?.getOrNull(1))
        ExternalAudioCandidate(
            id = id,
            title = title,
            artist = artist,
            durationMs = durationMs,
            source = ExternalAudioSource.HITMOTOP,
            streamUrl = url,
        )
    }
}

internal fun decryptJioSaavnUrl(encrypted: String): String? {
    val clean = encrypted.trim()
    if (clean.isEmpty()) return null
    return try {
        val rawBytes = Base64.getDecoder().decode(clean)
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(JIOSAAVN_DES_KEY.toByteArray(Charsets.UTF_8), "DES"))
        val decrypted = String(cipher.doFinal(rawBytes), Charsets.UTF_8).trim()
        val httpsUrl = if (decrypted.startsWith("http://")) {
            "https://" + decrypted.removePrefix("http://")
        } else {
            decrypted
        }
        httpsUrl.takeIf { it.startsWith("https://") }
    } catch (_: Exception) {
        null
    }
}

internal fun scoreExternalCandidate(track: Track, candidate: ExternalAudioCandidate): Int {
    if (track.duration > 0 && candidate.durationMs > 0) {
        val diff = abs(track.duration - candidate.durationMs)
        val maxDiff = maxOf(12_000L, (track.duration * 0.08).toLong())
        if (diff > maxDiff) return -1
    }

    val rawTrackNorm = normalizeAudioText(track.title)
    val baseTrackNorm = normalizeAudioText(stripTrackParens(track.title)).ifBlank { rawTrackNorm }
    val candTitleNorm = normalizeAudioText(candidate.title)
    val candArtistNorm = normalizeAudioText(candidate.artist)
    if (baseTrackNorm.isBlank() || candTitleNorm.isBlank()) return -1

    val candCombined = " $candTitleNorm $candArtistNorm "
    val paddedTrack = " $rawTrackNorm "
    for (variant in UNWANTED_VARIANT_TOKENS) {
        val needle = " $variant "
        if (needle in candCombined && needle !in paddedTrack) return -1
    }

    val titleTokens = baseTrackNorm.split(' ').filter(String::isNotBlank)
    if (titleTokens.isEmpty()) return -1
    val paddedCandTitle = " $candTitleNorm "
    val matchedTitleTokens = titleTokens.count { " $it " in paddedCandTitle }
    val minTitleTokens = if (titleTokens.size <= 2) titleTokens.size else ceil(titleTokens.size * 0.7).toInt()
    if (matchedTitleTokens < minTitleTokens) return -1

    var artistMatchedDirectly = false
    if (track.artists.isNotEmpty()) {
        var anyArtist = false
        for (artist in track.artists) {
            val artistNorm = normalizeAudioText(artist.title)
            if (artistNorm.isBlank()) continue
            val artistTokens = artistNorm.split(' ').filter { it.length > 1 || artistNorm.length <= 2 }
                .ifEmpty { artistNorm.split(' ').filter(String::isNotBlank) }
            if (artistTokens.isEmpty()) continue
            if (" $artistNorm " in " $candArtistNorm " || artistTokens.all { " $it " in " $candArtistNorm " }) {
                anyArtist = true
                artistMatchedDirectly = true
                break
            }
            if (" $artistNorm " in paddedCandTitle || artistTokens.all { " $it " in paddedCandTitle }) {
                anyArtist = true
                break
            }
        }
        if (!anyArtist) return -1
    }

    var score = 40
    score += when {
        candTitleNorm == rawTrackNorm || candTitleNorm == baseTrackNorm -> 30
        baseTrackNorm in candTitleNorm -> 24
        else -> (matchedTitleTokens * 20) / titleTokens.size
    }
    if (artistMatchedDirectly) score += 20
    if (track.duration > 0 && candidate.durationMs > 0) {
        val diff = abs(track.duration - candidate.durationMs)
        if (diff <= 3_000L) score += 15 else if (diff <= 7_000L) score += 8
    }
    return if (score >= 60) score else -1
}

internal class ExternalAudio(private val store: MusicStore) {
    private class RaceCancelScope {
        val cancelled = AtomicBoolean(false)
        val calls = CopyOnWriteArrayList<Call>()

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                calls.forEach { it.cancel() }
                calls.clear()
            }
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()
    private val scJsClient = client.newBuilder()
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
    private val resolvePool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tune-ext-audio").apply { isDaemon = true }
    }
    private val activeRaceScope = ThreadLocal<RaceCancelScope?>()
    private val scClientIdLock = Any()

    private val positiveCache = ConcurrentHashMap<String, ExternalAudioHit>()
    private val negativeCache = ConcurrentHashMap<String, Long>()
    private val _activeSources = MutableStateFlow<Map<String, ExternalAudioSource>>(emptyMap())
    val activeSources = _activeSources.asStateFlow()

    @Volatile private var scClientId: String? = store.preferences.getString("scClientId", null)
    @Volatile private var scClientIdAt: Long = store.preferences.getLong("scClientIdAt", 0L)
    @Volatile private var invidiousHosts: List<String> = emptyList()
    @Volatile private var invidiousHostsAt: Long = 0L

    fun clearActive(trackId: String? = null) {
        if (trackId == null) {
            _activeSources.value = emptyMap()
        } else if (trackId in _activeSources.value) {
            _activeSources.value = _activeSources.value - trackId
        }
    }

    fun clearCache() {
        positiveCache.clear()
        negativeCache.clear()
        clearActive()
    }

    fun setActive(trackId: String, source: ExternalAudioSource) {
        _activeSources.value = _activeSources.value + (trackId to source)
    }

    fun rememberSource(trackId: String, source: ExternalAudioSource) {
        store.preferences.edit().putString("extSrc:$trackId", source.name).apply()
        setActive(trackId, source)
    }

    fun savedSource(trackId: String): ExternalAudioSource? {
        val name = store.preferences.getString("extSrc:$trackId", null) ?: return null
        return ExternalAudioSource.entries.firstOrNull { it.name == name }
    }

    fun restoreSource(trackId: String): ExternalAudioSource? {
        val source = savedSource(trackId) ?: return null
        setActive(trackId, source)
        return source
    }

    fun invalidateCache(trackId: String) {
        positiveCache.remove(trackId)
        negativeCache.remove(trackId)
        clearActive(trackId)
    }

    fun resolve(track: Track, exclude: Set<ExternalAudioSource> = emptySet()): ExternalAudioHit? {
        val now = System.currentTimeMillis()
        positiveCache[track.id]?.takeIf { now - it.fetchedAtMs < HIT_TTL_MS && it.source !in exclude }?.let { cached ->
            return cached
        }
        if (exclude.isEmpty()) {
            negativeCache[track.id]?.takeIf { now - it < MISS_TTL_MS }?.let {
                clearActive(track.id)
                return null
            }
        }

        val artistPrefix = track.artists.firstOrNull()?.title.orEmpty()
        val query = "$artistPrefix ${track.title}".trim()
        if (query.isBlank()) return null

        var hit = resolveQuery(track, query, exclude, includeTier2 = true, includeSoundCloud = true)
        if (hit == null) {
            val stripped = stripTrackParens(track.title)
            if (stripped.isNotBlank() && stripped != track.title) {
                val fallbackQuery = "$artistPrefix $stripped".trim()
                if (fallbackQuery.isNotBlank() && fallbackQuery != query) {
                    hit = resolveQuery(track, fallbackQuery, exclude, includeTier2 = false, includeSoundCloud = false)
                }
            }
        }
        if (hit == null) {
            val folded = java.text.Normalizer.normalize(query, java.text.Normalizer.Form.NFC)
                .replace('ё', 'е')
                .replace('Ё', 'Е')
            if (folded != query && folded.isNotBlank()) {
                hit = resolveQuery(track, folded, exclude, includeTier2 = false, includeSoundCloud = false)
            }
        }

        if (hit != null) {
            positiveCache[track.id] = hit
            negativeCache.remove(track.id)
        } else if (exclude.isEmpty()) {
            positiveCache.remove(track.id)
            negativeCache[track.id] = now
            clearActive(track.id)
        }
        return hit
    }

    fun <T> resolveAndDownload(track: Track, download: (ExternalAudioHit) -> T): Pair<ExternalAudioHit, T> {
        val failed = mutableSetOf<ExternalAudioSource>()
        var lastError: MusicError? = null
        for (attempt in 0 until 3) {
            val hit = resolve(track, exclude = failed) ?: break
            try {
                val result = download(hit)
                rememberSource(track.id, hit.source)
                return hit to result
            } catch (error: IOException) {
                failed.add(hit.source)
                positiveCache.remove(track.id)
                clearActive(track.id)
                lastError = (error as? MusicError) ?: MusicError("Ошибка загрузки трека", cause = error)
            }
        }
        if (failed.isEmpty()) {
            throw MusicError("Трек не найден в других сервисах", 404)
        }
        negativeCache[track.id] = System.currentTimeMillis()
        clearActive(track.id)
        throw lastError ?: MusicError("Трек не найден в других сервисах", 404)
    }

    private fun resolveQuery(
        track: Track,
        query: String,
        exclude: Set<ExternalAudioSource>,
        includeTier2: Boolean,
        includeSoundCloud: Boolean,
    ): ExternalAudioHit? {
        val tier1 = tierProviders(
            exclude,
            listOfNotNull(
                ExternalAudioSource.MP3UK to { tryMp3Uk(track, query) },
                ExternalAudioSource.HITMOTOP to { tryHitmotop(track, query) },
                ExternalAudioSource.LMUSIC to { tryLMusic(track, query) },
                ExternalAudioSource.MP3PM to { tryMp3Pm(track, query) },
                ExternalAudioSource.JIOSAAVN to { tryJioSaavn(track, query) },
                if (includeSoundCloud) ExternalAudioSource.SOUNDCLOUD to { trySoundCloud(track, query) } else null,
            ),
        )
        raceProviders(tier1)?.let { return it }
        if (!includeTier2) return null
        val tier2 = tierProviders(
            exclude,
            listOf(
                ExternalAudioSource.AUDIUS to { tryAudius(track, query) },
                ExternalAudioSource.YOUTUBE_MUSIC to { tryYouTubeMusic(track, query) },
                ExternalAudioSource.INVIDIOUS to { tryInvidiousAuto(track, query) },
            ),
        )
        return raceProviders(tier2)
    }

    private fun tierProviders(
        exclude: Set<ExternalAudioSource>,
        entries: List<Pair<ExternalAudioSource, () -> ExternalAudioHit?>>,
    ): List<() -> ExternalAudioHit?> = entries.filter { it.first !in exclude }.map { it.second }

    private fun raceProviders(providers: List<() -> ExternalAudioHit?>): ExternalAudioHit? {
        if (providers.isEmpty()) return null
        val scope = RaceCancelScope()
        val completion = ExecutorCompletionService<ExternalAudioHit?>(resolvePool)
        val futures = providers.map { provider ->
            completion.submit(Callable {
                val prev = activeRaceScope.get()
                activeRaceScope.set(scope)
                try {
                    if (scope.cancelled.get()) null else provider()
                } finally {
                    activeRaceScope.set(prev)
                }
            })
        }
        try {
            repeat(futures.size) {
                val future = completion.take()
                val hit = try {
                    future.get()
                } catch (_: CancellationException) {
                    null
                } catch (_: ExecutionException) {
                    null
                }
                if (hit != null) {
                    scope.cancel()
                    futures.forEach { it.cancel(true) }
                    return hit
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            scope.cancel()
            futures.forEach { it.cancel(true) }
        } finally {
            scope.cancel()
            futures.forEach { if (!it.isDone) it.cancel(true) }
        }
        return null
    }

    fun downloadDirectAudio(
        url: String,
        headers: Map<String, String>,
        output: OutputStream,
        maxFileSize: Long,
        network: android.net.Network? = null,
        progress: (Int) -> Unit = {},
    ) {
        if (!url.startsWith("https://")) throw MusicError("Неверный адрес файла")
        val builder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        val dlClient = client.newBuilder()
            .readTimeout(40, TimeUnit.SECONDS)
            .apply { if (network != null) socketFactory(network.socketFactory) }
            .build()
        try {
            dlClient.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw MusicError("Сервер не отдал аудиофайл")
                val body = response.body ?: throw MusicError("Пустой аудиофайл")
                val total = body.contentLength()
                if (total > maxFileSize) throw MusicError("Аудиофайл слишком большой")
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var read = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        read += count
                        if (read > maxFileSize) throw MusicError("Аудиофайл слишком большой")
                        output.write(buffer, 0, count)
                        progress(if (total > 0) (100 * read / total).toInt().coerceIn(0, 99) else 0)
                    }
                    if (total > 0 && total != read) throw MusicError("Скачивание прервалось")
                }
            }
        } catch (error: MusicError) {
            throw error
        } catch (error: IOException) {
            throw MusicError("Не удалось получить файл трека", cause = error)
        }
    }

    fun downloadHlsAudio(m3u8Url: String, headers: Map<String, String>, output: OutputStream) {
        val playlist = getText(m3u8Url, headers, maxChars = 1024 * 1024)
            ?: throw MusicError("Не удалось загрузить поток")
        val segments = parseHlsStreamUrls(playlist, m3u8Url)
        if (segments.isEmpty()) throw MusicError("Пустой аудиопоток")
        for (batchStart in segments.indices step 6) {
            val batchEnd = minOf(batchStart + 6, segments.size)
            val futures = (batchStart until batchEnd).map { idx ->
                val segmentUrl = segments[idx]
                resolvePool.submit(Callable {
                    val builder = Request.Builder().url(segmentUrl).get()
                    headers.forEach { (k, v) -> builder.header(k, v) }
                    client.newCall(builder.build()).execute().use { response ->
                        if (!response.isSuccessful) throw MusicError("Ошибка загрузки потока")
                        val body = response.body ?: throw MusicError("Пустой фрагмент потока")
                        body.bytes()
                    }
                })
            }
            try {
                for (future in futures) {
                    val bytes = try {
                        future.get()
                    } catch (e: ExecutionException) {
                        throw (e.cause as? MusicError) ?: MusicError("Ошибка загрузки потока")
                    }
                    output.write(bytes)
                }
            } catch (t: Throwable) {
                futures.forEach { it.cancel(true) }
                if (t is InterruptedException) Thread.currentThread().interrupt()
                throw t
            }
        }
    }

    private fun probeStream(
        url: String,
        headers: Map<String, String>,
        requireFullGet: Boolean = false,
    ): StreamProbeResult {
        if (!url.startsWith("https://")) return StreamProbeResult(false, false)
        val builder = Request.Builder().url(url).get()
        if (!requireFullGet) builder.header("Range", "bytes=0-1")
        headers.forEach { (k, v) -> builder.header(k, v) }
        return try {
            executeCall(builder.build()).use { response ->
                val code = response.code
                if (code != 200 && code != 206) return StreamProbeResult(false, false)
                val ct = response.header("Content-Type")?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim().orEmpty()
                if (ct.startsWith("text/") || ct == "application/json" || ct == "application/xml") {
                    return StreamProbeResult(false, false)
                }
                val ok = ct.isEmpty() || ct.startsWith("audio/") || ct == "video/mp4" ||
                    ct == "application/octet-stream" || ct == "binary/octet-stream"
                val supportsRange = if (requireFullGet) true else (code == 206)
                StreamProbeResult(ok, supportsRange = supportsRange)
            }
        } catch (_: IOException) {
            StreamProbeResult(false, false)
        }
    }

    private fun probeRankedCandidates(
        track: Track,
        candidates: List<ExternalAudioCandidate>,
        headers: Map<String, String>,
        source: ExternalAudioSource,
    ): ExternalAudioHit? {
        for (candidate in rankCandidates(track, candidates).take(2)) {
            val url = candidate.streamUrl ?: continue
            val probe = probeStream(url, headers)
            if (probe.ok) {
                return ExternalAudioHit(
                    source = source,
                    url = url,
                    headers = headers,
                    title = candidate.title,
                    artist = candidate.artist,
                    durationMs = candidate.durationMs,
                    supportsRange = probe.supportsRange,
                )
            }
        }
        return null
    }

    private fun tryMp3Uk(track: Track, query: String): ExternalAudioHit? {
        val (_, html, finalUrl) = getTextWithFinalUrl(
            "https://mp3uk.net/search?q=${encode(query)}",
            headers = mapOf("User-Agent" to WEB_UA, "Accept-Language" to "ru-RU,ru;q=0.9"),
            maxChars = 1024 * 1024,
        )
        if (html == null) return null
        val candidates = parseMp3UkHtml(html, finalUrl)
        val headers = mapOf("User-Agent" to WEB_UA, "Referer" to finalUrl)
        return probeRankedCandidates(track, candidates, headers, ExternalAudioSource.MP3UK)
    }

    private fun tryHitmotop(track: Track, query: String): ExternalAudioHit? {
        val html = getText(
            "https://rus.hitmotop.com/search?q=${encode(query)}",
            headers = mapOf("User-Agent" to WEB_UA, "Accept-Language" to "ru-RU,ru;q=0.9"),
            maxChars = 1024 * 1024,
        ) ?: return null
        val candidates = parseHitmotopHtml(html)
        val headers = mapOf("User-Agent" to WEB_UA, "Referer" to "https://rus.hitmotop.com/")
        return probeRankedCandidates(track, candidates, headers, ExternalAudioSource.HITMOTOP)
    }

    private fun tryLMusic(track: Track, query: String): ExternalAudioHit? {
        val headers = mapOf("User-Agent" to WEB_UA, "Referer" to "https://lmusic.kz/")
        val html = getText(
            "https://lmusic.kz/search?q=${encode(query)}",
            headers = mapOf("User-Agent" to WEB_UA, "Accept-Language" to "ru-RU,ru;q=0.9"),
            maxChars = 1024 * 1024,
        ) ?: return null
        return probeRankedCandidates(track, parseLMusicHtml(html), headers, ExternalAudioSource.LMUSIC)
    }

    private fun tryMp3Pm(track: Track, query: String): ExternalAudioHit? {
        val headers = mapOf("User-Agent" to WEB_UA, "Referer" to "https://mp3.pm/")
        val html = getText(
            "https://mp3.pm/s/f/${encode(query.lowercase(Locale.ROOT))}/",
            headers = mapOf("User-Agent" to WEB_UA, "Accept-Language" to "ru-RU,ru;q=0.9"),
            maxChars = 1024 * 1024,
        ) ?: return null
        return probeRankedCandidates(track, parseMp3PmHtml(html), headers, ExternalAudioSource.MP3PM)
    }

    private fun tryAudius(track: Track, query: String): ExternalAudioHit? {
        val headers = mapOf("User-Agent" to WEB_UA)
        val json = getJson(
            "https://api.audius.co/v1/tracks/search?query=${encode(query)}",
            headers = headers,
        ) as? JSONObject ?: return null
        val candidates = json.arr("data").objects().mapNotNull { item ->
            val id = item.text("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val title = item.text("title")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val user = item.obj("user")
            val artist = user.text("name")?.trim()?.takeIf(String::isNotEmpty)
                ?: user.text("handle")?.trim().orEmpty()
            val durationMs = item.optLong("duration", 0L).coerceAtLeast(0L) * 1000L
            ExternalAudioCandidate(
                id = id,
                title = title,
                artist = artist,
                durationMs = durationMs,
                source = ExternalAudioSource.AUDIUS,
                streamUrl = "https://api.audius.co/v1/tracks/${encode(id)}/stream",
            )
        }
        return probeRankedCandidates(track, candidates, headers, ExternalAudioSource.AUDIUS)
    }

    private fun tryJioSaavn(track: Track, query: String): ExternalAudioHit? {
        val json = getJson(
            "https://www.jiosaavn.com/api.php?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=web6dot0&q=${encode(query)}&p=1&n=10",
            headers = mapOf("User-Agent" to WEB_UA),
        ) as? JSONObject ?: return null
        val results = json.arr("results").objects()
        if (results.isEmpty()) return null
        val candidates = results.mapNotNull { item ->
            val id = item.text("id") ?: return@mapNotNull null
            val title = item.text("title")?.let(::unescapeHtml)?.trim()
                ?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val info = item.obj("more_info")
            val primary = info.obj("artistMap").arr("primary_artists").objects()
                .mapNotNull { it.text("name")?.let(::unescapeHtml)?.trim() }
                .filter(String::isNotEmpty)
                .joinToString(", ")
            val artist = primary.ifBlank { item.text("subtitle")?.let(::unescapeHtml).orEmpty() }
            val durationMs = (info.text("duration")?.toLongOrNull() ?: info.optLong("duration", 0L)).coerceAtLeast(0L) * 1000L
            val encrypted = info.text("encrypted_media_url") ?: return@mapNotNull null
            ExternalAudioCandidate(id, title, artist, durationMs, ExternalAudioSource.JIOSAAVN, encrypted)
        }
        val headers = mapOf("User-Agent" to WEB_UA)
        for (candidate in rankCandidates(track, candidates).take(2)) {
            val rawUrl = candidate.streamUrl?.let(::decryptJioSaavnUrl) ?: continue
            val variants = listOf(
                rawUrl.replace("_96.mp4", "_320.mp4"),
                rawUrl.replace("_96.mp4", "_160.mp4"),
                rawUrl,
            ).distinct()
            for (url in variants) {
                val probe = probeStream(url, headers)
                if (probe.ok) {
                    return ExternalAudioHit(
                        source = ExternalAudioSource.JIOSAAVN,
                        url = url,
                        headers = headers,
                        title = candidate.title,
                        artist = candidate.artist,
                        durationMs = candidate.durationMs,
                        supportsRange = probe.supportsRange,
                    )
                }
            }
        }
        return null
    }

    private data class ScoredSoundCloudItem(
        val candidate: ExternalAudioCandidate,
        val transcodings: List<SoundCloudTranscoding>,
        val trackAuth: String?,
        val score: Int,
    )

    private fun trySoundCloud(track: Track, query: String): ExternalAudioHit? {
        trySoundCloudQuery(track, query)?.let { return it }
        val strippedTitle = stripTrackParens(track.title)
        if (strippedTitle.isNotBlank() && strippedTitle != track.title) {
            val fallbackQuery = "${track.artists.firstOrNull()?.title.orEmpty()} $strippedTitle".trim()
            if (fallbackQuery.isNotBlank() && fallbackQuery != query) {
                return trySoundCloudQuery(track, fallbackQuery)
            }
        }
        return null
    }

    private fun trySoundCloudQuery(track: Track, query: String): ExternalAudioHit? {
        var clientId = soundCloudClientId(forceRefresh = false) ?: return null
        val headers = mapOf("User-Agent" to WEB_UA)
        var (status, search) = getJsonWithStatus(
            "https://api-v2.soundcloud.com/search/tracks?q=${encode(query)}&client_id=$clientId&limit=20",
            headers,
        )
        if (status in setOf(401, 403)) {
            clientId = soundCloudClientId(forceRefresh = true) ?: return null
            val retry = getJsonWithStatus(
                "https://api-v2.soundcloud.com/search/tracks?q=${encode(query)}&client_id=$clientId&limit=20",
                headers,
            )
            search = retry.second
        }
        val collection = (search as? JSONObject)?.arr("collection")?.objects().orEmpty()
        if (collection.isEmpty()) return null
        val scored = collection.mapNotNull { item ->
            if (item.text("policy") == "SNIP") return@mapNotNull null
            val id = item.text("id") ?: return@mapNotNull null
            val title = item.text("title") ?: return@mapNotNull null
            val artist = item.obj("user").text("username").orEmpty()
            val durationMs = item.optLong("duration", 0L).coerceAtLeast(0L)
            if (track.duration > 60_000L && durationMs in 1L..39_999L) return@mapNotNull null
            val transcodings = selectSoundCloudTranscodings(item)
            val first = transcodings.firstOrNull() ?: return@mapNotNull null
            val candidate = ExternalAudioCandidate(id, title, artist, durationMs, ExternalAudioSource.SOUNDCLOUD, first.url, isHls = first.isHls)
            val score = scoreExternalCandidate(track, candidate)
            if (score < 0) null else ScoredSoundCloudItem(candidate, transcodings, item.text("track_authorization"), score)
        }.sortedByDescending { it.score }

        for (entry in scored.take(3)) {
            val candidate = entry.candidate
            val authSuffix = entry.trackAuth?.takeIf(String::isNotBlank)?.let { "&track_authorization=${encode(it)}" }.orEmpty()
            for (transcoding in entry.transcodings) {
                val sep = if ('?' in transcoding.url) '&' else '?'
                val resolved = getJson("${transcoding.url}${sep}client_id=$clientId$authSuffix", headers) as? JSONObject ?: continue
                val streamUrl = resolved.text("url")?.takeIf { it.startsWith("https://") } ?: continue
                if (transcoding.isHls) {
                    val m3u8 = getText(streamUrl, headers, maxChars = 1024 * 1024) ?: continue
                    val streamUrls = parseHlsStreamUrls(m3u8, streamUrl)
                    val probeUrl = streamUrls.firstOrNull() ?: continue
                    if (!probeStream(probeUrl, headers).ok) continue
                    return ExternalAudioHit(
                        source = ExternalAudioSource.SOUNDCLOUD,
                        url = streamUrl,
                        headers = headers,
                        title = candidate.title,
                        artist = candidate.artist,
                        durationMs = candidate.durationMs,
                        isHls = true,
                        supportsRange = true,
                    )
                } else {
                    val probe = probeStream(streamUrl, headers)
                    if (probe.ok) {
                        return ExternalAudioHit(
                            source = ExternalAudioSource.SOUNDCLOUD,
                            url = streamUrl,
                            headers = headers,
                            title = candidate.title,
                            artist = candidate.artist,
                            durationMs = candidate.durationMs,
                            isHls = false,
                            supportsRange = probe.supportsRange,
                        )
                    }
                }
            }
        }
        return null
    }

    private fun tryYouTubeMusic(track: Track, query: String): ExternalAudioHit? {
        val candidates = searchYouTubeMusic(query, withSongsFilter = true)
            .ifEmpty { searchYouTubeMusic(query, withSongsFilter = false) }
        for (candidate in rankCandidates(track, candidates).take(2)) {
            val hit = resolveYouTubePlayer(candidate)
            if (hit != null) return hit
        }
        return null
    }

    private fun searchYouTubeMusic(query: String, withSongsFilter: Boolean): List<ExternalAudioCandidate> {
        val body = JSONObject()
            .put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "WEB_REMIX")
                .put("clientVersion", "1.20250312.01.00")
                .put("hl", "ru")
                .put("gl", "RU")))
            .put("query", query)
        if (withSongsFilter) body.put("params", "EgWKAQIIAWoQEAMQBBAJEAoQBRAREBAQFQ%3D%3D")
        val root = postJson(
            "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
            body,
            mapOf("User-Agent" to WEB_UA, "Origin" to "https://music.youtube.com"),
        ) ?: return emptyList()
        val renderers = mutableListOf<JSONObject>()
        collectRenderers(root, "musicResponsiveListItemRenderer", renderers)
        return renderers.mapNotNull { item ->
            val videoId = item.obj("playlistItemData").text("videoId")
                ?: item.obj("overlay").obj("musicItemThumbnailOverlayRenderer").obj("content")
                    .obj("musicPlayButtonRenderer").obj("playNavigationEndpoint").obj("watchEndpoint").text("videoId")
                ?: return@mapNotNull null
            val columns = item.arr("flexColumns").objects()
            val title = runsText(columns.getOrNull(0)) ?: return@mapNotNull null
            val subtitleRuns = columns.getOrNull(1)?.obj("musicResponsiveListItemFlexColumnRenderer")
                ?.obj("text")?.arr("runs")?.objects().orEmpty()
            val parts = subtitleRuns.mapNotNull { it.text("text")?.trim() }.filter { it.isNotBlank() && it != "•" }
            val durationMs = parts.lastOrNull()?.let(::parseDurationTextMs) ?: 0L
            val skipWords = setOf("трек", "песня", "сингл", "альбом", "song", "single", "album", "видео", "video")
            val artist = parts.firstOrNull { parseDurationTextMs(it) == 0L && it.lowercase(Locale.ROOT) !in skipWords }.orEmpty()
            ExternalAudioCandidate(videoId, title, artist, durationMs, ExternalAudioSource.YOUTUBE_MUSIC)
        }
    }

    private fun resolveYouTubePlayer(candidate: ExternalAudioCandidate): ExternalAudioHit? {
        val clients = listOf(
            Pair(
                JSONObject().put("clientName", "IOS").put("clientVersion", "20.10.4").put("deviceModel", "iPhone16,2").put("hl", "ru").put("gl", "RU"),
                "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)",
            ),
            Pair(
                JSONObject().put("clientName", "ANDROID_VR").put("clientVersion", "1.60.19").put("androidSdkVersion", 32).put("hl", "ru").put("gl", "RU"),
                "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            ),
        )
        for ((clientObj, ua) in clients) {
            val payload = JSONObject()
                .put("context", JSONObject().put("client", clientObj))
                .put("videoId", candidate.id)
                .put("contentCheckOk", true)
                .put("racyOk", true)
            val response = postJson(
                "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false",
                payload,
                mapOf("User-Agent" to ua),
            ) ?: continue
            val status = response.obj("playabilityStatus").text("status")
            if (status != null && status != "OK") continue
            val formats = response.obj("streamingData").arr("adaptiveFormats").objects()
            val audio = formats.filter {
                val mime = it.text("mimeType").orEmpty()
                (mime.startsWith("audio/mp4") || mime.startsWith("audio/webm")) && !it.text("url").isNullOrBlank()
            }.sortedWith(compareByDescending<JSONObject> {
                it.text("mimeType")?.startsWith("audio/mp4") == true
            }.thenByDescending { it.optInt("bitrate", 0) }).firstOrNull() ?: continue
            val streamUrl = audio.text("url")?.takeIf { it.startsWith("https://") } ?: continue
            val headers = mapOf("User-Agent" to ua)
            val probe = probeStream(streamUrl, headers, requireFullGet = true)
            if (probe.ok) {
                return ExternalAudioHit(
                    source = ExternalAudioSource.YOUTUBE_MUSIC,
                    url = streamUrl,
                    headers = headers,
                    title = candidate.title,
                    artist = candidate.artist,
                    durationMs = candidate.durationMs,
                    supportsRange = probe.supportsRange,
                )
            }
        }
        return null
    }

    private fun tryInvidiousAuto(track: Track, query: String): ExternalAudioHit? {
        for (mirror in publicInvidiousInstances().take(3)) {
            val items = getJson("$mirror/api/v1/search?q=${encode(query)}&type=video") as? JSONArray ?: continue
            val candidates = items.objects().mapNotNull { item ->
                val videoId = item.text("videoId") ?: return@mapNotNull null
                val title = item.text("title") ?: return@mapNotNull null
                val artist = item.text("author").orEmpty()
                val durationMs = item.optLong("lengthSeconds", 0L).coerceAtLeast(0L) * 1000L
                ExternalAudioCandidate(videoId, title, artist, durationMs, ExternalAudioSource.INVIDIOUS)
            }
            for (candidate in rankCandidates(track, candidates).take(2)) {
                val video = getJson("$mirror/api/v1/videos/${candidate.id}") as? JSONObject ?: continue
                val audio = video.arr("adaptiveFormats").objects()
                    .filter {
                        val mime = it.text("type").orEmpty()
                        (mime.startsWith("audio/mp4") || mime.startsWith("audio/webm")) && !it.text("url").isNullOrBlank()
                    }
                    .sortedWith(compareByDescending<JSONObject> {
                        it.text("type")?.startsWith("audio/mp4") == true
                    }.thenByDescending { it.text("bitrate")?.toIntOrNull() ?: it.optInt("bitrate", 0) })
                    .firstOrNull() ?: continue
                val streamUrl = audio.text("url")?.takeIf { it.startsWith("https://") } ?: continue
                val headers = mapOf("User-Agent" to WEB_UA)
                val probe = probeStream(streamUrl, headers)
                if (probe.ok) {
                    return ExternalAudioHit(
                        source = ExternalAudioSource.INVIDIOUS,
                        url = streamUrl,
                        headers = headers,
                        title = candidate.title,
                        artist = candidate.artist,
                        durationMs = candidate.durationMs,
                        supportsRange = probe.supportsRange,
                    )
                }
            }
        }
        return null
    }

    private fun publicInvidiousInstances(): List<String> {
        val now = System.currentTimeMillis()
        if (invidiousHosts.isNotEmpty() && now - invidiousHostsAt < INVIDIOUS_TTL_MS) {
            return invidiousHosts
        }
        val list = getJson("https://api.invidious.io/instances.json") as? JSONArray ?: return invidiousHosts
        val found = buildList {
            for (i in 0 until list.length()) {
                val pair = list.optJSONArray(i) ?: continue
                val domain = pair.optString(0).trim()
                val info = pair.optJSONObject(1) ?: continue
                if (domain.isNotEmpty() && info.optString("type") == "https" && info.optBoolean("api", false)) {
                    add("https://$domain")
                }
            }
        }
        if (found.isNotEmpty()) {
            invidiousHosts = found
            invidiousHostsAt = now
        }
        return found
    }

    private fun soundCloudClientId(forceRefresh: Boolean): String? = synchronized(scClientIdLock) {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            scClientId?.takeIf { now - scClientIdAt < SC_ID_TTL_MS }?.let { return it }
        }
        val html = getText("https://soundcloud.com", mapOf("User-Agent" to WEB_UA)) ?: return null
        val scripts = Regex("""https://a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""").findAll(html).map { it.value }.toList().asReversed()
        for (scriptUrl in scripts.take(12)) {
            val js = getTextWithFinalUrl(scriptUrl, mapOf("User-Agent" to WEB_UA), maxChars = 8 * 1024 * 1024, httpClient = scJsClient).second
                ?: continue
            val found = SC_CLIENT_ID_JSON_RE.find(js)?.groupValues?.getOrNull(1)
                ?: SC_CLIENT_ID_QUERY_RE.find(js)?.groupValues?.getOrNull(1)
                ?: continue
            scClientId = found
            scClientIdAt = now
            store.preferences.edit().putString("scClientId", found).putLong("scClientIdAt", now).apply()
            return found
        }
        return null
    }

    private fun rankCandidates(track: Track, candidates: List<ExternalAudioCandidate>): List<ExternalAudioCandidate> =
        candidates.mapNotNull { candidate ->
            val score = scoreExternalCandidate(track, candidate)
            if (score < 0) null else candidate to score
        }.sortedByDescending { it.second }.map { it.first }

    private fun runsText(column: JSONObject?): String? {
        val runs = column?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text")?.arr("runs")?.objects() ?: return null
        return runs.mapNotNull { it.text("text") }.joinToString("").trim().takeIf(String::isNotEmpty)
    }

    private fun collectRenderers(node: Any?, key: String, out: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject(key)?.let(out::add)
                val keys = node.keys()
                while (keys.hasNext()) {
                    val nextKey = keys.next()
                    if (nextKey != key) collectRenderers(node.opt(nextKey), key, out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) collectRenderers(node.opt(i), key, out)
            }
        }
    }

    private fun executeCall(request: Request, httpClient: OkHttpClient = client): Response {
        val scope = activeRaceScope.get()
        if (scope?.cancelled?.get() == true) throw IOException("Cancelled")
        val call = httpClient.newCall(request)
        scope?.calls?.add(call)
        if (scope?.cancelled?.get() == true) {
            scope.calls.remove(call)
            call.cancel()
            throw IOException("Cancelled")
        }
        return try {
            call.execute()
        } finally {
            scope?.calls?.remove(call)
        }
    }

    private fun getText(url: String, headers: Map<String, String> = emptyMap(), maxChars: Int = 512 * 1024): String? =
        getTextWithStatus(url, headers, maxChars).second

    private fun getTextWithStatus(url: String, headers: Map<String, String> = emptyMap(), maxChars: Int = 512 * 1024): Pair<Int, String?> {
        val (code, body, _) = getTextWithFinalUrl(url, headers, maxChars)
        return code to body
    }

    private fun getTextWithFinalUrl(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxChars: Int = 512 * 1024,
        httpClient: OkHttpClient = client,
    ): Triple<Int, String?, String> {
        if (!url.startsWith("https://")) return Triple(0, null, url)
        val builder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        return try {
            executeCall(builder.build(), httpClient).use { response ->
                val finalUrl = response.request.url.toString()
                val code = response.code
                if (code !in 200..299) return Triple(code, null, finalUrl)
                val body = response.body?.string()?.takeIf { it.length <= maxChars }
                Triple(code, body, finalUrl)
            }
        } catch (_: IOException) {
            Triple(0, null, url)
        }
    }

    private fun getJson(url: String, headers: Map<String, String> = emptyMap()): Any? =
        getJsonWithStatus(url, headers).second

    private fun getJsonWithStatus(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, Any?> {
        val (code, text) = getTextWithStatus(url, headers)
        return code to text?.let { optional { JSONTokener(it).nextValue() } }
    }

    private fun postJson(url: String, body: JSONObject, headers: Map<String, String> = emptyMap()): JSONObject? {
        if (!url.startsWith("https://")) return null
        val reqBody = body.toString().toRequestBody(JSON_MEDIA_TYPE)
        val builder = Request.Builder().url(url).post(reqBody)
        headers.forEach { (k, v) -> builder.header(k, v) }
        return try {
            executeCall(builder.build()).use { response ->
                if (!response.isSuccessful) return null
                val text = response.body?.string() ?: return null
                optional { JSONObject(text) }
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun encode(text: String): String = URLEncoder.encode(text, "UTF-8")

    companion object {
        private const val HIT_TTL_MS = 25 * 60_000L
        private const val MISS_TTL_MS = 60_000L
        private const val SC_ID_TTL_MS = 24 * 60 * 60_000L
        private const val INVIDIOUS_TTL_MS = 6 * 60 * 60_000L
        private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
