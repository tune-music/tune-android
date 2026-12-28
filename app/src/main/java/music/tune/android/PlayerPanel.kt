package music.tune.android

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ShapeDrawable
import android.media.MediaRouter2
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.Player
import androidx.media3.session.SessionCommand
import androidx.core.animation.doOnEnd
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

internal object PlayerCoverVisibility {
    fun targetAlpha(showingLyrics: Boolean, videoBackdropActive: Boolean, horizontalDragging: Boolean): Float =
        if (showingLyrics || (videoBackdropActive && !horizontalDragging)) 0f else 1f
}

internal class PlayerPanel(private val activity: MainActivity) {
    private val ui = TuneUi(activity)
    private val store = activity.store
    private val player get() = activity.controller
    private val source = ui.line("", 14, bold = true).apply { gravity = Gravity.CENTER }
    private val sourceKind = ui.line("", 11, Palette.muted, bold = true).apply {
        gravity = Gravity.CENTER
        letterSpacing = .09f
    }
    private val title = TrackTitle(ui, 22, onDark = true)
    private val artist = ui.line("", 17, Palette.muted)
    private var topTone = Palette.lifted
    private var toneAnimator: ValueAnimator? = null
    private val backdrop = SmoothGradientDrawable(Palette.lifted, 0xff0d0d0d.toInt())
    private val backdropView = View(activity).apply { background = backdrop }
    private var viewReady = false
    private val art = CoverTrackPager(ui) { tone -> animateTone(tone) }
    private val lyricBody = ui.column()
    private val lyricScroll = LyricsScroll().apply {
        clipChildren = true
        clipToPadding = true
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        isNestedScrollingEnabled = true
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(lyricBody, ViewGroup.LayoutParams(-1, -2))
    }
    private val lyricStatus = FrameLayout(activity)
    private val lyricPane = FrameLayout(activity).apply {
        clipChildren = true
        clipToPadding = true
        visibility = View.GONE
        alpha = 0f
        addView(lyricScroll, FrameLayout.LayoutParams(-1, -1))
        addView(lyricStatus, FrameLayout.LayoutParams(-1, -1))
    }
    private val elapsed = ui.text("0:00", 12, Palette.muted).apply { fontFeatureSettings = "tnum" }
    private var showRemaining = store.preferences.getBoolean("playerRemainingTime", false)
    private val duration = ui.text("0:00", 12, Palette.muted).apply {
        fontFeatureSettings = "tnum"
        setPadding(ui.dp(6), ui.dp(2), 0, ui.dp(2))
        setOnClickListener {
            showRemaining = !showRemaining
            store.preferences.edit().putBoolean("playerRemainingTime", showRemaining).apply()
            progress()
        }
    }
    private val seekLayers = LayerDrawable(arrayOf(
        ui.shape(0x38ffffff, 10),
        ClipDrawable(ui.shape(0x26ffffff, 10), Gravity.START, ClipDrawable.HORIZONTAL),
        ClipDrawable(ui.shape(Palette.text, 10), Gravity.START, ClipDrawable.HORIZONTAL),
    )).apply {
        setId(0, android.R.id.background)
        setId(1, android.R.id.secondaryProgress)
        setId(2, android.R.id.progress)
        val thin = ui.dp(5)
        for (index in 0..2) {
            setLayerHeight(index, thin)
            setLayerGravity(index, Gravity.CENTER_VERTICAL)
        }
    }
    private var seekThicknessAnimator: ValueAnimator? = null
    private val seek = SeekBar(activity).apply {
        max = 1000
        progressDrawable = seekLayers
        thumb = ShapeDrawable().apply {
            intrinsicWidth = 0
            intrinsicHeight = 0
            paint.color = Color.TRANSPARENT
        }
        thumbOffset = 0
        contentDescription = "Позиция трека"
        setPadding(0, 0, 0, 0)
        splitTrack = false
    }
    private val bufferRing = BufferRingView(activity)
    private val toggle = ui.icon(Symbol.PLAY, "Воспроизвести", Palette.background, activity::toggle).apply {
        background = ui.touch(Palette.text, 40)
        iconSize = 30
    }
    private val shuffle = ui.icon(Symbol.SHUFFLE, "Перемешать") { player?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } }
    private val repeat = ui.icon(Symbol.REPEAT, "Повтор") {
        player?.let { it.repeatMode = (it.repeatMode + 1) % 3 }
    }
    private val like = ui.icon(Symbol.HEART, "Мне нравится") { activity.currentTrack()?.let { activity.rate(it) } }
    private val dislike = ui.icon(Symbol.THUMB_DOWN, "Не нравится") { activity.currentTrack()?.let { activity.rate(it, true) } }
    private val lyricButton = ui.icon(Symbol.LYRICS, "Текст песни", click = ::toggleLyrics)
    private val download = ui.icon(Symbol.DOWNLOAD_CIRCLE, "Скачать трек", click = ::toggleDownload).apply { iconSize = 21 }
    private val downloadRing = ProgressRingView(activity, 0x38ffffff, Palette.accent).apply { visibility = View.GONE }
    private val downloadSlot = FrameLayout(activity).apply {
        addView(download, FrameLayout.LayoutParams(-1, -1))
        addView(downloadRing, FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER))
    }
    private val statusRow = ui.row().apply {
        gravity = Gravity.CENTER
    }
    private var lastStatusSignature: String? = null
    private val soundButton = ui.icon(Symbol.SETTINGS, "Настройки звука", click = ::showSound)
    private val sleepButton = ui.icon(Symbol.MOON, "Таймер сна", click = ::sleepTimer)
    private val outputButton = ui.icon(Symbol.OUTPUT, "Устройство вывода", click = ::output)
    private val queueButton = ui.icon(Symbol.QUEUE, "Очередь", click = ::showQueue)
    private val playlistButton = ui.icon(Symbol.PLAYLIST_ADD, "Добавить в плейлист") {
        activity.currentTrack()?.let { activity.pickPlaylist(listOf(it)) }
    }
    private val shareButton = ui.icon(Symbol.SHARE, "Поделиться") {
        activity.currentTrack()?.let { activity.share(it.url) }
    }
    private val speedButton = ui.icon(Symbol.CLOCK, "Скорость воспроизведения", click = ::pickSpeed)
    private val qualityButton = ui.icon(Symbol.WAVE, "Качество звука", click = ::pickQuality)
    private val bottomLikeButton = ui.icon(Symbol.HEART, "Мне нравится") {
        activity.currentTrack()?.let { activity.rate(it) }
    }
    private val bottomDislikeButton = ui.icon(Symbol.THUMB_DOWN, "Не нравится") {
        activity.currentTrack()?.let { activity.rate(it, true) }
    }
    private val variantsButton = ui.icon(Symbol.LINK, "Другие источники") {
        activity.currentTrack()?.let { activity.showExternalVariants(it) }
    }
    private val copyButton = ui.icon(Symbol.COPY, "Скопировать название") {
        activity.currentTrack()?.let { activity.copyTrackTitle(it) }
    }
    private val bottomBarSlot = FrameLayout(activity)
    private var lastBottomActions: List<PlayerBottomAction> = emptyList()
    private var panelOpened = false
    private var activityActive = true
    private var videoBackdropActive = false
    private var horizontalDragging = false
    private var videoLookupJob: Job? = null
    private var videoLookupTrackId: String? = null
    private val themeBackdrop = ThemeBackdropView(activity, activity.playbackMotion)
    private var playerThemeActive = false
    private var playerThemeOverridesVideo = false
    private val videoBackdrop = PlayerVideoBackdrop(
        activity,
        { player?.currentPosition?.coerceAtLeast(0L) ?: 0L },
    ) { visible ->
        videoBackdropActive = visible
        syncThemeBackdropActive()
        syncBackdropCrossfade()
        syncCoverOpacity()
    }
    private var dragging = false
    private var dialog: Dialog? = null
    private var lyricJob: Job? = null
    private var showingLyrics = false
    private var lyricMotion: AnimatorSet? = null
    private var scrollAnimator: ValueAnimator? = null
    private var scrollTargetY = -1
    private var lyrics: List<LyricsLine> = emptyList()
    private var lyricRows: List<TextView> = emptyList()
    private var timedLyrics = false
    private var activeLine = -1
    private var lastAnchor = -1
    private var recenterLyrics = false
    private var queueAdapter: BaseAdapter? = null
    private var currentId: String? = null

    private val toolbar = ui.row().apply {
        clipChildren = false
        clipToPadding = false
        addView(ui.glassCircleIcon(Symbol.DOWN, "Свернуть плеер", sizeDp = 44, iconDp = 18) { activity.closePlayer(animate = true) },
            LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
        addView(ui.column().apply {
            gravity = Gravity.CENTER
            addView(sourceKind)
            addView(ui.space(3))
            addView(source)
        }, ui.weight())
        addView(ui.glassCircleIcon(Symbol.MORE, "Ещё", sizeDp = 44, iconDp = 18) { showTrackActions() },
            LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
    }

    private val layout = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
        val body = ui.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, 0, 0, ui.dp(12))
        }
        val config = activity.resources.configuration
        val size = minOf(config.screenWidthDp - 48, (config.screenHeightDp * .44f).toInt(), 540).coerceAtLeast(140)
        lyricPane.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), ui.dp(10))
        body.addView(FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
            minimumHeight = ui.dp(size + 32)
            art.setCoverSize(ui.dp(size))
            addView(art, FrameLayout.LayoutParams(-1, -1))
            addView(lyricPane, FrameLayout.LayoutParams(-1, -1))
        }, LinearLayout.LayoutParams(-1, ui.dp(size + 32), 1f))
        val controls = ui.column().apply {
            clipChildren = false
            setPadding(ui.dp(24), 0, ui.dp(24), 0)
        }
        controls.addView(ui.row().apply {
            addView(ui.column().apply {
                val copyTitle: (View) -> Boolean = { view ->
                    activity.currentTrack()?.let { track ->
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        activity.copyTrackTitle(track)
                    }
                    true
                }
                addView(title.apply {
                    label.setOnClickListener { activity.currentTrack()?.let(activity::openTrackAlbum) }
                    label.setOnLongClickListener(copyTitle)
                }, ui.full())
                addView(ui.space(6))
                addView(artist.apply {
                    setOnClickListener { activity.currentTrack()?.let(activity::openTrackArtist) }
                    setOnLongClickListener(copyTitle)
                })
            }, ui.weight())
            addView(dislike)
            addView(like)
        }, ui.full())
        controls.addView(ui.space(14))
        controls.addView(seek, ui.full(28))
        controls.addView(FrameLayout(activity).apply {
            addView(elapsed, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
            addView(statusRow, FrameLayout.LayoutParams(-2, ui.dp(20), Gravity.CENTER))
            addView(duration, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        }, ui.full(22))
        controls.addView(ui.space(7))
        controls.addView(ui.row().apply {
            clipChildren = false
            addView(shuffle)
            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(skip(Symbol.PREVIOUS, "Предыдущий", -5_000, activity::previous))
            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(FrameLayout(activity).apply {
                clipChildren = false
                addView(bufferRing, FrameLayout.LayoutParams(ui.dp(90), ui.dp(90), Gravity.CENTER))
                addView(toggle, FrameLayout.LayoutParams(ui.dp(76), ui.dp(76), Gravity.CENTER))
            }, LinearLayout.LayoutParams(ui.dp(90), ui.dp(90)))
            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(skip(Symbol.NEXT, "Следующий", 5_000, activity::next))
            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(repeat)
        }, ui.full(90))
        controls.addView(ui.space(11))
        controls.addView(bottomBarSlot, ui.full(44))
        rebuildBottomBar()
        body.addView(controls, ui.full())
        addView(body, ViewGroup.LayoutParams(-1, -2))
    }

    private val container = ui.column().apply {
        clipChildren = false
        clipToPadding = false
        toolbar.setPadding(ui.dp(24), 0, ui.dp(24), 0)
        setPadding(0, ui.dp(8), 0, 0)
        addView(toolbar, ui.full(44))
        addView(layout, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    val view: FrameLayout = PlayerSurface().apply {
        setBackgroundColor(0xff0d0d0d.toInt())
        isClickable = true
        addView(backdropView, FrameLayout.LayoutParams(-1, -1))
        addView(themeBackdrop, FrameLayout.LayoutParams(-1, -1))
        addView(videoBackdrop.view, FrameLayout.LayoutParams(-1, -1))
        addView(container, FrameLayout.LayoutParams(-1, -1))
    }.also {
        viewReady = true
        updateTheme()
    }

    fun applyInsets(bars: Insets) {
        container.setPadding(bars.left, ui.dp(8) + bars.top, bars.right, bars.bottom)
    }

    private fun animateTone(target: Int) {
        if (topTone == target) return
        toneAnimator?.cancel()
        if (!viewReady || !ValueAnimator.areAnimatorsEnabled() || !view.isAttachedToWindow) {
            topTone = target
            backdrop.setColors(target, 0xff0d0d0d.toInt())
            return
        }
        val start = topTone
        toneAnimator = ValueAnimator.ofArgb(start, target).apply {
            duration = 400
            addUpdateListener {
                topTone = it.animatedValue as Int
                backdrop.setColors(topTone, 0xff0d0d0d.toInt())
            }
            start()
        }
    }

    private fun animateSeekThickness(thick: Boolean) {
        val target = ui.dp(if (thick) 10 else 5)
        val current = seekLayers.getLayerHeight(0)
        if (current == target) return
        seekThicknessAnimator?.cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            for (index in 0..2) seekLayers.setLayerHeight(index, target)
            seek.invalidate()
            return
        }
        seekThicknessAnimator = ValueAnimator.ofInt(current, target).apply {
            duration = 150
            addUpdateListener { anim ->
                val h = anim.animatedValue as Int
                for (index in 0..2) seekLayers.setLayerHeight(index, h)
                seekLayers.invalidateSelf()
                seek.invalidate()
            }
            start()
        }
    }

    init {
        lyricScroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                lyricScroll.setFadingEdgeLength((lyricScroll.height * .16f).toInt())
                if (lyricRows.isNotEmpty()) {
                    padLyrics()
                    lastAnchor = -1
                    lyricScroll.post(::progress)
                }
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
                animateSeekThickness(true)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                val length = effectiveDurationMs()
                if (length > 0) {
                    val target = length * bar.progress / 1000
                    player?.seekTo(target)
                    videoBackdrop.syncToAudio(target, currentSpeed(), force = true)
                }
                dragging = false
                animateSeekThickness(false)
            }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val length = effectiveDurationMs()
                if (length > 0) {
                    val position = length * progress / 1000
                    elapsed.text = timeLabel(position)
                    if (showRemaining) {
                        duration.text = "-${timeLabel((length - position).coerceAtLeast(0))}"
                    }
                    if (!dragging) {
                        player?.seekTo(position)
                        videoBackdrop.syncToAudio(position, currentSpeed(), force = true)
                    }
                }
            }
        })
    }

    fun update() {
        val track = activity.currentTrack() ?: return
        val player = player ?: return
        if (currentId != track.id) {
            currentId = track.id
            if (showingLyrics) loadLyrics(track)
        }
        val context = QueueItems.context(player.currentMediaItem)
        sourceKind.text = when (context.kind) {
            "radio" -> "ИГРАЕТ ВОЛНА"
            "album" -> if (track.isPodcastEpisode) "ИГРАЕТ ПОДКАСТ" else "ИГРАЕТ АЛЬБОМ"
            "playlist" -> "ИГРАЕТ ПЛЕЙЛИСТ"
            "artist" -> "ИГРАЕТ ИСПОЛНИТЕЛЬ"
            else -> "ИГРАЕТ"
        }
        source.text = context.name
        source.visibility = if (context.name.isBlank()) View.GONE else View.VISIBLE
        title.bind(track)
        artist.text = track.artistText
        fun neighbor(index: Int) = if (index in 0 until player.mediaItemCount && index != player.currentMediaItemIndex)
            QueueItems.track(player.getMediaItemAt(index)) else null
        val playing = player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
        themeBackdrop.setPlaying(playing)
        bufferRing.buffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
        art.bind(neighbor(player.previousMediaItemIndex), track, neighbor(player.nextMediaItemIndex), playing)
        activity.setIcon(toggle, if (playing) Symbol.PAUSE else Symbol.PLAY, if (playing) "Пауза" else "Воспроизвести", Palette.background)
        val liked = track.id in store.likes.value
        activity.setIcon(like, if (liked) Symbol.HEART_FILLED else Symbol.HEART,
            if (liked) "Убрать из «Мне нравится»" else "Мне нравится", if (liked) Palette.accent else Palette.text)
        val disliked = track.id in store.dislikes.value
        activity.setIcon(dislike, if (disliked) Symbol.THUMB_DOWN_FILLED else Symbol.THUMB_DOWN,
            if (disliked) "Снять дизлайк" else "Не нравится", if (disliked) Palette.accent else Palette.text)
        shuffle.isEnabled = context.wave == null
        shuffle.alpha = if (shuffle.isEnabled) 1f else .35f
        activity.setIcon(shuffle, Symbol.SHUFFLE, if (player.shuffleModeEnabled) "Выключить перемешивание" else "Перемешать",
            if (player.shuffleModeEnabled) Palette.accent else Palette.muted)
        val mode = player.repeatMode
        activity.setIcon(repeat, if (mode == Player.REPEAT_MODE_ONE) Symbol.REPEAT_ONE else Symbol.REPEAT,
            when (mode) { Player.REPEAT_MODE_ONE -> "Повтор трека"; Player.REPEAT_MODE_ALL -> "Повтор очереди"; else -> "Повтор выключен" },
            if (mode == Player.REPEAT_MODE_OFF) Palette.muted else Palette.accent)
        updateDownload()
        updateSoundButton()
        updateSleepButton()
        updateBottomBarStates()
        updateStatusIcons()
        syncVideoBackdrop()
        queueAdapter?.notifyDataSetChanged()
        progress()
    }

    fun refreshBottomBar() {
        rebuildBottomBar()
        updateBottomBarStates()
    }

    private fun syncThemeBackdropActive() {
        themeBackdrop.setActive(panelOpened && activityActive && !videoBackdropActive)
    }

    fun onOpened() {
        panelOpened = true
        syncThemeBackdropActive()
        syncVideoBackdrop()
    }

    fun onClosed() {
        panelOpened = false
        syncThemeBackdropActive()
        syncVideoBackdrop()
    }

    fun onActivityResume() {
        activityActive = true
        syncThemeBackdropActive()
        syncVideoBackdrop()
    }

    fun onActivityPause() {
        activityActive = false
        syncThemeBackdropActive()
        syncVideoBackdrop()
    }

    fun updateVideoSetting() {
        syncVideoBackdrop()
    }

    fun updateTheme(state: AppThemeState = ThemeStore.state.value) {
        val resolved = state.resolve(ThemePage.PLAYER)
        playerThemeActive = resolved.active
        playerThemeOverridesVideo = resolved.active && resolved.config.overrideVideoCover
        themeBackdrop.bind(resolved)
        themeBackdrop.setExtraDim(if (showingLyrics) 0.28f else 0f, animate = false)
        syncThemeBackdropActive()
        val p = player
        val playing = p != null && (p.isPlaying || (p.playWhenReady && p.playbackState == Player.STATE_BUFFERING))
        themeBackdrop.setPlaying(playing)
        syncBackdropCrossfade()
        syncVideoBackdrop()
    }

    fun release() {
        videoLookupJob?.cancel()
        videoLookupJob = null
        videoLookupTrackId = null
        dismiss()
        themeBackdrop.release()
        videoBackdrop.release()
    }

    private fun bottomActionView(action: PlayerBottomAction): View = when (action) {
        PlayerBottomAction.LYRICS -> lyricButton
        PlayerBottomAction.OUTPUT -> outputButton
        PlayerBottomAction.SOUND -> soundButton
        PlayerBottomAction.SLEEP -> sleepButton
        PlayerBottomAction.DOWNLOAD -> downloadSlot
        PlayerBottomAction.QUEUE -> queueButton
        PlayerBottomAction.PLAYLIST -> playlistButton
        PlayerBottomAction.SHARE -> shareButton
        PlayerBottomAction.SPEED -> speedButton
        PlayerBottomAction.QUALITY -> qualityButton
        PlayerBottomAction.LIKE -> bottomLikeButton
        PlayerBottomAction.DISLIKE -> bottomDislikeButton
        PlayerBottomAction.VARIANTS -> variantsButton
        PlayerBottomAction.COPY -> copyButton
    }

    private fun rebuildBottomBar() {
        val actions = PlayerBottomBarConfig.load(store.preferences)
        if (actions == lastBottomActions && bottomBarSlot.childCount > 0) return
        lastBottomActions = actions
        (bottomBarSlot.getChildAt(0) as? ViewGroup)?.let { old ->
            if (old is HorizontalScrollView) (old.getChildAt(0) as? ViewGroup)?.removeAllViews()
            else old.removeAllViews()
        }
        bottomBarSlot.removeAllViews()
        val row = ui.row()
        if (actions.size <= 6) {
            actions.forEach { action ->
                val item = bottomActionView(action)
                (item.parent as? ViewGroup)?.removeView(item)
                (item as? IconView)?.iconSize = 21
                row.addView(item, LinearLayout.LayoutParams(0, ui.dp(44), 1f))
            }
            bottomBarSlot.addView(row, FrameLayout.LayoutParams(-1, ui.dp(44)))
        } else {
            val scroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(ui.dp(24))
                overScrollMode = View.OVER_SCROLL_NEVER
            }
            actions.forEachIndexed { idx, action ->
                val item = bottomActionView(action)
                (item.parent as? ViewGroup)?.removeView(item)
                (item as? IconView)?.iconSize = 21
                row.addView(item, LinearLayout.LayoutParams(ui.dp(46), ui.dp(44)).apply {
                    if (idx < actions.lastIndex) marginEnd = ui.dp(6)
                })
            }
            scroll.addView(row, FrameLayout.LayoutParams(-2, ui.dp(44)))
            bottomBarSlot.addView(scroll, FrameLayout.LayoutParams(-1, ui.dp(44)))
        }
    }

    private fun updateBottomBarStates() {
        rebuildBottomBar()
        val track = activity.currentTrack() ?: return
        val liked = track.id in store.likes.value
        activity.setIcon(bottomLikeButton, if (liked) Symbol.HEART_FILLED else Symbol.HEART,
            if (liked) "Убрать из «Мне нравится»" else "Мне нравится", if (liked) Palette.accent else Palette.text)
        val disliked = track.id in store.dislikes.value
        activity.setIcon(bottomDislikeButton, if (disliked) Symbol.THUMB_DOWN_FILLED else Symbol.THUMB_DOWN,
            if (disliked) "Снять дизлайк" else "Не нравится", if (disliked) Palette.accent else Palette.text)
        val speed = store.preferences.getFloat("speed", 1f).coerceIn(.5f, 2f)
        val speedActive = abs(speed - 1f) > 0.001f
        activity.setIcon(speedButton, Symbol.CLOCK, "Скорость воспроизведения",
            if (speedActive) Palette.accent else 0xd9ffffff.toInt())
        speedButton.background = if (speedActive) ui.touch(0x24ffffff, 22) else ui.touch()
        val canVariants = (store.externalFallbackEnabled && !store.offline && !store.versions.isSyntheticTrackId(track.id)) ||
            store.files.hasPinnedExternal(track) || store.externalAudio.hasPinnedVariant(track.id)
        variantsButton.isEnabled = canVariants
        variantsButton.alpha = if (canVariants) 1f else .35f
        val activeSource = store.externalAudio.activeSources.value[track.id] != null
        activity.setIcon(variantsButton, Symbol.LINK, "Другие источники",
            if (activeSource) Palette.accent else 0xd9ffffff.toInt())
    }

    private fun currentSpeed() = store.preferences.getFloat("speed", 1f).coerceIn(.5f, 2f)

    private fun syncVideoBackdrop() {
        val track = activity.currentTrack()
        val p = player
        val enabled = store.preferences.getBoolean("playerVideoBackground", true) && !playerThemeOverridesVideo
        val playing = p != null && (p.isPlaying || (p.playWhenReady && p.playbackState == Player.STATE_BUFFERING))
        videoBackdrop.bind(
            videoUrl = resolveVideoUrl(track, enabled),
            enabled = enabled,
            audioPlaying = playing,
            panelVisible = panelOpened && activityActive,
            lyricsOpen = showingLyrics,
            offline = store.offline,
            playbackSpeed = currentSpeed(),
        )
    }

    private fun syncBackdropCrossfade() {
        val target = if (videoBackdropActive || playerThemeActive) 0f else 1f
        if (backdropView.alpha == target) return
        backdropView.animate().cancel()
        if (ValueAnimator.areAnimatorsEnabled()) {
            backdropView.animate().alpha(target).setDuration(if (videoBackdropActive) 300L else 200L).start()
        } else {
            backdropView.alpha = target
        }
    }

    private fun resolveVideoUrl(track: Track?, enabled: Boolean): String? {
        if (track == null) return null
        if (!track.backgroundVideo.isNullOrBlank()) return track.backgroundVideo
        synchronized(resolvedVideoCache) {
            if (resolvedVideoCache.containsKey(track.id)) return resolvedVideoCache[track.id]
        }
        if (enabled && panelOpened && activityActive && !store.offline && !track.uploaded &&
            !store.versions.isSyntheticTrackId(track.id) && videoLookupTrackId != track.id) {
            videoLookupJob?.cancel()
            videoLookupTrackId = track.id
            val trackId = track.id
            videoLookupJob = activity.lifecycleScope.launch {
                try {
                    val resolved = optional { store.online { tracks(listOf(trackId)) } }?.firstOrNull()?.backgroundVideo
                    synchronized(resolvedVideoCache) { resolvedVideoCache[trackId] = resolved }
                    if (activity.currentTrack()?.id == trackId && resolved != null) {
                        syncVideoBackdrop()
                    }
                } finally {
                    if (videoLookupTrackId == trackId) videoLookupTrackId = null
                }
            }
        }
        return null
    }

    private fun targetCoverAlpha(): Float =
        PlayerCoverVisibility.targetAlpha(showingLyrics, videoBackdropActive, horizontalDragging)

    private fun syncCoverOpacity() {
        val target = targetCoverAlpha()
        if (lyricMotion?.isRunning == true) {
            if (target == 0f && !showingLyrics) {
                val motion = lyricMotion
                lyricMotion = null
                motion?.cancel()
                finishLyricsTransition()
            }
            return
        }
        if (art.alpha == target) return
        art.animate().cancel()
        if (ValueAnimator.areAnimatorsEnabled()) {
            art.animate().alpha(target).setDuration(260).start()
        } else {
            art.alpha = target
        }
    }

    fun updateDownload() {
        val track = activity.currentTrack() ?: return
        val saved = store.files.has(track)
        val loading = store.files.status.value[track.id]
        val percent = loading?.percent
        if (!saved && percent != null) {
            download.visibility = View.INVISIBLE
            download.isEnabled = false
            downloadRing.visibility = View.VISIBLE
            downloadRing.progress = percent / 100f
            downloadSlot.contentDescription = "Скачивается: $percent%"
            downloadSlot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        } else {
            downloadRing.visibility = View.GONE
            download.visibility = View.VISIBLE
            download.isEnabled = true
            downloadSlot.contentDescription = null
            downloadSlot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            activity.setIcon(download, if (saved) Symbol.CHECK_CIRCLE else Symbol.DOWNLOAD_CIRCLE,
                if (saved) "Удалить загрузку" else "Скачать трек",
                if (saved) Palette.accent else Palette.text)
        }
    }

    fun updateSleepButton() {
        val active = store.sleepTimer.value.active
        activity.setIcon(sleepButton, Symbol.MOON,
            if (active) "Таймер сна включён" else "Таймер сна",
            if (active) Palette.accent else 0xd9ffffff.toInt())
        sleepButton.background = if (active) ui.touch(0x24ffffff, 22) else ui.touch()
        updateStatusIcons()
    }

    internal fun updateStatusIcons() {
        val track = activity.currentTrack() ?: return
        val uid = store.profile.value?.uid
        val edition = uid?.let { store.files.selectedVersion(it, track.id) } ?: "auto"
        val isCatalog = uid != null && store.allowsCatalog(uid, track.id) && store.versions.isCatalogTrack(track.id)
        val isFck = uid != null && !isCatalog && store.allowsAlternate(uid, track.id) && store.versions.hasFckAudio(track.id)
        val hasLocal = store.files.hasReplacement(track)
        val hasUncensor = isFck || isCatalog || (!store.versions.hasCatalogLoaded() && track.alternate) || hasLocal
        val uncensored = when (edition) {
            "original" -> false
            "alternate", "local" -> hasUncensor
            else -> hasUncensor
        }
        val canSwitch = track.originalAvailable != false && !track.unavailable
        val soundActive = soundIsAdjusted(store.preferences)
        val speed = store.preferences.getFloat("speed", 1f).coerceIn(.5f, 2f)
        val speedChanged = abs(speed - 1f) > 0.001f
        val sleep = store.sleepTimer.value
        val sleepMinutes = sleep.stopAtMs?.let {
            ceil((it - System.currentTimeMillis()) / 60_000.0).toInt().coerceAtLeast(1)
        }
        val externalSource = store.externalAudio.activeSources.value[track.id]
        val sig = "${track.id}:$hasUncensor:$uncensored:$canSwitch:$hasLocal:${externalSource?.name}:$soundActive:$speed:$sleepMinutes:${sleep.afterTrack}"
        if (sig == lastStatusSignature) return
        lastStatusSignature = sig

        statusRow.removeAllViews()
        if (!hasUncensor && externalSource == null && !soundActive && !sleep.active) return

        val accentBg = ColorUtils.setAlphaComponent(Palette.accent, 46)
        val dimBg = 0x1fffffff
        val dimTint = 0xa6ffffff.toInt()
        fun addPill(symbol: Symbol, text: String?, active: Boolean, enabled: Boolean = true, label: String, click: () -> Unit) {
            val tint = if (active) Palette.accent else dimTint
            val pill = ui.row().apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(7), 0, ui.dp(7), 0)
                background = if (enabled) ui.touch(if (active) accentBg else dimBg, 10)
                else ui.shape(if (active) accentBg else dimBg, 10)
                contentDescription = label
                isEnabled = enabled
                isFocusable = enabled
                if (enabled) pressFeedback(.92f)
                addView(IconView(activity, symbol, tint).apply { iconSize = 11 },
                    LinearLayout.LayoutParams(ui.dp(12), ui.dp(12)))
                if (!text.isNullOrEmpty()) {
                    addView(ui.line(text, 10, tint, bold = true).apply {
                        fontFeatureSettings = "tnum"
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(3) })
                }
                if (enabled) setOnClickListener { click() }
            }
            statusRow.addView(pill, LinearLayout.LayoutParams(-2, ui.dp(20)).apply {
                if (statusRow.childCount > 0) marginStart = ui.dp(6)
            })
        }

        if (hasUncensor) {
            val labelText = when {
                !uncensored -> "Версия Яндекса"
                isCatalog -> "Каталог Tune"
                else -> "Версия без цензуры"
            }
            addPill(
                if (uncensored) Symbol.UNLOCK else Symbol.LOCK,
                null,
                active = uncensored,
                enabled = canSwitch || hasLocal,
                label = labelText,
            ) {
                if (hasLocal) {
                    activity.chooseVersion(track)
                } else {
                    store.files.selectVersion(track, if (uncensored) "original" else "alternate")
                    activity.reloadVersion(track.id)
                    updateStatusIcons()
                }
            }
        }
        externalSource?.let { source ->
            addPill(Symbol.LINK, source.shortName, active = true, label = "Источник: ${source.displayName}") {
                activity.showExternalVariants(track)
            }
        }
        if (soundActive) {
            val speedLabel = if (speedChanged) {
                NumberFormat.getNumberInstance(Locale.forLanguageTag("ru")).apply {
                    maximumFractionDigits = 2
                }.format(speed) + "×"
            } else null
            addPill(Symbol.SETTINGS, speedLabel, active = true, label = "Настройки звука", click = ::showSound)
        }
        if (sleep.active) {
            val sleepLabel = sleepMinutes?.let { "${it}м" } ?: if (sleep.afterTrack) "1" else null
            addPill(Symbol.MOON, sleepLabel, active = true, label = "Таймер сна", click = ::sleepTimer)
        }
    }

    private fun effectiveDurationMs(): Long {
        val playerDuration = player?.duration?.takeIf { it > 0 && it != androidx.media3.common.C.TIME_UNSET }
        if (playerDuration != null) return playerDuration
        val track = activity.currentTrack() ?: return 0L
        return store.files.resolvedDurationMs(track.id)?.takeIf { it > 0L }
            ?: track.duration.takeIf { it > 0L }
            ?: 0L
    }

    fun progress() {
        val player = player ?: return
        val length = effectiveDurationMs()
        val track = activity.currentTrack()
        val uid = store.profile.value?.uid
        val local = uid != null && track != null && (store.files.isPlayingLocal(uid, track.id) ||
            (store.offline && (store.files.has(track) || store.files.hasReplacement(track))))
        val currentPos = player.currentPosition.coerceIn(0, length.coerceAtLeast(0))
        videoBackdrop.syncToAudio(currentPos, currentSpeed(), force = false)
        val total = if (showRemaining && length > 0) "-${timeLabel((length - currentPos).coerceAtLeast(0))}" else timeLabel(length)
        if (!dragging && duration.text != total) duration.text = total
        seek.isEnabled = length > 0 && (player.isCurrentMediaItemSeekable || local)
        if (!dragging) {
            val position = timeLabel(player.currentPosition)
            if (elapsed.text != position) elapsed.text = position
            seek.progress = if (length > 0) (player.currentPosition * 1000 / length).toInt().coerceIn(0, 1000) else 0
            seek.secondaryProgress = when {
                length <= 0 -> 0
                local -> 1000
                else -> (player.bufferedPosition * 1000 / length).toInt().coerceIn(0, 1000)
            }
        }
        if (store.sleepTimer.value.stopAtMs != null) updateStatusIcons()
        if (!showingLyrics || !timedLyrics) return
        val now = player.currentPosition + 250
        val index = lyrics.indexOfLast { it.position?.let { position -> position <= now } == true }
        if (index != activeLine) {
            lyricRows.getOrNull(activeLine)?.let { highlight(it, false) }
            activeLine = index
            lyricRows.getOrNull(index)?.let { highlight(it, true) }
        }
        val anchor = index.coerceAtLeast(0)
        if ((anchor != lastAnchor || recenterLyrics) && !lyricScroll.isManuallyScrolling && lyricScroll.height > 0) {
            val row = lyricRows[anchor]
            if (row.height == 0) return
            val maxScroll = (lyricBody.height - lyricScroll.height).coerceAtLeast(0)
            val y = (row.top - (lyricScroll.height - row.height) / 2).coerceIn(0, maxScroll)
            if (lastAnchor < 0 || !ValueAnimator.areAnimatorsEnabled()) {
                scrollAnimator?.cancel()
                scrollTargetY = y
                lyricScroll.scrollTo(0, y)
            } else {
                animateLyricsScroll(y)
            }
            lastAnchor = anchor
            recenterLyrics = false
        }
    }

    private fun animateLyricsScroll(targetY: Int) {
        if (lyricScroll.scrollY == targetY) return
        if (scrollAnimator?.isRunning == true && scrollTargetY == targetY) return
        scrollAnimator?.cancel()
        scrollTargetY = targetY
        scrollAnimator = ValueAnimator.ofInt(lyricScroll.scrollY, targetY).apply {
            duration = 360
            interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
            addUpdateListener { lyricScroll.scrollTo(0, it.animatedValue as Int) }
            start()
        }
    }

    private fun highlight(row: View, active: Boolean) {
        val alpha = if (active) 1f else .32f
        val scale = if (active) 1f else .96f
        if (row.width > 0) {
            row.pivotX = row.width / 2f
            row.pivotY = row.height / 2f
        }
        row.animate().cancel()
        if (ValueAnimator.areAnimatorsEnabled()) {
            row.animate()
                .alpha(alpha)
                .scaleX(scale)
                .scaleY(scale)
                .setDuration(260)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        } else {
            row.alpha = alpha
            row.scaleX = scale
            row.scaleY = scale
        }
    }

    private fun toggleLyrics() {
        val track = activity.currentTrack() ?: return
        showingLyrics = !showingLyrics
        view.keepScreenOn = showingLyrics
        lyricMotion?.let { motion -> lyricMotion = null; motion.cancel() }
        val artTargetAlpha = targetCoverAlpha()
        val revealArt = artTargetAlpha > 0f
        if (ValueAnimator.areAnimatorsEnabled()) {
            val wasArtHidden = art.visibility != View.VISIBLE || art.alpha <= 0.01f
            val wasLyricsHidden = lyricPane.visibility != View.VISIBLE
            if (revealArt || showingLyrics) {
                art.visibility = View.VISIBLE
            }
            lyricPane.visibility = View.VISIBLE
            if (showingLyrics && wasLyricsHidden) lyricPane.alpha = 0f
            if (revealArt && wasArtHidden) {
                art.alpha = 0f
                art.scaleX = .92f
                art.scaleY = .92f
            }
            lyricMotion = AnimatorSet().apply {
                val anims = mutableListOf(
                    ObjectAnimator.ofFloat(lyricPane, View.ALPHA, if (showingLyrics) 1f else 0f),
                )
                if (revealArt || showingLyrics) {
                    anims += ObjectAnimator.ofFloat(art, View.ALPHA, artTargetAlpha)
                    anims += ObjectAnimator.ofFloat(art, View.SCALE_X, if (revealArt) 1f else .92f)
                    anims += ObjectAnimator.ofFloat(art, View.SCALE_Y, if (revealArt) 1f else .92f)
                }
                playTogether(anims as List<android.animation.Animator>)
                duration = 250
                interpolator = DecelerateInterpolator(1.3f)
                doOnEnd { if (lyricMotion === it) finishLyricsTransition() }
            }.also { it.start() }
        } else finishLyricsTransition()
        activity.setIcon(lyricButton, Symbol.LYRICS, if (showingLyrics) "Показать обложку" else "Текст песни",
            if (showingLyrics) Palette.accent else Palette.text)
        lyricButton.background = if (showingLyrics) ui.touch(0x24ffffff, 22) else ui.touch()
        themeBackdrop.setExtraDim(if (showingLyrics) 0.28f else 0f, animate = true)
        syncVideoBackdrop()
        if (showingLyrics) loadLyrics(track)
        else lyricJob?.cancel()
    }

    private fun finishLyricsTransition() {
        val artTargetAlpha = targetCoverAlpha()
        lyricPane.visibility = if (showingLyrics) View.VISIBLE else View.GONE
        lyricPane.alpha = if (showingLyrics) 1f else 0f
        art.visibility = if (showingLyrics) View.INVISIBLE else View.VISIBLE
        art.alpha = artTargetAlpha
        art.scaleX = 1f
        art.scaleY = 1f
        if (!showingLyrics) clearLyrics()
    }

    private fun clearLyrics() {
        lyricJob?.cancel()
        scrollAnimator?.cancel()
        scrollAnimator = null
        scrollTargetY = -1
        lyrics = emptyList()
        lyricRows = emptyList()
        timedLyrics = false
        activeLine = -1
        lastAnchor = -1
        recenterLyrics = false
        lyricBody.animate().cancel()
        lyricBody.alpha = 1f
        lyricBody.removeAllViews()
        lyricStatus.removeAllViews()
        lyricBody.setPadding(0, 0, 0, 0)
        lyricScroll.scrollTo(0, 0)
        lyricScroll.resetManualScroll()
    }

    private fun loadLyrics(track: Track) {
        clearLyrics()
        lyricStatus.addView(ProgressBar(activity).apply {
            contentDescription = "Загружается текст песни"
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        }, FrameLayout.LayoutParams(ui.dp(27), ui.dp(27), Gravity.CENTER))
        lyricJob = activity.action(onError = { emptyLyrics(track, "Текста нет") }) {
            val text = store.lyrics(track)
            val lines = text.lines
            if (lines.isEmpty()) {
                emptyLyrics(track, "Текста нет")
                return@action
            }
            lyricStatus.removeAllViews()
            timedLyrics = lines.any { it.position != null }
            lyrics = lines
            lyricRows = lines.map { line ->
                ui.text(line.text.ifEmpty { "♪" }, 24, Color.WHITE, bold = true).apply {
                    gravity = Gravity.CENTER
                    alpha = if (timedLyrics) .32f else 1f
                    scaleX = if (timedLyrics) .96f else 1f
                    scaleY = if (timedLyrics) .96f else 1f
                    typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
                    setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2))
                    line.position?.let { time ->
                        background = null
                        setOnClickListener {
                            lyricScroll.resetManualScroll()
                            player?.seekTo(time)
                            videoBackdrop.syncToAudio(time, currentSpeed(), force = true)
                        }
                    }
                    lyricBody.addView(this, ui.full().apply { bottomMargin = ui.dp(18) })
                }
            }
            fun addCredit(label: String, size: Int, color: Int, margin: Int) {
                lyricBody.addView(ui.text(label, size, color).apply {
                    gravity = Gravity.CENTER
                    setPadding(ui.dp(24), 0, ui.dp(24), 0)
                }, ui.full().apply { topMargin = ui.dp(margin) })
            }
            val hasAuthors = text.authors.isNotEmpty()
            if (hasAuthors) addCredit("Авторы: ${text.authors.joinToString(", ")}", 14, 0x8cffffff.toInt(), 14)
            if (text.source != LyricsSource.YANDEX) {
                text.source?.label?.let { label ->
                    addCredit("Текст: $label", 13, 0x66ffffff, if (hasAuthors) 6 else 14)
                }
            }
            padLyrics()
            if (ValueAnimator.areAnimatorsEnabled()) {
                lyricBody.animate().cancel()
                lyricBody.alpha = 0f
                lyricBody.animate().alpha(1f).setDuration(220).start()
            }
            lyricScroll.post { progress() }
        }
    }

    private fun padLyrics() {
        val fade = (lyricScroll.height * .16f).toInt()
        val padding = if (timedLyrics) (lyricScroll.height / 2 - ui.dp(16)).coerceAtLeast(0) else maxOf(ui.dp(24), fade)
        lyricScroll.setFadingEdgeLength(fade)
        lyricBody.setPadding(0, padding, 0, padding)
    }

    private fun emptyLyrics(track: Track, message: String) {
        lyricStatus.removeAllViews()
        lyricStatus.addView(ui.column().apply {
            gravity = Gravity.CENTER
            addView(IconView(activity, Symbol.LYRICS, 0x99ffffff.toInt()).apply { iconSize = 34 },
                LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)))
            addView(ui.space(10))
            addView(ui.text(message, 18, 0x99ffffff.toInt(), bold = true).apply { gravity = Gravity.CENTER })
            addView(ui.space(14))
            addView(ui.button("Повторить") { loadLyrics(track) }.apply {
                background = ui.touch(0x24ffffff, 20)
                minHeight = ui.dp(36)
                textSize = 15f
            }, LinearLayout.LayoutParams(-2, -2))
        }, FrameLayout.LayoutParams(-1, -1))
    }

    private inner class LyricsScroll : ScrollView(activity) {
        private var startY = 0f
        private var moving = false
        private var lastTouch = -3_000L
        val isManuallyScrolling get() = moving || android.os.SystemClock.uptimeMillis() - lastTouch < 3_000

        fun resetManualScroll() { moving = false; lastTouch = -3_000 }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> startY = event.y
                MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(event.y - startY) > ViewConfiguration.get(activity).scaledTouchSlop) {
                    moving = true
                    scrollAnimator?.cancel()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moving) {
                        lastTouch = android.os.SystemClock.uptimeMillis()
                        recenterLyrics = true
                    }
                    moving = false
                }
            }
            return super.dispatchTouchEvent(event)
        }
    }
    private fun toggleDownload() {
        val track = activity.currentTrack() ?: return
        activity.action {
            if (store.files.has(track)) {
                store.files.remove(track)
                activity.toast("Загрузка удалена")
            } else {
                store.files.enqueue(listOf(track))
                activity.toast("Трек добавлен в загрузки")
            }
            update()
        }
    }

    private fun output() {
        if (Build.VERSION.SDK_INT >= 34 && MediaRouter2.getInstance(activity).showSystemOutputSwitcher()) return
        try { activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        catch (_: android.content.ActivityNotFoundException) { activity.toast("Настройки Bluetooth недоступны") }
    }

    private fun showTrackActions() {
        val track = activity.currentTrack() ?: return
        activity.trackMenu(track)
    }

    private fun showSound() {
        dialog?.dismiss()
        dialog = SoundSheet(activity).show {
            dialog = null
            updateSoundButton()
        }
    }

    private fun updateSoundButton() {
        val active = soundIsAdjusted(store.preferences)
        activity.setIcon(soundButton, Symbol.SETTINGS, "Настройки звука",
            if (active) Palette.accent else 0xd9ffffff.toInt())
        soundButton.background = if (active) ui.touch(0x24ffffff, 22) else ui.touch()
        updateStatusIcons()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun skip(symbol: Symbol, label: String, step: Long, click: () -> Unit) = ui.icon(symbol, label, click = click).apply {
        val seekMore = object : Runnable {
            override fun run() {
                val player = player ?: return
                val length = effectiveDurationMs()
                if (length > 0 && (player.isCurrentMediaItemSeekable || activity.currentTrack()?.let { t ->
                        store.profile.value?.uid?.let { store.files.isPlayingLocal(it, t.id) }
                    } == true)) {
                    val target = (player.currentPosition + step).coerceIn(0L, length)
                    player.seekTo(target)
                    videoBackdrop.syncToAudio(target, currentSpeed(), force = true)
                }
                if (isPressed) postDelayed(this, 230)
            }
        }
        setOnLongClickListener {
            seekMore.run()
            true
        }
        setOnTouchListener { _, event ->
            if (event.actionMasked in setOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) removeCallbacks(seekMore)
            false
        }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { removeCallbacks(seekMore) }
        })
    }

    private enum class PlayerDrag { VERTICAL, HORIZONTAL, CHILD }

    private inner class PlayerSurface : FrameLayout(activity) {
        private var downX = 0f
        private var downY = 0f
        private var dragOriginX = 0f
        private var dragOriginY = 0f
        private var drag: PlayerDrag? = null
        private var startsInLyrics = false
        private var velocity: VelocityTracker? = null
        private val location = IntArray(2)
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop

        private fun startedIn(child: View): Boolean {
            child.getLocationOnScreen(location)
            return downX >= location[0] && downX < location[0] + child.width &&
                downY >= location[1] && downY < location[1] + child.height
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                velocity?.recycle()
                velocity = VelocityTracker.obtain()
                downX = event.rawX
                downY = event.rawY
                dragOriginX = 0f
                dragOriginY = 0f
                startsInLyrics = showingLyrics && startedIn(lyricScroll)
                drag = if (startedIn(seek) || (startedIn(bottomBarSlot) && bottomBarSlot.getChildAt(0) is HorizontalScrollView)) {
                    PlayerDrag.CHILD
                } else null
            }
            val worldX = event.rawX - event.x
            val worldY = event.rawY - event.y
            event.offsetLocation(worldX, worldY)
            velocity?.addMovement(event)
            event.offsetLocation(-worldX, -worldY)
            val dx = event.rawX - downX
            val dy = event.rawY - downY
            if (drag == null && action == MotionEvent.ACTION_POINTER_DOWN) drag = PlayerDrag.CHILD
            if (drag == null && action == MotionEvent.ACTION_MOVE && maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) > slop) {
                drag = when {
                    kotlin.math.abs(dx) > kotlin.math.abs(dy) && !showingLyrics -> PlayerDrag.HORIZONTAL
                    kotlin.math.abs(dx) > kotlin.math.abs(dy) || dy < 0f ||
                        (!startedIn(toolbar) && layout.canScrollVertically(-1)) ||
                        startsInLyrics && lyricScroll.canScrollVertically(-1) -> PlayerDrag.CHILD
                    else -> PlayerDrag.VERTICAL
                }
                if (drag != PlayerDrag.CHILD) {
                    val cancel = MotionEvent.obtain(event).apply { this.action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    animate().cancel()
                    if (drag == PlayerDrag.HORIZONTAL) {
                        dragOriginX = dx
                        horizontalDragging = true
                        syncCoverOpacity()
                        art.startDrag()
                    } else {
                        dragOriginY = dy
                    }
                }
            }
            val handled = when (drag) {
                PlayerDrag.VERTICAL, PlayerDrag.HORIZONTAL -> {
                    if (action == MotionEvent.ACTION_MOVE) {
                        if (drag == PlayerDrag.VERTICAL) {
                            translationY = (dy - dragOriginY).coerceAtLeast(0f)
                            setSurfaceCornerRadius(if (translationY > 0f) ui.dp(36).toFloat() else 0f)
                        } else art.drag(dx - dragOriginX)
                    }
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) settle(action, dx, dy)
                    true
                }
                else -> super.dispatchTouchEvent(event)
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                velocity?.recycle()
                velocity = null
                drag = null
            }
            return handled
        }

        private fun setSurfaceCornerRadius(radius: Float) {
            if (backdrop.cornerRadius != radius) {
                backdrop.cornerRadius = radius
                clipToOutline = radius > 0f
                invalidateOutline()
            }
        }

        private fun settle(action: Int, dx: Float, dy: Float) {
            val complete = action == MotionEvent.ACTION_UP
            val moveX = dx - dragOriginX
            val moveY = dy - dragOriginY
            velocity?.computeCurrentVelocity(1000)
            if (drag == PlayerDrag.VERTICAL) {
                val projected = moveY + (velocity?.yVelocity ?: 0f).coerceAtLeast(0f) * .18f
                if (complete && (moveY > minOf(ui.dp(118).toFloat(), height * .25f) ||
                        (moveY > ui.dp(20) && projected > ui.dp(190)))) {
                    setSurfaceCornerRadius(ui.dp(36).toFloat())
                    activity.closePlayer(animate = true)
                } else animate().translationY(0f).setDuration(220).withEndAction {
                    if (translationY == 0f) setSurfaceCornerRadius(0f)
                }.start()
            } else {
                val projected = moveX + (velocity?.xVelocity ?: 0f) * .18f
                if (complete && (kotlin.math.abs(moveX) > ui.dp(70) ||
                        (kotlin.math.abs(moveX) > ui.dp(20) && kotlin.math.abs(projected) > ui.dp(220)))) {
                    if (moveX < 0) art.finishDrag(1, activity::next) else art.finishDrag(-1, activity::previousTrack)
                } else art.settle()
                horizontalDragging = false
                syncCoverOpacity()
            }
        }

        override fun onDetachedFromWindow() {
            velocity?.recycle()
            velocity = null
            super.onDetachedFromWindow()
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun showQueue() {
        val player = player ?: return
        dialog?.dismiss()
        val body = ui.column()
        val list = PlaylistTrackList(activity, ui, headerOffset = 0).apply {
            divider = null
            selector = ColorDrawable(Color.TRANSPARENT)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        var editing = false
        var syncQueueActions: () -> Unit = {}
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        lateinit var adapter: BaseAdapter
        adapter = object : BaseAdapter() {
            override fun notifyDataSetChanged() {
                super.notifyDataSetChanged()
                syncQueueActions()
            }
            override fun getCount() = player.mediaItemCount
            override fun getItem(position: Int) = QueueItems.track(player.getMediaItemAt(position))
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val track = getItem(position) ?: return View(activity)
                val current = position == player.currentMediaItemIndex
                val row = ui.row().apply {
                    minimumHeight = ui.dp(58)
                    setPadding(ui.dp(16), 0, ui.dp(if (editing) 10 else 14), 0)
                    background = ui.touch()
                    addView(ui.art(track.cover, 100, corner = 8, trackId = track.id), LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
                    addView(ui.column().apply {
                        setPadding(ui.dp(12), 0, ui.dp(6), 0)
                        addView(TrackTitle(ui, 16, badgeSize = 13, onDark = true).apply {
                            bind(track)
                            label.setTextColor(if (current) Palette.accent else Palette.text)
                        }, ui.full())
                        addView(ui.space(3)); addView(ui.line(track.artistText, 14, Palette.muted))
                    }, ui.weight())
                    if (editing) {
                        if (!current) addView(ui.icon(Symbol.MINUS_CIRCLE, "Убрать из очереди", 0xffff6a65.toInt()) {
                            if (position in 0 until player.mediaItemCount && position != player.currentMediaItemIndex) {
                                player.removeMediaItem(position)
                                adapter.notifyDataSetChanged()
                            }
                        }.apply { iconSize = 18 }, LinearLayout.LayoutParams(ui.dp(38), ui.dp(42)))
                        else addView(View(activity), LinearLayout.LayoutParams(ui.dp(38), ui.dp(42)))
                    } else {
                        if (current) addView(PlayingBars(activity, Palette.accent).apply {
                            running = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
                        },
                            LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)).apply { marginStart = ui.dp(6) })
                        setOnClickListener { player.seekToDefaultPosition(position); player.play() }
                        setOnLongClickListener { queueMenu(position); true }
                    }
                }
                if (editing) {
                    val dragHandle = IconView(activity, Symbol.REORDER, Palette.muted).apply {
                        iconSize = 20
                        contentDescription = "Переместить «${track.title}»"
                        var startY = 0f
                        var moved = false
                        setOnTouchListener { handle, event ->
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    startY = event.rawY
                                    moved = false
                                    handle.parent.requestDisallowInterceptTouchEvent(true)
                                    handle.isPressed = true
                                }
                                MotionEvent.ACTION_MOVE -> if (!moved && kotlin.math.abs(event.rawY - startY) > slop) {
                                    moved = true
                                    handle.isPressed = false
                                    val last = (player.mediaItemCount - 1).coerceAtLeast(0)
                                    if (list.lift(row, event.rawX, position, last) { from, to ->
                                            if (from in 0 until player.mediaItemCount &&
                                                to in 0 until player.mediaItemCount && from != to
                                            ) {
                                                player.moveMediaItem(from, to)
                                                adapter.notifyDataSetChanged()
                                            }
                                        }
                                    ) {
                                        handle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    }
                                    handle.parent.requestDisallowInterceptTouchEvent(false)
                                }
                                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                    handle.isPressed = false
                                    handle.parent.requestDisallowInterceptTouchEvent(false)
                                }
                            }
                            true
                        }
                    }
                    row.addView(dragHandle, LinearLayout.LayoutParams(ui.dp(40), ui.dp(44)))
                }
                if (position < player.currentMediaItemIndex) row.alpha = .5f
                if (position != player.currentMediaItemIndex + 1) return row
                val isWave = QueueItems.context(player.currentMediaItem).kind == "radio"
                return ui.column().apply {
                    addView(ui.text(if (isWave) "ДАЛЕЕ В ВОЛНЕ" else "ДАЛЕЕ", 12, Palette.muted, bold = true).apply {
                        letterSpacing = .06f
                        setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(6))
                    }, ui.full())
                    addView(row, ui.full())
                }
            }
        }
        queueAdapter = adapter
        list.adapter = adapter
        val height = minOf(380, activity.resources.configuration.screenHeightDp - 200).coerceAtLeast(140)
        val sheet = activity.bottomSheet(body, dark = true)
        val queueTitle = QueueItems.context(player.currentMediaItem).name.ifBlank { "Очередь" }
        val editButton = ui.line("Изменить", 14, Palette.text, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(14), 0, ui.dp(14), 0)
            background = ui.glassTouch(18)
            isFocusable = true
            pressFeedback(.94f)
            setOnClickListener {
                editing = !editing
                if (!editing) list.clearDrag()
                text = if (editing) "Готово" else "Изменить"
                setTextColor(if (editing) Color.BLACK else Palette.text)
                background = if (editing) ui.touch(Palette.accent, 18) else ui.glassTouch(18)
                adapter.notifyDataSetChanged()
            }
        }
        body.addView(FrameLayout(activity).apply {
            addView(ui.line(queueTitle, 17, bold = true).apply { gravity = Gravity.CENTER },
                FrameLayout.LayoutParams(-1, -1).apply { marginStart = ui.dp(106); marginEnd = ui.dp(60) })
            addView(editButton, FrameLayout.LayoutParams(-2, ui.dp(36), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                marginStart = ui.dp(12)
            })
            addView(ui.glassCircleIcon(Symbol.CLOSE, "Закрыть", sizeDp = 36, iconDp = 15) { sheet.dismiss() },
                FrameLayout.LayoutParams(ui.dp(36), ui.dp(36), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                    marginEnd = ui.dp(12)
                })
        }, ui.full(52))
        body.addView(list, ui.full(height))
        fun queuePill(symbol: Symbol, title: String, click: () -> Unit) = ui.row().apply {
            gravity = Gravity.CENTER
            background = ui.glassTouch(23)
            pressFeedback(.95f)
            isFocusable = true
            addView(IconView(activity, symbol, Palette.text).apply { iconSize = 18 },
                LinearLayout.LayoutParams(ui.dp(19), ui.dp(19)).apply { marginEnd = ui.dp(8) })
            addView(ui.line(title, 15, Palette.text, bold = true))
            setOnClickListener { click() }
        }
        val saveButton = queuePill(Symbol.PLAYLIST_ADD, "В плейлист") {
            val tracks = (0 until player.mediaItemCount).mapNotNull { QueueItems.track(player.getMediaItemAt(it)) }
            val defaultTitle = QueueItems.context(player.currentMediaItem).name.ifBlank { "Очередь" }
            activity.input("Сохранить очередь", defaultTitle, "Название плейлиста") { title ->
                activity.action {
                    val uid = store.requireUser().uid
                    val playlist = store.online { createPlaylist(uid, title) }
                    store.changeLocalPlaylist(playlist)
                    store.editPlaylistTracks(playlist, tracks)
                    activity.toast("Очередь сохранена")
                }
            }
        }
        val clearButton = queuePill(Symbol.CLOSE, "Очистить") {
            val from = player.currentMediaItemIndex + 1
            if (from < player.mediaItemCount) {
                player.removeMediaItems(from, player.mediaItemCount)
                adapter.notifyDataSetChanged()
            }
        }
        syncQueueActions = {
            val hasUpcoming = player.currentMediaItemIndex + 1 < player.mediaItemCount
            clearButton.isEnabled = hasUpcoming
            clearButton.alpha = if (hasUpcoming) 1f else .4f
        }
        syncQueueActions()
        body.addView(ui.row().apply {
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12))
            addView(saveButton, LinearLayout.LayoutParams(0, ui.dp(46), 1f).apply { marginEnd = ui.dp(10) })
            addView(clearButton, LinearLayout.LayoutParams(0, ui.dp(46), 1f))
        }, ui.full())
        sheet.show()
        sheet.window?.setLayout(-1, -2)
        dialog = sheet
        list.setSelectionFromTop(player.currentMediaItemIndex.coerceAtLeast(0), (ui.dp(height) / 2 - ui.dp(29)).coerceAtLeast(0))
        sheet.setOnDismissListener {
            list.clearDrag()
            queueAdapter = null
            if (dialog == sheet) dialog = null
        }
    }

    private fun queueMenu(position: Int) {
        val player = player ?: return
        if (position !in 0 until player.mediaItemCount) return
        val track = QueueItems.track(player.getMediaItemAt(position)) ?: return
        val commands = buildList<Pair<String, Int?>> {
            if (position > 0) add("Выше" to position - 1)
            if (position < player.mediaItemCount - 1) add("Ниже" to position + 1)
            if (position != player.currentMediaItemIndex) add("Убрать из очереди" to null)
        }
        if (commands.isEmpty()) return
        activity.choose(track.title, commands.map { it.first }) { index ->
            if (position !in 0 until player.mediaItemCount || player.getMediaItemAt(position).mediaId != track.id) {
                activity.toast("Очередь обновилась")
                return@choose
            }
            val target = commands[index].second
            if (target == null) player.removeMediaItem(position)
            else if (target in 0 until player.mediaItemCount) player.moveMediaItem(position, target)
        }
    }

    private fun pickSpeed() {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        val current = store.preferences.getFloat("speed", 1f).coerceIn(.5f, 2f)
        val labels = speeds.map { value ->
            val formatted = NumberFormat.getNumberInstance(Locale.forLanguageTag("ru")).apply {
                maximumFractionDigits = 2
            }.format(value) + "×"
            if (abs(value - current) < 0.01f) "$formatted · сейчас" else formatted
        }
        activity.choose("Скорость воспроизведения", labels) { idx ->
            store.preferences.edit().putFloat("speed", speeds[idx]).apply()
            syncVideoBackdrop()
            updateBottomBarStates()
            updateStatusIcons()
        }
    }

    private fun pickQuality() {
        val qualities = listOf("lossless" to "Высокое", "nq" to "Обычное", "lq" to "Экономное")
        val current = store.streamQuality
        val labels = qualities.map { (id, title) -> if (id == current) "$title · сейчас" else title }
        activity.choose("Качество звука", labels) { idx ->
            val chosen = qualities[idx].first
            if (chosen != current) {
                store.streamQuality = chosen
                activity.currentTrack()?.id?.let(activity::reloadVersion)
            }
        }
    }

    private fun sleepTimer() {
        val current = store.sleepTimer.value
        val title = when {
            current.stopAtMs != null -> {
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(current.stopAtMs))
                "Таймер сна · до $time"
            }
            current.afterTrack -> "Таймер сна · после трека"
            else -> "Таймер сна"
        }
        val options = mutableListOf(
            "15 минут" to 15,
            "30 минут" to 30,
            "45 минут" to 45,
            "1 час" to 60,
            "После этого трека" to -1,
        )
        if (current.active) options += "Выключить" to 0
        activity.choose(title, options.map { it.first }) { index ->
            val value = options[index].second
            val args = Bundle().apply { putInt("minutes", value) }
            player?.sendCustomCommand(SessionCommand(QueueItems.SLEEP, Bundle.EMPTY), args)
            activity.toast(when (value) { 0 -> "Таймер выключен"; -1 -> "Музыка остановится после трека"; else -> "Таймер запущен" })
        }
    }

    fun dismiss() {
        bufferRing.buffering = false
        lyricJob?.cancel()
        scrollAnimator?.cancel()
        toneAnimator?.cancel()
        seekThicknessAnimator?.cancel()
        backdropView.animate().cancel()
        dialog?.dismiss()
    }

    private companion object {
        private val resolvedVideoCache = object : LinkedHashMap<String, String?>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?) = size > 128
        }
    }
}
