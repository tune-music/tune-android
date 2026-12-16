package music.tune.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class DownloadStatus(
    val track: Track,
    val percent: Int? = null,
    val error: String? = null,
    val attempts: Int = 0,
    val exhausted: Boolean = false,
)

internal object DownloadRetryPolicy {
    const val MAX_AUTO_ATTEMPTS = 3
    const val MAX_NOT_FOUND_ATTEMPTS = 2

    fun isNotFoundError(error: Throwable?, message: String?): Boolean {
        if ((error as? MusicError)?.status == 404) return true
        val text = (error?.message ?: message).orEmpty().lowercase()
        return "не найден" in text || "недоступен" in text || "not found" in text
    }

    fun nextFailureState(previousAttempts: Int, error: Throwable?, message: String?): Pair<Int, Boolean> {
        val nextAttempts = (previousAttempts + 1).coerceAtLeast(1)
        val limit = if (isNotFoundError(error, message)) MAX_NOT_FOUND_ATTEMPTS else MAX_AUTO_ATTEMPTS
        return nextAttempts to (nextAttempts >= limit)
    }

    fun shouldSkipAutomaticEnqueue(
        trackId: String,
        currentStatus: DownloadStatus?,
        exhaustedIds: Set<String>,
    ): Boolean {
        if (trackId in exhaustedIds) return true
        return currentStatus?.exhausted == true
    }
}

internal enum class DownloadWait(val label: String) {
    WIFI("Ждём Wi‑Fi"),
    INTERNET("Ждём интернет"),
}

internal enum class AudioEdition { ORIGINAL, ALTERNATE, LOCAL }

internal data class ResolvedAudio(val uri: Uri, val headers: Map<String, String> = emptyMap()) {
    val local get() = uri.scheme == "file"
}

internal fun matchingDownload(requested: AudioEdition, saved: AudioEdition?, automatic: Boolean, offline: Boolean): Boolean {
    if (requested == saved || (automatic && offline)) return true
    return requested == AudioEdition.ORIGINAL && saved == null
}

internal fun canDownloadTrack(
    track: Track,
    hasDownloaded: Boolean,
    hasReplacement: Boolean,
    hasPluginAudio: Boolean,
    externalFallbackEnabled: Boolean,
    isSynthetic: Boolean,
): Boolean {
    if (hasDownloaded) return false
    if (!track.unavailable || hasReplacement || hasPluginAudio) return true
    return externalFallbackEnabled && !isSynthetic && track.title.isNotBlank()
}

