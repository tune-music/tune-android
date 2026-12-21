package music.tune.android

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

internal enum class ThemeParticleKind {
    NONE,
    BUBBLES,
    PETALS,
    MIST,
}

internal enum class TuneSkin(
    val code: String,
    val title: String,
    val subtitle: String,
) {
    CLASSIC(
        code = "classic",
        title = "Обычная",
        subtitle = "Классическое оформление Tune: тёмное, светлое или системное",
    ),
    AQUARIUM(
        code = "aquarium",
        title = "Aquarium",
        subtitle = "Живой аквариум с обложки sqwore, бирюзовое стекло и пузыри",
    ),
    EVERYTHING_WILL_FREEZE(
        code = "everything-will-freeze",
        title = "EVERYTHING WILL FREEZE",
        subtitle = "Чёрно-белый монохром с матовым стеклом и строгим контрастом",
    ),
    FRUTIGER_AERO(
        code = "frutiger-aero",
        title = "Frutiger Aero",
        subtitle = "Голубое небо, зелёные холмы, глянец и воздушные пузыри",
    ),
    KOKOU_NO_SOUSEI(
        code = "kokou-no-sousei",
        title = "Kokou no Sousei",
        subtitle = "Холодное кристальное стекло, дымка и прозрачные панели",
    ),
    NIGHT_OF_KNIGHTS(
        code = "night-of-knights",
        title = "Night of Knights",
        subtitle = "Сакуя под луной: алые лепестки и сияние глаз под музыку",
    );

    val hasBackdrop: Boolean get() = this != CLASSIC

    companion object {
        fun fromCode(code: String?): TuneSkin =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: CLASSIC
    }
}

internal enum class ThemePage(val code: String, val title: String) {
    HOME("home", "Главная"),
    SEARCH("search", "Поиск"),
    LIBRARY("library", "Коллекция"),
    DETAILS("details", "Экраны"),
    PLAYER("player", "Плеер");

    companion object {
        fun fromCode(code: String?): ThemePage? =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) }
    }
}

internal data class SkinSpec(
    val posterRes: Int,
    val foregroundRes: Int,
    val eyesMaskRes: Int,
    val focusX: Float,
    val focusY: Float,
    val videoFocusX: Float,
    val saturation: Float,
    val contrast: Float,
    val vignetteCenterX: Float,
    val vignetteCenterY: Float,
    val vignetteEdge: Float,
    val dimColor: Int,
    val panelColor: Int,
    val accentColor: Int,
    val glowColor: Int,
    val aeroSheen: Float,
    val particleKind: ThemeParticleKind,
    val particleColor: Int,
    val particleCount: Int,
    val eyesReactive: Boolean,
    val hasLiveVideo: Boolean,
    val particlesLabel: String,
    val particlesSubtitle: String,
)

