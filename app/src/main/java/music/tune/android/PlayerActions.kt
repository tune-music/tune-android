package music.tune.android

import android.content.SharedPreferences

internal enum class PlayerBottomAction(
    val id: String,
    val label: String,
    val symbol: Symbol,
) {
    LYRICS("lyrics", "Текст песни", Symbol.LYRICS),
    OUTPUT("output", "Устройство вывода", Symbol.OUTPUT),
    SOUND("sound", "Эквалайзер и звук", Symbol.SETTINGS),
    SLEEP("sleep", "Таймер сна", Symbol.MOON),
    DOWNLOAD("download", "Скачать трек", Symbol.DOWNLOAD_CIRCLE),
    QUEUE("queue", "Очередь", Symbol.QUEUE),
    PLAYLIST("playlist", "Добавить в плейлист", Symbol.PLAYLIST_ADD),
    SHARE("share", "Поделиться", Symbol.SHARE),
    SPEED("speed", "Скорость воспроизведения", Symbol.CLOCK),
    QUALITY("quality", "Качество звука", Symbol.WAVE),
    LIKE("like", "Мне нравится", Symbol.HEART),
    DISLIKE("dislike", "Не нравится", Symbol.THUMB_DOWN),
    VARIANTS("variants", "Другие источники", Symbol.LINK),
    COPY("copy", "Скопировать название", Symbol.COPY),
}

internal object PlayerBottomBarConfig {
    const val PREF_KEY = "playerBottomActions"

    val defaults: List<PlayerBottomAction> = listOf(
        PlayerBottomAction.LYRICS,
        PlayerBottomAction.OUTPUT,
        PlayerBottomAction.SOUND,
        PlayerBottomAction.SLEEP,
        PlayerBottomAction.DOWNLOAD,
        PlayerBottomAction.QUEUE,
    )

    private val byId = PlayerBottomAction.entries.associateBy { it.id }

    fun parse(raw: String?): List<PlayerBottomAction> {
        if (raw.isNullOrBlank()) return defaults
        val parsed = LinkedHashSet<PlayerBottomAction>()
        raw.split(',').forEach { token ->
            val action = byId[token.trim()]
            if (action != null) parsed.add(action)
        }
        return if (parsed.isEmpty()) defaults else parsed.toList()
    }

    fun serialize(actions: List<PlayerBottomAction>): String {
        val cleaned = actions.distinct()
        return (if (cleaned.isEmpty()) defaults else cleaned).joinToString(",") { it.id }
    }

    fun load(prefs: SharedPreferences): List<PlayerBottomAction> =
        parse(prefs.getString(PREF_KEY, null))

    fun save(prefs: SharedPreferences, actions: List<PlayerBottomAction>) {
        prefs.edit().putString(PREF_KEY, serialize(actions)).apply()
    }
}

internal data class ReactionVisibility(
    val showLike: Boolean,
    val showDislike: Boolean,
)

internal object LockscreenReactionPolicy {
    const val PREF_KEY = "lockscreenReactions"
    const val MODE_SMART = "smart"
    const val MODE_LIKE_ONLY = "like_only"
    const val MODE_BOTH = "both"
    const val MODE_NONE = "none"

    val options: List<Pair<String, String>> = listOf(
        MODE_SMART to "Умно (без дизлайка в своём)",
        MODE_LIKE_ONLY to "Только «Мне нравится»",
        MODE_BOTH to "Лайк и дизлайк",
        MODE_NONE to "Без реакций",
    )

    fun shortLabel(mode: String?): String = when (mode) {
        MODE_LIKE_ONLY -> "Только лайк"
        MODE_BOTH -> "Лайк и дизлайк"
        MODE_NONE -> "Выкл."
        else -> "Умно"
    }

    fun isOwnContext(
        contextKind: String,
        contextItem: String?,
        contextName: String,
        ownUid: String?,
        ownPlaylistIds: Set<String> = emptySet(),
    ): Boolean {
        if (contextName == "Мне нравится" || contextName == "Скачанные треки") return true
        if (contextKind == "playlist") {
            val item = contextItem.orEmpty()
            if (ownUid != null && (item == "$ownUid:3" || item.startsWith("$ownUid:"))) return true
            if (item.isNotEmpty() && item in ownPlaylistIds) return true
        }
        return false
    }

    fun resolve(
        mode: String?,
        contextKind: String,
        contextItem: String?,
        contextName: String,
        ownUid: String?,
        ownPlaylistIds: Set<String>,
        isTrackLiked: Boolean,
    ): ReactionVisibility = when (mode) {
        MODE_NONE -> ReactionVisibility(showLike = false, showDislike = false)
        MODE_LIKE_ONLY -> ReactionVisibility(showLike = true, showDislike = false)
        MODE_BOTH -> ReactionVisibility(showLike = true, showDislike = true)
        else -> {
            val own = isOwnContext(contextKind, contextItem, contextName, ownUid, ownPlaylistIds)
            ReactionVisibility(showLike = true, showDislike = !own && !isTrackLiked)
        }
    }
}
