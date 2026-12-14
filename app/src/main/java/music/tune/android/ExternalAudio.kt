package music.tune.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil

internal enum class ExternalAudioSource(val shortName: String, val displayName: String) {
    PIPED("Piped", "Piped"),
    INVIDIOUS("Invidious", "Invidious"),
    YOUTUBE_MUSIC("YT Music", "YouTube Music"),
    SOUNDCLOUD("SoundCloud", "SoundCloud"),
}

internal data class ExternalAudioCandidate(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val source: ExternalAudioSource,
    val streamUrl: String? = null,
)

internal data class ExternalAudioHit(
    val source: ExternalAudioSource,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val title: String = "",
    val artist: String = "",
    val durationMs: Long = 0,
    val fetchedAtMs: Long = System.currentTimeMillis(),
)

private val AUDIO_NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
private val PARENS_SUFFIX = Regex("\\s*[(\\[]([^)\\]]*)[)\\]]")
private val UNWANTED_VARIANT_TOKENS = listOf(
    "cover", "live", "karaoke", "instrumental", "remix", "slowed", "reverb",
    "sped up", "nightcore", "8d", "bass boosted", "кавер", "минус", "ремикс",
    "замедлен", "концерт"
)

internal fun externalMirror(input: String): String? {
    val clean = input.trim().trimEnd('/').takeIf(String::isNotEmpty) ?: return null
    val uri = optional { URI(if ("://" in clean) clean else "https://$clean") } ?: return null
    if (uri.scheme != "https" || uri.host == null || uri.rawUserInfo != null || uri.query != null || uri.fragment != null) return null
    return uri.toString()
}

internal fun normalizeAudioText(text: String): String =
    text.lowercase(Locale.ROOT).replace('ё', 'е').replace(AUDIO_NON_ALNUM, " ").trim()

internal fun stripTrackParens(text: String): String =
    text.replace(PARENS_SUFFIX, " ").replace(Regex("\\s+"), " ").trim()