internal class MusicFiles(private val store: MusicStore) {
    private val context get() = store.context
    private val _status = MutableStateFlow<Map<String, DownloadStatus>>(emptyMap())
    val status = _status.asStateFlow()
    private val _revision = MutableStateFlow(0)
    val revision = _revision.asStateFlow()
    private val _paused = MutableStateFlow(false)
    val paused = _paused.asStateFlow()
    private val _networkWait = MutableStateFlow<DownloadWait?>(null)
    val networkWait = _networkWait.asStateFlow()
    private var job: Job? = null
    private var user: String? = null
    private val pending = linkedMapOf<String, Track>()
    private val downloadAssets = Semaphore(2)
    private val activeAssets = mutableSetOf<Pair<String, String>>()
    private val forcedReplace = ConcurrentHashMap.newKeySet<String>()
    private val streamCache = ConcurrentHashMap<String, Pair<Long, Stream>>()
    private val resolvedLocal = ConcurrentHashMap<String, Boolean>()
    private val probedDurations = ConcurrentHashMap<String, Long>()
    private val knownTracks = Collections.synchronizedMap(object : LinkedHashMap<String, Track>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Track>?) = size > 4000
    })
    @Volatile private var coverIndexUid: String? = null
    @Volatile private var coverFolder: File? = null
    private val savedCoverNames = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var coverIndexReady = false
    @Volatile private var fileIndexUid: String? = null
    private val audioFileNames = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var fileIndexReady = false
    @Volatile private var cachedDownloaded: Pair<String, List<Track>>? = null

    private fun accountFolder(uid: String) = File(context.filesDir, "music/${digest(uid)}")
    private fun directory(uid: String) = accountFolder(uid).apply { mkdirs() }
    private fun streamDirectory(uid: String) = File(context.cacheDir, "audio/${digest(uid)}").apply { mkdirs() }

    private fun existing(directory: File, key: String): File? =
        EXTENSIONS.firstNotNullOfOrNull { ext -> File(directory, "$key.$ext").takeIf(File::isFile) }

    private fun key(id: String, variant: String = "") = digest("$id:$variant")
    private fun local(uid: String, id: String) = existing(directory(uid), key(id, "local"))
    private fun pinnedExternal(uid: String, id: String) = existing(directory(uid), key(id, "extpin"))
    private fun downloaded(uid: String, id: String) = existing(directory(uid), key(id))

    private fun artwork(uid: String, cover: String) = File(accountFolder(uid), "covers/${digest(cover)}.jpg")
    private fun embeddedCoverFile(uid: String, trackId: String) = File(accountFolder(uid), "covers/emb_${digest(trackId)}.jpg")
    private fun words(uid: String, trackId: String) = AtomicFile(File(accountFolder(uid), "lyrics/${digest(trackId)}.json"))

    fun embeddedCoverUri(trackId: String): String = "tune-embedded:$trackId"

    fun resolvedDurationMs(trackId: String): Long? = probedDurations[trackId]

    fun savedEmbeddedCover(trackId: String): File? {
        val uid = store.profile.value?.uid ?: return null
        if (coverIndexUid == uid && coverIndexReady) {
            if (savedCoverNames.isEmpty()) return null
            val name = "emb_${digest(trackId)}.jpg"
            return if (name in savedCoverNames) coverFolder?.let { File(it, name) } else null
        }
        return embeddedCoverFile(uid, trackId).takeIf(File::isFile)
    }

    fun savedCover(cover: String): File? {
        if (cover.startsWith("tune-embedded:")) {
            return savedEmbeddedCover(cover.removePrefix("tune-embedded:"))
        }
        val uid = store.profile.value?.uid ?: return null
        if (coverIndexUid == uid && coverIndexReady) {
            if (savedCoverNames.isEmpty()) return null
            val name = "${digest(cover)}.jpg"
            return if (name in savedCoverNames) coverFolder?.let { File(it, name) } else null
        }
        return artwork(uid, cover).takeIf(File::isFile)
    }

    fun savedLyrics(uid: String, trackId: String): AtomicFile? = words(uid, trackId).takeIf { it.baseFile.exists() }

    fun saveDownloadLyrics(uid: String, trackId: String, data: String) = synchronized(this) {
        if (downloaded(uid, trackId) != null) words(uid, trackId).writeText(data)
    }

    private fun pendingAssets(uid: String): Set<String> =
        store.preferences.getStringSet("downloadAssets:$uid", emptySet()).orEmpty()

    private fun exhaustedDownloadIds(uid: String): Set<String> =
        store.preferences.getStringSet("downloadsExhausted:$uid", emptySet()).orEmpty()

    private fun markExhausted(uid: String, trackId: String, exhausted: Boolean) = synchronized(this) {
        val current = exhaustedDownloadIds(uid)
        val next = if (exhausted) current + trackId else current - trackId
        if (next != current) {
            store.preferences.edit().putStringSet("downloadsExhausted:$uid", next).apply()
        }
    }

    private fun writeCoverBytes(uid: String, file: File, bytes: ByteArray): Boolean {
        if (file.isFile) return true
        file.parentFile?.mkdirs()
        val output = AtomicFile(file)
        val stream = output.startWrite()
        try {
            stream.write(bytes)
            output.finishWrite(stream)
            if (coverIndexUid == uid) savedCoverNames.add(file.name)
            return true
        } catch (_: Exception) {
            output.failWrite(stream)
            return false
        }
    }

    fun extractAndSaveEmbeddedCover(
        uid: String,
        trackId: String,
        audioFile: File,
        alsoSaveForCoverKey: String? = null,
    ): File? {
        val existingEmbedded = embeddedCoverFile(uid, trackId)
        val bytes = AudioFileProbe.embeddedArtwork(audioFile) ?: return existingEmbedded.takeIf(File::isFile)
        synchronized(this) {
            if (!existingEmbedded.isFile) writeCoverBytes(uid, existingEmbedded, bytes)
            if (!alsoSaveForCoverKey.isNullOrBlank() &&
                !alsoSaveForCoverKey.startsWith("tune-embedded:") &&
                !alsoSaveForCoverKey.startsWith("tune-cover:")
            ) {
                val target = artwork(uid, alsoSaveForCoverKey)
                if (!target.isFile && downloaded(uid, trackId) != null) {
                    writeCoverBytes(uid, target, bytes)
                }
            }
        }
        return existingEmbedded.takeIf(File::isFile)
    }

    fun ensureEmbeddedCover(trackId: String): File? {
        val uid = store.profile.value?.uid ?: return null
        savedEmbeddedCover(trackId)?.let { return it }
        val audioFile = local(uid, trackId)
            ?: pinnedExternal(uid, trackId)
            ?: downloaded(uid, trackId)
            ?: existing(streamDirectory(uid), key(trackId, "external"))
            ?: return null
        return extractAndSaveEmbeddedCover(uid, trackId, audioFile, knownTracks[trackId]?.cover)
    }

    private fun updateDownloadedEntry(uid: String, trackId: String, mutate: (JSONObject) -> Boolean) {
        var changed = false
        synchronized(this) {
            val entries = downloadEntries(uid)
            val idx = entries.indexOfFirst { it.text("id") == trackId }
            if (idx < 0) return@synchronized
            val row = entries[idx]
            if (!mutate(row)) return@synchronized
            val updated = entries.toMutableList().apply { set(idx, row) }
            store.preferences.edit().putString("downloads:$uid", JSONArray(updated).toString()).apply()
            cachedDownloaded = null
            changed = true
        }
        if (changed) _revision.value++
    }

    private fun probeDurationIfNeeded(uid: String, trackId: String, file: File) {
        val cachedDuration = probedDurations[trackId]
        val knownDuration = knownTracks[trackId]?.duration ?: 0L
        if (cachedDuration != null || knownDuration > 0L) return
        val probed = AudioFileProbe.durationMs(file) ?: return
        probedDurations[trackId] = probed
        updateDownloadedEntry(uid, trackId) { row ->
            val oldDur = row.optLong("durationMs", 0L)
            if (oldDur > 0L) false
            else {
                row.put("durationMs", probed)
                if (row.optLong("audioDurationMs", 0L) <= 0L) row.put("audioDurationMs", probed)
                true
            }
        }
    }

    private fun prepareDownloadAssets(uid: String, track: Track) {
        val key = uid to track.id
        if (track.id !in pendingAssets(uid) || !activeAssets.add(key)) return
        store.scope.launch {
            try {
                downloadAssets.withPermit {
                    if (store.profile.value?.uid != uid || store.offline || !has(track) || downloadConnection().wait != null) return@withPermit
                    val covered = optional { saveDownloadCover(uid, track) } == true
                    if (store.profile.value?.uid != uid || store.offline || downloadConnection().wait != null) return@withPermit
                    val lyricsChecked = optional { store.lyrics(track) } != null
                    if (covered && lyricsChecked) synchronized(this@MusicFiles) {
                        store.preferences.edit().putStringSet("downloadAssets:$uid", pendingAssets(uid) - track.id).apply()
                    }
                }
            } finally {
                activeAssets.remove(key)
            }
        }
    }

    private fun resumeDownloadAssets() {
        val uid = user ?: return
        if (store.offline) return
        val remaining = pendingAssets(uid)
        if (remaining.isEmpty()) return
        index(uid).filter { it.id in remaining }.forEach { prepareDownloadAssets(uid, it) }
    }

    private suspend fun saveDownloadCover(uid: String, track: Track): Boolean = withContext(Dispatchers.IO) {
        val cover = track.cover
        if (cover == null || cover.startsWith("tune-embedded:")) {
            val file = downloaded(uid, track.id) ?: return@withContext true
            if (savedEmbeddedCover(track.id) == null) {
                val extracted = extractAndSaveEmbeddedCover(uid, track.id, file)
                if (extracted != null && cover == null) {
                    updateDownloadedEntry(uid, track.id) { row ->
                        if (row.text("coverUri") == null) {
                            row.put("coverUri", embeddedCoverUri(track.id))
                            true
                        } else false
                    }
                }
            }
            return@withContext true
        }
        val url = coverUrl(cover, 800) ?: return@withContext true
        val file = artwork(uid, cover)
        if (file.isFile) return@withContext true
        val request = ImageRequest.Builder(context).data(url).size(800).allowHardware(false).build()
        val result = context.imageLoader.execute(request) as? SuccessResult
        val bitmap = (result?.drawable as? BitmapDrawable)?.bitmap
        if (bitmap != null) {
            val bytes = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, 92, bytes)) {
                synchronized(this@MusicFiles) {
                    if (!file.isFile && downloaded(uid, track.id) != null) {
                        writeCoverBytes(uid, file, bytes.toByteArray())
                    }
                }
                return@withContext true
            }
        }
        val audioFile = downloaded(uid, track.id) ?: return@withContext false
        val extracted = extractAndSaveEmbeddedCover(uid, track.id, audioFile, cover)
        extracted != null
    }

    fun hasId(id: String): Boolean {
        val uid = store.profile.value?.uid ?: return false
        if (fileIndexUid == uid && fileIndexReady) {
            val prefix = key(id)
            return EXTENSIONS.any { "$prefix.$it" in audioFileNames }
        }
        return downloaded(uid, id) != null
    }
    fun has(track: Track): Boolean = hasId(track.id)

    fun canDownload(track: Track): Boolean {
        val uid = store.profile.value?.uid
        val hasPlugin = uid != null && store.allowsPluginAudio(uid, track.id) && store.versions.hasAudio(track.id)
        return canDownloadTrack(
            track = track,
            hasDownloaded = has(track),
            hasReplacement = hasReplacement(track),
            hasPluginAudio = hasPlugin,
            externalFallbackEnabled = store.externalFallbackEnabled,
            isSynthetic = store.versions.isSyntheticTrackId(track.id),
        )
    }
    fun hasReplacement(track: Track): Boolean {
        val uid = store.profile.value?.uid ?: return false
        if (fileIndexUid == uid && fileIndexReady) {
            val prefix = key(track.id, "local")
            return EXTENSIONS.any { "$prefix.$it" in audioFileNames }
        }
        return local(uid, track.id) != null
    }

    fun hasPinnedExternal(track: Track): Boolean {
        val uid = store.profile.value?.uid ?: return false
        if (fileIndexUid == uid && fileIndexReady) {
            val prefix = key(track.id, "extpin")
            return EXTENSIONS.any { "$prefix.$it" in audioFileNames }
        }
        return pinnedExternal(uid, track.id) != null
    }
    fun selectedVersion(uid: String, id: String) = store.preferences.getString("edition:${digest("$uid:$id")}", "auto") ?: "auto"

    fun selectVersion(track: Track, value: String) {
        val uid = store.requireUser().uid
        val key = "edition:${digest("$uid:${track.id}")}"
        if (value == "auto") store.preferences.edit().remove(key).apply()
        else store.preferences.edit().putString(key, value).apply()
    }

    fun downloaded(): List<Track> {
        val uid = store.profile.value?.uid ?: return emptyList()
        cachedDownloaded?.takeIf { it.first == uid }?.second?.let { return it }
        return synchronized(this) {
            cachedDownloaded?.takeIf { it.first == uid }?.second?.let { return@synchronized it }
            index(uid).mapNotNull { track -> downloaded(uid, track.id)?.let { track.copy(addedAt = it.lastModified().takeIf { time -> time > 0 }) } }
                .also { cachedDownloaded = uid to it }
        }
    }

    suspend fun diskUsage(): List<Pair<Track, Long>> = withContext(Dispatchers.IO) {
        val uid = store.requireUser().uid
        val countedCovers = hashSetOf<String>()
        downloaded().mapNotNull { track ->
            downloaded(uid, track.id)?.let { file ->
                val coverSize = track.cover?.takeIf(countedCovers::add)?.let { artwork(uid, it).length() } ?: 0
                track to (file.length() + words(uid, track.id).baseFile.length() + coverSize)
            }
        }
    }

    private fun streamCacheFiles() = File(context.cacheDir, "audio").listFiles().orEmpty()
        .flatMap { dir -> dir.listFiles { file -> file.extension in EXTENSIONS }.orEmpty().toList() }

    suspend fun streamCacheSize() = withContext(Dispatchers.IO) { streamCacheFiles().sumOf(File::length) }

    suspend fun clearStreamCache() = withContext(Dispatchers.IO) {
        streamCache.clear()
        resolvedLocal.clear()
        store.externalAudio.clearCache()
        streamCacheFiles().forEach { it.delete() }
    }

    private fun downloadEntries(uid: String): List<JSONObject> = optional {
        JSONArray(store.preferences.getString("downloads:$uid", "[]")).objects()
    }.orEmpty()

    private fun index(uid: String) = downloadEntries(uid).mapNotNull { Track.parse(it) }

    fun updateUploadedMetadata(uid: String, id: String, title: String, artist: String) = synchronized(this) {
        val entries = downloadEntries(uid)
        val entry = entries.firstOrNull { it.text("id") == id } ?: return@synchronized
        val track = Track.parse(entry)?.withUploadedMetadata(title, artist) ?: return@synchronized
        entry.put("title", track.title).remove("version")
        entry.put("artists", track.stored().getJSONArray("artists"))
        store.preferences.edit().putString("downloads:$uid", JSONArray(entries).toString()).apply()
        cachedDownloaded = null
        _revision.value++
    }

    private fun downloadEdition(uid: String, id: String): AudioEdition? {
        val value = downloadEntries(uid).firstOrNull { it.text("id") == id }?.text("audioEdition")
        return AudioEdition.entries.firstOrNull { it.name == value }
    }

    private fun updateIndex(
        uid: String,
        track: Track,
        edition: AudioEdition?,
        sourceUrl: String? = null,
        audioRev: String? = null,
        audioDurationMs: Long? = null,
        externalSource: String? = null,
    ) = synchronized(this) {
        val entries = downloadEntries(uid)
        val tracks = if (edition == null) {
            entries.filterNot { it.text("id") == track.id }
        } else {
            val row = track.stored().put("audioEdition", edition.name)
            if (sourceUrl != null) row.put("audioSourceUrl", sourceUrl)
            if (!audioRev.isNullOrBlank()) row.put("audioRev", audioRev)
            val savedDuration = audioDurationMs?.takeIf { it > 0 } ?: track.duration
            if (savedDuration > 0) row.put("audioDurationMs", savedDuration)
            if (!externalSource.isNullOrBlank()) row.put("externalSource", externalSource)
            val existingIdx = entries.indexOfFirst { it.text("id") == track.id }
            if (existingIdx >= 0) {
                entries.toMutableList().apply { set(existingIdx, row) }
            } else {
                listOf(row) + entries
            }
        }
        val assets = if (edition == null) pendingAssets(uid) - track.id else pendingAssets(uid) + track.id
        store.preferences.edit().putString("downloads:$uid", JSONArray(tracks).toString())
            .putStringSet("downloadAssets:$uid", assets).apply()
        cachedDownloaded = null
    }

    private fun deleteAlternateStreamCache(uid: String, id: String) {
        existing(streamDirectory(uid), key(id, "alternate"))?.delete()
        existing(streamDirectory(uid), key(id, "alternate:${store.versions.audioCacheTag(id)}"))?.delete()
    }

    private fun isDownloadedAudioStale(uid: String, id: String, row: JSONObject, oldTrack: Track): Boolean {
        if (local(uid, id) != null || !store.allowsPluginAudio(uid, id) || selectedVersion(uid, id) != "auto") {
            return false
        }
        val currentUrl = store.versions.canonicalAudioUrl(id) ?: return false
        val currentRev = store.versions.canonicalAudioRev(id)
        val currentDur = store.versions.canonicalAudioDurationMs(id)
        val savedEdition = row.text("audioEdition")
        val savedUrl = row.text("audioSourceUrl")
        val savedRev = row.text("audioRev")
        val savedDur = row.optLong("audioDurationMs", 0L).takeIf { it > 0 } ?: oldTrack.duration
        return savedEdition != AudioEdition.ALTERNATE.name ||
            (savedUrl != null && savedUrl != currentUrl) ||
            (savedUrl == null && store.versions.isCatalogTrack(id) && !oldTrack.catalog) ||
            (currentRev != null && savedRev != currentRev) ||
            (savedDur > 0 && currentDur != null && currentDur > 0 && kotlin.math.abs(savedDur - currentDur) > 2_000L)
    }

    fun syncReplacements() {
        val uid = user ?: store.profile.value?.uid ?: return
        var metaChanged = false
        var queued = false
        synchronized(this) {
            val entries = downloadEntries(uid)
            if (entries.isEmpty()) return
            val updatedRows = ArrayList<JSONObject>(entries.size)
            for (row in entries) {
                val track = Track.parse(row)
                if (track == null) {
                    updatedRows.add(row)
                    continue
                }
                val preservedDuration = row.optLong("audioDurationMs", 0L).takeIf { it > 0 } ?: track.duration
                val refreshed = store.versions.refreshTrackMetadata(track)
                val nextRow = if (refreshed != track) {
                    metaChanged = true
                    refreshed.stored().apply {
                        row.text("audioEdition")?.let { put("audioEdition", it) }
                        row.text("audioSourceUrl")?.let { put("audioSourceUrl", it) }
                        row.text("audioRev")?.let { put("audioRev", it) }
                        if (preservedDuration > 0) put("audioDurationMs", preservedDuration)
                    }
                } else row
                val currentUrl = store.versions.canonicalAudioUrl(track.id)
                val allowed = currentUrl != null && store.allowsPluginAudio(uid, track.id) &&
                    selectedVersion(uid, track.id) == "auto" && local(uid, track.id) == null
                if (allowed && currentUrl != null) {
                    val savedEdition = row.text("audioEdition")
                    val savedUrl = row.text("audioSourceUrl")
                    val needsAudio = isDownloadedAudioStale(uid, track.id, row, track)
                    if (needsAudio) {
                        deleteAlternateStreamCache(uid, track.id)
                        if (!store.offline && forcedReplace.add(track.id)) {
                            pending.putIfAbsent(track.id, refreshed)
                            setStatus(refreshed, null)
                            queued = true
                        }
                    } else if (savedEdition == AudioEdition.ALTERNATE.name) {
                        if (savedUrl == null) {
                            nextRow.put("audioSourceUrl", currentUrl)
                            metaChanged = true
                        }
                        if (row.optLong("audioDurationMs", 0L) <= 0L && preservedDuration > 0L) {
                            nextRow.put("audioDurationMs", preservedDuration)
                            metaChanged = true
                        }
                    }
                }
                updatedRows.add(nextRow)
            }
            if (metaChanged) {
                store.preferences.edit().putString("downloads:$uid", JSONArray(updatedRows).toString()).apply()
                cachedDownloaded = null
            }
        }
        if (metaChanged) _revision.value++
        if (queued) {
            saveQueue()
            startQueue()
        }
    }

    fun enqueue(tracks: List<Track>, automatic: Boolean = false) {
        val uid = store.requireUser().uid
        if (store.offline) throw MusicError("Выключите офлайн-режим, чтобы скачать музыку")
        val exhaustedIds = if (automatic) exhaustedDownloadIds(uid) else emptySet()
        var queuedAny = false
        tracks.distinctBy { it.id }.filter { canDownload(it) }.forEach { track ->
            val current = _status.value[track.id]
            if (automatic && DownloadRetryPolicy.shouldSkipAutomaticEnqueue(track.id, current, exhaustedIds)) {
                return@forEach
            }
            if (!automatic) {
                markExhausted(uid, track.id, exhausted = false)
            }
            val attempts = if (automatic) (current?.attempts ?: 0) else 0
            if (pending.putIfAbsent(track.id, track) == null) {
                setStatus(track, null, attempts = attempts, exhausted = false)
                queuedAny = true
            }
        }
        if (!queuedAny) return
        saveQueue()
        startQueue()
    }

    fun dismissFailed(trackId: String) {
        pending.remove(trackId)
        _status.update { it - trackId }
        saveQueue()
    }

    fun clearFailed() {
        _status.update { current -> current.filterValues { it.error == null } }
        saveQueue()
    }

    fun switchUser(uid: String?) {
        if (user == uid) return
        stopQueue()
        pending.clear()
        streamCache.clear()
        probedDurations.clear()
        _status.value = emptyMap()
        user = uid
        coverIndexReady = false
        savedCoverNames.clear()
        coverIndexUid = uid
        val folder = uid?.let { File(accountFolder(it), "covers") }
        val audioDir = uid?.let(::accountFolder)
        coverFolder = folder
        fileIndexReady = false
        audioFileNames.clear()
        cachedDownloaded = null
        fileIndexUid = uid
        if (uid != null && folder != null && audioDir != null) {
            store.scope.launch(Dispatchers.IO) {
                val names = folder.list()
                if (coverIndexUid == uid) {
                    if (names != null) savedCoverNames.addAll(names.asList())
                    coverIndexReady = true
                }
                val audioNames = audioDir.list()
                if (fileIndexUid == uid) {
                    if (audioNames != null) audioFileNames.addAll(audioNames.asList())
                    fileIndexReady = true
                }
                downloaded()
                backfillLocalMetadata(uid)
            }
        }
        _paused.value = uid != null && store.preferences.getBoolean("downloadsPaused:$uid", false)
        if (uid != null) {
            val queue = optional { JSONArray(store.preferences.getString("downloadsQueue:$uid", "[]")).objects() }.orEmpty()
            queue.forEach { row ->
                val track = Track.parse(row.obj("track")) ?: return@forEach
                if (downloaded(uid, track.id) == null) {
                    val error = row.text("error")
                    val attempts = row.optInt("attempts", if (error != null) 1 else 0)
                    val exhausted = row.optBoolean("exhausted", false)
                    if (error == null) pending[track.id] = track
                    setStatus(track, null, error, attempts, exhausted)
                }
            }
            startQueue()
            store.scope.launch(Dispatchers.IO) { syncReplacements() }
        }
    }

    private fun backfillLocalMetadata(uid: String) {
        val entries = downloadEntries(uid)
        if (entries.isEmpty()) return
        var changed = false
        val updated = entries.map { row ->
            val track = Track.parse(row) ?: return@map row
            val file = downloaded(uid, track.id) ?: return@map row
            var modified = false
            if (track.duration <= 0L) {
                val probed = AudioFileProbe.durationMs(file)
                if (probed != null && probed > 0L) {
                    probedDurations[track.id] = probed
                    row.put("durationMs", probed)
                    if (row.optLong("audioDurationMs", 0L) <= 0L) row.put("audioDurationMs", probed)
                    modified = true
                }
            }
            val cover = track.cover
            val needsCover = cover.isNullOrBlank() ||
                (!cover.startsWith("tune-embedded:") && !cover.startsWith("tune-cover:") && !artwork(uid, cover).isFile)
            if (needsCover && savedEmbeddedCover(track.id) == null) {
                val extracted = extractAndSaveEmbeddedCover(uid, track.id, file, cover)
                if (extracted != null && cover.isNullOrBlank()) {
                    row.put("coverUri", embeddedCoverUri(track.id))
                    modified = true
                }
            }
            if (modified) changed = true
            row
        }
        if (changed && user == uid) {
            synchronized(this) {
                store.preferences.edit().putString("downloads:$uid", JSONArray(updated).toString()).apply()
                cachedDownloaded = null
            }
            _revision.value++
        }
    }

    fun setPaused(value: Boolean) {
        _paused.value = value
        user?.let { store.preferences.edit().putBoolean("downloadsPaused:$it", value).apply() }
        if (value) stopQueue() else startQueue()
    }

    fun updateNetworkPolicy(restart: Boolean = false) {
        if (store.offline || restart) stopQueue()
        if (!store.offline) {
            startQueue()
            resumeDownloadAssets()
            store.scope.launch(Dispatchers.IO) { syncReplacements() }
        }
    }

    fun resumeForegroundQueue() {
        store.scope.launch(Dispatchers.IO) {
            resumeDownloadAssets()
            syncReplacements()
        }
        if (pending.isEmpty() || _paused.value || store.offline) return
        if (job?.isActive == true) startDownloadService() else startQueue()
    }

    private fun startDownloadService() {
        optional { ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java)) }
    }

    private fun startQueue() {
        val uid = user ?: return
        if (job?.isActive == true || pending.isEmpty() || _paused.value || store.offline) return
        startDownloadService()
        val previous = job
        job = store.scope.launch {
            previous?.join()
            while (isActive && user == uid && pending.isNotEmpty()) {
                val track = pending.values.first()
                if (downloaded(uid, track.id) != null && track.id !in forcedReplace) {
                    pending.remove(track.id)
                    _status.value = _status.value - track.id
                    saveQueue()
                    _revision.value++
                    prepareDownloadAssets(uid, track)
                    continue
                }
                val connection = downloadConnection()
                _networkWait.value = connection.wait
                if (connection.wait != null) {
                    delay(2_000)
                    continue
                }
                val previousAttempts = _status.value[track.id]?.attempts ?: 0
                var updatedTrack = track
                try {
                    setStatus(track, 0, attempts = previousAttempts)
                    val quality = store.downloadQuality
                    val context = currentCoroutineContext()
                    withContext(Dispatchers.IO) {
                        val target = directory(uid)
                        val id = key(track.id)
                        val replacement = local(uid, track.id)
                        val pinned = if (replacement == null) pinnedExternal(uid, track.id) else null
                        val alternatives = if (replacement == null && pinned == null) alternateSources(uid, track.id) else emptyList()
                        val edition = when {
                            replacement != null -> AudioEdition.LOCAL
                            pinned != null -> AudioEdition.ORIGINAL
                            alternatives.isNotEmpty() -> AudioEdition.ALTERNATE
                            else -> AudioEdition.ORIGINAL
                        }
                        var externalSource: ExternalAudioSource? = null
                        if (replacement != null) {
                            install(target, id) { out -> replacement.inputStream().use { it.copyTo(out) } }
                        } else if (pinned != null) {
                            install(target, id) { out -> pinned.inputStream().use { it.copyTo(out) } }
                            externalSource = store.externalAudio.pinnedSource(track.id)
                                ?: store.externalAudio.savedSource(track.id)
                                ?: ExternalAudioSource.LMUSIC
                        } else if (alternatives.isNotEmpty()) {
                            fetch(Stream(alternatives), target, id, connection.wifi) { percent ->
                                context.ensureActive()
                                setStatus(track, percent, attempts = previousAttempts)
                            }
                        } else if (track.unavailable && !store.versions.isSyntheticTrackId(track.id)) {
                            if (!store.externalFallbackEnabled) throw MusicError("Трек недоступен", 404)
                            externalSource = downloadExternalToFile(uid, track, target, id, connection.wifi) { percent ->
                                context.ensureActive()
                                setStatus(track, percent, attempts = previousAttempts)
                            }
                        } else {
                            try {
                                val stream = originalSource(uid, track.id, quality)
                                fetch(stream, target, id, connection.wifi) { percent ->
                                    context.ensureActive()
                                    setStatus(track, percent, attempts = previousAttempts)
                                }
                            } catch (error: MusicError) {
                                if (error.status != 401 && store.externalFallbackEnabled && !store.offline &&
                                    !store.versions.isSyntheticTrackId(track.id) && track.title.isNotBlank()
                                ) {
                                    externalSource = downloadExternalToFile(uid, track, target, id, connection.wifi) { percent ->
                                        context.ensureActive()
                                        setStatus(track, percent, attempts = previousAttempts)
                                    }
                                } else {
                                    throw error
                                }
                            }
                        }
                        deleteAlternateStreamCache(uid, track.id)
                        existing(streamDirectory(uid), key(track.id, "external"))?.delete()
                        existing(streamDirectory(uid), key(track.id, quality))?.delete()
                        updatedTrack = store.versions.refreshTrackMetadata(track)
                        val savedAudioFile = downloaded(uid, track.id)
                        if (savedAudioFile != null) {
                            if (updatedTrack.duration <= 0L || externalSource != null) {
                                val probed = AudioFileProbe.durationMs(savedAudioFile)
                                if (probed != null && probed > 0L) {
                                    probedDurations[track.id] = probed
                                    if (updatedTrack.duration <= 0L) {
                                        updatedTrack = updatedTrack.copy(duration = probed)
                                    }
                                }
                            }
                            val extracted = extractAndSaveEmbeddedCover(uid, track.id, savedAudioFile, updatedTrack.cover)
                            if (updatedTrack.cover.isNullOrBlank() && extracted != null) {
                                updatedTrack = updatedTrack.copy(cover = embeddedCoverUri(track.id))
                            }
                        }
                        val canonUrl = if (edition == AudioEdition.ALTERNATE) store.versions.canonicalAudioUrl(track.id) else null
                        val canonRev = if (edition == AudioEdition.ALTERNATE) store.versions.canonicalAudioRev(track.id) else null
                        val canonDur = if (edition == AudioEdition.ALTERNATE) {
                            store.versions.canonicalAudioDurationMs(track.id) ?: updatedTrack.duration
                        } else {
                            updatedTrack.duration
                        }
                        // Keep a complete file and its index entry even if cancellation races with the final move.
                        updateIndex(uid, updatedTrack, edition, canonUrl, canonRev, canonDur, externalSource?.name)
                    }
                    forcedReplace.remove(track.id)
                    markExhausted(uid, track.id, exhausted = false)
                    _status.value = _status.value - track.id
                    _revision.value++
                    prepareDownloadAssets(uid, updatedTrack)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    val wait = if (error is IOException) downloadConnection().wait else null
                    if (wait != null) {
                        _networkWait.value = wait
                        setStatus(track, null, attempts = previousAttempts)
                        continue
                    }
                    forcedReplace.remove(track.id)
                    val message = error.message ?: "Не удалось скачать трек"
                    val (attempts, exhausted) = DownloadRetryPolicy.nextFailureState(previousAttempts, error, message)
                    if (exhausted) markExhausted(uid, track.id, exhausted = true)
                    setStatus(track, null, message, attempts, exhausted)
                }
                pending.remove(track.id)
                saveQueue()
            }
        }
    }

    private fun stopQueue() {
        job?.cancel()
        _networkWait.value = null
        _status.update { old -> old.mapValues { (_, state) -> if (state.percent == null) state else state.copy(percent = null) } }
    }

    fun cancelDownloads() {
        stopQueue()
        pending.clear()
        _status.value = emptyMap()
        _paused.value = false
        user?.let { store.preferences.edit().remove("downloadsPaused:$it").apply() }
        saveQueue()
    }

    fun pauseForSystemTimeout() {
        stopQueue()
        _paused.value = true
        user?.let { store.preferences.edit().putBoolean("downloadsPaused:$it", true).apply() }
    }

    private fun saveQueue() {
        val uid = user ?: return
        val failed = _status.value.values.filter { it.error != null }
        val queue = pending.values.map { track ->
            val current = _status.value[track.id]
            DownloadStatus(track, attempts = current?.attempts ?: 0, exhausted = current?.exhausted ?: false)
        } + failed
        store.preferences.edit().putString("downloadsQueue:$uid", JSONArray(queue.map { entry ->
            JSONObject().put("track", entry.track.stored())
                .put("error", entry.error)
                .put("attempts", entry.attempts)
                .put("exhausted", entry.exhausted)
        }).toString()).apply()
    }

    private fun setStatus(
        track: Track,
        percent: Int?,
        error: String? = null,
        attempts: Int = 0,
        exhausted: Boolean = false,
    ) {
        val value = DownloadStatus(track, percent, error, attempts, exhausted)
        _status.update { it + (track.id to value) }
    }

    private data class DownloadConnection(val wifi: Network? = null, val wait: DownloadWait? = null)

    private fun downloadConnection(): DownloadConnection {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val active = manager.activeNetwork
        val capabilities = manager.getNetworkCapabilities(active)
        val hasInternet = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        if (store.wifiOnly) {
            val wifi = hasInternet && capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            return if (wifi) DownloadConnection(wifi = active) else DownloadConnection(wait = DownloadWait.WIFI)
        }
        return DownloadConnection(wait = if (hasInternet) null else DownloadWait.INTERNET)
    }

    fun reconcileCatalogLifecycle(activeTrackIds: Set<String>, trackRedirects: Map<String, String>): List<String> {
        val uid = user ?: store.profile.value?.uid ?: return emptyList()
        val toDownload = mutableListOf<String>()
        var changed = false
        synchronized(this) {
            val entries = downloadEntries(uid)
            if (entries.isEmpty()) return emptyList()
            val allIds = entries.mapNotNull { it.text("id") }.toSet()
            for (row in entries) {
                val track = Track.parse(row) ?: continue
                val id = track.id
                if (local(uid, id) != null) continue
                val newId = trackRedirects[id]
                val orphanedSynthetic = newId == null && store.versions.isSyntheticTrackId(id) && id !in activeTrackIds
                if (newId == null && !orphanedSynthetic) continue
                val removedFile = downloaded(uid, id)
                if (removedFile != null && removedFile.delete()) {
                    audioFileNames.remove(removedFile.name)
                }
                deleteAlternateStreamCache(uid, id)
                words(uid, id).delete()
                updateIndex(uid, track, edition = null)
                pending.remove(id)
                forcedReplace.remove(id)
                _status.update { it - id }
                changed = true
                if (newId != null && newId !in allIds && newId !in toDownload) {
                    toDownload.add(newId)
                }
            }
        }
        if (changed) _revision.value++
        return toDownload
    }

    suspend fun remove(track: Track) {
        val uid = store.requireUser().uid
        withContext(Dispatchers.IO) {
            synchronized(this@MusicFiles) {
                val cover = index(uid).firstOrNull { it.id == track.id }?.cover ?: track.cover
                downloaded(uid, track.id)?.let {
                    if (!it.delete()) throw MusicError("Не удалось удалить загрузку")
                    audioFileNames.remove(it.name)
                }
                updateIndex(uid, track, edition = null)
                cachedDownloaded = null
                words(uid, track.id).delete()
                if (cover != null && !cover.startsWith("tune-embedded:") && index(uid).none { it.cover == cover }) {
                    val artFile = artwork(uid, cover)
                    artFile.delete()
                    if (coverIndexUid == uid && !artFile.isFile) savedCoverNames.remove(artFile.name)
                }
                if (local(uid, track.id) == null && pinnedExternal(uid, track.id) == null) {
                    val embFile = embeddedCoverFile(uid, track.id)
                    embFile.delete()
                    if (coverIndexUid == uid && !embFile.isFile) savedCoverNames.remove(embFile.name)
                }
            }
        }
        resolvedLocal.remove("$uid:${track.id}")
        _revision.value++
    }

    suspend fun replace(track: Track, uri: Uri) {
        val uid = store.requireUser().uid
        withContext(Dispatchers.IO) {
            val saved = install(directory(uid), key(track.id, "local")) { out ->
                val input = context.contentResolver.openInputStream(uri) ?: throw MusicError("Не удалось открыть аудиофайл")
                input.use { it.copyTo(out) }
            }
            AudioFileProbe.durationMs(saved)?.let { probedDurations[track.id] = it }
            extractAndSaveEmbeddedCover(uid, track.id, saved, track.cover)
        }
        resolvedLocal.remove("$uid:${track.id}")
        _revision.value++
    }

    suspend fun removeReplacement(track: Track) {
        val uid = store.requireUser().uid
        withContext(Dispatchers.IO) {
            local(uid, track.id)?.let {
                if (!it.delete()) throw MusicError("Не удалось удалить подмену")
                audioFileNames.remove(it.name)
            }
        }
        resolvedLocal.remove("$uid:${track.id}")
        _revision.value++
    }

    suspend fun export(track: Track, target: Uri) {
        val uid = store.requireUser().uid
        withContext(Dispatchers.IO) {
            val file = local(uid, track.id) ?: pinnedExternal(uid, track.id) ?: downloaded(uid, track.id)
                ?: throw MusicError("Сначала скачайте трек")
            val out = context.contentResolver.openOutputStream(target, "wt") ?: throw MusicError("Не удалось открыть файл")
            out.use { output -> file.inputStream().use { it.copyTo(output) } }
        }
    }

    fun extension(track: Track): String? {
        val uid = store.profile.value?.uid ?: return null
        return (local(uid, track.id) ?: pinnedExternal(uid, track.id) ?: downloaded(uid, track.id))?.extension
    }

    fun isPlayingLocal(uid: String, trackId: String): Boolean = resolvedLocal["$uid:$trackId"] == true

    fun remember(tracks: Iterable<Track>) {
        synchronized(knownTracks) {
            tracks.forEach { knownTracks[it.id] = it }
        }
    }

    fun savePinnedExternal(uid: String, track: Track, hit: ExternalAudioHit): File {
        val target = directory(uid)
        val id = key(track.id, "extpin")
        val saved = if (hit.isHls) {
            install(target, id) { output ->
                store.externalAudio.downloadHlsAudio(hit.url, hit.headers, output)
            }
        } else {
            install(target, id) { output ->
                store.externalAudio.downloadDirectAudio(hit.url, hit.headers, output, MAX_FILE_SIZE)
            }
        }
        clearExternalCache(uid, track.id)
        AudioFileProbe.durationMs(saved)?.let { probedDurations[track.id] = it }
        extractAndSaveEmbeddedCover(uid, track.id, saved, track.cover)
        resolvedLocal.remove("$uid:${track.id}")
        _revision.value++
        return saved
    }

    fun clearPinnedExternal(uid: String, trackId: String) {
        pinnedExternal(uid, trackId)?.let { file ->
            if (file.delete() && fileIndexUid == uid && fileIndexReady) {
                audioFileNames.remove(file.name)
            }
        }
        clearExternalCache(uid, trackId)
        store.externalAudio.clearPinnedHit(trackId)
        resolvedLocal.remove("$uid:$trackId")
        _revision.value++
    }

    fun clearExternalCache(uid: String, trackId: String) {
        val dir = streamDirectory(uid)
        val cacheId = key(trackId, "external")
        EXTENSIONS.forEach { ext -> File(dir, "$cacheId.$ext").delete() }
    }

    fun resolve(uid: String, track: String, forceFile: Boolean): Uri = resolveAudio(uid, track, forceFile).uri

    // Called by ExoPlayer on its loader thread, including when it preloads a new item.
    fun resolveAudio(uid: String, track: String, forceFile: Boolean): ResolvedAudio {
        fun mark(result: ResolvedAudio, external: Boolean = false, localFile: File? = null): ResolvedAudio {
            resolvedLocal["$uid:$track"] = result.local
            if (!external) store.externalAudio.clearActive(track)
            if (localFile != null) {
                probeDurationIfNeeded(uid, track, localFile)
                if (savedEmbeddedCover(track) == null) {
                    val knownCover = knownTracks[track]?.cover
                    if (knownCover.isNullOrBlank()) {
                        extractAndSaveEmbeddedCover(uid, track, localFile)
                    }
                }
            }
            return result
        }
        if (store.profile.value?.uid != uid) throw MusicError("Войдите через Яндекс", 401)
        val savedPreference = selectedVersion(uid, track)
        val preference = if (savedPreference == "alternate" && !store.allowsPluginAudio(uid, track)) "auto" else savedPreference
        val offline = store.offline
        if (preference == "auto" || preference == "local") local(uid, track)?.let { return mark(ResolvedAudio(Uri.fromFile(it)), localFile = it) }
        if (preference == "auto") {
            pinnedExternal(uid, track)?.let { file ->
                (store.externalAudio.pinnedSource(track) ?: store.externalAudio.savedSource(track))?.let { src ->
                    store.externalAudio.setActive(track, src)
                }
                return mark(ResolvedAudio(Uri.fromFile(file)), external = true, localFile = file)
            }
            if (store.externalAudio.hasPinnedHit(track) && !offline && !store.versions.isSyntheticTrackId(track)) {
                val pinnedMeta = knownTracks[track] ?: Track(id = track, title = "", artists = emptyList(), duration = 0L)
                val resolved = resolveExternal(uid, pinnedMeta, streamDirectory(uid), forceFile)
                return mark(resolved, external = true, localFile = resolved.uri.path?.let(::File))
            }
        }
        val alternatives = if (preference == "original") emptyList() else alternateSources(uid, track)
        val edition = if (preference == "alternate" || alternatives.isNotEmpty()) AudioEdition.ALTERNATE else AudioEdition.ORIGINAL
        val savedRow = downloaded(uid, track)?.let { file ->
            val matching = matchingDownload(edition, downloadEdition(uid, track),
                automatic = preference != "original" && preference != "alternate", offline = offline)
            if (!matching) return@let null
            val row = downloadEntries(uid).firstOrNull { it.text("id") == track }
            if (!offline && edition == AudioEdition.ALTERNATE) {
                if (track in forcedReplace) return@let null
                val oldTrack = row?.let { Track.parse(it) }
                if (row != null && oldTrack != null && isDownloadedAudioStale(uid, track, row, oldTrack)) {
                    return@let null
                }
            }
            file to row
        }
        savedRow?.let { (file, row) ->
            val extSrc = row?.text("externalSource")?.let { name ->
                ExternalAudioSource.entries.firstOrNull { it.name == name }
            }
            if (extSrc != null) {
                store.externalAudio.setActive(track, extSrc)
                return mark(ResolvedAudio(Uri.fromFile(file)), external = true, localFile = file)
            }
            return mark(ResolvedAudio(Uri.fromFile(file)), localFile = file)
        }
        val quality = store.streamQuality
        val directory = streamDirectory(uid)
        val id = key(track, if (edition == AudioEdition.ALTERNATE) "alternate:${store.versions.audioCacheTag(track)}" else quality)
        existing(directory, id)?.let {
            it.setLastModified(System.currentTimeMillis())
            return mark(ResolvedAudio(Uri.fromFile(it)), localFile = it)
        }
        if (edition == AudioEdition.ORIGINAL && store.externalFallbackEnabled) {
            existing(directory, key(track, "external"))?.let {
                it.setLastModified(System.currentTimeMillis())
                store.externalAudio.restoreSource(track)
                return mark(ResolvedAudio(Uri.fromFile(it)), external = true, localFile = it)
            }
        }
        if (store.offline) throw MusicError("Включён офлайн-режим")
        if (edition == AudioEdition.ALTERNATE && alternatives.isEmpty()) throw MusicError("Версия недоступна")
        val meta = knownTracks[track]
        if (edition == AudioEdition.ORIGINAL && meta?.unavailable == true && !store.versions.isSyntheticTrackId(track)) {
            if (!store.externalFallbackEnabled) throw MusicError("Трек недоступен", 404)
            val resolved = resolveExternal(uid, meta, directory, forceFile)
            return mark(resolved, external = true, localFile = resolved.uri.path?.let(::File))
        }
        val info = if (edition == AudioEdition.ALTERNATE) {
            Stream(alternatives)
        } else {
            try {
                originalSource(uid, track, quality)
            } catch (error: IOException) {
                if ((error as? MusicError)?.status != 401 && meta != null && store.externalFallbackEnabled &&
                    !store.offline && !store.versions.isSyntheticTrackId(track)
                ) {
                    val resolved = resolveExternal(uid, meta, directory, forceFile)
                    return mark(resolved, external = true, localFile = resolved.uri.path?.let(::File))
                }
                throw error
            }
        }
        if (!forceFile && info.key == null && (edition == AudioEdition.ORIGINAL || info.urls.size == 1)) {
            val address = info.urls.firstOrNull { it.startsWith("https://") } ?: throw MusicError("Неверная ссылка на трек")
            return mark(ResolvedAudio(Uri.parse(address)))
        }
        val file = fetch(info, directory, id)
        trim(directory, file)
        return mark(ResolvedAudio(Uri.fromFile(file)), localFile = file)
    }

    private fun downloadExternalToFile(
        uid: String,
        track: Track,
        target: File,
        id: String,
        wifi: Network?,
        progress: (Int) -> Unit,
    ): ExternalAudioSource {
        val cached = existing(streamDirectory(uid), key(track.id, "external"))
        if (cached != null) {
            install(target, id) { out -> cached.inputStream().use { it.copyTo(out) } }
            progress(100)
            return store.externalAudio.savedSource(track.id) ?: ExternalAudioSource.LMUSIC
        }
        val (hit, _) = store.externalAudio.resolveAndDownload(track) { candidateHit ->
            if (candidateHit.isHls) {
                install(target, id) { out ->
                    store.externalAudio.downloadHlsAudio(candidateHit.url, candidateHit.headers, out)
                }
                progress(100)
            } else {
                install(target, id) { out ->
                    store.externalAudio.downloadDirectAudio(candidateHit.url, candidateHit.headers, out, MAX_FILE_SIZE, wifi, progress)
                }
            }
        }
        return hit.source
    }

    private fun resolveExternal(uid: String, track: Track, directory: File, forceFile: Boolean): ResolvedAudio {
        val cacheId = key(track.id, "external")
        existing(directory, cacheId)?.let {
            it.setLastModified(System.currentTimeMillis())
            store.externalAudio.restoreSource(track.id)
            return ResolvedAudio(Uri.fromFile(it))
        }
        val (_, file) = store.externalAudio.resolveAndDownload(track) { candidateHit ->
            if (candidateHit.isHls) {
                install(directory, cacheId) { output ->
                    store.externalAudio.downloadHlsAudio(candidateHit.url, candidateHit.headers, output)
                }
            } else {
                install(directory, cacheId) { output ->
                    store.externalAudio.downloadDirectAudio(candidateHit.url, candidateHit.headers, output, MAX_FILE_SIZE)
                }
            }
        }
        trim(directory, file)
        extractAndSaveEmbeddedCover(uid, track.id, file, track.cover)
        return ResolvedAudio(Uri.fromFile(file))
    }

    private fun alternateSources(uid: String, id: String): List<String> {
        if (!store.allowsPluginAudio(uid, id)) return emptyList()
        store.versions.ensureLoaded(network = !store.offline)
        return store.versions.audio(id)
    }

    private fun originalSource(uid: String, id: String, quality: String): Stream {
        if (store.profile.value?.uid != uid) throw MusicError("Войдите через Яндекс", 401)
        if (store.versions.isSyntheticTrackId(id)) throw MusicError("Трек из каталога Tune недоступен")
        val cacheKey = "$uid:$id:$quality"
        val now = SystemClock.elapsedRealtime()
        streamCache[cacheKey]?.takeIf { now - it.first < 90_000L }?.second?.let { return it }
        val api = store.api()
        val resolved = try {
            api.file(id, quality, "raw")
        } catch (error: MusicError) {
            if (error.status == 0 || error.status in setOf(401, 429)) throw error
            api.file(id, quality, "encraw")
        }
        streamCache[cacheKey] = SystemClock.elapsedRealtime() to resolved
        return resolved
    }

    private fun fetch(
        source: Stream,
        directory: File,
        id: String,
        wifi: Network? = null,
        headers: Map<String, String> = emptyMap(),
        progress: (Int) -> Unit = {},
    ): File {
        var last: IOException? = null
        for (address in source.urls) {
            try {
                val connection = secureConnection(address, wifi)
                try {
                    connection.readTimeout = 40_000
                    headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
                    if (connection.responseCode !in 200..299) throw MusicError("Сервер не отдал аудиофайл")
                    val total = connection.contentLengthLong
                    if (total > MAX_FILE_SIZE) throw MusicError("Аудиофайл слишком большой")
                    val input = connection.inputStream
                    val audio = try { source.key?.let { CipherInputStream(input, decrypt(it)) } ?: input }
                    catch (error: Exception) { input.close(); throw error }
                    return audio.use {
                        install(directory, id) { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read = 0L
                            while (true) {
                                val count = it.read(buffer)
                                if (count == -1) break
                                read += count
                                if (read > MAX_FILE_SIZE) throw MusicError("Аудиофайл слишком большой")
                                output.write(buffer, 0, count)
                                progress(if (total > 0) (100 * read / total).toInt().coerceIn(0, 99) else 0)
                            }
                            if (total > 0 && total != read) throw MusicError("Скачивание прервалось")
                        }
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (error: IOException) {
                last = error
            }
        }
        throw last ?: MusicError("Не удалось получить файл трека")
    }

    private fun install(directory: File, id: String, write: (java.io.OutputStream) -> Unit): File {
        val temp = File(directory, ".${UUID.randomUUID()}.part")
        try {
            temp.outputStream().buffered().use(write)
            val ext = temp.inputStream().use { audioExtension(it.readNBytesCompat(12)) }
                ?: throw MusicError("Формат аудиофайла не поддерживается")
            val target = File(directory, "$id.$ext")
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            val trackAudioDir = fileIndexUid?.let(::accountFolder)?.let { directory == it && fileIndexReady } == true
            if (trackAudioDir) audioFileNames.add(target.name)
            EXTENSIONS.filterNot { it == ext }.forEach { otherExt ->
                val stale = File(directory, "$id.$otherExt")
                stale.delete()
                if (trackAudioDir) audioFileNames.remove(stale.name)
            }
            if (trackAudioDir) cachedDownloaded = null
            return target
        } finally {
            temp.delete()
        }
    }

    private fun trim(directory: File, current: File) {
        val files = directory.listFiles { file -> file.extension in EXTENSIONS }.orEmpty()
        var total = files.sumOf(File::length)
        for (file in files.sortedBy(File::lastModified)) {
            if (total <= 400L * 1024 * 1024) break
            if (file == current) continue
            val bytes = file.length()
            if (file.delete()) total -= bytes
        }
    }

    private companion object {
        val EXTENSIONS = listOf("mp3", "m4a", "flac", "aac", "ogg", "wav", "webm")
        const val MAX_FILE_SIZE = 300L * 1024 * 1024
    }
}

private fun java.io.InputStream.readNBytesCompat(size: Int): ByteArray {
    val bytes = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val read = read(bytes, offset, size - offset)
        if (read < 0) break
        offset += read
    }
    return bytes.copyOf(offset)
}

internal fun audioExtension(head: ByteArray): String? {
    fun tag(position: Int, text: String) = head.size >= position + text.length &&
        text.indices.all { head[position + it].toInt() == text[it].code }
    if (head.size < 4) return null
    val b0 = head[0].toInt() and 0xff
    val b1 = head[1].toInt() and 0xff
    return when {
        tag(0, "fLaC") -> "flac"
        tag(4, "ftyp") -> "m4a"
        tag(0, "ID3") -> "mp3"
        tag(0, "OggS") -> "ogg"
        tag(0, "RIFF") && tag(8, "WAVE") -> "wav"
        b0 == 0x1a && b1 == 0x45 && (head[2].toInt() and 0xff) == 0xdf && (head[3].toInt() and 0xff) == 0xa3 -> "webm"
        b0 == 0xff && b1 and 0xf6 == 0xf0 -> "aac"
        b0 == 0xff && b1 and 0xe0 == 0xe0 -> "mp3"
        else -> null
    }
}

internal fun decrypt(key: String): Cipher {
    if (key.length !in setOf(32, 48, 64) || !key.all { it.digitToIntOrNull(16) != null }) {
        throw MusicError("Яндекс прислал неподдерживаемый ключ аудиофайла")
    }
    val bytes = key.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    return Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(bytes, "AES"), IvParameterSpec(ByteArray(16)))
    }
}