internal fun skinSpec(skin: TuneSkin): SkinSpec = when (skin) {
    TuneSkin.CLASSIC -> SkinSpec(
        posterRes = 0,
        foregroundRes = 0,
        eyesMaskRes = 0,
        focusX = 0.5f,
        focusY = 0.5f,
        videoFocusX = 0.5f,
        saturation = 1f,
        contrast = 1f,
        vignetteCenterX = 0.5f,
        vignetteCenterY = 0.5f,
        vignetteEdge = 0f,
        dimColor = 0xff000000.toInt(),
        panelColor = 0xff1c1c1c.toInt(),
        accentColor = 0xfffacc15.toInt(),
        glowColor = 0xffffffff.toInt(),
        aeroSheen = 0f,
        particleKind = ThemeParticleKind.NONE,
        particleColor = 0xffffffff.toInt(),
        particleCount = 0,
        eyesReactive = false,
        hasLiveVideo = false,
        particlesLabel = "Частицы",
        particlesSubtitle = "",
    )
    TuneSkin.AQUARIUM -> SkinSpec(
        posterRes = R.drawable.theme_aquarium,
        foregroundRes = R.drawable.theme_aquarium_fg,
        eyesMaskRes = 0,
        focusX = 0.5f,
        focusY = 0.5f,
        videoFocusX = 0.40f,
        saturation = 0.88f,
        contrast = 1.05f,
        vignetteCenterX = 0.5f,
        vignetteCenterY = 0.45f,
        vignetteEdge = 0.28f,
        dimColor = 0xff031e28.toInt(),
        panelColor = 0xff062e3a.toInt(),
        accentColor = 0xff3fe0d0.toInt(),
        glowColor = 0xff8cf7e8.toInt(),
        aeroSheen = 0f,
        particleKind = ThemeParticleKind.BUBBLES,
        particleColor = 0xffa1fff0.toInt(),
        particleCount = 16,
        eyesReactive = false,
        hasLiveVideo = true,
        particlesLabel = "Пузыри",
        particlesSubtitle = "Медленно поднимаются на разной глубине",
    )
    TuneSkin.EVERYTHING_WILL_FREEZE -> SkinSpec(
        posterRes = R.drawable.theme_everything_will_freeze,
        foregroundRes = R.drawable.theme_everything_will_freeze_fg,
        eyesMaskRes = 0,
        focusX = 0.5f,
        focusY = 0.5f,
        videoFocusX = 0.5f,
        saturation = 0f,
        contrast = 1.12f,
        vignetteCenterX = 0.5f,
        vignetteCenterY = 0.48f,
        vignetteEdge = 0.36f,
        dimColor = 0xff080808.toInt(),
        panelColor = 0xff101010.toInt(),
        accentColor = 0xffeeeeee.toInt(),
        glowColor = 0xffebebeb.toInt(),
        aeroSheen = 0f,
        particleKind = ThemeParticleKind.MIST,
        particleColor = 0xffe4e4e4.toInt(),
        particleCount = 14,
        eyesReactive = false,
        hasLiveVideo = false,
        particlesLabel = "Снежная дымка",
        particlesSubtitle = "Тонкие холодные пылинки в монохроме",
    )
    TuneSkin.FRUTIGER_AERO -> SkinSpec(
        posterRes = R.drawable.theme_frutiger_aero,
        foregroundRes = R.drawable.theme_frutiger_aero_fg,
        eyesMaskRes = 0,
        focusX = 0.5f,
        focusY = 0.5f,
        videoFocusX = 0.5f,
        saturation = 1.08f,
        contrast = 1.02f,
        vignetteCenterX = 0.6f,
        vignetteCenterY = 0.25f,
        vignetteEdge = 0.16f,
        dimColor = 0xff063060.toInt(),
        panelColor = 0xff0c4682.toInt(),
        accentColor = 0xff2fb5ff.toInt(),
        glowColor = 0xff7dd4ff.toInt(),
        aeroSheen = 1f,
        particleKind = ThemeParticleKind.BUBBLES,
        particleColor = 0xffa1e0ff.toInt(),
        particleCount = 16,
        eyesReactive = false,
        hasLiveVideo = false,
        particlesLabel = "Пузыри",
        particlesSubtitle = "Воздушные пузыри поверх неба Aero",
    )
    TuneSkin.KOKOU_NO_SOUSEI -> SkinSpec(
        posterRes = R.drawable.theme_kokou_no_sousei,
        foregroundRes = R.drawable.theme_kokou_no_sousei_fg,
        eyesMaskRes = 0,
        focusX = 0.5f,
        focusY = 0.5f,
        videoFocusX = 0.5f,
        saturation = 0.96f,
        contrast = 1.06f,
        vignetteCenterX = 0.5f,
        vignetteCenterY = 0.48f,
        vignetteEdge = 0.34f,
        dimColor = 0xff0b0c11.toInt(),
        panelColor = 0xff0e111a.toInt(),
        accentColor = 0xffbdccd8.toInt(),
        glowColor = 0xffbdccd8.toInt(),
        aeroSheen = 0.35f,
        particleKind = ThemeParticleKind.MIST,
        particleColor = 0xffc8d8e6.toInt(),
        particleCount = 16,
        eyesReactive = false,
        hasLiveVideo = false,
        particlesLabel = "Кристальная пыль",
        particlesSubtitle = "Мягкое сияние холодных граней",
    )
    TuneSkin.NIGHT_OF_KNIGHTS -> SkinSpec(
        posterRes = R.drawable.theme_night_of_knights,
        foregroundRes = R.drawable.theme_night_of_knights_fg,
        eyesMaskRes = R.drawable.theme_night_of_knights_eyes,
        focusX = 0.5f,
        focusY = 0.46f,
        videoFocusX = 0.5f,
        saturation = 1.06f,
        contrast = 1.06f,
        vignetteCenterX = 0.5f,
        vignetteCenterY = 0.35f,
        vignetteEdge = 0.38f,
        dimColor = 0xff040612.toInt(),
        panelColor = 0xff0c1230.toInt(),
        accentColor = 0xffff2d55.toInt(),
        glowColor = 0xffff4d70.toInt(),
        aeroSheen = 0f,
        particleKind = ThemeParticleKind.PETALS,
        particleColor = 0xffff4a6a.toInt(),
        particleCount = 18,
        eyesReactive = true,
        hasLiveVideo = false,
        particlesLabel = "Лепестки",
        particlesSubtitle = "Алые лепестки плавно падают на переднем плане",
    )
}