internal fun parseDurationTextMs(text: String?): Long {
    val parts = text?.trim()?.split(':')?.mapNotNull { it.trim().toLongOrNull() } ?: return 0L
    if (parts.size !in 2..3) return 0L
    val seconds = parts.fold(0L) { acc, v -> acc * 60L + v }
    return (seconds * 1000L).coerceAtLeast(0L)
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
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .writeTimeout(7, TimeUnit.SECONDS)
        .build()

    private val positiveCache = ConcurrentHashMap<String, ExternalAudioHit>()
    private val negativeCache = ConcurrentHashMap<String, Long>()
    private val _activeSources = MutableStateFlow<Map<String, ExternalAudioSource>>(emptyMap())
    val activeSources = _activeSources.asStateFlow()

    @Volatile private var scClientId: String? = store.preferences.getString("scClientId", null)
    @Volatile private var scClientIdAt: Long = store.preferences.getLong("scClientIdAt", 0L)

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

    fun resolve(track: Track): ExternalAudioHit? {
        val now = System.currentTimeMillis()
        positiveCache[track.id]?.takeIf { now - it.fetchedAtMs < HIT_TTL_MS }?.let { cached ->
            _activeSources.value = _activeSources.value + (track.id to cached.source)
            return cached
        }
        negativeCache[track.id]?.takeIf { now - it < MISS_TTL_MS }?.let {
            clearActive(track.id)
            return null
        }

        val query = "${track.artists.firstOrNull()?.title.orEmpty()} ${track.title}".trim()
        if (query.isBlank()) return null

        val hit = store.externalMirror?.let { mirror ->
            tryPiped(mirror, track, query) ?: tryInvidious(mirror, track, query)
        } ?: tryYouTubeMusic(track, query) ?: trySoundCloud(track, query)

        if (hit != null) {
            positiveCache[track.id] = hit
            negativeCache.remove(track.id)
            _activeSources.value = _activeSources.value + (track.id to hit.source)
        } else {
            positiveCache.remove(track.id)
            negativeCache[track.id] = now
            clearActive(track.id)
        }
        return hit
    }

    private fun tryPiped(mirror: String, track: Track, query: String): ExternalAudioHit? {
        val encoded = encode(query)
        val json = getJson("$mirror/search?q=$encoded&filter=music_songs") as? JSONObject
            ?: getJson("$mirror/search?q=$encoded&filter=videos") as? JSONObject
            ?: return null
        val candidates = json.arr("items").objects().mapNotNull { item ->
            val rawUrl = item.text("url") ?: return@mapNotNull null
            val videoId = rawUrl.substringAfter("v=", "").substringBefore('&').ifBlank {
                rawUrl.substringAfterLast('/')
            }.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = item.text("title") ?: return@mapNotNull null
            val artist = item.text("uploaderName").orEmpty()
            val durationMs = item.optLong("duration", 0L).coerceAtLeast(0L) * 1000L
            ExternalAudioCandidate(videoId, title, artist, durationMs, ExternalAudioSource.PIPED)
        }
        val best = rankCandidates(track, candidates).take(2)
        for (candidate in best) {
            val streams = getJson("$mirror/streams/${candidate.id}") as? JSONObject ?: continue
            val audio = streams.arr("audioStreams").objects()
                .filter { !it.optBoolean("videoOnly", false) && !it.text("url").isNullOrBlank() }
                .sortedWith(compareByDescending<JSONObject> {
                    it.text("mimeType")?.startsWith("audio/mp4") == true
                }.thenByDescending { it.optInt("bitrate", 0) })
                .firstOrNull() ?: continue
            val streamUrl = audio.text("url")?.takeIf { it.startsWith("https://") } ?: continue
            return ExternalAudioHit(
                source = ExternalAudioSource.PIPED,
                url = streamUrl,
                title = candidate.title,
                artist = candidate.artist,
                durationMs = candidate.durationMs,
            )
        }
        return null
    }

    private fun tryInvidious(mirror: String, track: Track, query: String): ExternalAudioHit? {
        val items = getJson("$mirror/api/v1/search?q=${encode(query)}&type=video") as? JSONArray ?: return null
        val candidates = items.objects().mapNotNull { item ->
            val videoId = item.text("videoId") ?: return@mapNotNull null
            val title = item.text("title") ?: return@mapNotNull null
            val artist = item.text("author").orEmpty()
            val durationMs = item.optLong("lengthSeconds", 0L).coerceAtLeast(0L) * 1000L
            ExternalAudioCandidate(videoId, title, artist, durationMs, ExternalAudioSource.INVIDIOUS)
        }
        val best = rankCandidates(track, candidates).take(2)
        for (candidate in best) {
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
            return ExternalAudioHit(
                source = ExternalAudioSource.INVIDIOUS,
                url = streamUrl,
                title = candidate.title,
                artist = candidate.artist,
                durationMs = candidate.durationMs,
            )
        }
        return null
    }

    private fun tryYouTubeMusic(track: Track, query: String): ExternalAudioHit? {
        val candidates = searchYouTubeMusic(query, withSongsFilter = true)
            .ifEmpty { searchYouTubeMusic(query, withSongsFilter = false) }
        val ranked = rankCandidates(track, candidates).take(2)
        for (candidate in ranked) {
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
            val artist = parts.firstOrNull { parseDurationTextMs(it) == 0L && it.lowercase(Locale.ROOT) !in setOf("трек", "song", "видео", "video") }.orEmpty()
            ExternalAudioCandidate(videoId, title, artist, durationMs, ExternalAudioSource.YOUTUBE_MUSIC)
        }
    }

    private fun resolveYouTubePlayer(candidate: ExternalAudioCandidate): ExternalAudioHit? {
        val clients = listOf(
            Triple(
                "ANDROID_VR",
                JSONObject().put("clientName", "ANDROID_VR").put("clientVersion", "1.60.19").put("androidSdkVersion", 32).put("hl", "ru").put("gl", "RU"),
                "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            ),
            Triple(
                "IOS",
                JSONObject().put("clientName", "IOS").put("clientVersion", "20.10.4").put("deviceModel", "iPhone16,2").put("hl", "ru").put("gl", "RU"),
                "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)",
            ),
        )
        for ((_, clientObj, ua) in clients) {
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
            return ExternalAudioHit(
                source = ExternalAudioSource.YOUTUBE_MUSIC,
                url = streamUrl,
                headers = mapOf("User-Agent" to ua),
                title = candidate.title,
                artist = candidate.artist,
                durationMs = candidate.durationMs,
            )
        }
        return null
    }

    private fun trySoundCloud(track: Track, query: String): ExternalAudioHit? {
        var clientId = soundCloudClientId(forceRefresh = false) ?: return null
        var (status, search) = getJsonWithStatus(
            "https://api-v2.soundcloud.com/search/tracks?q=${encode(query)}&client_id=$clientId&limit=10",
            mapOf("User-Agent" to WEB_UA),
        )
        if (status in setOf(401, 403)) {
            clientId = soundCloudClientId(forceRefresh = true) ?: return null
            val retry = getJsonWithStatus(
                "https://api-v2.soundcloud.com/search/tracks?q=${encode(query)}&client_id=$clientId&limit=10",
                mapOf("User-Agent" to WEB_UA),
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
            val progressive = item.obj("media").arr("transcodings").objects()
                .firstOrNull { it.obj("format").text("protocol") == "progressive" && !it.text("url").isNullOrBlank() }
                ?.text("url") ?: return@mapNotNull null
            val candidate = ExternalAudioCandidate(id, title, artist, durationMs, ExternalAudioSource.SOUNDCLOUD, progressive)
            val score = scoreExternalCandidate(track, candidate)
            if (score < 0) null else candidate to score
        }.sortedByDescending { it.second }.map { it.first }

        for (candidate in scored.take(2)) {
            val transcodingUrl = candidate.streamUrl ?: continue
            val sep = if ('?' in transcodingUrl) '&' else '?'
            val resolved = getJson("$transcodingUrl${sep}client_id=$clientId", mapOf("User-Agent" to WEB_UA)) as? JSONObject ?: continue
            val mp3Url = resolved.text("url")?.takeIf { it.startsWith("https://") } ?: continue
            return ExternalAudioHit(
                source = ExternalAudioSource.SOUNDCLOUD,
                url = mp3Url,
                headers = mapOf("User-Agent" to WEB_UA),
                title = candidate.title,
                artist = candidate.artist,
                durationMs = candidate.durationMs,
            )
        }
        return null
    }

    private fun soundCloudClientId(forceRefresh: Boolean): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            scClientId?.takeIf { now - scClientIdAt < SC_ID_TTL_MS }?.let { return it }
        }
        val html = getText("https://soundcloud.com", mapOf("User-Agent" to WEB_UA)) ?: return null
        val scripts = Regex("""https://a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""").findAll(html).map { it.value }.toList().asReversed()
        val idRegex = Regex("""client_id\s*:\s*"([a-zA-Z0-9]{32})"""")
        for (scriptUrl in scripts.take(6)) {
            val js = getText(scriptUrl, mapOf("User-Agent" to WEB_UA), maxChars = 2 * 1024 * 1024) ?: continue
            val found = idRegex.find(js)?.groupValues?.getOrNull(1) ?: continue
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

    private fun getText(url: String, headers: Map<String, String> = emptyMap(), maxChars: Int = 512 * 1024): String? =
        getTextWithStatus(url, headers, maxChars).second

    private fun getTextWithStatus(url: String, headers: Map<String, String> = emptyMap(), maxChars: Int = 512 * 1024): Pair<Int, String?> {
        if (!url.startsWith("https://")) return 0 to null
        val builder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        return try {
            client.newCall(builder.build()).execute().use { response ->
                val code = response.code
                if (code !in 200..299) return code to null
                val body = response.body?.string()?.takeIf { it.length <= maxChars }
                code to body
            }
        } catch (_: IOException) {
            0 to null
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
            client.newCall(builder.build()).execute().use { response ->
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
        private const val MISS_TTL_MS = 10 * 60_000L
        private const val SC_ID_TTL_MS = 24 * 60 * 60_000L
        private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
