package music.tune.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewIssuesTest {
    @Test
    fun downloadRetryPolicyCapsNotFoundAndGeneralErrors() {
        val (a1, ex1) = DownloadRetryPolicy.nextFailureState(0, MusicError("Трек не найден в других сервисах", 404), null)
        assertEquals(1, a1)
        assertFalse(ex1)

        val (a2, ex2) = DownloadRetryPolicy.nextFailureState(a1, MusicError("Трек не найден в других сервисах", 404), null)
        assertEquals(2, a2)
        assertTrue(ex2)

        val (g1, gex1) = DownloadRetryPolicy.nextFailureState(0, java.io.IOException("timeout"), "timeout")
        val (g2, gex2) = DownloadRetryPolicy.nextFailureState(g1, java.io.IOException("timeout"), "timeout")
        val (g3, gex3) = DownloadRetryPolicy.nextFailureState(g2, java.io.IOException("timeout"), "timeout")
        assertFalse(gex1)
        assertFalse(gex2)
        assertEquals(3, g3)
        assertTrue(gex3)
    }

    @Test
    fun downloadRetryPolicySkipsExhaustedOnAutomaticEnqueue() {
        val track = Track(id = "123", title = "Song")
        val failed = DownloadStatus(track = track, error = "Не найден", attempts = 2, exhausted = true)
        assertTrue(DownloadRetryPolicy.shouldSkipAutomaticEnqueue("123", failed, emptySet()))
        assertTrue(DownloadRetryPolicy.shouldSkipAutomaticEnqueue("456", null, setOf("456")))
        assertFalse(DownloadRetryPolicy.shouldSkipAutomaticEnqueue("789", null, setOf("456")))
    }

    @Test
    fun playerBottomBarConfigParsesDeduplicatesAndPreservesOrder() {
        assertEquals(PlayerBottomBarConfig.defaults, PlayerBottomBarConfig.parse(null))
        assertEquals(PlayerBottomBarConfig.defaults, PlayerBottomBarConfig.parse(""))
        assertEquals(PlayerBottomBarConfig.defaults, PlayerBottomBarConfig.parse("unknown,bogus"))

        val custom = listOf(PlayerBottomAction.PLAYLIST, PlayerBottomAction.LYRICS, PlayerBottomAction.QUEUE)
        val raw = PlayerBottomBarConfig.serialize(custom)
        assertEquals(custom, PlayerBottomBarConfig.parse("$raw,playlist,invalid"))
        assertTrue(PlayerBottomAction.PLAYLIST in PlayerBottomBarConfig.parse("playlist,lyrics"))
    }

    @Test
    fun lockscreenReactionPolicyHandlesAllModesAndContexts() {
        val ownPlaylists = setOf("100:5")
        val fav = LockscreenReactionPolicy.resolve(
            mode = LockscreenReactionPolicy.MODE_SMART,
            contextKind = "playlist",
            contextItem = "100:3",
            contextName = "Мне нравится",
            ownUid = "100",
            ownPlaylistIds = ownPlaylists,
            isTrackLiked = false,
        )
        assertTrue(fav.showLike)
        assertFalse(fav.showDislike)

        val ownList = LockscreenReactionPolicy.resolve(
            mode = LockscreenReactionPolicy.MODE_SMART,
            contextKind = "playlist",
            contextItem = "100:5",
            contextName = "Мой плейлист",
            ownUid = "100",
            ownPlaylistIds = ownPlaylists,
            isTrackLiked = false,
        )
        assertTrue(ownList.showLike)
        assertFalse(ownList.showDislike)

        val wave = LockscreenReactionPolicy.resolve(
            mode = LockscreenReactionPolicy.MODE_SMART,
            contextKind = "radio",
            contextItem = "user:onyourwave",
            contextName = "Моя волна",
            ownUid = "100",
            ownPlaylistIds = ownPlaylists,
            isTrackLiked = false,
        )
        assertTrue(wave.showLike)
        assertTrue(wave.showDislike)

        val likedInWave = LockscreenReactionPolicy.resolve(
            mode = LockscreenReactionPolicy.MODE_SMART,
            contextKind = "radio",
            contextItem = "user:onyourwave",
            contextName = "Моя волна",
            ownUid = "100",
            ownPlaylistIds = ownPlaylists,
            isTrackLiked = true,
        )
        assertTrue(likedInWave.showLike)
        assertFalse(likedInWave.showDislike)

        val none = LockscreenReactionPolicy.resolve(
            mode = LockscreenReactionPolicy.MODE_NONE,
            contextKind = "radio",
            contextItem = null,
            contextName = "Моя волна",
            ownUid = "100",
            ownPlaylistIds = ownPlaylists,
            isTrackLiked = false,
        )
        assertFalse(none.showLike)
        assertFalse(none.showDislike)

        val forcedBoth = LockscreenReactionPolicy.resolve(
            mode = LockscreenReactionPolicy.MODE_BOTH,
            contextKind = "playlist",
            contextItem = "100:3",
            contextName = "Мне нравится",
            ownUid = "100",
            ownPlaylistIds = ownPlaylists,
            isTrackLiked = true,
        )
        assertTrue(forcedBoth.showLike)
        assertTrue(forcedBoth.showDislike)
    }

    @Test
    fun trackVideoUriNormalizesAndRoundTrips() {
        assertEquals("https://cdn.example.com/v.mp4", normalizeVideoUri("//cdn.example.com/v.mp4"))
        assertEquals("https://cdn.example.com/v.mp4", normalizeVideoUri("http://cdn.example.com/v.mp4"))
        assertEquals("https://cdn.example.com/v.mp4", normalizeVideoUri("https://cdn.example.com/v.mp4"))
        assertNull(normalizeVideoUri("   "))

        val json = JSONObject()
            .put("id", "42")
            .put("title", "Canvas Track")
            .put("backgroundVideoUri", "//video.yandex.net/clip.mp4")
        val parsed = Track.parse(json)
        assertNotNull(parsed)
        assertEquals("https://video.yandex.net/clip.mp4", parsed?.backgroundVideo)

        val restored = Track.parse(parsed!!.stored())
        assertEquals("https://video.yandex.net/clip.mp4", restored?.backgroundVideo)
    }

    @Test
    fun embeddedCoverUriSkipsRemoteCoverUrl() {
        assertNull(coverUrl("tune-embedded:12345", 400))
        assertNull(coverUrl("tune-cover:abc", 400))
        assertEquals("https://avatars.yandex.net/get-music-content/1/200x200", coverUrl("avatars.yandex.net/get-music-content/1/%%", 200))
    }

    @Test
    fun customIconMathClampsAndQuantizes() {
        assertEquals(0.62f, CustomIconMath.clampScale(0.2f), 0.0001f)
        assertEquals(1.0f, CustomIconMath.clampScale(1.5f), 0.0001f)
        assertEquals(0.25f, CustomIconMath.clampCropCenter(0.05f, 0.25f), 0.0001f)
        assertEquals(0.75f, CustomIconMath.clampCropCenter(0.99f, 0.25f), 0.0001f)

        val pixels = IntArray(16) { 0xffd97706.toInt() }
        val palette = CustomIconMath.quantizePalette(pixels)
        assertFalse(palette.isLightImage)
    }

    @Test
    fun lockscreenShortLabelsAndBuiltinIconsAreConsistent() {
        assertEquals("Умно", LockscreenReactionPolicy.shortLabel(LockscreenReactionPolicy.MODE_SMART))
        assertEquals("Только лайк", LockscreenReactionPolicy.shortLabel(LockscreenReactionPolicy.MODE_LIKE_ONLY))
        assertEquals("Лайк и дизлайк", LockscreenReactionPolicy.shortLabel(LockscreenReactionPolicy.MODE_BOTH))
        assertEquals("Выкл.", LockscreenReactionPolicy.shortLabel(LockscreenReactionPolicy.MODE_NONE))

        assertEquals(7, BuiltinAppIcon.entries.size)
        assertEquals(BuiltinAppIcon.entries.size, BuiltinAppIcon.entries.map { it.id }.distinct().size)
        assertEquals(BuiltinAppIcon.entries.size, BuiltinAppIcon.entries.map { it.aliasClass }.distinct().size)
        assertTrue(BuiltinAppIcon.entries.any { it.id == "bars" })
        assertTrue(BuiltinAppIcon.entries.any { it.id == "dark_bars" })
        assertEquals("Без цензуры", BuiltinAppIcon.REBEL.title)
    }
}