internal data class PageThemeConfig(
    val skinOverride: TuneSkin? = null,
    val intensity: Float,
    val dim: Float,
    val blur: Float,
    val parallax: Float,
    val particles: Boolean,
    val liveVideo: Boolean,
    val reactive: Boolean,
    val overrideVideoCover: Boolean = false,
) {
    fun clamped(): PageThemeConfig = copy(
        intensity = intensity.coerceIn(0f, 1f),
        dim = dim.coerceIn(0f, 0.95f),
        blur = blur.coerceIn(0f, 1f),
        parallax = parallax.coerceIn(0f, 1f),
    )

    companion object {
        fun presetFor(page: ThemePage): PageThemeConfig = when (page) {
            ThemePage.HOME -> PageThemeConfig(
                skinOverride = null,
                intensity = 0.92f,
                dim = 0.30f,
                blur = 0.08f,
                parallax = 0.85f,
                particles = true,
                liveVideo = true,
                reactive = true,
                overrideVideoCover = false,
            )
            ThemePage.SEARCH -> PageThemeConfig(
                skinOverride = null,
                intensity = 0.48f,
                dim = 0.62f,
                blur = 0.35f,
                parallax = 0.55f,
                particles = true,
                liveVideo = false,
                reactive = true,
                overrideVideoCover = false,
            )
            ThemePage.LIBRARY -> PageThemeConfig(
                skinOverride = null,
                intensity = 0.50f,
                dim = 0.60f,
                blur = 0.32f,
                parallax = 0.55f,
                particles = true,
                liveVideo = false,
                reactive = true,
                overrideVideoCover = false,
            )
            ThemePage.DETAILS -> PageThemeConfig(
                skinOverride = null,
                intensity = 0.42f,
                dim = 0.68f,
                blur = 0.42f,
                parallax = 0.45f,
                particles = false,
                liveVideo = false,
                reactive = false,
                overrideVideoCover = false,
            )
            ThemePage.PLAYER -> PageThemeConfig(
                skinOverride = null,
                intensity = 0.88f,
                dim = 0.36f,
                blur = 0.14f,
                parallax = 0.90f,
                particles = true,
                liveVideo = true,
                reactive = true,
                overrideVideoCover = false,
            )
        }
    }
}

internal data class ResolvedPageTheme(
    val page: ThemePage,
    val skin: TuneSkin,
    val spec: SkinSpec,
    val config: PageThemeConfig,
) {
    val active: Boolean get() = skin != TuneSkin.CLASSIC && config.intensity > 0.01f
}

