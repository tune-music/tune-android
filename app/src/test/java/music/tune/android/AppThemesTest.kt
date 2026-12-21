package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppThemesTest {
    @Test
    fun homeAndPlayerPresetsAreMoreVividThanSecondaryPages() {
        val home = PageThemeConfig.presetFor(ThemePage.HOME)
        val player = PageThemeConfig.presetFor(ThemePage.PLAYER)
        val search = PageThemeConfig.presetFor(ThemePage.SEARCH)
        val library = PageThemeConfig.presetFor(ThemePage.LIBRARY)
        val details = PageThemeConfig.presetFor(ThemePage.DETAILS)

        assertTrue(home.intensity > search.intensity)
        assertTrue(home.intensity > library.intensity)
        assertTrue(home.intensity > details.intensity)
        assertTrue(player.intensity > search.intensity)
        assertTrue(home.dim < search.dim)
        assertTrue(player.dim < details.dim)
    }

    @Test
    fun perPageInheritanceAndOverrideWorkIndependently() {
        val initial = AppThemeState(globalSkin = TuneSkin.AQUARIUM)
        assertEquals(TuneSkin.AQUARIUM, initial.resolve(ThemePage.HOME).skin)
        assertEquals(TuneSkin.AQUARIUM, initial.resolve(ThemePage.PLAYER).skin)

        val customized = initial
            .withPage(ThemePage.PLAYER) { it.copy(skinOverride = TuneSkin.NIGHT_OF_KNIGHTS) }
            .withPage(ThemePage.SEARCH) { it.copy(skinOverride = TuneSkin.CLASSIC) }

        assertEquals(TuneSkin.AQUARIUM, customized.resolve(ThemePage.HOME).skin)
        assertEquals(TuneSkin.NIGHT_OF_KNIGHTS, customized.resolve(ThemePage.PLAYER).skin)
        assertEquals(TuneSkin.CLASSIC, customized.resolve(ThemePage.SEARCH).skin)
        assertFalse(customized.resolve(ThemePage.SEARCH).active)
        assertTrue(customized.hasAppBackdrop())

        val resetPlayer = customized.resetPage(ThemePage.PLAYER)
        assertNull(resetPlayer.configFor(ThemePage.PLAYER).skinOverride)
        assertEquals(TuneSkin.AQUARIUM, resetPlayer.resolve(ThemePage.PLAYER).skin)
    }

    @Test
    fun jsonRoundTripPreservesStateAndClampsValues() {
        val state = AppThemeState(globalSkin = TuneSkin.FRUTIGER_AERO)
            .withPage(ThemePage.HOME) { it.copy(intensity = 0.84f, dim = 0.25f, blur = 0.12f, parallax = 0.92f) }
            .withPage(ThemePage.PLAYER) {
                it.copy(
                    skinOverride = TuneSkin.NIGHT_OF_KNIGHTS,
                    intensity = 1.8f,
                    dim = 1.5f,
                    blur = -0.3f,
                    parallax = 2.0f,
                    overrideVideoCover = true,
                )
            }

        val decoded = AppThemeState.fromJson(state.toJson())
        assertEquals(TuneSkin.FRUTIGER_AERO, decoded.globalSkin)
        assertEquals(0.84f, decoded.configFor(ThemePage.HOME).intensity, 0.001f)
        assertEquals(TuneSkin.NIGHT_OF_KNIGHTS, decoded.configFor(ThemePage.PLAYER).skinOverride)
        assertEquals(1f, decoded.configFor(ThemePage.PLAYER).intensity, 0.001f)
        assertEquals(0.95f, decoded.configFor(ThemePage.PLAYER).dim, 0.001f)
        assertEquals(0f, decoded.configFor(ThemePage.PLAYER).blur, 0.001f)
        assertEquals(1f, decoded.configFor(ThemePage.PLAYER).parallax, 0.001f)
        assertTrue(decoded.configFor(ThemePage.PLAYER).overrideVideoCover)
    }

    @Test
    fun malformedJsonFallsBackToInitialState() {
        val parsed = AppThemeState.fromJson("{broken json")
        assertEquals(TuneSkin.CLASSIC, parsed.globalSkin)
        assertFalse(parsed.hasAppBackdrop())
    }

    @Test
    fun coverStaysHiddenWhenClosingLyricsWithActiveVideoCover() {
        assertEquals(0f, PlayerCoverVisibility.targetAlpha(showingLyrics = false, videoBackdropActive = true, horizontalDragging = false), 0.001f)
        assertEquals(0f, PlayerCoverVisibility.targetAlpha(showingLyrics = true, videoBackdropActive = true, horizontalDragging = false), 0.001f)
        assertEquals(0f, PlayerCoverVisibility.targetAlpha(showingLyrics = true, videoBackdropActive = false, horizontalDragging = false), 0.001f)
        assertEquals(1f, PlayerCoverVisibility.targetAlpha(showingLyrics = false, videoBackdropActive = true, horizontalDragging = true), 0.001f)
        assertEquals(1f, PlayerCoverVisibility.targetAlpha(showingLyrics = false, videoBackdropActive = false, horizontalDragging = false), 0.001f)
    }

    @Test
    fun allVisualThemesHavePortraitBackgroundAndForegroundLayers() {
        for (skin in TuneSkin.entries) {
            val spec = skinSpec(skin)
            if (skin == TuneSkin.CLASSIC) {
                assertEquals(0, spec.posterRes)
                assertEquals(0, spec.foregroundRes)
            } else {
                assertTrue("Missing BG for $skin", spec.posterRes != 0)
                assertTrue("Missing FG for $skin", spec.foregroundRes != 0)
            }
        }
        assertTrue(skinSpec(TuneSkin.NIGHT_OF_KNIGHTS).eyesMaskRes != 0)
    }

    @Test
    fun eyePulseStaysCalmWhenIdleAndReactsToLiveBeat() {
        val pulse = ThemeEyePulse()
        val silent = ReactiveAudioSample(0f, 0f, 0f, live = false)
        var idle = 0f
        repeat(60) {
            idle = pulse.step(0.016f, playing = false, sample = silent)
        }
        assertEquals(0.14f, idle, 0.005f)

        val quietPlaying = pulse.step(0.016f, playing = true, sample = ReactiveAudioSample(0.05f, 0.05f, 0f, live = true))
        val beatSpike = ReactiveAudioSample(0.75f, 0.85f, 0.90f, live = true)
        var spiked = 0f
        repeat(6) {
            spiked = pulse.step(0.016f, playing = true, sample = beatSpike)
        }
        assertTrue("Expected beat spike ($spiked) to exceed quiet playback ($quietPlaying)", spiked > quietPlaying + 0.4f)

        val dropped = ReactiveAudioSample(0.05f, 0.05f, 0f, live = true)
        var afterDecay = spiked
        repeat(30) {
            afterDecay = pulse.step(0.016f, playing = true, sample = dropped)
        }
        assertTrue("Expected smooth decay ($afterDecay) below peak ($spiked)", afterDecay < spiked - 0.35f)
    }

    @Test
    fun aquariumLiveVideoAndEyeElevationReflectActiveState() {
        val classic = AppThemeState(globalSkin = TuneSkin.CLASSIC)
        assertFalse(classic.hasAquariumLiveVideo())

        val aquarium = AppThemeState(globalSkin = TuneSkin.AQUARIUM)
        assertTrue(aquarium.hasAquariumLiveVideo())

        val aquariumNoVideo = aquarium
            .withPage(ThemePage.HOME) { it.copy(liveVideo = false) }
            .withPage(ThemePage.PLAYER) { it.copy(liveVideo = false) }
        assertFalse(aquariumNoVideo.hasAquariumLiveVideo())

        val pulse = ThemeEyePulse()
        assertFalse(pulse.isElevated())
        pulse.step(0.016f, playing = true, sample = ReactiveAudioSample(0.5f, 0.5f, 0.6f, live = true))
        assertTrue(pulse.isElevated())
        pulse.reset()
        assertFalse(pulse.isElevated())
    }
}
