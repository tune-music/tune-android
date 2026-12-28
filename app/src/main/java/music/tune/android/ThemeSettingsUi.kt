package music.tune.android

import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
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
    private var scopeScrollX = 0
    private var previewBackdrop: ThemeBackdropView? = null
    private var videoStatusLine: TextView? = null

    private fun currentScrollY(scrollView: View?): Int = (scrollView as? android.widget.ScrollView)?.scrollY ?: 0

    fun render(savedScrollY: Int, scrollView: View?) {
        previewBackdrop?.release()
        previewBackdrop = null
        videoStatusLine = null
        body.removeAllViews()

        val state = ThemeStore.state.value
        val activeScope = selectedScope
        val previewPage = activeScope ?: ThemePage.HOME
        val previewResolved = state.resolve(previewPage)

        // Вертикальный макет экрана телефона с живым многослойным параллаксом.
        val phoneWrap = ui.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(4))
        }
        val phoneBezel = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                setColor(0xff0b0b0e.toInt())
                cornerRadius = ui.dp(28).toFloat()
                setStroke(ui.dp(3), 0xff303036.toInt())
            }
            setPadding(ui.dp(5), ui.dp(5), ui.dp(5), ui.dp(5))
            elevation = ui.dp(10).toFloat()
        }
        val phoneScreen = FrameLayout(activity).apply {
            background = ui.shape(if (previewResolved.active) previewResolved.spec.dimColor else ui.palette.background, 23)
            clipToOutline = true
        }
        val backdrop = ThemeBackdropView(activity, playbackMotion).apply {
            bind(previewResolved)
            setPlaying(activity.controller?.isPlaying == true)
        }
        previewBackdrop = backdrop
        phoneScreen.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        phoneScreen.addView(buildPhoneMockupContent(previewPage, previewResolved), FrameLayout.LayoutParams(-1, -1))

        // Dynamic Island / верхняя чёлка.
        phoneScreen.addView(View(activity).apply {
            background = ui.shape(Color.BLACK, 10)
        }, FrameLayout.LayoutParams(ui.dp(44), ui.dp(11), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = ui.dp(6)
        })
        // Нижний индикатор жеста домой.
        phoneScreen.addView(View(activity).apply {
            background = ui.shape(if (previewResolved.active) 0x88ffffff.toInt() else 0x55888888, 3)
        }, FrameLayout.LayoutParams(ui.dp(56), ui.dp(3), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = ui.dp(5)
        })

        phoneBezel.addView(phoneScreen, FrameLayout.LayoutParams(-1, -1))
        phoneWrap.addView(phoneBezel, LinearLayout.LayoutParams(ui.dp(172), ui.dp(346)))
        phoneWrap.addView(ui.line(
            "${previewPage.title} · ${previewResolved.skin.title}",
            13,
            ui.palette.text,
            bold = true,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(10), 0, ui.dp(2))
        })
        phoneWrap.addView(ui.line(
            "Наклоняйте телефон — параллакс работает вживую",
            12,
            ui.palette.muted,
        ).apply {
            gravity = Gravity.CENTER
        })
        body.addView(phoneWrap, ui.full())

        // Переключатель области: общая тема или конкретная страница.
        val scopeScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(4))
            clipToPadding = false
            setOnScrollChangeListener { _, scrollX, _, _, _ ->
                scopeScrollX = scrollX
            }
        }
        val scopeRow = ui.row()
        val scopes: List<Pair<ThemePage?, String>> = listOf(null to "Общая") + ThemePage.entries.map { it to it.title }
        scopes.forEachIndexed { index, (scopePage, label) ->
            val selected = selectedScope == scopePage
            val chip = ui.chip(label, active = selected) {
                scopeScrollX = scopeScroll.scrollX
                selectedScope = scopePage
                render(currentScrollY(scrollView), scrollView)
            }
            scopeRow.addView(chip, LinearLayout.LayoutParams(-2, ui.dp(36)).apply {
                if (index < scopes.lastIndex) marginEnd = ui.dp(8)
            })
        }
        scopeScroll.addView(scopeRow)
        if (scopeScrollX > 0) {
            val targetX = scopeScrollX
            scopeScroll.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (scopeScroll.viewTreeObserver.isAlive) {
                        scopeScroll.viewTreeObserver.removeOnPreDrawListener(this)
                    }
                    scopeScroll.scrollTo(targetX, 0)
                    return true
                }
            })
        }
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
                        scopeScrollX = scopeScroll.scrollX
                        applyStateChange { ThemeStore.updatePage(activeScope) { it.copy(skinOverride = null) } }
                        render(currentScrollY(scrollView), scrollView)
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
                        }
                        if (spec.foregroundRes != 0) {
                            addView(ImageView(activity).apply {
                                setImageResource(spec.foregroundRes)
                                scaleType = ImageView.ScaleType.CENTER_CROP
                            }, FrameLayout.LayoutParams(-1, -1))
                        }
                        if (spec.posterRes == 0) {
                            addView(View(activity).apply {
                                background = GradientDrawable(
                                    GradientDrawable.Orientation.TL_BR,
                                    intArrayOf(0xff2c2c2c.toInt(), 0xff0d0d0d.toInt()),
                                )
                            }, FrameLayout.LayoutParams(-1, -1))
                        }
                    }
                    addView(thumb, LinearLayout.LayoutParams(ui.dp(36), ui.dp(54)).apply { marginEnd = ui.dp(12) })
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
                        scopeScrollX = scopeScroll.scrollX
                        if (activeScope == null) {
                            applyStateChange { ThemeStore.setGlobalSkin(skin) }
                        } else {
                            applyStateChange { ThemeStore.updatePage(activeScope) { it.copy(skinOverride = skin) } }
                        }
                        render(currentScrollY(scrollView), scrollView)
                    }
                    isFocusable = true
                })
            }
        }.view, ui.full())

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
            add(percentSlider("Размытие фона", editCfg.blur, 100, debounceMs = 120L) { value ->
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
                toggle("Сияние глаз под музыку", editCfg.reactive, "Пульсация глаз во время воспроизведения") { enabled ->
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
                    scopeScrollX = scopeScroll.scrollX
                    applyStateChange { ThemeStore.resetPage(activeScope) }
                    render(currentScrollY(scrollView), scrollView)
                }
            }
            line("Сбросить все настройки тем", color = destructive) {
                scopeScrollX = scopeScroll.scrollX
                applyStateChange { ThemeStore.resetAll() }
                render(currentScrollY(scrollView), scrollView)
            }
        }.view, ui.full())

        if (savedScrollY > 0 && scrollView is android.widget.ScrollView) {
            scrollView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (scrollView.viewTreeObserver.isAlive) {
                        scrollView.viewTreeObserver.removeOnPreDrawListener(this)
                    }
                    scrollView.scrollTo(0, savedScrollY)
                    return true
                }
            })
        }
    }

    private fun buildPhoneMockupContent(page: ThemePage, resolved: ResolvedPageTheme): View {
        val textColor = if (resolved.active) Color.WHITE else ui.palette.text
        val mutedColor = if (resolved.active) 0xb5ffffff.toInt() else ui.palette.muted
        val cardColor = if (resolved.active) {
            ColorUtils.setAlphaComponent(resolved.spec.panelColor, 168)
        } else {
            ColorUtils.setAlphaComponent(ui.palette.panel, 225)
        }
        val accent = if (resolved.active) resolved.spec.accentColor else ui.palette.accent

        fun miniCard(hDp: Int, radiusDp: Int = 8, color: Int = cardColor) = View(activity).apply {
            background = ui.shape(color, radiusDp)
            layoutParams = LinearLayout.LayoutParams(-1, ui.dp(hDp))
        }

        fun miniTabBar() = ui.row().apply {
            background = ui.shape(if (resolved.active) 0xaa090b10.toInt() else 0xcc1a1a1d.toInt(), 12)
            setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
            val icons = listOf(Symbol.HOME, Symbol.SEARCH, Symbol.HEART_FILLED)
            val activeIdx = when (page) { ThemePage.SEARCH -> 1; ThemePage.LIBRARY -> 2; else -> 0 }
            icons.forEachIndexed { idx, sym ->
                addView(IconView(activity, sym, if (idx == activeIdx) accent else 0x88ffffff.toInt()).apply {
                    iconSize = 11
                }, LinearLayout.LayoutParams(0, ui.dp(16), 1f))
            }
        }

        return ui.column().apply {
            setPadding(ui.dp(11), ui.dp(26), ui.dp(11), ui.dp(13))
            when (page) {
                ThemePage.HOME -> {
                    addView(ui.row().apply {
                        addView(View(activity).apply { background = ui.shape(cardColor, 10) },
                            LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)))
                        addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
                        addView(View(activity).apply { background = ui.shape(cardColor, 10) },
                            LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)))
                    })
                    addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))
                    addView(ui.column().apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        addView(
                            ui.line("Моя волна", 13, textColor, bold = true).apply { gravity = Gravity.CENTER },
                            LinearLayout.LayoutParams(-2, -2),
                        )
                        addView(ui.space(6))
                        addView(ui.row().apply {
                            gravity = Gravity.CENTER
                            background = ui.shape(accent, 14)
                            setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4))
                            addView(ui.line("Слушать", 9, Color.BLACK, bold = true))
                        }, LinearLayout.LayoutParams(-2, -2))
                    }, ui.full())
                    addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))
                    addView(ui.row().apply {
                        addView(miniCard(46, 9).apply { layoutParams = LinearLayout.LayoutParams(0, ui.dp(46), 1f).apply { marginEnd = ui.dp(6) } })
                        addView(miniCard(46, 9).apply { layoutParams = LinearLayout.LayoutParams(0, ui.dp(46), 1f) })
                    }, ui.full())
                    addView(ui.space(8))
                    addView(miniCard(22, 9))
                    addView(ui.space(5))
                    addView(miniTabBar(), ui.full(22))
                }
                ThemePage.SEARCH -> {
                    addView(ui.row().apply {
                        background = ui.shape(cardColor, 10)
                        setPadding(ui.dp(8), ui.dp(5), ui.dp(8), ui.dp(5))
                        addView(IconView(activity, Symbol.SEARCH, mutedColor).apply { iconSize = 10 },
                            LinearLayout.LayoutParams(ui.dp(12), ui.dp(12)).apply { marginEnd = ui.dp(4) })
                        addView(ui.line("Поиск", 9, mutedColor))
                    }, ui.full())
                    addView(ui.space(10))
                    repeat(2) {
                        addView(ui.row().apply {
                            addView(miniCard(50, 9).apply { layoutParams = LinearLayout.LayoutParams(0, ui.dp(50), 1f).apply { marginEnd = ui.dp(6) } })
                            addView(miniCard(50, 9).apply { layoutParams = LinearLayout.LayoutParams(0, ui.dp(50), 1f) })
                        }, ui.full().apply { bottomMargin = ui.dp(6) })
                    }
                    addView(miniCard(28, 8).apply { layoutParams = LinearLayout.LayoutParams(-1, ui.dp(28)) })
                    addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))
                    addView(miniTabBar(), ui.full(22))
                }
                ThemePage.LIBRARY -> {
                    addView(ui.line("Коллекция", 13, textColor, bold = true))
                    addView(ui.space(8))
                    addView(miniCard(42, 10, ColorUtils.setAlphaComponent(accent, 195)))
                    addView(ui.space(8))
                    repeat(4) {
                        addView(ui.row().apply {
                            addView(View(activity).apply { background = ui.shape(cardColor, 5) },
                                LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)).apply { marginEnd = ui.dp(6) })
                            addView(ui.column().apply {
                                addView(View(activity).apply { background = ui.shape(ColorUtils.setAlphaComponent(textColor, 150), 3) },
                                    LinearLayout.LayoutParams(ui.dp(68), ui.dp(6)).apply { bottomMargin = ui.dp(4) })
                                addView(View(activity).apply { background = ui.shape(ColorUtils.setAlphaComponent(mutedColor, 120), 3) },
                                    LinearLayout.LayoutParams(ui.dp(42), ui.dp(4)))
                            }, ui.weight())
                        }, ui.full().apply { bottomMargin = ui.dp(7) })
                    }
                    addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))
                    addView(miniTabBar(), ui.full(22))
                }
                ThemePage.DETAILS -> {
                    addView(ui.row().apply {
                        addView(View(activity).apply { background = ui.shape(cardColor, 9) },
                            LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)))
                    })
                    addView(ui.space(10))
                    addView(ui.column().apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        addView(View(activity).apply { background = ui.shape(cardColor, 12) },
                            LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)))
                        addView(ui.space(6))
                        addView(View(activity).apply { background = ui.shape(accent, 10) },
                            LinearLayout.LayoutParams(ui.dp(58), ui.dp(16)))
                    }, ui.full())
                    addView(ui.space(12))
                    repeat(4) {
                        addView(ui.row().apply {
                            addView(View(activity).apply { background = ui.shape(cardColor, 4) },
                                LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)).apply { marginEnd = ui.dp(6) })
                            addView(ui.column().apply {
                                addView(View(activity).apply { background = ui.shape(ColorUtils.setAlphaComponent(textColor, 150), 3) },
                                    LinearLayout.LayoutParams(ui.dp(72), ui.dp(5)).apply { bottomMargin = ui.dp(3) })
                                addView(View(activity).apply { background = ui.shape(ColorUtils.setAlphaComponent(mutedColor, 110), 3) },
                                    LinearLayout.LayoutParams(ui.dp(46), ui.dp(4)))
                            }, ui.weight())
                        }, ui.full().apply { bottomMargin = ui.dp(8) })
                    }
                }
                ThemePage.PLAYER -> {
                    addView(ui.row().apply {
                        addView(View(activity).apply { background = ui.shape(cardColor, 8) },
                            LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)))
                        addView(ui.line("ИГРАЕТ", 7, mutedColor, bold = true).apply { gravity = Gravity.CENTER }, ui.weight())
                        addView(View(activity).apply { background = ui.shape(cardColor, 8) },
                            LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)))
                    })
                    addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))
                    addView(View(activity).apply {
                        background = ui.shape(ColorUtils.setAlphaComponent(cardColor, 190), 14)
                    }, LinearLayout.LayoutParams(ui.dp(114), ui.dp(114)).apply { gravity = Gravity.CENTER_HORIZONTAL })
                    addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))
                    addView(View(activity).apply { background = ui.shape(ColorUtils.setAlphaComponent(textColor, 210), 3) },
                        LinearLayout.LayoutParams(ui.dp(84), ui.dp(7)).apply { bottomMargin = ui.dp(5) })
                    addView(View(activity).apply { background = ui.shape(ColorUtils.setAlphaComponent(mutedColor, 160), 3) },
                        LinearLayout.LayoutParams(ui.dp(52), ui.dp(5)).apply { bottomMargin = ui.dp(11) })
                    addView(View(activity).apply { background = ui.shape(0x44ffffff, 2) },
                        LinearLayout.LayoutParams(-1, ui.dp(3)).apply { bottomMargin = ui.dp(12) })
                    addView(ui.row().apply {
                        gravity = Gravity.CENTER
                        addView(View(activity).apply { background = ui.shape(0x55ffffff, 7) },
                            LinearLayout.LayoutParams(ui.dp(12), ui.dp(12)).apply { marginEnd = ui.dp(16) })
                        addView(View(activity).apply { background = ui.shape(Color.WHITE, 15) },
                            LinearLayout.LayoutParams(ui.dp(28), ui.dp(28)).apply { marginEnd = ui.dp(16) })
                        addView(View(activity).apply { background = ui.shape(0x55ffffff, 7) },
                            LinearLayout.LayoutParams(ui.dp(12), ui.dp(12)))
                    }, ui.full())
                    addView(ui.space(6))
                }
            }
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
        debounceMs: Long = 0L,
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
        var pendingCommit: Runnable? = null
        val bar = SeekBar(activity).apply {
            max = maxPercent
            progress = initial
            progressDrawable = layers
            thumb = ui.shape(Color.WHITE, 10).apply { setSize(ui.dp(20), ui.dp(20)) }
            thumbOffset = ui.dp(10)
            splitTrack = false
            setPadding(ui.dp(11), 0, ui.dp(11), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    valueLabel.text = "$progress%"
                    if (debounceMs <= 0L) {
                        onChange(progress / 100f)
                    } else {
                        pendingCommit?.let { seekBar.removeCallbacks(it) }
                        val next = Runnable {
                            pendingCommit = null
                            onChange(progress / 100f)
                        }
                        pendingCommit = next
                        seekBar.postDelayed(next, debounceMs)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    if (debounceMs > 0L) {
                        pendingCommit?.let { seekBar.removeCallbacks(it) }
                        pendingCommit = null
                        onChange(seekBar.progress / 100f)
                    }
                }
            })
        }
        return ui.column().apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(10))
            addView(ui.row().apply {
                addView(ui.text(title, 15, ui.palette.text), ui.weight())
                addView(valueLabel)
            }, ui.full())
            addView(ui.space(4))
            addView(bar, ui.full(32))
        }
    }
}
