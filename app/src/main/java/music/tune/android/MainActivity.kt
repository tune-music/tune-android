package music.tune.android

import coil.imageLoader
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.util.Locale

internal enum class Tab(val label: String, val symbol: Symbol) {
    HOME("Главная", Symbol.HOME), SEARCH("Поиск", Symbol.SEARCH), LIBRARY("Коллекция", Symbol.HEART_FILLED)
}

private enum class Screen(val label: String) {
    HOME("Tune"), SEARCH("Поиск"), LIBRARY("Коллекция"), LIKES("Мне нравится"), DISLIKES("Не нравится"),
    HISTORY("История"), DOWNLOADS("Скачанные треки"), ALBUMS("Альбомы"), ARTISTS("Исполнители"),
    SETTINGS("Настройки"), DETAILS(""), ARTIST_TRACKS("Все треки"), SHELF(""), CLIPS("Клипы"), CONCERTS("Концерты"),
    WAVE_ROOMS("Моя волна на двоих"), STATIONS("Все волны"), KIDS("Детям"), STATS("Статистика"), DEVICES("Устройства"),
    PODCASTS("Подкасты"), BOOKS("Аудиокниги"), HIDDEN_ARTISTS("Скрытые исполнители"), STORAGE("Занятое место"),
    REPLACEMENT("Подмена"), ARTIST_COLLECTION("У вас в коллекции"), ARTIST_WAVE("Слушали в Волне"),
    CHANGES("Что нового"), ERROR_LOG("Журнал ошибок"), PLAYER_ACTIONS("Кнопки в плеере"),
    APP_ICON("Иконка приложения"), ICON_STUDIO("Своя иконка")
}

private data class ReplacementTarget(val kind: String, val id: String, val title: String, val track: Track? = null)
private class Route(val screen: Screen, var card: Card? = null, val shelf: Shelf? = null, val replacement: ReplacementTarget? = null) {
    var position: TrackListPosition? = null
    var filter = ""
    var order = TrackOrder.ORIGINAL
    var downloadedOnly = false
    var filterVisible = false
    var chipId: String? = null
}
private data class TrackListPosition(val index: Int, val offset: Int, val trackId: String?)
private data class TrackList(
    val tracks: List<Track>,
    val context: PlayContext,
    val art: Symbol? = null,
    val card: Card? = null,
    val diskBytes: Long? = null,
)
private enum class TrackOrder(val label: String) {
    ORIGINAL("Как в списке"), TITLE("По названию"), ARTIST("По исполнителю"),
    RECENT("Сначала новые"), OLDEST("Сначала старые")
}

private enum class SearchPagination { MORE, LOADING, RETRY }
private const val PODCAST_FILTER = 6

private data class SearchPage(
    val results: SearchResults,
    val number: Int,
    var firstVisible: Int = 0,
    var top: Int = 0,
    var retry: Boolean = false,
)

