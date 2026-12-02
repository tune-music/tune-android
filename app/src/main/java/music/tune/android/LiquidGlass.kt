package music.tune.android

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.example.liquidglass.GlassMaterial
import com.example.liquidglass.LiquidGlassView
import kotlin.math.abs

internal enum class GlassKind {
    DOCK_BAR,
    MINI_PLAYER,
    PILL_BUTTON,
    CIRCLE_BUTTON,
    SEARCH_PILL,
    TOAST,
}

internal fun LiquidGlassView.applyTuneGlass(
    ui: TuneUi,
    kind: GlassKind,
    backdrop: View? = null,
    dynamic: Boolean = false,
    tintColor: Int? = null,
    tintAlpha: Float = 0f,
    darkOverride: Boolean? = null,
) {
    val light = !(darkOverride ?: !ui.palette.light)
    val density = resources.displayMetrics.density
    fun dpF(v: Float) = v * density

    if (backdrop != null) backdropSource = backdrop
    enableDynamicBackground = dynamic
    enableSensorHighlight = false
    adaptiveLensScale = true
    enableEdgeHighlight = true
    enableShadow = false
    collectFrameStats = false
    enableAdaptiveTint = false
    overLight = light

    when (kind) {
        GlassKind.DOCK_BAR -> {
            cornerRadius = 999f
            material = GlassMaterial.CLEAR
            refractionHeight = dpF(48f)
            bevelWidth = dpF(20f)
            refractionFalloff = 1.6f
            dispersionStrength = 0.16f
            blurAmount = 0.022f
            saturation = 150f
            enablePressEffect = false
            setGlassTint(if (light) Color.WHITE else 0xff121212.toInt(), if (light) 0.22f else 0.18f)
        }
        GlassKind.MINI_PLAYER -> {
            cornerRadius = dpF(22f)
            material = GlassMaterial.CLEAR
            refractionHeight = dpF(48f)
            bevelWidth = dpF(20f)
            refractionFalloff = 1.6f
            dispersionStrength = 0.16f
            blurAmount = 0.026f
            saturation = 155f
            enablePressEffect = false
            setGlassTint(0xff161616.toInt(), 0.30f)
        }
        GlassKind.PILL_BUTTON -> {
            cornerRadius = 999f
            material = GlassMaterial.CLEAR
            refractionHeight = dpF(44f)
            bevelWidth = dpF(18f)
            refractionFalloff = 1.6f
            dispersionStrength = 0.18f
            blurAmount = 0.016f
            saturation = 150f
            enablePressEffect = true
            pressScale = 0.95f
            setGlassTint(if (light) Color.WHITE else 0xff181818.toInt(), if (light) 0.18f else 0.12f)
        }
        GlassKind.CIRCLE_BUTTON -> {
            cornerRadius = 999f
            material = GlassMaterial.CLEAR
            refractionHeight = dpF(38f)
            bevelWidth = dpF(16f)
            refractionFalloff = 1.5f
            dispersionStrength = 0.20f
            blurAmount = 0.012f
            saturation = 155f
            enablePressEffect = true
            pressScale = 0.92f
            setGlassTint(if (light) Color.WHITE else 0xff181818.toInt(), if (light) 0.18f else 0.10f)
        }
        GlassKind.SEARCH_PILL -> {
            cornerRadius = 999f
            material = GlassMaterial.CLEAR
            refractionHeight = dpF(44f)
            bevelWidth = dpF(18f)
            refractionFalloff = 1.6f
            dispersionStrength = 0.16f
            blurAmount = 0.024f
            saturation = 145f
            enablePressEffect = false
            setGlassTint(if (light) Color.WHITE else 0xff161616.toInt(), if (light) 0.28f else 0.22f)
        }
        GlassKind.TOAST -> {
            cornerRadius = 999f
            material = GlassMaterial.REGULAR
            refractionHeight = dpF(40f)
            bevelWidth = dpF(16f)
            refractionFalloff = 1.6f
            dispersionStrength = 0.16f
            blurAmount = 0.026f
            saturation = 145f
            enablePressEffect = false
            isClickable = false
            isFocusable = false
            setGlassTint(if (light) Color.WHITE else 0xff181818.toInt(), if (light) 0.40f else 0.34f)
        }
    }

    if (tintColor != null && tintAlpha > 0f) {
        setGlassTint(tintColor, tintAlpha)
    }
}

internal fun TuneUi.glassContainer(
    kind: GlassKind,
    backdrop: View? = null,
    dynamic: Boolean = false,
    tintColor: Int? = null,
    tintAlpha: Float = 0f,
    darkOverride: Boolean? = null,
): LiquidGlassView = LiquidGlassView(context).apply {
    applyTuneGlass(this@glassContainer, kind, backdrop, dynamic, tintColor, tintAlpha, darkOverride)
}

