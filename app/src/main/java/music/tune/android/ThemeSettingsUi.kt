package music.tune.android

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ShapeDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt

internal class ThemeSettingsBuilder(
    private val activity: MainActivity,
    private val ui: TuneUi,
    private val body: LinearLayout,
    private val playbackMotion: PlaybackMotion,
    private val onRecreateNeeded: () -> Unit,
) {
    private var selectedScope: ThemePage? = null // null = общая тема
    private var previewBackdrop: ThemeBackdropView? = null
    private var previewLabel: TextView? = null
    private var previewSubtitle: TextView? = null
    private var videoStatusLine: TextView? = null

    fun render(savedScrollY: Int, scrollView: View?) {
        previewBackdrop?.release()
        previewBackdrop = null
        videoStatusLine = null
        body.removeAllViews()

        val state = ThemeStore.state.value
        val activeScope = selectedScope
        val previewPage = activeScope ?: ThemePage.HOME
        val previewResolved = state.resolve(previewPage)

        // Живой предпросмотр с настоящим многослойным параллаксом.
        val previewFrame = FrameLayout(activity).apply {
            background = ui.shape(ui.palette.panel, 18)
            clipToOutline = true
        }
        val backdrop = ThemeBackdropView(activity, playbackMotion).apply {
            bind(previewResolved)
            setPlaying(activity.controller?.isPlaying == true)
        }
        previewBackdrop = backdrop
        previewFrame.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        if (!previewResolved.active) {
            previewFrame.addView(View(activity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(if (ui.palette.light) 0xffe8e8e8.toInt() else 0xff1e1e1e.toInt(), ui.palette.background),
                )
            }, FrameLayout.LayoutParams(-1, -1))
        }
        val sampleChrome = ui.column().apply {
            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
            val label = ui.line(
                activeScope?.title ?: "Главная · предпросмотр",
                12,
                if (previewResolved.active) 0xcceef4ff.toInt() else ui.palette.muted,
                bold = true,
            )
            previewLabel = label
            addView(label)
            addView(ui.space(4))
            val subtitle = ui.line(
                previewResolved.skin.title,
                19,
                if (previewResolved.active) Color.WHITE else ui.palette.text,
                bold = true,
            )
            previewSubtitle = subtitle
            addView(subtitle)
            addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))
            addView(ui.row().apply {
                background = ui.shape(
                    if (previewResolved.active) ColorUtils.setAlphaComponent(previewResolved.spec.panelColor, 185)
                    else ColorUtils.setAlphaComponent(ui.palette.lifted, 210),
                    14,
                )
                setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9))
                addView(View(activity).apply {
                    background = ui.shape(
                        if (previewResolved.active) previewResolved.spec.accentColor else ui.palette.accent,
                        8,
                    )
                }, LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)).apply { marginEnd = ui.dp(10) })
                addView(ui.column().apply {
                    addView(ui.line("Моя волна", 14, if (previewResolved.active) Color.WHITE else ui.palette.text, bold = true))
                    addView(ui.line("Наклоняйте устройство для параллакса", 12, if (previewResolved.active) 0xb8ffffff.toInt() else ui.palette.muted))
                }, ui.weight())
            }, ui.full())
        }
        previewFrame.addView(sampleChrome, FrameLayout.LayoutParams(-1, -1))
        body.addView(previewFrame, ui.full(196).apply {
            setMargins(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(6))
        })

        // Переключатель области: общая тема или конкретная страница.
        val scopeScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(4))
            clipToPadding = false
        }
        val scopeRow = ui.row()
        val scopes: List<Pair<ThemePage?, String>> = listOf(null to "Общая") + ThemePage.entries.map { it to it.title }
        scopes.forEachIndexed { index, (scopePage, label) ->
            val selected = selectedScope == scopePage
            val chip = ui.chip(label, active = selected) {
                selectedScope = scopePage
                render(0, scrollView)
            }
            scopeRow.addView(chip, LinearLayout.LayoutParams(-2, ui.dp(36)).apply {
                if (index < scopes.lastIndex) marginEnd = ui.dp(8)
            })
        }
        scopeScroll.addView(scopeRow)
        body.addView(scopeScroll, ui.full())

        val headerTitle = if (activeScope == null) "Общая тема" else "Тема: ${activeScope.title}"
        val footerText = if (activeScope == null) {
            "Эта тема применяется ко всем страницам, где не задан собственный выбор. На главной и в плеере фон ярче, а на поиске, коллекции и в списках — спокойнее."
        } else {
            "Настройки действуют только для раздела «${activeScope.title}» и не меняют остальные страницы."
        }

        body.addView(SettingsGroup(ui, headerTitle, footerText).apply {
            if (activeScope != null) {
                val cfg = state.configFor(activeScope)
                val inheriting = cfg.skinOverride == null
                add(lineView().apply {
                    background = ui.touch()
                    addView(ui.column().apply {
                        addView(ui.line("Как общая (${state.globalSkin.title})", 16, ui.palette.text, bold = inheriting))
                        addView(ui.space(2))
                        addView(ui.line("Следовать общему выбору темы", 13, ui.palette.muted))
                    }, ui.weight())
                    if (inheriting) {
                        addView(IconView(activity, Symbol.CHECK, ui.palette.accentText).apply { iconSize = 18 },
                            LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)))
                    }
                    setOnClickListener {
                        applyStateChange { ThemeStore.updatePage(activeScope) { it.copy(skinOverride = null) } }
                        render(savedScrollY, scrollView)
                    }
                    isFocusable = true
                })
            }

            TuneSkin.entries.forEach { skin ->
                val isSelected = if (activeScope == null) {
                    state.globalSkin == skin
                } else {
                    state.configFor(activeScope).skinOverride == skin
                }
                val spec = skinSpec(skin)
                add(lineView().apply {
                    background = ui.touch()
                    val thumb = FrameLayout(activity).apply {
                        background = ui.shape(spec.panelColor, 10)
                        clipToOutline = true
                        if (spec.posterRes != 0) {
                            addView(ImageView(activity).apply {
                                setImageResource(spec.posterRes)
                                scaleType = ImageView.ScaleType.CENTER_CROP
                            }, FrameLayout.LayoutParams(-1, -1))
                        } else {
                            addView(View(activity).apply {
                                background = GradientDrawable(
                                    GradientDrawable.Orientation.TL_BR,
                                    intArrayOf(0xff2c2c2c.toInt(), 0xff0d0d0d.toInt()),
                                )
                            }, FrameLayout.LayoutParams(-1, -1))
                        }
                    }
                    addView(thumb, LinearLayout.LayoutParams(ui.dp(54), ui.dp(38)).apply { marginEnd = ui.dp(12) })
                    addView(ui.column().apply {
                        addView(ui.row().apply {
                            addView(View(activity).apply {
                                background = ui.shape(spec.accentColor, 6)
                            }, LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)).apply { marginEnd = ui.dp(6) })
                            addView(ui.line(skin.title, 16, ui.palette.text, bold = isSelected))
                        })
                        addView(ui.space(2))
                        addView(ui.text(skin.subtitle, 12, ui.palette.muted).apply { maxLines = 2 })
                    }, ui.weight())
                    if (isSelected) {
                        addView(IconView(activity, Symbol.CHECK, ui.palette.accentText).apply { iconSize = 18 },
                            LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)).apply { marginStart = ui.dp(8) })
                    }
                    setOnClickListener {
                        if (activeScope == null) {
                            applyStateChange { ThemeStore.setGlobalSkin(skin) }
                        } else {
                            applyStateChange { ThemeStore.updatePage(activeScope) { it.copy(skinOverride = skin) } }
                        }
                        render(savedScrollY, scrollView)
                    }
                    isFocusable = true
                })
            }
        }.view, ui.full())

        // Параметры настраиваются для выбранной страницы (если выбрана «Общая», показываем параметры «Главной»).
        val editPage = activeScope ?: ThemePage.HOME
        val editCfg = state.configFor(editPage)
        val editResolved = state.resolve(editPage)
        val editLabel = if (activeScope == null) "Параметры главной страницы" else "Параметры · ${editPage.title}"

        body.addView(SettingsGroup(ui, editLabel, "").apply {
            add(percentSlider("Выраженность фона", editCfg.intensity, 100) { value ->
                ThemeStore.updatePage(editPage) { it.copy(intensity = value) }
                refreshPreview()
            })
            add(percentSlider("Затемнение", editCfg.dim, 95) { value ->
                ThemeStore.updatePage(editPage) { it.copy(dim = value) }
                refreshPreview()
            })
            add(percentSlider("Размытие фона", editCfg.blur, 100) { value ->
                ThemeStore.updatePage(editPage) { it.copy(blur = value) }
                refreshPreview()
            })
            add(percentSlider("Глубина параллакса", editCfg.parallax, 100) { value ->
                ThemeStore.updatePage(editPage) { it.copy(parallax = value) }
                refreshPreview()
            })
        }.view, ui.full())

        body.addView(SettingsGroup(ui, "Эффекты", "").apply {
            val particleTitle = editResolved.spec.particlesLabel.ifBlank { "Частицы" }
            val particleSub = editResolved.spec.particlesSubtitle.ifBlank { "Лёгкий многослойный эффект глубины" }
            toggle(particleTitle, editCfg.particles, particleSub) { enabled ->
                ThemeStore.updatePage(editPage) { it.copy(particles = enabled) }
                refreshPreview()
            }
            if (editResolved.spec.hasLiveVideo) {
                toggle("Живой видеофон", editCfg.liveVideo, "Анимированный фон Aquarium (догружается один раз)") { enabled ->
                    ThemeStore.updatePage(editPage) { it.copy(liveVideo = enabled) }
                    if (enabled && !ThemeStore.isAquariumVideoReady(activity)) {
                        ThemeStore.ensureAquariumVideo(activity)
                    }
                    refreshPreview()
                    updateVideoStatus(ThemeStore.aquariumVideoStatus.value)
                }
                val statusRow = lineView().apply {
                    addView(ui.text("Видео темы", 15, ui.palette.text), ui.weight())
                    val statusText = ui.text("", 14, ui.palette.muted)
                    videoStatusLine = statusText
                    addView(statusText)
                    setOnClickListener {
                        if (!ThemeStore.isAquariumVideoReady(activity)) {
                            ThemeStore.ensureAquariumVideo(activity)
                        }
                    }
                }
                add(statusRow)
                updateVideoStatus(ThemeStore.aquariumVideoStatus.value)
            }
            if (editResolved.spec.eyesReactive) {
                toggle("Сияние глаз под музыку", editCfg.reactive, "Пульсация глаз и луны во время воспроизведения") { enabled ->
                    ThemeStore.updatePage(editPage) { it.copy(reactive = enabled) }
                    refreshPreview()
                }
            }
            if (editPage == ThemePage.PLAYER) {
                toggle("Поверх видеообложки", editCfg.overrideVideoCover, "Показывать фон темы даже когда у трека есть видеообложка") { enabled ->
                    ThemeStore.updatePage(ThemePage.PLAYER) { it.copy(overrideVideoCover = enabled) }
                    refreshPreview()
                }
            }
        }.view, ui.full())

        val destructive = if (ui.palette.light) 0xffba2828.toInt() else 0xffff6861.toInt()
        body.addView(SettingsGroup(ui, "", "").apply {
            if (activeScope != null) {
                line("Сбросить страницу «${activeScope.title}»", color = ui.palette.accentText) {
                    applyStateChange { ThemeStore.resetPage(activeScope) }
                    render(savedScrollY, scrollView)
                }
            }
            line("Сбросить все настройки тем", color = destructive) {
                applyStateChange { ThemeStore.resetAll() }
                render(savedScrollY, scrollView)
            }
        }.view, ui.full())

        if (savedScrollY > 0 && scrollView is android.widget.ScrollView) {
            scrollView.post { scrollView.scrollTo(0, savedScrollY) }
        }
    }

    fun updateVideoStatus(status: ThemeVideoStatus) {
        val label = videoStatusLine ?: return
        label.text = when (status) {
            ThemeVideoStatus.Ready -> "Готово"
            is ThemeVideoStatus.Downloading -> "Скачивается: ${status.progress}%"
            is ThemeVideoStatus.Error -> status.message
            ThemeVideoStatus.Idle -> "Нажмите для загрузки"
        }
        if (status == ThemeVideoStatus.Ready) {
            refreshPreview()
        }
    }

    fun onResume() {
        previewBackdrop?.setActive(true)
    }

    fun onPause() {
        previewBackdrop?.setActive(false)
    }

    fun release() {
        previewBackdrop?.release()
        previewBackdrop = null
        videoStatusLine = null
    }

    private fun refreshPreview() {
        val state = ThemeStore.state.value
        val page = selectedScope ?: ThemePage.HOME
        val resolved = state.resolve(page)
        previewBackdrop?.bind(resolved)
        previewLabel?.text = (selectedScope?.title ?: "Главная · предпросмотр")
        previewSubtitle?.text = resolved.skin.title
    }

    private fun applyStateChange(block: () -> Unit) {
        val beforeBackdrop = ThemeStore.state.value.hasAppBackdrop()
        block()
        val afterBackdrop = ThemeStore.state.value.hasAppBackdrop()
        if (beforeBackdrop != afterBackdrop && (activity.store.preferences.getString("appearance", "system") ?: "system") != "dark") {
            onRecreateNeeded()
        }
    }

    private fun percentSlider(
        title: String,
        value: Float,
        maxPercent: Int,
        onChange: (Float) -> Unit,
    ): View {
        val initial = (value * 100f).roundToInt().coerceIn(0, maxPercent)
        val valueLabel = ui.text("$initial%", 14, ui.palette.muted).apply {
            fontFeatureSettings = "tnum"
        }
        val layers = LayerDrawable(
            arrayOf(
                ui.shape(0x33ffffff, 4),
                ClipDrawable(ui.shape(ui.palette.accent, 4), Gravity.START, ClipDrawable.HORIZONTAL),
            )
        ).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            val h = ui.dp(5)
            setLayerHeight(0, h)
            setLayerHeight(1, h)
            setLayerGravity(0, Gravity.CENTER_VERTICAL)
            setLayerGravity(1, Gravity.CENTER_VERTICAL)
        }
        val bar = SeekBar(activity).apply {
            max = maxPercent
            progress = initial
            progressDrawable = layers
            thumb = ShapeDrawable().apply {
                intrinsicWidth = ui.dp(18)
                intrinsicHeight = ui.dp(18)
                paint.color = Color.WHITE
            }
            splitTrack = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    valueLabel.text = "$progress%"
                    onChange(progress / 100f)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        return ui.column().apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(10))
            addView(ui.row().apply {
                addView(ui.text(title, 15, ui.palette.text), ui.weight())
                addView(valueLabel)
            }, ui.full())
            addView(ui.space(4))
            addView(bar, ui.full(28))
        }
    }
}
