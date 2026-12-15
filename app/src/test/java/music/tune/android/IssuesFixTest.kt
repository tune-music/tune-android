package music.tune.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IssuesFixTest {
    @Test
    fun copyLabelFormatsArtistAndTitle() {
        val full = Track(
            id = "1",
            title = "Ночь (Live)",
            artists = listOf(Card(Kind.ARTIST, "10", "Кино")),
        )
        assertEquals("Кино — Ночь (Live)", full.copyLabel)

        val noArtist = Track(id = "2", title = "Инструментал")
        assertEquals("Инструментал", noArtist.copyLabel)
    }

    @Test
    fun chartInfoRoundTripInTrackJson() {
        val original = Track(
            id = "42",
            title = "Хит",
            artists = listOf(Card(Kind.ARTIST, "7", "Артист")),
            chart = ChartInfo(position = 3, progress = "up", shift = 2),
        )
        val restored = Track.parse(original.stored())
        assertEquals(ChartInfo(3, "up", 2), restored?.chart)

        val noChart = Track.parse(Track(id = "43", title = "Обычный").stored())
        assertNull(noChart?.chart)
        assertNull(ChartInfo.parse(JSONObject().put("position", 0)))
    }

    @Test
    fun downloadedSearchMatchesTitleArtistAlbumAndFilters() {
        val tracks = listOf(
            Track(
                id = "1",
                title = "Ёжик в тумане",
                artists = listOf(Card(Kind.ARTIST, "a1", "Агата Кристи")),
                album = Card(Kind.ALBUM, "al1", "Опиум"),
            ),
            Track(
                id = "2",
                title = "Звезда по имени Солнце",
                artists = listOf(Card(Kind.ARTIST, "a2", "Кино")),
                album = Card(Kind.ALBUM, "al2", "Звезда по имени Солнце"),
            ),
        )

        val byYo = searchDownloadedTracks("ежик тумане", tracks, "downloaded")
        assertEquals(listOf("1"), byYo.tracks.map { it.id })
        assertTrue(byYo.cards.isEmpty())

        val byArtistAndTitle = searchDownloadedTracks("кино солнце", tracks, "all")
        assertEquals(listOf("2"), byArtistAndTitle.tracks.map { it.id })

        val artistOnly = searchDownloadedTracks("кино", tracks, "artist")
        assertTrue(artistOnly.tracks.isEmpty())
        assertEquals(listOf("a2"), artistOnly.cards.map { it.id })

        val albumOnly = searchDownloadedTracks("опиум", tracks, "album")
        assertTrue(albumOnly.tracks.isEmpty())
        assertEquals(listOf("al1"), albumOnly.cards.map { it.id })
    }

    @Test
    fun externalCandidateScoringRespectsDurationAndVariants() {
        val track = Track(
            id = "100",
            title = "Спокойная ночь",
            artists = listOf(Card(Kind.ARTIST, "1", "Кино")),
            duration = 385_000L,
        )

        val exact = ExternalAudioCandidate("v1", "Спокойная ночь", "Кино", 384_000L, ExternalAudioSource.YOUTUBE_MUSIC)
        assertTrue(scoreExternalCandidate(track, exact) >= 80)

        val artistInTitle = ExternalAudioCandidate("v2", "Кино — Спокойная ночь", "Various Topic", 388_000L, ExternalAudioSource.SOUNDCLOUD)
        assertTrue(scoreExternalCandidate(track, artistInTitle) >= 60)

        val wrongDuration = ExternalAudioCandidate("v3", "Спокойная ночь", "Кино", 120_000L, ExternalAudioSource.YOUTUBE_MUSIC)
        assertEquals(-1, scoreExternalCandidate(track, wrongDuration))

        val slowed = ExternalAudioCandidate("v4", "Спокойная ночь (slowed + reverb)", "Кино", 385_000L, ExternalAudioSource.SOUNDCLOUD)
        assertEquals(-1, scoreExternalCandidate(track, slowed))

        val cover = ExternalAudioCandidate("v5", "Спокойная ночь (Acoustic Cover)", "Кино", 385_000L, ExternalAudioSource.YOUTUBE_MUSIC)
        assertEquals(-1, scoreExternalCandidate(track, cover))
    }

    @Test
    fun externalParsersDecryptAndDurationParser() {
        assertEquals("A & B 'C' \"D\"", unescapeHtml("A &amp; B &#039;C&#x27; &quot;D&quot;"))

        val lmusicHtml = """
            <div class="c-card-mp3 js-item-mp3" data-mp3_id="196320" data-artist_name="Linkin Park" data-song_name="Numb &amp; Encore" data-src_url="/api/stream/196320">
            <div class="c-card-mp3__duration"> 03:08 </div></div>
        """.trimIndent()
        val lm = parseLMusicHtml(lmusicHtml)
        assertEquals(1, lm.size)
        assertEquals("Linkin Park", lm[0].artist)
        assertEquals("Numb & Encore", lm[0].title)
        assertEquals(188_000L, lm[0].durationMs)
        assertEquals("https://lmusic.kz/api/stream/196320", lm[0].streamUrl)

        val mp3pmHtml = """
            <li class="cplayer-sound-item" data-sound-id="42" data-sound-url="https://cs1.mp3.pm/listen/42/test.mp3">
            <h4><i class="cplayer-data-sound-author">Кино</i><b class="cplayer-data-sound-title">Группа крови</b></h4>
            <em class="cplayer-data-sound-time">04:45</em></li>
        """.trimIndent()
        val pm = parseMp3PmHtml(mp3pmHtml)
        assertEquals(1, pm.size)
        assertEquals("Кино", pm[0].artist)
        assertEquals("Группа крови", pm[0].title)
        assertEquals(285_000L, pm[0].durationMs)
        assertEquals("https://cs1.mp3.pm/listen/42/test.mp3", pm[0].streamUrl)

        val decrypted = decryptJioSaavnUrl("ID2ieOjCrwfgWvL5sXl4B1ImC5QfbsDyzZ5KJLZM74Q7xeoOWtbIg7H3l2Edz+pycJUmjMcRR0zf3g486mI4ERw7tS9a8Gtq")
        assertTrue(decrypted != null && decrypted.startsWith("https://") && decrypted.endsWith(".mp4"))

        assertEquals(225_000L, parseDurationTextMs("3:45"))
        assertEquals(3_723_000L, parseDurationTextMs("1:02:03"))
        assertEquals(0L, parseDurationTextMs("invalid"))
    }

    @Test
    fun canDownloadTrackAllowsUnavailableWhenExternalFallbackEnabled() {
        val available = Track(id = "1", title = "Обычный")
        val unavailable = Track(id = "2", title = "Недоступный", unavailable = true)

        assertFalse(canDownloadTrack(available, hasDownloaded = true, hasReplacement = false, hasPluginAudio = false, externalFallbackEnabled = true, isSynthetic = false))
        assertTrue(canDownloadTrack(available, hasDownloaded = false, hasReplacement = false, hasPluginAudio = false, externalFallbackEnabled = false, isSynthetic = false))
        assertTrue(canDownloadTrack(unavailable, hasDownloaded = false, hasReplacement = false, hasPluginAudio = false, externalFallbackEnabled = true, isSynthetic = false))
        assertFalse(canDownloadTrack(unavailable, hasDownloaded = false, hasReplacement = false, hasPluginAudio = false, externalFallbackEnabled = false, isSynthetic = false))
        assertFalse(canDownloadTrack(unavailable, hasDownloaded = false, hasReplacement = false, hasPluginAudio = false, externalFallbackEnabled = true, isSynthetic = true))
        assertTrue(canDownloadTrack(unavailable, hasDownloaded = false, hasReplacement = true, hasPluginAudio = false, externalFallbackEnabled = false, isSynthetic = false))
        assertTrue(canDownloadTrack(unavailable, hasDownloaded = false, hasReplacement = false, hasPluginAudio = true, externalFallbackEnabled = false, isSynthetic = false))
    }

    @Test
    fun soundCloudHlsAndTranscodingSelection() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:10.0,
            https://cdn.example.com/seg0.m4s
            #EXTINF:10.0,
            seg1.m4s
        """.trimIndent()
        val parsed = parseHlsStreamUrls(m3u8, "https://cdn.example.com/aac/playlist.m3u8")
        assertEquals(
            listOf(
                "https://cdn.example.com/aac/init.mp4",
                "https://cdn.example.com/seg0.m4s",
                "https://cdn.example.com/aac/seg1.m4s",
            ),
            parsed,
        )

        val encrypted = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/key"
            https://cdn.example.com/seg0.m4s
        """.trimIndent()
        assertTrue(parseHlsStreamUrls(encrypted, "https://cdn.example.com/playlist.m3u8").isEmpty())

        val item = JSONObject("""
            {
              "media": {
                "transcodings": [
                  { "url": "https://api-v2.soundcloud.com/sq-mpegurl", "snipped": false, "quality": "sq", "format": { "protocol": "hls", "mime_type": "audio/mpegurl" } },
                  { "url": "https://api-v2.soundcloud.com/lq-aac", "snipped": false, "quality": "lq", "format": { "protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\"" } },
                  { "url": "https://api-v2.soundcloud.com/snipped", "snipped": true, "quality": "sq", "format": { "protocol": "progressive", "mime_type": "audio/mpeg" } },
                  { "url": "https://api-v2.soundcloud.com/sq-aac", "snipped": false, "quality": "sq", "format": { "protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\"" } }
                ]
              }
            }
        """.trimIndent())
        val selected = selectSoundCloudTranscodings(item)
        assertEquals(
            listOf(
                "https://api-v2.soundcloud.com/sq-aac",
                "https://api-v2.soundcloud.com/lq-aac",
                "https://api-v2.soundcloud.com/sq-mpegurl",
            ),
            selected.map { it.url },
        )

        val genetica = Track(
            id = "999",
            title = "Genetica",
            artists = listOf(
                Card(Kind.ARTIST, "a1", "ICEGERGERT"),
                Card(Kind.ARTIST, "a2", "KNIGGHT"),
                Card(Kind.ARTIST, "a3", "A-This"),
            ),
            duration = 211_000L,
        )
        val scOfficial = ExternalAudioCandidate("1858136739", "Genetica (feat. KNIGGHT, A-This)", "ICEGERGERT", 207_704L, ExternalAudioSource.SOUNDCLOUD)
        val scReupload = ExternalAudioCandidate("2075186512", "ICEGERGERT - Genetica", "максим", 211_847L, ExternalAudioSource.SOUNDCLOUD)
        assertTrue(scoreExternalCandidate(genetica, scOfficial) >= 60)
        assertTrue(scoreExternalCandidate(genetica, scReupload) >= 60)

        val oggItem = JSONObject("""
            {
              "media": {
                "transcodings": [
                  { "url": "https://api-v2.soundcloud.com/sq-mpegurl", "snipped": false, "quality": "sq", "format": { "protocol": "hls", "mime_type": "audio/mpegurl" } },
                  { "url": "https://api-v2.soundcloud.com/sq-opus", "snipped": false, "quality": "sq", "format": { "protocol": "hls", "mime_type": "audio/ogg; codecs=\"opus\"" } }
                ]
              }
            }
        """.trimIndent())
        assertEquals(
            listOf("https://api-v2.soundcloud.com/sq-opus", "https://api-v2.soundcloud.com/sq-mpegurl"),
            selectSoundCloudTranscodings(oggItem).map { it.url },
        )
    }

    @Test
    fun mp3UkAndHitmotopParsersResolveRelativeUrlsAndScore() {
        val mp3ukHtml = """
            <div class="track-item fx-row" data-track="/load/5fee7b4750803636.mp3" data-title="Genetica" data-artist="icegergert">
                <div class="track-time">03:30</div>
            </div>
        """.trimIndent()
        val mp3uk = parseMp3UkHtml(mp3ukHtml, "https://icegergert-genetica.mp3uk.net/")
        assertEquals(1, mp3uk.size)
        assertEquals("https://icegergert-genetica.mp3uk.net/load/5fee7b4750803636.mp3", mp3uk[0].streamUrl)
        assertEquals("Genetica", mp3uk[0].title)
        assertEquals("icegergert", mp3uk[0].artist)
        assertEquals(210_000L, mp3uk[0].durationMs)

        val genetica = Track(
            id = "gen1",
            title = "Genetica",
            artists = listOf(
                Card(Kind.ARTIST, "a1", "ICEGERGERT"),
                Card(Kind.ARTIST, "a2", "KNIGGHT"),
                Card(Kind.ARTIST, "a3", "A-This"),
            ),
            duration = 211_000L,
        )
        assertTrue(scoreExternalCandidate(genetica, mp3uk[0]) >= 60)

        val hitmotopHtml = """
            <li class="tracks__item track mustoggler" data-musmeta='{"id":"4815","artist":"Linkin Park","title":"Numb","url":"/get/cuts/lp/Linkin_Park_-_Numb.mp3"}'>
                <div class="track__fulltime">03:07</div>
            </li>
            <li class="tracks__item track mustoggler" data-musmeta="{&quot;id&quot;:99,&quot;artist&quot;:&quot;Кино &amp; Ко&quot;,&quot;title&quot;:&quot;Ночь&quot;,&quot;url&quot;:&quot;https://cdn.hitmotop.com/noch.mp3&quot;}">
                <div class="track__fulltime">05:29</div>
            </li>
        """.trimIndent()
        val hitmotop = parseHitmotopHtml(hitmotopHtml)
        assertEquals(2, hitmotop.size)
        assertEquals("4815", hitmotop[0].id)
        assertEquals("Linkin Park", hitmotop[0].artist)
        assertEquals("Numb", hitmotop[0].title)
        assertEquals("https://rus.hitmotop.com/get/cuts/lp/Linkin_Park_-_Numb.mp3", hitmotop[0].streamUrl)
        assertEquals(187_000L, hitmotop[0].durationMs)

        assertEquals("99", hitmotop[1].id)
        assertEquals("Кино & Ко", hitmotop[1].artist)
        assertEquals("Ночь", hitmotop[1].title)
        assertEquals("https://cdn.hitmotop.com/noch.mp3", hitmotop[1].streamUrl)
        assertEquals(329_000L, hitmotop[1].durationMs)
    }

    @Test
    fun mergeCatalogHistoryPreservesLocalWaveAndCatalogSources() {
        val tz = java.time.ZoneId.of("UTC+5")
        val baseTs = java.time.ZonedDateTime.of(2026, 12, 15, 2, 0, 0, 0, tz).toEpochSecond()
        val merged = mergeCatalogHistory(
            remote = listOf(Triple("100", "2026-12-14", "Поиск")),
            catalog = listOf("200" to (baseTs + 120), "9000000001" to (baseTs + 60)),
            limit = 10,
            catalogSource = "Каталог Tune",
            zone = tz,
            localSources = mapOf("200" to "Моя волна", "9000000001" to "Каталог Tune"),
        )
        assertEquals(listOf("200", "9000000001", "100"), merged.keys.toList())
        assertEquals("Моя волна", merged["200"]?.second)
        assertEquals("Каталог Tune", merged["9000000001"]?.second)
        assertEquals("Поиск", merged["100"]?.second)
    }

    @Test
    fun autoDownloadPlaylistPolicyManagesAllOwnAndExceptions() {
        val own = setOf("PLAYLIST:u:1", "PLAYLIST:u:2", "PLAYLIST:u:3")
        val saved = "PLAYLIST:other:9"
        var state = AutoDownloadState(ownAll = false, selected = setOf(saved), excluded = emptySet())

        assertFalse(AutoDownloadPlaylistPolicy.isEnabled("PLAYLIST:u:1", isOwnPlaylist = true, state))
        assertTrue(AutoDownloadPlaylistPolicy.isEnabled(saved, isOwnPlaylist = false, state))
        assertEquals("Выкл", AutoDownloadPlaylistPolicy.ownSummary(own, state))

        state = AutoDownloadPlaylistPolicy.setOwnAll(true, own, state)
        assertTrue(AutoDownloadPlaylistPolicy.anyOwnEnabled(own, state))
        assertTrue(AutoDownloadPlaylistPolicy.isEnabled("PLAYLIST:u:1", isOwnPlaylist = true, state))
        assertTrue(AutoDownloadPlaylistPolicy.isEnabled("PLAYLIST:u:new", isOwnPlaylist = true, state))
        assertEquals("Все", AutoDownloadPlaylistPolicy.ownSummary(own, state))

        state = AutoDownloadPlaylistPolicy.setPlaylist("PLAYLIST:u:2", isOwnPlaylist = true, enabled = false, ownKeys = own, state = state)
        assertFalse(AutoDownloadPlaylistPolicy.isEnabled("PLAYLIST:u:2", isOwnPlaylist = true, state))
        assertTrue(AutoDownloadPlaylistPolicy.isEnabled("PLAYLIST:u:1", isOwnPlaylist = true, state))
        assertEquals("2 из 3", AutoDownloadPlaylistPolicy.ownSummary(own, state))

        state = AutoDownloadPlaylistPolicy.setPlaylist("PLAYLIST:u:1", isOwnPlaylist = true, enabled = false, ownKeys = own, state = state)
        state = AutoDownloadPlaylistPolicy.setPlaylist("PLAYLIST:u:3", isOwnPlaylist = true, enabled = false, ownKeys = own, state = state)
        assertFalse(state.ownAll)
        assertFalse(AutoDownloadPlaylistPolicy.anyOwnEnabled(own, state))
        assertEquals("Выкл", AutoDownloadPlaylistPolicy.ownSummary(own, state))
        assertTrue(AutoDownloadPlaylistPolicy.isEnabled(saved, isOwnPlaylist = false, state))
    }

    @Test
    fun normalizeAndScoreHandlesNfdCyrillicDiacriticsAndWebmHeader() {
        assertEquals("темный принц", normalizeAudioText("те\u0308мный принц"))

        val mp3ukNfdHtml = """
            <div class="track-item fx-row" data-track="/load/test123.mp3" data-title="овердоз [29-33Hz, Screwed]" data-artist="т&#x0435;&#x0308;мный принц (By Sinewave sound)">
                <div class="track-time">01:39</div>
            </div>
        """.trimIndent().replace("&#x0435;&#x0308;", "\u0435\u0308")
        val parsed = parseMp3UkHtml(mp3ukNfdHtml, "https://temnyy-prints-overdoz.mp3uk.net/")
        assertEquals(1, parsed.size)

        val track = Track(
            id = "ov1",
            title = "овердоз",
            artists = listOf(Card(Kind.ARTIST, "a1", "тёмный принц")),
            duration = 90_000L,
        )
        assertTrue(scoreExternalCandidate(track, parsed[0]) >= 60)

        assertEquals("webm", audioExtension(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte())))
    }
}