internal class TuneGlassTabBar(
    context: Context,
    private val light: Boolean,
) : LiquidGlassView(context) {

    private class Holder(
        val root: LinearLayout,
        val icon: IconView,
        val label: TextView,
    )

    var selectedTintColor: Int = if (light) 0xffb88000.toInt() else 0xfffacc15.toInt()
        set(value) {
            if (field != value) {
                field = value
                updateTabStyles()
            }
        }

    var onTabSelected: ((Int) -> Unit)? = null
    var onTabReselected: ((Int) -> Unit)? = null

    private var selected = 0
    var selectedIndex: Int
        get() = selected
        set(value) = selectTab(value, animate = true, notify = true)

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + .5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private val barPaddingPx = dp(4)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val overshoot = OvershootInterpolator(0.9f)

    private val restPill = View(context).apply {
        background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(if (light) 0x16000000 else 0x24ffffff)
            setStroke(dp(1).coerceAtLeast(1), if (light) 0x18000000 else 0x24ffffff)
        }
        visibility = GONE
    }

    private val tabsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(barPaddingPx, barPaddingPx, barPaddingPx, barPaddingPx)
    }

    private val dragLens: LiquidGlassView? = if (Build.VERSION.SDK_INT >= 33) {
        LiquidGlassView(context).apply {
            enablePressEffect = false
            enableBackdropBlur = false
            enableDynamicBackground = false
            enableSensorHighlight = false
            enableAdaptiveTint = false
            adaptiveLensScale = false
            enableEdgeHighlight = true
            enableShadow = false
            collectFrameStats = false
            overLight = light
            material = GlassMaterial.CLEAR
            cornerRadius = 999f
            refractionHeight = dpF(14f)
            bevelWidth = dpF(10f)
            refractionFalloff = 2.2f
            dispersionStrength = 0.14f
            saturation = 135f
            setGlassTint(Color.WHITE, if (light) 0.10f else 0.06f)
            backdropSource = this@TuneGlassTabBar
            visibility = GONE
        }
    } else null

    private val holders = mutableListOf<Holder>()
    private val lensRect = RectF()
    private var currentLensRect = RectF()
    private var downX = 0f
    private var downTab = -1
    private var dragging = false
    private var settleAnimator: ValueAnimator? = null

    init {
        clipChildren = false
        clipToPadding = false
        setPadding(0, 0, 0, 0)
        enablePressEffect = false

        addView(restPill, LayoutParams(0, 0, Gravity.TOP or Gravity.START))
        addView(tabsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        dragLens?.let {
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    fun setTabs(items: List<Pair<String, Symbol>>) {
        tabsRow.removeAllViews()
        holders.clear()
        items.forEach { (title, symbol) ->
            val icon = IconView(context, symbol, Color.WHITE).apply { iconSize = 22 }
            val label = TextView(context).apply {
                text = title
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
            }
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = title
                setPadding(dp(2), dp(7), dp(2), dp(7))
                addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(View(context), LinearLayout.LayoutParams(1, dp(2)))
                addView(label, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            }
            holders += Holder(column, icon, label)
            tabsRow.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        selected = 0
        updateTabStyles()
        restPill.visibility = if (holders.isEmpty()) GONE else VISIBLE
        requestLayout()
    }

    fun setSelectedQuietly(index: Int) {
        selectTab(index, animate = true, notify = false)
    }

    private fun updateTabStyles() {
        val normalColor = if (light) 0x99000000.toInt() else 0xc8ffffff.toInt()
        holders.forEachIndexed { index, holder ->
            val active = index == selected
            val color = if (active) selectedTintColor else normalColor
            holder.icon.tint = color
            holder.icon.invalidate()
            holder.label.setTextColor(color)
            holder.root.isSelected = active
        }
        if (dragLens?.visibility == VISIBLE) dragLens.invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!dragging && settleAnimator?.isRunning != true) {
            syncRestPill()
        }
    }

    override fun onDetachedFromWindow() {
        settleAnimator?.cancel()
        settleAnimator = null
        super.onDetachedFromWindow()
    }

    private fun tabRect(index: Int, out: RectF): Boolean {
        val tab = holders.getOrNull(index)?.root ?: return false
        if (tab.width <= 0 || tab.height <= 0) return false
        val l = (tabsRow.left + tab.left).toFloat()
        val t = (tabsRow.top + tab.top).toFloat()
        out.set(l, t, l + tab.width, t + tab.height)
        return true
    }

    private fun syncRestPill() {
        if (!tabRect(selected, lensRect)) {
            restPill.visibility = GONE
            return
        }
        val w = lensRect.width().toInt().coerceAtLeast(1)
        val h = lensRect.height().toInt().coerceAtLeast(1)
        val lp = restPill.layoutParams as LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            restPill.layoutParams = lp
        }
        restPill.translationX = lensRect.left
        restPill.translationY = lensRect.top
        restPill.alpha = 1f
        restPill.visibility = VISIBLE
    }

    private fun selectTab(index: Int, animate: Boolean, notify: Boolean) {
        if (holders.isEmpty()) return
        val clamped = index.coerceIn(0, holders.lastIndex)
        val changed = clamped != selected
        selected = clamped
        if (changed) updateTabStyles()
        if (animate && width > 0 && height > 0) {
            animateToTab(clamped)
        } else {
            settleAnimator?.cancel()
            hideDragLens()
            syncRestPill()
        }
        if (changed && notify) onTabSelected?.invoke(clamped)
    }

    private fun showDragLens(rect: RectF) {
        val lens = dragLens ?: return
        currentLensRect.set(rect)
        restPill.alpha = 0f
        lens.alpha = 1f
        if (lens.visibility != VISIBLE) lens.visibility = VISIBLE
        lens.setPrimaryShape(currentLensRect, 999f)
        lens.invalidate()
    }

    private fun hideDragLens() {
        val lens = dragLens ?: return
        lens.setPrimaryShape(null)
        lens.visibility = GONE
        lens.alpha = 1f
    }

    private fun animateToTab(index: Int) {
        val target = RectF()
        if (!tabRect(index, target)) return
        settleAnimator?.cancel()

        val lens = dragLens
        if (lens == null) {
            val startX = restPill.translationX
            val dist = target.left - startX
            if (abs(dist) < 0.5f) {
                syncRestPill()
                return
            }
            restPill.visibility = VISIBLE
            restPill.alpha = 1f
            settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260
                interpolator = overshoot
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    val maxX = (width - restPill.width - barPaddingPx).toFloat().coerceAtLeast(barPaddingPx.toFloat())
                    restPill.translationX = (startX + dist * f).coerceIn(barPaddingPx.toFloat(), maxX)
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var canceled = false
                    override fun onAnimationCancel(animation: Animator) { canceled = true }
                    override fun onAnimationEnd(animation: Animator) {
                        if (!canceled) syncRestPill()
                    }
                })
                start()
            }
            return
        }

        val start = if (lens.visibility == VISIBLE && currentLensRect.width() > 0f) {
            RectF(currentLensRect)
        } else {
            RectF(
                restPill.translationX,
                restPill.translationY,
                restPill.translationX + restPill.width.coerceAtLeast(target.width().toInt()),
                restPill.translationY + restPill.height.coerceAtLeast(target.height().toInt()),
            )
        }
        if (abs(start.left - target.left) < 0.5f && abs(start.width() - target.width()) < 0.5f &&
            abs(start.top - target.top) < 0.5f && abs(start.bottom - target.bottom) < 0.5f
        ) {
            hideDragLens()
            syncRestPill()
            return
        }

        showDragLens(start)
        val inset = dpF(1.5f)
        val maxRight = (width - inset).coerceAtLeast(inset + 1f)
        val animRect = RectF()
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280
            interpolator = overshoot
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val l = start.left + (target.left - start.left) * f
                val r = start.right + (target.right - start.right) * f
                val t = start.top + (target.top - start.top) * f
                val b = start.bottom + (target.bottom - start.bottom) * f
                val w = (r - l).coerceAtLeast(1f)
                val clampedL = l.coerceIn(inset, (maxRight - w).coerceAtLeast(inset))
                animRect.set(
                    clampedL,
                    t.coerceAtLeast(inset),
                    (clampedL + w).coerceAtMost(maxRight),
                    b.coerceAtMost((height - inset).coerceAtLeast(inset + 1f)),
                )
                showDragLens(animRect)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) { canceled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!canceled) {
                        syncRestPill()
                        hideDragLens()
                    }
                }
            })
            start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (holders.isEmpty()) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downTab = tabIndexAt(event.x)
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(event.x - downX) > touchSlop && dragLens != null) {
                    dragging = true
                    settleAnimator?.cancel()
                    dragLensAt(event.x)
                } else if (dragging) {
                    dragLensAt(event.x)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    val nearest = nearestTabIndex()
                    if (nearest == selected) {
                        animateToTab(nearest)
                    } else {
                        selectTab(nearest, animate = true, notify = true)
                    }
                } else {
                    val hit = tabIndexAt(event.x)
                    if (hit == selected) {
                        if (downTab == selected) onTabReselected?.invoke(selected)
                    } else {
                        selectTab(hit, animate = true, notify = true)
                    }
                }
                downTab = -1
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                downTab = -1
                animateToTab(selected)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun dragLensAt(x: Float) {
        val base = RectF()
        if (!tabRect(selected, base)) return
        val inset = dpF(1.5f)
        val stretchW = base.width() + dpF(6f)
        val halfW = stretchW / 2f
        val minL = inset
        val maxL = (width - inset - stretchW).coerceAtLeast(minL)
        val l = (x - halfW).coerceIn(minL, maxL)
        val t = inset
        val b = (height - inset).coerceAtLeast(t + 1f)
        showDragLens(RectF(l, t, l + stretchW, b))
    }

    private fun nearestTabIndex(): Int {
        val centerX = currentLensRect.centerX()
        var best = selected
        var bestDist = Float.MAX_VALUE
        holders.forEachIndexed { index, holder ->
            val tabCenter = tabsRow.left + holder.root.left + holder.root.width / 2f
            val dist = abs(tabCenter - centerX)
            if (dist < bestDist) {
                bestDist = dist
                best = index
            }
        }
        return best
    }

    private fun tabIndexAt(x: Float): Int {
        val local = x - tabsRow.left
        holders.forEachIndexed { index, holder ->
            if (local < holder.root.right) return index
        }
        return holders.lastIndex.coerceAtLeast(0)
    }
}
