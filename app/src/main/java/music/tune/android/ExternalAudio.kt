package music.tune.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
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
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.ceil

internal enum class ExternalAudioSource(val shortName: String, val displayName: String) {
    VK("VK", "ВКонтакте"),
    MP3UK("MP3uk", "MP3uk"),
    HITMOTOP("Hitmotop", "Hitmotop"),
    LMUSIC("LMusic", "LMusic"),
    MP3PM("MP3.pm", "MP3.pm"),
    JIOSAAVN("JioSaavn", "JioSaavn"),
    SOUNDCLOUD("SoundCloud", "SoundCloud"),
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

internal data class ExternalAudioOption(
    val candidate: ExternalAudioCandidate,
    val score: Int,
    val soundCloudTranscodings: List<SoundCloudTranscoding> = emptyList(),
    val soundCloudAuth: String? = null,
)

internal data class HlsSegment(
    val url: String,
    val keyUrl: String? = null,
    val iv: ByteArray? = null,
    val sequence: Long = 0L,
)

internal data class VkSessionData(
    val cookie: String,
    val token: String,
    val expiresSec: Long,
    val userName: String,
)

private val HLS_MAP_URI_RE = Regex("""URI="([^"]+)"|URI=([^,\s]+)""")
private val HLS_KEY_METHOD_RE = Regex("""METHOD=([A-Za-z0-9-]+)""", RegexOption.IGNORE_CASE)
private val HLS_KEY_URI_RE = Regex("""URI="([^"]+)"""")
private val HLS_KEY_IV_RE = Regex("""IV=0[xX]([0-9a-fA-F]+)""")
private val SC_CLIENT_ID_JSON_RE = Regex("""client_id\s*:\s*"([a-zA-Z0-9]{32})"""")
private val SC_CLIENT_ID_QUERY_RE = Regex("""client_id=([a-zA-Z0-9]{32})""")

private fun parseHexIv(hex: String): ByteArray? {
    val clean = hex.trim()
    if (clean.isEmpty() || clean.length > 32) return null
    val padded = clean.padStart(32, '0')
    val out = ByteArray(16)
    for (i in 0 until 16) {
        val value = padded.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
        out[i] = value.toByte()
    }
    return out
}

internal fun hlsSequenceIv(sequence: Long): ByteArray {
    val iv = ByteArray(16)
    var v = sequence
    for (i in 15 downTo 8) {
        iv[i] = (v and 0xFFL).toByte()
        v = v ushr 8
    }
    return iv
}

internal fun decryptAes128Cbc(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    return cipher.doFinal(data)
}

internal fun isMpegTsPacketStream(data: ByteArray): Boolean =
    data.size >= 188 && data[0] == 0x47.toByte() && (data.size < 376 || data[188] == 0x47.toByte())

internal fun extractMpegTsAudio(data: ByteArray, audioPidBox: IntArray, output: OutputStream) {
    var pos = 0
    while (pos + 188 <= data.size) {
        if (data[pos] != 0x47.toByte()) {
            pos++
            continue
        }
        val b1 = data[pos + 1].toInt() and 0xFF
        val b2 = data[pos + 2].toInt() and 0xFF
        val b3 = data[pos + 3].toInt() and 0xFF
        val pusi = (b1 and 0x40) != 0
        val pid = ((b1 and 0x1F) shl 8) or b2
        val afc = (b3 and 0x30) ushr 4
        if ((afc and 1) == 0) {
            pos += 188
            continue
        }
        var offset = pos + 4
        if ((afc and 2) != 0) {
            val adaptLen = data[offset].toInt() and 0xFF
            offset += 1 + adaptLen
        }
        val packetEnd = pos + 188
        pos += 188
        if (offset >= packetEnd || pid == 0 || pid == 0x1FFF) continue
        if (pusi && offset + 9 <= packetEnd &&
            data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() && data[offset + 2] == 1.toByte()
        ) {
            val streamId = data[offset + 3].toInt() and 0xFF
            if (streamId in 0xC0..0xDF) {
                audioPidBox[0] = pid
                val pesHeaderLen = 9 + (data[offset + 8].toInt() and 0xFF)
                val payloadStart = offset + pesHeaderLen
                if (payloadStart < packetEnd) {
                    output.write(data, payloadStart, packetEnd - payloadStart)
                }
            }
        } else if (!pusi && audioPidBox[0] == pid) {
            output.write(data, offset, packetEnd - offset)
        }
    }
}

private val IPV4_FIRST_DNS = object : Dns {
    override fun lookup(hostname: String): List<java.net.InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        val v4 = addresses.filterIsInstance<Inet4Address>()
        val rest = addresses.filterNot { it is Inet4Address }
        return if (v4.isEmpty()) rest else v4 + rest
    }
}

internal fun resolveHttpsUrl(raw: String, baseUrl: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val resolved = if (trimmed.startsWith("https://")) {
        trimmed
    } else {
        baseUrl.toHttpUrlOrNull()?.resolve(trimmed)?.toString() ?: try {
            java.net.URI(baseUrl).resolve(trimmed).toString()
        } catch (_: Exception) {
            return null
        }
    }
    return resolved.takeIf { it.startsWith("https://") }
}

internal fun parseHlsSegments(m3u8: String, baseUrl: String): List<HlsSegment> {
    val lines = m3u8.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    val segments = mutableListOf<HlsSegment>()
    for (line in lines) {
        if (line.startsWith("#EXT-X-MAP")) {
            val match = HLS_MAP_URI_RE.find(line)
            val rawUri = match?.groupValues?.getOrNull(1)?.takeIf(String::isNotEmpty)
                ?: match?.groupValues?.getOrNull(2)?.takeIf(String::isNotEmpty)
            if (rawUri != null) {
                resolveHttpsUrl(rawUri, baseUrl)?.let { segments += HlsSegment(url = it) }
            }
            break
        }
    }
    var seq = 0L
    var currentKeyUrl: String? = null
    var currentIv: ByteArray? = null
    for (line in lines) {
        if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
            seq = line.substringAfter(':').trim().toLongOrNull() ?: seq
            continue
        }
        if (line.startsWith("#EXT-X-KEY")) {
            val method = HLS_KEY_METHOD_RE.find(line)?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT) ?: "NONE"
            when (method) {
                "NONE" -> {
                    currentKeyUrl = null
                    currentIv = null
                }
                "AES-128" -> {
                    val rawKeyUri = HLS_KEY_URI_RE.find(line)?.groupValues?.getOrNull(1) ?: return emptyList()
                    currentKeyUrl = resolveHttpsUrl(rawKeyUri, baseUrl) ?: return emptyList()
                    val rawIv = HLS_KEY_IV_RE.find(line)?.groupValues?.getOrNull(1)
                    currentIv = if (rawIv != null) (parseHexIv(rawIv) ?: return emptyList()) else null
                }
                else -> return emptyList()
            }
            continue
        }
        if (line.startsWith('#')) continue
        val segUrl = resolveHttpsUrl(line, baseUrl) ?: continue
        segments += HlsSegment(url = segUrl, keyUrl = currentKeyUrl, iv = currentIv, sequence = seq)
        seq++
    }
    return segments
}

