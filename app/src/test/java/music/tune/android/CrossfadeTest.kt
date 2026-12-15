package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CrossfadeTest {
    @Test
    fun disablesForOffShortTracksAndSpokenAudio() {
        val a = Track("1", "Track A", duration = 180_000)
        val b = Track("2", "Track B", duration = 180_000)
        assertNull(fadeWindow(a, b, 180_000, setting = 0, mix = false))
        assertNull(fadeWindow(a.copy(duration = 25_000), b, 25_000, setting = 5, mix = false))
        assertNull(fadeWindow(a, b.copy(duration = 25_000), 180_000, setting = -1, mix = false))
        assertNull(fadeWindow(a.copy(mediaType = "podcast_episode"), b, 180_000, setting = -1, mix = false))
        assertNull(fadeWindow(a, b.copy(album = Card(Kind.ALBUM, "a1", "Book", releaseType = "audiobook")), 180_000, setting = 5, mix = false))
    }

    @Test
    fun manualDurationMatchesFadeInAndOutSpan() {
        val a = Track("1", "Track A", duration = 180_000, fade = FadePoints(0.0, 0.2, 179.5, 180.0))
        val b = Track("2", "Track B", duration = 200_000, fade = FadePoints(0.0, 0.1, 195.0, 200.0))
        val window = fadeWindow(a, b, 180_000, setting = 5, mix = false)
        assertEquals(FadeWindow(175_000, 180_000, 0, 5_000), window)
    }

    @Test
    fun manualDurationTrimsTrailingAndLeadingSilence() {
        val a = Track("1", "Track A", duration = 180_000, fade = FadePoints(0.0, 1.0, 173.0, 177.0))
        val b = Track("2", "Track B", duration = 200_000, fade = FadePoints(1.2, 3.0, 195.0, 200.0))
        val window = fadeWindow(a, b, 180_000, setting = 5, mix = false)
        assertEquals(FadeWindow(172_000, 177_000, 1_200, 6_200), window)
    }

    @Test
    fun autoModeWithoutMarkersUsesFourSecondEqualCrossfade() {
        val a = Track("1", "Track A", duration = 180_000)
        val b = Track("2", "Track B", duration = 200_000)
        assertEquals(FadeWindow(176_000, 180_000, 0, 4_000), fadeWindow(a, b, 180_000, setting = -1, mix = false))
    }

    @Test
    fun autoModeRespectsColdEndingsPunchyIntrosAndLongOutros() {
        val coldOut = Track("1", "Cold", duration = 180_000, fade = FadePoints(0.0, 0.2, 178.6, 179.0))
        val coldIn = Track("2", "Sudden", duration = 200_000, fade = FadePoints(0.5, 0.7, 196.0, 200.0))
        assertEquals(FadeWindow(178_600, 179_000, 500, 900), fadeWindow(coldOut, coldIn, 180_000, setting = -1, mix = false))

        val longOutro = Track("3", "Long", duration = 180_000, fade = FadePoints(0.0, 0.5, 160.0, 174.0))
        assertEquals(FadeWindow(172_500, 174_000, 500, 1_000), fadeWindow(longOutro, coldIn, 180_000, setting = -1, mix = false))

        val slowIntro = Track("4", "SlowIn", duration = 200_000, fade = FadePoints(0.3, 4.3, 196.0, 200.0))
        assertEquals(FadeWindow(178_600, 179_000, 300, 1_700), fadeWindow(coldOut, slowIntro, 180_000, setting = -1, mix = false))

        val longIn = Track("5", "LongIn", duration = 200_000, fade = FadePoints(0.2, 8.2, 196.0, 200.0))
        assertEquals(FadeWindow(168_000, 174_000, 200, 6_200), fadeWindow(longOutro, longIn, 180_000, setting = -1, mix = false))
    }

    @Test
    fun mixWaveRespectsMixFadePoints() {
        val a = Track(
            id = "1",
            title = "Mix A",
            duration = 200_000,
            mixFade = FadePoints(0.0, 5.0, 185.0, 195.0),
        )
        val b = Track(
            id = "2",
            title = "Mix B",
            duration = 210_000,
            mixFade = FadePoints(3.0, 11.0, 195.0, 205.0),
        )
        assertEquals(FadeWindow(185_000, 195_000, 3_000, 11_000), fadeWindow(a, b, 200_000, setting = -1, mix = true))

        val bShortIn = b.copy(mixFade = FadePoints(2.0, 2.3, 195.0, 205.0))
        assertEquals(FadeWindow(185_000, 195_000, 2_000, 12_000), fadeWindow(a, bShortIn, 200_000, setting = -1, mix = true))
    }

    @Test
    fun ignoresStaleFadeMarkersWhenActualDurationDiffersOrExternalFlagIsSet() {
        val original = Track(
            id = "ext1",
            title = "Short Original",
            duration = 88_000,
            fade = FadePoints(0.0, 1.0, 82.0, 86.5),
            mixFade = FadePoints(0.0, 1.0, 80.0, 85.0),
        )
        val next = Track("next1", "Next", duration = 120_000, fade = FadePoints(0.2, 2.2, 115.0, 119.0))

        assertEquals(FadeWindow(93_000, 98_000, 200, 5_200), fadeWindow(original, next, 98_000, setting = 5, mix = false))
        assertEquals(FadeWindow(94_800, 98_000, 200, 2_200), fadeWindow(original, next, 98_000, setting = -1, mix = false))
        assertEquals(FadeWindow(94_800, 98_000, 200, 2_200), fadeWindow(original, next, 98_000, setting = -1, mix = true))
        assertEquals(FadeWindow(94_000, 98_000, 0, 4_000), fadeWindow(original, next.copy(fade = null), 98_000, setting = -1, mix = false))
        assertEquals(
            FadeWindow(84_000, 88_000, 0, 4_000),
            fadeWindow(original, next, 88_000, setting = -1, mix = false, ignoreCurrentFade = true, ignoreNextFade = true),
        )
    }
}
