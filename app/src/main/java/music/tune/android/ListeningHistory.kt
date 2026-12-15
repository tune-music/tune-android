package music.tune.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class LocalHistoryEntry(
    val track: Track,
    val source: String?,
    val timestampSec: Long,
)

internal data class ListeningSummary(
    val duration: Long,
    val count: Int,
    val songs: List<Pair<Track, Int>>,
    val artists: List<Pair<Card, Int>>,
)

private data class ArtistBucket(
    var card: Card,
    var plays: Int = 0,
    var soloCover: String? = null,
    var anyCover: String? = null,
)

internal fun summarizeListening(records: Sequence<Pair<Track?, Long>>): ListeningSummary {
    var duration = 0L
    var count = 0
    val songs = linkedMapOf<String, Pair<Track, Int>>()
    for ((track, played) in records) {
        duration += played
        count++
        if (track == null) continue
        val previous = songs[track.id]
        songs[track.id] = (previous?.first ?: track) to ((previous?.second ?: 0) + 1)
    }
    val ordered = songs.values.sortedByDescending { it.second }
    val artists = linkedMapOf<String, ArtistBucket>()
    for ((track, plays) in ordered) {
        val unique = track.artists.distinctBy { it.id.ifBlank { it.title } }
        val solo = unique.size == 1
        for (artist in unique) {
            val key = artist.id.ifBlank { artist.title }
            val bucket = artists.getOrPut(key) { ArtistBucket(artist) }
            bucket.plays += plays
            if (bucket.card.cover == null && artist.cover != null) bucket.card = bucket.card.copy(cover = artist.cover)
            if (solo && bucket.soloCover == null && track.cover != null) bucket.soloCover = track.cover
            if (bucket.anyCover == null && track.cover != null) bucket.anyCover = track.cover
        }
    }
    val topArtists = artists.values.sortedByDescending { it.plays }.take(12).map { bucket ->
        bucket.card.copy(cover = bucket.card.cover ?: bucket.soloCover ?: bucket.anyCover) to bucket.plays
    }
    return ListeningSummary(duration, count, ordered.take(20), topArtists)
}

