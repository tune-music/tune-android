package music.tune.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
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
    fun externalMirrorValidationAndDurationParser() {
        assertEquals("https://piped.example.com", externalMirror("piped.example.com/"))
        assertEquals("https://inv.example.org", externalMirror("https://inv.example.org/"))
        assertNull(externalMirror("http://insecure.example.com"))
        assertNull(externalMirror("https://user:pass@example.com"))
        assertNull(externalMirror("https://example.com?foo=1"))

        assertEquals(225_000L, parseDurationTextMs("3:45"))
        assertEquals(3_723_000L, parseDurationTextMs("1:02:03"))
        assertEquals(0L, parseDurationTextMs("invalid"))
    }
}
