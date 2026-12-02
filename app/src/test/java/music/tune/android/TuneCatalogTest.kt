package music.tune.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class TuneCatalogTest {
    @Test
    fun independentTogglesAndCatalogMergeRespectPriorities() {
        val fckJson = JSONObject("""
            {
              "sources": [{
                "tracks": {
                  "1": { "title": "Из Fck" },
                  "2": { "title": "Только Fck" }
                },
                "tracksStorages": [{
                  "urlTemplate": "https://fck.example.org/%%.mp3",
                  "trackIds": [1, 2]
                }]
              }]
            }
        """.trimIndent())

        val catalogJson = JSONObject("""
            {
              "sources": [{
                "tracks": {
                  "1": { "title": "Из Tune" },
                  "9000000001": {
                    "title": "Камен",
                    "artists": [{ "id": 90000001, "name": "Ёжик" }],
                    "durationMs": 186000
                  }
                },
                "albums": {
                  "900000001": {
                    "title": "Первый альбом",
                    "coverUri": "https://cdn.example.org/album.jpg",
                    "artists": [{ "id": 90000001, "name": "Ёжик" }],
                    "volumes": [["555", "9000000001"]]
                  }
                },
                "artists": {
                  "90000001": {
                    "name": "Ёжик",
                    "description": "Инди",
                    "coverUri": "https://cdn.example.org/artist.jpg"
                  }
                },
                "playlists": {
                  "9000001": {
                    "title": "Подборка дня",
                    "coverUri": "https://cdn.example.org/playlist.jpg",
                    "tracks": ["9000000001"]
                  }
                },
                "artistsInsertions": {
                  "90000001": { "tracks": ["9000000001"], "albums": ["900000001"] }
                },
                "tracksStorages": [{
                  "urlTemplate": "https://github.com/tune-music/tune-catalog-data/releases/download/audio-1/%%.mp3",
                  "tracks": {
                    "1": { "url": "1", "durationMs": 1000 },
                    "9000000001": { "url": "9000000001", "durationMs": 186000 }
                  }
                }]
              }]
            }
        """.trimIndent())

        val fck = AlternateVersions.parse(fckJson)
        val cat = AlternateVersions.parseCatalog(catalogJson)
        val merged = requireNotNull(AlternateVersions.mergeCatalogs(catalogJson, fckJson))

        // Tune Catalog metadata & audio override FckCensorData on merge.
        assertEquals("Из Tune", merged.tracks.getValue("1").text("title"))
        assertEquals(
            "https://github.com/tune-music/tune-catalog-data/releases/download/audio-1/1.mp3",
            merged.audio.getValue("1"),
        )
        assertEquals("https://fck.example.org/2.mp3", merged.audio.getValue("2"))
        assertEquals("900000001", merged.trackAlbums.getValue("9000000001").text("id"))

        // Both enabled: track 1 has T badge (not FckCensor lock), track 2 has FckCensor lock.
        assertTrue(AlternateVersions.isCatalogTrack(cat, true, "9000000001"))
        assertFalse(AlternateVersions.hasFckBadge(fck, true, cat, true, "9000000001"))
        assertTrue(AlternateVersions.isCatalogTrack(cat, true, "1"))
        assertFalse(AlternateVersions.hasFckBadge(fck, true, cat, true, "1"))
        assertFalse(AlternateVersions.isCatalogTrack(cat, true, "2"))
        assertTrue(AlternateVersions.hasFckBadge(fck, true, cat, true, "2"))

        // Catalog disabled, FckCensor enabled: track 1 falls back to FckCensor lock.
        assertFalse(AlternateVersions.isCatalogTrack(cat, false, "1"))
        assertTrue(AlternateVersions.hasFckBadge(fck, true, cat, false, "1"))
        assertFalse(AlternateVersions.isCatalogTrack(cat, false, "9000000001"))

        // Catalog enabled, FckCensor disabled: track 1 still has T, track 2 has no badge.
        assertTrue(AlternateVersions.isCatalogTrack(cat, true, "1"))
        assertFalse(AlternateVersions.hasFckBadge(fck, false, cat, true, "1"))
        assertFalse(AlternateVersions.hasFckBadge(fck, false, cat, true, "2"))

        // Both disabled: no badges.
        assertFalse(AlternateVersions.isCatalogTrack(cat, false, "1"))
        assertFalse(AlternateVersions.hasFckBadge(fck, false, cat, false, "1"))

        // Search covers synthetic tracks, albums, artists, and playlists.
        val foundTracks = AlternateVersions.searchCatalogTracks(
            cat, null, "ежик",
            isCatalog = { id -> AlternateVersions.isCatalogTrack(cat, true, id) },
            isFck = { false },
        )
        assertEquals(listOf("9000000001"), foundTracks.map { it.id })
        assertTrue(foundTracks.single().catalog)
        assertFalse(foundTracks.single().alternate)
        assertEquals(listOf("900000001"), AlternateVersions.searchCatalogAlbums(cat, "первый").map { it.text("id") })
        assertEquals(listOf("90000001"), AlternateVersions.searchCatalogArtists(cat, "ежик").map { it.text("id") })
        assertEquals(listOf("9000001"), AlternateVersions.searchCatalogPlaylists(cat, "подборка").map { it.first })
    }

    @Test
    fun isCatalogTrackRegressionExcludesNativeYandexTracksInSupplementedAlbum() {
        val catalogJson = JSONObject("""
            {
              "sources": [{
                "tracks": {
                  "555": { "title": "Родной трек без файла" },
                  "9000000001": { "title": "Новый трек" }
                },
                "albums": {
                  "123456": {
                    "title": "Дополненный альбом Яндекса",
                    "coverUri": "https://cdn.example.org/supplemented.jpg",
                    "volumes": [["555", "777", "9000000001"]]
                  }
                },
                "tracksStorages": [{
                  "urlTemplate": "https://github.com/tune-music/tune-catalog-data/releases/download/audio-1/%%.mp3",
                  "trackIds": [9000000001]
                }]
              }]
            }
        """.trimIndent())

        val catalog = AlternateVersions.parseCatalog(catalogJson)
        // Native Yandex track 555 (present in tracks + album volumes) and 777 (present in album volumes -> tracks getOrPut)
        // MUST NOT get the T badge because neither is in catalog.audio!
        assertTrue(catalog.tracks.containsKey("555"))
        assertTrue(catalog.tracks.containsKey("777"))
        assertFalse(AlternateVersions.isCatalogTrack(catalog, true, "555"))
        assertFalse(AlternateVersions.isCatalogTrack(catalog, true, "777"))
        assertTrue(AlternateVersions.isCatalogTrack(catalog, true, "9000000001"))
        assertFalse(AlternateVersions.isCatalogTrack(catalog, false, "9000000001"))
    }

    @Test
    fun coverUrlsPreserveFullHttpsUrlsAndExpandYandexTemplates() {
        assertEquals(
            "https://avatars.yandex.net/get-music-content/1/2/600x600",
            coverUrl("avatars.yandex.net/get-music-content/1/2/%%", 500),
        )
        assertEquals(
            "https://cdn.tune.org/covers/full.jpg?size=orig",
            coverUrl("https://cdn.tune.org/covers/full.jpg?size=orig", 800),
        )
        assertEquals(
            "https://cdn.tune.org/covers/upper.png",
            coverUrl("HTTPS://cdn.tune.org/covers/upper.png", 300),
        )
        assertEquals(
            "https://cdn.tune.org/covers/300x300",
            coverUrl("https://cdn.tune.org/covers/%%", 300),
        )
        assertEquals(
            "https://cdn.tune.org/covers/proto.webp",
            coverUrl("//cdn.tune.org/covers/proto.webp", 200),
        )
    }

    @Test
    fun syntheticIdsUse64BitRangesWithout32BitTruncation() {
        assertTrue(AlternateVersions.isSyntheticTrackId("9000000001"))
        assertTrue(AlternateVersions.isSyntheticTrackId("9999999999"))
        assertFalse(AlternateVersions.isSyntheticTrackId("9000000000"))
        assertFalse(AlternateVersions.isSyntheticTrackId("123456"))

        assertTrue(AlternateVersions.isSyntheticAlbumId("900000001"))
        assertTrue(AlternateVersions.isSyntheticAlbumId("8999999999"))
        assertFalse(AlternateVersions.isSyntheticAlbumId("900000000"))
        assertFalse(AlternateVersions.isSyntheticAlbumId("9000000001"))

        assertTrue(AlternateVersions.isSyntheticArtistId("90000001"))
        assertTrue(AlternateVersions.isSyntheticArtistId("899999999"))
        assertFalse(AlternateVersions.isSyntheticArtistId("90000000"))
        assertFalse(AlternateVersions.isSyntheticArtistId("900000001"))

        assertTrue(AlternateVersions.isSyntheticPlaylistId("9000001"))
        assertTrue(AlternateVersions.isSyntheticPlaylistId("1", AlternateVersions.CATALOG_OWNER))
        assertFalse(AlternateVersions.isSyntheticPlaylistId("3", "user123"))

        val track = requireNotNull(Track.parse(JSONObject("""
            {
              "id": 9000000001,
              "title": "64-битный трек",
              "artists": [{ "id": 90000001, "name": "Исполнитель" }],
              "albums": [{ "id": 900000001, "title": "Альбом", "coverUri": "https://cdn.example.org/c.jpg" }],
              "durationMs": 200000
            }
        """), catalog = true))
        assertEquals("9000000001", track.id)
        assertEquals("90000001", track.artists.single().id)
        assertEquals("900000001", track.album?.id)
        assertTrue(track.catalog)
        assertFalse(track.unavailable)
        assertEquals(track, Track.parse(track.stored()))
    }

    @Test
    fun localLibraryOperationsAndDiskPersistenceRoundTrip() {
        val dir = Files.createTempDirectory("tune-catalog-lib-test").toFile()
        try {
            val store = CatalogLibraryStore(dir)
            store.mutate("user-1") { lib ->
                lib.setTrackLiked("9000000001", true, nowMs = 100L)
                lib.setTrackLiked("9000000002", true, nowMs = 200L)
                assertEquals(listOf("9000000002", "9000000001"), lib.likedTracks)

                lib.setTrackDisliked("9000000002", true)
                assertEquals(listOf("9000000001"), lib.likedTracks)
                assertEquals(listOf("9000000002"), lib.dislikedTracks)

                lib.setArtistLiked("90000001", true)
                lib.setArtistDisliked("90000001", true)
                assertTrue(lib.likedArtists.isEmpty())
                assertEquals(listOf("90000001"), lib.dislikedArtists)

                lib.setAlbumLiked("900000001", true)
                lib.setPlaylistLiked("9000001", true)

                lib.addPlaylistTracks("user-1:3", listOf("9000000001"))
                lib.addPlaylistTracks("user-1:3", listOf("9000000002"))
                assertEquals(listOf("9000000002", "9000000001"), lib.playlistTracks["user-1:3"])

                lib.movePlaylistTrack("user-1:3", "9000000002", 0, 1)
                assertEquals(listOf("9000000001", "9000000002"), lib.playlistTracks["user-1:3"])

                lib.removePlaylistTracks("user-1:3", setOf("9000000001"))
                assertEquals(listOf("9000000002"), lib.playlistTracks["user-1:3"])

                lib.setPin("album:900000001", true)
            }

            val reloaded = CatalogLibraryStore(dir).snapshot("user-1")
            assertEquals(listOf("9000000001"), reloaded.likedTracks)
            assertEquals(100L, reloaded.likedTrackDates["9000000001"])
            assertEquals(listOf("9000000002"), reloaded.dislikedTracks)
            assertEquals(listOf("900000001"), reloaded.likedAlbums)
            assertEquals(listOf("90000001"), reloaded.dislikedArtists)
            assertEquals(listOf("9000001"), reloaded.likedPlaylists)
            assertEquals(listOf("9000000002"), reloaded.playlistTracks["user-1:3"])
            assertEquals(listOf("album:900000001"), reloaded.pins)

            val roundtrip = CatalogLibraryData.fromJson(reloaded.toJson())
            assertEquals(reloaded, roundtrip)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun searchCacheKeysInvalidateOnCatalogToggleOrRefresh() {
        val base = SearchCache.Key("42", "Тест", "track", uncensored = true, catalog = true, catalogVersion = "v1")
        assertNotEquals(base.fileName(), base.copy(catalog = false).fileName())
        assertNotEquals(base.fileName(), base.copy(catalogVersion = "v2").fileName())
    }

    @Test
    fun syncPayloadMatchesSharedTestVectorAndRoundTripsAllSections() {
        val tsSec = 1_795_795_000L
        val tsMs = tsSec * 1000L
        val data = CatalogLibraryData()
        data.setTrackLiked("9000000046", true, nowMs = tsMs)
        data.setAlbumLiked("900000001", true, nowMs = tsMs)
        data.setArtistLiked("90000002", true, nowMs = tsMs)
        data.addPlaylistTracks("1005", listOf("9000000046", "9000000004"), nowMs = tsMs)

        val encoded = data.encodePayload(nowSec = tsSec)
        assertEquals("L:+1a@1l17w8;A:+1@1l17w8;R:+2@1l17w8;P:1005@1l17w8=1a.4", encoded)
        assertEquals(1_795_790_288L, TuneSync.decodeTs("1l149c"))

        val decoded = requireNotNull(CatalogLibraryData.decodePayload(encoded, uid = "42"))
        assertEquals(listOf("9000000046"), decoded.likedTracks)
        assertEquals(listOf("900000001"), decoded.likedAlbums)
        assertEquals(listOf("90000002"), decoded.likedArtists)
        assertEquals(listOf("9000000046", "9000000004"), decoded.playlistTracks["42:1005"])
        assertEquals(encoded, decoded.encodePayload(uid = "42", nowSec = tsSec))

        // Verify all remaining sections (D, B, Q, N, cleared P, ~ non-synthetic fallback IDs)
        val full = CatalogLibraryData()
        full.setTrackDisliked("12345", true, nowMs = tsMs)
        full.setArtistDisliked("90000005", true, nowMs = tsMs)
        full.setPlaylistLiked("9000003", true, nowMs = tsMs)
        full.addPlaylistTracks("42:1005", listOf("9000000001"), nowMs = tsMs)
        full.clearPlaylist("42:1005", nowMs = tsMs + 1000L)
        full.setPin("album:900000001", true, nowMs = tsMs)
        full.setPin("playlist:888", false, nowMs = tsMs)

        val fullEncoded = full.encodePayload(uid = "42", nowSec = tsSec + 1L)
        assertTrue(fullEncoded.contains("D:+~12345@1l17w8"))
        assertTrue(fullEncoded.contains("B:+5@1l17w8"))
        assertTrue(fullEncoded.contains("Q:+3@1l17w8"))
        assertTrue(fullEncoded.contains("P:1005@1l17w9="))
        assertTrue(fullEncoded.contains("N:+album:1@1l17w8,-playlist:~888@1l17w8"))

        val fullDecoded = requireNotNull(CatalogLibraryData.decodePayload(fullEncoded, uid = "42"))
        assertEquals(listOf("12345"), fullDecoded.dislikedTracks)
        assertEquals(listOf("90000005"), fullDecoded.dislikedArtists)
        assertEquals(listOf("9000003"), fullDecoded.likedPlaylists)
        assertNull(fullDecoded.playlistTracks["42:1005"])
        assertEquals(listOf("album:900000001"), fullDecoded.pins)
    }

    @Test
    fun syncShardsSplitUnder490CharsAndRejectPartialShards() {
        val tsSec = 1_795_795_000L
        val large = CatalogLibraryData()
        for (i in 1..140) {
            large.setTrackLiked((9_000_000_000L + i).toString(), true, nowMs = (tsSec + i) * 1000L)
        }
        large.addPlaylistTracks(
            "77:2001",
            (1..20).map { (9_000_000_000L + it).toString() },
            nowMs = tsSec * 1000L,
        )
        val payload = large.encodePayload(uid = "77", nowSec = tsSec + 200L)
        assertTrue(payload.length > 900)

        val shards = TuneSync.splitShards(payload)
        assertTrue(shards.size >= 3)
        assertEquals("Tune Sync", shards[0].title)
        assertEquals("Tune Sync 2", shards[1].title)
        assertEquals("Tune Sync 3", shards[2].title)
        assertTrue(shards[0].description.startsWith(TuneSync.shardHeader(0)))
        assertTrue(shards[1].description.startsWith("Служебный плейлист Tune (часть 2)"))
        for (shard in shards) {
            assertTrue("Shard too long: ${shard.description.length}", shard.description.length <= 490)
            assertTrue(TuneSync.isSyncPlaylist(shard.title, shard.description))
        }

        val reassembled = TuneSync.assembleShards(shards.reversed().map { it.description })
        assertEquals(payload, reassembled)

        // Missing or mismatched shards must return null (do not overwrite local state)
        assertNull(TuneSync.assembleShards(shards.dropLast(1).map { it.description }))
        assertNull(TuneSync.assembleShards(listOf(shards[0].description, "[tune-sync:v1:2/2:L:+1@1l17w8]")))
    }

    @Test
    fun syncLwwMergeHandlesConflictsMutualExclusionAndTombstoneTtl() {
        val devA = CatalogLibraryData()
        devA.setTrackLiked("9000000001", true, nowMs = 1_795_790_010_000L) // X @ 10
        devA.setTrackLiked("9000000003", true, nowMs = 1_795_790_011_000L) // Z @ 11
        devA.setTrackLiked("9000000004", true, nowMs = 1_795_790_010_000L) // T liked @ 10
        devA.addPlaylistTracks("77:1005", listOf("9000000001"), nowMs = 1_795_790_010_000L)

        val devB = CatalogLibraryData()
        devB.setTrackLiked("9000000002", true, nowMs = 1_795_790_012_000L) // Y @ 12
        devB.setTrackLiked("9000000003", false, nowMs = 1_795_790_015_000L) // Z removed @ 15
        devB.setTrackDisliked("9000000004", true, nowMs = 1_795_790_020_000L) // T disliked @ 20
        devB.addPlaylistTracks("77:1005", listOf("9000000001"), nowMs = 1_795_790_010_000L)
        devB.clearPlaylist("77:1005", nowMs = 1_795_790_018_000L)

        val mergedAB = devA.mergeWith(devB, uid = "77")
        val mergedBA = devB.mergeWith(devA, uid = "77")
        assertEquals(listOf("9000000002", "9000000001"), mergedAB.likedTracks)
        assertEquals(listOf("9000000004"), mergedAB.dislikedTracks)
        assertNull(mergedAB.playlistTracks["77:1005"])
        assertEquals(mergedAB.encodePayload("77", 1_795_790_025L), mergedBA.encodePayload("77", 1_795_790_025L))

        // Tombstone pruning: 30 days kept, > 30 days pruned, active kept forever
        val baseTs = 1_795_790_000L
        val ttlData = CatalogLibraryData()
        ttlData.setTrackLiked("9000000001", true, nowMs = baseTs * 1000L)
        ttlData.setTrackLiked("9000000002", false, nowMs = baseTs * 1000L)
        assertTrue(ttlData.encodePayload(nowSec = baseTs + TuneSync.TOMBSTONE_TTL_SEC).contains("-2@"))
        val afterTtl = ttlData.encodePayload(nowSec = baseTs + TuneSync.TOMBSTONE_TTL_SEC + 1L)
        assertFalse(afterTtl.contains("-2@"))
        assertTrue(afterTtl.contains("+1@"))
    }

    @Test
    fun syncPlaylistDetectionAndLegacyMigration() {
        assertTrue(TuneSync.isSyncPlaylist("Tune Sync", null))
        assertTrue(TuneSync.isSyncPlaylist("Tune Sync 2", null))
        assertTrue(TuneSync.isSyncPlaylist("Tune Sync 12", null))
        assertTrue(TuneSync.isSyncPlaylist("Renamed", "Header\n\n[tune-sync:v1:1/1:L:+1@1l17w8]"))
        assertFalse(TuneSync.isSyncPlaylist("Tune Sync 1", null))
        assertFalse(TuneSync.isSyncPlaylist("Tune Sync 0", null))
        assertFalse(TuneSync.isSyncPlaylist("Tune Sync Remix", null))
        assertFalse(TuneSync.isSyncPlaylist("Любимое", "Обычное описание"))

        val legacyJson = JSONObject("""
            {
              "likedTracks": ["9000000046", "9000000004"],
              "likedAlbums": ["900000001"],
              "likedArtists": ["90000002"],
              "playlistTracks": { "1005": ["9000000046"] }
            }
        """.trimIndent())
        val nowSec = 1_795_795_000L
        val migrated = CatalogLibraryData.fromJson(legacyJson, nowSec = nowSec)
        assertEquals(nowSec, migrated.likedTracksSync["9000000046"]?.ts)
        assertEquals(nowSec - 1L, migrated.likedTracksSync["9000000004"]?.ts)
        assertEquals(nowSec, migrated.playlistSync["1005"]?.ts)
        assertTrue(migrated.encodePayload(nowSec = nowSec).startsWith("L:+1a@1l17w8,+4@1l17w7"))

        // Store automatically migrates legacy file on load
        val dir = Files.createTempDirectory("tune-sync-legacy-test").toFile()
        try {
            val store = CatalogLibraryStore(dir)
            val file = dir.resolve("catalog-library-${digest("u1")}.json")
            file.writeText(legacyJson.toString(), Charsets.UTF_8)
            val snap = store.snapshot("u1")
            assertEquals(listOf("9000000046", "9000000004"), snap.likedTracks)
            assertTrue(JSONObject(file.readText(Charsets.UTF_8)).has("sync"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun syncHistoryCodecMergeCapAndDateMerge() {
        val tsSec = 1_795_795_000L
        val data = CatalogLibraryData()
        data.recordHistory("9000000046", nowMs = (tsSec - 10L) * 1000L)
        data.recordHistory("555", nowMs = tsSec * 1000L)
        val wire = data.encodePayload(uid = "42", nowSec = tsSec)
        assertEquals("H:~555@1l17w8,1a@1l17vy", wire)

        val decoded = requireNotNull(CatalogLibraryData.decodePayload(wire, uid = "42"))
        assertEquals(listOf("555" to tsSec, "9000000046" to (tsSec - 10L)), decoded.historyEntries())

        val older = CatalogLibraryData()
        older.recordHistory("9000000046", nowMs = (tsSec - 5L) * 1000L)
        older.recordHistory("555", nowMs = (tsSec - 100L) * 1000L)
        val merged = older.mergeWith(decoded, uid = "42", nowSec = tsSec)
        assertEquals(listOf("555" to tsSec, "9000000046" to (tsSec - 5L)), merged.historyEntries())

        val capped = CatalogLibraryData()
        for (i in 1..120) {
            capped.recordHistory((9_000_000_000L + i).toString(), nowMs = (tsSec + i) * 1000L)
        }
        val entries = capped.historyEntries()
        assertEquals(TuneSync.MAX_HISTORY_ENTRIES, entries.size)
        assertEquals("9000000120", entries.first().first)
        assertEquals("9000000021", entries.last().first)

        val jsonRoundtrip = CatalogLibraryData.fromJson(capped.toJson())
        assertEquals(entries, jsonRoundtrip.historyEntries())

        val zone = java.time.ZoneOffset.UTC
        val day28Ts = java.time.LocalDate.of(2026, 11, 28).atStartOfDay(zone).toEpochSecond() + 3600L
        val day26Ts = java.time.LocalDate.of(2026, 11, 26).atStartOfDay(zone).toEpochSecond() + 3600L
        val mergedHistory = mergeCatalogHistory(
            remote = listOf(
                Triple("100", "2026-11-28", "Поиск"),
                Triple("200", "2026-11-28", "Поиск"),
                Triple("300", "2026-11-27", "Моя волна"),
            ),
            catalog = listOf("9000000046" to (day28Ts - 100L), "200" to (day28Ts - 50L), "9000000099" to day26Ts),
            limit = 10,
            catalogSource = "Каталог Tune",
            zone = zone,
            remoteTimes = mapOf("200" to day28Ts),
        )
        // Трек 200 слушали позже 9000000046, а 100 стоит выше 200 в том же дне -> 100 и 200 идут выше 9000000046.
        assertEquals(
            listOf("100", "200", "9000000046", "300", "9000000099"),
            mergedHistory.keys.toList(),
        )
        assertEquals("2026-11-28" to "Каталог Tune", mergedHistory["9000000046"])
        assertEquals("2026-11-28" to "Поиск", mergedHistory["200"])
        assertEquals("2026-11-28" to "Поиск", mergedHistory["100"])

        val manyCatalog = (1..10).map { i -> "90000000%02d".format(i) to (day28Ts + i) }
        val homeMerged = mergeCatalogHistory(
            remote = (1..8).map { i -> Triple((1000 + i).toString(), "2026-11-28", "Моя волна") },
            catalog = manyCatalog,
            limit = 8,
            catalogSource = null,
            zone = zone,
            remoteTimes = mapOf("1001" to (day28Ts + 20L)),
        )
        assertEquals(8, homeMerged.size)
        assertTrue(homeMerged.keys.first() == "1001")
        assertTrue(homeMerged.keys.any { !it.startsWith("900000") })

        // Section T: encode/decode/merge/cap + JSON roundtrip
        val rtData = CatalogLibraryData()
        rtData.recordRemotePlayTime("100", nowMs = (tsSec - 10L) * 1000L)
        rtData.recordRemotePlayTime("200", nowMs = tsSec * 1000L)
        val rtWire = rtData.encodePayload(uid = "42", nowSec = tsSec)
        assertEquals("T:~200@1l17w8,~100@1l17vy", rtWire)
        val rtDecoded = requireNotNull(CatalogLibraryData.decodePayload(rtWire, uid = "42"))
        assertEquals(mapOf("200" to tsSec, "100" to tsSec - 10L), rtDecoded.remotePlayTimes)

        val rtOther = CatalogLibraryData()
        rtOther.recordRemotePlayTime("200", nowMs = (tsSec - 30L) * 1000L)
        rtOther.recordRemotePlayTime("300", nowMs = (tsSec + 5L) * 1000L)
        val rtMerged = rtOther.mergeWith(rtDecoded, uid = "42", nowSec = tsSec)
        assertEquals(tsSec, rtMerged.remotePlayTimes["200"])
        assertEquals(tsSec + 5L, rtMerged.remotePlayTimes["300"])
        assertEquals(tsSec - 10L, rtMerged.remotePlayTimes["100"])

        val rtCapped = CatalogLibraryData()
        for (i in 1..40) {
            rtCapped.recordRemotePlayTime((10_000 + i).toString(), nowMs = (tsSec + i) * 1000L)
        }
        assertEquals(TuneSync.MAX_REMOTE_PLAY_TIMES, rtCapped.remotePlayTimes.size)
        assertTrue("10040" in rtCapped.remotePlayTimes && "10016" in rtCapped.remotePlayTimes)
        assertFalse("10015" in rtCapped.remotePlayTimes)
        assertEquals(rtCapped.remotePlayTimes, CatalogLibraryData.fromJson(rtCapped.toJson()).remotePlayTimes)

        // Replaced track in H: anchors remote Yandex tracks across midnight without duplicates + tie-breaker >=
        val tz5 = java.time.ZoneOffset.ofHours(5)
        val midnightTs = java.time.LocalDate.of(2026, 11, 29).atStartOfDay(tz5).toEpochSecond() + 3600L
        val replacedMerged = mergeCatalogHistory(
            remote = listOf(
                Triple("100", "2026-11-28", "Поиск"),
                Triple("555", "2026-11-28", "Поиск"),
            ),
            catalog = listOf("555" to (midnightTs + 120L), "9000000046" to midnightTs),
            limit = 10,
            catalogSource = "Каталог Tune",
            zone = tz5,
        )
        assertEquals(listOf("100", "555", "9000000046"), replacedMerged.keys.toList())
        assertEquals("2026-11-29" to "Поиск", replacedMerged["100"])
        assertEquals("2026-11-29" to "Поиск", replacedMerged["555"])
        assertEquals("2026-11-29" to "Каталог Tune", replacedMerged["9000000046"])

        val sameDayTied = mergeCatalogHistory(
            remote = listOf(Triple("100", "2026-11-28", "Поиск")),
            catalog = listOf("9000000046" to day28Ts),
            limit = 10,
            catalogSource = "Каталог Tune",
            zone = zone,
        )
        assertEquals(listOf("100", "9000000046"), sameDayTied.keys.toList())
    }

    @Test
    fun timedMergeInterleavesLikesAndPlaylistsChronologically() {
        val localLikes = listOf("9001" to 2000L, "9002" to 1000L)
        val remoteLikes = listOf("1" to 3000L, "2" to 1500L, "3" to 500L)
        val mergedLikes = mergeTimedDesc(localLikes, remoteLikes) { it }
        assertEquals(listOf("1", "9001", "2", "9002", "3"), mergedLikes)

        val ascPlaylist = mergeTimedPlaylist(
            local = listOf("9001" to 2500L),
            remote = listOf("10" to 1000L, "20" to 2000L, "30" to 3000L),
            forceDesc = false,
        ) { it }
        assertEquals(listOf("10", "20", "9001", "30"), ascPlaylist)

        val likesPlaylist = mergeTimedPlaylist(
            local = listOf("9001" to 2500L),
            remote = listOf("30" to 3000L, "20" to 2000L, "10" to 1000L),
            forceDesc = true,
        ) { it }
        assertEquals(listOf("30", "9001", "20", "10"), likesPlaylist)
    }

    @Test
    fun audioAnalyzerAndWaveTasteFilterByMoodBassAndArtistName() {
        val sr = 16_000
        val calmAnalyzer = StreamingAudioAnalyzer(1, sr)
        for (i in 0 until 12 * sr) {
            calmAnalyzer.pushSample(0.05f * kotlin.math.sin(2.0 * Math.PI * 330.0 * i / sr).toFloat())
        }
        val calmProfile = requireNotNull(calmAnalyzer.finalizeProfile())
        assertTrue("Expected low bass on calm sine, got ${calmProfile.bass}", calmProfile.bass < 0.40f)
        assertTrue("Expected calm/sad mood, got ${calmProfile.mood}", calmProfile.mood == AudioMood.CALM || calmProfile.mood == AudioMood.SAD)

        val heavyAnalyzer = StreamingAudioAnalyzer(1, sr)
        for (i in 0 until 12 * sr) {
            val beat = 0.65f * kotlin.math.sin(2.0 * Math.PI * 65.0 * i / sr).toFloat()
            val edge = 0.15f * kotlin.math.sin(2.0 * Math.PI * 3200.0 * i / sr).toFloat()
            heavyAnalyzer.pushSample((beat + edge).coerceIn(-1f, 1f))
        }
        val heavyProfile = requireNotNull(heavyAnalyzer.finalizeProfile())
        assertTrue("Expected heavy bass, got ${heavyProfile.bass}", heavyProfile.bass > 0.50f)

        val dir = Files.createTempDirectory("tune-wave-taste").toFile()
        val taste = WaveTaste(dir)
        val sadCtx = WaveContext.fromSeeds(listOf("settingMoodEnergy:sad"), listOf(calmProfile))
        assertEquals(AudioMood.SAD, sadCtx.targetMood)

        // Heavy bass track is filtered out in SAD wave, calm track passes if liked
        assertNull(
            taste.scoreWaveCandidateLocked(
                at = 10_000L,
                trackId = "ugc-bass",
                artistIdList = listOf("a1"),
                artistNameList = listOf("DJ Bass"),
                likedTrack = true,
                inHistory = false,
                isUgc = true,
                profile = heavyProfile,
                ctx = sadCtx,
                recentArtistIds = emptySet(),
                recentArtistNames = emptySet(),
                likedArtistIds = emptyList(),
            )
        )
        val calmScore = taste.scoreWaveCandidateLocked(
            at = 10_000L,
            trackId = "ugc-calm",
            artistIdList = listOf("a2"),
            artistNameList = listOf("Acoustic"),
            likedTrack = true,
            inHistory = false,
            isUgc = true,
            profile = calmProfile,
            ctx = sadCtx,
            recentArtistIds = emptySet(),
            recentArtistNames = emptySet(),
            likedArtistIds = emptyList(),
        )
        assertTrue("Expected calm liked track to pass SAD wave, got $calmScore", (calmScore ?: 0.0) >= WaveTaste.WAVE_PASS)

        // Disliked artist by normalized name blocks track even when artist ID is synthetic/missing
        taste.setScoreForTest(artistName = "Ёлка", score = -4.0)
        assertNull(
            taste.scoreWaveCandidateLocked(
                at = 10_000L,
                trackId = "9000000100",
                artistIdList = emptyList(),
                artistNameList = listOf("Елка"),
                likedTrack = true,
                inHistory = false,
                isUgc = false,
                profile = calmProfile,
                ctx = WaveContext.fromSeeds(emptyList(), emptyList()),
                recentArtistIds = emptySet(),
                recentArtistNames = emptySet(),
                likedArtistIds = emptyList(),
            )
        )
    }

    @Test
    fun waveTasteMatchesGenresLanguageEpochAndExcludesLiveYandexFromCatalogPool() {
        val rockProfile = AudioProfile(
            energy = 0.68f,
            bass = 0.54f,
            brightness = 0.48f,
            tempo = 126f,
            pulse = 0.62f,
            mood = AudioMood.ACTIVE,
            vocal = 0.62f,
            timbre = FloatArray(12) { 0.288f },
        )
        val recentTrack = Track(
            id = "100",
            title = "Wave",
            genres = listOf("rusrock"),
            waveBpm = 128f,
            waveEnergy = 0.70f,
        )
        val ctx = WaveContext.fromSeeds(
            seeds = listOf("genre:rusrock", "settingLanguage:russian", "epoch:twenty-tens"),
            recentProfiles = listOf(rockProfile),
            recentTracks = listOf(recentTrack, recentTrack, recentTrack),
        )
        val dir = Files.createTempDirectory("tune-wave-yandex").toFile()
        val taste = WaveTaste(dir)

        val pass = taste.scoreWaveCandidateLocked(
            at = 10_000L,
            trackId = "9000000002",
            artistIdList = listOf("453589"),
            artistNameList = listOf("Валентин Стрыкало"),
            likedTrack = false,
            inHistory = false,
            isUgc = false,
            profile = rockProfile,
            ctx = ctx,
            recentArtistIds = setOf("3315646"),
            recentArtistNames = emptySet(),
            likedArtistIds = emptyList(),
            genres = listOf("rusrock"),
            language = "russian",
            year = 2013,
            similarArtists = listOf("3315646"),
        )
        assertTrue("Expected Yandex-aligned track to pass, got $pass", (pass ?: 0.0) >= WaveTaste.WAVE_PASS)

        // Wrong genre is filtered out
        assertNull(
            taste.scoreWaveCandidateLocked(
                at = 10_000L,
                trackId = "9000000003",
                artistIdList = listOf("4443004"),
                artistNameList = listOf("PHARAOH"),
                likedTrack = true,
                inHistory = false,
                isUgc = false,
                profile = rockProfile,
                ctx = ctx,
                recentArtistIds = setOf("3315646"),
                recentArtistNames = emptySet(),
                likedArtistIds = emptyList(),
                genres = listOf("rusrap"),
                language = "russian",
                year = 2016,
            )
        )

        // Real Yandex IDs are never treated as synthetic catalog wave IDs
        assertFalse(AlternateVersions.isSyntheticTrackId("29863097"))
        assertTrue(AlternateVersions.isSyntheticTrackId("9000000002"))

        // settingLanguage:without-words allows instrumental tracks and blocks vocal tracks
        val instCtx = WaveContext.fromSeeds(listOf("settingLanguage:without-words"), emptyList())
        assertFalse(instCtx.blockedWave)
        val instProfile = rockProfile.copy(vocal = 0.10f)
        assertNotNull(
            taste.scoreWaveCandidateLocked(
                at = 10_000L,
                trackId = "9000000010",
                artistIdList = listOf("453589"),
                artistNameList = listOf("Artist"),
                likedTrack = true,
                inHistory = false,
                isUgc = false,
                profile = instProfile,
                ctx = instCtx,
                recentArtistIds = emptySet(),
                recentArtistNames = emptySet(),
                likedArtistIds = emptyList(),
                genres = listOf("electronics"),
                language = "instrumental",
            )
        )
        assertNull(
            taste.scoreWaveCandidateLocked(
                at = 10_000L,
                trackId = "9000000011",
                artistIdList = listOf("453589"),
                artistNameList = listOf("Artist"),
                likedTrack = true,
                inHistory = false,
                isUgc = false,
                profile = rockProfile.copy(vocal = 0.85f),
                ctx = instCtx,
                recentArtistIds = emptySet(),
                recentArtistNames = emptySet(),
                likedArtistIds = emptyList(),
                genres = listOf("rusrock"),
                language = "russian",
            )
        )

        // Fast skip repels artist and genre in current session, resetWaveSession clears them
        val skippedTrack = Track(
            id = "9000000020",
            title = "Skip Me",
            artists = listOf(Card(Kind.ARTIST, "4443004", "PHARAOH")),
            duration = 180_000L,
            genres = listOf("rusrap"),
        )
        taste.react("skip", skippedTrack, 5.0)
        val (repArtists, repGenres) = taste.sessionRepelled()
        assertTrue("4443004" in repArtists && "pharaoh" in repArtists)
        assertTrue("rusrap" in repGenres)
        val repCtx = WaveContext.fromSeeds(emptyList(), emptyList(), emptyList(), repArtists, repGenres)
        assertNull(
            taste.scoreWaveCandidateLocked(
                at = 10_000L,
                trackId = "9000000021",
                artistIdList = listOf("4443004"),
                artistNameList = listOf("PHARAOH"),
                likedTrack = true,
                inHistory = false,
                isUgc = false,
                profile = rockProfile,
                ctx = repCtx,
                recentArtistIds = emptySet(),
                recentArtistNames = emptySet(),
                likedArtistIds = emptyList(),
                genres = listOf("rusrap"),
            )
        )
        taste.resetWaveSession()
        val (clearedArtists, clearedGenres) = taste.sessionRepelled()
        assertTrue(clearedArtists.isEmpty() && clearedGenres.isEmpty())
    }

    @Test
    fun resolvesSyntheticWaveSeedsAndRefreshesDownloadedMetadata() {
        val fckRoot = JSONObject(
            """
            {
              "sources": [{
                "tracks": { "9000000002": { "title": "Old" } },
                "tracksStorages": [{
                  "urlTemplate": "https://fck.example.org/%%.mp3",
                  "trackIds": ["9000000002"]
                }]
              }]
            }
            """.trimIndent()
        )
        val catRoot = JSONObject(
            """
            {
              "sources": [{
                "tracks": {
                  "9000000002": {
                    "title": "Real Artist Track",
                    "artists": [{ "id": 453589, "name": "Валентин Стрыкало" }],
                    "similarArtists": ["5399221", "6721519", "2419090", "6371054"],
                    "genres": ["local-indie"],
                    "language": "russian",
                    "audioProfile": { "energy": 0.35, "bass": 0.25, "brightness": 0.3, "tempo": 92, "pulse": 0.3, "mood": "sad" }
                  },
                  "9000000003": {
                    "title": "Similar Artist Track",
                    "artists": [{ "id": 90000001, "name": "Syn Artist" }],
                    "similarArtists": ["5399221", "6721519"]
                  },
                  "9000000004": {
                    "title": "Genre Only Track",
                    "artists": [{ "id": 90000001, "name": "Syn Artist" }],
                    "genres": ["local-indie"],
                    "language": "russian",
                    "audioProfile": { "energy": 0.85, "bass": 0.75, "brightness": 0.55, "tempo": 128, "pulse": 0.72, "mood": "active" }
                  }
                },
                "albums": {
                  "900000001": {
                    "title": "Syn Album",
                    "artists": [{ "id": 90000001, "name": "Syn Artist" }],
                    "volumes": [["9000000004"]]
                  }
                },
                "artists": { "90000001": { "name": "Syn Artist" } },
                "artistsInsertions": {
                  "90000001": { "tracks": ["9000000003"], "albums": ["900000001"] }
                },
                "tracksStorages": [{
                  "urlTemplate": "https://cat.example.org/%%.mp3",
                  "trackIds": ["9000000002", "9000000003", "9000000004"]
                }]
              }]
            }
            """.trimIndent()
        )
        val merged = AlternateVersions.mergeCatalogs(catRoot, fckRoot)!!
        val t1 = AlternateVersions.resolveWaveSeeds(merged, listOf("track:9000000002"), randomInt = { 0 })
        assertTrue(t1.synthetic)
        assertTrue("artist:453589" in t1.yandexSeeds)
        assertTrue("settingMoodEnergy:sad" in t1.yandexSeeds)
        assertTrue("settingLanguage:russian" in t1.yandexSeeds)
        assertEquals(3, t1.yandexSeeds.count { it.startsWith("artist:") })
        assertEquals(listOf("artist:453589"), t1.simpleSeeds)
        assertEquals(setOf("9000000002"), t1.excludedTrackIds)
        assertEquals(0.35f, t1.targetEnergy)

        val t2 = AlternateVersions.resolveWaveSeeds(merged, listOf("track:9000000003"), randomInt = { 0 })
        assertTrue("artist:5399221" in t2.yandexSeeds)
        assertEquals(setOf("9000000003"), t2.excludedTrackIds)

        val t3 = AlternateVersions.resolveWaveSeeds(merged, listOf("track:9000000004"), randomInt = { 0 })
        assertTrue("genre:local-indie" in t3.yandexSeeds)
        assertTrue("settingMoodEnergy:active" in t3.yandexSeeds)
        assertTrue("settingLanguage:russian" in t3.yandexSeeds)
        assertTrue("user:onyourwave" in t3.fallbackSeeds)

        val alb = AlternateVersions.resolveWaveSeeds(merged, listOf("album:900000001"), randomInt = { 0 })
        assertTrue("genre:local-indie" in alb.yandexSeeds)
        assertTrue(alb.excludedTrackIds.isEmpty())

        val art = AlternateVersions.resolveWaveSeeds(merged, listOf("artist:90000001"), randomInt = { 0 })
        assertTrue("artist:5399221" in art.yandexSeeds)
        assertTrue(art.excludedTrackIds.isEmpty())

        val real = AlternateVersions.resolveWaveSeeds(merged, listOf("track:12345"))
        assertFalse(real.synthetic)
        assertEquals(listOf("track:12345"), real.yandexSeeds)
        assertTrue(real.excludedTrackIds.isEmpty())

        val shaped = AlternateVersions.shapeSyntheticWaveTracks(
            listOf(
                Track(id = "9000000002", title = "Seed", artists = listOf(Card(kind = Kind.ARTIST, id = "1", title = "A")), waveEnergy = 0.35f),
                Track(id = "101", title = "Loud", artists = listOf(Card(kind = Kind.ARTIST, id = "10", title = "B")), waveEnergy = 0.90f),
                Track(id = "102", title = "Match1", artists = listOf(Card(kind = Kind.ARTIST, id = "20", title = "C")), waveEnergy = 0.34f),
                Track(id = "103", title = "Match2", artists = listOf(Card(kind = Kind.ARTIST, id = "20", title = "C")), waveEnergy = 0.36f),
                Track(id = "104", title = "Match3", artists = listOf(Card(kind = Kind.ARTIST, id = "30", title = "D")), waveEnergy = 0.37f),
            ),
            targetEnergy = 0.35f,
            targetBpm = null,
            excludedIds = setOf("9000000002"),
            jitter = { 0f },
        )
        assertFalse(shaped.any { it.id == "9000000002" })
        assertEquals(4, shaped.size)
        assertEquals("102", shaped[0].id)
        assertNotEquals(shaped[0].artists.firstOrNull()?.id, shaped[1].artists.firstOrNull()?.id)

        // Canonical URL prefers Tune Catalog over FckCensor
        assertEquals("https://cat.example.org/9000000002.mp3", merged.audio["9000000002"])

        // Refresh metadata updates downloaded track while preserving addedAt
        val oldDownloaded = Track(id = "9000000002", title = "Stale", addedAt = 123456L, alternate = true, catalog = false)
        val refreshed = AlternateVersions.refreshTrackMetadata(merged, oldDownloaded, isCatalog = true, isFck = false)
        assertEquals("Real Artist Track", refreshed.title)
        assertEquals(123456L, refreshed.addedAt)
        assertTrue(refreshed.catalog && !refreshed.alternate)
    }

    @Test
    fun audioRevAndCacheTagDetectSameUrlAudioReplacements() {
        val jsonV1 = JSONObject(
            """
            {
              "sources": [{
                "tracks": { "9000000048": { "title": "Zatoichi", "durationMs": 196545 } },
                "tracksStorages": [{
                  "urlTemplate": "https://cat.example.org/%%.mp3",
                  "tracks": {
                    "9000000048": { "url": "9000000048", "durationMs": 196545, "rev": "rev-zatoichi" }
                  }
                }]
              }]
            }
            """.trimIndent()
        )
        val jsonV2 = JSONObject(
            """
            {
              "sources": [{
                "tracks": { "9000000048": { "title": "erdtree", "durationMs": 90419 } },
                "tracksStorages": [{
                  "urlTemplate": "https://cat.example.org/%%.mp3",
                  "tracks": {
                    "9000000048": { "url": "9000000048", "durationMs": 90419, "rev": "rev-erdtree" }
                  }
                }]
              }]
            }
            """.trimIndent()
        )
        val cat1 = AlternateVersions.parseCatalog(jsonV1)
        val cat2 = AlternateVersions.parseCatalog(jsonV2)
        assertEquals("rev-zatoichi", cat1.audioRev["9000000048"])
        assertEquals("rev-erdtree", cat2.audioRev["9000000048"])
        assertEquals(196545L, cat1.audioDurations["9000000048"])
        assertEquals(90419L, cat2.audioDurations["9000000048"])
        assertNotEquals(cat1.signature, cat2.signature)
    }

    @Test
    fun trackRedirectsAndLifecycleReconciliationPruneDeadSyntheticAndMigrateLikes() {
        val json = JSONObject(
            """
            {
              "trackRedirects": {
                "9000000051": "29863102",
                "9000000050": "29863097",
                "9000000099": "9000000100"
              },
              "sources": [{
                "tracks": {
                  "9000000050": { "title": "Крипипасты" }
                },
                "albums": { "900000007": { "title": "Альбом", "volumes": [["9000000050"]] } },
                "artists": { "90000001": { "name": "Исполнитель" } },
                "playlists": { "9000001": { "title": "Плейлист", "tracks": ["9000000050"] } },
                "tracksStorages": [{
                  "urlTemplate": "https://cat.example.org/%%.mp3",
                  "tracks": { "9000000050": { "url": "9000000050", "durationMs": 136803 } }
                }]
              }]
            }
            """.trimIndent()
        )
        val cat = AlternateVersions.parseCatalog(json)
        // Active 9000000050 must NOT redirect; dangling synthetic target 9000000100 must NOT parse;
        // 9000000051 -> native 29863102 MUST parse.
        assertEquals(mapOf("9000000051" to "29863102"), cat.trackRedirects)

        val lib = CatalogLibraryData().apply {
            setTrackLiked("9000000051", true, nowMs = 1_750_000_000_000L) // redirected to native Yandex
            setTrackLiked("9000000050", true, nowMs = 1_750_000_000_000L) // active synthetic
            setTrackLiked("9000000099", true, nowMs = 1_750_000_000_000L) // permanently deleted synthetic
            setAlbumLiked("900000999", true, nowMs = 1_750_000_000_000L)  // dead album
            setArtistLiked("90000099", true, nowMs = 1_750_000_000_000L)  // dead artist
            setPlaylistLiked("9000999", true, nowMs = 1_750_000_000_000L) // dead playlist
            addPlaylistTracks("user1:3", listOf("9000000051", "9000000099", "9000000050"), nowMs = 1_750_000_000_000L)
            setPin("track:9000000099", true, nowMs = 1_750_000_000_000L)
            recordHistory("9000000099", nowMs = 1_750_000_000_000L)
        }
        val res = lib.reconcileWithCatalog(
            activeTrackIds = cat.tracks.keys + cat.audio.keys,
            activeAlbumIds = cat.albums.keys,
            activeArtistIds = cat.artists.keys,
            activePlaylistIds = cat.playlists.keys,
            trackRedirects = cat.trackRedirects,
            nowMs = 1_750_000_100_000L,
        )
        assertTrue(res.changed)
        assertEquals(listOf("29863102"), res.redirectedYandexLikes)
        assertEquals(listOf("29863102"), res.redirectedYandexPlaylistTracks["user1:3"])
        assertEquals(listOf("9000000050"), lib.likedTracks)
        assertFalse(lib.likedTracksSync["9000000051"]?.active ?: true)
        assertFalse(lib.likedTracksSync["9000000099"]?.active ?: true)
        assertTrue(lib.likedAlbums.isEmpty())
        assertTrue(lib.likedArtists.isEmpty())
        assertTrue(lib.likedPlaylists.isEmpty())
        assertTrue(lib.pins.isEmpty())
        assertTrue("9000000099" !in lib.history)
        assertEquals(listOf("9000000050"), lib.playlistTracks["user1:3"])
    }
}