private sealed interface Row {
    class Layout(val cache: Boolean = false, val make: () -> View) : Row {
        private var cached: View? = null
        fun obtain(parent: ViewGroup): View {
            if (!cache) return make()
            val existing = cached
            if (existing != null) {
                val owner = existing.parent as? ViewGroup
                if (owner == null) return existing
                if (owner !== parent) {
                    owner.removeView(existing)
                    return existing
                }
                return make()
            }
            return make().also { cached = it }
        }
    }
    class Music(
        val track: Track,
        val play: () -> Unit,
        val menu: (View) -> Unit,
        val number: Int? = null,
        val reorderIndex: Int? = null,
        val trailingLabel: String? = null,
    ) : Row
    class Entry(val card: Card, val open: () -> Unit) : Row
    data object WaveHead : Row
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity : ComponentActivity(), Player.Listener {
    internal val store get() = (application as TuneApp).store
    private val appearance: String get() = store.preferences.getString("appearance", "system") ?: "system"
    private val lightMode: Boolean get() = when (appearance) {
        "light" -> true
        "dark" -> false
        else -> resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_NO
    }
    internal val ui by lazy { TuneUi(this, TuneColors(lightMode)) }
    internal val playbackMotion by lazy { PlaybackMotion(this) }
    internal var controller: MediaController? = null
        private set
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private var pendingPlayback: (() -> Unit)? = null
    private var tab = Tab.HOME
    private val paths = Tab.entries.associateWith { ArrayDeque<Route>() }
    private val roots = mapOf(Tab.HOME to Route(Screen.HOME), Tab.SEARCH to Route(Screen.SEARCH), Tab.LIBRARY to Route(Screen.LIBRARY))
    private val stack get() = paths.getValue(tab)
    private val route get() = stack.lastOrNull() ?: roots.getValue(tab)
    private var displayedRoute: Route? = null
    private var restorePosition: TrackListPosition? = null
    private var pageHasRows = false
    private var pendingLink: Uri? = null
    private var pendingShortcut: String? = null
    private var pendingVoiceSearch: String? = null
    private var openPlayerOnConnect = false
    private var reopenSettings = false
    private var pageJob: Job? = null
    private var waveJob: Job? = null
    private var loginJob: Job? = null
    private var loginFailed = false
    private var userId: String? = null
    private data class HomeRowsKey(
        val page: HomePage?,
        val trending: Boolean,
        val offline: Boolean,
        val error: String?,
        val downloaded: Int,
        val loading: Boolean,
        val waveWheel: Boolean,
    )
    private var home: HomePage? = null
    private var trending = false
    private var waveHead: HomeWaveHead? = null
    private var cachedHomeWaveHead: HomeWaveHead? = null
    private var homeSegment: TuneGlassSegmentControl? = null
    private var cachedHomeKey: HomeRowsKey? = null
    private var cachedHomeRows: List<Row>? = null
    private var homeError: String? = null
    private var homeLoaded = false
    private var loadingHome = false
    private var homeDevicesButton: IconView? = null
    private var homeWaveBackdrop: WaveBackdrop? = null
    private var libraryPlaylistFilter = 0
    private var details: MusicPage? = null
    private var reordering = false
    private var reorderJob: Job? = null
    private var detailMenu: View? = null
    private var reorderDone: View? = null
    private var trackList: TrackList? = null
    private var trackFilter = ""
    private var trackOrder = TrackOrder.ORIGINAL
    private var onlyDownloaded = false
    private var trackChips: List<TrackFilter> = emptyList()
    private var selectedTrackChip: String? = null
    private var trackChipsKey: String? = null
    private var trackChipsJob: Job? = null
    private val trackChipsCache = mutableMapOf<String, List<TrackFilter>>()
    private var filterField: EditText? = null
    private var filterBar: View? = null
    private var selecting = false
    private val selectedTracks = linkedSetOf<String>()
    private var selectionBar: LinearLayout? = null
    private var toolbarTitle: TextView? = null
    private var detailToolbar: View? = null
    private var detailTone: Int? = null
    private var detailChrome = Color.TRANSPARENT
    private var list: ListView? = null
    private var refreshLayout: TuneRefreshLayout? = null
    private var adapter: PageAdapter? = null
    private var settingsScroll: ScrollView? = null
    private var settingsBody: LinearLayout? = null
    private var lyricsMirrorField: EditText? = null
    private var pendingSettingsRefresh = false
    private var listHasContent = false
    private val playbackBindings = mutableSetOf<() -> Unit>()
    private var downloadRows = emptyList<Triple<String, String?, Boolean>>()
    private var pendingIconBitmap: Bitmap? = null
    private var studioCropView: IconCropView? = null
    private var studioRefresh: (() -> Unit)? = null
    private val customIconPicker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) handlePickedIconUri(uri)
    }
    private val customIconDocument = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) handlePickedIconUri(uri)
    }

    private fun launchCustomIconPicker() {
        try {
            customIconPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: android.content.ActivityNotFoundException) {
            customIconDocument.launch("image/*")
        }
    }

    private fun handlePickedIconUri(uri: Uri) {
        action {
            val bmp = withContext(Dispatchers.IO) { IconCropView.decodeBitmapFromUri(this@MainActivity, uri) }
            if (bmp == null) {
                toast("Не удалось открыть выбранную картинку")
                return@action
            }
            pendingIconBitmap = bmp
            if (route.screen == Screen.ICON_STUDIO && studioCropView != null) {
                studioCropView?.setBitmap(bmp)
                studioRefresh?.invoke()
            } else {
                push(Screen.ICON_STUDIO)
            }
        }
    }
    private var downloadsDiskBytes: Long? = null
    private var downloadsDiskKey: Pair<Int, Int>? = null
    private var downloadsDiskJob: Job? = null
    private var searchField: EditText? = null
    private var searchFilters: LinearLayout? = null
    private var searchFiltersKey: Pair<Boolean, Int>? = null
    private var searchTopFade: View? = null
    private var suggestions: LinearLayout? = null
    private var discovery: List<Shelf> = emptyList()
    private var suggestionJob: Job? = null
    private var searchFilter = 0
    private var searchText = ""
    private var searchDraft = ""
    private val searchPages = mutableMapOf<Int, SearchPage>()
    private var searchHints: Pair<String, List<String>>? = null
    private var cityName = ""
    private var city: String? = null
    private var documentTrack: Track? = null
    private var exportPlaylistText: String? = null
    private var mediaPickerPlaylist: Card? = null
    private var coverPickerTarget: ReplacementTarget? = null
    private var statsDays: Int? = 30
    private var statsClearButton: IconView? = null
    private var reduceAi: Boolean? = null
    private var updateCheck: Job? = null
    private var lastUpdateCheck = 0L
    private var availableUpdate: AppUpdate? = null
    private val errorLog = ArrayDeque<String>()
    private var settingsStorage: Pair<Long, Long>? = null
    private var settingsStorageJob: Job? = null
    private lateinit var root: FrameLayout
    private var stage: FrameLayout? = null
    private var bottomEdgeBlur: View? = null
    private var bottomDock: LinearLayout? = null
    private lateinit var content: LinearLayout
    private lateinit var mini: ViewGroup
    private lateinit var miniPager: MiniTrackPager
    private lateinit var miniToggle: IconView
    private lateinit var miniLike: IconView
    private lateinit var miniProgress: ProgressBar
    private lateinit var navigation: View
    private var glassNav: TuneGlassTabBar? = null
    private var playerPanel: PlayerPanel? = null
    private var closingPlayer: View? = null
    private var videoPanel: ClipPanel? = null
    internal val hasOverlay get() = playerPanel != null || videoPanel != null
    private var toastHost: View? = null
    private var toastPill: TextView? = null
    private var toastHide: Runnable? = null
    private val ruCollator: java.text.Collator by lazy { java.text.Collator.getInstance(Locale.forLanguageTag("ru")) }
    private var lastSystemBarLight: Boolean? = null
    private var lastStatusBarColor: Int? = null
    private var libraryQueuedCount = -1
    private var systemInsets = Insets.NONE
    private var imeBottom = 0
    private var loginView: View? = null

    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_FIRST_USER && store.profile.value == null) {
            loginFailed = true
            showLogin()
            return@registerForActivityResult
        }
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val value = result.data?.getStringExtra(LoginActivity.TOKEN) ?: return@registerForActivityResult
        loginJob?.cancel()
        loginJob = lifecycleScope.launch {
            loginFailed = false
            if (store.profile.value == null) showLogin(connecting = true)
            try {
                store.login(value)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                loginFailed = true
                if (store.profile.value == null) showLogin()
                else toast("Войти не получилось. Попробуйте ещё раз.")
            }
        }
    }
    private val vkLogin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val cookie = data.getStringExtra(LoginActivity.VK_COOKIE) ?: return@registerForActivityResult
        val token = data.getStringExtra(LoginActivity.VK_TOKEN) ?: return@registerForActivityResult
        val expires = data.getLongExtra(LoginActivity.VK_EXPIRES, 0L)
        val userName = data.getStringExtra(LoginActivity.VK_USER_NAME).orEmpty()
        store.externalAudio.saveVkSession(VkSessionData(cookie, token, expires, userName))
        toast("ВКонтакте подключён")
        if (route.screen == Screen.SETTINGS) settings(loadAi = false, force = true)
    }
    private val importAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val track = documentTrack
        documentTrack = null
        if (uri != null && track != null) action {
            store.files.replace(track, uri)
            route.replacement?.takeIf { it.id == track.id }?.let(::replacement)
            toast("Подмена сохранена. Запустите трек заново")
        }
    }
    private val exportAudio = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val track = documentTrack
        documentTrack = null
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null && track != null) action {
            store.files.export(track, uri)
            toast("Аудиофайл сохранён")
        }
    }
    private val importPlaylistDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) action {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val input = contentResolver.openInputStream(uri) ?: throw MusicError("Не удалось открыть файл")
                input.bufferedReader().use { reader ->
                    val buffer = CharArray(64 * 1024)
                    val result = StringBuilder()
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        result.append(buffer, 0, count)
                        if (result.length > 1_000_000) throw MusicError("Файл плейлиста слишком большой")
                    }
                    result.toString()
                }
            }
            importPlaylist(text)
        }
    }
    private val exportPlaylistDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        val text = exportPlaylistText
        exportPlaylistText = null
        if (uri != null && text != null) action {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val output = contentResolver.openOutputStream(uri, "wt") ?: throw MusicError("Не удалось сохранить плейлист")
                output.bufferedWriter().use { it.write(text) }
            }
            toast("Плейлист сохранён")
        }
    }
    private val uploadTrackDocuments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { documents ->
        val playlist = mediaPickerPlaylist
        mediaPickerPlaylist = null
        if (documents.isNotEmpty()) action {
            if (playlist != null && playlist.owner != userId) throw MusicError("Выбран другой аккаунт")
            store.uploads.upload(documents.take(100), playlist)
            if (playlist != null && route.card?.key == playlist.key) loadDetails(playlist)
        }
    }
    private val playlistCoverDocument = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val card = mediaPickerPlaylist
        mediaPickerPlaylist = null
        if (uri != null && card != null && card.owner == userId) action {
            val jpeg = imageJpeg(uri)
            val cover = store.online { uploadPlaylistCover(card, jpeg) }
            val changed = card.copy(cover = cover)
            store.changeLocalPlaylist(changed)
            if (route.card?.key == card.key) loadDetails(changed)
        }
    }
    private val localCoverDocument = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val target = coverPickerTarget
        coverPickerTarget = null
        if (uri != null && target != null) action {
            val uid = store.requireUser().uid
            val bytes = imageJpeg(uri)
            if (store.profile.value?.uid != uid) return@action
            val cover = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.overrides.storeImage(bytes) }
            val before = store.overrides.read(uid, target.kind, target.id)
            saveReplacement(target, before.copy(cover = cover))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (lightMode) setTheme(R.style.TuneLightTheme)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        updateSystemBars()
        tab = savedInstanceState?.getString("tab")?.let { optional { Tab.valueOf(it) } } ?: Tab.HOME
        if (savedInstanceState?.getBoolean("reopenSettings") == true) stack.addLast(Route(Screen.SETTINGS))
        searchDraft = savedInstanceState?.getString("search").orEmpty()
        searchText = searchDraft.trim()
        searchFilter = savedInstanceState?.getInt("searchFilter")?.takeIf { it in FILTERS.indices } ?: 0
        documentTrack = savedInstanceState?.getString("document")?.let { optional { Track.parse(org.json.JSONObject(it)) } }
        mediaPickerPlaylist = savedInstanceState?.getString("mediaPickerPlaylist")?.let { optional { Card.fromCache(org.json.JSONObject(it)) } }
        city = store.preferences.getString("city", null)
        cityName = store.preferences.getString("cityName", "").orEmpty()
        openPlayerOnConnect = savedInstanceState?.getBoolean("player") == true
        root = FrameLayout(this).apply { setBackgroundColor(ui.palette.background) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            systemInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            applySystemInsets()
            insets
        }
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    videoPanel != null -> closeVideo()
                    playerPanel != null -> closePlayer(animate = true)
                    reordering -> setReordering(false)
                    selecting -> endSelection()
                    filterBar != null -> hideTrackFilter()
                    stack.isNotEmpty() -> { stack.removeLast(); render() }
                    tab != Tab.HOME -> switchTab(Tab.HOME)
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
        if (savedInstanceState == null) accept(intent)
        connectPlayer()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val resumedPage = displayedRoute
                launch { store.profile.collect { user -> showAccount(user) } }
                launch {
                    val uid = store.profile.value?.uid
                    if (!store.offline && uid != null) {
                        optional { store.refreshAccount() }
                        if (uid == userId && resumedPage === displayedRoute && listHasContent &&
                            pageJob?.isActive != true && !reordering && resumedPage?.screen in COLLECTION_REFRESH_PAGES) {
                            load()
                        }
                    }
                }
                launch { store.messages.collect(::toast) }
                launch { store.likes.collect { refreshCollection(); updatePlaying() } }
                launch { store.dislikes.collect { refreshCollection(); playerPanel?.update() } }
                launch { store.savedCards.collect { refreshCollection() } }
                var lastCatalogVersion = store.catalogVersion.value
                launch {
                    store.catalogVersion.collect { ver ->
                        if (ver == lastCatalogVersion) return@collect
                        lastCatalogVersion = ver
                        searchPages.clear()
                        home = null
                        homeLoaded = false
                        refreshCollection()
                        if (route.screen == Screen.SEARCH && searchText.isNotBlank()) loadSearch(refreshFirstPage = true)
                        else if (route.screen in setOf(
                                Screen.DETAILS, Screen.LIKES, Screen.DISLIKES, Screen.HISTORY, Screen.ALBUMS,
                                Screen.ARTISTS, Screen.HIDDEN_ARTISTS, Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION,
                                Screen.DOWNLOADS, Screen.PODCASTS, Screen.BOOKS
                            ) && !reordering && !selecting
                        ) {
                            load()
                        }
                        playerPanel?.update()
                        updatePlaying()
                    }
                }
                launch { store.ownPlaylists.collect {
                    if (route.screen == Screen.LIBRARY && userId != null) library()
                } }
                launch { store.savedPlaylists.collect { if (route.screen == Screen.LIBRARY && userId != null) library() } }
                launch { store.waveExtras.cards.collect { updateWordCard() } }
                launch { store.externalAudio.activeSources.collect { playerPanel?.updateStatusIcons() } }
                launch { store.waveExtras.wheel.collect { waveHead?.bindWheel() } }
                launch { store.ynison.state.collect {
                    if (route.screen == Screen.DEVICES && userId != null) devices()
                    if (route.screen == Screen.HOME) updateHomeDevicesButton()
                } }
                launch { store.ynison.connection.collect {
                    if (route.screen == Screen.DEVICES && userId != null) devices()
                    if (route.screen == Screen.HOME) updateHomeDevicesButton()
                } }
                launch { store.ynison.detail.collect { if (route.screen == Screen.DEVICES && userId != null) devices() } }
                launch { store.files.revision.collect {
                    if (route.screen == Screen.DOWNLOADS && userId != null) downloads()
                    if (route.screen == Screen.SETTINGS && userId != null) refreshSettingsStorage()
                    refreshCollection()
                    playerPanel?.update()
                } }
                launch { store.files.status.collect { states ->
                    if (route.screen == Screen.DOWNLOADS && userId != null) updateDownloadRows()
                    val visible = list
                    if (visible != null && route.screen != Screen.DOWNLOADS && route.screen != Screen.HOME) {
                        for (index in 0 until visible.childCount) {
                            (visible.getChildAt(index).tag as? ItemRow)?.updateDownloadStatus(states)
                        }
                    }
                    val queued = states.values.count { it.error == null }
                    if (queued != libraryQueuedCount) {
                        libraryQueuedCount = queued
                        if (route.screen == Screen.LIBRARY && userId != null) library()
                    }
                    playerPanel?.updateDownload()
                } }
                launch { store.sleepTimer.collect { playerPanel?.updateSleepButton() } }
                launch { store.files.paused.collect { if (route.screen == Screen.DOWNLOADS && userId != null) downloads() } }
                launch { store.files.networkWait.collect { if (route.screen == Screen.DOWNLOADS && userId != null) downloads() } }
                launch {
                    while (isActive) {
                        updateProgress()
                        delay(150)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        accept(intent)
    }

    private fun syncWaveVolumeKey(keyCode: Int) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            homeWaveBackdrop?.refreshVolume()
            if (::root.isInitialized) root.post { homeWaveBackdrop?.refreshVolume() }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val handled = super.onKeyDown(keyCode, event)
        syncWaveVolumeKey(keyCode)
        return handled
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val handled = super.onKeyUp(keyCode, event)
        syncWaveVolumeKey(keyCode)
        return handled
    }

    private fun accept(intent: Intent) {
        if (intent.action == OPEN_PLAYER) {
            if (currentTrack() != null && ::mini.isInitialized) showPlayer() else openPlayerOnConnect = true
        } else if (intent.action == Intent.ACTION_VIEW) {
            pendingLink = intent.data
            applyPendingLink()
        } else if (intent.action == Intent.ACTION_SEND) {
            pendingLink = SHARED_LINK.find(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())?.value?.let(Uri::parse)
            if (pendingLink == null) toast("В сообщении нет ссылки на Яндекс Музыку") else applyPendingLink()
        } else if (intent.action in SHORTCUTS) {
            pendingShortcut = intent.action
            applyShortcut()
        } else if (intent.action == android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            pendingVoiceSearch = intent.getStringExtra(android.app.SearchManager.QUERY).orEmpty()
            applyVoiceSearch()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("tab", tab.name)
        outState.putBoolean("reopenSettings", reopenSettings)
        outState.putString("search", searchField?.text?.toString() ?: searchDraft)
        outState.putInt("searchFilter", searchFilter)
        outState.putString("document", documentTrack?.stored()?.toString())
        outState.putString("mediaPickerPlaylist", mediaPickerPlaylist?.cached()?.toString())
        outState.putBoolean("player", playerPanel != null)
    }

    private fun connectPlayer() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            if (isDestroyed) return@addListener
            try {
                controller = future.get().also { it.addListener(this) }
                pendingPlayback?.invoke()
                pendingPlayback = null
                updatePlaying()
                updateWaveContent()
            } catch (_: Exception) {
                controllerFuture = null
                pendingPlayback = null
                toast("Не удалось подключить плеер")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun showAccount(account: Profile?) {
        if (userId != null && userId != account?.uid) {
            closeVideo()
            closePlayer()
            pageJob?.cancel()
            downloadsDiskJob?.cancel()
            downloadsDiskJob = null
            waveJob?.cancel()
            suggestionJob?.cancel()
            pendingPlayback = null
            home = null
            trending = false
            waveHead = null
            cachedHomeWaveHead = null
            homeSegment = null
            cachedHomeKey = null
            cachedHomeRows = null
            homeLoaded = false
            details = null
            paths.values.forEach { it.clear() }
            roots.values.forEach { it.position = null }
            displayedRoute = null
            tab = Tab.HOME
            searchText = ""
            searchDraft = ""
            searchPages.clear()
            searchHints = null
            searchFilter = 0
            discovery = emptyList()
            reduceAi = null
            settingsStorageJob?.cancel()
            settingsStorage = null
            homeError = null
            loadingHome = false
        }
        if (account == null) {
            waveHead = null
            cachedHomeWaveHead = null
            homeSegment = null
            cachedHomeKey = null
            cachedHomeRows = null
            userId = null
            showLogin(loginJob?.isActive == true)
        } else if (account.uid != userId) {
            userId = account.uid
            render()
            applyPendingLink()
            applyShortcut()
            applyVoiceSearch()
        }
    }

    private fun applyVoiceSearch() {
        if (userId == null) return
        val query = pendingVoiceSearch ?: return
        pendingVoiceSearch = null
        if (query.isBlank()) startWave(listOf(MY_WAVE), "Моя волна")
        else action {
            val found = store.online { search(query, "track", 0) }.tracks
            val first = found.indexOfFirst { !it.unavailable }
            if (first < 0) toast("Ничего не найдено") else playTracks(found, first, PlayContext("search", query, "Поиск"))
        }
    }

    private fun applyShortcut() {
        if (userId == null) return
        val command = pendingShortcut ?: return
        pendingShortcut = null
        when (command) {
            "music.tune.android.SHORTCUT_WAVE" -> {
                if (tab != Tab.HOME) switchTab(Tab.HOME)
                startWave(listOf(MY_WAVE), "Моя волна")
            }
            "music.tune.android.SHORTCUT_SEARCH" -> {
                tab = Tab.SEARCH
                stack.clear()
                render()
                searchField?.let { field ->
                    field.requestFocus()
                    field.post { getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) }
                }
            }
            "music.tune.android.SHORTCUT_LIKES" -> {
                tab = Tab.LIBRARY
                stack.clear()
                push(Screen.LIKES)
            }
            OPEN_DOWNLOADS -> {
                tab = Tab.LIBRARY
                stack.clear()
                push(Screen.DOWNLOADS)
            }
        }
    }

    private fun applySystemInsets() {
        val bars = systemInsets
        val bottom = maxOf(bars.bottom, imeBottom)
        if (::content.isInitialized && content.isAttachedToWindow) {
            content.setPadding(bars.left, bars.top, bars.right, 0)
        }
        bottomDock?.setPadding(bars.left, 0, bars.right, bottom)
        loginView?.takeIf { it.isAttachedToWindow }?.setPadding(bars.left, bars.top, bars.right, bottom)
        playerPanel?.applyInsets(bars)
        videoPanel?.applyInsets(bars)
        if (::navigation.isInitialized) {
            navigation.visibility = if (imeBottom > bars.bottom) View.GONE else View.VISIBLE
        }
        updateDockInsets()
        if (imeBottom > bars.bottom) {
            lyricsMirrorField?.takeIf { it.hasFocus() }?.let { field ->
                field.post {
                    if (field.isAttachedToWindow && field.hasFocus()) {
                        field.requestRectangleOnScreen(
                            android.graphics.Rect(0, 0, field.width, field.height + ui.dp(16)),
                            false
                        )
                    }
                }
            }
        }
    }

    private fun updateDockInsets() {
        val bottom = maxOf(systemInsets.bottom, imeBottom)
        val navVisible = ::navigation.isInitialized && navigation.visibility == View.VISIBLE
        val miniVisible = ::mini.isInitialized && mini.visibility == View.VISIBLE
        val selVisible = selectionBar?.visibility == View.VISIBLE
        val dockH = (if (navVisible) ui.dp(68) else 0) +
            (if (miniVisible) ui.dp(66) else 0) +
            (if (selVisible) ui.dp(66) else 0)
        val scrollBottom = bottom + dockH + ui.dp(10)
        list?.let { it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, scrollBottom) }
        settingsScroll?.let { it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, scrollBottom) }
        bottomEdgeBlur?.let { blur ->
            blur.visibility = if (dockH > 0) View.VISIBLE else View.GONE
            val h = bottom + dockH + ui.dp(24)
            if (blur.layoutParams?.height != h) {
                blur.layoutParams = FrameLayout.LayoutParams(-1, h, Gravity.BOTTOM)
            }
        }
    }

    private fun showLogin(connecting: Boolean = false) {
        root.removeAllViews()
        stage = null
        bottomEdgeBlur = null
        bottomDock = null
        glassNav = null
        selectionBar = null
        homeSegment = null
        searchFilters = null
        searchFiltersKey = null
        searchTopFade = null
        toastHost = null
        toastPill = null
        root.setBackgroundColor(Color.BLACK)
        val landing = loginLanding(this, connecting, loginFailed) {
            if (loginFailed) {
                loginFailed = false
                showLogin()
            }
            login.launch(Intent(this, LoginActivity::class.java))
        }
        loginView = landing
        root.addView(landing, FrameLayout.LayoutParams(-1, -1))
        applySystemInsets()
        ViewCompat.requestApplyInsets(root)
        updateSystemBars()
    }

    private fun applyPendingLink() {
        val uri = pendingLink ?: return
        if (store.profile.value == null) return
        pendingLink = null
        openLink(uri)
    }

    private fun openLink(uri: Uri) {
        val segments = uri.pathSegments.toMutableList()
        when (uri.scheme) {
            "tune", "yandexmusic", "music-application" -> {
                if (uri.host in setOf("album", "artist", "track", "users", "clip", "multivibe")) {
                    segments.add(0, uri.host.orEmpty())
                } else if (uri.scheme == "tune") {
                    toast("Ссылка Tune не распознана")
                    return
                }
            }
            "https" -> if (uri.host !in setOf("music.yandex.ru", "music.yandex.com", "music.yandex.kz")) {
                toast("Введите ссылку на Яндекс Музыку или Tune")
                return
            }
            else -> {
                toast("Введите ссылку на Яндекс Музыку или Tune")
                return
            }
        }
        val type = segments.firstOrNull()
        val id = segments.getOrNull(1)
        if (type == "video" && uri.getQueryParameter("ids").isNullOrBlank()) {
            push(Screen.CLIPS)
            return
        }
        if (type == "multivibe" && id?.matches(ROOM_ID) == true) {
            action {
                val room = store.online { waveRoom(id) }
                showRoom(room, invite = true)
            }
            return
        }
        val trackId = when {
            type == "track" -> id
            type == "album" && segments.getOrNull(2) == "track" -> segments.getOrNull(3)
            else -> null
        }
        if (trackId?.matches(ID) == true) {
            action {
                val tracks = store.online { tracks(listOf(trackId)) }
                val track = tracks.firstOrNull()
                if (track == null) toast("Трек не найден") else {
                    playTracks(tracks, 0, PlayContext(name = track.title))
                    openTrackAlbum(track)
                }
            }
            return
        }
        val card = when (type) {
            "album" -> id?.takeIf { it.matches(ID) }?.let { Card(Kind.ALBUM, it, "Альбом") }
            "artist" -> id?.takeIf { it.matches(ID) }?.let { Card(Kind.ARTIST, it, "Исполнитель") }
            "users" -> if (segments.getOrNull(2) == "playlists") segments.getOrNull(3)?.takeIf { it.matches(ID) }
                ?.let { Card(Kind.PLAYLIST, it, "Плейлист", owner = id) } else null
            "clip" -> id?.takeIf { it.matches(ID) }?.let { Card(Kind.CLIP, it, "Клип") }
            "video" -> selectedClipId(uri.getQueryParameter("ids"), uri.getQueryParameter("activeIndex"))
                ?.let { Card(Kind.CLIP, it, "Клип") }
            else -> null
        }
        if (card == null) toast("Ссылка не распознана") else openCard(card)
    }

    private fun switchTab(next: Tab) {
        hideKeyboard()
        closePlayer()
        if (tab == next) {
            if (stack.isEmpty()) {
                list?.smoothScrollToPosition(0)
                return
            }
            stack.clear()
        } else {
            val destination = paths.getValue(next)
            if (destination.any { it.screen == Screen.SETTINGS }) destination.clear()
        }
        searchDraft = searchField?.text?.toString() ?: searchDraft
        tab = next
        render()
    }

    private fun hasNetwork(): Boolean = getSystemService(android.net.ConnectivityManager::class.java)?.let { cm ->
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } == true

    private fun push(screen: Screen, card: Card? = null) {
        hideKeyboard()
        closePlayer()
        val trackListScreen = screen == Screen.LIKES ||
            screen == Screen.HISTORY ||
            (screen == Screen.DETAILS && card?.kind != Kind.ARTIST) ||
            screen == Screen.ARTIST_TRACKS ||
            screen == Screen.ARTIST_COLLECTION ||
            screen == Screen.ARTIST_WAVE
        val offlineTrackList = trackListScreen && (store.offline || !hasNetwork())
        stack.addLast(Route(screen, card).apply { downloadedOnly = offlineTrackList })
        render()
    }

    private fun render() {
        saveSearchPosition()
        saveTrackPage()
        val previousScreen = displayedRoute?.screen
        val current = route
        displayedRoute = current
        restorePosition = current.position
        pageHasRows = false
        pageJob?.cancel()
        downloadsDiskJob?.cancel()
        downloadsDiskJob = null
        listHasContent = false
        suggestionJob?.cancel()
        details = null
        reordering = false
        detailMenu = null
        reorderDone = null
        waveHead = null
        trackList = null
        trackFilter = current.filter
        trackOrder = current.order
        onlyDownloaded = current.downloadedOnly
        trackChipsJob?.cancel()
        trackChipsJob = null
        trackChips = emptyList()
        trackChipsKey = null
        selectedTrackChip = current.chipId
        filterField = null
        filterBar = null
        selecting = false
        selectedTracks.clear()
        if (stage == null) selectionBar = null
        else {
            selectionBar?.removeAllViews()
            selectionBar?.visibility = View.GONE
        }
        searchField = null
        searchFilters = null
        searchFiltersKey = null
        searchTopFade = null
        suggestions = null
        toolbarTitle = null
        detailToolbar = null
        homeDevicesButton = null
        homeWaveBackdrop = null
        detailTone = null
        detailChrome = Color.TRANSPARENT
        statsClearButton = null
        loginView = null
        if (previousScreen == Screen.SETTINGS) {
            lyricsMirrorField?.let { field -> saveLyricsMirror(field, quiet = true) }
            hideKeyboard()
        }
        settingsScroll = null
        settingsBody = null
        lyricsMirrorField = null
        pendingSettingsRefresh = false
        list?.adapter = null
        refreshLayout = null
        root.setBackgroundColor(ui.palette.background)
        if (stage == null) {
            root.removeAllViews()
            stage = FrameLayout(this).also { root.addView(it, FrameLayout.LayoutParams(-1, -1)) }
            val fadeColor = ColorUtils.setAlphaComponent(ui.palette.background, if (ui.palette.light) 190 else 210)
            bottomEdgeBlur = View(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(fadeColor, Color.TRANSPARENT))
                isClickable = false
                isFocusable = false
            }
            bottomDock = ui.column().apply {
                clipChildren = false
                clipToPadding = false
            }.also { dock ->
                root.addView(dock, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            }
            val selBar = ui.row().apply {
                background = ui.glassSurface(20, panel = true)
                clipToOutline = true
                visibility = View.GONE
            }
            selectionBar = selBar
            bottomDock!!.addView(selBar, ui.full(60).apply { setMargins(ui.dp(10), 0, ui.dp(10), ui.dp(6)) })
            addMini()
            addNavigation()
        } else {
            stage!!.removeAllViews()
        }
        content = ui.column().apply {
            setBackgroundColor(ui.palette.background)
            if (current.screen == Screen.HOME) {
                clipChildren = false
                clipToPadding = false
            }
        }
        stage!!.addView(content, FrameLayout.LayoutParams(-1, -1))
        val homeStage: FrameLayout? = if (current.screen == Screen.HOME) {
            FrameLayout(this).apply {
                clipChildren = false
                clipToPadding = false
                val backdrop = WaveBackdrop(this@MainActivity, ui.palette.light).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                homeWaveBackdrop = backdrop
                addView(backdrop, FrameLayout.LayoutParams(-1, ui.dp(540), Gravity.TOP))
            }.also { content.addView(it, LinearLayout.LayoutParams(-1, 0, 1f)) }
        } else null
        var searchStage: FrameLayout? = null
        var searchBackdropContainer: FrameLayout? = null
        var searchTopBlur: View? = null
        var searchHeaderView: LinearLayout? = null
        val topBar = if (current.screen == Screen.SEARCH) {
            content.isFocusableInTouchMode = true
            content.requestFocus()
            searchStage = FrameLayout(this).apply {
                clipChildren = false
                clipToPadding = false
            }.also { content.addView(it, LinearLayout.LayoutParams(-1, 0, 1f)) }
            searchBackdropContainer = FrameLayout(this).apply {
                setBackgroundColor(ui.palette.background)
            }.also {
                searchStage.addView(it, FrameLayout.LayoutParams(-1, -1))
            }
            val fadeColor = ColorUtils.setAlphaComponent(ui.palette.background, if (ui.palette.light) 200 else 220)
            searchTopBlur = View(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(fadeColor, Color.TRANSPARENT))
                isClickable = false
                isFocusable = false
            }
            searchTopFade = searchTopBlur
            val searchHeader = ui.column().apply {
                clipChildren = false
                clipToPadding = false
                addView(searchBar(), ui.full())
            }
            searchHeaderView = searchHeader
            searchStage.addView(searchHeader, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            null
        } else {
            toolbar(current).also { bar ->
                if (current.screen in TONE_CHROME_SCREENS) detailToolbar = bar
                if (homeStage == null) content.addView(bar, ui.full(56))
            }
        }
        if (current.screen in setOf(Screen.SETTINGS, Screen.PLAYER_ACTIONS, Screen.APP_ICON, Screen.ICON_STUDIO)) {
            val body = ui.column().apply { setPadding(0, 0, 0, ui.dp(20)) }
            val scroll = ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                clipToPadding = false
                isNestedScrollingEnabled = true
                addView(body, FrameLayout.LayoutParams(-1, -2))
            }
            list = null
            adapter = null
            settingsScroll = scroll
            settingsBody = body
            content.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            val pageAdapter = PageAdapter()
            val pageList = (if (current.screen == Screen.DETAILS && current.card?.kind == Kind.PLAYLIST)
                PlaylistTrackList(this, ui) else ListView(this)).apply {
                if (current.screen == Screen.SEARCH) {
                    val searchScrollHeader = ui.column().apply {
                        layoutParams = android.widget.AbsListView.LayoutParams(-1, -2)
                        addView(ui.column().also { suggestions = it }, ui.full())
                        addView(ui.column().also { searchFilters = it }, ui.full())
                    }
                    addHeaderView(searchScrollHeader, null, false)
                }
                adapter = pageAdapter
                divider = null
                selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                overScrollMode = View.OVER_SCROLL_NEVER
                cacheColorHint = if (current.screen == Screen.HOME) Color.TRANSPARENT else ui.palette.background
                val topPad = when {
                    current.screen == Screen.HOME -> ui.dp(48)
                    current.screen == Screen.SEARCH -> ui.dp(58)
                    else -> 0
                }
                setPadding(0, topPad, 0, ui.dp(8))
                clipToPadding = false
                if (current.screen == Screen.HOME) clipChildren = false
                isNestedScrollingEnabled = true
                if (current.screen == Screen.HOME || current.screen in HEADER_FADE_SCREENS || current.screen == Screen.SEARCH) {
                    setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
                        override fun onScrollStateChanged(view: android.widget.AbsListView, state: Int) {
                            if (current.screen == Screen.SEARCH &&
                                state == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL &&
                                searchField?.hasFocus() == true) {
                                hideKeyboard()
                            }
                        }
                        override fun onScroll(view: android.widget.AbsListView, first: Int, visible: Int, total: Int) {
                            if (current.screen == Screen.HOME) syncHomeWaveBackdrop()
                            if (current.screen in HEADER_FADE_SCREENS) {
                                updateHeaderTitle(current, view, first)
                                if (current.screen in TONE_CHROME_SCREENS) updateDetailChrome()
                            }
                        }
                    })
                }
            }
            list = pageList
            adapter = pageAdapter
            val pageContainer: View = if (current.screen in REFRESHABLE_SCREENS) {
                TuneRefreshLayout(
                    ui,
                    pageList,
                    { !reordering && !selecting },
                    onPullOffset = if (current.screen == Screen.HOME) ({ syncHomeWaveBackdrop() }) else null,
                    onRefresh = ::refreshCurrentPage,
                ).apply {
                    if (current.screen == Screen.HOME) {
                        clipChildren = false
                        clipToPadding = false
                    }
                }.also {
                    refreshLayout = it
                }
            } else {
                pageList
            }
            if (homeStage != null) {
                homeStage.addView(pageContainer, FrameLayout.LayoutParams(-1, -1))
                topBar?.let { homeStage.addView(it, FrameLayout.LayoutParams(-1, ui.dp(48), Gravity.TOP)) }
            } else if (searchBackdropContainer != null) {
                searchBackdropContainer.addView(pageContainer, FrameLayout.LayoutParams(-1, -1))
                searchTopBlur?.let { blur ->
                    searchBackdropContainer.addView(blur, FrameLayout.LayoutParams(-1, ui.dp(72), Gravity.TOP))
                }
                updateSearchFilters()
                updateSuggestions(searchText)
                searchHeaderView?.addOnLayoutChangeListener { header, _, _, _, _, _, _, _, _ ->
                    val headerH = header.height
                    if (headerH <= 0) return@addOnLayoutChangeListener
                    searchTopFade?.let { fade ->
                        val fadeH = headerH + ui.dp(14)
                        if (fade.layoutParams?.height != fadeH) {
                            fade.layoutParams = FrameLayout.LayoutParams(-1, fadeH, Gravity.TOP)
                        }
                    }
                    val oldPad = pageList.paddingTop
                    if (oldPad != headerH) {
                        val wasAtTop = pageList.childCount == 0 ||
                            (pageList.firstVisiblePosition == 0 && (pageList.getChildAt(0)?.top ?: oldPad) >= oldPad - ui.dp(2))
                        pageList.setPadding(pageList.paddingLeft, headerH, pageList.paddingRight, pageList.paddingBottom)
                        if (wasAtTop) pageList.setSelectionFromTop(0, 0)
                    }
                }
            } else {
                content.addView(pageContainer, LinearLayout.LayoutParams(-1, 0, 1f))
            }
        }
        if (current.filterVisible) showTrackFilter(focus = false)
        bottomEdgeBlur?.let { blur ->
            stage!!.addView(blur, FrameLayout.LayoutParams(-1, ui.dp(150), Gravity.BOTTOM))
        }
        glassNav?.let { nav ->
            if (nav.selectedIndex != tab.ordinal) nav.setSelectedQuietly(tab.ordinal)
        }
        bottomDock?.bringToFront()
        playerPanel?.view?.bringToFront()
        closingPlayer?.bringToFront()
        videoPanel?.view?.bringToFront()
        applySystemInsets()
        if (systemInsets == Insets.NONE) ViewCompat.requestApplyInsets(root)
        updatePlaying()
        updateSystemBars()
        if (current.screen == Screen.HOME) updateWaveContent()
        load(current)
        reattachToast()
    }

    private fun toolbar(current: Route): View = if (current.screen in setOf(Screen.SETTINGS, Screen.PLAYER_ACTIONS, Screen.APP_ICON, Screen.ICON_STUDIO)) {
        FrameLayout(this).apply {
            addView(ui.line(current.screen.label, 17, bold = true), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(ui.glassCircleIcon(Symbol.BACK, "Назад", sizeDp = 40, iconDp = 18) { onBackPressedDispatcher.onBackPressed() },
                FrameLayout.LayoutParams(ui.dp(40), ui.dp(40), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = ui.dp(10) })
        }
    } else ui.row().apply {
        if (current.screen == Screen.HOME) {
            clipChildren = false
            clipToPadding = false
            setPadding(ui.dp(10), 0, ui.dp(10), 0)
            val devicesButton = ui.glassCircleIcon(Symbol.SPEAKER, "Устройства Яндекс Музыки", sizeDp = 40, iconDp = 19) { openDevices() }
            homeDevicesButton = devicesButton
            updateHomeDevicesButton()
            addView(devicesButton)
        } else if (stack.isNotEmpty()) {
            addView(ui.glassCircleIcon(Symbol.BACK, "Назад", sizeDp = 40, iconDp = 18) { onBackPressedDispatcher.onBackPressed() }.apply {
                layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply {
                    marginStart = ui.dp(10)
                    marginEnd = ui.dp(8)
                }
            })
        } else {
            setPadding(ui.dp(16), 0, 0, 0)
        }
        val title = when (current.screen) {
            Screen.DETAILS, Screen.HOME -> ""
            Screen.SHELF -> current.shelf?.title.orEmpty()
            Screen.ARTIST_TRACKS -> current.card?.title.orEmpty().ifBlank { current.screen.label }
            else -> current.screen.label
        }
        addView(ui.line(title, if (stack.isEmpty()) 32 else 18, bold = true).also {
            if (current.screen in HEADER_FADE_SCREENS) {
                it.alpha = 0f
                it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            toolbarTitle = it
        }, ui.weight())
        when (current.screen) {
            Screen.HOME -> {
                addView(ui.glassCircleIcon(Symbol.ACCOUNT, "Настройки и аккаунт", sizeDp = 40, iconDp = 20) { push(Screen.SETTINGS) })
            }
            Screen.LIBRARY -> {
                addView(ui.glassCircleIcon(Symbol.GEAR, "Настройки", sizeDp = 40, iconDp = 19) { push(Screen.SETTINGS) }.apply {
                    layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                })
            }
            Screen.CONCERTS -> addView(ui.button(concertCityLabel(), click = ::chooseCity).apply {
                id = CONCERT_CITY_BUTTON
                maxWidth = ui.dp(148)
                minHeight = ui.dp(38)
                setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(6))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ui.palette.accentText)
                tooltipText = "Выбрать город"
            }, LinearLayout.LayoutParams(-2, ui.dp(38)).apply { marginEnd = ui.dp(10) })
            Screen.ALBUMS, Screen.ARTISTS, Screen.PODCASTS, Screen.BOOKS -> {
                addView(ui.glassCircleIcon(Symbol.SORT, "Сортировка", sizeDp = 40, iconDp = 18) {
                    val choices = if (current.screen == Screen.ARTISTS) listOf("Недавние", "По названию") else listOf("Недавние", "По названию", "По исполнителю")
                    val selected = store.preferences.getInt("collectionOrder:${current.screen.name}", 0).takeIf { it in choices.indices } ?: 0
                    choose("Сортировка", choices, selected) { order ->
                        store.preferences.edit().putInt("collectionOrder:${current.screen.name}", order).apply()
                        collection(current.screen)
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                })
            }
            Screen.DETAILS -> {
                current.card?.takeIf { it.kind == Kind.ALBUM || it.kind == Kind.PLAYLIST && it.owner != userId }?.let { card ->
                    val liked = card.key in store.savedCards.value
                    val like = ui.glassCircleIcon(if (liked) Symbol.HEART_FILLED else Symbol.HEART, "В коллекцию", sizeDp = 40, iconDp = 19) { action {
                        val selected = store.save(details?.card?.takeIf { it.key == card.key } ?: card)
                        val icon = findViewById<IconView>(FAVORITE)
                        if (icon != null && route.card?.key == card.key) updateCardLike(icon, selected)
                    } }.apply {
                        id = FAVORITE
                        layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(6) }
                    }
                    updateCardLike(like, liked)
                    addView(like)
                }
                if (current.card?.kind != Kind.ARTIST) {
                    addView(ui.glassCircleIcon(Symbol.SEARCH, "Поиск в списке", sizeDp = 40, iconDp = 18) {
                        if (reordering) setReordering(false)
                        showTrackFilter()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(6) }
                    })
                }
                addView(menuButton { anchor -> details?.let { pageMenu(it, anchor) } ?: toast("Дождитесь загрузки") }
                    .apply {
                        layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                    }.also { detailMenu = it })
                if (current.card?.let { it.kind == Kind.PLAYLIST && it.owner == userId } == true) {
                    addView(ui.button("Готово") { setReordering(false) }.apply {
                        visibility = View.GONE
                        textSize = 15f
                        minHeight = ui.dp(40)
                        setPadding(ui.dp(14), 0, ui.dp(14), 0)
                        background = ui.glassTouch(20)
                        reorderDone = this
                    }, LinearLayout.LayoutParams(-2, ui.dp(40)).apply { marginEnd = ui.dp(10) })
                }
            }
            Screen.LIKES, Screen.DISLIKES, Screen.DOWNLOADS, Screen.HISTORY, Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE -> {
                addView(ui.glassCircleIcon(Symbol.SEARCH, "Поиск в списке", sizeDp = 40, iconDp = 18, click = ::showTrackFilter).apply {
                    layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(6) }
                })
                addView(menuButton { anchor -> trackListMenu(anchor = anchor) }.apply {
                    layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                })
            }
            Screen.STATS -> addView(ui.glassCircleIcon(Symbol.TRASH, "Очистить статистику", sizeDp = 40, iconDp = 18) {
                confirm("Очистить статистику?", "Очистить", "Она хранится только на этом устройстве, вернуть её не получится.") {
                    action { userId?.let { store.listening.clear(it) }; stats() }
                }
            }.apply {
                isEnabled = false
                alpha = .38f
                layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)).apply { marginEnd = ui.dp(10) }
                statsClearButton = this
            })
            else -> Unit
        }
    }

    private fun updateHomeDevicesButton() {
        val button = homeDevicesButton ?: return
        val sync = store.ynison
        val activeRemote = sync.enabled && sync.connection.value == Ynison.CONNECTED &&
            sync.state.value.active != null && sync.state.value.active != sync.deviceId
        setIcon(button, Symbol.SPEAKER, "Устройства Яндекс Музыки",
            if (activeRemote) ui.palette.accentText else ui.palette.text)
    }

    private fun menuButton(open: (View) -> Unit) = ui.glassCircleIcon(Symbol.MORE, "Ещё", sizeDp = 40, iconDp = 19) {}.apply {
        setOnClickListener { open(it) }
    }

    private fun updateCardLike(button: IconView, liked: Boolean) {
        setIcon(button, if (liked) Symbol.HEART_FILLED else Symbol.HEART,
            if (liked) "Убрать из коллекции" else "В коллекцию", if (liked) ui.palette.accent else ui.palette.text)
    }

    private fun addMini() {
        val miniUi = TuneUi(this, TuneColors(false))
        val container = miniUi.column().apply {
            visibility = View.GONE
            clipToOutline = true
        }
        val surface = GradientDrawable().apply {
            setColor(0xd81c1c1c.toInt())
            setStroke(miniUi.dp(1).coerceAtLeast(1), 0x30ffffff)
            cornerRadius = miniUi.dp(22).toFloat()
        }
        container.background = surface
        mini = container
        var tint = 0xd81c1c1c.toInt()
        var tintMotion: android.animation.ValueAnimator? = null
        val bar = miniUi.row().apply { setPadding(0, 0, miniUi.dp(2), 0) }
        miniPager = MiniTrackPager(miniUi, { tone ->
            val blended = ColorUtils.blendARGB(tone, 0xff161616.toInt(), .44f)
            val target = ColorUtils.setAlphaComponent(blended, 216)
            tintMotion?.cancel()
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                tintMotion = android.animation.ValueAnimator.ofArgb(tint, target).apply {
                    duration = 300
                    addUpdateListener {
                        tint = it.animatedValue as Int
                        surface.setColor(tint)
                    }
                    start()
                }
            } else {
                tint = target
                surface.setColor(tint)
            }
        }, ::showPlayer, ::previousTrack, ::next) { true }
        bar.addView(miniPager, LinearLayout.LayoutParams(0, -1, 1f))
        miniLike = miniUi.icon(Symbol.HEART, "Мне нравится") { currentTrack()?.let { rate(it) } }
        bar.addView(miniLike)
        miniToggle = miniUi.icon(Symbol.PLAY, "Воспроизвести", click = ::toggle).apply { iconSize = 22 }
        bar.addView(miniToggle)
        container.addView(bar, miniUi.full(56))
        miniProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(miniUi.palette.text)
            progressBackgroundTintList = ColorStateList.valueOf(0x33ffffff)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        container.addView(miniProgress, miniUi.full(2).apply { setMargins(miniUi.dp(18), 0, miniUi.dp(18), 0) })
        bottomDock!!.addView(container, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(miniUi.dp(10), 0, miniUi.dp(10), miniUi.dp(8))
        })
    }

    private fun addNavigation() {
        val tabBar = TuneGlassTabBar(this, ui).apply {
            selectedTintColor = ui.palette.accentText
            setTabs(Tab.entries.map { it.label to it.symbol })
            setSelectedQuietly(tab.ordinal)
            onTabSelected = { idx ->
                Tab.entries.getOrNull(idx)?.let(::switchTab)
            }
            onTabReselected = { idx ->
                Tab.entries.getOrNull(idx)?.let(::switchTab)
            }
        }
        glassNav = tabBar
        navigation = tabBar
        bottomDock!!.addView(tabBar, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(ui.dp(14), 0, ui.dp(14), ui.dp(8))
        })
    }

    private fun searchBar(): View = ui.row().apply {
        setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6))
        val field = EditText(this@MainActivity).apply {
            hint = searchHint()
            setText(searchDraft)
            setSingleLine()
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            textSize = 17f
            setPadding(0, 0, ui.dp(4), 0)
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, id, event ->
                if (id == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                    submitSearch(text.toString())
                    true
                } else false
            }
        }
        val clear = ui.icon(Symbol.CLOSE, "Очистить") { field.text.clear() }.apply { iconSize = 16 }
        val cancel = ui.line("Отмена", 15, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(14), 0, ui.dp(14), 0)
            background = ui.glassTouch(20)
            pressFeedback(.95f)
            isFocusable = true
            setOnClickListener {
                field.text.clear()
                searchType(0)
                hideKeyboard()
            }
        }
        fun syncActions() {
            clear.visibility = if (field.text.isNotEmpty()) View.VISIBLE else View.GONE
            cancel.visibility = if (field.hasFocus() || field.text.isNotEmpty()) View.VISIBLE else View.GONE
        }
        field.setOnFocusChangeListener { _, _ -> syncActions() }
        field.doAfterTextChanged { editable ->
            syncActions()
            val value = editable.toString()
            val query = value.trim()
            val link = SHARED_LINK.find(query)?.value ?: TUNE_LINK.find(query)?.value
            if (link != null) {
                searchDraft = ""
                searchText = ""
                searchHints = null
                field.text.clear()
                hideKeyboard()
                openLink(Uri.parse(link))
                return@doAfterTextChanged
            }
            searchDraft = value
            if (query == searchText) return@doAfterTextChanged
            searchText = query
            searchPages.clear()
            loadSearch(debounce = true)
            updateSuggestions(query)
        }
        searchField = field
        val inputRow = ui.row().apply {
            background = ui.glassSurface(23, panel = true)
            addView(IconView(this@MainActivity, Symbol.SEARCH, ui.palette.muted).apply { iconSize = 17 },
                LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)))
            addView(field, LinearLayout.LayoutParams(0, -1, 1f))
            addView(clear, LinearLayout.LayoutParams(ui.dp(36), -1))
        }
        addView(inputRow, LinearLayout.LayoutParams(0, ui.dp(46), 1f))
        addView(cancel, LinearLayout.LayoutParams(-2, ui.dp(42)).apply { marginStart = ui.dp(10) })
        syncActions()
    }

    private fun searchHint() = if (FILTERS[searchFilter].second == "lyrics") "Строка из песни" else "Трек, альбом, исполнитель"

    private fun submitSearch(value: String) {
        searchDraft = value
        val changed = searchText != value.trim()
        searchText = value.trim()
        searchField?.let { field ->
            if (field.text.toString() != value) field.setText(value)
            field.setSelection(value.length)
        }
        hideKeyboard()
        if (searchText.isNotEmpty()) {
            val recent = listOf(searchText) + recentSearches().filterNot { it.equals(searchText, ignoreCase = true) }
            store.preferences.edit().putString("recentSearches", JSONArray(recent.take(10)).toString()).apply()
        }
        if (changed) searchPages.clear()
        loadSearch(refreshFirstPage = !changed && searchPages[searchFilter]?.number == 0)
        updateSuggestions(searchText)
    }

    private fun recentSearches() = optional {
        JSONArray(store.preferences.getString("recentSearches", "[]")).items().mapNotNull(Any?::asId)
    }.orEmpty()

    private fun updateSuggestions(query: String) {
        suggestionJob?.cancel()
        val rail = suggestions ?: return
        rail.removeAllViews()
        if (query.length < 2 || store.offline || !hasNetwork() || "://" in query ||
            FILTERS[searchFilter].second in setOf("lyrics", "downloaded")) return
        fun show(hints: List<String>) {
            if (hints.isNotEmpty()) rail.addView(horizontal(hints.map { hint ->
                ui.row().apply {
                    gravity = Gravity.CENTER
                    setPadding(ui.dp(12), 0, ui.dp(12), 0)
                    background = ui.glassTouch(17)
                    pressFeedback(.95f)
                    isFocusable = true
                    addView(IconView(this@MainActivity, Symbol.SEARCH, ColorUtils.setAlphaComponent(ui.palette.text, 217)).apply { iconSize = 12 },
                        LinearLayout.LayoutParams(ui.dp(13), ui.dp(13)).apply { marginEnd = ui.dp(6) })
                    addView(ui.line(hint, 14, ColorUtils.setAlphaComponent(ui.palette.text, 217), bold = true))
                    setOnClickListener { submitSearch(hint) }
                }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(34)) }
            }))
        }
        searchHints?.takeIf { it.first == query }?.let { (_, hints) ->
            show(hints)
            return
        }
        suggestionJob = lifecycleScope.launch {
            delay(220)
            val hints = optional { store.online { suggest(query) } }
                ?.filterNot { it.equals(query, ignoreCase = true) }?.distinct()?.take(8) ?: return@launch
            searchHints = query to hints
            show(hints)
        }
    }

    private fun saveSearchPosition() {
        if (searchField == null) return
        val state = searchPages[searchFilter] ?: return
        val page = list ?: return
        state.firstVisible = page.firstVisiblePosition
        state.top = (page.getChildAt(0)?.top ?: page.paddingTop) - page.paddingTop
    }

    private fun updateSearchFilters() {
        val host = searchFilters ?: return
        val key = searchText.isEmpty() to searchFilter
        if (searchFiltersKey == key && host.childCount > 0) return
        searchFiltersKey = key
        host.removeAllViews()
        if (searchText.isEmpty()) {
            val byLyrics = FILTERS[searchFilter].second == "lyrics"
            host.addView(horizontal(listOf(ui.chip("По тексту", active = byLyrics) {
                searchType(if (byLyrics) 0 else FILTERS.lastIndex)
            })), ui.full())
        } else {
            val selected = searchFilter
            val filters = FILTERS.mapIndexed { index, (label, _) ->
                ui.chip(label, active = index == searchFilter) { searchType(index) }
            }
            host.addView(horizontal(filters).apply {
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    val chip = filters[selected]
                    if (chip.right > scrollX + width || chip.left < scrollX) {
                        scrollTo(chip.left - ui.dp(16), 0)
                    }
                }
            }, ui.full())
        }
    }

    private fun loadSearch(append: Boolean = false, debounce: Boolean = false, refreshFirstPage: Boolean = false) {
        pageJob?.cancel()
        val query = searchText
        updateSearchFilters()
        if (query.isEmpty()) {
            fun showDiscovery() = rows(buildList {
                val recent = recentSearches()
                if (recent.isNotEmpty()) {
                    add(section("Вы искали", "Очистить") {
                        store.preferences.edit().remove("recentSearches").apply()
                        loadSearch()
                    })
                    add(Row.Layout {
                        horizontal(recent.map { item ->
                            ui.row().apply {
                                gravity = Gravity.CENTER
                                setPadding(ui.dp(13), 0, ui.dp(6), 0)
                                background = ui.glassTouch(18)
                                pressFeedback(.95f)
                                isFocusable = true
                                addView(ui.line(item, 14, ui.palette.text, bold = true).apply {
                                    maxWidth = ui.dp(200)
                                })
                                addView(ui.icon(Symbol.CLOSE, "Удалить запрос «$item»", ui.palette.muted) {
                                    val updated = recentSearches().filterNot { it.equals(item, ignoreCase = true) }
                                    store.preferences.edit().putString("recentSearches", JSONArray(updated).toString()).apply()
                                    loadSearch()
                                }.apply {
                                    iconSize = 11
                                    background = null
                                }, LinearLayout.LayoutParams(ui.dp(28), ui.dp(34)).apply { marginStart = ui.dp(2) })
                                setOnClickListener { submitSearch(item) }
                            }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(36)) }
                        })
                    })
                }
                discovery.forEach { shelf ->
                    add(heading(shelf.title))
                    addAll(waveGridRows(shelf.cards))
                }
                val picks = home?.personal.orEmpty().flatMap { it.cards }.filter { it.kind == Kind.PLAYLIST }.distinctBy { it.key }.take(12)
                if (picks.isNotEmpty()) addAll(shelfRows(listOf(Shelf("Подборки", picks))))
                else if (recent.isEmpty() && discovery.isEmpty()) add(Row.Layout { emptySearch() })
            })
            showDiscovery()
            if ((discovery.isEmpty() || home == null) && userId != null) pageJob = action(onError = {}) {
                if (home == null) {
                    home = store.cachedHome()
                    showDiscovery()
                    if (!store.offline) {
                        val loaded = store.home()
                        if (loaded.hasContent) home = loaded
                    }
                }
                if (discovery.isEmpty() && !store.offline) {
                    discovery = store.online { stations() }.filter { it.title == "Жанры" }
                }
                showDiscovery()
            }
            return
        }
        val type = FILTERS[searchFilter].second
        val filter = searchFilter
        val previous = searchPages[filter]
        val isOffline = store.offline || !hasNetwork()
        if (append && (previous?.results?.hasMore != true || isOffline || type == "downloaded")) return
        val page = if (append) requireNotNull(previous).number + 1 else 0
        if (!append && previous != null && !refreshFirstPage) {
            searchRows(pagination = if (previous.retry) SearchPagination.RETRY else SearchPagination.MORE)
            list?.setSelectionFromTop(previous.firstVisible, previous.top)
            return
        }
        var visibleResults = previous != null
        when {
            append -> searchRows(keepScroll = true, pagination = SearchPagination.LOADING)
            visibleResults -> searchRows(keepScroll = true)
        }
        pageJob = action(onError = { error ->
            when {
                append -> {
                    previous?.retry = true
                    toast(error)
                    searchRows(keepScroll = true, pagination = SearchPagination.RETRY)
                }
                visibleResults -> if (!isOffline) toast(error)
                else -> rows(listOf(Row.Layout {
                    ui.pagePlaceholder(Symbol.WIFI_OFF, "Не удалось выполнить поиск", error) { loadSearch() }
                }))
            }
        }) {
            val uri = Uri.parse(query)
            if (uri.scheme in setOf("https", "tune", "music-application", "yandexmusic") && !append) {
                rows(listOf(shortcut(Symbol.LINK, query) { openLink(uri) }))
                return@action
            }
            if (type == "downloaded") {
                val local = withContext(Dispatchers.IO) { searchDownloadedTracks(query, store.files.downloaded(), "downloaded") }
                searchPages[filter] = SearchPage(local, 0)
                searchRows(keepScroll = visibleResults)
                return@action
            }
            if (!append && previous == null) {
                val cached = if (type == "lyrics") null else store.cachedSearch(query, type)
                if (cached != null) {
                    val hasMore = cached.hasMore ?: (cached.tracks.size + cached.cards.size >= 25)
                    searchPages[filter] = SearchPage(cached.copy(hasMore = hasMore), 0)
                    searchRows()
                    visibleResults = true
                } else if (!isOffline) rows(listOf(Row.Layout { ui.loadingRows(8) }))
                if (isOffline) {
                    val local = if (type == "lyrics") {
                        val player = controller
                        val queue = if (player == null) emptyList() else (0 until minOf(player.mediaItemCount, 500)).mapNotNull { QueueItems.track(player.getMediaItemAt(it)) }
                        SearchResults(store.localLyricsSearch(query, queue), emptyList(), hasMore = false)
                    } else {
                        withContext(Dispatchers.IO) { searchDownloadedTracks(query, store.files.downloaded(), type) }
                    }
                    val merged = SearchResults(
                        (local.tracks + cached?.tracks.orEmpty()).distinctBy { it.id },
                        (local.cards + cached?.cards.orEmpty()).distinctBy { it.key },
                        cached?.best,
                        hasMore = false,
                    )
                    searchPages[filter] = SearchPage(merged, 0)
                    searchRows()
                    return@action
                }
            }
            if (debounce) delay(300)
            val found = if (type == "lyrics") {
                val player = controller
                val queue = if (player == null) emptyList() else (0 until minOf(player.mediaItemCount, 500)).mapNotNull { QueueItems.track(player.getMediaItemAt(it)) }
                val local = if (page == 0) store.localLyricsSearch(query, queue) else emptyList()
                val external = if (page == 0 && !store.offline) optional { store.lyricsMatches(query) }.orEmpty() else emptyList()
                val highlights = local + external
                val remote = if (store.offline) null else try {
                    store.online { search(query, "track", page) }
                } catch (error: java.io.IOException) {
                    if (highlights.isEmpty()) throw error
                    null
                }
                SearchResults((highlights + remote?.tracks.orEmpty()).distinctBy { it.id }, emptyList(),
                    hasMore = remote?.let { it.hasMore ?: (it.tracks.size >= 25) } ?: false)
            } else try {
                store.searchPage(query, type, page)
            } catch (error: java.io.IOException) {
                if (append || (error is MusicError && error.status in setOf(401, 403, 404))) throw error
                val local = withContext(Dispatchers.IO) { searchDownloadedTracks(query, store.files.downloaded(), type) }
                if (local.tracks.isEmpty() && local.cards.isEmpty() && hasNetwork()) throw error
                local
            }
            val more = found.hasMore ?: (found.tracks.size + found.cards.size >= 25)
            val base = previous?.results
            val result = if (append && base != null) SearchResults(
                (base.tracks + found.tracks).distinctBy { it.id },
                (base.cards + found.cards).distinctBy { it.key },
                base.best, more
            ) else found.copy(hasMore = more)
            searchPages[filter] = SearchPage(result, page)
            searchRows(keepScroll = visibleResults)
        }
    }

    private fun searchType(index: Int) {
        if (index == searchFilter) return
        saveSearchPosition()
        searchFilter = index
        searchField?.hint = searchHint()
        loadSearch()
        updateSuggestions(searchText)
    }

    private fun emptySearch() = ui.pagePlaceholder(Symbol.SEARCH, "Найдётся всё", "Треки, альбомы, исполнители и плейлисты")

    private fun searchRows(keepScroll: Boolean = false, pagination: SearchPagination = SearchPagination.MORE) {
        val searchResult = searchPages[searchFilter]?.results ?: return
        val filterType = FILTERS[searchFilter].second
        val all = searchFilter == 0
        val podcastFilter = searchFilter == PODCAST_FILTER
        val trackIndex = FILTERS.indexOfFirst { it.second == "track" }
        val songs = searchResult.songs
        val episodes = searchResult.episodes
        val podcasts = searchResult.podcasts
        val searchContext = PlayContext("search", searchText, "Поиск")
        val podcastContext = PlayContext("search", searchText, "Подкасты")
        rows(buildList {
            if (all) searchResult.best?.let { best ->
                add(heading("Лучший результат"))
                val podcast = (best as? SearchBest.Song)?.track?.isPodcastEpisode == true
                add(Row.Layout { bestResult(best, if (podcast) episodes else songs, if (podcast) podcastContext else searchContext) })
            }
            if ((all || filterType in setOf("track", "downloaded", "lyrics")) && songs.isNotEmpty()) {
                if (all) add(if (songs.size > 5 || searchResult.hasMore == true) section("Треки", "Все") { searchType(trackIndex) } else heading("Треки"))
                val tracks = trackRows(songs, searchContext)
                addAll(if (all) tracks.take(5) else tracks)
            }
            listOf(Kind.ARTIST to "artist", Kind.ALBUM to "album", Kind.PLAYLIST to "playlist").forEach { (kind, kindType) ->
                val kindFilter = FILTERS.indexOfFirst { it.second == kindType }
                if (!all && searchFilter != kindFilter) return@forEach
                val group = searchResult.cards.filter { it.kind == kind && !it.isPodcast }
                if (group.isNotEmpty()) {
                    val label = when (kind) {
                        Kind.ARTIST -> "Исполнители"; Kind.ALBUM -> "Альбомы"; Kind.PLAYLIST -> "Плейлисты"
                        else -> kind.label
                    }
                    if (all) {
                        add(if (group.size > 3 || searchResult.hasMore == true) section(label, "Все") { searchType(kindFilter) } else heading(label))
                        add(shelfRow(group))
                    } else addAll(gridRows(group))
                }
            }
            if (all || podcastFilter) {
                if (podcasts.isNotEmpty()) {
                    if (all) {
                        add(section("Подкасты", "Все") { searchType(PODCAST_FILTER) })
                        add(shelfRow(podcasts))
                    } else addAll(gridRows(podcasts))
                }
                if (episodes.isNotEmpty()) {
                    add(if (all) section("Выпуски", "Все") { searchType(PODCAST_FILTER) } else heading("Выпуски"))
                    val tracks = trackRows(episodes, podcastContext)
                    addAll(if (all) tracks.take(5) else tracks)
                }
            }
            if (isEmpty()) add(Row.Layout {
                ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено",
                    when (filterType) {
                        "lyrics" -> "Попробуйте другую строку из песни."
                        "downloaded" -> "Скачайте треки для офлайн-поиска."
                        else -> ""
                    })
            })
            if (searchResult.hasMore == true && !all && !store.offline && hasNetwork() && filterType != "downloaded") add(Row.Layout {
                if (pagination == SearchPagination.LOADING) ui.searchPageProgress()
                else ui.row().apply {
                    gravity = Gravity.CENTER
                    val label = if (pagination == SearchPagination.RETRY) "Повторить загрузку" else "Показать ещё"
                    addView(ui.button(label) {
                        if (pageJob?.isActive != true) loadSearch(append = true)
                    }.apply {
                        setTextColor(ui.palette.accentText)
                        background = ui.touch()
                    })
                }
            })
        }, keepScroll)
    }

    private fun bestResult(best: SearchBest, tracks: List<Track>, context: PlayContext): View {
        val card = (best as? SearchBest.Entry)?.card
        val track = (best as? SearchBest.Song)?.track
        val title = card?.title ?: track?.title.orEmpty()
        val subtitle = if (card == null) listOfNotNull(
            if (track?.isPodcastEpisode == true) "Выпуск" else "Трек", track?.artistText?.takeIf(String::isNotBlank)
        ).joinToString(" · ") else listOf(if (card.isPodcast) "Подкаст" else card.kind.label, card.subtitle)
            .filter(String::isNotBlank).distinct().joinToString(" · ")
        val open = {
            if (card != null) openCard(card)
            else if (track != null) playTracks(tracks, tracks.indexOfFirst { it.id == track.id }, context)
        }
        return ui.column().apply {
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8))
            addView(ui.row().apply {
                setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
                background = ui.touch(ui.palette.panel, 20)
                pressFeedback(.97f)
                addView(ui.art(card?.cover ?: track?.cover, 180, card?.kind == Kind.ARTIST, 12),
                    LinearLayout.LayoutParams(ui.dp(76), ui.dp(76)))
                addView(ui.column().apply {
                    setPadding(ui.dp(14), 0, ui.dp(8), 0)
                    addView(ui.text(title, 19, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                    addView(ui.space(4)); addView(ui.line(subtitle, 14, ui.palette.muted))
                }, ui.weight())
                if (track != null) {
                    val icon = ui.icon(Symbol.PLAY, "Воспроизвести", Color.BLACK) {
                        if (currentTrack()?.id == track.id) toggle() else open()
                    }.apply { iconSize = 15 }
                    val bars = PlayingBars(this@MainActivity, Color.BLACK)
                    addView(FrameLayout(this@MainActivity).apply {
                        background = ui.touch(ui.palette.accent, 19)
                        pressFeedback(.92f)
                        isFocusable = true
                        addView(icon, FrameLayout.LayoutParams(-1, -1))
                        addView(bars, FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER))
                        setOnClickListener { if (currentTrack()?.id == track.id) toggle() else open() }
                        observePlayback {
                            val active = currentTrack()?.id == track.id && controller?.isPlaying == true
                            icon.visibility = if (active) View.GONE else View.VISIBLE
                            bars.visibility = if (active) View.VISIBLE else View.GONE
                            bars.running = active
                        }
                    }, LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)))
                } else {
                    addView(IconView(this@MainActivity, Symbol.BACK, ui.palette.muted).apply {
                        rotation = 180f
                        iconSize = 14
                    }, LinearLayout.LayoutParams(ui.dp(24), ui.dp(38)))
                }
                setOnClickListener { open() }
                isFocusable = true
            }, ui.full())
        }
    }

    private fun load(current: Route = route) {
        when (current.screen) {
            Screen.HOME -> homePage()
            Screen.SEARCH -> loadSearch()
            Screen.LIBRARY -> library()
            Screen.DOWNLOADS -> downloads()
            Screen.SETTINGS -> settings()
            Screen.LIKES, Screen.DISLIKES, Screen.HISTORY -> loadTracks(current.screen)
            Screen.ALBUMS, Screen.ARTISTS, Screen.PODCASTS, Screen.BOOKS -> collection(current.screen)
            Screen.DETAILS -> current.card?.let(::loadDetails)
            Screen.ARTIST_TRACKS -> current.card?.let { card ->
                preloadTrackChips("artist-tracks:${card.id}")
                val context = PlayContext("artist", card.id, card.title)
                loadRows(loading = {
                    listOf(Row.Layout { listHeader(emptyList(), context, null, card = card, loading = true) }, Row.Layout { ui.loadingRows() })
                }) {
                    val tracks = try {
                        store.online { artistTracks(card.id) }
                    } catch (error: java.io.IOException) {
                        if (error is MusicError && error.status in setOf(401, 403, 404)) throw error
                        store.downloadedForArtist(card).ifEmpty { throw error }
                    }
                    loadTrackChips("artist-tracks:${card.id}", tracks)
                    trackList = TrackList(tracks, context, card = card)
                    listRows(requireNotNull(trackList))
                }
            }
            Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE -> current.card?.let { artist -> artistFamiliar(artist, current.screen == Screen.ARTIST_WAVE) }
            Screen.SHELF -> rows(gridRows(current.shelf?.cards.orEmpty()))
            Screen.CLIPS -> loadRows { store.online { clips() }.map(::entry).ifEmpty { listOf(note("Клипов пока нет")) } }
            Screen.CONCERTS -> loadConcerts()
            Screen.WAVE_ROOMS -> loadRooms()
            Screen.STATIONS -> loadRows {
                store.online { stations() }.flatMap { shelf ->
                    listOf(heading(shelf.title)) + waveGridRows(shelf.cards)
                }
            }
            Screen.KIDS -> loadKids()
            Screen.STATS -> stats()
            Screen.DEVICES -> devices()
            Screen.HIDDEN_ARTISTS -> hiddenArtists()
            Screen.STORAGE -> storage()
            Screen.REPLACEMENT -> current.replacement?.let(::replacement)
            Screen.CHANGES -> changes()
            Screen.ERROR_LOG -> errorLogRows()
            Screen.PLAYER_ACTIONS -> playerActionsSettings()
            Screen.APP_ICON -> appIconSettings()
            Screen.ICON_STUDIO -> iconStudioSettings()
        }
    }

    private fun homePage(force: Boolean = false) {
        showHome()
        if (homeLoaded && !force) return
        pageJob?.cancel()
        pageJob = action(onError = {
            refreshLayout?.setRefreshing(false)
            homeError = it
            showHome(keepScroll = true)
        }) {
            loadingHome = true
            try {
                if (home == null) {
                    home = store.cachedHome()
                    showHome(keepScroll = true)
                }
                if (store.offline) return@action
                val loaded = store.home()
                if (loaded.hasContent || home?.hasContent != true) home = loaded
                if (home?.trends.isNullOrEmpty()) trending = false
                homeLoaded = true
                homeError = null
            } finally {
                loadingHome = false
                refreshLayout?.setRefreshing(false)
            }
            showHome(keepScroll = true)
        }
    }

    private fun showHome(keepScroll: Boolean = false) {
        val page = home ?: HomePage()
        val offlineOrError = store.offline || homeError != null
        val downloaded = if (!trending && offlineOrError) store.files.downloaded().size else -1
        val showWheel = store.preferences.getBoolean("waveWheel", true)
        val key = HomeRowsKey(home, trending, store.offline, homeError, downloaded, loadingHome, showWheel)
        val cached = cachedHomeRows
        if (cachedHomeKey == key && cached != null) {
            if (keepScroll && pageHasRows && adapter?.count == cached.size) {
                syncHomeWaveBackdrop()
                return
            }
            rows(cached, keepScroll)
            syncHomeWaveBackdrop()
            return
        }
        val shelves = if (trending) page.trends else page.personal
        val stations = shelves.flatMap { it.cards }.filter { it.kind == Kind.WAVE }.distinctBy { it.key }
        val built = buildList {
            if (page.trends.isNotEmpty()) add(Row.Layout(make = ::homeTabs))
            if (!trending) {
                add(Row.WaveHead)
                if (offlineOrError) {
                    add(shortcut(Symbol.DOWNLOAD, "Слушать скачанное",
                        if (downloaded <= 0) "Скачанной музыки пока нет" else "Скачано: ${trackCount(downloaded)}") { push(Screen.DOWNLOADS) })
                }
                if (!showWheel && stations.isNotEmpty()) add(Row.Layout(cache = true) {
                    val allWaves = ui.row().apply {
                        gravity = Gravity.CENTER
                        setPadding(ui.dp(15), 0, ui.dp(15), 0)
                        background = ui.glassTouch(20)
                        pressFeedback(.95f)
                        isFocusable = true
                        addView(IconView(this@MainActivity, Symbol.GRID, ui.palette.text).apply { iconSize = 12 },
                            LinearLayout.LayoutParams(ui.dp(13), ui.dp(13)).apply { marginEnd = ui.dp(7) })
                        addView(ui.line("Все волны", 15, ui.palette.text, bold = true))
                        setOnClickListener { push(Screen.STATIONS) }
                    }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(40)) }
                    val stationCovers = MutableList<CoverView?>(stations.size + 1) { null }
                    val stationTiles = listOf(allWaves) + stations.mapIndexed { index, station ->
                        stationChip(station, lazy = true) { stationCovers[index + 1] = it }
                    }
                    horizontal(stationTiles).also { scroll ->
                        lazyHorizontalCovers(scroll, stationTiles, stationCovers, listOf<String?>(null) + stations.map { it.cover }, 100)
                    }
                })
                if (page.recent.isNotEmpty()) {
                    add(section("Вы недавно слушали", "Все") { push(Screen.HISTORY) })
                    add(Row.Layout(cache = true) {
                        val recentCovers = page.recent.map { ui.art(null, 300) }
                        val recentTiles = page.recent.mapIndexed { index, track ->
                            ui.column().apply {
                                layoutParams = LinearLayout.LayoutParams(ui.dp(116), -2)
                                addView(recentCovers[index], ui.full(116))
                                addView(ui.space(8))
                                addView(ui.line(track.title, 14, bold = true))
                                addView(ui.space(4))
                                addView(ui.line(track.artistText, 12, ui.palette.muted))
                                background = ui.touch()
                                setOnClickListener { playTracks(page.recent, index, PlayContext(name = "История")) }
                                isFocusable = true
                            }
                        }
                        horizontal(recentTiles).also { scroll ->
                            lazyHorizontalCovers(scroll, recentTiles, recentCovers, page.recent.map { it.cover }, 300)
                        }
                    })
                }
            }
            addAll(shelfRows(shelves.map { it.copy(cards = it.cards.filterNot { card -> card.kind == Kind.WAVE }) }))
            if (loadingHome && shelves.isEmpty() && !store.offline) add(Row.Layout(make = ::homeSkeleton))
            if (homeError != null && !store.offline) add(shortcut(Symbol.REPEAT, "Обновить главную") { homePage(force = true) })
        }
        cachedHomeKey = key
        cachedHomeRows = built
        rows(built, keepScroll)
        syncHomeWaveBackdrop()
    }

    private fun syncHomeWaveBackdrop() {
        val backdrop = homeWaveBackdrop ?: return
        if (trending || route.screen != Screen.HOME) {
            backdrop.visibility = View.GONE
            return
        }
        backdrop.visibility = View.VISIBLE
        val pageList = list ?: return
        val headRow = waveHead?.view?.takeIf { it.parent === pageList }
        if (headRow != null) {
            backdrop.translationY = headRow.top + ui.dp(244) * 0.5f - ui.dp(540) * 0.5f + pageList.translationY
        } else {
            backdrop.translationY = -ui.dp(600).toFloat()
        }
    }

    private fun shelfRows(shelves: List<Shelf>) = buildList {
        for (shelf in shelves.filter { it.cards.isNotEmpty() }) {
            add(if (shelf.cards.size > 3) section(shelf.title, "Все") { openShelf(shelf) } else heading(shelf.title))
            add(shelfRow(shelf.cards))
        }
    }

    private fun homeTabs(): View {
        val seg = homeSegment ?: TuneGlassSegmentControl(this, ui).apply {
            setItems(listOf("Для вас", "Тренды"))
            onSelected = { idx ->
                val next = idx == 1
                if (trending != next) {
                    trending = next
                    showHome()
                    if (!trending) updateWaveContent()
                }
            }
            homeSegment = this
        }
        seg.setSelectedQuietly(if (trending) 1 else 0)
        (seg.parent as? ViewGroup)?.removeView(seg)
        return ui.column().apply {
            clipChildren = false
            clipToPadding = false
            setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(12))
            addView(seg, ui.full())
        }
    }

    private fun updateWordCard() {
        val track = currentTrack()
        val card = if (store.preferences.getBoolean("waveWords", true)) store.waveExtras.cards.value[track?.id] else null
        waveHead?.words?.bind(track, card)
    }

    private fun updateWaveContent() {
        if (route.screen != Screen.HOME || userId == null || trending) return
        val player = controller
        val context = QueueItems.context(player?.currentMediaItem)
        val seeds = context.item?.split(',')?.filter(String::isNotBlank).orEmpty().ifEmpty { listOf(MY_WAVE) }
        store.waveExtras.loadWheel(if (context.kind == "radio") seeds else listOf(MY_WAVE))
        if (player != null && context.wave != null) {
            val start = player.currentMediaItemIndex.coerceAtLeast(0)
            val upcoming = (start until minOf(start + 10, player.mediaItemCount)).mapNotNull { index ->
                val item = player.getMediaItemAt(index)
                if (QueueItems.context(item).wave == context.wave) QueueItems.track(item) else null
            }
            store.waveExtras.prefetch(context.wave, upcoming)
        } else store.waveExtras.prefetch(null, emptyList())
        updateWordCard()
    }

    private data class HeroState(
        val context: PlayContext,
        val active: Boolean,
        val playing: Boolean,
        val settings: List<String>,
    )

    private inner class HomeWaveHead {
        val view = ui.column().apply {
            clipChildren = false
            clipToPadding = false
        }
        val words = WaveWordsView(this@MainActivity)
        private val playingBars = PlayingBars(this@MainActivity, ui.palette.accentText)
        private val playingText = ui.line("", 14, ColorUtils.setAlphaComponent(ui.palette.text, 217), bold = true)
        private val playingRow = ui.row().apply {
            gravity = Gravity.CENTER
            visibility = View.INVISIBLE
            alpha = 0f
            setPadding(ui.dp(24), 0, ui.dp(24), 0)
            addView(playingBars, LinearLayout.LayoutParams(ui.dp(13), ui.dp(13)).apply { marginEnd = ui.dp(7) })
            addView(playingText)
        }
        private val playGlyph = PlayingBars(this@MainActivity, Color.BLACK).apply { visibility = View.INVISIBLE }
        private val playIcon = IconView(this@MainActivity, Symbol.PLAY, Color.BLACK).apply { iconSize = 18 }
        private val playLabel = ui.line("Слушать", 16, Color.BLACK, bold = true).apply { gravity = Gravity.CENTER }
        private val playSpacer = ui.line("Слушать", 16, Color.BLACK, bold = true).apply { visibility = View.INVISIBLE }
        private val tuneIcon = IconView(this@MainActivity, Symbol.SETTINGS, ui.palette.text).apply { iconSize = 18 }
        private var currentActive = false
        private val playButton = ui.row().apply {
            gravity = Gravity.CENTER
            val hPad = ui.dp(when {
                resources.configuration.screenWidthDp < 350 -> 14
                resources.configuration.screenWidthDp <= 370 -> 22
                else -> 26
            })
            setPadding(hPad, 0, hPad, 0)
            background = ui.touch(ui.palette.accent, 24)
            pressFeedback(.95f)
            isFocusable = true
            addView(FrameLayout(this@MainActivity).apply {
                addView(playIcon, FrameLayout.LayoutParams(-1, -1))
                addView(playGlyph, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)))
            addView(FrameLayout(this@MainActivity).apply {
                addView(playSpacer, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                addView(playLabel, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(7) })
            setOnClickListener {
                if (currentActive) toggle() else startWave(listOf(MY_WAVE), "Моя волна")
            }
        }
        private val tuneButton: View = ui.row().apply {
            val hPad = ui.dp(when {
                resources.configuration.screenWidthDp < 350 -> 14
                resources.configuration.screenWidthDp <= 370 -> 18
                else -> 20
            })
            gravity = Gravity.CENTER
            setPadding(hPad, 0, hPad, 0)
            background = ui.glassTouch(24)
            pressFeedback(.95f)
            isFocusable = true
            contentDescription = "Настроить"
            addView(tuneIcon, LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)))
            addView(ui.line("Настроить", 16, ui.palette.text, bold = true),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(7) })
            setOnClickListener { waveSettings() }
        }
        private val filterRow = ui.row().apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(16), 0, ui.dp(16), 0)
        }
        private val filterSlot = FrameLayout(this@MainActivity).apply {
            clipChildren = false
            clipToPadding = false
            addView(filterRow, FrameLayout.LayoutParams(-2, -1, Gravity.CENTER))
        }
        private val heroContent = ui.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            addView(playingRow, ui.full(20))
            addView(ui.space(10))
            addView(ui.line("Моя волна", 35, bold = true).apply { gravity = Gravity.CENTER })
            addView(ui.space(14))
            addView(ui.row().apply {
                gravity = Gravity.CENTER
                addView(playButton, LinearLayout.LayoutParams(-2, ui.dp(48)))
                addView(tuneButton, LinearLayout.LayoutParams(-2, ui.dp(48)).apply { marginStart = ui.dp(12) })
            })
            addView(ui.space(12))
            addView(filterSlot, ui.full(36))
        }
        private val hero = FrameLayout(this@MainActivity).apply {
            clipChildren = false
            clipToPadding = false
            addView(heroContent, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }
        private val wavesHeader = ui.row().apply {
            setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6))
            addView(ui.line("Волны", 22, bold = true), ui.weight())
            addView(ui.text("Все", 14, ui.palette.accentText, bold = true).apply {
                setPadding(ui.dp(10), ui.dp(8), 0, ui.dp(8))
                background = ui.touch()
                setOnClickListener { push(Screen.STATIONS) }
                isFocusable = true
            })
        }
        private val rail = ui.column()
        private var heroState: HeroState? = null
        private var lastPlayVisual: Boolean? = null
        private var lastSettings: List<String>? = null
        private var wheelState: Pair<List<WheelItem>, String?>? = null

        init {
            view.addView(hero, ui.full(244))
            view.addView(words, ui.full())
            view.addView(wavesHeader, ui.full())
            view.addView(rail, ui.full())
        }

        fun resumeGlow() = homeWaveBackdrop?.resumeIfPlaying()
        fun refreshVolume() = homeWaveBackdrop?.refreshVolume()

        private fun resolveWaveHex(context: PlayContext): String? {
            if (context.kind != "radio") return null
            val item = context.item ?: return null
            if (item == MY_WAVE) return null
            context.color?.takeIf(String::isNotBlank)?.let { return it }
            store.waveExtras.wheel.value.firstOrNull { it.card?.id == item }?.let { wheelItem ->
                return wheelItem.color?.takeIf(String::isNotBlank) ?: wheelItem.card?.color?.takeIf(String::isNotBlank)
            }
            home?.personal.orEmpty().asSequence().flatMap { it.cards.asSequence() }
                .firstOrNull { it.kind == Kind.WAVE && it.id == item }?.color?.takeIf(String::isNotBlank)?.let { return it }
            return null
        }

        private fun syncFilterChips(settings: List<String>) {
            if (lastSettings == settings) return
            val animated = lastSettings != null && playbackMotion.enabled && filterSlot.isAttachedToWindow
            lastSettings = settings
            if (animated) {
                val transition = android.transition.TransitionSet().apply {
                    addTransition(android.transition.Fade(android.transition.Fade.IN or android.transition.Fade.OUT))
                    addTransition(android.transition.ChangeBounds())
                    duration = 220
                }
                android.transition.TransitionManager.beginDelayedTransition(filterSlot, transition)
            }
            filterRow.removeAllViews()
            if (settings.isEmpty()) {
                filterRow.visibility = View.INVISIBLE
                return
            }
            filterRow.visibility = View.VISIBLE
            settings.forEachIndexed { idx, seed ->
                val title = WAVE_SETTING_LABELS[seed] ?: return@forEachIndexed
                val chip = ui.row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(ui.dp(11), ui.dp(6), ui.dp(9), ui.dp(6))
                    background = ui.glassTouch(16)
                    pressFeedback(.94f)
                    isFocusable = true
                    addView(ui.line(title, 13, ui.palette.text, bold = true))
                    addView(IconView(this@MainActivity, Symbol.CLOSE, ui.palette.muted).apply { iconSize = 10 },
                        LinearLayout.LayoutParams(ui.dp(11), ui.dp(11)).apply { marginStart = ui.dp(5) })
                    setOnClickListener {
                        val updated = store.preferences.getStringSet("waveSettings", emptySet()).orEmpty()
                            .filterNot { it == seed }.toSet()
                        store.preferences.edit().putStringSet("waveSettings", updated).apply()
                        bindHero()
                        if (currentActive) startWave(listOf(MY_WAVE), "Моя волна")
                    }
                }
                filterRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                    if (idx > 0) marginStart = ui.dp(6)
                })
            }
        }

        fun bindHero() {
            val player = controller
            val context = QueueItems.context(player?.currentMediaItem)
            val active = context.kind == "radio" && (context.item == MY_WAVE || context.item == null && context.name == "Моя волна")
            val isAnyPlaying = player?.let {
                it.isPlaying || (it.playWhenReady && it.playbackState != Player.STATE_ENDED && it.mediaItemCount > 0)
            } == true
            val playingWave = active && isAnyPlaying
            val settings = WAVE_SETTING_ORDER.filter { it in store.preferences.getStringSet("waveSettings", emptySet()).orEmpty() }
            currentActive = active

            homeWaveBackdrop?.let { glow ->
                glow.setWave(resolveWaveHex(context), "${context.kind}:${context.item.orEmpty()}")
                glow.playing = isAnyPlaying
            }
            view.post { syncHomeWaveBackdrop() }

            val state = HeroState(context, active, playingWave, settings)
            if (state == heroState) return
            heroState = state

            val other = if (!active && context.name.isNotBlank()) when (context.kind) {
                "radio" -> if (context.name.startsWith("Волна")) context.name else "Волна «${context.name}»"
                "album" -> "Альбом «${context.name}»"
                "playlist" -> "Плейлист «${context.name}»"
                else -> context.name
            } else null

            playingBars.running = isAnyPlaying
            if (other != null) {
                val caption = "Сейчас играет: $other"
                if (playingText.text != caption) playingText.text = caption
                if (playingRow.visibility != View.VISIBLE) {
                    playingRow.visibility = View.VISIBLE
                    if (playbackMotion.enabled && hero.isAttachedToWindow) {
                        playingRow.animate().cancel()
                        playingRow.alpha = 0f
                        playingRow.animate().alpha(1f).setDuration(220).start()
                    } else playingRow.alpha = 1f
                }
            } else if (playingRow.visibility == View.VISIBLE) {
                if (playbackMotion.enabled && hero.isAttachedToWindow) {
                    playingRow.animate().cancel()
                    playingRow.animate().alpha(0f).setDuration(180).withEndAction {
                        if (heroState?.active != false || heroState?.context?.name.isNullOrBlank()) {
                            playingRow.visibility = View.INVISIBLE
                        }
                    }.start()
                } else {
                    playingRow.alpha = 0f
                    playingRow.visibility = View.INVISIBLE
                }
            }

            val nextLabel = if (playingWave) "Пауза" else "Слушать"
            if (playLabel.text != nextLabel) playLabel.text = nextLabel
            if (lastPlayVisual != playingWave) {
                val shown = if (playingWave) playGlyph else playIcon
                val hidden = if (playingWave) playIcon else playGlyph
                shown.visibility = View.VISIBLE
                hidden.visibility = View.INVISIBLE
                playGlyph.running = playingWave
                if (lastPlayVisual != null && playbackMotion.enabled && hero.isAttachedToWindow) {
                    shown.animate().cancel()
                    shown.alpha = 0.3f
                    shown.scaleX = 0.78f
                    shown.scaleY = 0.78f
                    shown.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).start()
                }
                lastPlayVisual = playingWave
            }

            setIcon(tuneIcon, Symbol.SETTINGS, "Настроить",
                if (settings.isEmpty()) ui.palette.text else ui.palette.accentText)
            syncFilterChips(settings)
        }

        fun bindWheel() {
            val player = controller
            val ctx = QueueItems.context(player?.currentMediaItem)
            val key = ctx.item.takeIf { ctx.kind == "radio" }
            val showing = store.preferences.getBoolean("waveWheel", true)
            wavesHeader.visibility = if (showing) View.VISIBLE else View.GONE
            val items = if (showing) store.waveExtras.wheel.value.ifEmpty {
                listOf(WheelItem("WAVE", "", "Моя волна", Card(Kind.WAVE, MY_WAVE, "Моя волна", seeds = listOf(MY_WAVE)), "#E5A823"),
                    WheelItem("SETTING", "", "Настроить Мою волну", null))
            } else emptyList()
            val state = items to key
            if (state == wheelState) return
            wheelState = state
            rail.removeAllViews()
            if (items.isEmpty()) return
            val wheelItems = items.take(20)
            val covers = arrayOfNulls<CoverView>(wheelItems.size)
            val tiles = wheelItems.mapIndexed { index, item ->
                val active = item.card?.kind == Kind.WAVE && item.card.id == key
                ui.column().apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ui.dp(92), -2)
                    val circle = FrameLayout(this@MainActivity).apply {
                        val color = parseHexColor(item.color ?: item.card?.color) ?: ui.palette.lifted
                        background = ui.shape(color, 50).apply { if (active) setStroke(ui.dp(3), ui.palette.accent) }
                        val card = item.card
                        val size = if (active) 76 else 84
                        if (card?.cover != null) {
                            val coverView = ui.art(null, 200, circle = true, backdrop = false)
                            covers[index] = coverView
                            addView(coverView, FrameLayout.LayoutParams(ui.dp(size), ui.dp(size), Gravity.CENTER))
                        } else addView(IconView(this@MainActivity, if (card == null) Symbol.SETTINGS else Symbol.WAVE, ui.palette.text),
                            FrameLayout.LayoutParams(ui.dp(42), ui.dp(42), Gravity.CENTER))
                        if (active) addView(FrameLayout(this@MainActivity).apply {
                            background = ui.shape(ui.palette.accent, 17)
                            val bars = PlayingBars(this@MainActivity, Color.BLACK)
                            addView(bars, FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER))
                            observePlayback {
                                bars.running = controller?.isPlaying == true
                                contentDescription = if (bars.running) "Играет" else "Пауза"
                            }
                        }, FrameLayout.LayoutParams(ui.dp(34), ui.dp(34), Gravity.CENTER))
                    }
                    addView(circle, LinearLayout.LayoutParams(ui.dp(84), ui.dp(84)))
                    addView(ui.space(8))
                    addView(ui.text(item.title, 13, if (active) ui.palette.accentText else ui.palette.text, bold = true).apply {
                        maxLines = 2
                        gravity = Gravity.CENTER
                    }, ui.full())
                    pressFeedback(.92f)
                    setOnClickListener {
                        store.waveExtras.wheelEvent(item, "CLICK")
                        if (active) toggle()
                        else item.card?.let { startWave(it.seeds, it.title, item.color ?: it.color) } ?: waveSettings()
                    }
                    isFocusable = true
                }
            }
            val lane = horizontal(tiles)
            rail.addView(lane)
            fun reportVisible() {
                val visible = android.graphics.Rect()
                for ((index, item) in wheelItems.withIndex()) {
                    val tile = tiles[index]
                    if (tile.getLocalVisibleRect(visible) && visible.width() > tile.width / 2) store.waveExtras.wheelEvent(item, "VIEW")
                }
            }
            lazyHorizontalCovers(lane, tiles, covers.asList(), wheelItems.map { it.card?.cover }, 200, onScrollExtra = ::reportVisible)
        }
    }

    private fun openShelf(shelf: Shelf) {
        hideKeyboard()
        stack.addLast(Route(Screen.SHELF, shelf = shelf))
        render()
    }

    private fun homeSkeleton() = ui.row().apply {
        setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(12))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        repeat(3) {
            addView(View(this@MainActivity).apply { background = ui.shape(ui.palette.panel, 14) },
                LinearLayout.LayoutParams(0, ui.dp(105), 1f).apply { if (it > 0) marginStart = ui.dp(10) })
        }
        pulseWhileAttached()
    }

    private fun library() {
        val byName = store.preferences.getBoolean("playlistsByName", false)
        val sort = if (byName) compareBy<Card, String>(ruCollator) { it.title } else null
        fun playlistCards(items: List<Card>, own: Boolean) = (if (sort != null) items.sortedWith(sort) else items).map { card ->
            val sub = if (own) {
                if (card.trackCount > 0) trackCount(card.trackCount) else card.subtitle
            } else {
                if (card.trackCount > 0) "Добавлен · ${trackCount(card.trackCount)}" else "Добавлен в коллекцию"
            }
            card.copy(subtitle = sub)
        }
        val ownList = playlistCards(store.ownPlaylists.value, own = true)
        val savedList = playlistCards(store.savedPlaylists.value, own = false)
        val hasBoth = ownList.isNotEmpty() && savedList.isNotEmpty()
        if (!hasBoth) libraryPlaylistFilter = 0
        val displayed = when {
            !hasBoth || libraryPlaylistFilter == 0 -> ownList + savedList
            libraryPlaylistFilter == 1 -> ownList
            else -> savedList
        }
        val count = store.likes.value.size
        val downloaded = store.files.downloaded().size
        val queued = store.files.status.value.values.count { it.error == null }
        libraryQueuedCount = queued
        val downloadsValue = when {
            queued > 0 -> "в очереди: $queued"
            downloaded > 0 -> trackCount(downloaded)
            else -> "пока пусто"
        }
        fun playLikesQuick(shuffled: Boolean) {
            val uid = userId ?: return
            val ctx = PlayContext("playlist", "$uid:3", "Мне нравится")
            val currentCtx = QueueItems.context(controller?.currentMediaItem)
            if (!shuffled && currentTrack() != null && currentCtx.kind == "playlist" && currentCtx.item == ctx.item) {
                toggle()
                return
            }
            action {
                val tracks = store.likedTracks()
                val playable = tracks.indices.filter { store.canPlay(tracks[it]) }
                val start = if (shuffled) playable.randomOrNull() else playable.firstOrNull()
                if (start != null) playTracks(tracks, start, ctx, shuffle = shuffled) else toast("Нет доступных треков")
            }
        }
        fun gridTile(symbol: Symbol, title: String, subtitle: String?, click: () -> Unit): View = ui.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
            background = ui.touch(ui.palette.panel, 16)
            pressFeedback(.96f)
            isFocusable = true
            addView(IconView(this@MainActivity, symbol, ui.palette.text).apply {
                iconSize = 18
                background = ui.shape(ui.palette.lifted, 12)
            }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
            addView(ui.column().apply {
                setPadding(ui.dp(10), 0, 0, 0)
                addView(ui.line(title, 15, ui.palette.text, bold = true))
                subtitle?.takeIf(String::isNotBlank)?.let {
                    addView(ui.space(2))
                    addView(ui.line(it, 12, ui.palette.muted))
                }
            }, ui.weight())
            setOnClickListener { click() }
        }
        fun gridRow(left: () -> View, right: () -> View) = Row.Layout {
            ui.row().apply {
                setPadding(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(5))
                addView(left(), LinearLayout.LayoutParams(0, ui.dp(68), 1f))
                gap(this, 10)
                addView(right(), LinearLayout.LayoutParams(0, ui.dp(68), 1f))
            }
        }
        rows(buildList {
            availableUpdate?.let { update ->
                add(libraryEntry(Symbol.DOWNLOAD, "Доступна версия ${update.version}", "Обновить") { push(Screen.SETTINGS) })
            }
            add(Row.Layout {
                ui.column().apply {
                    setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(10))
                    addView(ui.row().apply {
                        setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
                        background = ui.touch(ui.palette.panel, 20)
                        pressFeedback(.98f)
                        isFocusable = true
                        addView(ui.symbolCover(Symbol.HEART_FILLED, 64, 14), LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)))
                        addView(ui.column().apply {
                            setPadding(ui.dp(14), 0, ui.dp(8), 0)
                            addView(ui.line("Мне нравится", 20, bold = true))
                            addView(ui.space(4))
                            addView(ui.line(trackCount(count), 14, ui.palette.muted))
                        }, ui.weight())
                        addView(ui.icon(Symbol.SHUFFLE, "Перемешать «Мне нравится»", ui.palette.text) { playLikesQuick(true) }.apply {
                            iconSize = 15
                            background = ui.glassTouch(19)
                        }, LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)))
                        gap(this, 8)
                        val likesPlay = ui.icon(Symbol.PLAY, "Слушать «Мне нравится»", Color.BLACK) { playLikesQuick(false) }.apply {
                            iconSize = 15
                            background = ui.touch(ui.palette.accent, 19)
                        }
                        val likesBars = PlayingBars(this@MainActivity, Color.BLACK).apply { visibility = View.INVISIBLE }
                        val likesPlaySlot = FrameLayout(this@MainActivity).apply {
                            background = ui.touch(ui.palette.accent, 19)
                            pressFeedback(.92f)
                            isFocusable = true
                            addView(likesPlay, FrameLayout.LayoutParams(-1, -1))
                            addView(likesBars, FrameLayout.LayoutParams(ui.dp(15), ui.dp(15), Gravity.CENTER))
                            setOnClickListener { playLikesQuick(false) }
                            observePlayback {
                                val now = QueueItems.context(controller?.currentMediaItem)
                                val active = currentTrack() != null && now.kind == "playlist" && now.item == "${userId.orEmpty()}:3" &&
                                    controller?.isPlaying == true
                                likesPlay.visibility = if (active) View.INVISIBLE else View.VISIBLE
                                likesBars.visibility = if (active) View.VISIBLE else View.INVISIBLE
                                likesBars.running = active
                                contentDescription = if (active) "Пауза" else "Слушать «Мне нравится»"
                            }
                        }
                        addView(likesPlaySlot, LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)))
                        setOnClickListener { push(Screen.LIKES) }
                    }, ui.full())
                }
            })
            add(gridRow(
                { gridTile(Symbol.DOWNLOAD_CIRCLE, "Скачанное", downloadsValue) { push(Screen.DOWNLOADS) } },
                { gridTile(Symbol.LIBRARY, "Альбомы", savedCount(Kind.ALBUM)?.let { plural(it.toInt(), "альбом", "альбома", "альбомов") } ?: "коллекция") { push(Screen.ALBUMS) } },
            ))
            add(gridRow(
                { gridTile(Symbol.MIC_MUSIC, "Исполнители", savedCount(Kind.ARTIST) ?: "подписки") { push(Screen.ARTISTS) } },
                { gridTile(Symbol.HISTORY, "История", "прослушанное") { push(Screen.HISTORY) } },
            ))
            val extraChips = buildList {
                add(Triple(Symbol.STATS, "Статистика") { push(Screen.STATS) })
                add(Triple(Symbol.MIC, "Подкасты") { push(Screen.PODCASTS) })
                add(Triple(Symbol.BOOK, "Аудиокниги") { push(Screen.BOOKS) })
                add(Triple(Symbol.BALLOON, "Детям") { push(Screen.KIDS) })
                add(Triple(Symbol.CONCERT, "Концерты") { push(Screen.CONCERTS) })
                val dislikesCount = store.dislikes.value.size
                if (dislikesCount > 0) add(Triple(Symbol.THUMB_DOWN, "Не нравится · $dislikesCount") { push(Screen.DISLIKES) })
                add(Triple(Symbol.PERSON_MINUS, "Скрытые") { push(Screen.HIDDEN_ARTISTS) })
            }
            add(Row.Layout {
                horizontal(extraChips.map { (symbol, title, click) ->
                    ui.row().apply {
                        gravity = Gravity.CENTER
                        setPadding(ui.dp(12), 0, ui.dp(14), 0)
                        background = ui.glassTouch(19)
                        pressFeedback(.95f)
                        isFocusable = true
                        addView(IconView(this@MainActivity, symbol, ui.palette.text).apply { iconSize = 15 },
                            LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)).apply { marginEnd = ui.dp(6) })
                        addView(ui.line(title, 14, ui.palette.text, bold = true))
                        setOnClickListener { click() }
                    }.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(38)) }
                }).apply { setPadding(0, ui.dp(8), 0, ui.dp(2)) }
            })
            add(Row.Layout {
                ui.row().apply {
                    setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(8))
                    addView(ui.text("Плейлисты", 22, bold = true), ui.weight())
                    addView(ui.row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ui.dp(8), ui.dp(10), ui.dp(8), ui.dp(10))
                        background = ui.touch()
                        addView(IconView(this@MainActivity, Symbol.SORT, ui.palette.muted).apply { iconSize = 13 },
                            LinearLayout.LayoutParams(ui.dp(14), ui.dp(14)).apply { marginEnd = ui.dp(4) })
                        addView(ui.text(if (byName) "По названию" else "Недавние", 14, ui.palette.muted, bold = true))
                        setOnClickListener { store.preferences.edit().putBoolean("playlistsByName", !byName).apply(); library() }
                        isFocusable = true
                    })
                    addView(ui.icon(Symbol.ADD, "Создать или импортировать плейлист", click = ::playlistActions).apply {
                        iconSize = 18
                        background = ui.glassTouch(18)
                    }, LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)))
                }
            })
            if (hasBoth) add(Row.Layout {
                val options = listOf("Все", "Мои", "Добавленные")
                horizontal(options.mapIndexed { idx, title ->
                    ui.chip(title, libraryPlaylistFilter == idx) {
                        libraryPlaylistFilter = idx
                        library()
                    }
                })
            })
            if (displayed.isEmpty()) add(note("Создайте плейлист или добавьте чужой в коллекцию."))
            else addAll(displayed.map(::entry))
        }, keepScroll = true)
        checkForUpdates()
    }

    private fun savedCount(kind: Kind) =
        store.savedCards.value.count { it.startsWith("${kind.name}:") }.takeIf { it > 0 }?.toString()

    private fun libraryEntry(symbol: Symbol, label: String, value: String? = null, click: () -> Unit) = Row.Layout {
        ui.row().apply {
            minimumHeight = ui.dp(58)
            setPadding(ui.dp(16), ui.dp(7), ui.dp(16), ui.dp(7))
            addView(IconView(this@MainActivity, symbol, ui.palette.text).apply {
                iconSize = 20
                background = ui.shape(ui.palette.lifted, 13)
            }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
            addView(ui.line(label, 17).apply { setPadding(ui.dp(14), 0, 0, 0) }, ui.weight())
            value?.let { addView(ui.line(it, 15, ui.palette.muted).apply { setPadding(0, 0, ui.dp(8), 0) }) }
            addView(IconView(this@MainActivity, Symbol.BACK, ui.palette.muted).apply { rotation = 180f; iconSize = 14 },
                LinearLayout.LayoutParams(ui.dp(18), ui.dp(36)))
            background = ui.touch()
            setOnClickListener { click() }
            isFocusable = true
        }
    }

    private fun loadTracks(screen: Screen) {
        val uid = userId ?: return
        val chipPlace = when (screen) {
            Screen.LIKES -> "likes"
            Screen.HISTORY -> "history"
            else -> null
        }
        chipPlace?.let(::preloadTrackChips)
        val context = PlayContext(if (screen == Screen.LIKES) "playlist" else "various",
            if (screen == Screen.LIKES) "$uid:3" else null, screen.label)
        val symbol = when (screen) {
            Screen.LIKES -> Symbol.HEART_FILLED
            Screen.DISLIKES -> Symbol.THUMB_DOWN
            else -> Symbol.CLOCK
        }
        fun trackRowsForPage(tracks: List<Track>): List<Row> {
            val data = TrackList(tracks, context, symbol)
            trackList = data
            chipPlace?.let { loadTrackChips(it, tracks) }
            return listRows(data)
        }
        loadRows(loading = {
            listOf(Row.Layout { listHeader(emptyList(), context, symbol, loading = true) }, Row.Layout { ui.loadingRows() })
        }) { showCached ->
            val onCached = showCached?.let { display -> { cached: List<Track> -> display(trackRowsForPage(cached)) } }
            val tracks = when (screen) {
                Screen.LIKES -> store.likedTracks(onCached)
                Screen.DISLIKES -> store.dislikedTracksList()
                else -> store.cachedTracks("history", onCached?.let { cb -> { cb(it) } }) { store.online { history() } }
            }
            trackRowsForPage(tracks)
        }
    }

    private fun artistFamiliar(artist: Card, wave: Boolean) {
        val chipPlace = "artist-familiar:${artist.id}:$wave"
        preloadTrackChips(chipPlace)
        val context = PlayContext("artist", "${artist.id}:$wave", artist.title)
        loadRows(loading = {
            listOf(Row.Layout { listHeader(emptyList(), context, null, card = artist, loading = true) }, Row.Layout { ui.loadingRows() })
        }) {
            val account = store.requireUser()
            val catalog = store.versions.artistInsertions(artist.id).first.toSet()
            val local = if (wave) store.listening.recentWave(account.uid, artist, catalog) else {
                catalog.mapNotNull { store.versions.synthetic(it) }.filter { track ->
                    track.id in store.likes.value || track.album?.key in store.savedCards.value
                }
            }
            val downloaded = store.downloadedForArtist(artist)
            val remote = try {
                store.cachedTracks("artist-familiar:${artist.id}:$wave") { store.online { artistFamiliar(artist.id, wave) } }
            } catch (error: java.io.IOException) {
                if (local.isEmpty() && downloaded.isEmpty()) throw error
                emptyList()
            }
            val selected = (remote + local + downloaded).distinctBy { it.id }
            loadTrackChips(chipPlace, selected)
            val data = TrackList(selected, context, card = artist)
            trackList = data
            listRows(data)
        }
    }

    private fun collection(screen: Screen) = loadRows(
        loading = { listOf(Row.Layout { ui.loadingGrid(circle = screen == Screen.ARTISTS) }) }
    ) { showCached ->
        if (screen == Screen.ARTISTS) {
            var cachedTop = emptyList<Card>()
            var cachedLiked = emptyList<Card>()
            fun publishCached() {
                if (cachedTop.isNotEmpty() || cachedLiked.isNotEmpty()) {
                    showCached?.invoke(collectionRows(screen, cachedLiked, cachedTop))
                }
            }
            coroutineScope {
                val topDeferred = async {
                    try {
                        store.topArtists(onCached = showCached?.let {
                            { cached -> cachedTop = cached; publishCached() }
                        })
                    } catch (_: java.io.IOException) {
                        emptyList()
                    }
                }
                val likedDeferred = async {
                    store.collection(Kind.ARTIST, onCached = showCached?.let {
                        { cached -> cachedLiked = cached; publishCached() }
                    })
                }
                collectionRows(screen, likedDeferred.await(), topDeferred.await())
            }
        } else {
            val cards = store.collection(Kind.ALBUM, onCached = showCached?.let { display ->
                { cached -> if (cached.isNotEmpty()) display(collectionRows(screen, cached)) }
            })
            collectionRows(screen, cards)
        }
    }

    private fun collectionRows(screen: Screen, cards: List<Card>, topArtists: List<Card> = emptyList()): List<Row> {
        val filtered = cards.filter { card ->
            when (screen) {
                Screen.PODCASTS -> card.releaseType == "podcast"
                Screen.BOOKS -> card.releaseType == "audiobook"
                Screen.ALBUMS -> card.releaseType !in setOf("podcast", "audiobook")
                else -> true
            }
        }
        val collator = java.text.Collator.getInstance(Locale.forLanguageTag("ru"))
        val ordered = when (store.preferences.getInt("collectionOrder:${screen.name}", 0)) {
            1 -> filtered.sortedWith(compareBy(collator) { it.title })
            2 -> filtered.sortedWith(compareBy(collator) { it.subtitle })
            else -> filtered
        }
        if (screen == Screen.ARTISTS && topArtists.isNotEmpty()) {
            return buildList {
                add(section("Ваш топ месяца"))
                addAll(gridRows(topArtists))
                if (ordered.isNotEmpty()) {
                    add(section("Вам нравятся"))
                    addAll(gridRows(ordered))
                }
            }
        }
        return gridRows(ordered).ifEmpty { listOf(note("В коллекции пока пусто")) }
    }

    private fun hiddenArtists(): Unit = loadRows {
        val uid = store.requireUser().uid
        val cards = store.online { dislikedArtists(uid) }
        cards.map { card ->
            shortcut(Symbol.PERSON_MINUS, card.title, "Вернуть в рекомендации") {
                action { store.hideArtist(card.id, false); if (route.screen == Screen.HIDDEN_ARTISTS) hiddenArtists() }
            }
        }.ifEmpty { listOf(note("Вы ещё не скрывали исполнителей")) }
    }

    private fun loadDetails(card: Card) = run {
        if (card.kind == Kind.PLAYLIST || (card.kind == Kind.ALBUM && !card.isPodcast) || card.kind == Kind.ARTIST) {
            preloadTrackChips("details:${card.key}")
        }
        loadRows(
        loading = { listOf(Row.Layout { pageHeader(MusicPage(card, emptyList()), context = null) }, Row.Layout { ui.loadingRows() }) }
    ) { showCached ->
        reorderJob?.join()
        val page = store.details(card, onCached = showCached?.let { display ->
            { cached ->
                details = cached
                if (card.kind == Kind.PLAYLIST || (card.kind == Kind.ALBUM && !card.isPodcast) || card.kind == Kind.ARTIST) {
                    loadTrackChips("details:${card.key}", cached.tracks)
                }
                display(detailRows(cached))
            }
        })
        details = page
        if (card.kind == Kind.PLAYLIST || (card.kind == Kind.ALBUM && !card.isPodcast) || card.kind == Kind.ARTIST) {
            loadTrackChips("details:${card.key}", page.tracks)
        }
        detailRows(page)
    }
    }

    private fun detailRows(page: MusicPage): List<Row> {
        val context = PlayContext(page.card.kind.name.lowercase(Locale.ROOT),
            if (page.card.kind == Kind.PLAYLIST) "${page.card.owner}:${page.card.id}" else page.card.id, page.card.title)
        val displayed = if (page.card.kind == Kind.ARTIST) page.tracks else visibleTracks(page.tracks)
        return buildList {
            add(Row.Layout(cache = true) { pageHeader(page, context) })
            if (page.card.kind != Kind.ARTIST && !reordering) {
                add(trackControlsRow(page.tracks, showDownloadedToggle = true))
            }
            if (page.card.kind != Kind.ARTIST && !reordering && hasActiveTrackFilter()) {
                add(filterStatusRow(page.tracks.size, displayed.size))
            }
            page.latestRelease?.let {
                add(heading("Последний релиз"))
                add(shelfRow(listOf(it)))
            }
            if (displayed.isNotEmpty()) {
                val owned = page.card.takeIf { it.kind == Kind.PLAYLIST && it.owner == userId }
                if (page.card.kind == Kind.ARTIST) {
                    val isOffline = store.offline || !hasNetwork()
                    val savedArtistTracks = if (isOffline) store.downloadedForArtist(page.card) else emptyList()
                    if (isOffline && savedArtistTracks.isNotEmpty()) {
                        add(heading("Скачанные треки"))
                        addAll(trackRows(savedArtistTracks, context))
                    } else {
                        add(section("Популярные треки", "Все") { push(Screen.ARTIST_TRACKS, page.card) })
                        if (trackChips.isNotEmpty()) add(trackChipsRow())
                        val chipIds = activeChipTracks()
                        if (chipIds != null) {
                            val filtered = page.tracks.filter { it.id in chipIds }
                            addAll(trackRows(filtered, context))
                        } else {
                            addAll(trackRows(page.tracks, context).take(5))
                        }
                    }
                } else if (page.card.isPodcast) {
                    add(heading("Выпуски"))
                    addAll(trackRows(displayed, context))
                } else if (page.card.kind == Kind.ALBUM && trackFilter.isBlank() && !onlyDownloaded && trackOrder == TrackOrder.ORIGINAL && selectedTrackChip == null) {
                    val disks = page.disks.takeIf { it.sum() == page.tracks.size } ?: listOf(page.tracks.size)
                    var start = 0
                    disks.forEachIndexed { disk, count ->
                        if (disks.size > 1) add(heading("Диск ${disk + 1}"))
                        repeat(count) { number ->
                            val index = start + number
                            val track = page.tracks[index]
                            add(Row.Music(track, { playTracks(page.tracks, index, context) }, { trackMenu(track, anchor = it) }, number + 1))
                        }
                        start += count
                    }
                    add(Row.Layout {
                        ui.column().apply {
                            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(6))
                            page.description?.takeIf(String::isNotBlank)?.let { label ->
                                addView(ui.text(label, 13, ui.palette.muted))
                                addView(ui.space(4))
                            }
                            addView(ui.text("${trackCount(page.tracks.size)} · ${durationSummary(page.tracks.sumOf { it.duration })}",
                                13, ui.palette.muted))
                            if (page.tracks.any { it.alternate && !it.catalog }) {
                                addView(ui.space(6))
                                addView(ui.row().apply {
                                    gravity = Gravity.CENTER_VERTICAL
                                    addView(IconView(this@MainActivity, Symbol.UNLOCK, ui.palette.muted).apply { iconSize = 13 },
                                        LinearLayout.LayoutParams(ui.dp(14), ui.dp(14)).apply { marginEnd = ui.dp(6) })
                                    addView(ui.text("Есть треки без цензуры", 13, ui.palette.muted))
                                })
                            }
                        }
                    })
                } else addAll(trackRows(displayed, context, owned))
            } else if (page.card.kind != Kind.ARTIST) add(Row.Layout {
                val ownPlaylist = page.card.kind == Kind.PLAYLIST && page.card.owner == userId
                when {
                    page.tracks.isNotEmpty() -> ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено")
                    ownPlaylist -> ui.pagePlaceholder(Symbol.QUEUE, "В плейлисте пока пусто",
                        "Добавляйте треки через их меню: «Добавить в плейлист».")
                    else -> ui.pagePlaceholder(Symbol.QUEUE, "Здесь пока пусто")
                }
            })
            if (page.card.kind == Kind.ARTIST) {
                add(libraryEntry(Symbol.HEART, "У вас в коллекции") { push(Screen.ARTIST_COLLECTION, page.card) })
                add(libraryEntry(Symbol.WAVE, "Слушали в Волне") { push(Screen.ARTIST_WAVE, page.card) })
            }
            page.shelves.filter { it.cards.isNotEmpty() }.forEach { shelf ->
                if (shelf.cards.all { it.kind == Kind.CONCERT }) {
                    add(heading(shelf.title))
                    addAll(shelf.cards.map(::concertRow))
                } else {
                    add(if (shelf.cards.size > 3) section(shelf.title, "Все") { openShelf(shelf) } else heading(shelf.title))
                    add(shelfRow(shelf.cards))
                }
            }
            if (page.card.kind == Kind.ARTIST && page.extraTracks.isNotEmpty()) {
                add(if (page.extraTracks.size > 5) section("Добавленные треки", "Все") { push(Screen.ARTIST_TRACKS, page.card) } else heading("Добавленные треки"))
                addAll(trackRows(page.extraTracks, context).take(5))
            }
            if (page.card.kind == Kind.ARTIST) page.description?.takeIf(String::isNotBlank)?.let { about ->
                add(heading("Об исполнителе"))
                add(Row.Layout {
                    var expanded = false
                    lateinit var bio: TextView
                    lateinit var more: TextView
                    ui.column().apply {
                        setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(14))
                        bio = ui.text(about, 15, ColorUtils.setAlphaComponent(ui.palette.text, 196)).apply {
                            maxLines = 3
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setLineSpacing(ui.dp(2).toFloat(), 1f)
                        }
                        more = ui.text("Читать дальше", 15, ui.palette.accentText, bold = true).apply {
                            setPadding(0, ui.dp(8), 0, 0)
                            visibility = View.GONE
                        }
                        addView(bio, ui.full())
                        addView(more)
                        bio.post {
                            val truncated = bio.layout?.let { layout ->
                                layout.lineCount > 0 && layout.getEllipsisCount(layout.lineCount - 1) > 0
                            } == true
                            if (truncated && !expanded) more.visibility = View.VISIBLE
                        }
                        background = ui.touch()
                        setOnClickListener {
                            if (more.visibility != View.VISIBLE && !expanded) return@setOnClickListener
                            expanded = !expanded
                            bio.maxLines = if (expanded) Int.MAX_VALUE else 3
                            bio.ellipsize = if (expanded) null else android.text.TextUtils.TruncateAt.END
                            more.text = if (expanded) "Свернуть" else "Читать дальше"
                            more.visibility = View.VISIBLE
                        }
                    }
                })
            }
        }
    }

    private fun pageHeader(page: MusicPage, context: PlayContext?): View = ui.column().apply {
        val card = page.card
        val artist = card.kind == Kind.ARTIST
        val gradient = SmoothGradientDrawable(ui.palette.panel, ui.palette.background)
        background = gradient
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
        val size = minOf(if (artist) 190 else 168, resources.configuration.screenWidthDp - 60).coerceAtLeast(100)
        addView(ui.art(card.cover, 800, artist, 18) { tone ->
            val top = if (ui.palette.light) ColorUtils.blendARGB(tone, ui.palette.background, .70f) else tone
            gradient.setColors(top, ui.palette.background)
            if (route.card?.key == card.key) {
                detailTone = top
                updateDetailChrome()
            }
        }.apply {
            elevation = ui.dp(11).toFloat()
            if (context != null && card.kind == Kind.PLAYLIST && card.owner == userId) {
                contentDescription = "Сменить обложку"
                setOnClickListener { mediaPickerPlaylist = card; playlistCoverDocument.launch("image/*") }
                isFocusable = true
                pressFeedback(.96f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
        },
            LinearLayout.LayoutParams(ui.dp(size), ui.dp(size)))
        addView(ui.space(14))
        val kind = when (card.releaseType) {
            "single" -> "Сингл"
            "compilation" -> "Сборник"
            "podcast" -> "Подкаст"
            else -> card.kind.label
        }
        addView(ui.text(kind.uppercase(Locale.forLanguageTag("ru")), 11, ui.palette.muted, bold = true).apply {
            gravity = Gravity.CENTER
            letterSpacing = .09f
        })
        addView(ui.space(6))
        addView(ui.text(card.title, if (artist) 30 else 26, bold = true).apply {
            id = DETAIL_HEADER_TITLE
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (card.kind != Kind.PLAYLIST && card.subtitle.isNotBlank()) {
            addView(ui.space(6))
            val mainArtist = if (card.kind == Kind.ALBUM) {
                page.tracks.firstOrNull()?.artists?.firstOrNull { it.id.isNotBlank() && card.subtitle.contains(it.title, ignoreCase = true) }
            } else null
            addView(ui.text(card.subtitle, 15, ui.palette.muted, bold = true).apply {
                gravity = Gravity.CENTER
                if (mainArtist != null) {
                    background = ui.touch()
                    pressFeedback(.96f)
                    setOnClickListener { openCard(mainArtist) }
                }
            })
        }
        if (!artist && context == null) {
            addView(ui.space(6))
            addView(ui.loadingShape(), LinearLayout.LayoutParams(ui.dp(102), ui.dp(13)))
        } else if (!artist && page.tracks.isNotEmpty()) {
            val parts = buildList {
                if (card.kind == Kind.PLAYLIST && card.owner != userId && card.subtitle.isNotBlank() && card.subtitle != "Плейлист") add(card.subtitle)
                add(trackCount(page.tracks.size, episodes = card.isPodcast))
                if (card.kind != Kind.ALBUM) add(durationSummary(page.tracks.sumOf { it.duration }))
            }
            addView(ui.space(6))
            addView(ui.text(parts.joinToString(" · "), 13, ui.palette.muted).apply { gravity = Gravity.CENTER })
        }
        page.description?.takeIf { !artist && it.isNotBlank() }?.let { addView(ui.text(it, 14, ui.palette.muted).apply {
            maxLines = 3
            gravity = Gravity.CENTER
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, ui.dp(4), 0, 0)
        }) }
        addView(ui.space(14))
        val readyContext = context ?: run {
            addView(ui.loadingTrackControls(), ui.full())
            return@apply
        }
        addView(ui.row().apply {
            gravity = Gravity.CENTER
            if (artist) {
                val liked = card.key in store.savedCards.value
                addView(roundIcon(if (liked) Symbol.HEART_FILLED else Symbol.HEART, if (liked) "Убрать из коллекции" else "В коллекцию",
                    if (liked) ui.palette.accent else ui.palette.text) { action { store.save(card) } })
                gap(this, 14)
                addView(playPill({ activeChipTracks()?.let { ids -> page.tracks.filter { it.id in ids } } ?: page.tracks }, readyContext))
                gap(this, 14)
                addView(roundIcon(Symbol.WAVE, "Волна исполнителя") { startWave(listOf("artist:${card.id}"), card.title) })
            } else addTrackControls(this, page.tracks, readyContext) { visibleTracks(page.tracks) }
        }, ui.full())
    }

    private fun updateHeaderTitle(current: Route, page: android.widget.AbsListView, first: Int) {
        val title = toolbarTitle ?: return
        val caption = when (current.screen) {
            Screen.DETAILS -> details?.card?.title ?: current.card?.title.orEmpty()
            Screen.ARTIST_TRACKS -> current.card?.title.orEmpty().ifBlank { current.screen.label }
            else -> current.screen.label
        }
        if (title.text != caption) title.text = caption
        val header = page.getChildAt(0)
        val heading = header?.findViewById<TextView>(DETAIL_HEADER_TITLE)
        val alpha = when {
            first > 0 -> 1f
            heading == null -> 0f
            else -> {
                val bottom = header.top + heading.bottom
                val range = ui.dp(34)
                if (playbackMotion.enabled) (1f - bottom.toFloat() / range).coerceIn(0f, 1f)
                else if (bottom <= 0) 1f else 0f
            }
        }
        title.alpha = alpha
        title.importantForAccessibility = if (alpha >= .5f) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun updateDetailChrome() {
        val bar = detailToolbar ?: return
        val list = list ?: return
        val offset = -(list.getChildAt(0)?.top ?: 0)
        val blend = if (list.firstVisiblePosition > 0) 1f else (offset.toFloat() / ui.dp(132)).coerceIn(0f, 1f)
        val background = ui.palette.background
        val color = androidx.core.graphics.ColorUtils.blendARGB(detailTone ?: background, background, blend)
        if (detailChrome == color) return
        detailChrome = color
        bar.setBackgroundColor(color)
        updateSystemBars()
    }

    private fun downloads() {
        val running = store.files.status.value.values.toList()
        downloadRows = running.map { Triple(it.track.id, it.error, it.exhausted) }
        val saved = store.files.downloaded()
        preloadTrackChips("downloads")
        loadTrackChips("downloads", saved)
        val diskKey = saved.size to store.files.revision.value
        if (saved.isEmpty()) {
            downloadsDiskBytes = 0L
            downloadsDiskKey = diskKey
        } else if (downloadsDiskKey != diskKey) {
            downloadsDiskKey = diskKey
            downloadsDiskJob?.cancel()
            downloadsDiskJob = action(onError = {}) {
                val total = store.files.diskUsage().sumOf { it.second }
                downloadsDiskBytes = total
                if (route.screen == Screen.DOWNLOADS) downloads()
            }
        }
        val downloadContext = PlayContext(name = Screen.DOWNLOADS.label)
        rows(buildList {
            add(Row.Layout { listHeader(saved, downloadContext, Symbol.DOWNLOAD, diskBytes = downloadsDiskBytes) })
            add(trackControlsRow(saved, showDownloadedToggle = false))
            if (running.isNotEmpty()) {
                val paused = store.files.paused.value
                val active = running.any { it.error == null }
                val failed = running.filter { it.error != null }
                val label = when {
                    !active -> "Не удалось скачать"
                    paused -> "На паузе"
                    else -> store.files.networkWait.value?.label ?: "Скачивание"
                }
                add(when {
                    active -> section(label, if (paused) "Продолжить" else "Пауза") { store.files.setPaused(!paused) }
                    failed.isNotEmpty() -> section(label, "Повторить все") { action { store.files.enqueue(failed.map { it.track }) } }
                    else -> heading(label)
                })
                running.forEach { state ->
                    add(Row.Layout {
                        val latest = store.files.status.value[state.track.id] ?: state
                        downloadStatusRow(latest)
                    })
                }
                if (active && failed.isNotEmpty()) add(shortcut(Symbol.REPEAT, "Повторить ошибки") {
                    action { store.files.enqueue(failed.map { it.track }) }
                })
                if (failed.isNotEmpty()) add(shortcut(Symbol.CLOSE, "Очистить ошибки") {
                    store.files.clearFailed()
                })
                if (active) add(shortcut(Symbol.CLOSE, "Отменить загрузки") { store.files.cancelDownloads() })
            }
            if (saved.isEmpty() && running.isEmpty()) add(Row.Layout {
                ui.pagePlaceholder(Symbol.DOWNLOAD_CIRCLE, "Пока ничего не скачано",
                    "Выберите «Скачать» в меню трека, чтобы слушать его без интернета.")
            })
            else {
                val displayed = visibleTracks(saved)
                if (hasActiveTrackFilter()) add(filterStatusRow(saved.size, displayed.size))
                if (displayed.isEmpty() && saved.isNotEmpty()) add(Row.Layout {
                    ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено")
                })
                else addAll(trackRows(displayed, downloadContext))
            }
        }, keepScroll = true)
    }

    private fun downloadLabel(state: DownloadStatus): String {
        val status = when {
            state.error != null -> if (state.exhausted) "${state.error} · повторите вручную" else state.error
            state.percent != null -> "Скачивается · ${state.percent}%"
            else -> "В очереди"
        }
        val artist = state.track.artistText
        return if (artist.isNotBlank()) "$artist · $status" else status
    }

    private fun downloadStatusRow(state: DownloadStatus): View {
        val track = state.track
        fun showOptions(anchor: View) {
            val actions = mutableListOf(
                MenuAction("Скопировать название", Symbol.COPY) { copyTrackTitle(track) },
            )
            if (state.error != null) {
                actions += MenuAction("Повторить загрузку", Symbol.REPEAT) {
                    action { store.files.enqueue(listOf(track), automatic = false) }
                }
            }
            if (store.externalFallbackEnabled && !store.offline && !store.versions.isSyntheticTrackId(track.id)) {
                actions += MenuAction("Варианты из других сервисов", Symbol.LINK) { showExternalVariants(track) }
            }
            if (state.error != null) {
                actions += MenuAction("Убрать из списка", Symbol.CLOSE, destructive = true) {
                    store.files.dismissFailed(track.id)
                }
            }
            actionMenu(anchor, actions)
        }
        return ui.row().apply {
            tag = track.id
            background = ui.touch()
            minimumHeight = ui.dp(60)
            setPadding(ui.dp(16), ui.dp(5), ui.dp(8), ui.dp(5))
            if (track.cover != null) {
                addView(ui.art(track.cover, 100, corner = 8, trackId = track.id), LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
            } else {
                val glyph = IconView(this@MainActivity, if (state.error == null) Symbol.DOWNLOAD else Symbol.REPEAT, ui.palette.text)
                glyph.background = ui.shape(ui.palette.lifted)
                glyph.iconSize = 22
                addView(glyph, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
            }
            addView(ui.column().apply {
                setPadding(ui.dp(12), 0, ui.dp(4), 0)
                addView(ui.line(track.title, 15, bold = true))
                addView(ui.space(4))
                addView(ui.line(downloadLabel(state), 12, ui.palette.muted).apply { tag = DOWNLOAD_PROGRESS })
            }, ui.weight())
            lateinit var more: IconView
            more = ui.icon(Symbol.MORE, "Действия с «${track.title}»", ui.palette.muted) {
                showOptions(more)
            }.apply { iconSize = 18 }
            addView(more, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
            setOnClickListener {
                if (state.error != null) action { store.files.enqueue(listOf(track), automatic = false) }
            }
            setOnLongClickListener {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showOptions(more)
                true
            }
            isFocusable = true
        }
    }

    private fun updateDownloadRows() {
        val states = store.files.status.value
        if (downloadRows != states.values.map { Triple(it.track.id, it.error, it.exhausted) }) {
            downloads()
            return
        }
        val page = list ?: return
        for (index in 0 until page.childCount) {
            val row = page.getChildAt(index)
            val id = row.tag as? String ?: continue
            val state = states[id] ?: continue
            val label = row.findViewWithTag<TextView>(DOWNLOAD_PROGRESS) ?: continue
            val text = downloadLabel(state)
            if (label.text != text) label.text = text
        }
    }

    private fun listRows(data: TrackList): List<Row> = buildList {
        add(Row.Layout { listHeader(data.tracks, data.context, data.art, data.card, diskBytes = data.diskBytes) })
        if (!reordering) {
            add(trackControlsRow(data.tracks, showDownloadedToggle = route.screen != Screen.DOWNLOADS))
        }
        val visible = visibleTracks(data.tracks)
        if (hasActiveTrackFilter()) {
            add(filterStatusRow(data.tracks.size, visible.size))
        }
        if (visible.isEmpty()) add(Row.Layout {
            if (data.tracks.isEmpty()) ui.pagePlaceholder(Symbol.QUEUE, "Здесь пока пусто")
            else ui.pagePlaceholder(Symbol.SEARCH, "Ничего не найдено")
        })
        else {
            val rows = trackRows(visible, data.context)
            var lastDate: String? = null
            rows.forEach { row ->
                val date = row.track.historyDate
                if (route.screen == Screen.HISTORY && trackOrder == TrackOrder.ORIGINAL && date != null && date != lastDate) {
                    add(heading(historyDate(date)))
                    lastDate = date
                }
                add(row)
            }
        }
    }

    private fun historyDate(value: String): String {
        val date = optional { java.time.LocalDate.parse(value) } ?: return value
        val today = java.time.LocalDate.now()
        if (date == today) return "Сегодня"
        if (date == today.minusDays(1)) return "Вчера"
        val format = java.time.format.DateTimeFormatter.ofPattern(if (date.year == today.year) "d MMMM" else "d MMMM yyyy",
            Locale.forLanguageTag("ru"))
        return date.format(format)
    }

    private fun activeChipTracks(): Set<String>? =
        selectedTrackChip?.let { id -> trackChips.firstOrNull { it.id == id }?.trackIds }

    private fun hasActiveTrackFilter(): Boolean =
        trackFilter.isNotBlank() || onlyDownloaded || selectedTrackChip != null || trackOrder != TrackOrder.ORIGINAL

    private fun clearTrackFilter() {
        trackOrder = TrackOrder.ORIGINAL
        onlyDownloaded = false
        selectedTrackChip = null
        if (filterBar != null) hideTrackFilter()
        else {
            trackFilter = ""
            updateTrackFilter()
        }
    }

    private fun filterStatusRow(total: Int, visible: Int): Row.Layout = Row.Layout {
        val filtered = onlyDownloaded || selectedTrackChip != null || trackFilter.isNotBlank()
        val label = if (filtered) "Показано $visible из $total" else "Сортировка: ${trackOrder.label}"
        ui.column().apply {
            setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(8))
            addView(ui.row().apply {
                setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
                background = ui.shape(ui.palette.panel, 12)
                addView(ui.line(label, 13, ui.palette.muted).apply {
                    fontFeatureSettings = "tnum"
                }, ui.weight())
                addView(ui.text("Сбросить", 13, ui.palette.accentText, bold = true).apply {
                    setPadding(ui.dp(10), ui.dp(2), 0, ui.dp(2))
                    background = ui.touch()
                    isFocusable = true
                    setOnClickListener { clearTrackFilter() }
                })
            }, ui.full())
        }
    }

    private fun chooseTrackOrder(all: List<Track>) {
        val hasDates = all.any { item -> item.addedAt != null }
        val choices = TrackOrder.entries.filter { it !in setOf(TrackOrder.RECENT, TrackOrder.OLDEST) || hasDates }
        val currentIdx = choices.indexOf(trackOrder).coerceAtLeast(0)
        choose("Сортировка", choices.map { it.label }, currentIdx) {
            trackOrder = choices[it]
            updateTrackFilter()
        }
    }

    private fun trackControlsRow(allTracks: List<Track>, showDownloadedToggle: Boolean = true): Row.Layout = Row.Layout {
        val sortActive = trackOrder != TrackOrder.ORIGINAL
        val buttons = mutableListOf<View>()
        fun pill(icon: Symbol?, label: String, active: Boolean, iconSizeDp: Int = 12, click: () -> Unit): View {
            val fg = if (active) Color.BLACK else ui.palette.text
            return ui.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ui.dp(32)
                setPadding(ui.dp(12), 0, ui.dp(12), 0)
                background = ui.glassTouch(16, active = active)
                pressFeedback(.95f)
                isFocusable = true
                if (icon != null) {
                    addView(IconView(this@MainActivity, icon, fg).apply { iconSize = iconSizeDp },
                        LinearLayout.LayoutParams(ui.dp(iconSizeDp + 1), ui.dp(iconSizeDp + 1)).apply { marginEnd = ui.dp(5) })
                }
                addView(ui.line(label, 13, fg, bold = true))
                setOnClickListener { click() }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, ui.dp(32))
            }
        }
        buttons += pill(Symbol.SORT, if (sortActive) trackOrder.label else "Порядок", sortActive, iconSizeDp = 11) {
            chooseTrackOrder(allTracks)
        }
        if (showDownloadedToggle) {
            buttons += pill(Symbol.DOWNLOAD_CIRCLE, "Скачанные", onlyDownloaded, iconSizeDp = 12) {
                onlyDownloaded = !onlyDownloaded
                updateTrackFilter()
            }
        }
        val activeChipIndexStart = buttons.size
        trackChips.forEach { filter ->
            buttons += pill(null, filter.name, selectedTrackChip == filter.id) {
                selectedTrackChip = if (selectedTrackChip == filter.id) null else filter.id
                updateTrackFilter()
            }
        }
        val selectedIdx = selectedTrackChip?.let { id ->
            trackChips.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { activeChipIndexStart + it }
        }
        horizontal(buttons).apply {
            setPadding(0, ui.dp(2), 0, ui.dp(8))
            if (selectedIdx != null) addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val chip = buttons.getOrNull(selectedIdx) ?: return@addOnLayoutChangeListener
                if (chip.right > scrollX + width || chip.left < scrollX) {
                    scrollTo((chip.left - ui.dp(16)).coerceAtLeast(0), 0)
                }
            }
        }
    }

    private fun preloadTrackChips(key: String) {
        if (trackChips.isEmpty()) {
            val cached = store.cachedTrackFiltersInMemory(key).orEmpty()
            if (cached.isNotEmpty()) {
                trackChips = cached
                if (selectedTrackChip != null && cached.none { it.id == selectedTrackChip }) {
                    selectedTrackChip = null
                }
            }
        }
    }

    private fun loadTrackChips(key: String, tracks: List<Track>) {
        val ids = tracks.asSequence().map { it.id }.filter { it.isNotBlank() && it.all(Char::isDigit) }.distinct().toList()
        val cacheKey = "$key:${ids.size}:${ids.firstOrNull().orEmpty()}:${ids.lastOrNull().orEmpty()}"
        if (trackChipsKey == cacheKey) return
        trackChipsKey = cacheKey
        trackChipsJob?.cancel()
        if (ids.size < 4) {
            trackChips = emptyList()
            selectedTrackChip = null
            return
        }
        val cached = trackChipsCache[cacheKey] ?: store.cachedTrackFiltersInMemory(key)
        if (cached != null) {
            trackChipsCache[cacheKey] = cached
            trackChips = cached
            if (selectedTrackChip != null && cached.none { it.id == selectedTrackChip }) selectedTrackChip = null
        }
        val offlineOrDisconnected = store.offline || !hasNetwork()
        if (cached != null && offlineOrDisconnected) return
        trackChipsJob = lifecycleScope.launch {
            if (cached == null) {
                val disk = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    store.cachedTrackFilters(key)
                }
                if (disk != null && trackChipsKey == cacheKey) {
                    trackChipsCache[cacheKey] = disk
                    val changedDisk = disk != trackChips
                    trackChips = disk
                    if (selectedTrackChip != null && disk.none { it.id == selectedTrackChip }) selectedTrackChip = null
                    if (changedDisk) updateTrackFilter()
                }
            }
            if (offlineOrDisconnected) return@launch
            val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                optional { store.online { trackFilters(ids) } }
            } ?: return@launch
            if (trackChipsKey != cacheKey) return@launch
            val changed = loaded != trackChips
            trackChipsCache[cacheKey] = loaded
            store.saveTrackFilters(key, loaded)
            trackChips = loaded
            if (selectedTrackChip != null && loaded.none { it.id == selectedTrackChip }) selectedTrackChip = null
            if (changed) updateTrackFilter()
        }
    }

    private fun trackChipsRow(): Row.Layout = Row.Layout {
        val current = selectedTrackChip
        val buttons = mutableListOf<View>()
        buttons += ui.chip("Всё", active = current == null) {
            if (selectedTrackChip != null) {
                selectedTrackChip = null
                updateTrackFilter()
            }
        }
        trackChips.forEach { filter ->
            buttons += ui.chip(filter.name, active = current == filter.id) {
                selectedTrackChip = if (selectedTrackChip == filter.id) null else filter.id
                updateTrackFilter()
            }
        }
        val activeIndex = if (current == null) 0 else (trackChips.indexOfFirst { it.id == current } + 1).coerceAtLeast(0)
        horizontal(buttons).apply {
            setPadding(0, ui.dp(2), 0, ui.dp(4))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val chip = buttons.getOrNull(activeIndex) ?: return@addOnLayoutChangeListener
                if (chip.right > scrollX + width || chip.left < scrollX) {
                    scrollTo((chip.left - ui.dp(16)).coerceAtLeast(0), 0)
                }
            }
        }
    }

    private fun visibleTracks(tracks: List<Track>): List<Track> {
        val query = trackFilter.trim()
        val chipTracks = activeChipTracks()
        if (query.isEmpty() && !onlyDownloaded && chipTracks == null && trackOrder == TrackOrder.ORIGINAL) {
            return tracks
        }
        val filtered = if (query.isEmpty() && !onlyDownloaded && chipTracks == null) tracks else tracks.filter { track ->
            (!onlyDownloaded || store.files.has(track)) &&
                (chipTracks == null || track.id in chipTracks) &&
                (query.isEmpty() || track.title.contains(query, ignoreCase = true) || track.artistText.contains(query, ignoreCase = true))
        }
        return when (trackOrder) {
            TrackOrder.ORIGINAL -> filtered
            TrackOrder.TITLE -> filtered.sortedWith(compareBy(ruCollator) { it.title })
            TrackOrder.ARTIST -> filtered.sortedWith(compareBy(ruCollator) { it.artistText })
            TrackOrder.RECENT -> filtered.sortedWith(compareBy<Track> { it.addedAt == null }.thenByDescending { it.addedAt ?: Long.MIN_VALUE })
            TrackOrder.OLDEST -> filtered.sortedWith(compareBy<Track> { it.addedAt == null }.thenBy { it.addedAt ?: Long.MAX_VALUE })
        }
    }

    private fun updateTrackFilter() {
        when (route.screen) {
            Screen.DOWNLOADS -> downloads()
            Screen.DETAILS -> details?.let { rows(detailRows(it), keepScroll = true) }
            else -> trackList?.let { rows(listRows(it), keepScroll = true) }
        }
    }

    private fun showTrackFilter(focus: Boolean = true) {
        if (filterBar != null) return
        val field = EditText(this).apply {
            setSingleLine()
            hint = "Поиск в списке"
            setText(trackFilter)
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            setPadding(ui.dp(13), 0, ui.dp(8), 0)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = ui.glassSurface(21, panel = true)
            doAfterTextChanged {
                trackFilter = it.toString()
                updateTrackFilter()
            }
            setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
        }
        val bar = ui.row().apply {
            setPadding(ui.dp(16), 0, ui.dp(10), ui.dp(6))
            addView(field, LinearLayout.LayoutParams(0, ui.dp(42), 1f))
            addView(ui.button("Отмена", click = ::hideTrackFilter).apply {
                minHeight = ui.dp(42)
                setPadding(ui.dp(14), 0, ui.dp(14), 0)
                background = ui.glassTouch(20)
            }, LinearLayout.LayoutParams(-2, ui.dp(42)).apply { marginStart = ui.dp(8) })
        }
        filterBar = bar
        filterField = field
        content.addView(bar, 1, ui.full(52))
        if (focus) {
            field.requestFocus()
            field.post { getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) }
        }
    }

    private fun hideTrackFilter() {
        hideKeyboard()
        filterBar?.let(content::removeView)
        filterBar = null
        filterField = null
        trackFilter = ""
        updateTrackFilter()
    }

    private fun trackListMenu(page: MusicPage? = null, anchor: View) {
        val all = page?.tracks ?: trackList?.tracks ?: store.files.downloaded().takeIf { route.screen == Screen.DOWNLOADS }.orEmpty()
        val options = buildList {
            if (all.isNotEmpty() && route.screen != Screen.DOWNLOADS) add(MenuAction("Скачать всё", Symbol.DOWNLOAD) {
                action { store.files.enqueue(all); toast("Загрузки добавлены") }
            })
            if (store.files.status.value.values.any { it.error == null }) add(MenuAction("Отменить загрузки", Symbol.CLOSE) {
                store.files.cancelDownloads()
                toast("Загрузки отменены")
            })
            if (all.isNotEmpty()) add(MenuAction("Экспортировать списком", Symbol.SHARE) {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText(route.card?.title ?: route.screen.label,
                        all.joinToString("\n") { "${it.artistText} — ${it.title}" }))
                toast("Список скопирован")
            })
            if (route.screen == Screen.LIKES) add(MenuAction(if (store.autoDownload()) "Выключить автоскачивание" else "Скачивать новые лайки", Symbol.REPEAT) {
                store.setAutoDownload(enabled = !store.autoDownload())
            })
            if (route.screen == Screen.LIKES) add(MenuAction("Загрузить свои аудиофайлы", Symbol.ARROW_UP) { uploadTo(null) })
            if (all.isNotEmpty()) add(MenuAction(if (selecting) "Закончить выбор" else "Выбрать треки", Symbol.CHECK_CIRCLE) {
                if (selecting) endSelection() else {
                    selecting = true
                    refreshRows()
                    updateSelectionBar()
                }
            })
            add(MenuAction("Сортировка · ${trackOrder.label}", Symbol.FILTER) {
                chooseTrackOrder(all)
            })
            if (route.screen != Screen.DOWNLOADS) add(MenuAction(if (onlyDownloaded) "Показать все треки" else "Только скачанные", Symbol.DOWNLOAD) {
                onlyDownloaded = !onlyDownloaded
                updateTrackFilter()
            })
        }
        actionMenu(anchor, options)
    }

    private fun selectedSource(): List<Track> = visibleTracks(
        details?.tracks ?: trackList?.tracks ?: store.files.downloaded().takeIf { route.screen == Screen.DOWNLOADS }.orEmpty()
    )

    private fun endSelection() {
        selecting = false
        selectedTracks.clear()
        updateSelectionBar()
        refreshRows()
    }

    private fun toggleSelected(track: Track) {
        if (!selectedTracks.add(track.id)) selectedTracks.remove(track.id)
        refreshRows()
        updateSelectionBar()
    }

    private fun updateSelectionBar() {
        val bar = selectionBar ?: return
        bar.visibility = if (selecting) View.VISIBLE else View.GONE
        updateDockInsets()
        bar.removeAllViews()
        if (!selecting) return
        val visible = selectedSource()
        val selected = visible.filter { it.id in selectedTracks }.distinctBy { it.id }
        fun button(symbol: Symbol, text: String, enabled: Boolean = true, click: () -> Unit) {
            val item = ui.column().apply {
                gravity = Gravity.CENTER
                background = ui.touch()
                addView(IconView(this@MainActivity, symbol, ui.palette.text).apply { iconSize = 21 },
                    LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)))
                addView(ui.space(4))
                addView(ui.line(text, 10, bold = true))
                setOnClickListener { click() }
                isEnabled = enabled
                alpha = if (enabled) 1f else .4f
                isFocusable = true
                contentDescription = text
            }
            bar.addView(item, LinearLayout.LayoutParams(0, -1, 1f))
        }
        button(Symbol.CHECK, "${selected.size} · Все", visible.isNotEmpty()) {
            if (visible.all { it.id in selectedTracks }) selectedTracks.clear()
            else selectedTracks.addAll(visible.map { it.id })
            refreshRows()
            updateSelectionBar()
        }
        val removingDownloads = route.screen == Screen.DOWNLOADS
        button(if (removingDownloads) Symbol.TRASH else Symbol.DOWNLOAD, if (removingDownloads) "Удалить" else "Скачать", selected.isNotEmpty()) {
            if (removingDownloads) confirm("Удалить выбранные загрузки?", "Удалить") {
                action { selected.forEach { store.files.remove(it) }; endSelection() }
            } else action { store.files.enqueue(selected); endSelection() }
        }
        button(Symbol.PLAYLIST_ADD, "В плейлист", selected.isNotEmpty()) { pickPlaylist(selected, ::endSelection) }
        button(Symbol.QUEUE_NEXT, "Далее", selected.isNotEmpty()) { enqueue(selected, next = true); endSelection() }
        val own = details?.card?.takeIf { it.kind == Kind.PLAYLIST && it.owner == userId }
        if (own != null) button(Symbol.MINUS_CIRCLE, "Убрать", selected.isNotEmpty()) {
            action {
                store.editPlaylistTracks(own, selected, remove = true)
                endSelection()
                if (route.card?.key == own.key) loadDetails(own)
            }
        } else button(Symbol.CLOSE, "Готово", click = ::endSelection)
    }

    private fun listHeader(
        tracks: List<Track>,
        context: PlayContext,
        symbol: Symbol?,
        card: Card? = null,
        loading: Boolean = false,
        diskBytes: Long? = null,
    ) = ui.column().apply {
        val screen = route.screen
        val isSystemList = screen in setOf(Screen.LIKES, Screen.DOWNLOADS, Screen.HISTORY, Screen.DISLIKES)
        val kindLabel = when (screen) {
            Screen.LIKES -> "Плейлист"
            Screen.DOWNLOADS -> "На устройстве"
            Screen.HISTORY -> "Вы слушали"
            Screen.DISLIKES -> "Скрыто из рекомендаций"
            Screen.ARTIST_TRACKS -> "Все треки"
            Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE -> card?.title?.takeIf(String::isNotBlank) ?: context.name
            else -> ""
        }
        val summaryText = when {
            tracks.isEmpty() -> kindLabel.ifBlank { trackCount(0) }
            screen == Screen.DOWNLOADS -> if (diskBytes != null && diskBytes > 0L) {
                "${trackCount(tracks.size)} · ${fileSize(diskBytes)}"
            } else {
                trackCount(tracks.size)
            }
            else -> "${trackCount(tracks.size)} · ${durationSummary(tracks.sumOf { it.duration })}"
        }
        val metaColor = ColorUtils.setAlphaComponent(ui.palette.text, 153)
        if (isSystemList) {
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
            addView(ui.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                symbol?.let {
                    addView(ui.symbolCover(it, 82, 18).apply { elevation = ui.dp(6).toFloat() },
                        LinearLayout.LayoutParams(ui.dp(82), ui.dp(82)))
                }
                addView(ui.column().apply {
                    if (symbol != null) setPadding(ui.dp(14), 0, 0, 0)
                    if (kindLabel.isNotBlank()) {
                        addView(ui.line(kindLabel.uppercase(Locale.forLanguageTag("ru")), 11, metaColor, bold = true).apply {
                            letterSpacing = .09f
                        })
                        addView(ui.space(4))
                    }
                    addView(ui.text(context.name, 24, bold = true).apply {
                        id = DETAIL_HEADER_TITLE
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    addView(ui.space(4))
                    if (loading) addView(ui.loadingShape(), LinearLayout.LayoutParams(ui.dp(96), ui.dp(13)))
                    else addView(ui.line(summaryText, 13, ui.palette.muted))
                }, ui.weight())
            }, ui.full())
            addView(ui.space(12))
            addView(if (loading) ui.loadingTrackControls() else ui.row().apply {
                gravity = Gravity.CENTER
                addTrackControls(this, tracks, context, downloaded = screen == Screen.DOWNLOADS) { visibleTracks(tracks) }
            }, ui.full())
        } else {
            val gradient = SmoothGradientDrawable(ui.palette.panel, ui.palette.background)
            background = gradient
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
            val isArtistCover = card?.kind == Kind.ARTIST ||
                screen in setOf(Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE)
            val coverUri = card?.cover?.takeIf(String::isNotBlank) ?: tracks.firstOrNull()?.cover
            val coverSize = minOf(168, resources.configuration.screenWidthDp - 60).coerceAtLeast(100)
            addView(ui.art(coverUri, 800, circle = isArtistCover, corner = 18) { tone ->
                val top = if (ui.palette.light) ColorUtils.blendARGB(tone, ui.palette.background, .70f) else tone
                gradient.setColors(top, ui.palette.background)
                if (route.screen == screen && route.card?.key == card?.key) {
                    detailTone = top
                    updateDetailChrome()
                }
            }.apply {
                elevation = ui.dp(11).toFloat()
            }, LinearLayout.LayoutParams(ui.dp(coverSize), ui.dp(coverSize)))
            addView(ui.space(14))
            if (kindLabel.isNotBlank()) {
                addView(ui.text(kindLabel.uppercase(Locale.forLanguageTag("ru")), 11, metaColor, bold = true).apply {
                    gravity = Gravity.CENTER
                    letterSpacing = .09f
                })
                addView(ui.space(6))
            }
            val displayTitle = when (screen) {
                Screen.ARTIST_TRACKS -> card?.title?.takeIf(String::isNotBlank) ?: context.name
                Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE -> screen.label
                else -> context.name
            }
            addView(ui.text(displayTitle, 26, bold = true).apply {
                id = DETAIL_HEADER_TITLE
                gravity = Gravity.CENTER
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (loading) {
                addView(ui.space(6))
                addView(ui.loadingShape(), LinearLayout.LayoutParams(ui.dp(102), ui.dp(13)))
            } else if (tracks.isNotEmpty()) {
                addView(ui.space(6))
                addView(ui.text(summaryText, 13, ui.palette.muted).apply { gravity = Gravity.CENTER })
            }
            addView(ui.space(14))
            addView(if (loading) ui.loadingTrackControls() else ui.row().apply {
                gravity = Gravity.CENTER
                addTrackControls(this, tracks, context) { visibleTracks(tracks) }
            }, ui.full())
        }
    }

    private fun addTrackControls(
        row: LinearLayout,
        tracks: List<Track>,
        context: PlayContext,
        downloaded: Boolean = false,
        playTracks: () -> List<Track> = { tracks }
    ) {
        row.addView(roundIcon(if (downloaded) Symbol.TRASH else Symbol.DOWNLOAD, if (downloaded) "Удалить загрузки" else "Скачать треки") {
            if (downloaded) confirm("Удалить скачанные треки?", "Удалить") { action { tracks.forEach { store.files.remove(it) } } }
            else action { store.files.enqueue(tracks); toast("Загрузки добавлены") }
        }.apply { isEnabled = tracks.isNotEmpty(); alpha = if (isEnabled) 1f else .4f })
        gap(row, 14)
        row.addView(playPill(playTracks, context))
        gap(row, 14)
        row.addView(roundIcon(Symbol.SHUFFLE, "Перемешать") {
            val current = playTracks().ifEmpty { tracks }
            val playable = current.indices.filter { store.canPlay(current[it]) }
            playable.randomOrNull()?.let { playTracks(current, it, context, shuffle = true) } ?: toast("Нет доступных треков")
        }.apply { isEnabled = tracks.isNotEmpty(); alpha = if (isEnabled) 1f else .4f })
    }

    private fun View.observePlayback(update: () -> Unit) {
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { playbackBindings.add(update); update() }
            override fun onViewDetachedFromWindow(view: View) { playbackBindings.remove(update) }
        })
        update()
    }

    private fun playPill(tracks: () -> List<Track>, context: PlayContext): View = ui.row().apply {
            fun isActive(): Boolean {
                val now = QueueItems.context(controller?.currentMediaItem)
                return currentTrack() != null && now.kind == context.kind && now.item == context.item &&
                    (context.item != null || now.name == context.name)
            }
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ui.dp(50), 1f)
            background = ui.touch(ui.palette.accent, 25)
            pressFeedback(.95f)
            val bars = PlayingBars(this@MainActivity, Color.BLACK)
            val play = IconView(this@MainActivity, Symbol.PLAY, Color.BLACK).apply { iconSize = 17 }
            addView(FrameLayout(this@MainActivity).apply {
                addView(play, FrameLayout.LayoutParams(-1, -1))
                addView(bars, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(ui.dp(17), ui.dp(17)))
            val label = ui.line("", 17, Color.BLACK, bold = true)
            addView(label, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(8) })
            var previous: Boolean? = null
            observePlayback {
                val active = isActive()
                val playing = active && controller?.isPlaying == true
                val text = if (playing) "Пауза" else if (active) "Продолжить" else "Слушать"
                if (label.text != text) label.text = text
                if (previous != playing) {
                    val shown = if (playing) bars else play
                    val hidden = if (playing) play else bars
                    shown.visibility = View.VISIBLE
                    hidden.visibility = View.INVISIBLE
                    bars.running = playing
                    if (previous != null && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                        shown.animate().cancel()
                        shown.alpha = .45f
                        shown.scaleX = .7f
                        shown.scaleY = .7f
                        shown.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start()
                    }
                    previous = playing
                }
            }
            setOnClickListener {
                if (isActive()) toggle() else {
                    val current = tracks()
                    val start = current.indexOfFirst { store.canPlay(it) }
                    if (start >= 0) playTracks(current, start, context, shuffle = false) else toast("Нет доступных треков")
                }
            }
            isFocusable = true
            isEnabled = tracks().isNotEmpty()
            alpha = if (isEnabled) 1f else .5f
    }

    private fun roundIcon(symbol: Symbol, label: String, color: Int = ui.palette.text, action: () -> Unit) =
        ui.icon(symbol, label, color, action).apply {
            layoutParams = LinearLayout.LayoutParams(ui.dp(50), ui.dp(50))
            iconSize = 19
            background = ui.glassTouch(25)
        }

    private fun gap(row: LinearLayout, width: Int) {
        row.addView(View(this), LinearLayout.LayoutParams(ui.dp(width), 1))
    }

    private fun trackRows(
        tracks: List<Track>,
        context: PlayContext,
        playlist: Card? = null,
        numbered: Boolean = false,
        trailingLabels: List<String>? = null,
    ) =
        tracks.mapIndexed { index, track ->
            Row.Music(track, { playTracks(tracks, index, context) }, { anchor -> trackMenu(track, playlist, anchor = anchor) },
                number = (index + 1).takeIf { numbered },
                reorderIndex = index.takeIf { reordering && playlist != null && tracks.size > 1 },
                trailingLabel = trailingLabels?.getOrNull(index))
        }

    private fun setReordering(enabled: Boolean) {
        val page = details ?: return
        if (reordering == enabled) return
        reordering = enabled
        if (enabled) {
            if (selecting) endSelection()
            trackOrder = TrackOrder.ORIGINAL
            onlyDownloaded = false
            selectedTrackChip = null
            if (filterBar != null) hideTrackFilter()
            trackFilter = ""
        } else {
            (list as? PlaylistTrackList)?.clearDrag()
        }
        detailMenu?.visibility = if (enabled) View.GONE else View.VISIBLE
        reorderDone?.visibility = if (enabled) View.VISIBLE else View.GONE
        rows(detailRows(page), keepScroll = true)
    }

    private fun reorderActions(anchor: View, index: Int) {
        val last = details?.tracks?.lastIndex ?: return
        val options = buildList {
            if (index > 0) add(MenuAction("Переместить выше", Symbol.ARROW_UP) { movePlaylistTrack(index, index - 1) })
            if (index < last) add(MenuAction("Переместить ниже", Symbol.ARROW_DOWN) { movePlaylistTrack(index, index + 1) })
        }
        if (options.isNotEmpty()) actionMenu(anchor, options)
    }

    private fun movePlaylistTrack(from: Int, to: Int) {
        val page = details ?: return
        if (!reordering || from == to || from !in page.tracks.indices || to !in page.tracks.indices) return
        if (reorderJob?.isActive == true) { toast("Сохраняется порядок треков"); return }
        if (store.offline) { toast("Включён офлайн-режим"); return }
        val owner = userId ?: return
        if (page.card.owner != owner || page.card.kind != Kind.PLAYLIST) return
        val localCount = page.tracks.count { store.versions.isSyntheticTrackId(it.id) }
        val effectiveTo = if (from < localCount) {
            to.coerceIn(0, (localCount - 1).coerceAtLeast(0))
        } else {
            to.coerceIn(localCount, page.tracks.lastIndex)
        }
        if (effectiveTo == from) return
        val changed = page.copy(tracks = page.tracks.toMutableList().apply { add(effectiveTo, removeAt(from)) })
        pageJob?.cancel()
        details = changed
        rows(detailRows(changed), keepScroll = true)
        reorderJob = action {
            try {
                store.movePlaylistTrack(page, changed, from, effectiveTo)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (details === changed && userId == owner) {
                    val actual = optional { store.details(page.card) } ?: page
                    if (details === changed && userId == owner) {
                        details = actual
                        rows(detailRows(actual), keepScroll = true)
                    }
                }
                throw error
            }
        }
    }

    private fun entry(card: Card) = Row.Entry(card) { openCard(card) }
    private fun note(label: String) = Row.Layout { ui.note(label) }
    private fun heading(label: String) = Row.Layout { ui.heading(label) }

    private fun section(label: String, button: String? = null, click: () -> Unit = {}) = Row.Layout {
        ui.row().apply {
            setPadding(ui.dp(16), ui.dp(17), ui.dp(16), ui.dp(6))
            addView(ui.line(label, 22, bold = true), ui.weight())
            if (button != null) addView(ui.text(button, 14, ui.palette.accentText, bold = true).apply {
                setPadding(ui.dp(10), ui.dp(10), 0, ui.dp(10))
                background = ui.touch()
                setOnClickListener { click() }
                isFocusable = true
            })
        }
    }

    private fun plural(count: Int, one: String, few: String, many: String): String {
        val noun = if (count % 100 in 11..14) many else when (count % 10) {
            1 -> one; in 2..4 -> few; else -> many
        }
        return "$count $noun"
    }

    private fun durationSummary(durationMs: Long): String {
        val minutes = (durationMs / 60_000L).coerceAtLeast(0L)
        return if (minutes >= 60) "${minutes / 60} ч ${minutes % 60} мин" else "$minutes мин"
    }

    private fun trackCount(count: Int, episodes: Boolean = false): String =
        if (episodes) plural(count, "выпуск", "выпуска", "выпусков") else plural(count, "трек", "трека", "треков")

    private fun shortcut(symbol: Symbol, label: String, sub: String? = null, subtitleTag: String? = null, action: () -> Unit) = Row.Layout {
        ui.row().apply {
            background = ui.touch()
            minimumHeight = ui.dp(60)
            setPadding(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(5))
            val glyph = IconView(this@MainActivity, symbol, if (symbol == Symbol.HEART_FILLED) ui.palette.accent else ui.palette.text)
            glyph.background = ui.shape(ui.palette.lifted)
            glyph.iconSize = 22
            addView(glyph, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
            addView(ui.column().apply {
                setPadding(ui.dp(12), 0, 0, 0)
                addView(ui.line(label, 15, bold = true))
                if (sub != null) {
                    addView(ui.space(4))
                    addView(ui.line(sub, 12, ui.palette.muted).apply { tag = subtitleTag })
                }
            }, ui.weight())
            addView(IconView(this@MainActivity, Symbol.BACK, ui.palette.muted).apply { rotation = 180f; iconSize = 17 },
                LinearLayout.LayoutParams(ui.dp(22), ui.dp(34)))
            setOnClickListener { action() }
            isFocusable = true
        }
    }

    private fun waveDot(
        card: Card,
        size: Int = 24,
        lazy: Boolean = false,
        onCover: ((CoverView) -> Unit)? = null,
    ): FrameLayout {
        val color = parseHexColor(card.color) ?: ui.palette.lifted
        return FrameLayout(this).apply {
            background = ui.shape(color, size)
            if (card.cover != null) {
                val art = ui.art(if (lazy) null else card.cover, 100, circle = true, backdrop = false)
                onCover?.invoke(art)
                addView(art, FrameLayout.LayoutParams(-1, -1))
            } else {
                clipToOutline = true
                val glyph = (size * .6f).toInt()
                addView(IconView(this@MainActivity, Symbol.WAVE, Color.WHITE).apply {
                    iconSize = (size * .48f).toInt()
                }, FrameLayout.LayoutParams(ui.dp(glyph), ui.dp(glyph), Gravity.CENTER))
            }
        }
    }

    private fun stationChip(
        station: Card,
        lazy: Boolean = false,
        onCover: ((CoverView) -> Unit)? = null,
    ): View {
        val bars = PlayingBars(this, Color.BLACK)
        val dot = waveDot(station, 24, lazy = lazy, onCover = onCover)
        val label = ui.line(station.title, 15, ui.palette.text, bold = true)
        val chip = ui.row().apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-2, ui.dp(40))
            setPadding(ui.dp(10), 0, ui.dp(15), 0)
            pressFeedback(.95f)
            isFocusable = true
            addView(FrameLayout(this@MainActivity).apply {
                addView(dot, FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER))
                addView(bars, FrameLayout.LayoutParams(ui.dp(13), ui.dp(13), Gravity.CENTER))
            }, LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)).apply { marginEnd = ui.dp(7) })
            addView(label)
            setOnClickListener {
                val now = QueueItems.context(controller?.currentMediaItem)
                if (now.kind == "radio" && now.item == station.id) toggle() else openCard(station)
            }
        }
        var lastActive: Boolean? = null
        chip.observePlayback {
            val now = QueueItems.context(controller?.currentMediaItem)
            val active = currentTrack() != null && now.kind == "radio" && now.item == station.id
            if (lastActive != active) {
                lastActive = active
                chip.background = ui.touch(if (active) ui.palette.accent else ui.palette.lifted, 20)
                label.setTextColor(if (active) Color.BLACK else ui.palette.text)
                dot.visibility = if (active) View.INVISIBLE else View.VISIBLE
                bars.visibility = if (active) View.VISIBLE else View.INVISIBLE
            }
            bars.running = active && controller?.isPlaying == true
        }
        return chip
    }

    private fun waveGridRows(cards: List<Card>) = cards.chunked(2).map { pair ->
        Row.Layout {
            ui.row().apply {
                setPadding(ui.dp(16), ui.dp(5), ui.dp(16), ui.dp(5))
                pair.forEachIndexed { index, card ->
                    val bars = PlayingBars(this@MainActivity, Color.BLACK)
                    val dot = if (card.cover != null || card.color != null) waveDot(card, 26) else null
                    val label = ui.line(card.title, 15, ui.palette.text, bold = true)
                    val lead = FrameLayout(this@MainActivity).apply {
                        dot?.let { addView(it, FrameLayout.LayoutParams(ui.dp(26), ui.dp(26), Gravity.CENTER)) }
                        addView(bars, FrameLayout.LayoutParams(ui.dp(14), ui.dp(14), Gravity.CENTER))
                    }
                    val tile = ui.row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ui.dp(14), 0, ui.dp(14), 0)
                        pressFeedback(.95f)
                        isFocusable = true
                        addView(lead, LinearLayout.LayoutParams(ui.dp(if (dot != null) 26 else 18), ui.dp(26)).apply {
                            marginEnd = ui.dp(8)
                        })
                        addView(label, ui.weight())
                        setOnClickListener {
                            val now = QueueItems.context(controller?.currentMediaItem)
                            if (now.kind == "radio" && now.item == card.id) toggle() else openCard(card)
                        }
                    }
                    var lastActive: Boolean? = null
                    tile.observePlayback {
                        val now = QueueItems.context(controller?.currentMediaItem)
                        val active = currentTrack() != null && now.kind == "radio" && now.item == card.id
                        if (lastActive != active) {
                            lastActive = active
                            tile.background = ui.touch(if (active) ui.palette.accent else ui.palette.panel, 14)
                            label.setTextColor(if (active) Color.BLACK else ui.palette.text)
                            dot?.visibility = if (active) View.INVISIBLE else View.VISIBLE
                            bars.visibility = if (active) View.VISIBLE else View.INVISIBLE
                            lead.visibility = if (active || dot != null) View.VISIBLE else View.GONE
                        }
                        bars.running = active && controller?.isPlaying == true
                    }
                    addView(tile, LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { if (index > 0) marginStart = ui.dp(10) })
                }
                if (pair.size == 1) addView(View(this@MainActivity), LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply { marginStart = ui.dp(10) })
            }
        }
    }

    private fun shelfRow(cards: List<Card>) = Row.Layout(cache = true) {
        val shelf = cards.take(20)
        val covers = shelf.map { card -> ui.art(null, 300, card.kind == Kind.ARTIST, corner = 14) }
        val tiles = shelf.mapIndexed { index, card ->
            val title = ui.line(card.title, 15, bold = true)
            val bars = PlayingBars(this@MainActivity, Color.BLACK)
            val badge = FrameLayout(this@MainActivity).apply {
                background = ui.shape(ui.palette.accent, 17)
                elevation = ui.dp(4).toFloat()
                visibility = View.GONE
                addView(bars, FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER))
            }
            val tile = ui.column().apply {
                background = ui.touch()
                if (card.kind == Kind.ARTIST) gravity = Gravity.CENTER_HORIZONTAL
                addView(FrameLayout(this@MainActivity).apply {
                    addView(covers[index], FrameLayout.LayoutParams(-1, -1))
                    addView(badge, FrameLayout.LayoutParams(ui.dp(34), ui.dp(34),
                        if (card.kind == Kind.ARTIST) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                        else Gravity.BOTTOM or Gravity.END).apply {
                        val margin = ui.dp(8)
                        setMargins(margin, margin, margin, margin)
                    })
                }, LinearLayout.LayoutParams(ui.dp(148), ui.dp(148)))
                addView(ui.space(8))
                addView(title.apply {
                    if (card.kind == Kind.ARTIST) gravity = Gravity.CENTER_HORIZONTAL
                }, ui.full())
                if (card.subtitle.isNotBlank() && (card.kind != Kind.ARTIST || card.subtitle != "Исполнитель")) {
                    addView(ui.space(4))
                    addView(ui.line(card.subtitle, 13, ui.palette.muted).apply {
                        if (card.kind == Kind.ARTIST) gravity = Gravity.CENTER_HORIZONTAL
                    }, ui.full())
                }
                layoutParams = LinearLayout.LayoutParams(ui.dp(148), -2)
                setOnClickListener { openCard(card) }
                setOnLongClickListener { cardMenu(card, it); true }
                isFocusable = true
            }
            tile.observePlayback {
                val now = QueueItems.context(controller?.currentMediaItem)
                val itemKind = if (card.kind == Kind.WAVE) "radio" else card.kind.name.lowercase(Locale.ROOT)
                val itemId = if (card.kind == Kind.PLAYLIST && !card.owner.isNullOrBlank()) "${card.owner}:${card.id}" else card.id
                val active = currentTrack() != null && now.kind == itemKind &&
                    (now.item == itemId || (card.kind == Kind.PLAYLIST && now.item == card.id))
                badge.visibility = if (active) View.VISIBLE else View.GONE
                bars.running = active && controller?.isPlaying == true
                title.setTextColor(if (active) ui.palette.accentText else ui.palette.text)
            }
            tile
        }
        horizontal(tiles).also { scroll ->
            lazyHorizontalCovers(scroll, tiles, covers, shelf.map { it.cover }, 300)
        }
    }

    private fun lazyHorizontalCovers(
        scroll: HorizontalScrollView,
        tiles: List<View>,
        covers: List<CoverView?>,
        uris: List<String?>,
        size: Int,
        prefetch: Int = 4,
        onScrollExtra: (() -> Unit)? = null,
    ) {
        val requested = BooleanArray(tiles.size)
        fun update() {
            if (scroll.width == 0 || !scroll.isAttachedToWindow) return
            val start = scroll.scrollX
            val end = start + scroll.width
            val firstVisible = tiles.indexOfFirst { it.right > start && it.left < end }
            if (firstVisible >= 0) {
                val lastVisible = tiles.indexOfLast { it.right > start && it.left < end }
                val lastPrefetched = minOf(lastVisible + prefetch, tiles.lastIndex)
                for (index in firstVisible..lastPrefetched) {
                    if (requested[index]) continue
                    requested[index] = true
                    covers[index]?.bind(uris[index], size)
                }
            }
            onScrollExtra?.invoke()
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> update() }
        scroll.post { update() }
    }

    private fun gridRows(cards: List<Card>) = cards.chunked(2).map { pair ->
        Row.Layout {
            ui.row().apply {
                gravity = Gravity.TOP
                setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
                val width = ((resources.configuration.screenWidthDp - 44) / 2).coerceIn(96, 320)
                pair.forEachIndexed { index, card ->
                    val artist = card.kind == Kind.ARTIST
                    addView(ui.column().apply {
                        background = ui.touch()
                        if (artist) gravity = Gravity.CENTER_HORIZONTAL
                        addView(ui.art(card.cover, 500, artist, 14), LinearLayout.LayoutParams(ui.dp(width), ui.dp(width)))
                        addView(ui.space(8))
                        addView(ui.line(card.title, 15, bold = true).apply {
                            if (artist) gravity = Gravity.CENTER_HORIZONTAL
                        }, ui.full())
                        if (card.subtitle.isNotBlank() && (!artist || card.subtitle != "Исполнитель")) {
                            addView(ui.space(4))
                            addView(ui.line(card.subtitle, 12, ui.palette.muted).apply {
                                if (artist) gravity = Gravity.CENTER_HORIZONTAL
                            }, ui.full())
                        }
                        setOnClickListener { openCard(card) }
                        setOnLongClickListener { cardMenu(card, it); true }
                        isFocusable = true
                    }, LinearLayout.LayoutParams(ui.dp(width), -2).apply { if (index > 0) marginStart = ui.dp(12) })
                }
            }
        }
    }

    private fun horizontal(items: List<View>) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        clipToPadding = false
        addView(ui.row().apply {
            gravity = Gravity.TOP
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8))
            items.forEachIndexed { index, child ->
                if (index > 0) addView(View(this@MainActivity), LinearLayout.LayoutParams(ui.dp(10), 1))
                addView(child)
            }
        }, ViewGroup.LayoutParams(-2, -2))
    }

    private fun listPosition(): TrackListPosition? {
        settingsScroll?.let { return TrackListPosition(0, it.scrollY, null) }
        val list = list ?: return null
        val child = list.getChildAt(0) ?: return null
        val position = list.firstVisiblePosition
        val currentAdapter = adapter ?: return null
        val adapterIndex = position - list.headerViewsCount
        val id = if (adapterIndex in 0 until currentAdapter.count) (currentAdapter.getItem(adapterIndex) as? Row.Music)?.track?.id else null
        return TrackListPosition(position, child.top - list.paddingTop, id)
    }

    private fun saveTrackPage() {
        val displayed = displayedRoute ?: return
        if (displayed.screen == Screen.SEARCH) return
        displayed.filter = trackFilter
        displayed.order = trackOrder
        displayed.downloadedOnly = onlyDownloaded
        displayed.filterVisible = filterBar != null
        displayed.chipId = selectedTrackChip
        if (pageHasRows) displayed.position = listPosition()
    }

    private fun rows(newRows: List<Row>, keepScroll: Boolean = false, transient: Boolean = false) {
        val list = list ?: return
        val currentAdapter = adapter ?: return
        val position = if (transient) null else restorePosition ?: if (keepScroll) listPosition() else null
        currentAdapter.replace(newRows)
        if (!transient && newRows.isNotEmpty()) {
            restorePosition = null
            pageHasRows = true
        }
        val headers = list.headerViewsCount
        if (position != null && newRows.isNotEmpty()) {
            if (position.index < headers) {
                list.setSelectionFromTop(position.index, position.offset)
            } else {
                val anchor = (position.index - headers).coerceIn(newRows.indices)
                val id = position.trackId
                val target = if (id == null || (newRows[anchor] as? Row.Music)?.track?.id == id) anchor
                else newRows.indices.asSequence().filter { (newRows[it] as? Row.Music)?.track?.id == id }
                    .minByOrNull { kotlin.math.abs(it - anchor) } ?: anchor
                list.setSelectionFromTop(target + headers, position.offset)
            }
        } else list.setSelection(0)
        if (route.screen == Screen.HOME) list.post { syncHomeWaveBackdrop() }
        if (selecting) updateSelectionBar()
    }

    private fun loadRows(
        loading: () -> List<Row> = { listOf(Row.Layout { ui.loadingRows() }) },
        block: suspend (showCached: ((List<Row>) -> Unit)?) -> List<Row>
    ) {
        pageJob?.cancel()
        fun display(items: List<Row>) {
            rows(items, keepScroll = listHasContent)
            listHasContent = true
        }
        val showCached: ((List<Row>) -> Unit)? = if (listHasContent) null else ::display
        pageJob = action(onError = { error ->
            refreshLayout?.setRefreshing(false)
            if (listHasContent) toast(error)
            else rows(listOf(Row.Layout {
                ui.pagePlaceholder(Symbol.WIFI_OFF, "Не удалось загрузить", error) { load() }
            }), transient = true)
        }) {
            coroutineScope {
                val skeleton = if (listHasContent) null else launch {
                    delay(200)
                    if (!listHasContent) rows(loading(), transient = true)
                }
                try {
                    display(block(showCached))
                } finally {
                    skeleton?.cancel()
                    refreshLayout?.setRefreshing(false)
                }
            }
        }
    }

    private fun refreshCurrentPage() {
        val current = route
        when {
            current.screen == Screen.HOME -> {
                if (!store.offline) lifecycleScope.launch { store.refreshVersions(forceCatalog = true) }
                homePage(force = true)
            }
            current.screen == Screen.LIBRARY -> {
                pageJob?.cancel()
                pageJob = action(onError = {
                    refreshLayout?.setRefreshing(false)
                    toast(it)
                }) {
                    try {
                        store.refreshVersions(forceCatalog = true)
                        store.refreshAccount()
                        library()
                    } finally {
                        refreshLayout?.setRefreshing(false)
                    }
                }
            }
            current.screen in REFRESHABLE_SCREENS -> {
                if (!store.offline) lifecycleScope.launch { store.refreshVersions(forceCatalog = true) }
                load(current)
            }
            else -> refreshLayout?.setRefreshing(false)
        }
    }

    private fun refreshRows() {
        adapter?.notifyDataSetChanged()
    }

    private fun refreshCollection() {
        if (userId == null) return
        if (route.screen == Screen.HOME) return
        if (route.screen == Screen.LIBRARY) library() else refreshRows()
    }

    internal fun action(onError: (String) -> Unit = ::toast, block: suspend () -> Unit): Job = lifecycleScope.launch {
        val original = store.profile.value?.uid
        try { block() } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (error is MusicError && error.status == 401 && original != null && original == store.profile.value?.uid) store.logout()
            val message = if (error is java.io.IOException) error.message else null
            if (errorLog.size >= 50) errorLog.removeLast()
            errorLog.addFirst("${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())} · ${message ?: "Не удалось выполнить действие"}")
            onError(message ?: "Не удалось выполнить действие")
        }
    }

    private fun toastLayoutParams(inPlayer: Boolean) = FrameLayout.LayoutParams(
        -2, -2, (if (inPlayer) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
    ).apply {
        leftMargin = ui.dp(24)
        rightMargin = ui.dp(24)
        if (inPlayer) topMargin = systemInsets.top + ui.dp(58)
        else {
            val miniVisible = ::mini.isInitialized && mini.visibility == View.VISIBLE
            val barOffset = if (miniVisible) 144 else 78
            bottomMargin = maxOf(systemInsets.bottom, imeBottom) + ui.dp(barOffset)
        }
    }

    private fun reattachToast() {
        val pill = toastPill ?: return
        if (toastHide == null) return
        (pill.parent as? ViewGroup)?.removeView(pill)
        val inPlayer = playerPanel != null
        val darkPill = inPlayer || !ui.palette.light
        pill.setTextColor(if (darkPill) Color.WHITE else ui.palette.text)
        pill.background = TuneUi(this, TuneColors(!darkPill)).glassSurface(24, panel = true)
        root.addView(pill, toastLayoutParams(inPlayer))
    }

    internal fun toast(text: String) {
        if (isFinishing || !::root.isInitialized) return
        toastHide?.let { root.removeCallbacks(it) }
        val old = toastHost
        old?.animate()?.cancel()
        val inPlayer = playerPanel != null
        val darkPill = inPlayer || !ui.palette.light
        val pill = TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(if (darkPill) Color.WHITE else ui.palette.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            gravity = Gravity.CENTER
            maxLines = 3
            setPadding(ui.dp(18), ui.dp(11), ui.dp(18), ui.dp(11))
            background = TuneUi(this@MainActivity, TuneColors(!darkPill)).glassSurface(24, panel = true)
            elevation = ui.dp(10).toFloat()
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        old?.let { (it.parent as? ViewGroup)?.removeView(it) }
        toastHost = pill
        toastPill = pill
        root.addView(pill, toastLayoutParams(inPlayer))
        if (ValueAnimator.areAnimatorsEnabled()) {
            pill.alpha = 0f
            pill.translationY = ui.dp(if (inPlayer) -14 else 14).toFloat()
            pill.animate().alpha(1f).translationY(0f).setDuration(220)
                .setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
        val hide = Runnable {
            if (toastHost !== pill) return@Runnable
            if (ValueAnimator.areAnimatorsEnabled() && pill.isAttachedToWindow) {
                pill.animate().alpha(0f).translationY(ui.dp(if (playerPanel != null) -10 else 10).toFloat())
                    .setDuration(200).withEndAction {
                        (pill.parent as? ViewGroup)?.removeView(pill)
                        if (toastHost === pill) {
                            toastHost = null
                            toastPill = null
                        }
                    }.start()
            } else {
                (pill.parent as? ViewGroup)?.removeView(pill)
                toastHost = null
                toastPill = null
            }
        }
        toastHide = hide
        root.postDelayed(hide, 2200)
    }

    private fun hideKeyboard() {
        val needHide = imeBottom > systemInsets.bottom ||
            currentFocus is EditText ||
            searchField?.hasFocus() == true ||
            filterField?.hasFocus() == true ||
            lyricsMirrorField?.hasFocus() == true
        if (needHide) {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
        }
        searchField?.clearFocus()
        filterField?.clearFocus()
        lyricsMirrorField?.clearFocus()
    }

    private fun openCard(card: Card) {
        when (card.kind) {
            Kind.WAVE -> startWave(card.seeds, card.title, card.color)
            Kind.CLIP -> card.link?.let(::browser) ?: showVideo(card)
            Kind.CONCERT -> card.url?.let(::browser)
            else -> if (card.id.isNotBlank()) push(Screen.DETAILS, card)
        }
    }

    internal fun openTrackAlbum(track: Track) { track.album?.let(::openCard) }
    internal fun openTrackArtist(track: Track) {
        val artists = track.artists.filter { it.id.isNotBlank() }
        if (artists.size == 1) openCard(artists.single())
        else if (artists.size > 1) choose("Исполнители", artists.map { it.title }) { openCard(artists[it]) }
    }

    internal fun input(title: String, value: String, hint: String, confirm: (String) -> Unit) {
        tuneInput(title, value, hint, dark = playerPanel != null, confirm = confirm)
    }

    internal fun choose(title: String, labels: List<String>, selected: Int = -1, action: (Int) -> Unit) =
        tuneChoices(title, labels, selected, dark = playerPanel != null, action = action)

    private fun confirm(title: String, label: String, message: String = "", action: () -> Unit) {
        tuneConfirm(title, label, message, destructive = label in setOf("Удалить", "Очистить", "Выйти", "Сбросить"), action = action)
    }

    private fun createPlaylist() = input("Новый плейлист", "", "Название") { title ->
        action {
            val uid = store.requireUser().uid
            val card = store.online { createPlaylist(uid, title) }
            store.changeLocalPlaylist(card)
            openCard(card)
        }
    }

    private fun playlistActions() {
        choose("Плейлисты", listOf("Создать плейлист", "Импортировать ссылки", "Импортировать TXT или M3U")) {
            when (it) {
                0 -> createPlaylist()
                1 -> tuneInput("Импорт плейлиста", "", "Вставьте ссылки на треки Яндекс Музыки",
                    multiline = true, positive = "Продолжить", confirm = ::importPlaylist)
                else -> importPlaylistDocument.launch(arrayOf("text/*", "audio/x-mpegurl", "application/vnd.apple.mpegurl", "application/octet-stream"))
            }
        }
    }

    private fun importPlaylist(text: String) {
        val ids = playlistTrackIds(text)
        if (ids.isEmpty()) {
            toast("Ссылки на треки Яндекс Музыки не найдены")
            return
        }
        input("Импорт плейлиста", "Импортированные треки", "Название") { title ->
            action {
                val user = store.requireUser()
                val tracks = store.online { tracks(ids) }.filterNot { it.unavailable }
                if (tracks.isEmpty()) throw MusicError("Треки из списка недоступны")
                val playlist = store.online { createPlaylist(user.uid, title) }
                store.changeLocalPlaylist(playlist)
                var inserted = 0
                try {
                    for (portion in tracks.chunked(100).asReversed()) {
                        store.editPlaylistTracks(playlist, portion)
                        inserted += portion.size
                    }
                } catch (error: java.io.IOException) {
                    toast("Добавлено $inserted из ${tracks.size}. ${error.message.orEmpty()}")
                    openCard(playlist)
                    return@action
                }
                toast("Импортировано: ${trackCount(inserted)}")
                openCard(playlist)
            }
        }
    }

    private fun loadKids() = loadRows(loading = { listOf(Row.Layout { ui.loadingGrid(circle = false) }) }) { showCached ->
        fun kidsRows(shelves: List<Shelf>) = shelfRows(shelves).ifEmpty {
            listOf(Row.Layout { ui.pagePlaceholder(Symbol.NOTE, "Подборок пока нет") })
        }
        kidsRows(store.kids(showCached?.let { display -> { shelves -> display(kidsRows(shelves)) } }))
    }

    private fun loadConcerts() = loadRows { showCached ->
        val requestedCity = city
        fun concertRows(cards: List<Card>) = cards.map(::concertRow).ifEmpty {
            listOf(Row.Layout { ui.pagePlaceholder(Symbol.CONCERT, "Нет предстоящих концертов") })
        }
        concertRows(store.concerts(requestedCity, showCached?.let { display -> { cards -> display(concertRows(cards)) } }))
    }

    private fun concertRow(card: Card) = Row.Layout {
        ui.row().apply {
            setPadding(ui.dp(16), ui.dp(7), ui.dp(16), ui.dp(7))
            addView(ui.art(card.cover, 200, corner = 8), LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)))
            addView(ui.column().apply {
                setPaddingRelative(ui.dp(12), 0, ui.dp(8), 0)
                addView(ui.text(card.title, 16, bold = true))
                listOfNotNull(card.subtitle.takeIf(String::isNotBlank), card.eventDate?.let(::formatConcertDate)).forEach { detail ->
                    addView(ui.space(4))
                    addView(ui.text(detail, 14, ui.palette.muted))
                }
            }, ui.weight())
            card.link?.let { link ->
                addView(ui.button("Билеты") { browser(link) }.apply { setTextColor(ui.palette.accentText) })
            }
        }
    }

    private fun concertCityLabel() = cityName.ifBlank { "Рядом" }

    private fun chooseCity() {
        val page = route
        action {
            val cities = store.concertCities()
            if (route !== page) return@action
            choose("Город", listOf("Рядом") + cities.map { it.second }, cities.indexOfFirst { it.first == city } + 1) { index ->
                val chosen = cities.getOrNull(index - 1)
                if (city == chosen?.first) return@choose
                city = chosen?.first
                cityName = chosen?.second.orEmpty()
                store.preferences.edit().putString("city", city).putString("cityName", cityName).apply()
                if (route === page) {
                    findViewById<TextView>(CONCERT_CITY_BUTTON)?.text = concertCityLabel()
                    restorePosition = null
                    listHasContent = false
                    pageHasRows = false
                    rows(emptyList(), transient = true)
                    loadConcerts()
                }
            }
        }
    }

    private fun loadRooms(): Unit = loadRows {
        val rooms = store.online { waveRooms() }
        buildList {
            add(shortcut(Symbol.ADD, "Создать приглашение") {
                action {
                    val room = store.online { createWaveRoom() }
                    if (route.screen == Screen.WAVE_ROOMS) loadRooms()
                    showRoom(room)
                }
            })
            if (rooms.isEmpty()) add(note("Пригласите друга, чтобы слушать волну по вашим общим вкусам."))
            else rooms.forEach { room ->
                val detail = when {
                    room.canListen -> room.people.joinToString(" · ")
                    room.status == "DRAFT" -> "Ожидает участника"
                    else -> "Волна недоступна"
                }
                add(shortcut(Symbol.WAVE, room.name, detail) { showRoom(room) })
            }
        }
    }

    private fun showRoom(room: WaveRoom, invite: Boolean = false) {
        val actions = buildList<Pair<String, () -> Unit>> {
            if (room.canListen) add("Слушать" to { startWave(room.seeds, room.name) })
            if (invite && room.status != "DISABLED") add("Принять приглашение" to {
                action {
                    val joined = store.online { enterWaveRoom(room.id) }
                    if (route.screen == Screen.WAVE_ROOMS) loadRooms()
                    showRoom(joined)
                }
            })
            if (room.status != "DISABLED") add("Поделиться ссылкой" to { share(room.link) })
            if (!invite) add("Покинуть волну" to {
                confirm("Покинуть общую волну?", "Покинуть") {
                    action {
                        store.online { exitWaveRoom(room.id) }
                        if (route.screen == Screen.WAVE_ROOMS) loadRooms()
                    }
                }
            })
        }
        if (actions.isEmpty()) toast("Приглашение больше не действует")
        else choose(room.name, actions.map { it.first }) { actions[it].second() }
    }

    private fun pageMenu(page: MusicPage, anchor: View) {
        val card = page.card
        val options = mutableListOf<MenuAction>()
        fun item(title: String, icon: Symbol, destructive: Boolean = false, run: () -> Unit) {
            options += MenuAction(title, icon, destructive, run)
        }
        if (card.kind != Kind.ARTIST) item("Сортировка и фильтры", Symbol.SORT) { trackListMenu(page, anchor) }
        if (card.kind == Kind.ALBUM && !card.isPodcast) item("Волна по альбому", Symbol.WAVE) {
            startWave(listOf("album:${card.id}"), "Волна по альбому «${card.title}»")
        }
        if (card.kind == Kind.PLAYLIST) item("Волна по плейлисту", Symbol.WAVE) {
            startWave(listOf("playlist:${card.owner}_${card.id}"), "Волна по плейлисту «${card.title}»")
        }
        if (card.kind in setOf(Kind.ARTIST, Kind.ALBUM)) item("Подменить ${if (card.kind == Kind.ARTIST) "исполнителя" else "альбом"}", Symbol.EDIT) {
            openReplacement(ReplacementTarget(card.kind.name.lowercase(Locale.ROOT), card.id, card.title))
        }
        card.url?.let { url -> item("Поделиться", Symbol.SHARE) { share(url) } }
        if (card.kind == Kind.ALBUM || card.kind == Kind.PLAYLIST && card.owner != userId) {
            val liked = card.key in store.savedCards.value
            item(if (liked) "Убрать из коллекции" else "Добавить в коллекцию", if (liked) Symbol.HEART_SLASH else Symbol.HEART) {
                action { store.save(card) }
            }
        }
        if (page.tracks.isNotEmpty()) item("Скачать треки", Symbol.DOWNLOAD) {
            action { store.files.enqueue(page.tracks); toast("Загрузки добавлены") }
        }
        if (card.kind == Kind.PLAYLIST && page.tracks.isNotEmpty()) {
            item("Экспортировать ссылки", Symbol.LINK) {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText(card.title, page.tracks.joinToString("\n") { it.url }))
                toast("Ссылки скопированы")
            }
            item("Экспортировать плейлист M3U", Symbol.FILE) {
                exportPlaylistText = playlistM3u(page.tracks)
                exportPlaylistDocument.launch(card.title.replace(Regex("""[\\/:*?"<>|]"""), "_").take(140) + ".m3u8")
            }
        }
        if (card.kind == Kind.PLAYLIST && (card.owner == userId || card.key in store.savedCards.value)) {
            item(if (store.autoDownload(card)) "Выключить автоскачивание" else "Скачивать новые треки", Symbol.REPEAT) {
                store.setAutoDownload(card, enabled = !store.autoDownload(card))
            }
        }
        if (card.kind == Kind.PLAYLIST && card.owner == userId) {
            item("Изменить порядок", Symbol.REORDER) { setReordering(true) }
            item("Загрузить свои аудиофайлы", Symbol.ARROW_UP) { uploadTo(card) }
            item("Изменить описание", Symbol.FILE) {
                input("Описание плейлиста", page.description.orEmpty(), "Описание") { value ->
                    action {
                        store.online { editPlaylistDetails(card, value) }
                        if (route.card?.key == card.key) loadDetails(card)
                    }
                }
            }
            item("Сменить обложку", Symbol.PHOTO) {
                mediaPickerPlaylist = card
                playlistCoverDocument.launch("image/*")
            }
            item(if (page.publicPlaylist == true) "Сделать приватным" else "Открыть доступ по ссылке", Symbol.LINK) {
                action {
                    store.online { setPlaylistPublic(card, page.publicPlaylist != true) }
                    if (route.card?.key == card.key) loadDetails(card)
                }
            }
            item("Переименовать", Symbol.EDIT) {
                input("Название плейлиста", card.title, "Название") { name ->
                    action {
                        store.online { renamePlaylist(card, name) }
                        val changed = card.copy(title = name)
                        store.changeLocalPlaylist(changed)
                        if (route.card?.key == card.key) {
                            route.card = changed
                            loadDetails(changed)
                        }
                    }
                }
            }
            item("Удалить плейлист", Symbol.TRASH, destructive = true) {
                confirm("Удалить «${card.title}»?", "Удалить") {
                    action {
                        store.deleteOwnedPlaylist(card)
                        if (route.card?.key == card.key) {
                            stack.removeLast()
                            render()
                        }
                    }
                }
            }
        }
        actionMenu(anchor, options)
    }

    private fun uploadTo(card: Card?) {
        mediaPickerPlaylist = card
        uploadTrackDocuments.launch(arrayOf("audio/*"))
    }

    private fun cardMenu(card: Card, anchor: View) {
        val items = buildList {
            add(MenuAction("Открыть", Symbol.LIBRARY) { openCard(card) })
            if (card.kind == Kind.ALBUM && !card.isPodcast) {
                add(MenuAction("Волна по альбому", Symbol.WAVE) {
                    startWave(listOf("album:${card.id}"), "Волна по альбому «${card.title}»")
                })
            } else if (card.kind == Kind.ARTIST) {
                add(MenuAction("Волна по исполнителю", Symbol.WAVE) {
                    startWave(listOf("artist:${card.id}"), card.title)
                })
            } else if (card.kind == Kind.PLAYLIST) {
                add(MenuAction("Волна по плейлисту", Symbol.WAVE) {
                    startWave(listOf("playlist:${card.owner}_${card.id}"), "Волна по плейлисту «${card.title}»")
                })
            }
            card.url?.let { url -> add(MenuAction("Поделиться", Symbol.SHARE) { share(url) }) }
            if (card.kind in setOf(Kind.ALBUM, Kind.ARTIST, Kind.PLAYLIST) && card.owner != userId) {
                val saved = card.key in store.savedCards.value
                add(MenuAction(if (saved) "Убрать из коллекции" else "В коллекцию", if (saved) Symbol.HEART_SLASH else Symbol.HEART) {
                    action { store.save(card) }
                })
            }
        }
        actionMenu(anchor, items)
    }

    internal fun copyTrackTitle(track: Track) {
        val text = track.copyLabel
        if (text.isBlank()) return
        getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("Трек", text))
        toast("Скопировано")
    }

    internal fun trackMenu(track: Track, playlist: Card? = null, anchor: View? = null) {
        val options = mutableListOf<MenuAction>()
        fun item(title: String, icon: Symbol, destructive: Boolean = false, run: () -> Unit) {
            options += MenuAction(title, icon, destructive, run)
        }
        val liked = track.id in store.likes.value
        val disliked = track.id in store.dislikes.value
        if (anchor == null) item("Устройства Яндекс Музыки", Symbol.SPEAKER, run = ::openDevices)
        item(if (liked) "Убрать из «Мне нравится»" else "Нравится", if (liked) Symbol.HEART_SLASH else Symbol.HEART) { rate(track) }
        item(if (disliked) "Снять дизлайк" else "Не нравится", Symbol.THUMB_DOWN) { rate(track, true) }
        if (currentTrack()?.id == track.id && (userId?.let { store.allowsPluginAudio(it, track.id) && store.versions.hasAudio(track.id) } == true ||
                store.files.hasReplacement(track))) {
            item("Версия трека", Symbol.WAVE) { chooseVersion(track) }
        }
        if ((store.externalFallbackEnabled && !store.offline && !store.versions.isSyntheticTrackId(track.id)) ||
            store.files.hasPinnedExternal(track) || store.externalAudio.hasPinnedVariant(track.id)
        ) {
            item("Варианты из других сервисов", Symbol.LINK) { showExternalVariants(track) }
        }
        item("Добавить в плейлист", Symbol.PLAYLIST_ADD) { pickPlaylist(listOf(track)) }
        if (track.uploaded) item("Редактировать трек", Symbol.EDIT) { editUploadedTrack(track) }
        item("Подменить трек", Symbol.EDIT) { openReplacement(ReplacementTarget("track", track.id, track.title, track)) }
        val downloadStatus = store.files.status.value[track.id]
        if (store.files.has(track)) item("Удалить с устройства", Symbol.TRASH, true) { action { store.files.remove(track) } }
        else if (store.files.canDownload(track) && (downloadStatus == null || downloadStatus.error != null)) {
            item(if (downloadStatus == null) "Скачать" else "Повторить загрузку", Symbol.DOWNLOAD) {
                action { store.files.enqueue(listOf(track)); toast("Трек добавлен в загрузки") }
            }
        }
        if (anchor != null && (controller?.mediaItemCount ?: 0) > 0) {
            item("Играть следующим", Symbol.QUEUE_NEXT) { enqueue(track, next = true) }
            item("В конец очереди", Symbol.QUEUE_LAST) { enqueue(track, next = false) }
        }
        if (track.album != null) item("Перейти к альбому", Symbol.LIBRARY) { openTrackAlbum(track) }
        track.artists.filter { it.id.isNotBlank() }.take(3).forEach { artist ->
            item(artist.title, Symbol.MIC_MUSIC) { openCard(artist) }
        }
        if (QueueItems.context(controller?.currentMediaItem).kind == "radio") track.artists.firstOrNull { it.id.isNotBlank() }?.let { artist ->
            item("Не рекомендовать исполнителя", Symbol.PERSON_MINUS) {
                action {
                    store.hideArtist(artist.id, true)
                    toast("Исполнитель скрыт из рекомендаций")
                    if (currentTrack()?.id == track.id) next()
                }
            }
        }
        item("Волна по треку", Symbol.WAVE) {
            closePlayer()
            startWave(listOf("track:${track.id}"), "Волна по треку «${track.title}»")
        }
        item("Поделиться", Symbol.SHARE) { share(track.url) }
        item("Скопировать исполнителя и название", Symbol.COPY) { copyTrackTitle(track) }
        store.files.extension(track)?.let { ext ->
            item("Сохранить аудиофайл", Symbol.FILE) { export(track, ext) }
        }
        item("Подменить аудиофайл", Symbol.NOTE) { documentTrack = track; importAudio.launch(arrayOf("audio/*")) }
        if (store.files.hasReplacement(track)) item("Удалить подмену", Symbol.TRASH, true) {
            action { store.files.removeReplacement(track); toast("Подмена удалена") }
        }
        if (playlist != null) item("Убрать из плейлиста", Symbol.MINUS_CIRCLE, true) {
            action { store.editPlaylistTracks(playlist, listOf(track), remove = true); loadDetails(playlist) }
        }
        if (anchor == null) trackActionsSheet(track, options) else actionMenu(anchor, options)
    }

    private fun editUploadedTrack(track: Track) {
        val uid = userId ?: return
        tuneTrackEditor(track) { title, artist ->
            action {
                if (store.requireUser().uid != uid) return@action
                store.online { changeUploadedTrack(track.id, title, artist) }
                if (userId != uid) return@action
                fun update(item: Track) = if (item.id == track.id) item.withUploadedMetadata(title, artist) else item
                store.files.updateUploadedMetadata(uid, track.id, title, artist)
                controller?.let { player ->
                    for (index in 0 until player.mediaItemCount) {
                        val item = player.getMediaItemAt(index)
                        val queued = QueueItems.track(item) ?: continue
                        if (queued.id == track.id) {
                            val updated = update(queued)
                            store.files.remember(listOf(updated))
                            player.replaceMediaItem(index, QueueItems.make(updated, QueueItems.context(item)))
                        }
                    }
                }
                home = home?.let { it.copy(recent = it.recent.map(::update)) }
                trackList = trackList?.let { it.copy(tracks = it.tracks.map(::update)) }
                details = details?.let { it.copy(tracks = it.tracks.map(::update)) }
                searchPages.replaceAll { _, page ->
                    val result = page.results
                    page.copy(results = result.copy(tracks = result.tracks.map(::update),
                        best = (result.best as? SearchBest.Song)?.let { SearchBest.Song(update(it.track)) } ?: result.best))
                }
                when (route.screen) {
                    Screen.SEARCH -> searchRows(keepScroll = true)
                    Screen.DOWNLOADS -> downloads()
                    Screen.DETAILS -> details?.let { rows(detailRows(it), keepScroll = true) }
                    Screen.HOME -> showHome(keepScroll = true)
                    else -> trackList?.let { rows(listRows(it), keepScroll = true) }
                }
                toast("Трек обновлён в Яндекс Музыке")
            }
        }
    }

    internal fun chooseVersion(track: Track) {
        val uid = store.requireUser().uid
        val current = store.files.selectedVersion(uid, track.id)
        val options = buildList {
            add("Авто" to "auto")
            if (track.originalAvailable != false && !track.unavailable) add("Яндекс Музыка" to "original")
            if (store.allowsPluginAudio(uid, track.id) && store.versions.hasAudio(track.id)) {
                add((if (store.versions.isCatalogTrack(track.id)) "Каталог Tune" else "Без цензуры") to "alternate")
            }
            if (store.files.hasReplacement(track)) add("Моя подмена" to "local")
        }
        val selected = options.indexOfFirst { it.second == current }.takeIf { it >= 0 } ?: 0
        choose("Версия трека", options.map { it.first }, selected) { index ->
            store.files.selectVersion(track, options[index].second)
            reloadVersion(track.id)
        }
    }

    internal fun reloadVersion(trackId: String, resetPosition: Boolean = false, autoplay: Boolean = false) {
        val args = Bundle().apply {
            putString("track", trackId)
            putBoolean("reset", resetPosition)
            putBoolean("autoplay", autoplay)
        }
        controller?.sendCustomCommand(androidx.media3.session.SessionCommand(QueueItems.RELOAD_VERSION, Bundle.EMPTY), args)
    }

    internal fun showExternalVariants(track: Track) {
        val dark = playerPanel != null
        val style = if (dark) TuneUi(this) else ui
        val body = style.column()
        lateinit var dialog: android.app.Dialog
        var closed = false
        var loading = false

        val listContainer = style.column()
        lateinit var renderOptions: (List<ExternalAudioOption>) -> Unit
        lateinit var loadOptions: (Boolean) -> Unit

        val refreshButton = style.line("Обновить", 14, style.palette.muted, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = style.dp(40)
            setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
            background = style.touch(radius = 12)
            isFocusable = true
            visibility = if (store.offline) View.GONE else View.VISIBLE
            setOnClickListener {
                if (!loading && !store.offline) loadOptions(true)
            }
        }

        val header = style.row().apply {
            setPadding(style.dp(20), style.dp(18), style.dp(12), style.dp(12))
            addView(style.column().apply {
                addView(style.line("Варианты трека", 19, style.palette.text, bold = true))
                val subtitle = listOf(track.artistText, track.title).filter(String::isNotBlank).joinToString(" — ")
                if (subtitle.isNotBlank()) {
                    addView(style.line(subtitle, 13, style.palette.muted).apply {
                        setPadding(0, style.dp(2), 0, 0)
                    })
                }
            }, style.weight())
            addView(refreshButton)
            addView(style.line("Закрыть", 15, style.palette.accentText, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = style.dp(40)
                setPadding(style.dp(10), style.dp(8), style.dp(12), style.dp(8))
                background = style.touch(radius = 12)
                isFocusable = true
                setOnClickListener { dialog.dismiss() }
            })
        }
        body.addView(header, style.full())
        body.addView(style.divider(), style.full(1))

        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listContainer, FrameLayout.LayoutParams(-1, -2))
        }
        val usable = android.graphics.Rect().also(window.decorView::getWindowVisibleDisplayFrame)
        val maxHeight = (usable.height() * 62) / 100
        body.addView(scroller, LinearLayout.LayoutParams(-1, maxHeight))

        renderOptions = { options ->
            listContainer.removeAllViews()
            val activeUrl = store.externalAudio.activeHitUrl(track.id)
            val activeSource = store.externalAudio.activeSources.value[track.id] ?: store.externalAudio.pinnedSource(track.id)
            val isPinned = store.files.hasPinnedExternal(track) || store.externalAudio.hasPinnedVariant(track.id)

            if (isPinned) {
                listContainer.addView(style.row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = style.dp(50)
                    setPadding(style.dp(20), style.dp(8), style.dp(20), style.dp(8))
                    background = style.touch()
                    isFocusable = true
                    addView(style.line("Автовыбор", 15, style.palette.accentText, bold = true), style.weight())
                    setOnClickListener {
                        dialog.dismiss()
                        val uid = userId ?: store.profile.value?.uid
                        if (uid != null) store.files.clearPinnedExternal(uid, track.id)
                        else store.externalAudio.clearPinnedHit(track.id)
                        if (currentTrack()?.id == track.id) reloadVersion(track.id, resetPosition = true, autoplay = true)
                    }
                }, style.full())
                listContainer.addView(style.divider(), style.full(1).apply { marginStart = style.dp(20) })
            }

            if (options.isEmpty()) {
                val savedSource = if (isPinned) store.externalAudio.pinnedSource(track.id) ?: activeSource else null
                if (savedSource != null) {
                    val savedTitle = store.externalAudio.pinnedTitle(track.id) ?: track.title
                    val savedArtist = store.externalAudio.pinnedArtist(track.id).orEmpty()
                    val savedDur = store.externalAudio.pinnedDurationMs(track.id)
                    val badgeBg = androidx.core.graphics.ColorUtils.setAlphaComponent(style.palette.accent, 38)
                    listContainer.addView(style.row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = style.dp(56)
                        setPadding(style.dp(20), style.dp(8), style.dp(16), style.dp(8))
                        addView(style.column().apply {
                            addView(style.line(savedTitle, 15, style.palette.accentText, bold = true))
                            val dur = if (savedDur > 0) " · ${timeLabel(savedDur)}" else ""
                            val sub = (savedArtist.ifBlank { savedSource.displayName }) + dur
                            addView(style.line(sub, 13, style.palette.muted).apply { setPadding(0, style.dp(2), 0, 0) })
                        }, style.weight())
                        addView(style.line(savedSource.shortName, 11, style.palette.accentText, bold = true).apply {
                            background = style.shape(badgeBg, 8)
                            setPadding(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
                        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
                        addView(IconView(this@MainActivity, Symbol.CHECK, style.palette.accentText).apply { iconSize = 17 },
                            LinearLayout.LayoutParams(style.dp(22), style.dp(22)).apply { marginStart = style.dp(8) })
                    }, style.full())
                } else {
                    val emptyText = if (store.offline) "Офлайн-режим: сохранённого варианта нет" else "Варианты не найдены"
                    listContainer.addView(style.text(emptyText, 15, style.palette.muted).apply {
                        gravity = Gravity.CENTER
                        setPadding(style.dp(20), style.dp(30), style.dp(20), style.dp(34))
                    }, style.full())
                }
            } else {
                val badgeBg = androidx.core.graphics.ColorUtils.setAlphaComponent(style.palette.accent, 38)
                options.forEachIndexed { idx, option ->
                    if (idx > 0) {
                        listContainer.addView(style.divider(), style.full(1).apply { marginStart = style.dp(20) })
                    }
                    val cand = option.candidate
                    val isSelected = if (activeUrl != null) cand.streamUrl == activeUrl else cand.source == activeSource && idx == 0
                    listContainer.addView(style.row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = style.dp(56)
                        setPadding(style.dp(20), style.dp(8), style.dp(16), style.dp(8))
                        background = style.touch()
                        isFocusable = true
                        addView(style.column().apply {
                            addView(style.line(cand.title, 15, if (isSelected) style.palette.accentText else style.palette.text, bold = true))
                            val dur = if (cand.durationMs > 0) " · ${timeLabel(cand.durationMs)}" else ""
                            val sub = (cand.artist.ifBlank { cand.source.displayName }) + dur
                            addView(style.line(sub, 13, style.palette.muted).apply { setPadding(0, style.dp(2), 0, 0) })
                        }, style.weight())
                        addView(style.line(cand.source.shortName, 11, style.palette.accentText, bold = true).apply {
                            background = style.shape(badgeBg, 8)
                            setPadding(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
                        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(8) })
                        if (isSelected) {
                            addView(IconView(this@MainActivity, Symbol.CHECK, style.palette.accentText).apply { iconSize = 17 },
                                LinearLayout.LayoutParams(style.dp(22), style.dp(22)).apply { marginStart = style.dp(8) })
                        }
                        setOnClickListener {
                            dialog.dismiss()
                            lifecycleScope.launch {
                                toast("Сохраняем: ${cand.source.displayName}…")
                                val hit = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    store.externalAudio.resolveOption(option)
                                }
                                if (hit == null) {
                                    toast("Этот вариант недоступен")
                                    return@launch
                                }
                                val uid = userId ?: store.profile.value?.uid
                                val savedOk = try {
                                    if (uid != null) {
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            store.files.savePinnedExternal(uid, track, hit)
                                        }
                                    }
                                    true
                                } catch (_: Exception) {
                                    false
                                }
                                if (!savedOk) {
                                    toast("Не удалось сохранить вариант")
                                    return@launch
                                }
                                store.files.remember(listOf(track))
                                store.externalAudio.pinHit(track.id, hit)
                                if (currentTrack()?.id == track.id) {
                                    reloadVersion(track.id, resetPosition = true, autoplay = true)
                                } else {
                                    playTracks(listOf(track), 0, PlayContext(name = track.title))
                                }
                            }
                        }
                    }, style.full())
                }
            }
        }

        loadOptions = { forceRefresh ->
            loading = true
            refreshButton.alpha = 0.45f
            listContainer.removeAllViews()
            listContainer.addView(style.row().apply {
                gravity = Gravity.CENTER
                setPadding(style.dp(20), style.dp(28), style.dp(20), style.dp(28))
                addView(android.widget.ProgressBar(this@MainActivity).apply {
                    isIndeterminate = true
                }, LinearLayout.LayoutParams(style.dp(24), style.dp(24)))
                addView(style.text("Ищем варианты…", 15, style.palette.muted).apply {
                    setPadding(style.dp(12), 0, 0, 0)
                })
            }, style.full())
            lifecycleScope.launch {
                val options = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    store.externalAudio.searchAllOptions(track, forceRefresh = forceRefresh)
                }
                if (closed || !dialog.isShowing) return@launch
                loading = false
                refreshButton.alpha = 1f
                renderOptions(options)
            }
        }

        val cached = store.externalAudio.cachedOptions(track.id)
        if (cached != null) {
            renderOptions(cached)
        } else if (store.offline) {
            renderOptions(emptyList())
        }

        dialog = bottomSheet(body, dark = dark, scrollContent = false).apply {
            setOnDismissListener { closed = true }
        }
        dialog.show()
        dialog.window?.setLayout(-1, -2)

        if (cached == null && !store.offline) {
            loadOptions(false)
        }
    }

    private fun setAlternateEnabled(enabled: Boolean) {
        store.alternateEnabled = enabled
        home = null
        homeLoaded = false
        searchPages.clear()
        action {
            val ready = !enabled || store.refreshVersions()
            if (store.alternateEnabled != enabled) return@action
            if (!ready) {
                if (!store.offline) toast("Не удалось загрузить список треков без цензуры")
                return@action
            }
            currentTrack()?.let { reloadVersion(it.id) }
        }
    }

    private fun setCatalogEnabled(enabled: Boolean) {
        store.catalogEnabled = enabled
        home = null
        homeLoaded = false
        searchPages.clear()
        action {
            val ready = !enabled || store.refreshVersions(forceCatalog = true)
            if (store.catalogEnabled != enabled) return@action
            if (!ready) {
                if (!store.offline) toast("Не удалось загрузить каталог Tune")
                return@action
            }
            currentTrack()?.let { reloadVersion(it.id) }
        }
    }

    private fun pickAutoDownloadPlaylists() {
        val cards = store.ownPlaylists.value
        val style = ui
        val body = style.column()
        val sheet = bottomSheet(body, dark = false, scrollContent = false)
        body.addView(FrameLayout(this).apply {
            addView(style.line("Плейлисты для автоскачивания", 17, bold = true).apply { gravity = Gravity.CENTER },
                FrameLayout.LayoutParams(-1, -1).apply { marginStart = style.dp(64); marginEnd = style.dp(64) })
            addView(style.line("Готово", 16, style.palette.accentText, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(style.dp(14), 0, style.dp(14), 0)
                background = style.touch()
                isFocusable = true
                pressFeedback(.94f)
                setOnClickListener { sheet.dismiss() }
            }, FrameLayout.LayoutParams(-2, -1, Gravity.END).apply { marginEnd = style.dp(4) })
        }, style.full(52))
        val rows = style.column().apply { setPadding(0, style.dp(4), 0, style.dp(12)) }
        if (cards.isEmpty()) {
            rows.addView(style.text("У вас пока нет своих плейлистов", 15, style.palette.muted).apply {
                gravity = Gravity.CENTER
                setPadding(style.dp(24), style.dp(28), style.dp(24), style.dp(28))
            }, style.full())
        } else {
            cards.forEach { card ->
                val sub = if (card.trackCount > 0) trackCount(card.trackCount) else card.subtitle.ifBlank { "Плейлист" }
                val check = IconView(this, Symbol.CHECK_CIRCLE, style.palette.accentText).apply {
                    iconSize = 20
                    visibility = if (store.autoDownload(card)) View.VISIBLE else View.INVISIBLE
                }
                rows.addView(style.row().apply {
                    setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
                    background = style.touch()
                    isFocusable = true
                    pressFeedback(.96f)
                    addView(style.art(card.cover, 120, corner = 10), LinearLayout.LayoutParams(style.dp(50), style.dp(50)))
                    addView(style.column().apply {
                        setPadding(style.dp(12), 0, style.dp(8), 0)
                        addView(style.line(card.title, 16, bold = true))
                        addView(style.space(3))
                        addView(style.line(sub, 14, style.palette.muted))
                    }, style.weight())
                    addView(check, LinearLayout.LayoutParams(style.dp(28), style.dp(28)))
                    setOnClickListener {
                        val next = !store.autoDownload(card)
                        store.setAutoDownload(card, enabled = next)
                        check.visibility = if (store.autoDownload(card)) View.VISIBLE else View.INVISIBLE
                    }
                }, style.full())
            }
        }
        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(rows, FrameLayout.LayoutParams(-1, -2))
        }
        body.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
        val usable = android.graphics.Rect().also(window.decorView::getWindowVisibleDisplayFrame)
        rows.measure(
            View.MeasureSpec.makeMeasureSpec(usable.width().coerceAtLeast(style.dp(320)), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val sheetHeight = minOf(style.dp(52) + rows.measuredHeight, (usable.height() * .74f).toInt()).coerceAtLeast(style.dp(160))
        sheet.setOnDismissListener {
            if (route.screen == Screen.SETTINGS) settings(loadAi = false, force = true)
        }
        sheet.window?.setWindowAnimations(R.style.TuneSheetAnimation)
        sheet.show()
        sheet.window?.setLayout(-1, sheetHeight)
    }

    internal fun pickPlaylist(tracks: List<Track>, done: () -> Unit = {}) {
        action {
            val uid = store.requireUser().uid
            val cards = store.online { playlists(uid) }
            val dark = playerPanel != null
            val style = if (dark) TuneUi(this) else ui
            val body = style.column()
            val sheet = bottomSheet(body, dark = dark, scrollContent = false)
            body.addView(FrameLayout(this).apply {
                val heading = if (tracks.size == 1) "Добавить в плейлист" else "Добавить в плейлист: ${tracks.size}"
                addView(style.line(heading, 17, bold = true).apply { gravity = Gravity.CENTER },
                    FrameLayout.LayoutParams(-1, -1).apply { marginStart = style.dp(80); marginEnd = style.dp(80) })
                addView(style.line("Отмена", 16, style.palette.accentText, bold = true).apply {
                    gravity = Gravity.CENTER
                    setPadding(style.dp(14), 0, style.dp(14), 0)
                    background = style.touch()
                    isFocusable = true
                    pressFeedback(.94f)
                    setOnClickListener { sheet.dismiss() }
                }, FrameLayout.LayoutParams(-2, -1, Gravity.END).apply { marginEnd = style.dp(4) })
            }, style.full(52))
            val rows = style.column().apply { setPadding(0, style.dp(4), 0, style.dp(12)) }
            rows.addView(style.row().apply {
                setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
                background = style.touch()
                isFocusable = true
                pressFeedback(.96f)
                addView(IconView(this@MainActivity, Symbol.ADD, Color.BLACK).apply {
                    iconSize = 20
                    background = style.shape(style.palette.accent, 10)
                }, LinearLayout.LayoutParams(style.dp(50), style.dp(50)))
                addView(style.line("Новый плейлист", 16, bold = true).apply {
                    setPadding(style.dp(12), 0, 0, 0)
                }, style.weight())
                setOnClickListener {
                    sheet.dismiss()
                    input("Новый плейлист", "", "Название") { title ->
                        action {
                            val card = store.online { createPlaylist(uid, title) }
                            store.changeLocalPlaylist(card)
                            store.editPlaylistTracks(card, tracks)
                            toast("Добавлено в «${card.title}»")
                            done()
                        }
                    }
                }
            }, style.full())
            val membership = linkedMapOf<String, Set<String>>()
            val checkIcons = linkedMapOf<String, IconView>()
            fun isAllIn(card: Card): Boolean =
                membership[card.key]?.let { ids -> tracks.all { it.id in ids } } == true

            cards.forEach { card ->
                store.cachedPlaylistTrackIds(card)?.let { membership[card.key] = it }
                val sub = if (card.trackCount > 0) trackCount(card.trackCount) else card.subtitle.ifBlank { "Плейлист" }
                val check = IconView(this@MainActivity, Symbol.CHECK_CIRCLE, style.palette.accentText).apply {
                    iconSize = 20
                    visibility = if (isAllIn(card)) View.VISIBLE else View.INVISIBLE
                }
                checkIcons[card.key] = check
                rows.addView(style.row().apply {
                    setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
                    background = style.touch()
                    isFocusable = true
                    pressFeedback(.96f)
                    addView(style.art(card.cover, 120, corner = 10), LinearLayout.LayoutParams(style.dp(50), style.dp(50)))
                    addView(style.column().apply {
                        setPadding(style.dp(12), 0, style.dp(8), 0)
                        addView(style.line(card.title, 16, bold = true))
                        addView(style.space(3))
                        addView(style.line(sub, 14, style.palette.muted))
                    }, style.weight())
                    addView(check, LinearLayout.LayoutParams(style.dp(28), style.dp(28)))
                    setOnClickListener {
                        sheet.dismiss()
                        action {
                            if (tracks.size == 1 && isAllIn(card)) {
                                store.editPlaylistTracks(card, tracks, remove = true)
                                toast("Убрано из «${card.title}»")
                                done()
                            } else if (tracks.size > 1) {
                                val existing = membership[card.key].orEmpty()
                                val missing = tracks.filterNot { it.id in existing }
                                if (missing.isEmpty()) {
                                    toast("Уже в «${card.title}»")
                                } else {
                                    store.editPlaylistTracks(card, missing)
                                    toast("Добавлено в «${card.title}»")
                                    done()
                                }
                            } else {
                                store.editPlaylistTracks(card, tracks)
                                toast("Добавлено в «${card.title}»")
                                done()
                            }
                        }
                    }
                }, style.full())
            }
            val scroller = ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(rows, FrameLayout.LayoutParams(-1, -2))
            }
            body.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
            val usable = android.graphics.Rect().also(window.decorView::getWindowVisibleDisplayFrame)
            rows.measure(
                View.MeasureSpec.makeMeasureSpec(usable.width().coerceAtLeast(style.dp(320)), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val sheetHeight = minOf(style.dp(52) + rows.measuredHeight, (usable.height() * .74f).toInt()).coerceAtLeast(style.dp(160))
            sheet.window?.setWindowAnimations(R.style.TuneSheetAnimation)
            sheet.show()
            sheet.window?.setLayout(-1, sheetHeight)
            lifecycleScope.launch {
                val fresh = optional { store.refreshPlaylistTrackIds(cards) } ?: return@launch
                if (!sheet.isShowing) return@launch
                membership.putAll(fresh)
                cards.forEach { card ->
                    checkIcons[card.key]?.visibility = if (isAllIn(card)) View.VISIBLE else View.INVISIBLE
                }
            }
        }
    }

    private fun export(track: Track, ext: String) {
        documentTrack = track
        val title = listOf(track.artistText, track.title).filter(String::isNotBlank).joinToString(" — ")
            .replace(Regex("""[\\/:*?"<>|]"""), "_").take(150)
        exportAudio.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(when (ext) { "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; else -> "audio/$ext" })
            .putExtra(Intent.EXTRA_TITLE, "$title.$ext"))
    }

    internal fun share(url: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null))
    }

    internal fun browser(url: String) {
        if (Uri.parse(url).scheme != "https") return
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, Uri.parse(url)), null)
                .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, MainActivity::class.java))))
        } catch (_: android.content.ActivityNotFoundException) { toast("Браузер не найден") }
    }

    internal fun rate(track: Track, dislike: Boolean = false) {
        root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        action {
            val add = store.rate(track, dislike)
            if (dislike && add && currentTrack()?.id == track.id && QueueItems.context(controller?.currentMediaItem).wave != null) next()
            if (route.screen == if (dislike) Screen.DISLIKES else Screen.LIKES) load()
            if (route.screen == Screen.LIBRARY) library()
        }
    }

    private fun settings(loadAi: Boolean = true, force: Boolean = false) {
        val account = store.profile.value ?: return
        if (!force && lyricsMirrorField?.hasFocus() == true) {
            pendingSettingsRefresh = true
            return
        }
        if (force) lyricsMirrorField?.clearFocus()
        pendingSettingsRefresh = false
        val scroll = settingsScroll ?: return
        val body = settingsBody ?: return
        val prefs = store.preferences
        val qualities = listOf("lossless" to "Высокое", "nq" to "Обычное", "lq" to "Экономное")
        val appearanceOptions = listOf("system" to "Как в системе", "dark" to "Тёмная", "light" to "Светлая")
        val transitionOptions = listOf(0 to "Выключен", -1 to "Авто", 3 to "3 секунды", 5 to "5 секунд", 8 to "8 секунд")
        val destructive = if (ui.palette.light) 0xffba2828.toInt() else 0xffff6861.toInt()
        val downloaded = store.files.downloaded()
        val savedScrollY = restorePosition?.offset ?: scroll.scrollY
        restorePosition = null
        lyricsMirrorField = null
        body.removeAllViews()
        buildList {
            availableUpdate?.let { update ->
                add(settingsGroupView("Доступна версия ${update.version}", update.notes) {
                    line("Скачать APK", color = ui.palette.accentText) { showUpdate(update) }
                })
            }
            add(settingsGroupView("Аккаунт", "Без Плюса Яндекс отдаёт только отрывки треков.") {
                add(lineView().apply {
                    addView(ui.text(account.name.take(1).uppercase(), 20, Color.BLACK, bold = true).apply {
                        gravity = Gravity.CENTER
                        background = ui.shape(ui.palette.accent, 24)
                    }, LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
                    addView(ui.column().apply {
                        setPadding(ui.dp(14), 0, ui.dp(8), 0)
                        addView(ui.text(account.name, 17, bold = true))
                        if (account.login.isNotBlank()) {
                            addView(ui.space(3))
                            addView(ui.text(account.login, 14, ui.palette.muted))
                        }
                    }, ui.weight())
                    addView(ui.text(if (account.plus) "Плюс активен" else "Без Плюса", 13,
                        if (account.plus) Color.BLACK else ui.palette.text, bold = true).apply {
                        background = ui.shape(if (account.plus) ui.palette.accent else ui.palette.lifted, 16)
                        setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
                    })
                })
                store.accounts().filterNot { it.uid == account.uid }.forEach { saved ->
                    line(saved.name.ifBlank { saved.login }, "Переключиться", Symbol.ACCOUNT) { action { store.switchAccount(saved) } }
                }
                line("Добавить аккаунт", color = ui.palette.accentText) {
                    login.launch(Intent(this@MainActivity, LoginActivity::class.java).putExtra(LoginActivity.ADD_ACCOUNT, true))
                }
            })
            add(settingsGroupView(footer = "Вместо версий с вырезанными словами играют оригинальные из списка FckCensor. Треки, удалённые из Яндекса, но оставшиеся в списке, снова доступны.") {
                toggle("Без цензуры", store.alternateEnabled, change = ::setAlternateEnabled)
            })
            add(settingsGroupView(footer = "Дополнительные треки, альбомы, исполнители и плейлисты из каталога Tune. У таких треков значок T.") {
                toggle("Каталог Tune", store.catalogEnabled, change = ::setCatalogEnabled)
            })
            add(settingsGroupView(
                "Другие сервисы",
                "Недоступные в Яндекс Музыке треки автоматически ищутся во ВКонтакте, открытых музыкальных каталогах и SoundCloud по исполнителю, названию и длительности. Функция экспериментальная: срабатывает не для всех треков, иногда может найтись другая версия. Для SoundCloud и YouTube Music может понадобиться VPN или прокси."
            ) {
                toggle("Искать недоступные треки", store.externalFallbackEnabled) {
                    store.externalFallbackEnabled = it
                    settings(loadAi = false, force = true)
                }
                val vkName = store.externalAudio.vkAccount.value
                line("ВКонтакте", vkName ?: "Подключить", chevron = vkName == null, color = if (vkName != null) ui.palette.accentText else ui.palette.text) {
                    if (vkName == null) {
                        vkLogin.launch(Intent(this@MainActivity, LoginActivity::class.java).putExtra(LoginActivity.VK_LOGIN, true))
                    } else {
                        confirm("Отключить ВКонтакте?", "Выйти", "Поиск и воспроизведение треков из ВКонтакте будут отключены.") {
                            store.externalAudio.clearVkSession()
                            settings(loadAi = false, force = true)
                        }
                    }
                }
            })
            add(settingsGroupView("Оформление") {
                settingsPicker("Тема", appearance, appearanceOptions) {
                    prefs.edit().putString("appearance", it).apply()
                    reopenSettings = true
                    recreate()
                }
                line("Иконка приложения", AppIconManager.current(this@MainActivity).title, chevron = true) {
                    push(Screen.APP_ICON)
                }
            })
            add(settingsGroupView("Воспроизведение",
                "«Авто» использует точки перехода Яндекса и сведение в волнах-сетах. Для треков без разметки переход занимает 4 секунды. Режим «Умно» скрывает дизлайк на экране блокировки в избранном и своих плейлистах.") {
                val stored = prefs.getInt("crossfade", -1)
                settingsPicker("Плавный переход", stored.takeIf { value -> transitionOptions.any { it.first == value } } ?: -1,
                    transitionOptions) { prefs.edit().putInt("crossfade", it).apply(); settings(loadAi = false, force = true) }
                toggle("Выравнивать громкость", prefs.getBoolean("normalize", true)) {
                    prefs.edit().putBoolean("normalize", it).apply()
                }
                val bottomCount = PlayerBottomBarConfig.load(prefs).size
                line("Кнопки в плеере", plural(bottomCount, "кнопка", "кнопки", "кнопок"), chevron = true) {
                    push(Screen.PLAYER_ACTIONS)
                }
                val lockMode = prefs.getString(LockscreenReactionPolicy.PREF_KEY, LockscreenReactionPolicy.MODE_SMART)
                    ?.takeIf { key -> LockscreenReactionPolicy.options.any { it.first == key } }
                    ?: LockscreenReactionPolicy.MODE_SMART
                val lockIndex = LockscreenReactionPolicy.options.indexOfFirst { it.first == lockMode }
                line("Экран блокировки", LockscreenReactionPolicy.shortLabel(lockMode), chevron = true) {
                    choose("Кнопки на экране блокировки", LockscreenReactionPolicy.options.map { it.second }, lockIndex) { idx ->
                        prefs.edit().putString(LockscreenReactionPolicy.PREF_KEY, LockscreenReactionPolicy.options[idx].first).apply()
                        settings(loadAi = false, force = true)
                    }
                }
                toggle(
                    "Видеофон в плеере",
                    prefs.getBoolean("playerVideoBackground", true),
                    "Показывать видео-оформление трека в полноэкранном плеере, если оно есть",
                ) {
                    prefs.edit().putBoolean("playerVideoBackground", it).apply()
                    playerPanel?.updateVideoSetting()
                }
            })
            add(settingsGroupView {
                line("Устройства Яндекс Музыки", icon = Symbol.OUTPUT, chevron = true, click = ::openDevices)
            })
            add(settingsGroupView("Моя волна") {
                toggle("Колесо волны", prefs.getBoolean("waveWheel", true), "Подсказки волн по настроению, жанру и артистам под Моей волной") {
                    prefs.edit().putBoolean("waveWheel", it).apply()
                }
                toggle("Слова в волне", prefs.getBoolean("waveWords", true), "Короткие факты о треках от ИИ под Моей волной") {
                    prefs.edit().putBoolean("waveWords", it).apply()
                }
                toggle("Свои треки в «Моей волне»", prefs.getBoolean("uploadsInWave", false),
                    "Загруженные вами треки из «Мне нравится» иногда попадаются в волне") {
                    prefs.edit().putBoolean("uploadsInWave", it).apply()
                }
                toggle("Удалённые треки в «Моей волне»", prefs.getBoolean("restoredInWave", false),
                    "Треки, которые Яндекс удалил, а «Без цензуры» вернул, попадаются в волне по вашему вкусу") {
                    prefs.edit().putBoolean("restoredInWave", it).apply()
                }
            })
            add(settingsGroupView("Рекомендации", "В рекомендациях будет реже встречаться музыка, созданная с помощью ИИ") {
                toggle("Меньше ИИ", reduceAi == true, enabled = reduceAi != null && !store.offline) { enabled ->
                    action(onError = { toast(it); settings(loadAi = false, force = true) }) {
                        store.online { setReduceAi(enabled) }
                        reduceAi = enabled
                        if (route.screen == Screen.SETTINGS) settings(loadAi = false, force = true)
                    }
                }
            })
            add(settingsGroupView("Текст песен", "Когда у Яндекса нет текста со временем строк, Tune ищет его в открытых базах. Настроенное зеркало LRCLIB проверяется первым.") {
                lyricsPreferences()
            })
            add(settingsGroupView("Качество звука") {
                settingsPicker("При прослушивании", store.streamQuality, qualities) { store.streamQuality = it; settings(loadAi = false, force = true) }
                settingsPicker("При скачивании", store.downloadQuality, qualities) { store.downloadQuality = it; settings(loadAi = false, force = true) }
            })
            add(settingsGroupView("Загрузки",
                "В сотовой сети загрузки ждут Wi-Fi, если включён этот режим. Треки, добавленные в «Мне нравится» и выбранные свои плейлисты, скачиваются автоматически.") {
                toggle("Только по Wi-Fi", store.wifiOnly) { store.wifiOnly = it }
                toggle("Скачивать «Мне нравится»", store.autoDownload()) { store.setAutoDownload(enabled = it) }
                toggle("Скачивать свои плейлисты", store.autoDownloadAnyOwnPlaylists()) {
                    store.setAutoDownloadOwnPlaylists(it)
                    settings(loadAi = false, force = true)
                }
                line("Плейлисты для автоскачивания", store.autoDownloadOwnSummary(), chevron = true) {
                    pickAutoDownloadPlaylists()
                }
                toggle("Офлайн-режим", store.offline) {
                    store.offline = it
                    homeLoaded = false
                    settings(loadAi = !it, force = true)
                    if (!it) action { store.refreshAccount(); store.refreshVersions() }
                }
            })
            add(settingsGroupView("Память", "Скачанная музыка хранится в памяти приложения. Android может освободить место в кэше при нехватке памяти.") {
                line("Скачанная музыка", settingsStorage?.first?.let(::fileSize).orEmpty(), chevron = true) { push(Screen.STORAGE) }
                line("Кэш", settingsStorage?.second?.let(::fileSize).orEmpty())
                line("Очистить кэш", color = ui.palette.accentText) {
                    action {
                        store.files.clearStreamCache()
                        clearImageCache()
                        refreshSettingsStorage()
                    }
                }
                line("Удалить всю скачанную музыку", color = destructive, enabled = downloaded.isNotEmpty()) {
                    confirm("Удалить всю скачанную музыку?", "Удалить") {
                        action { downloaded.forEach { store.files.remove(it) }; refreshSettingsStorage() }
                    }
                }
            })
            add(settingsGroupView {
                line("Что нового", chevron = true) { push(Screen.CHANGES) }
                if (AppUpdates.configured) line("Проверить обновления") { checkForUpdates(manual = true) }
                line("Журнал ошибок", chevron = true) { push(Screen.ERROR_LOG) }
                line("Версия", BuildConfig.VERSION_NAME)
            })
            add(settingsGroupView {
                line("Выйти из аккаунта", color = destructive) {
                    confirm("Выйти из аккаунта?", "Выйти") {
                        store.logout()
                        CookieManager.getInstance().removeAllCookies(null)
                    }
                }
            })
        }.forEach { group -> body.addView(group, ui.full()) }
        pageHasRows = true
        if (savedScrollY > 0) scroll.post { scroll.scrollTo(0, savedScrollY) }
        checkForUpdates()
        if (settingsStorage == null && settingsStorageJob?.isActive != true) refreshSettingsStorage()
        if (loadAi && reduceAi == null && !store.offline) {
            val uid = account.uid
            action(onError = {}) {
                val loaded = store.online { reduceAi() }
                if (userId == uid && route.screen == Screen.SETTINGS) {
                    reduceAi = loaded
                    settings(loadAi = false)
                }
            }
        }
    }

    private fun checkForUpdates(manual: Boolean = false) {
        if (!AppUpdates.configured || updateCheck?.isActive == true) return
        if (store.offline) {
            if (manual) toast("Включён офлайн-режим")
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (!manual && lastUpdateCheck > 0 && now - lastUpdateCheck < 60 * 60 * 1000L) return
        lastUpdateCheck = now
        updateCheck = action(onError = { if (manual) toast(it) }) {
            val update = AppUpdates.check()
            if (update != null && update != availableUpdate && route.screen !in setOf(Screen.SETTINGS, Screen.LIBRARY)) {
                toast("Доступна версия ${update.version}")
            }
            availableUpdate = update
            if (manual && update == null) toast("Установлена последняя версия Tune")
            when (route.screen) {
                Screen.SETTINGS -> settings(loadAi = false)
                Screen.LIBRARY -> library()
                else -> Unit
            }
        }
    }

    private fun appIconSettings() {
        val body = settingsBody ?: return
        val savedScrollY = settingsScroll?.scrollY ?: 0
        body.removeAllViews()
        val selected = AppIconManager.current(this)

        body.addView(settingsGroupView("Встроенные иконки",
            "Чтобы лаунчер не сбрасывал значок, новая иконка применится сразу после выхода из Tune.") {
            BuiltinAppIcon.entries.forEach { icon ->
                add(lineView().apply {
                    background = ui.touch()
                    val preview = ImageView(this@MainActivity).apply {
                        setImageResource(icon.previewRes)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = ui.shape(ui.palette.lifted, 12)
                        clipToOutline = true
                    }
                    addView(preview, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)).apply { marginEnd = ui.dp(14) })
                    addView(ui.column().apply {
                        addView(ui.line(icon.title, 16, ui.palette.text, bold = true))
                        addView(ui.space(2))
                        addView(ui.line(icon.subtitle, 13, ui.palette.muted))
                    }, ui.weight())
                    if (icon == selected) {
                        addView(IconView(this@MainActivity, Symbol.CHECK, ui.palette.accentText).apply {
                            iconSize = 18
                        }, LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)))
                    }
                    setOnClickListener {
                        if (icon != selected) {
                            AppIconManager.select(this@MainActivity, icon)
                            toast("Иконка «${icon.title}» применится при выходе из Tune")
                            appIconSettings()
                        }
                    }
                    isFocusable = true
                })
            }
        }, ui.full())

        val customIcons = AppIconManager.listCustom(this)
        body.addView(settingsGroupView("Мои иконки",
            "Создавайте свои иконки из картинок — они сохраняются здесь в списке, их можно добавить ярлыком на экран или экспортировать в галерею.") {
            line("Создать из картинки", icon = Symbol.PHOTO, color = ui.palette.accentText, chevron = true) {
                launchCustomIconPicker()
            }
            customIcons.forEach { item ->
                add(lineView().apply {
                    background = ui.touch()
                    val thumb = ImageView(this@MainActivity).apply {
                        setImageBitmap(BitmapFactory.decodeFile(item.previewPath))
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = ui.shape(ui.palette.lifted, 12)
                        clipToOutline = true
                    }
                    addView(thumb, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)).apply { marginEnd = ui.dp(12) })
                    addView(ui.column().apply {
                        addView(ui.line(item.label, 15, ui.palette.text, bold = true))
                        addView(ui.space(2))
                        addView(ui.line("Нажмите, чтобы добавить на экран", 12, ui.palette.muted))
                    }, ui.weight())
                    lateinit var more: IconView
                    more = ui.icon(Symbol.MORE, "Действия", ui.palette.muted) {
                        actionMenu(more, listOf(
                            MenuAction("На рабочий стол", Symbol.ADD) {
                                if (AppIconManager.pinSaved(this@MainActivity, item)) {
                                    toast("Запрос отправлен лаунчеру")
                                } else {
                                    toast("Лаунчер не поддерживает закрепление ярлыков")
                                }
                            },
                            MenuAction("Сохранить PNG", Symbol.DOWNLOAD) {
                                action {
                                    val saved = withContext(Dispatchers.IO) {
                                        val bmp = BitmapFactory.decodeFile(item.previewPath) ?: return@withContext false
                                        try {
                                            AppIconManager.savePngToGallery(this@MainActivity, bmp, item.label)
                                        } finally {
                                            bmp.recycle()
                                        }
                                    }
                                    toast(if (saved) "Сохранено в Pictures/Tune" else "Не удалось сохранить")
                                }
                            },
                            MenuAction("Удалить", Symbol.TRASH, destructive = true) {
                                AppIconManager.deleteCustom(this@MainActivity, item.id)
                                appIconSettings()
                            },
                        ))
                    }.apply { iconSize = 18 }
                    addView(more, LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)))
                    setOnClickListener {
                        if (AppIconManager.pinSaved(this@MainActivity, item)) {
                            toast("Запрос отправлен лаунчеру")
                        } else {
                            toast("Лаунчер не поддерживает закрепление ярлыков")
                        }
                    }
                    isFocusable = true
                })
            }
        }, ui.full())
        if (savedScrollY > 0) settingsScroll?.post { settingsScroll?.scrollTo(0, savedScrollY) }
    }

    private fun iconStudioSettings() {
        val body = settingsBody ?: return
        body.removeAllViews()
        val initialBitmap = pendingIconBitmap
        if (initialBitmap == null) {
            body.addView(ui.pagePlaceholder(Symbol.PHOTO, "Картинка не выбрана",
                "Выберите фото или логотип, чтобы сделать иконку Tune") {
                launchCustomIconPicker()
            }, ui.full())
            return
        }

        var options = CustomIconOptions()
        var currentPreview: Bitmap? = null
        var renderJob: Job? = null

        val largePreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = ui.shape(ui.palette.lifted, 18)
            clipToOutline = true
        }
        val tilePreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = ui.shape(ui.palette.lifted, 13)
            clipToOutline = true
        }
        val tileLabel = ui.line("Tune", 11, ui.palette.muted, bold = true).apply {
            gravity = Gravity.CENTER
            maxWidth = ui.dp(72)
        }

        val cropView = IconCropView(this) {
            studioRefresh?.invoke()
        }
        studioCropView = cropView

        fun scheduleRender(debounceMs: Long = 0L) {
            renderJob?.cancel()
            renderJob = lifecycleScope.launch {
                if (debounceMs > 0L) delay(debounceMs)
                val cropped = cropView.extractCroppedBitmap(512) ?: return@launch
                val rendered = withContext(Dispatchers.Default) {
                    try {
                        CustomIconProcessor.renderSquare(cropped, options, 512)
                    } finally {
                        cropped.recycle()
                    }
                }
                val previous = currentPreview
                currentPreview = rendered
                largePreview.setImageBitmap(rendered)
                tilePreview.setImageBitmap(rendered)
                if (previous != null && previous !== rendered) previous.recycle()
            }
        }
        studioRefresh = { scheduleRender(0L) }

        fun compactChip(label: String, click: () -> Unit) = ui.chip(label, click = click).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            textSize = 13f
            minHeight = ui.dp(38)
            setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
        }

        val zoomSeek = SeekBar(this).apply {
            max = 400
            progress = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser) cropView.setZoom(1f + value / 100f, notifyPreview = false)
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = scheduleRender(0L)
            })
        }
        cropView.onZoomChanged = { zoomValue ->
            val target = ((zoomValue - 1f) * 100f).toInt().coerceIn(0, 400)
            if (zoomSeek.progress != target) zoomSeek.progress = target
        }

        body.addView(settingsGroupView("Область обрезки", "Сдвигайте и масштабируйте картинку — жёлтый круг показывает безопасную зону.") {
            add(ui.column().apply {
                setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(8))
                addView(FrameLayout(this@MainActivity).apply {
                    background = ui.shape(0xff111115.toInt(), 16)
                    clipToOutline = true
                    addView(cropView, FrameLayout.LayoutParams(-1, ui.dp(260)))
                }, ui.full())
                addView(ui.space(10))
                addView(ui.row().apply {
                    addView(compactChip("Повернуть") { cropView.rotate90() }, LinearLayout.LayoutParams(0, -2, 1.15f).apply { marginEnd = ui.dp(6) })
                    addView(compactChip("Сброс") { cropView.resetCrop() }, LinearLayout.LayoutParams(0, -2, 0.9f).apply { marginEnd = ui.dp(6) })
                    addView(compactChip("Фото") { launchCustomIconPicker() }, LinearLayout.LayoutParams(0, -2, 0.9f))
                }, ui.full())
                addView(ui.space(8))
                addView(ui.row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(ui.text("Масштаб", 14, ui.palette.muted), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(10) })
                    addView(zoomSeek, ui.weight())
                }, ui.full())
            })
        }, ui.full())

        body.addView(settingsGroupView("Предпросмотр") {
            add(ui.row().apply {
                setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
                gravity = Gravity.CENTER
                addView(largePreview, LinearLayout.LayoutParams(ui.dp(78), ui.dp(78)).apply { marginEnd = ui.dp(18) })
                addView(ui.column().apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = ui.shape(if (ui.palette.light) 0x10000000 else 0x40000000, 14)
                    setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                    addView(tilePreview, LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)))
                    addView(ui.space(5))
                    addView(tileLabel)
                })
            })
        }, ui.full())

        fun segmentedStrip(
            items: List<Pair<String, Boolean>>,
            onClickIndex: (Int) -> Unit,
        ): View {
            val trackBg = if (ui.palette.light) 0x12000000 else 0x18ffffff
            val container = FrameLayout(this).apply {
                setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
            }
            val track = ui.row().apply {
                background = ui.shape(trackBg, 14)
                setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3))
            }
            val buttons = ArrayList<TextView>(items.size)
            fun applyState(view: TextView, selected: Boolean) {
                view.background = if (selected) ui.shape(ui.palette.accent, 11) else null
                view.setTextColor(if (selected) Color.BLACK else ui.palette.text)
                view.isSelected = selected
            }
            items.forEachIndexed { idx, (title, active) ->
                val seg = ui.text(title, 13, if (active) Color.BLACK else ui.palette.text, bold = true).apply {
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(8))
                    applyState(this, active)
                    setOnClickListener {
                        buttons.forEachIndexed { i, b -> applyState(b, i == idx) }
                        onClickIndex(idx)
                    }
                    isFocusable = true
                }
                buttons.add(seg)
                track.addView(seg, LinearLayout.LayoutParams(0, ui.dp(34), 1f))
            }
            container.addView(track, FrameLayout.LayoutParams(-1, -2))
            return container
        }

        val labelField = EditText(this).apply {
            setText("Tune")
            hint = "Название ярлыка"
            setTextColor(ui.palette.text)
            setHintTextColor(ui.palette.muted)
            textSize = 15f
            background = null
            setSingleLine()
            setPadding(ui.dp(8), ui.dp(4), 0, ui.dp(4))
            doAfterTextChanged { editable ->
                tileLabel.text = editable?.toString()?.trim()?.ifBlank { "Tune" } ?: "Tune"
            }
        }

        body.addView(settingsGroupView("Обработка и фон") {
            add(segmentedStrip(CustomIconStyle.entries.map { it.title to (it == options.style) }) { idx ->
                options = options.copy(style = CustomIconStyle.entries[idx])
                scheduleRender(0L)
            })
            add(segmentedStrip(CustomIconBackdrop.entries.map { it.title to (it == options.backdrop) }) { idx ->
                options = options.copy(backdrop = CustomIconBackdrop.entries[idx])
                scheduleRender(0L)
            })
            toggle("Улучшить чёткость и цвета", options.enhance) { enabled ->
                options = options.copy(enhance = enabled)
                scheduleRender(0L)
            }
            add(lineView().apply {
                addView(ui.text("Объект", 15, ui.palette.text), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(12) })
                addView(SeekBar(this@MainActivity).apply {
                    max = 38
                    progress = ((options.contentScale - 0.62f) * 100f).toInt().coerceIn(0, 38)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                            if (fromUser) {
                                options = options.copy(contentScale = 0.62f + value / 100f)
                                scheduleRender(55L)
                            }
                        }
                        override fun onStartTrackingTouch(bar: SeekBar) = Unit
                        override fun onStopTrackingTouch(bar: SeekBar) = scheduleRender(0L)
                    })
                }, ui.weight())
            })
            add(lineView().apply {
                addView(ui.text("Название", 15, ui.palette.text), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(8) })
                addView(labelField, ui.weight())
            })
        }, ui.full())

        suspend fun saveCurrentToApp(label: String): SavedCustomIcon? {
            val cropped = cropView.extractCroppedBitmap(512) ?: return null
            val (preview, adaptive) = withContext(Dispatchers.Default) {
                try {
                    val p = CustomIconProcessor.renderSquare(cropped, options, 512)
                    val a = CustomIconProcessor.renderAdaptive(cropped, options, 432)
                    p to a
                } finally {
                    cropped.recycle()
                }
            }
            return withContext(Dispatchers.IO) {
                try {
                    AppIconManager.saveCustom(this@MainActivity, label, preview, adaptive)
                } finally {
                    preview.recycle()
                    adaptive.recycle()
                }
            }
        }

        body.addView(ui.column().apply {
            setPadding(ui.dp(16), ui.dp(18), ui.dp(16), ui.dp(12))
            val saveListBtn = ui.button("Сохранить в список", primary = true) {
                val label = labelField.text.toString().trim().ifBlank { "Tune" }
                action {
                    if (saveCurrentToApp(label) != null) {
                        toast("Иконка сохранена в список")
                        if (route.screen == Screen.ICON_STUDIO && stack.isNotEmpty()) {
                            stack.removeLast()
                            render()
                        }
                    } else {
                        toast("Не удалось сохранить иконку")
                    }
                }
            }.apply {
                isSingleLine = true
                background = ui.touch(ui.palette.accent, 22)
                setTextColor(Color.BLACK)
            }
            addView(saveListBtn, ui.full(46))
            addView(ui.space(10))
            addView(ui.row().apply {
                val pinBtn = ui.button("На рабочий стол") {
                    val label = labelField.text.toString().trim().ifBlank { "Tune" }
                    action {
                        val saved = saveCurrentToApp(label) ?: return@action
                        val pinned = AppIconManager.pinSaved(this@MainActivity, saved)
                        toast(if (pinned) "Сохранено и отправлено лаунчеру" else "Сохранено в список, но лаунчер не поддержал ярлык")
                    }
                }.apply {
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    textSize = 13f
                }
                val galleryBtn = ui.button("В галерею") {
                    val label = labelField.text.toString().trim().ifBlank { "Tune" }
                    action {
                        saveCurrentToApp(label)
                        val cropped = cropView.extractCroppedBitmap(1024) ?: return@action
                        val ok = withContext(Dispatchers.IO) {
                            val rendered = try {
                                CustomIconProcessor.renderSquare(cropped, options, 1024)
                            } finally {
                                cropped.recycle()
                            }
                            try {
                                AppIconManager.savePngToGallery(this@MainActivity, rendered, label)
                            } finally {
                                rendered.recycle()
                            }
                        }
                        toast(if (ok) "Сохранено в список и Pictures/Tune" else "Не удалось сохранить PNG")
                    }
                }.apply {
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    textSize = 13f
                }
                addView(pinBtn, LinearLayout.LayoutParams(0, ui.dp(44), 1.25f).apply { marginEnd = ui.dp(8) })
                addView(galleryBtn, LinearLayout.LayoutParams(0, ui.dp(44), 1f))
            }, ui.full())
        }, ui.full())

        cropView.setBitmap(initialBitmap)
        scheduleRender(0L)
    }

    private fun playerActionsSettings() {
        val body = settingsBody ?: return
        val savedScrollY = settingsScroll?.scrollY ?: 0
        val prefs = store.preferences
        val destructive = if (ui.palette.light) 0xffba2828.toInt() else 0xffff6861.toInt()
        body.removeAllViews()

        val active = PlayerBottomBarConfig.load(prefs)
        val remaining = buildList {
            if (PlayerBottomAction.PLAYLIST !in active) add(PlayerBottomAction.PLAYLIST)
            PlayerBottomAction.entries.filter { it !in active && it != PlayerBottomAction.PLAYLIST }.forEach(::add)
        }

        fun commit(next: List<PlayerBottomAction>) {
            PlayerBottomBarConfig.save(prefs, next)
            playerPanel?.refreshBottomBar()
            playerActionsSettings()
        }

        val previewCard = ui.column().apply {
            setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(4))
            val surface = FrameLayout(this@MainActivity).apply {
                background = ui.shape(0xff141416.toInt(), 16)
                setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                val row = ui.row()
                if (active.size <= 6) {
                    active.forEach { action ->
                        row.addView(IconView(this@MainActivity, action.symbol, 0xe6ffffff.toInt()).apply {
                            iconSize = 20
                            contentDescription = action.label
                        }, LinearLayout.LayoutParams(0, ui.dp(40), 1f))
                    }
                    addView(row, FrameLayout.LayoutParams(-1, ui.dp(40)))
                } else {
                    val scroll = HorizontalScrollView(this@MainActivity).apply {
                        isHorizontalScrollBarEnabled = false
                        isHorizontalFadingEdgeEnabled = true
                        setFadingEdgeLength(ui.dp(24))
                    }
                    active.forEachIndexed { idx, action ->
                        row.addView(IconView(this@MainActivity, action.symbol, 0xe6ffffff.toInt()).apply {
                            iconSize = 20
                            contentDescription = action.label
                        }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(40)).apply {
                            if (idx < active.lastIndex) marginEnd = ui.dp(4)
                        })
                    }
                    scroll.addView(row, FrameLayout.LayoutParams(-2, ui.dp(40)))
                    addView(scroll, FrameLayout.LayoutParams(-1, ui.dp(40)))
                }
            }
            addView(surface, ui.full())
        }
        body.addView(previewCard, ui.full())

        body.addView(settingsGroupView("На панели",
            "Настройте кнопки нижней панели полноэкранного плеера и их порядок. При более 6 кнопок панель прокручивается.") {
            active.forEachIndexed { idx, action ->
                add(lineView().apply {
                    addView(IconView(this@MainActivity, action.symbol, ui.palette.text).apply { iconSize = 21 },
                        LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)).apply { marginEnd = ui.dp(12) })
                    addView(ui.text(action.label, 16, ui.palette.text), ui.weight())
                    val up = ui.icon(Symbol.ARROW_UP, "Выше", if (idx > 0) ui.palette.muted else 0x33888888) {
                        if (idx > 0) {
                            val next = active.toMutableList()
                            next.add(idx - 1, next.removeAt(idx))
                            commit(next)
                        }
                    }.apply { iconSize = 15; isEnabled = idx > 0 }
                    val down = ui.icon(Symbol.ARROW_DOWN, "Ниже", if (idx < active.lastIndex) ui.palette.muted else 0x33888888) {
                        if (idx < active.lastIndex) {
                            val next = active.toMutableList()
                            next.add(idx + 1, next.removeAt(idx))
                            commit(next)
                        }
                    }.apply { iconSize = 15; isEnabled = idx < active.lastIndex }
                    val remove = ui.icon(Symbol.MINUS_CIRCLE, "Убрать", if (active.size > 1) destructive else 0x33888888) {
                        if (active.size > 1) commit(active - action)
                    }.apply { iconSize = 17; isEnabled = active.size > 1 }
                    addView(up, LinearLayout.LayoutParams(ui.dp(34), ui.dp(36)))
                    addView(down, LinearLayout.LayoutParams(ui.dp(34), ui.dp(36)))
                    addView(remove, LinearLayout.LayoutParams(ui.dp(34), ui.dp(36)))
                })
            }
        }, ui.full())

        if (remaining.isNotEmpty()) {
            body.addView(settingsGroupView("Можно добавить") {
                remaining.forEach { action ->
                    add(lineView().apply {
                        background = ui.touch()
                        addView(IconView(this@MainActivity, action.symbol, ui.palette.muted).apply { iconSize = 21 },
                            LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)).apply { marginEnd = ui.dp(12) })
                        addView(ui.text(action.label, 16, ui.palette.text), ui.weight())
                        addView(IconView(this@MainActivity, Symbol.ADD, ui.palette.accentText).apply { iconSize = 18 },
                            LinearLayout.LayoutParams(ui.dp(30), ui.dp(30)))
                        setOnClickListener { commit(active + action) }
                        isFocusable = true
                    })
                }
            }, ui.full())
        }

        if (active != PlayerBottomBarConfig.defaults) {
            body.addView(settingsGroupView {
                line("Сбросить по умолчанию", color = ui.palette.accentText) {
                    commit(PlayerBottomBarConfig.defaults)
                }
            }, ui.full())
        }
        if (savedScrollY > 0) settingsScroll?.post { settingsScroll?.scrollTo(0, savedScrollY) }
    }

    private fun showUpdate(update: AppUpdate) {
        val instructions = "После загрузки откройте APK, чтобы обновить Tune."
        tuneConfirm("Доступна версия ${update.version}", "Скачать APK",
            listOf(update.notes, instructions).filter(String::isNotBlank).joinToString("\n\n"), negative = "Позже") {
            browser(update.downloadUrl)
        }
    }

    private fun changes() {
        rows(listOf(
            heading("Tune ${BuildConfig.VERSION_NAME}"),
            note("На страницах альбомов появились подпись лейбла и общая длительность, биография исполнителя сворачивается в 3 строки с кнопкой «Читать дальше», имя артиста в шапке альбома кликабельно, а в «Лучшем результате» поиска видны живые столбцы воспроизведения."),
            heading("В прошлых версиях"),
            note("В «Очереди» плеера добавлен режим «Изменить» для перестановки и удаления треков, а окно добавления в плейлист теперь показывает обложки и число треков."),
            note("Добавлены сортировка «Сначала старые», галочки текущего выбора в списках, автооткрытие ссылок из поиска и подписи числа треков у плейлистов в коллекции."),
            note("Обновлены экраны «Статистика», «Занятое место», «Устройства» и «Подмена» — карточки, сводные плитки, нумерация любимых треков и очистка статистики в панели сверху."),
            note("Убраны подвисания на главной при прокрутке и переключении вкладок, сглажен градиент без полос в плеере и шапках страниц."),
            note("В плеере появились кольца буферизации и прогресса загрузки, активная подсветка таймера сна, компактные уведомления вместо системных тостов, исправлен скачок клавиатуры в поле зеркала LRCLIB и выровнены мелочи в коллекции, поиске и мини-плеере."),
            note("Полноэкранный плеер и клипы растянуты на весь экран без чёрных полос. Обновлены значки разделов, плавный скролл текста песни, перелистывание обложек свайпом и кроссфейд между треками."),
            note("Исправлены цвета волн на главной, разделены подкасты и выпуски в поиске, сохраняются фильтры в списках и продолжается очередь загрузок после потери сети."),
            note("Tune работает в портретной ориентации. Верхняя панель плеера остаётся видимой при прокрутке, и свайп вниз с неё сворачивает плеер."),
            note("Лайки восстановленных треков сохраняются на устройстве и синхронизируются с Яндекс Музыкой, когда сервер их принимает."),
            note("Поле поиска перемещено в верхнюю часть экрана. Скачанные обложки и тексты доступны в офлайн-режиме."),
            note("Исправлены загрузка обложек, выравнивание в плеере и на главной и свечение «Моей волны»."),
            note("Настройки, коллекция и главная приведены к порядку Tune для iOS."),
            note("Добавлены ссылки Tune и проверка обновлений в настройках для сборок с подключённым источником релизов."),
            heading("Главная и поиск"),
            note("«Слова в волне» с рассказами и оценками, колесо волны, тренды, подкасты и поиск по тексту песни."),
            heading("Плеер и устройства"),
            note("Плавный переход, выравнивание громкости, эквалайзер и реверб. Перенос воспроизведения через Ynison, управление со Станции и библиотека Android Auto."),
            heading("Коллекция"),
            note("Несколько аккаунтов, импорт и экспорт плейлистов, загрузка своих аудиофайлов, подмены метаданных и статистика."),
            heading("Android"),
            note("Светлая тема, виджет, быстрые действия на значке и фоновая очередь загрузок."),
        ))
    }

    internal fun openDevices() {
        if (controller == null && controllerFuture == null) connectPlayer()
        store.ynison.ensureConnected()
        push(Screen.DEVICES)
    }

    private fun settingsGroupView(title: String = "", footer: String = "", content: SettingsGroup.() -> Unit): View =
        SettingsGroup(ui, title, footer).apply(content).view

    private fun <T> SettingsGroup.settingsPicker(title: String, selected: T, options: List<Pair<T, String>>, onSelect: (T) -> Unit) {
        val index = options.indexOfFirst { it.first == selected }
        line(title, options.getOrNull(index)?.second.orEmpty(), chevron = true) {
            choose(title, options.map { it.second }, index) { onSelect(options[it].first) }
        }
    }

    private fun saveLyricsMirror(field: EditText, quiet: Boolean = false) {
        val prefs = store.preferences
        val address = field.text.toString().trim()
        val normalized = if (address.isBlank()) "" else lyricsMirror(address)
        if (normalized != null) {
            if (prefs.getString("lyricsMirror", "").orEmpty() != normalized) {
                prefs.edit().putString("lyricsMirror", normalized).apply()
            }
            if (!quiet && field.text.toString() != normalized) {
                field.setText(normalized)
                field.setSelection(normalized.length)
            }
        } else if (!quiet) {
            val saved = prefs.getString("lyricsMirror", "").orEmpty()
            field.setText(saved)
            field.setSelection(saved.length)
            toast("Введите адрес HTTPS")
        }
    }

    private fun SettingsGroup.lyricsPreferences() {
        val prefs = store.preferences
        val enabled = prefs.getBoolean("lyricsExternal", true)
        toggle("Синхронный текст из LRCLIB и NetEase", enabled) {
            prefs.edit().putBoolean("lyricsExternal", it).apply()
            settings(loadAi = false, force = true)
        }
        if (!enabled) return
        val lrclib = prefs.getBoolean("lyricsLRCLIB", true)
        toggle("LRCLIB", lrclib) {
            prefs.edit().putBoolean("lyricsLRCLIB", it).apply()
            settings(loadAi = false, force = true)
        }
        toggle("NetEase Cloud Music", prefs.getBoolean("lyricsNetEase", true)) {
            prefs.edit().putBoolean("lyricsNetEase", it).apply()
        }
        toggle("Сначала NetEase", prefs.getBoolean("lyricsNetEaseFirst", false)) {
            prefs.edit().putBoolean("lyricsNetEaseFirst", it).apply()
        }
        toggle("Искать и там, где у Яндекса есть свой текст", prefs.getBoolean("lyricsAlways", false)) {
            prefs.edit().putBoolean("lyricsAlways", it).apply()
        }
        if (lrclib) {
            val mirror = prefs.getString("lyricsMirror", "").orEmpty()
            val field = EditText(this@MainActivity).apply {
                setSingleLine()
                textSize = 16f
                setTextColor(ui.palette.text)
                setHintTextColor(ui.palette.muted)
                highlightColor = 0x66facc15
                if (Build.VERSION.SDK_INT >= 29) {
                    textCursorDrawable = ui.shape(ui.palette.accentText, 1).apply { setSize(ui.dp(2), ui.dp(18)) }
                }
                hint = "Зеркало, например lrclib.example.com"
                contentDescription = "Зеркало LRCLIB"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_ACTION_DONE
                minimumHeight = ui.dp(28)
                setPadding(0, ui.dp(2), 0, ui.dp(2))
                setText(mirror)
                setSelection(mirror.length)
                background = null
                doAfterTextChanged { editable ->
                    val address = editable?.toString().orEmpty().trim()
                    val normalized = if (address.isBlank()) "" else lyricsMirror(address)
                    if (normalized != null && prefs.getString("lyricsMirror", "").orEmpty() != normalized) {
                        prefs.edit().putString("lyricsMirror", normalized).apply()
                    }
                }
                setOnEditorActionListener { _, action, event ->
                    if (action != EditorInfo.IME_ACTION_DONE && !(event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                        return@setOnEditorActionListener false
                    }
                    clearFocus()
                    hideKeyboard()
                    true
                }
                setOnFocusChangeListener { _, focused ->
                    if (!focused) {
                        saveLyricsMirror(this)
                        if (pendingSettingsRefresh && route.screen == Screen.SETTINGS) {
                            post {
                                if (route.screen == Screen.SETTINGS && lyricsMirrorField?.hasFocus() != true) {
                                    settings(loadAi = false)
                                }
                            }
                        }
                    }
                }
            }
            lyricsMirrorField = field
            add(lineView().apply {
                addView(field, ui.full())
                setOnClickListener {
                    if (field.requestFocus()) {
                        getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            })
        }
    }

    private fun fileSize(bytes: Long) = android.text.format.Formatter.formatFileSize(this, bytes)

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private suspend fun clearImageCache() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        imageLoader.diskCache?.clear()
        imageLoader.memoryCache?.clear()
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun refreshSettingsStorage() {
        settingsStorageJob?.cancel()
        val uid = userId
        settingsStorageJob = action(onError = {}) {
            val total = store.files.diskUsage().sumOf { it.second }
            val cache = store.files.streamCacheSize() + (imageLoader.diskCache?.size ?: 0L)
            if (uid == userId) {
                settingsStorage = total to cache
                if (route.screen == Screen.SETTINGS) settings(loadAi = false)
            }
        }
    }

    private fun errorLogRows() {
        rows(if (errorLog.isEmpty()) listOf(note("Ошибок пока нет")) else listOf(
            shortcut(Symbol.SHARE, "Скопировать журнал") {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Tune", errorLog.joinToString("\n")))
            },
        ) + errorLog.map(::note))
    }

    private fun openReplacement(target: ReplacementTarget) {
        hideKeyboard()
        closePlayer()
        stack.addLast(Route(Screen.REPLACEMENT, replacement = target))
        render()
    }

    private fun saveReplacement(target: ReplacementTarget, value: MetadataOverride?) {
        val uid = store.requireUser().uid
        store.overrides.write(uid, target.kind, target.id, value)
        home = null
        homeLoaded = false
        if (route.replacement == target) replacement(target)
        toast("Подмена сохранена")
    }

    private fun replacement(target: ReplacementTarget) {
        val uid = store.requireUser().uid
        val value = store.overrides.read(uid, target.kind, target.id)
        val hasAudio = target.track?.let(store.files::hasReplacement) == true
        val modified = value != MetadataOverride() || hasAudio
        val destructive = if (ui.palette.light) 0xffba2828.toInt() else 0xffff6861.toInt()
        rows(buildList {
            add(Row.Layout {
                settingsGroupView(
                    "Название и исполнители",
                    "Пустые поля сохраняют данные каталога. Подмены действуют в Tune на этом устройстве."
                ) {
                    line("Название", value.title.ifBlank { target.title }, chevron = true) {
                        input("Название", value.title, target.title) { saveReplacement(target, value.copy(title = it)) }
                    }
                    if (target.kind == "track") {
                        line("Исполнитель", value.artist.ifBlank { target.track?.artistText.orEmpty() }, chevron = true) {
                            input("Исполнитель", value.artist, target.track?.artistText.orEmpty()) { saveReplacement(target, value.copy(artist = it)) }
                        }
                    }
                }
            })
            add(Row.Layout {
                settingsGroupView("Обложка") {
                    line("Ссылка на обложку", value.cover.takeIf { it.startsWith("https://") }.orEmpty(), Symbol.LINK, chevron = true) {
                        input("Ссылка на обложку", value.cover.takeIf { it.startsWith("https://") }.orEmpty(), "https://") { link ->
                            val uri = Uri.parse(link)
                            if (uri.scheme == "https" && !uri.host.isNullOrBlank()) saveReplacement(target, value.copy(cover = link))
                            else toast("Нужна ссылка HTTPS")
                        }
                    }
                    line("Выбрать изображение", icon = Symbol.PHOTO, chevron = true) {
                        coverPickerTarget = target
                        localCoverDocument.launch("image/*")
                    }
                }
            })
            target.track?.let { track ->
                add(Row.Layout {
                    settingsGroupView("Аудио") {
                        line(if (hasAudio) "Заменить аудиофайл" else "Выбрать аудиофайл", if (hasAudio) "Файл выбран" else "",
                            Symbol.WAVE, chevron = true) {
                            documentTrack = track
                            importAudio.launch(arrayOf("audio/*"))
                        }
                    }
                })
            }
            if (target.kind != "track") {
                add(Row.Layout {
                    settingsGroupView(
                        if (target.kind == "album") "Порядок треков" else "Добавить на страницу исполнителя",
                        if (target.kind == "album") "Ссылки или номера треков в нужном порядке."
                        else "Добавленные треки и альбомы поднимутся в начало списков."
                    ) {
                        line(if (target.kind == "album") "Порядок треков" else "Добавить треки",
                            value.tracks.size.takeIf { it > 0 }?.toString().orEmpty(), Symbol.QUEUE, chevron = true) {
                            input("Треки", value.tracks.joinToString(", "), "Ссылки или номера треков") {
                                val ids = MetadataOverrides.ids(it, "track")
                                if (ids.isEmpty()) toast("Треки не распознаны") else saveReplacement(target, value.copy(tracks = ids))
                            }
                        }
                        if (target.kind == "artist") {
                            line("Добавить альбомы", value.albums.size.takeIf { it > 0 }?.toString().orEmpty(),
                                Symbol.LIBRARY, chevron = true) {
                                input("Альбомы", value.albums.joinToString(", "), "Ссылки или номера альбомов") {
                                    val ids = MetadataOverrides.ids(it, "album")
                                    if (ids.isEmpty()) toast("Альбомы не распознаны") else saveReplacement(target, value.copy(albums = ids))
                                }
                            }
                        }
                    }
                })
            }
            if (target.kind != "artist" || modified) {
                add(Row.Layout {
                    settingsGroupView {
                        if (target.kind != "artist") toggle("Применять данные FckCensor", value.usePlugin) {
                            saveReplacement(target, value.copy(usePlugin = it))
                        }
                        if (modified) line("Сбросить подмену", color = destructive) {
                            confirm("Сбросить подмену?", "Сбросить") {
                                action {
                                    target.track?.takeIf(store.files::hasReplacement)?.let { store.files.removeReplacement(it) }
                                    saveReplacement(target, null)
                                }
                            }
                        }
                    }
                })
            }
            add(Row.Layout { ui.space(20) })
        }, keepScroll = true)
    }

    private suspend fun imageJpeg(uri: Uri): ByteArray = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw MusicError("Не удалось прочитать изображение")
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > 1440) sample *= 2
        val decoded = contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw MusicError("Не удалось прочитать изображение")
        try {
            java.io.ByteArrayOutputStream().use { output ->
                if (!decoded.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, output)) throw MusicError("Не удалось подготовить обложку")
                output.toByteArray()
            }
        } finally {
            decoded.recycle()
        }
    }

    private fun storage(): Unit = loadRows {
        val usage = store.files.diskUsage()
        if (usage.isEmpty()) {
            return@loadRows listOf(Row.Layout {
                ui.pagePlaceholder(Symbol.DOWNLOAD_CIRCLE, "Пока ничего не скачано",
                    "Здесь будет видно, чья музыка занимает больше всего места.")
            })
        }
        val totals = usage.groupBy { (track, _) ->
            track.artists.firstOrNull()?.title?.takeIf(String::isNotBlank) ?: track.artistText.ifBlank { "Без исполнителя" }
        }.entries.map { (artist, entries) ->
            Triple(artist, entries, entries.sumOf { it.second })
        }.sortedWith(compareByDescending<Triple<String, List<Pair<Track, Long>>, Long>> { it.third }.thenBy { it.first })
        val totalBytes = usage.sumOf { it.second }
        buildList {
            add(Row.Layout {
                ui.column().apply {
                    setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(14))
                    addView(ui.text(fileSize(totalBytes), 30, bold = true).apply { fontFeatureSettings = "tnum" })
                    addView(ui.space(4))
                    addView(ui.line("${trackCount(usage.size)} · ${plural(totals.size, "исполнитель", "исполнителя", "исполнителей")}",
                        14, ui.palette.muted))
                }
            })
            totals.forEach { (artist, entries, bytes) ->
                val sizeLabel = fileSize(bytes)
                val removeArtist = {
                    confirm("Удалить скачанное?", "Удалить", "$artist: ${trackCount(entries.size)}, $sizeLabel") {
                        action { entries.forEach { store.files.remove(it.first) }; storage() }
                    }
                }
                add(Row.Layout {
                    ui.row().apply {
                        minimumHeight = ui.dp(60)
                        setPadding(ui.dp(16), ui.dp(6), ui.dp(10), ui.dp(6))
                        background = ui.touch()
                        isFocusable = true
                        addView(ui.art(entries.firstOrNull()?.first?.cover, 120, corner = 8),
                            LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)))
                        addView(ui.column().apply {
                            setPadding(ui.dp(12), 0, ui.dp(8), 0)
                            addView(ui.line(artist, 16, bold = true))
                            addView(ui.space(3))
                            addView(ui.line(trackCount(entries.size), 14, ui.palette.muted))
                        }, ui.weight())
                        addView(ui.line(sizeLabel, 15, ui.palette.muted).apply {
                            fontFeatureSettings = "tnum"
                            setPadding(ui.dp(4), 0, ui.dp(4), 0)
                        })
                        addView(ui.icon(Symbol.TRASH, "Удалить скачанное: $artist", ui.palette.muted, click = removeArtist).apply {
                            iconSize = 17
                        }, LinearLayout.LayoutParams(ui.dp(36), ui.dp(40)))
                        setOnClickListener { removeArtist() }
                    }
                })
            }
        }
    }

    private fun devices() {
        val sync = store.ynison
        val state = sync.state.value
        val connected = sync.connection.value == Ynison.CONNECTED
        val here = sync.deviceId
        val remotes = state.devices.filterNot { it.id == here }
        val otherDevices = remotes.filterNot { it.kind.contains("SPEAKER") || it.kind.contains("STATION") }
        val speakers = remotes.filter { it.kind.contains("SPEAKER") || it.kind.contains("STATION") }
        rows(buildList {
            add(Row.Layout {
                settingsGroupView(footer = "Переносите очередь, текущий трек и позицию между устройствами одного аккаунта Яндекса.") {
                    toggle("Синхронизация устройств", sync.enabled) {
                        sync.enable(it)
                        devices()
                    }
                }
            })
            if (sync.enabled) {
                if (!connected) {
                    add(Row.Layout {
                        settingsGroupView {
                            line(sync.connection.value, color = ui.palette.muted)
                            sync.detail.value?.takeIf(String::isNotBlank)?.let {
                                line(it, color = ui.palette.muted)
                            }
                            if (store.offline) line("Для подключения устройств нужен интернет", icon = Symbol.WIFI_OFF, color = ui.palette.muted)
                            else line("Повторить подключение", icon = Symbol.REPEAT, color = ui.palette.accentText) { sync.reconnect() }
                        }
                    })
                } else {
                    if (remotes.isEmpty()) {
                        add(Row.Layout {
                            settingsGroupView(footer = "Включите музыку на другом устройстве или Станции, подключённой к тому же аккаунту.") {
                                line("Других устройств в сети пока нет", color = ui.palette.muted)
                            }
                        })
                    }
                    add(Row.Layout {
                        settingsGroupView("Воспроизведение") {
                            val thisDevice = YnisonDevice(here, "Это устройство", "PHONE")
                            (listOf(thisDevice) + otherDevices).forEach { device ->
                                val active = state.active == device.id
                                line(device.name, icon = Symbol.OUTPUT, checked = active, enabled = !active) {
                                    action { sync.transfer(device.id) }
                                }
                            }
                        }
                    })
                    if (speakers.isNotEmpty()) {
                        add(Row.Layout {
                            settingsGroupView("Колонки") {
                                speakers.forEach { device ->
                                    val active = state.active == device.id
                                    line(device.name, icon = Symbol.SPEAKER, checked = active, enabled = !active) {
                                        action { sync.transfer(device.id) }
                                    }
                                }
                            }
                        })
                    }
                    val activeRemote = state.active?.takeIf { it != here }?.let { active -> remotes.firstOrNull { it.id == active } }
                    val song = state.playback.current
                    if (activeRemote != null && song != null) {
                        add(Row.Layout {
                            settingsGroupView(activeRemote.name) {
                                line(song.title.ifBlank { "Текущий трек" })
                                line(if (state.playback.paused) "Продолжить" else "Пауза",
                                    icon = if (state.playback.paused) Symbol.PLAY else Symbol.PAUSE) {
                                    sync.control(paused = !state.playback.paused)
                                }
                                line("Предыдущий трек", icon = Symbol.PREVIOUS) { sync.control(offset = -1) }
                                line("Следующий трек", icon = Symbol.NEXT) { sync.control(offset = 1) }
                            }
                        })
                    }
                }
            }
            add(Row.Layout { ui.space(20) })
        }, keepScroll = true)
    }

    private fun stats(): Unit = loadRows {
        val uid = store.requireUser().uid
        val period = statsDays
        val data = store.listening.summary(uid, period)
        val cachedCovers = store.cachedArtistCovers(data.artists.map { it.first.id }.filter(String::isNotBlank))
        val hasAny = data.count > 0 || (statsDays != null && store.listening.summary(uid, null).count > 0)
        statsClearButton?.apply {
            isEnabled = hasAny
            alpha = if (hasAny) 1f else .38f
        }
        val periods = listOf(7 to "7 дней", 30 to "30 дней", null to "Всё время")
        fun statTile(value: String, caption: String) = ui.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            background = ui.shape(ui.palette.panel, 16)
            setPadding(ui.dp(6), ui.dp(16), ui.dp(6), ui.dp(16))
            addView(ui.line(value, 22, bold = true).apply {
                gravity = Gravity.CENTER
                fontFeatureSettings = "tnum"
                setAutoSizeTextTypeUniformWithConfiguration(13, 22, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }, ui.full())
            addView(ui.space(4))
            addView(ui.line(caption, 13, ui.palette.muted).apply {
                gravity = Gravity.CENTER
                setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }, ui.full())
        }
        buildList {
            add(Row.Layout { horizontal(periods.map { (days, label) -> ui.chip(label, statsDays == days) {
                statsDays = days
                stats()
            } }) })
            if (data.count == 0) {
                add(Row.Layout {
                    ui.pagePlaceholder(Symbol.STATS, "Пока нечего показать",
                        "Статистика копится на этом устройстве: послушайте что-нибудь, и здесь появятся любимые треки и исполнители.")
                })
            } else {
                val listenedText = durationSummary(data.duration)
                val playsWord = plural(data.count, "прослушивание", "прослушивания", "прослушиваний").substringAfter(' ')
                val artistsText = "${data.artists.size}${if (data.artists.size >= 12) "+" else ""}"
                add(Row.Layout {
                    ui.row().apply {
                        setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12))
                        addView(statTile(listenedText, "слушали"), LinearLayout.LayoutParams(0, -2, 1f))
                        gap(this, 10)
                        addView(statTile(data.count.toString(), playsWord), LinearLayout.LayoutParams(0, -2, 1f))
                        gap(this, 10)
                        addView(statTile(artistsText, "исполнителей"), LinearLayout.LayoutParams(0, -2, 1f))
                    }
                })
                add(heading("Любимые треки"))
                addAll(trackRows(data.songs.map { it.first }, PlayContext(name = "Любимые треки"), numbered = true,
                    trailingLabels = data.songs.map { plural(it.second, "раз", "раза", "раз") }))
                if (data.artists.isNotEmpty()) {
                    add(heading("Любимые исполнители"))
                    val missing = data.artists.map { it.first.id }.filter { it.isNotBlank() && cachedCovers[it] == null }
                    if (missing.isNotEmpty() && !store.offline) {
                        action(onError = {}) {
                            val added = store.loadMissingArtistCovers(missing)
                            if (added.isNotEmpty() && userId == uid && route.screen == Screen.STATS && statsDays == period) {
                                stats()
                            }
                        }
                    }
                    add(shelfRow(data.artists.map { (artist, count) ->
                        artist.copy(cover = cachedCovers[artist.id] ?: artist.cover, subtitle = plural(count, "раз", "раза", "раз"))
                    }))
                }
            }
        }
    }

    private fun waveSettings() {
        val groups = listOf(
            "По характеру" to listOf("Любимое" to "settingDiversity:favorite", "Незнакомое" to "settingDiversity:discover", "Популярное" to "settingDiversity:popular"),
            "Под настроение" to listOf("Бодрое" to "settingMoodEnergy:active", "Весёлое" to "settingMoodEnergy:fun", "Спокойное" to "settingMoodEnergy:calm", "Грустное" to "settingMoodEnergy:sad"),
            "По языку" to listOf("Русский" to "settingLanguage:russian", "Иностранный" to "settingLanguage:not-russian", "Без слов" to "settingLanguage:without-words"),
        )
        val selected = store.preferences.getStringSet("waveSettings", emptySet()).orEmpty().toMutableSet()
        val body = ui.column()
        val sheet = bottomSheet(body)
        fun populate() {
            body.removeAllViews()
            body.addView(ui.row().apply {
                setPadding(ui.dp(12), 0, ui.dp(6), 0)
                addView(ui.button("Сбросить") { selected.clear(); populate() }.apply {
                    background = ui.touch()
                    alpha = if (selected.isEmpty()) .4f else 1f
                    isEnabled = selected.isNotEmpty()
                })
                addView(ui.line("Моя волна", 18, bold = true).apply { gravity = Gravity.CENTER }, ui.weight())
                addView(ui.icon(Symbol.CLOSE, "Закрыть") { sheet.dismiss() })
            }, ui.full(56))
            groups.forEach { (title, options) ->
                body.addView(ui.text(title, 17, bold = true).apply { setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(4)) })
                body.addView(horizontal(options.map { (label, seed) ->
                    ui.chip(label, seed in selected) {
                        if (seed in selected) selected.remove(seed) else {
                            selected.removeAll(options.map { it.second }.toSet())
                            selected.add(seed)
                        }
                        populate()
                    }
                }))
            }
            body.addView(ui.button("Включить волну", true) {
                store.preferences.edit().putStringSet("waveSettings", selected.toSet()).apply()
                sheet.dismiss()
                waveHead?.bindHero()
                startWave(listOf(MY_WAVE), "Моя волна")
                refreshRows()
            }.apply { background = ui.touch(ui.palette.accent, 27) }, ui.full(50).apply {
                setMargins(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(16))
            })
        }
        populate()
        sheet.show()
        sheet.window?.setLayout(-1, -2)
    }

    internal fun bottomSheet(body: View, dark: Boolean = false, scrollContent: Boolean = true): android.app.Dialog {
        val dialog = if (dark) android.app.Dialog(this, android.R.style.Theme_Material_Dialog) else android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val container: FrameLayout = if (scrollContent) android.widget.ScrollView(this).apply { isFillViewport = true }
            else FrameLayout(this)
        container.apply {
            background = ui.shape(if (dark) Palette.panel else ui.palette.panel, 24)
            clipToOutline = true
            addView(body, FrameLayout.LayoutParams(-1, if (scrollContent) -2 else -1))
        }
        dialog.setContentView(container)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setDimAmount(.45f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        return dialog
    }

    private fun startWave(seeds: List<String>, name: String, color: String? = null) {
        waveJob?.cancel()
        waveJob = action {
            val settings = if (seeds == listOf(MY_WAVE)) store.preferences.getStringSet("waveSettings", emptySet()).orEmpty() else emptySet()
            val wave = if (store.offline) null else try {
                store.online { startWave(seeds + settings) }
            } catch (error: MusicError) {
                if (error.cause !is java.io.IOException) throw error
                null
            }
            if (wave == null) {
                val saved = store.files.downloaded().shuffled()
                if (saved.isEmpty()) throw MusicError("Скачайте музыку, чтобы включать волну без сети")
                playTracks(saved, 0, PlayContext("radio", seeds.joinToString(","), name, color = color), shuffle = false)
                return@action
            }
            if (wave.tracks.isEmpty()) throw MusicError("Волна пока не предложила треков")
            store.scope.launch { optional { store.online { waveFeedback(wave.session, "radioStarted") } } }
            playTracks(wave.tracks, 0, PlayContext("radio", seeds.joinToString(","), name, wave.session, color), shuffle = false)
        }
    }

    internal fun currentTrack() = QueueItems.track(controller?.currentMediaItem)

    internal fun playTracks(tracks: List<Track>, index: Int, source: PlayContext, shuffle: Boolean? = null) {
        val track = tracks.getOrNull(index) ?: return
        if (!store.canPlay(track)) {
            toast("Трек недоступен")
            return
        }
        val selected = tracks.withIndex().filter { store.canPlay(it.value) }
        val start = selected.indexOfFirst { it.index == index }.coerceAtLeast(0)
        store.files.remember(selected.map { it.value })
        val items = selected.map { QueueItems.make(it.value, source) }
        withPlayer {
            if (shuffle != null) shuffleModeEnabled = shuffle
            setMediaItems(items, start, 0)
            prepare()
            play()
        }
    }

    private fun withPlayer(block: MediaController.() -> Unit) {
        controller?.let { it.block(); return }
        pendingPlayback = { controller?.block() }
        if (controllerFuture == null) connectPlayer()
    }

    private fun enqueue(track: Track, next: Boolean) = enqueue(listOf(track), next)

    private fun enqueue(tracks: List<Track>, next: Boolean) {
        val available = tracks.filter { store.canPlay(it) }
        if (available.isEmpty()) { toast("Нет доступных треков"); return }
        store.files.remember(available)
        withPlayer {
            if (mediaItemCount == 0) playTracks(available, 0, PlayContext(name = "Очередь"))
            else {
                val items = available.map { QueueItems.make(it, PlayContext(name = "Очередь")) }
                if (next) addMediaItems(currentMediaItemIndex + 1, items) else addMediaItems(items)
                toast("В очередь добавлено: ${trackCount(available.size)}")
            }
        }
    }

    internal fun toggle() {
        controller?.let {
            if (it.isPlaying || it.playWhenReady && it.playbackState == Player.STATE_BUFFERING) it.pause()
            else {
                if (it.playbackState == Player.STATE_ENDED) it.seekTo(0)
                if (it.playbackState == Player.STATE_IDLE) it.prepare()
                it.play()
            }
        }
    }

    internal fun previous() {
        controller?.let {
            root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            it.seekToPrevious()
        }
    }

    internal fun previousTrack() {
        controller?.let { player ->
            root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
            else player.seekToPrevious()
        }
    }
    internal fun next() {
        controller?.let { player ->
            root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            if (player.hasNextMediaItem()) player.seekToNextMediaItem()
            else if (QueueItems.context(player.currentMediaItem).wave != null) {
                player.sendCustomCommand(androidx.media3.session.SessionCommand(QueueItems.EXTEND_WAVE, Bundle.EMPTY), Bundle.EMPTY)
            }
        }
    }

    private fun showPlayer() {
        if (currentTrack() == null || userId == null || playerPanel != null || videoPanel != null) return
        hideKeyboard()
        openPlayerOnConnect = false
        closingPlayer?.let { view -> view.animate().cancel(); root.removeView(view) }
        closingPlayer = null
        playerPanel = PlayerPanel(this).also {
            content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            bottomDock?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            root.addView(it.view, FrameLayout.LayoutParams(-1, -1))
            it.applyInsets(systemInsets)
            it.view.translationY = root.height.toFloat()
            it.view.animate().translationY(0f).setDuration(250).start()
            it.update()
            it.onOpened()
        }
        reattachToast()
        updateSystemBars()
    }

    internal fun closePlayer(animate: Boolean = false) {
        val panel = playerPanel ?: return
        panel.onClosed()
        panel.dismiss()
        playerPanel = null
        content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        bottomDock?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (animate) {
            closingPlayer = panel.view
            panel.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            panel.view.animate().translationY(root.height.toFloat()).setDuration(220).withEndAction {
                panel.release()
                root.removeView(panel.view)
                if (closingPlayer === panel.view) closingPlayer = null
            }.start()
        } else {
            panel.release()
            root.removeView(panel.view)
        }
        if (route.screen == Screen.HOME) waveHead?.resumeGlow()
        reattachToast()
        updateSystemBars()
    }

    private fun showVideo(card: Card) {
        closePlayer()
        closeVideo()
        controller?.pause()
        videoPanel = ClipPanel(this, card).also {
            content.visibility = View.INVISIBLE
            stage?.visibility = View.INVISIBLE
            bottomDock?.visibility = View.INVISIBLE
            root.addView(it.view, FrameLayout.LayoutParams(-1, -1))
            it.applyInsets(systemInsets)
            it.load()
        }
        updateSystemBars()
    }

    internal fun closeVideo() {
        val panel = videoPanel ?: return
        panel.release()
        root.removeView(panel.view)
        videoPanel = null
        if (::content.isInitialized) content.visibility = View.VISIBLE
        stage?.visibility = View.VISIBLE
        bottomDock?.visibility = View.VISIBLE
        if (route.screen == Screen.HOME) waveHead?.resumeGlow()
        updateSystemBars()
    }

    override fun onStop() {
        playbackMotion.stop()
        videoPanel?.pause()
        playerPanel?.onActivityPause()
        if (!isChangingConfigurations) {
            AppIconManager.applyPendingIfNeeded(this)
        }
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        playbackMotion.start()
        playerPanel?.onActivityResume()
        checkForUpdates()
        if (!store.offline) lifecycleScope.launch { store.refreshCatalogOnResume() }
    }

    override fun onResume() {
        super.onResume()
        waveHead?.refreshVolume()
        playerPanel?.onActivityResume()
        store.files.resumeForegroundQueue()
    }

    private fun updateSystemBars() {
        val light = ui.palette.light && userId != null && playerPanel == null && videoPanel == null
        val barColor = if (playerPanel == null && videoPanel == null) detailChrome else Color.TRANSPARENT
        if (lastStatusBarColor != barColor) {
            lastStatusBarColor = barColor
            @Suppress("DEPRECATION")
            window.statusBarColor = barColor
        }
        if (lastSystemBarLight != light) {
            lastSystemBarLight = light
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        }
    }

    internal fun setIcon(view: IconView, icon: Symbol, label: String, color: Int = Palette.text) {
        val animate = view.symbol != icon && (view.symbol == Symbol.PLAY || view.symbol == Symbol.PAUSE) &&
            (icon == Symbol.PLAY || icon == Symbol.PAUSE)
        val dirty = view.symbol != icon || view.tint != color
        view.symbol = icon
        view.tint = color
        if (view.contentDescription != label) {
            view.contentDescription = label
            view.tooltipText = label
        }
        if (animate) view.animateGlyph()
        if (dirty) view.invalidate()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        updatePlaying()
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) {
            if (route.screen == Screen.HOME) waveHead?.bindHero()
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                if (route.screen != Screen.HOME) refreshRows()
            } else if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED)) {
                val visible = list
                val currentId = currentTrack()?.id
                if (visible != null) for (index in 0 until visible.childCount) {
                    (visible.getChildAt(index).tag as? ItemRow)?.updatePlayback(currentId, player.isPlaying)
                }
            }
            playbackBindings.toList().forEach { it() }
        }
        if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED)) updateWaveContent()
    }

    private fun updatePlaying() {
        if (!::mini.isInitialized || userId == null) return
        val track = currentTrack()
        val wasVisible = mini.visibility == View.VISIBLE
        mini.visibility = if (track == null) View.GONE else View.VISIBLE
        if (wasVisible != (track != null)) updateDockInsets()
        if (track != null) {
            val player = controller
            fun adjacent(index: Int?): Track? =
                if (player == null || index == null || index !in 0 until player.mediaItemCount || index == player.currentMediaItemIndex) null
                else QueueItems.track(player.getMediaItemAt(index))
            miniPager.bind(adjacent(player?.previousMediaItemIndex), track, adjacent(player?.nextMediaItemIndex))
            val playing = controller?.let { it.isPlaying || it.playWhenReady && it.playbackState == Player.STATE_BUFFERING } == true
            setIcon(miniToggle, if (playing) Symbol.PAUSE else Symbol.PLAY, if (playing) "Пауза" else "Воспроизвести")
            miniToggle.alpha = if (controller?.playbackState == Player.STATE_BUFFERING) .55f else 1f
            val liked = track.id in store.likes.value
            setIcon(miniLike, if (liked) Symbol.HEART_FILLED else Symbol.HEART, if (liked) "Убрать из «Мне нравится»" else "Мне нравится",
                if (liked) Palette.accent else Palette.text)
            if (openPlayerOnConnect && playerPanel == null) showPlayer()
        } else {
            miniPager.bind(null, null, null)
            closePlayer()
        }
        playerPanel?.update()
        updateProgress()
    }

    private fun updateProgress() {
        if (!::miniProgress.isInitialized) return
        val player = controller ?: return
        val track = currentTrack()
        val duration = player.duration.takeIf { it > 0 && it != androidx.media3.common.C.TIME_UNSET }
            ?: track?.let { store.files.resolvedDurationMs(it.id)?.takeIf { ms -> ms > 0L } ?: it.duration.takeIf { ms -> ms > 0L } }
            ?: 0L
        miniProgress.progress = if (duration > 0) (1000 * player.currentPosition / duration).toInt().coerceIn(0, 1000) else 0
        playerPanel?.progress()
    }

    override fun onDestroy() {
        toastHide?.let { if (::root.isInitialized) root.removeCallbacks(it) }
        toastHide = null
        toastHost?.animate()?.cancel()
        toastHost = null
        toastPill = null
        videoPanel?.release()
        playerPanel?.release()
        controller?.removeListener(this)
        controllerFuture?.let(MediaController::releaseFuture)
        super.onDestroy()
    }

    private inner class PageAdapter : BaseAdapter() {
        private var data = emptyList<Row>()
        fun replace(rows: List<Row>) { data = rows; notifyDataSetChanged() }
        override fun getCount() = data.size
        override fun getItem(position: Int) = data[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 4
        override fun getItemViewType(position: Int) = when (val row = data[position]) {
            is Row.Layout -> if (row.cache) android.widget.Adapter.IGNORE_ITEM_VIEW_TYPE else 0
            is Row.Music -> 1
            is Row.Entry -> 2
            Row.WaveHead -> 3
        }
        override fun getView(position: Int, convert: View?, parent: ViewGroup): View = when (val row = data[position]) {
            is Row.Layout -> row.obtain(parent)
            is Row.Music -> ((convert?.tag as? ItemRow) ?: ItemRow(track = true)).apply { bind(row) }.view
            is Row.Entry -> ((convert?.tag as? ItemRow) ?: ItemRow(track = false)).apply { bind(row) }.view
            Row.WaveHead -> (
                (convert?.tag as? HomeWaveHead)
                    ?: cachedHomeWaveHead?.takeIf { it.view.parent !== parent }?.also {
                        (it.view.parent as? ViewGroup)?.removeView(it.view)
                    }
                    ?: HomeWaveHead().also {
                        it.view.tag = it
                        cachedHomeWaveHead = it
                    }
            ).also { head ->
                waveHead = head
                head.bindHero()
                head.bindWheel()
                updateWordCard()
            }.view
        }
    }

    private inner class ItemRow(track: Boolean) {
        private val art = ui.art(null, 200, corner = if (track) 8 else 10)
        private val number = ui.text("", 16, ui.palette.muted).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        private val chartRank = ui.text("", 14, ui.palette.text, bold = true).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        private val chartTrend = ui.text("", 9, ui.palette.muted, bold = true).apply {
            gravity = Gravity.CENTER
        }
        private val chartSlot = ui.column().apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(chartRank, ui.full())
            addView(chartTrend, ui.full())
        }
        private val selection = IconView(this@MainActivity, Symbol.CIRCLE, ui.palette.muted).apply { iconSize = 23; visibility = View.GONE }
        private val playback = PlayingBars(this@MainActivity, ui.palette.accentText)
        private val overlay = FrameLayout(this@MainActivity).apply {
            addView(playback, FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER))
            visibility = View.GONE
        }
        private val leading = FrameLayout(this@MainActivity).apply {
            addView(art, FrameLayout.LayoutParams(-1, -1))
            addView(number, FrameLayout.LayoutParams(-1, -1))
            addView(selection, FrameLayout.LayoutParams(-1, -1))
            addView(this@ItemRow.overlay, FrameLayout.LayoutParams(-1, -1))
            number.visibility = View.GONE
        }
        private val title = TrackTitle(ui, 16)
        private val sub = ui.line("", 14, ui.palette.muted)
        private val historySource = ui.line("", 12, ui.palette.muted).apply { visibility = View.GONE }
        private val state = ui.line("", 13, ui.palette.muted).apply { fontFeatureSettings = "tnum" }
        private val favorite = IconView(this@MainActivity, Symbol.HEART_FILLED, ui.palette.accentText).apply { iconSize = 13; visibility = View.GONE }
        private val downloadRing = ProgressRingView(this@MainActivity, ui.palette.lifted, ui.palette.accent).apply { visibility = View.GONE }
        private val downloaded = IconView(this@MainActivity, Symbol.DOWNLOAD_CIRCLE, ui.palette.accentText).apply { iconSize = 12; visibility = View.GONE }
        private val more = ui.icon(Symbol.MORE, "Ещё", ui.palette.muted) {}.apply {
            iconSize = 18
            setOnClickListener { menu?.invoke(it) }
        }
        private var menu: ((View) -> Unit)? = null
        private var boundId: String? = null
        val view = ui.row().apply {
            tag = this@ItemRow
            minimumHeight = ui.dp(if (track) 60 else 64)
            setPadding(ui.dp(16), ui.dp(5), if (track) ui.dp(6) else ui.dp(16), ui.dp(5))
            background = ui.touch(showSelection = track)
            val size = if (track) 50 else 56
            if (track) addView(chartSlot, LinearLayout.LayoutParams(ui.dp(30), ui.dp(40)).apply { marginEnd = ui.dp(8) })
            addView(leading, LinearLayout.LayoutParams(ui.dp(size), ui.dp(size)))
            addView(ui.column().apply {
                setPadding(ui.dp(12), 0, ui.dp(4), 0)
                addView(title, ui.full())
                addView(ui.space(3))
                addView(ui.row().apply {
                    if (track) addView(downloaded, LinearLayout.LayoutParams(ui.dp(13), ui.dp(13)).apply { marginEnd = ui.dp(5) })
                    addView(sub, ui.weight())
                }, ui.full())
                if (track) addView(historySource, ui.full())
            }, ui.weight())
            if (track) addView(favorite, LinearLayout.LayoutParams(ui.dp(22), ui.dp(27)))
            if (track) addView(downloadRing, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)).apply {
                marginStart = ui.dp(4)
                marginEnd = ui.dp(4)
            })
            addView(state)
            if (track) addView(more, LinearLayout.LayoutParams(ui.dp(36), ui.dp(44)))
            isFocusable = true
            if (track) observePlayback { playback.running = boundId == currentTrack()?.id && controller?.isPlaying == true }
        }
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        private fun bindReorderHandle(index: Int?) {
            setIcon(more, if (index == null) Symbol.MORE else Symbol.REORDER,
                if (index == null) "Ещё" else "Переместить «${title.label.text}»", ui.palette.muted)
            if (index == null) {
                more.setOnTouchListener(null)
                return
            }
            val slop = ViewConfiguration.get(this@MainActivity).scaledTouchSlop
            var start = 0f
            var moved = false
            more.setOnTouchListener { handle, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        start = event.rawY
                        moved = false
                        handle.parent.requestDisallowInterceptTouchEvent(true)
                        handle.isPressed = true
                    }
                    MotionEvent.ACTION_MOVE -> if (!moved && kotlin.math.abs(event.rawY - start) > slop) {
                        moved = true
                        handle.isPressed = false
                        val trackList = list as? PlaylistTrackList
                        val last = details?.tracks?.lastIndex ?: index
                        if (reorderJob?.isActive == true) toast("Сохраняется порядок треков")
                        else if (trackList?.lift(view, event.rawX, index, last, ::movePlaylistTrack) == true) {
                            handle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        }
                        handle.parent.requestDisallowInterceptTouchEvent(false)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        handle.isPressed = false
                        handle.parent.requestDisallowInterceptTouchEvent(false)
                        if (!moved && event.actionMasked == MotionEvent.ACTION_UP) handle.performClick()
                    }
                }
                true
            }
        }

        fun bind(row: Row.Music) {
            val track = row.track
            boundId = track.id
            art.bind(track.cover, 200, track.id)
            title.bind(track)
            val playing = currentTrack()?.id == track.id
            val checked = selecting && track.id in selectedTracks
            val chart = track.chart?.takeIf {
                row.number == null && !selecting && route.screen == Screen.DETAILS &&
                    trackOrder == TrackOrder.ORIGINAL && trackFilter.isBlank() && !onlyDownloaded
            }
            if (chart != null) {
                chartSlot.visibility = View.VISIBLE
                chartRank.text = chart.position.toString()
                chartRank.setTextColor(if (playing) ui.palette.accentText else ui.palette.text)
                when (chart.progress) {
                    "up" -> {
                        chartTrend.text = "▲"
                        chartTrend.setTextColor(0xff22c55e.toInt())
                        chartTrend.visibility = View.VISIBLE
                    }
                    "down" -> {
                        chartTrend.text = "▼"
                        chartTrend.setTextColor(0xffef4444.toInt())
                        chartTrend.visibility = View.VISIBLE
                    }
                    "new" -> {
                        chartTrend.text = "NEW"
                        chartTrend.setTextColor(ui.palette.accentText)
                        chartTrend.visibility = View.VISIBLE
                    }
                    "same" -> {
                        chartTrend.text = "—"
                        chartTrend.setTextColor(ui.palette.muted)
                        chartTrend.visibility = View.VISIBLE
                    }
                    else -> chartTrend.visibility = View.GONE
                }
            } else {
                chartSlot.visibility = View.GONE
            }
            number.text = row.number?.toString().orEmpty()
            number.visibility = if (row.number != null && !selecting && !playing) View.VISIBLE else View.GONE
            selection.visibility = if (selecting) View.VISIBLE else View.GONE
            setIcon(selection, if (checked) Symbol.CHECK_CIRCLE else Symbol.CIRCLE, if (checked) "Выбрано" else "Не выбрано",
                if (checked) ui.palette.accentText else ui.palette.muted)
            art.visibility = if (row.number != null || selecting) View.GONE else View.VISIBLE
            overlay.visibility = if (playing && !selecting) View.VISIBLE else View.GONE
            overlay.background = if (row.number == null) ui.shape(0x99000000.toInt(), 8) else null
            playback.running = playing && controller?.isPlaying == true
            leading.layoutParams = LinearLayout.LayoutParams(ui.dp(if (row.number == null || selecting) 50 else 30), ui.dp(50))
            val saved = store.files.has(track)
            val unavailable = !store.canPlay(track)
            val disliked = route.screen != Screen.DISLIKES && track.id in store.dislikes.value
            view.alpha = if (unavailable || disliked) .4f else 1f
            title.label.setTextColor(when {
                playing -> ui.palette.accentText; unavailable -> ui.palette.muted; else -> ui.palette.text
            })
            sub.text = track.artistText.ifBlank { track.album?.title.orEmpty() }
            historySource.text = track.historySource.orEmpty()
            historySource.visibility = if (route.screen == Screen.HISTORY && historySource.text.isNotBlank()) View.VISIBLE else View.GONE
            downloaded.visibility = if (saved) View.VISIBLE else View.GONE
            updateDownloadStatus(store.files.status.value)
            state.text = row.trailingLabel ?: if (row.number != null && track.duration > 0) timeLabel(track.duration) else ""
            more.visibility = if (selecting) View.INVISIBLE else View.VISIBLE
            val index = row.reorderIndex
            menu = if (index == null) row.menu else { anchor -> reorderActions(anchor, index) }
            bindReorderHandle(index)
            view.isSelected = checked
            if (index == null) {
                view.setOnClickListener { if (selecting) toggleSelected(track) else row.play() }
                view.setOnLongClickListener { if (selecting) toggleSelected(track) else row.menu(it); true }
            } else {
                view.setOnClickListener(null)
                view.setOnLongClickListener(null)
                view.isClickable = false
                view.isLongClickable = false
            }
        }

        fun updatePlayback(currentId: String?, isPlaying: Boolean) {
            playback.running = boundId != null && boundId == currentId && isPlaying
        }

        fun updateDownloadStatus(states: Map<String, DownloadStatus>) {
            val id = boundId ?: return
            val percent = states[id]?.percent
            if (percent != null) {
                favorite.visibility = View.GONE
                downloadRing.visibility = View.VISIBLE
                downloadRing.progress = percent / 100f
            } else {
                downloadRing.visibility = View.GONE
                favorite.visibility = if (id in store.likes.value) View.VISIBLE else View.GONE
            }
        }
        fun bind(row: Row.Entry) {
            art.bind(row.card.cover, 100)
            title.label.text = row.card.title
            sub.text = row.card.subtitle.ifBlank { row.card.kind.label }
            state.text = ""
            view.setOnClickListener { row.open() }
            view.setOnLongClickListener { cardMenu(row.card, it); true }
        }
    }

    companion object {
        private const val DOWNLOAD_PROGRESS = "download-progress"
        internal const val OPEN_PLAYER = "music.tune.android.OPEN_PLAYER"
        internal const val OPEN_DOWNLOADS = "music.tune.android.OPEN_DOWNLOADS"
        private val SHORTCUTS = setOf("music.tune.android.SHORTCUT_WAVE", "music.tune.android.SHORTCUT_SEARCH", "music.tune.android.SHORTCUT_LIKES", OPEN_DOWNLOADS)
        private const val MY_WAVE = "user:onyourwave"
        private val ID = Regex("[0-9]+")
        private val COLLECTION_REFRESH_PAGES = setOf(Screen.DETAILS, Screen.LIKES, Screen.DISLIKES,
            Screen.HISTORY, Screen.ALBUMS, Screen.ARTISTS, Screen.PODCASTS, Screen.BOOKS)
        private val REFRESHABLE_SCREENS = setOf(
            Screen.HOME, Screen.LIBRARY, Screen.CONCERTS, Screen.HIDDEN_ARTISTS,
            Screen.LIKES, Screen.DISLIKES, Screen.HISTORY,
            Screen.DETAILS, Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE,
            Screen.STATIONS, Screen.WAVE_ROOMS, Screen.CLIPS, Screen.KIDS,
            Screen.ALBUMS, Screen.ARTISTS, Screen.PODCASTS, Screen.BOOKS
        )
        private val FAVORITE = View.generateViewId()
        private val DETAIL_HEADER_TITLE = View.generateViewId()
        private val CONCERT_CITY_BUTTON = View.generateViewId()
        private val ROOM_ID = Regex("[a-zA-Z0-9_-]{1,150}")
        private val SHARED_LINK = Regex("""https://music\.yandex\.(?:ru|com|kz)/[^\s<>"»]+""")
        private val TUNE_LINK = Regex("""tune://[^\s<>"»]+""")
        private val HEADER_FADE_SCREENS = setOf(
            Screen.DETAILS, Screen.LIKES, Screen.DISLIKES, Screen.DOWNLOADS, Screen.HISTORY,
            Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE
        )
        private val TONE_CHROME_SCREENS = setOf(
            Screen.DETAILS, Screen.ARTIST_TRACKS, Screen.ARTIST_COLLECTION, Screen.ARTIST_WAVE
        )
        private val WAVE_SETTING_ORDER = listOf(
            "settingDiversity:favorite", "settingDiversity:discover", "settingDiversity:popular",
            "settingMoodEnergy:active", "settingMoodEnergy:fun", "settingMoodEnergy:calm", "settingMoodEnergy:sad",
            "settingLanguage:russian", "settingLanguage:not-russian", "settingLanguage:without-words",
        )
        private val WAVE_SETTING_LABELS = mapOf(
            "settingDiversity:favorite" to "Любимое",
            "settingDiversity:discover" to "Незнакомое",
            "settingDiversity:popular" to "Популярное",
            "settingMoodEnergy:active" to "Бодрое",
            "settingMoodEnergy:fun" to "Весёлое",
            "settingMoodEnergy:calm" to "Спокойное",
            "settingMoodEnergy:sad" to "Грустное",
            "settingLanguage:russian" to "Русский",
            "settingLanguage:not-russian" to "Иностранный",
            "settingLanguage:without-words" to "Без слов",
        )
        private val FILTERS = listOf("Всё" to "track,album,artist,playlist,podcast,podcast_episode",
            "Скачанные" to "downloaded", "Треки" to "track",
            "Исполнители" to "artist", "Альбомы" to "album", "Плейлисты" to "playlist",
            "Подкасты" to "podcast", "По тексту" to "lyrics")
    }
}