internal class ListeningHistory(context: Context) : SQLiteOpenHelper(context, "listening.db", null, 1) {
    private val playFile = File(context.filesDir, "play-times.json")
    private val historyFile = File(context.filesDir, "recent-history.json")
    private val playLock = Any()
    private val historyLock = Any()
    private var playLoaded = false
    private var historyLoaded = false
    private val playTimes = mutableMapOf<String, MutableMap<String, Long>>()
    private val recentHistories = mutableMapOf<String, MutableList<LocalHistoryEntry>>()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE listens (id INTEGER PRIMARY KEY, account TEXT NOT NULL, track_id TEXT NOT NULL, track TEXT NOT NULL, played INTEGER NOT NULL, timestamp INTEGER NOT NULL, wave INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX listens_by_account ON listens (account, timestamp)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    suspend fun add(uid: String, track: Track, duration: Long, wave: Boolean) = withContext(Dispatchers.IO) {
        if (duration < 5_000) return@withContext
        val db = writableDatabase
        db.beginTransaction()
        try {
            val account = digest(uid)
            db.insertOrThrow("listens", null, ContentValues().apply {
                put("account", account)
                put("track_id", track.id)
                put("track", track.stored().toString())
                put("played", duration)
                put("timestamp", System.currentTimeMillis())
                put("wave", if (wave) 1 else 0)
            })
            db.execSQL("DELETE FROM listens WHERE account = ? AND id < (SELECT id FROM listens WHERE account = ? ORDER BY id DESC LIMIT 1 OFFSET 19999)",
                arrayOf(account, account))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun clear(uid: String) = withContext(Dispatchers.IO) {
        val account = digest(uid)
        writableDatabase.delete("listens", "account = ?", arrayOf(account))
        synchronized(historyLock) {
            ensureRecentHistoryLoadedLocked()
            recentHistories.remove(account)
        }
        flushRecentHistory()
    }

    private fun ensureRecentHistoryLoadedLocked() {
        if (historyLoaded) return
        historyLoaded = true
        if (!historyFile.isFile) return
        optional {
            val root = JSONObject(historyFile.readText(Charsets.UTF_8))
            root.keys().forEach { account ->
                val arr = root.optJSONArray(account) ?: return@forEach
                val list = mutableListOf<LocalHistoryEntry>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val track = obj.optJSONObject("track")?.let { Track.parse(it) } ?: continue
                    val ts = obj.optLong("ts", -1L)
                    if (ts <= 0L) continue
                    val source = obj.text("source")
                    list += LocalHistoryEntry(track, source, ts)
                }
                if (list.isNotEmpty()) recentHistories[account] = list
            }
        }
    }

    fun recordHistory(
        uid: String,
        track: Track,
        source: String?,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        if (track.id.isBlank()) return false
        val account = digest(uid)
        synchronized(historyLock) {
            ensureRecentHistoryLoadedLocked()
            val list = recentHistories.getOrPut(account, ::mutableListOf)
            val existingIdx = list.indexOfFirst { it.track.id == track.id }
            val existing = if (existingIdx >= 0) list[existingIdx] else null
            if (existingIdx == 0 && existing != null && existing.timestampSec >= nowSec &&
                (source == null || existing.source == source)
            ) {
                return false
            }
            if (existingIdx >= 0) list.removeAt(existingIdx)
            val ts = maxOf(nowSec, existing?.timestampSec ?: 0L)
            val cleanTrack = track.copy(historyDate = null, historySource = null)
            list.add(0, LocalHistoryEntry(cleanTrack, source ?: existing?.source, ts))
            list.sortByDescending { it.timestampSec }
            while (list.size > MAX_RECENT_HISTORY) list.removeAt(list.lastIndex)
            return true
        }
    }

    fun flushRecentHistory() {
        val snapshot = synchronized(historyLock) {
            ensureRecentHistoryLoadedLocked()
            JSONObject().apply {
                recentHistories.forEach { (account, list) ->
                    val arr = JSONArray()
                    list.forEach { entry ->
                        arr.put(JSONObject().apply {
                            put("track", entry.track.stored())
                            put("ts", entry.timestampSec)
                            if (!entry.source.isNullOrBlank()) put("source", entry.source)
                        })
                    }
                    put(account, arr)
                }
            }.toString()
        }
        optional { writeFileAtomically(historyFile, snapshot) }
    }

    fun recentHistory(uid: String, limit: Int = MAX_RECENT_HISTORY): List<LocalHistoryEntry> {
        if (limit <= 0) return emptyList()
        val account = digest(uid)
        synchronized(historyLock) {
            ensureRecentHistoryLoadedLocked()
            return recentHistories[account].orEmpty().take(limit)
        }
    }

    private fun ensurePlayTimesLoadedLocked() {
        if (playLoaded) return
        playLoaded = true
        if (!playFile.isFile) return
        optional {
            val root = JSONObject(playFile.readText(Charsets.UTF_8))
            root.keys().forEach { account ->
                val obj = root.optJSONObject(account) ?: return@forEach
                val map = mutableMapOf<String, Long>()
                obj.keys().forEach { id ->
                    val ts = obj.optLong(id, -1L)
                    if (ts > 0L) map[id] = ts
                }
                if (map.isNotEmpty()) playTimes[account] = map
            }
        }
    }

    fun recordStart(uid: String, trackId: String, nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (trackId.isBlank()) return false
        val account = digest(uid)
        synchronized(playLock) {
            ensurePlayTimesLoadedLocked()
            val map = playTimes.getOrPut(account, ::mutableMapOf)
            val prev = map[trackId]
            if (prev != null && prev >= nowSec) return false
            map[trackId] = nowSec
            if (map.size > 500) {
                val trimmed = map.entries.sortedByDescending { it.value }.take(500)
                map.clear()
                trimmed.forEach { (k, v) -> map[k] = v }
            }
            return true
        }
    }

    fun flushPlayTimes() {
        val snapshot = synchronized(playLock) {
            ensurePlayTimesLoadedLocked()
            JSONObject().apply {
                playTimes.forEach { (account, map) ->
                    put(account, JSONObject().apply { map.forEach { (id, ts) -> put(id, ts) } })
                }
            }.toString()
        }
        optional { writeFileAtomically(playFile, snapshot) }
    }

    fun recentTrackTimestamps(uid: String, limit: Int = 500): Map<String, Long> {
        val account = digest(uid)
        val out = LinkedHashMap<String, Long>()
        synchronized(playLock) {
            ensurePlayTimesLoadedLocked()
            playTimes[account]?.forEach { (id, ts) -> out[id] = ts }
        }
        optional {
            readableDatabase.rawQuery(
                "SELECT track_id, MAX(timestamp) FROM listens WHERE account = ? GROUP BY track_id ORDER BY MAX(timestamp) DESC LIMIT ?",
                arrayOf(account, limit.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    val ts = cursor.getLong(1) / 1000L
                    if (ts > 0L) {
                        val prev = out[id]
                        if (prev == null || ts > prev) out[id] = ts
                    }
                }
            }
        }
        return out
    }

    suspend fun recentTrackIds(uid: String, limit: Int = 500): Set<String> = withContext(Dispatchers.IO) {
        val out = LinkedHashSet<String>()
        readableDatabase.rawQuery("SELECT track_id FROM listens WHERE account = ? ORDER BY timestamp DESC LIMIT ?",
            arrayOf(digest(uid), limit.toString())).use { cursor ->
            while (cursor.moveToNext()) out.add(cursor.getString(0))
        }
        out
    }

    suspend fun recentWave(uid: String, artist: Card, fromCatalog: Set<String>): List<Track> = withContext(Dispatchers.IO) {
        val out = linkedMapOf<String, Track>()
        readableDatabase.rawQuery("SELECT track FROM listens WHERE account = ? AND wave = 1 ORDER BY timestamp DESC",
            arrayOf(digest(uid))).use { cursor ->
            while (out.size < 100 && cursor.moveToNext()) {
                val track = optional { Track.parse(JSONObject(cursor.getString(0))) } ?: continue
                if (track.id in fromCatalog || track.artists.any { it.id == artist.id }) out.putIfAbsent(track.id, track)
            }
        }
        out.values.toList()
    }

    suspend fun summary(uid: String, days: Int?): ListeningSummary = withContext(Dispatchers.IO) {
        val since = days?.let { System.currentTimeMillis() - it * 86_400_000L } ?: 0L
        readableDatabase.rawQuery("SELECT track, played FROM listens WHERE account = ? AND timestamp >= ? ORDER BY timestamp DESC",
            arrayOf(digest(uid), since.toString())).use { cursor ->
            summarizeListening(sequence {
                while (cursor.moveToNext()) {
                    val track = optional { Track.parse(JSONObject(cursor.getString(0))) }
                    yield(track to cursor.getLong(1))
                }
            })
        }
    }

    companion object {
        private const val MAX_RECENT_HISTORY = 200
    }
}