internal data class AppThemeState(
    val globalSkin: TuneSkin = TuneSkin.CLASSIC,
    val pages: Map<ThemePage, PageThemeConfig> = ThemePage.entries.associateWith { PageThemeConfig.presetFor(it) },
) {
    fun configFor(page: ThemePage): PageThemeConfig = pages[page] ?: PageThemeConfig.presetFor(page)

    fun resolve(page: ThemePage): ResolvedPageTheme {
        val config = configFor(page).clamped()
        val effectiveSkin = config.skinOverride ?: globalSkin
        return ResolvedPageTheme(
            page = page,
            skin = effectiveSkin,
            spec = skinSpec(effectiveSkin),
            config = config,
        )
    }

    fun hasAppBackdrop(): Boolean =
        resolve(ThemePage.HOME).active ||
            resolve(ThemePage.SEARCH).active ||
            resolve(ThemePage.LIBRARY).active ||
            resolve(ThemePage.DETAILS).active

    fun hasAquariumLiveVideo(): Boolean = ThemePage.entries.any { page ->
        val r = resolve(page)
        r.active && r.spec.hasLiveVideo && r.config.liveVideo
    }

    fun withPage(page: ThemePage, transform: (PageThemeConfig) -> PageThemeConfig): AppThemeState {
        val next = pages.toMutableMap()
        next[page] = transform(configFor(page)).clamped()
        return copy(pages = next)
    }

    fun resetPage(page: ThemePage): AppThemeState {
        val next = pages.toMutableMap()
        next[page] = PageThemeConfig.presetFor(page)
        return copy(pages = next)
    }

    fun toJson(): String {
        val root = JSONObject()
        root.put("globalSkin", globalSkin.code)
        val pagesObj = JSONObject()
        for (page in ThemePage.entries) {
            val cfg = configFor(page).clamped()
            val obj = JSONObject()
            if (cfg.skinOverride != null) {
                obj.put("skinOverride", cfg.skinOverride.code)
            } else {
                obj.put("skinOverride", JSONObject.NULL)
            }
            obj.put("intensity", cfg.intensity.toDouble())
            obj.put("dim", cfg.dim.toDouble())
            obj.put("blur", cfg.blur.toDouble())
            obj.put("parallax", cfg.parallax.toDouble())
            obj.put("particles", cfg.particles)
            obj.put("liveVideo", cfg.liveVideo)
            obj.put("reactive", cfg.reactive)
            obj.put("overrideVideoCover", cfg.overrideVideoCover)
            pagesObj.put(page.code, obj)
        }
        root.put("pages", pagesObj)
        return root.toString()
    }

    companion object {
        fun initial(): AppThemeState = AppThemeState()

        fun fromJson(raw: String?): AppThemeState {
            if (raw.isNullOrBlank()) return initial()
            return try {
                val root = JSONObject(raw)
                val globalSkin = TuneSkin.fromCode(root.optString("globalSkin", TuneSkin.CLASSIC.code))
                val pagesObj = root.optJSONObject("pages")
                val pages = ThemePage.entries.associateWith { page ->
                    val base = PageThemeConfig.presetFor(page)
                    val obj = pagesObj?.optJSONObject(page.code) ?: return@associateWith base
                    val overrideRaw = if (obj.isNull("skinOverride")) null else obj.optString("skinOverride", "").takeIf { it.isNotBlank() }
                    val skinOverride = overrideRaw?.let { TuneSkin.fromCode(it) }
                    PageThemeConfig(
                        skinOverride = skinOverride,
                        intensity = optFiniteFloat(obj, "intensity", base.intensity),
                        dim = optFiniteFloat(obj, "dim", base.dim),
                        blur = optFiniteFloat(obj, "blur", base.blur),
                        parallax = optFiniteFloat(obj, "parallax", base.parallax),
                        particles = obj.optBoolean("particles", base.particles),
                        liveVideo = obj.optBoolean("liveVideo", base.liveVideo),
                        reactive = obj.optBoolean("reactive", base.reactive),
                        overrideVideoCover = obj.optBoolean("overrideVideoCover", base.overrideVideoCover),
                    ).clamped()
                }
                AppThemeState(globalSkin = globalSkin, pages = pages)
            } catch (_: Exception) {
                initial()
            }
        }

        private fun optFiniteFloat(obj: JSONObject, key: String, fallback: Float): Float {
            if (!obj.has(key) || obj.isNull(key)) return fallback
            val value = obj.optDouble(key, fallback.toDouble())
            return if (value.isFinite()) value.toFloat() else fallback
        }
    }
}

internal sealed interface ThemeVideoStatus {
    data object Idle : ThemeVideoStatus
    data class Downloading(val progress: Int) : ThemeVideoStatus
    data object Ready : ThemeVideoStatus
    data class Error(val message: String) : ThemeVideoStatus
}

internal object ThemeStore {
    private const val PREF_KEY = "tune_themes_v1"
    private const val AQUARIUM_VIDEO_URL =
        "https://raw.githubusercontent.com/tune-music/next-music-themes/main/themes/Aquarium/assets/bg.mp4"
    private const val MIN_VIDEO_BYTES = 1024L * 1024L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null
    private var downloadJob: Job? = null

    private val _state = MutableStateFlow(AppThemeState.initial())
    val state: StateFlow<AppThemeState> = _state.asStateFlow()