internal fun parseHlsStreamUrls(m3u8: String, baseUrl: String): List<String> {
    val lines = m3u8.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    if (lines.any { it.startsWith("#EXT-X-KEY") && "METHOD=NONE" !in it.uppercase(Locale.ROOT) }) {
        return emptyList()
    }
    return parseHlsSegments(m3u8, baseUrl).map { it.url }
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

internal const val SC_PROXY_BASE = "https://tune-sc-proxy.netlify.app"

internal fun isSoundCloudMediaHost(url: String): Boolean {
    val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
    return host == "sndcdn.com" ||
        host.endsWith(".sndcdn.com") ||
        host == "soundcloud.cloud" ||
        host.endsWith(".soundcloud.cloud")
}

internal fun parseContentRangeTotal(header: String?): Int? {
    if (header.isNullOrBlank()) return null
    val slash = header.lastIndexOf('/')
    if (slash < 0 || slash + 1 >= header.length) return null
    val raw = header.substring(slash + 1).trim()
    if (raw.isEmpty() || raw == "*") return null
    return raw.toIntOrNull()?.takeIf { it >= 0 }
}

internal fun scEncodeQueryParam(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal fun scProxyHlsUrl(base: String, streamUrl: String): String =
    "${base.trimEnd('/')}/sc/hls?url=${scEncodeQueryParam(streamUrl)}"

internal fun scProxyMediaUrl(base: String, mediaUrl: String, rewrite: Boolean): String =
    "${base.trimEnd('/')}/sc/media?url=${scEncodeQueryParam(mediaUrl)}${if (rewrite) "&rewrite=1" else ""}"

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

internal fun scoreLooseCandidate(track: Track, candidate: ExternalAudioCandidate): Int {
    val strict = scoreExternalCandidate(track, candidate)
    if (strict >= 0) return strict

    val baseTrackNorm = normalizeAudioText(stripTrackParens(track.title))
        .ifBlank { normalizeAudioText(track.title) }
    val candTitleNorm = normalizeAudioText(candidate.title)
    val candArtistNorm = normalizeAudioText(candidate.artist)
    if (baseTrackNorm.isBlank() || candTitleNorm.isBlank()) return -1

    val titleTokens = baseTrackNorm.split(' ').filter { it.length >= 2 }
        .ifEmpty { baseTrackNorm.split(' ').filter(String::isNotBlank) }
    if (titleTokens.isEmpty()) return -1

    val candAll = " $candTitleNorm $candArtistNorm "
    val matchedTitle = titleTokens.count { " $it " in candAll }
    if (matchedTitle == 0) return -1

    var score = (matchedTitle * 30) / titleTokens.size
    if (" $baseTrackNorm " in " $candTitleNorm ") score += 12
    val artistMatch = track.artists.any { artist ->
        val norm = normalizeAudioText(artist.title)
        if (norm.isBlank()) return@any false
        val tokens = norm.split(' ').filter { it.length > 1 }.ifEmpty { norm.split(' ').filter(String::isNotBlank) }
        tokens.isNotEmpty() && (" $norm " in candAll || tokens.all { " $it " in candAll })
    }
    if (artistMatch) score += 15
    return score.coerceIn(1, 58)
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

    private data class CachedOptions(
        val options: List<ExternalAudioOption>,
        val fetchedAtMs: Long,
    )

    private val cookieJar = object : CookieJar {
        private val lock = Any()
        private val entries = LinkedHashMap<String, Cookie>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val now = System.currentTimeMillis()
            synchronized(lock) {
                for (cookie in cookies) {
                    val key = "${cookie.domain}|${cookie.path}|${cookie.name}"
                    if (cookie.expiresAt <= now) {
                        entries.remove(key)
                    } else {
                        entries[key] = cookie
                    }
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            synchronized(lock) {
                val it = entries.values.iterator()
                val matched = mutableListOf<Cookie>()
                while (it.hasNext()) {
                    val cookie = it.next()
                    if (cookie.expiresAt <= now) {
                        it.remove()
                    } else if (cookie.matches(url)) {
                        matched += cookie
                    }
                }
                return matched
            }
        }
    }

    private val client = OkHttpClient.Builder()
        .dns(IPV4_FIRST_DNS)
        .cookieJar(cookieJar)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()
    private val downloadClient = client.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val scProxyClient = client.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .build()
    private val scProxyDownloadClient = downloadClient.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .readTimeout(40, TimeUnit.SECONDS)
        .build()
    private val scChunkClient = OkHttpClient.Builder()
        .dns(IPV4_FIRST_DNS)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()
    private val scJsClient = client.newBuilder()
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val resolvePool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tune-ext-audio").apply { isDaemon = true }
    }
    private val activeRaceScope = ThreadLocal<RaceCancelScope?>()
    private val scClientIdLock = Any()
    private val vkLock = Any()

    private val positiveCache = ConcurrentHashMap<String, ExternalAudioHit>()
    private val pinnedHits = ConcurrentHashMap<String, ExternalAudioHit>()
    private val optionsCache = ConcurrentHashMap<String, CachedOptions>()
    private val negativeCache = ConcurrentHashMap<String, Long>()
    private val hlsPlaylistCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val _activeSources = MutableStateFlow<Map<String, ExternalAudioSource>>(emptyMap())
    val activeSources = _activeSources.asStateFlow()

    @Volatile private var vkCookie: String? = store.preferences.getString("vkCookie", null)
    @Volatile private var vkToken: String? = store.preferences.getString("vkToken", null)
    @Volatile private var vkExpiresSec: Long = store.preferences.getLong("vkExpires", 0L)
    private val _vkAccount = MutableStateFlow(
        if (!vkCookie.isNullOrBlank() || !vkToken.isNullOrBlank()) {
            store.preferences.getString("vkUserName", null)?.takeIf(String::isNotBlank) ?: "Подключён"
        } else null
    )
    val vkAccount = _vkAccount.asStateFlow()
    val hasVkSession: Boolean get() = !vkCookie.isNullOrBlank() || !vkToken.isNullOrBlank()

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
        pinnedHits.clear()
        optionsCache.clear()
        negativeCache.clear()
        hlsPlaylistCache.clear()
        clearActive()
    }

    fun saveVkSession(session: VkSessionData) {
        synchronized(vkLock) {
            vkCookie = session.cookie
            vkToken = session.token
            vkExpiresSec = session.expiresSec
            val display = session.userName.ifBlank { "Подключён" }
            store.preferences.edit()
                .putString("vkCookie", session.cookie)
                .putString("vkToken", session.token)
                .putLong("vkExpires", session.expiresSec)
                .putString("vkUserName", display)
                .apply()
            _vkAccount.value = display
            optionsCache.clear()
            negativeCache.clear()
        }
    }

    fun clearVkSession() {
        synchronized(vkLock) {
            vkCookie = null
            vkToken = null
            vkExpiresSec = 0L
            store.preferences.edit()
                .remove("vkCookie")
                .remove("vkToken")
                .remove("vkExpires")
                .remove("vkUserName")
                .apply()
            _vkAccount.value = null
            clearCache()
        }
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

    fun pinnedSource(trackId: String): ExternalAudioSource? {
        val name = store.preferences.getString("pinnedExtSrc:$trackId", null) ?: return null
        return ExternalAudioSource.entries.firstOrNull { it.name == name }
    }

    fun pinnedUrl(trackId: String): String? =
        store.preferences.getString("pinnedExtUrl:$trackId", null)?.takeIf(String::isNotBlank)

    fun pinnedTitle(trackId: String): String? =
        store.preferences.getString("pinnedExtTitle:$trackId", null)?.takeIf(String::isNotBlank)

    fun pinnedArtist(trackId: String): String? =
        store.preferences.getString("pinnedExtArtist:$trackId", null)?.takeIf(String::isNotBlank)

    fun pinnedDurationMs(trackId: String): Long =
        store.preferences.getLong("pinnedExtDur:$trackId", 0L).coerceAtLeast(0L)

    fun hasPinnedVariant(trackId: String): Boolean =
        pinnedHits.containsKey(trackId) || pinnedSource(trackId) != null

    fun pinHit(trackId: String, hit: ExternalAudioHit) {
        pinnedHits[trackId] = hit
        positiveCache[trackId] = hit
        negativeCache.remove(trackId)
        store.preferences.edit()
            .putString("pinnedExtSrc:$trackId", hit.source.name)
            .putString("pinnedExtUrl:$trackId", hit.url)
            .putString("pinnedExtTitle:$trackId", hit.title)
            .putString("pinnedExtArtist:$trackId", hit.artist)
            .putLong("pinnedExtDur:$trackId", hit.durationMs)
            .apply()
        rememberSource(trackId, hit.source)
    }

    fun clearPinnedHit(trackId: String) {
        pinnedHits.remove(trackId)
        store.preferences.edit()
            .remove("pinnedExtSrc:$trackId")
            .remove("pinnedExtUrl:$trackId")
            .remove("pinnedExtTitle:$trackId")
            .remove("pinnedExtArtist:$trackId")
            .remove("pinnedExtDur:$trackId")
            .apply()
        invalidateCache(trackId)
    }

    fun hasPinnedHit(trackId: String): Boolean = pinnedHits.containsKey(trackId)

    fun activeHitUrl(trackId: String): String? =
        pinnedHits[trackId]?.url ?: pinnedUrl(trackId) ?: positiveCache[trackId]?.url

    fun invalidateCache(trackId: String) {
        positiveCache.remove(trackId)
        negativeCache.remove(trackId)
        clearActive(trackId)
    }

    fun resolve(track: Track, exclude: Set<ExternalAudioSource> = emptySet()): ExternalAudioHit? {
        val now = System.currentTimeMillis()
        pinnedHits[track.id]?.takeIf { it.source !in exclude }?.let { return it }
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
                pinnedHits.remove(track.id)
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
                if (hasVkSession) ExternalAudioSource.VK to { tryVk(track, query) } else null,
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
                ExternalAudioSource.INVIDIOUS to { tryInvidiousAuto(track, query) },
            ),
        )
        return raceProviders(tier2)
    }

    fun cachedOptions(trackId: String): List<ExternalAudioOption>? {
        val cached = optionsCache[trackId] ?: return null
        if (System.currentTimeMillis() - cached.fetchedAtMs >= HIT_TTL_MS) {
            optionsCache.remove(trackId, cached)
            return null
        }
        return cached.options
    }

    fun searchAllOptions(track: Track, forceRefresh: Boolean = false): List<ExternalAudioOption> {
        if (!forceRefresh) {
            cachedOptions(track.id)?.let { return it }
        }
        val artistPrefix = track.artists.firstOrNull()?.title.orEmpty()
        val rawQuery = "$artistPrefix ${track.title}".trim()
        if (rawQuery.isBlank()) return emptyList()
        val stripped = stripTrackParens(track.title)
        val searchQuery = if (stripped.isNotBlank() && stripped != track.title) {
            "$artistPrefix $stripped".trim()
        } else rawQuery

        val queries: List<() -> List<ExternalAudioOption>> = buildList {
            if (hasVkSession) {
                add {
                    searchVkCandidates(rawQuery).ifEmpty {
                        if (searchQuery != rawQuery) searchVkCandidates(searchQuery) else emptyList()
                    }.mapNotNull { cand ->
                        val s = scoreLooseCandidate(track, cand)
                        if (s >= 0) ExternalAudioOption(cand, s) else null
                    }
                }
            }
            add {
                searchMp3UkCandidates(rawQuery).mapNotNull { cand ->
                    scoreLooseCandidate(track, cand).takeIf { it >= 0 }?.let { ExternalAudioOption(cand, it) }
                }
            }
            add {
                searchHitmotopCandidates(rawQuery).mapNotNull { cand ->
                    scoreLooseCandidate(track, cand).takeIf { it >= 0 }?.let { ExternalAudioOption(cand, it) }
                }
            }
            add {
                searchLMusicCandidates(rawQuery).mapNotNull { cand ->
                    scoreLooseCandidate(track, cand).takeIf { it >= 0 }?.let { ExternalAudioOption(cand, it) }
                }
            }
            add {
                searchMp3PmCandidates(rawQuery).mapNotNull { cand ->
                    scoreLooseCandidate(track, cand).takeIf { it >= 0 }?.let { ExternalAudioOption(cand, it) }
                }
            }
            add {
                searchJioSaavnCandidates(rawQuery).mapNotNull { cand ->
                    scoreLooseCandidate(track, cand).takeIf { it >= 0 }?.let { ExternalAudioOption(cand, it) }
                }
            }
            add {
                searchSoundCloudItems(searchQuery).mapNotNull { (cand, trans, auth) ->
                    scoreLooseCandidate(track, cand).takeIf { it >= 0 }?.let { ExternalAudioOption(cand, it, trans, auth) }
                }
            }
            add {
                searchAudiusCandidates(rawQuery).mapNotNull { cand ->
                    scoreLooseCandidate(track, cand).takeIf { it >= 0 }?.let { ExternalAudioOption(cand, it) }
                }
            }
        }

        val scope = RaceCancelScope()
        val completion = ExecutorCompletionService<List<ExternalAudioOption>>(resolvePool)
        val futures = queries.map { q ->
            completion.submit(Callable {
                val prev = activeRaceScope.get()
                activeRaceScope.set(scope)
                try {
                    if (scope.cancelled.get()) emptyList() else q()
                } finally {
                    activeRaceScope.set(prev)
                }
            })
        }
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        val all = mutableListOf<ExternalAudioOption>()
        try {
            repeat(futures.size) {
                val remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()).coerceAtLeast(1L)
                val future = completion.poll(remainMs, TimeUnit.MILLISECONDS) ?: return@repeat
                val chunk = try {
                    future.get()
                } catch (_: Exception) {
                    emptyList()
                }
                all.addAll(chunk)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            scope.cancel()
            futures.forEach { if (!it.isDone) it.cancel(true) }
        }

        val seen = HashSet<String>()
        val perSource = HashMap<ExternalAudioSource, Int>()
        val result = all
            .sortedWith(
                compareByDescending<ExternalAudioOption> { it.score }
                    .thenBy {
                        if (track.duration > 0 && it.candidate.durationMs > 0) abs(track.duration - it.candidate.durationMs)
                        else Long.MAX_VALUE
                    }
            )
            .filter { opt ->
                val key = "${opt.candidate.source.name}:${opt.candidate.id}"
                if (!seen.add(key)) return@filter false
                val count = perSource[opt.candidate.source] ?: 0
                if (count >= 8) return@filter false
                perSource[opt.candidate.source] = count + 1
                true
            }
            .take(50)
        if (result.isNotEmpty()) {
            optionsCache[track.id] = CachedOptions(result, System.currentTimeMillis())
        }
        return result
    }

    fun resolveOption(option: ExternalAudioOption): ExternalAudioHit? {
        val cand = option.candidate
        return when (cand.source) {
            ExternalAudioSource.VK -> resolveVkHit(cand)
            ExternalAudioSource.MP3UK,
            ExternalAudioSource.HITMOTOP,
            ExternalAudioSource.LMUSIC,
            ExternalAudioSource.MP3PM,
            ExternalAudioSource.AUDIUS -> probeCandidateHit(cand)
            ExternalAudioSource.JIOSAAVN -> resolveJioSaavnHit(cand)
            ExternalAudioSource.SOUNDCLOUD ->
                resolveSoundCloudItem(cand, option.soundCloudTranscodings, option.soundCloudAuth)
            ExternalAudioSource.INVIDIOUS -> null
        }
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

    private fun sendRangeChunk(
        url: String,
        headers: Map<String, String>,
        start: Int,
        end: Int,
        clientOverride: OkHttpClient = scChunkClient,
        retries: Int = 2,
    ): Pair<ByteArray, Int?> {
        var lastError: Throwable? = null
        for (attempt in 0..retries) {
            if (Thread.currentThread().isInterrupted) throw IOException("Cancelled")
            val builder = Request.Builder().url(url).get()
            var hasAccept = false
            headers.forEach { (k, v) ->
                if (k.equals("Accept", ignoreCase = true)) hasAccept = true
                if (!k.equals("Host", ignoreCase = true) &&
                    !k.equals("Accept-Encoding", ignoreCase = true) &&
                    !k.equals("Connection", ignoreCase = true)
                ) {
                    builder.header(k, v)
                }
            }
            if (!hasAccept) builder.header("Accept", "*/*")
            builder.header("Accept-Encoding", "identity")
            builder.header("Connection", "close")
            builder.header("Range", "bytes=$start-$end")
            try {
                clientOverride.newCall(builder.build()).execute().use { response ->
                    val code = response.code
                    if (code != 200 && code != 206) {
                        throw MusicError("Ошибка загрузки фрагмента ($code)")
                    }
                    val bytes = response.body?.bytes() ?: throw MusicError("Пустой фрагмент потока")
                    val total = if (code == 206) parseContentRangeTotal(response.header("Content-Range")) else null
                    return bytes to total
                }
            } catch (e: IOException) {
                lastError = e
            } catch (e: MusicError) {
                lastError = e
            }
            if (attempt < retries) {
                try {
                    Thread.sleep(150L)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Cancelled", ie)
                }
            }
        }
        throw (lastError as? MusicError) ?: MusicError("Не удалось получить файл трека", cause = lastError)
    }

    private fun downloadChunkedRange(
        url: String,
        headers: Map<String, String>,
        output: OutputStream,
        maxFileSize: Long,
        network: android.net.Network?,
        progress: (Int) -> Unit,
    ) {
        val chunkSize = 12 * 1024
        val concurrency = 28
        val chunkClient = if (network != null) {
            scChunkClient.newBuilder().socketFactory(network.socketFactory).build()
        } else {
            scChunkClient
        }
        val (firstBytes, total) = sendRangeChunk(url, headers, 0, chunkSize - 1, clientOverride = chunkClient)
        if (total == null || firstBytes.size >= total) {
            if (firstBytes.size.toLong() > maxFileSize) throw MusicError("Аудиофайл слишком большой")
            output.write(firstBytes)
            progress(100)
            return
        }
        if (total.toLong() > maxFileSize) throw MusicError("Аудиофайл слишком большой")

        val ranges = ArrayList<Pair<Int, Int>>()
        var offset = firstBytes.size
        while (offset < total) {
            val end = minOf(offset + chunkSize - 1, total - 1)
            ranges += offset to end
            offset = end + 1
        }
        val parts = ArrayList<Pair<Int, ByteArray>>(ranges.size + 1)
        parts += 0 to firstBytes
        var received = firstBytes.size
        progress((100L * received / total).toInt().coerceIn(0, 99))

        val completion = ExecutorCompletionService<Pair<Int, ByteArray>>(resolvePool)
        val inFlight = HashSet<Future<Pair<Int, ByteArray>>>()
        var nextIdx = 0
        try {
            while (inFlight.size < concurrency && nextIdx < ranges.size) {
                val (start, end) = ranges[nextIdx++]
                inFlight += completion.submit(Callable {
                    start to sendRangeChunk(url, headers, start, end, clientOverride = chunkClient).first
                })
            }
            while (inFlight.isNotEmpty()) {
                val future = completion.take()
                inFlight.remove(future)
                val (start, chunk) = try {
                    future.get()
                } catch (e: ExecutionException) {
                    throw (e.cause as? MusicError) ?: MusicError("Не удалось получить файл трека", cause = e.cause)
                }
                parts += start to chunk
                received += chunk.size
                progress((100L * received / total).toInt().coerceIn(0, 99))
                if (nextIdx < ranges.size) {
                    val (nextStart, nextEnd) = ranges[nextIdx++]
                    inFlight += completion.submit(Callable {
                        nextStart to sendRangeChunk(url, headers, nextStart, nextEnd, clientOverride = chunkClient).first
                    })
                }
            }
        } catch (t: Throwable) {
            inFlight.forEach { it.cancel(true) }
            if (t is InterruptedException) {
                Thread.currentThread().interrupt()
                throw MusicError("Загрузка отменена", cause = t)
            }
            throw t
        }
        parts.sortBy { it.first }
        for ((_, chunk) in parts) {
            output.write(chunk)
        }
        progress(100)
    }

    private fun downloadSoundCloudHlsAudio(
        segments: List<HlsSegment>,
        keys: Map<String, ByteArray>,
        headers: Map<String, String>,
        output: OutputStream,
    ) {
        data class ChunkJob(val segIdx: Int, val start: Int, val end: Int, val isFirst: Boolean)
        data class ChunkResult(val segIdx: Int, val start: Int, val isFirst: Boolean, val data: ByteArray, val total: Int?)

        val chunkSize = 12 * 1024
        val concurrency = 28
        val pending = ArrayDeque<ChunkJob>()
        segments.indices.forEach { idx ->
            pending.addLast(ChunkJob(idx, 0, chunkSize - 1, isFirst = true))
        }
        val segmentParts = Array(segments.size) { ArrayList<Pair<Int, ByteArray>>() }
        val completion = ExecutorCompletionService<ChunkResult>(resolvePool)
        val inFlight = HashSet<Future<ChunkResult>>()
        try {
            while (inFlight.size < concurrency && pending.isNotEmpty()) {
                val job = pending.removeFirst()
                val segUrl = segments[job.segIdx].url
                inFlight += completion.submit(Callable {
                    val (data, total) = sendRangeChunk(segUrl, headers, job.start, job.end)
                    ChunkResult(job.segIdx, job.start, job.isFirst, data, if (job.isFirst) total else null)
                })
            }
            while (inFlight.isNotEmpty()) {
                val future = completion.take()
                inFlight.remove(future)
                val res = try {
                    future.get()
                } catch (e: ExecutionException) {
                    throw (e.cause as? MusicError) ?: MusicError("Ошибка загрузки потока", cause = e.cause)
                }
                segmentParts[res.segIdx] += res.start to res.data
                if (res.isFirst) {
                    val total = res.total ?: res.data.size
                    var offset = res.data.size
                    while (offset < total) {
                        val end = minOf(offset + chunkSize - 1, total - 1)
                        pending.addLast(ChunkJob(res.segIdx, offset, end, isFirst = false))
                        offset = end + 1
                    }
                }
                while (inFlight.size < concurrency && pending.isNotEmpty()) {
                    val job = pending.removeFirst()
                    val segUrl = segments[job.segIdx].url
                    inFlight += completion.submit(Callable {
                        val (data, total) = sendRangeChunk(segUrl, headers, job.start, job.end)
                        ChunkResult(job.segIdx, job.start, job.isFirst, data, if (job.isFirst) total else null)
                    })
                }
            }
        } catch (t: Throwable) {
            inFlight.forEach { it.cancel(true) }
            if (t is InterruptedException) {
                Thread.currentThread().interrupt()
                throw MusicError("Загрузка отменена", cause = t)
            }
            throw t
        }

        val audioPidBox = intArrayOf(-1)
        for (idx in segments.indices) {
            val seg = segments[idx]
            val parts = segmentParts[idx]
            parts.sortBy { it.first }
            val totalLen = parts.sumOf { it.second.size }
            val raw = ByteArray(totalLen)
            var pos = 0
            for ((_, part) in parts) {
                System.arraycopy(part, 0, raw, pos, part.size)
                pos += part.size
            }
            val key = seg.keyUrl?.let(keys::get)
            val chunk = if (key != null) decryptAes128Cbc(raw, key, seg.iv ?: hlsSequenceIv(seg.sequence)) else raw
            if (isMpegTsPacketStream(chunk)) {
                extractMpegTsAudio(chunk, audioPidBox, output)
            } else {
                output.write(chunk)
            }
        }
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
        if (isSoundCloudMediaHost(url)) {
            downloadChunkedRange(url, headers, output, maxFileSize, network, progress)
            return
        }
        val builder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        val baseDlClient = if (url.startsWith(SC_PROXY_BASE)) scProxyDownloadClient else downloadClient
        val dlClient = baseDlClient.newBuilder()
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
        val cached = hlsPlaylistCache[m3u8Url]
        val playlist = if (cached != null && System.currentTimeMillis() - cached.second < 60_000L) {
            cached.first
        } else {
            if (cached != null) hlsPlaylistCache.remove(m3u8Url)
            getText(m3u8Url, headers, maxChars = 1024 * 1024)
                ?: throw MusicError("Не удалось загрузить поток")
        }
        val segments = parseHlsSegments(playlist, m3u8Url)
        if (segments.isEmpty()) throw MusicError("Пустой аудиопоток")
        val keys = HashMap<String, ByteArray>()
        for (seg in segments) {
            val keyUrl = seg.keyUrl ?: continue
            if (keyUrl in keys) continue
            val keyBytes = getBytes(keyUrl, headers, maxBytes = 1024)
                ?.takeIf { it.size == 16 }
                ?: throw MusicError("Не удалось загрузить ключ потока")
            keys[keyUrl] = keyBytes
        }
        if (isSoundCloudMediaHost(m3u8Url) || segments.any { isSoundCloudMediaHost(it.url) }) {
            downloadSoundCloudHlsAudio(segments, keys, headers, output)
            return
        }
        val audioPidBox = intArrayOf(-1)
        for (batchStart in segments.indices step 6) {
            val batchEnd = minOf(batchStart + 6, segments.size)
            val futures = (batchStart until batchEnd).map { idx ->
                val seg = segments[idx]
                resolvePool.submit(Callable {
                    val builder = Request.Builder().url(seg.url).get()
                    headers.forEach { (k, v) -> builder.header(k, v) }
                    val segClient = if (seg.url.startsWith(SC_PROXY_BASE)) scProxyDownloadClient else downloadClient
                    val raw = segClient.newCall(builder.build()).execute().use { response ->
                        if (!response.isSuccessful) throw MusicError("Ошибка загрузки потока")
                        val body = response.body ?: throw MusicError("Пустой фрагмент потока")
                        body.bytes()
                    }
                    val key = seg.keyUrl?.let(keys::get)
                    if (key != null) decryptAes128Cbc(raw, key, seg.iv ?: hlsSequenceIv(seg.sequence)) else raw
                })
            }
            try {
                for (future in futures) {
                    val bytes = try {
                        future.get()
                    } catch (e: ExecutionException) {
                        throw (e.cause as? MusicError) ?: MusicError("Ошибка загрузки потока")
                    }
                    if (isMpegTsPacketStream(bytes)) {
                        extractMpegTsAudio(bytes, audioPidBox, output)
                    } else {
                        output.write(bytes)
                    }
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
            val probeClient = when {
                url.startsWith(SC_PROXY_BASE) -> scProxyClient
                isSoundCloudMediaHost(url) -> scChunkClient
                else -> client
            }
            executeCall(builder.build(), probeClient).use { response ->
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

    private fun probeCandidateHit(candidate: ExternalAudioCandidate): ExternalAudioHit? {
        val url = candidate.streamUrl ?: return null
        val probe = probeStream(url, candidate.headers)
        if (!probe.ok) return null
        return ExternalAudioHit(
            source = candidate.source,
            url = url,
            headers = candidate.headers,
            title = candidate.title,
            artist = candidate.artist,
            durationMs = candidate.durationMs,
            supportsRange = probe.supportsRange,
        )
    }

    private fun probeRankedCandidates(
        track: Track,
        candidates: List<ExternalAudioCandidate>,
    ): ExternalAudioHit? {
        for (candidate in rankCandidates(track, candidates).take(2)) {
            probeCandidateHit(candidate)?.let { return it }
        }
        return null
    }

    private fun vkAccessToken(forceRefresh: Boolean): String? = synchronized(vkLock) {
        val nowSec = System.currentTimeMillis() / 1000L
        if (!forceRefresh) {
            vkToken?.takeIf { it.isNotBlank() && (vkExpiresSec == 0L || nowSec < vkExpiresSec - 300L) }?.let { return it }
        }
        val cookie = vkCookie?.takeIf { it.isNotBlank() } ?: return null
        val session = exchangeVkWebToken(cookie) ?: return null
        saveVkSession(session)
        return session.token
    }

    private fun searchVkCandidates(query: String): List<ExternalAudioCandidate> {
        var token = vkAccessToken(forceRefresh = false) ?: return emptyList()
        var root = callVkMethod("audio.search", token, mapOf("q" to query, "count" to "25")) ?: return emptyList()
        val errCode = root.optJSONObject("error")?.optInt("error_code", 0) ?: 0
        if (errCode == 5) {
            token = vkAccessToken(forceRefresh = true) ?: return emptyList()
            root = callVkMethod("audio.search", token, mapOf("q" to query, "count" to "25")) ?: return emptyList()
        }
        val items = root.optJSONObject("response")?.optJSONArray("items")?.objects().orEmpty()
        return items.mapNotNull { item ->
            if (item.optInt("content_restricted", 0) > 0) return@mapNotNull null
            val rawUrl = item.text("url")?.trim()?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            val title = item.text("title")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val artist = item.text("artist")?.trim().orEmpty()
            val durationMs = item.optLong("duration", 0L).coerceAtLeast(0L) * 1000L
            val ownerId = item.text("owner_id").orEmpty()
            val audioId = item.text("id").orEmpty()
            val id = if (ownerId.isNotEmpty() && audioId.isNotEmpty()) "${ownerId}_${audioId}" else rawUrl
            ExternalAudioCandidate(
                id = id,
                title = title,
                artist = artist,
                durationMs = durationMs,
                source = ExternalAudioSource.VK,
                streamUrl = rawUrl,
                headers = VK_HEADERS,
                isHls = ".m3u8" in rawUrl.lowercase(Locale.ROOT),
            )
        }
    }

    private fun resolveVkHit(candidate: ExternalAudioCandidate): ExternalAudioHit? {
        val url = candidate.streamUrl ?: return null
        val headers = candidate.headers.ifEmpty { VK_HEADERS }
        if (candidate.isHls) {
            val m3u8 = getText(url, headers, maxChars = 1024 * 1024) ?: return null
            val segments = parseHlsSegments(m3u8, url)
            val first = segments.firstOrNull() ?: return null
            first.keyUrl?.let { keyUrl ->
                val key = getBytes(keyUrl, headers, maxBytes = 1024)
                if (key == null || key.size != 16) return null
            }
            if (!probeStream(first.url, headers).ok) return null
            return ExternalAudioHit(
                source = ExternalAudioSource.VK,
                url = url,
                headers = headers,
                title = candidate.title,
                artist = candidate.artist,
                durationMs = candidate.durationMs,
                isHls = true,
                supportsRange = true,
            )
        }
        val probe = probeStream(url, headers)
        if (!probe.ok) return null
        return ExternalAudioHit(
            source = ExternalAudioSource.VK,
            url = url,
            headers = headers,
            title = candidate.title,
            artist = candidate.artist,
            durationMs = candidate.durationMs,
            isHls = false,
            supportsRange = probe.supportsRange,
        )
    }

    private fun tryVk(track: Track, query: String): ExternalAudioHit? {
        val candidates = searchVkCandidates(query)
        for (candidate in rankCandidates(track, candidates).take(2)) {
            resolveVkHit(candidate)?.let { return it }
        }
        return null
    }

    private fun searchMp3UkCandidates(query: String): List<ExternalAudioCandidate> {
        val (_, html, finalUrl) = getTextWithFinalUrl(
            "https://mp3uk.net/search?q=${encode(query)}",
            headers = mapOf("User-Agent" to WEB_UA, "Accept-Language" to "ru-RU,ru;q=0.9"),
            maxChars = 1024 * 1024,
        )
        if (html == null) return emptyList()
        val headers = mapOf("User-Agent" to WEB_UA, "Referer" to finalUrl)
        return parseMp3UkHtml(html, finalUrl).map { it.copy(headers = headers) }
    }

    private fun tryMp3Uk(track: Track, query: String): ExternalAudioHit? =
        probeRankedCandidates(track, searchMp3UkCandidates(query))

    private fun searchHitmotopCandidates(query: String): List<ExternalAudioCandidate> {
        val html = getText(
            "https://rus.hitmotop.com/search?q=${encode(query)}",
            headers = mapOf("User-Agent" to WEB_UA, "Accept-Language" to "ru-RU,ru;q=0.9"),
            maxChars = 1024 * 1024,
        ) ?: return emptyList()
        val headers = mapOf("User-Agent" to WEB_UA, "Referer" to "https://rus.hitmotop.com/")
        return parseHitmotopHtml(html).map { it.copy(headers = headers) }
    }

    private fun tryHitmotop(track: Track, query: String): ExternalAudioHit? =
        probeRankedCandidates(track, searchHitmotopCandidates(query))

    private fun searchLMusicCandidates(query: String): List<ExternalAudioCandidate> {
        val headers = mapOf("User-Agent" to WEB_UA, "Referer" to "https://lmusic.kz/")
        val html = getText(
            "https://lmusic.kz/search?q=${encode(query)}",
            headers = mapOf("User-Agent" to WEB_UA, "Accept-Language" to "ru-RU,ru;q=0.9"),
            maxChars = 1024 * 1024,
        ) ?: return emptyList()
        return parseLMusicHtml(html).map { it.copy(headers = headers) }
    }

    private fun tryLMusic(track: Track, query: String): ExternalAudioHit? =
        probeRankedCandidates(track, searchLMusicCandidates(query))

    private fun searchMp3PmCandidates(query: String): List<ExternalAudioCandidate> {
        val headers = mapOf("User-Agent" to WEB_UA, "Referer" to "https://mp3.pm/")
        val html = getText(
            "https://mp3.pm/s/f/${encode(query.lowercase(Locale.ROOT))}/",
            headers = mapOf("User-Agent" to WEB_UA, "Accept-Language" to "ru-RU,ru;q=0.9"),
            maxChars = 1024 * 1024,
        ) ?: return emptyList()
        return parseMp3PmHtml(html).map { it.copy(headers = headers) }
    }

    private fun tryMp3Pm(track: Track, query: String): ExternalAudioHit? =
        probeRankedCandidates(track, searchMp3PmCandidates(query))

    private fun searchAudiusCandidates(query: String): List<ExternalAudioCandidate> {
        val headers = mapOf("User-Agent" to WEB_UA)
        val json = getJson(
            "https://api.audius.co/v1/tracks/search?query=${encode(query)}",
            headers = headers,
        ) as? JSONObject ?: return emptyList()
        return json.arr("data").objects().mapNotNull { item ->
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
                headers = headers,
            )
        }
    }

    private fun tryAudius(track: Track, query: String): ExternalAudioHit? =
        probeRankedCandidates(track, searchAudiusCandidates(query))

    private fun searchJioSaavnCandidates(query: String): List<ExternalAudioCandidate> {
        val json = getJson(
            "https://www.jiosaavn.com/api.php?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=web6dot0&q=${encode(query)}&p=1&n=10",
            headers = mapOf("User-Agent" to WEB_UA),
        ) as? JSONObject ?: return emptyList()
        val results = json.arr("results").objects()
        if (results.isEmpty()) return emptyList()
        val headers = mapOf("User-Agent" to WEB_UA)
        return results.mapNotNull { item ->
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
            ExternalAudioCandidate(id, title, artist, durationMs, ExternalAudioSource.JIOSAAVN, encrypted, headers = headers)
        }
    }

    private fun resolveJioSaavnHit(candidate: ExternalAudioCandidate): ExternalAudioHit? {
        val rawUrl = candidate.streamUrl?.let(::decryptJioSaavnUrl) ?: return null
        val headers = candidate.headers.ifEmpty { mapOf("User-Agent" to WEB_UA) }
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
        return null
    }

    private fun tryJioSaavn(track: Track, query: String): ExternalAudioHit? {
        val candidates = searchJioSaavnCandidates(query)
        for (candidate in rankCandidates(track, candidates).take(2)) {
            resolveJioSaavnHit(candidate)?.let { return it }
        }
        return null
    }

    private data class SoundCloudEntry(
        val candidate: ExternalAudioCandidate,
        val transcodings: List<SoundCloudTranscoding>,
        val trackAuth: String?,
    )

    private fun searchSoundCloudItems(query: String): List<SoundCloudEntry> {
        val headers = mapOf("User-Agent" to WEB_UA)
        var search = getJson(
            "$SC_PROXY_BASE/sc/search?q=${scEncodeQueryParam(query)}&limit=20&compact=1",
            headers,
        )
        if ((search as? JSONObject)?.optJSONArray("collection") == null) {
            var clientId = soundCloudClientId(forceRefresh = false) ?: return emptyList()
            val (status, direct) = getJsonWithStatus(
                "https://api-v2.soundcloud.com/search/tracks?q=${encode(query)}&client_id=$clientId&limit=20",
                headers,
            )
            search = if (status in setOf(401, 403)) {
                clientId = soundCloudClientId(forceRefresh = true) ?: return emptyList()
                getJsonWithStatus(
                    "https://api-v2.soundcloud.com/search/tracks?q=${encode(query)}&client_id=$clientId&limit=20",
                    headers,
                ).second
            } else {
                direct
            }
        }
        val collection = (search as? JSONObject)?.arr("collection")?.objects().orEmpty()
        return collection.mapNotNull { item ->
            val policy = item.text("policy").orEmpty()
            if (policy == "SNIP" || policy == "BLOCK") return@mapNotNull null
            val id = item.text("id") ?: return@mapNotNull null
            val title = item.text("title") ?: return@mapNotNull null
            val artist = item.obj("user").text("username").orEmpty()
            val durationMs = item.optLong("duration", 0L).coerceAtLeast(0L)
            val transcodings = selectSoundCloudTranscodings(item)
            val first = transcodings.firstOrNull() ?: return@mapNotNull null
            val candidate = ExternalAudioCandidate(id, title, artist, durationMs, ExternalAudioSource.SOUNDCLOUD, first.url, isHls = first.isHls)
            SoundCloudEntry(candidate, transcodings, item.text("track_authorization"))
        }
    }

    private fun resolveSoundCloudItem(
        candidate: ExternalAudioCandidate,
        transcodings: List<SoundCloudTranscoding>,
        trackAuth: String?,
    ): ExternalAudioHit? {
        val headers = mapOf("User-Agent" to WEB_UA)
        val authQuery = trackAuth?.takeIf(String::isNotBlank)?.let { "&auth=${scEncodeQueryParam(it)}" }.orEmpty()
        for (transcoding in transcodings) {
            val resolveUrl = "$SC_PROXY_BASE/sc/resolve?url=${scEncodeQueryParam(transcoding.url)}$authQuery"
            val resolved = getJson(resolveUrl, headers) as? JSONObject ?: continue
            val streamUrl = resolved.text("url")?.takeIf { it.startsWith("https://") } ?: continue
            if (transcoding.isHls) {
                val directM3u8 = getText(streamUrl, headers, maxChars = 1024 * 1024)
                if (directM3u8 != null && parseHlsStreamUrls(directM3u8, streamUrl).isNotEmpty()) {
                    hlsPlaylistCache[streamUrl] = directM3u8 to System.currentTimeMillis()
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
                }
                if (transcoding.priority <= 3) {
                    return ExternalAudioHit(
                        source = ExternalAudioSource.SOUNDCLOUD,
                        url = scProxyHlsUrl(SC_PROXY_BASE, streamUrl),
                        headers = headers,
                        title = candidate.title,
                        artist = candidate.artist,
                        durationMs = candidate.durationMs,
                        isHls = false,
                        supportsRange = false,
                    )
                } else {
                    val proxiedM3u8 = scProxyMediaUrl(SC_PROXY_BASE, streamUrl, rewrite = true)
                    val m3u8 = getText(proxiedM3u8, headers, maxChars = 1024 * 1024) ?: continue
                    val probeUrl = parseHlsStreamUrls(m3u8, proxiedM3u8).firstOrNull() ?: continue
                    if (!probeStream(probeUrl, headers).ok) continue
                    return ExternalAudioHit(
                        source = ExternalAudioSource.SOUNDCLOUD,
                        url = proxiedM3u8,
                        headers = headers,
                        title = candidate.title,
                        artist = candidate.artist,
                        durationMs = candidate.durationMs,
                        isHls = true,
                        supportsRange = true,
                    )
                }
            } else {
                val directProbe = probeStream(streamUrl, headers)
                if (directProbe.ok) {
                    return ExternalAudioHit(
                        source = ExternalAudioSource.SOUNDCLOUD,
                        url = streamUrl,
                        headers = headers,
                        title = candidate.title,
                        artist = candidate.artist,
                        durationMs = candidate.durationMs,
                        isHls = false,
                        supportsRange = directProbe.supportsRange,
                    )
                }
                return ExternalAudioHit(
                    source = ExternalAudioSource.SOUNDCLOUD,
                    url = scProxyMediaUrl(SC_PROXY_BASE, streamUrl, rewrite = false),
                    headers = headers,
                    title = candidate.title,
                    artist = candidate.artist,
                    durationMs = candidate.durationMs,
                    isHls = false,
                    supportsRange = true,
                )
            }
        }

        val clientId = soundCloudClientId(forceRefresh = false) ?: return null
        val authSuffix = trackAuth?.takeIf(String::isNotBlank)?.let { "&track_authorization=${encode(it)}" }.orEmpty()
        for (transcoding in transcodings) {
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
        return null
    }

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
        val entries = searchSoundCloudItems(query)
        if (entries.isEmpty()) return null
        val scored = entries.mapNotNull { entry ->
            val durationMs = entry.candidate.durationMs
            if (track.duration > 60_000L && durationMs in 1L..39_999L) return@mapNotNull null
            val score = scoreExternalCandidate(track, entry.candidate)
            if (score < 0) null else entry to score
        }.sortedByDescending { it.second }

        for ((entry, _) in scored.take(3)) {
            resolveSoundCloudItem(entry.candidate, entry.transcodings, entry.trackAuth)?.let { return it }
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

    private fun getBytes(url: String, headers: Map<String, String> = emptyMap(), maxBytes: Int = 64 * 1024): ByteArray? {
        if (!url.startsWith("https://")) return null
        val builder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        return try {
            val byteClient = if (url.startsWith(SC_PROXY_BASE)) scProxyClient else client
            executeCall(builder.build(), byteClient).use { response ->
                if (!response.isSuccessful) return null
                val bytes = response.body?.bytes() ?: return null
                if (bytes.size > maxBytes) null else bytes
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun callVkMethod(method: String, token: String, params: Map<String, String>): JSONObject? {
        val form = FormBody.Builder()
            .add("access_token", token)
            .add("v", VK_API_VERSION)
            .add("client_id", VK_APP_ID)
            .add("lang", "ru")
        params.forEach { (k, v) -> form.add(k, v) }
        val request = Request.Builder()
            .url("https://web.api.vk.ru/method/$method?v=$VK_API_VERSION&client_id=$VK_APP_ID")
            .post(form.build())
            .apply { VK_HEADERS.forEach { (k, v) -> header(k, v) } }
            .build()
        return try {
            executeCall(request).use { response ->
                if (!response.isSuccessful) return null
                val text = response.body?.string() ?: return null
                optional { JSONObject(text) }
            }
        } catch (_: IOException) {
            null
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
            val effectiveClient = when {
                httpClient === client && url.startsWith(SC_PROXY_BASE) -> scProxyClient
                httpClient === client && isSoundCloudMediaHost(url) -> scChunkClient
                else -> httpClient
            }
            executeCall(builder.build(), effectiveClient).use { response ->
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

    private fun encode(text: String): String = URLEncoder.encode(text, "UTF-8")

    companion object {
        private const val HIT_TTL_MS = 25 * 60_000L
        private const val MISS_TTL_MS = 60_000L
        private const val SC_ID_TTL_MS = 24 * 60 * 60_000L
        private const val INVIDIOUS_TTL_MS = 6 * 60 * 60_000L
        private const val VK_APP_ID = "6287487"
        private const val VK_API_VERSION = "5.289"
        private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        private val VK_HEADERS = mapOf("User-Agent" to WEB_UA, "Origin" to "https://vk.ru", "Referer" to "https://vk.ru/")
        private val vkClient = OkHttpClient.Builder()
            .dns(IPV4_FIRST_DNS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()

        fun exchangeVkWebToken(cookie: String): VkSessionData? {
            if (cookie.isBlank()) return null
            val endpoints = listOf(
                Triple("https://login.vk.ru/?act=web_token", "https://vk.ru", "https://vk.ru/"),
                Triple("https://login.vk.com/?act=web_token", "https://vk.com", "https://vk.com/"),
            )
            var data: JSONObject? = null
            for ((endpoint, origin, referer) in endpoints) {
                val form = FormBody.Builder()
                    .add("version", "1")
                    .add("app_id", VK_APP_ID)
                    .build()
                val req = Request.Builder()
                    .url(endpoint)
                    .post(form)
                    .header("Cookie", cookie)
                    .header("Origin", origin)
                    .header("Referer", referer)
                    .header("User-Agent", WEB_UA)
                    .build()
                data = try {
                    vkClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val text = resp.body?.string() ?: return@use null
                        optional { JSONObject(text) }?.optJSONObject("data")
                            ?.takeIf { !it.text("access_token").isNullOrBlank() }
                    }
                } catch (_: IOException) {
                    null
                }
                if (data != null) break
            }
            if (data == null) return null
            val token = data.text("access_token")?.takeIf(String::isNotBlank) ?: return null
            val expiresSec = data.optLong("expires", 0L)
            var userName = ""
            val userForm = FormBody.Builder()
                .add("access_token", token)
                .add("v", VK_API_VERSION)
                .add("client_id", VK_APP_ID)
                .add("lang", "ru")
                .build()
            val userReq = Request.Builder()
                .url("https://web.api.vk.ru/method/users.get?v=$VK_API_VERSION&client_id=$VK_APP_ID")
                .post(userForm)
                .apply { VK_HEADERS.forEach { (k, v) -> header(k, v) } }
                .build()
            try {
                vkClient.newCall(userReq).execute().use { resp ->
                    val json = optional { JSONObject(resp.body?.string().orEmpty()) }
                    val userObj = json?.optJSONArray("response")?.optJSONObject(0)
                    if (userObj != null) {
                        val first = userObj.text("first_name").orEmpty().trim()
                        val last = userObj.text("last_name").orEmpty().trim()
                        userName = listOf(first, last).filter(String::isNotEmpty).joinToString(" ")
                    }
                }
            } catch (_: IOException) {
            }
            return VkSessionData(cookie = cookie, token = token, expiresSec = expiresSec, userName = userName)
        }
    }
}