    private val _aquariumVideoStatus = MutableStateFlow<ThemeVideoStatus>(ThemeVideoStatus.Idle)
    val aquariumVideoStatus: StateFlow<ThemeVideoStatus> = _aquariumVideoStatus.asStateFlow()

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (prefs == null) {
            val sp = ctx.getSharedPreferences("tune", Context.MODE_PRIVATE)
            prefs = sp
            _state.value = AppThemeState.fromJson(sp.getString(PREF_KEY, null))
        }
        refreshVideoStatus(ctx)
        maybeTriggerAquariumDownload(_state.value)
    }

    fun loadFromPreferences(sp: SharedPreferences) {
        prefs = sp
        _state.value = AppThemeState.fromJson(sp.getString(PREF_KEY, null))
    }

    fun setGlobalSkin(skin: TuneSkin) {
        commit(_state.value.copy(globalSkin = skin))
    }

    fun updatePage(page: ThemePage, transform: (PageThemeConfig) -> PageThemeConfig) {
        commit(_state.value.withPage(page, transform))
    }

    fun resetPage(page: ThemePage) {
        commit(_state.value.resetPage(page))
    }

    fun resetAll() {
        commit(AppThemeState.initial())
    }

    fun aquariumVideoFile(context: Context): File =
        File(context.applicationContext.filesDir, "themes/aquarium/bg.mp4")

    fun isAquariumVideoReady(context: Context): Boolean {
        val file = aquariumVideoFile(context)
        return file.exists() && file.length() >= MIN_VIDEO_BYTES
    }

    fun refreshVideoStatus(context: Context) {
        if (downloadJob?.isActive == true) return
        _aquariumVideoStatus.value = if (isAquariumVideoReady(context)) {
            ThemeVideoStatus.Ready
        } else {
            ThemeVideoStatus.Idle
        }
    }

    fun ensureAquariumVideo(context: Context) {
        val appContext = context.applicationContext
        if (isAquariumVideoReady(appContext)) {
            _aquariumVideoStatus.value = ThemeVideoStatus.Ready
            return
        }
        if (downloadJob?.isActive == true) return
        _aquariumVideoStatus.value = ThemeVideoStatus.Downloading(0)
        downloadJob = scope.launch {
            val target = aquariumVideoFile(appContext)
            val part = File(target.parentFile, "bg.mp4.part")
            try {
                target.parentFile?.mkdirs()
                val client = OkHttpClient.Builder()
                    .connectTimeout(20, TimeUnit.SECONDS)
                    .readTimeout(90, TimeUnit.SECONDS)
                    .build()
                val request = Request.Builder()
                    .url(AQUARIUM_VIDEO_URL)
                    .header("User-Agent", "TuneAndroid")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        _aquariumVideoStatus.value = ThemeVideoStatus.Error("Ошибка сети: ${response.code}")
                        return@launch
                    }
                    val body = response.body ?: run {
                        _aquariumVideoStatus.value = ThemeVideoStatus.Error("Пустой ответ сервера")
                        return@launch
                    }
                    val total = body.contentLength()
                    var downloaded = 0L
                    var lastPercent = -1
                    body.byteStream().use { input ->
                        part.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                if (total > 0L) {
                                    val percent = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        _aquariumVideoStatus.value = ThemeVideoStatus.Downloading(percent)
                                    }
                                }
                            }
                        }
                    }
                }
                if (!part.exists() || part.length() < MIN_VIDEO_BYTES) {
                    part.delete()
                    _aquariumVideoStatus.value = ThemeVideoStatus.Error("Видео загружено не полностью")
                    return@launch
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                _aquariumVideoStatus.value = ThemeVideoStatus.Ready
            } catch (error: Exception) {
                part.delete()
                _aquariumVideoStatus.value = ThemeVideoStatus.Error("Не удалось скачать видео")
            }
        }
    }

    private fun commit(next: AppThemeState) {
        _state.value = next
        prefs?.edit()?.putString(PREF_KEY, next.toJson())?.apply()
        maybeTriggerAquariumDownload(next)
    }

    private fun maybeTriggerAquariumDownload(next: AppThemeState) {
        val ctx = appContext ?: return
        if (isAquariumVideoReady(ctx)) return
        if (_aquariumVideoStatus.value !is ThemeVideoStatus.Idle) return
        val needsVideo = ThemePage.entries.any { page ->
            val resolved = next.resolve(page)
            resolved.active && resolved.skin == TuneSkin.AQUARIUM && resolved.config.liveVideo
        }
        if (needsVideo) {
            ensureAquariumVideo(ctx)
        }
    }
}
