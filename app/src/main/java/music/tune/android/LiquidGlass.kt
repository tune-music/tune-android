package music.tune.android

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

internal class TuneGlassTabBar(
    context: Context,
    private val ui: TuneUi,
) : FrameLayout(context) {

    private class Holder(
        val root: LinearLayout,
        val icon: IconView,
        val label: TextView,
    )

    var selectedTintColor: Int = ui.palette.accentText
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

    private val light = ui.palette.light
    private val barPaddingPx = ui.dp(4)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val overshoot = OvershootInterpolator(0.9f)

    private val indicator = View(context).apply {
        background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(if (light) 0x18000000 else 0x28ffffff)
            setStroke(ui.dp(1).coerceAtLeast(1), if (light) 0x1c000000 else 0x2effffff)
        }
        visibility = GONE
    }

    private val tabsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(barPaddingPx, barPaddingPx, barPaddingPx, barPaddingPx)
    }

    private val holders = mutableListOf<Holder>()
    private var downX = 0f
    private var downTab = -1
    private var dragging = false
    private var settleAnimator: ValueAnimator? = null

    init {
        background = ui.glassSurface(29, panel = true)
        clipChildren = false
        clipToPadding = false
        setPadding(0, 0, 0, 0)
        addView(indicator, LayoutParams(0, 0, Gravity.TOP or Gravity.START))
        addView(tabsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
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
                setPadding(ui.dp(2), ui.dp(7), ui.dp(2), ui.dp(7))
                addView(icon, LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)))
                addView(View(context), LinearLayout.LayoutParams(1, ui.dp(2)))
                addView(label, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            }
            holders += Holder(column, icon, label)
            tabsRow.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        selected = 0
        updateTabStyles()
        indicator.visibility = if (holders.isEmpty()) GONE else VISIBLE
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
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!dragging && settleAnimator?.isRunning != true) {
            syncIndicator()
        }
    }

    override fun onDetachedFromWindow() {
        settleAnimator?.cancel()
        settleAnimator = null
        super.onDetachedFromWindow()
    }

    private fun tabLeft(index: Int): Float? {
        val tab = holders.getOrNull(index)?.root ?: return null
        if (tab.width <= 0 || tab.height <= 0) return null
        return (tabsRow.left + tab.left).toFloat()
    }

    private fun syncIndicator() {
        val tab = holders.getOrNull(selected)?.root
        if (tab == null || tab.width <= 0 || tab.height <= 0) {
            indicator.visibility = GONE
            return
        }
        val lp = indicator.layoutParams as LayoutParams
        if (lp.width != tab.width || lp.height != tab.height) {
            lp.width = tab.width
            lp.height = tab.height
            indicator.layoutParams = lp
        }
        indicator.translationX = (tabsRow.left + tab.left).toFloat()
        indicator.translationY = (tabsRow.top + tab.top).toFloat()
        indicator.visibility = VISIBLE
    }

    private fun selectTab(index: Int, animate: Boolean, notify: Boolean) {
        if (holders.isEmpty()) return
        val clamped = index.coerceIn(0, holders.lastIndex)
        val changed = clamped != selected
        selected = clamped
        if (changed) updateTabStyles()
        if (animate && width > 0 && height > 0) {
            animateIndicatorTo(clamped)
        } else {
            settleAnimator?.cancel()
            syncIndicator()
        }
        if (changed && notify) onTabSelected?.invoke(clamped)
    }

    private fun animateIndicatorTo(index: Int) {
        val tab = holders.getOrNull(index)?.root ?: return
        if (tab.width <= 0 || tab.height <= 0) return
        val lp = indicator.layoutParams as LayoutParams
        if (lp.width != tab.width || lp.height != tab.height) {
            lp.width = tab.width
            lp.height = tab.height
            indicator.layoutParams = lp
        }
        indicator.visibility = VISIBLE
        indicator.translationY = (tabsRow.top + tab.top).toFloat()

        val startX = indicator.translationX
        val targetX = (tabsRow.left + tab.left).toFloat()
        val dist = targetX - startX
        if (abs(dist) < 0.5f) {
            syncIndicator()
            return
        }
        settleAnimator?.cancel()
        val minX = barPaddingPx.toFloat()
        val maxX = (width - barPaddingPx - tab.width).toFloat().coerceAtLeast(minX)
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 190
            interpolator = overshoot
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                indicator.translationX = (startX + dist * f).coerceIn(minX, maxX)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) { canceled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!canceled) syncIndicator()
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
                if (!dragging && abs(event.x - downX) > touchSlop) {
                    dragging = true
                    settleAnimator?.cancel()
                }
                if (dragging) dragIndicatorTo(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    val nearest = nearestTabIndex()
                    if (nearest == selected) animateIndicatorTo(nearest)
                    else selectTab(nearest, animate = true, notify = true)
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
                animateIndicatorTo(selected)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun dragIndicatorTo(x: Float) {
        val w = indicator.width.toFloat()
        if (w <= 0f || width <= 0) return
        val minX = barPaddingPx.toFloat()
        val maxX = (width - barPaddingPx - w).coerceAtLeast(minX)
        indicator.visibility = VISIBLE
        indicator.translationX = (x - w / 2f).coerceIn(minX, maxX)
    }

    private fun nearestTabIndex(): Int {
        val centerX = indicator.translationX + indicator.width / 2f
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

internal class TuneGlassSegmentControl(
    context: Context,
    private val ui: TuneUi,
) : FrameLayout(context) {

    var onSelected: ((Int) -> Unit)? = null

    private var selected = 0
    var selectedIndex: Int
        get() = selected
        set(value) = selectSegment(value, animate = true, notify = true)

    private val light = ui.palette.light
    private val barPaddingPx = ui.dp(3)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val overshoot = OvershootInterpolator(0.9f)
    private val activeTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val indicator = View(context).apply {
        background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(if (light) 0xeeffffff.toInt() else 0x36ffffff)
            setStroke(ui.dp(1).coerceAtLeast(1), if (light) 0x24000000 else 0x42ffffff)
        }
        visibility = GONE
    }

    private val tabsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(barPaddingPx, barPaddingPx, barPaddingPx, barPaddingPx)
    }

    private val itemViews = mutableListOf<TextView>()
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var settleAnimator: ValueAnimator? = null

    init {
        background = ui.glassSurface(20, panel = true)
        clipChildren = false
        clipToPadding = false
        setPadding(0, 0, 0, 0)
        addView(indicator, LayoutParams(0, 0, Gravity.TOP or Gravity.START))
        addView(tabsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun setItems(labels: List<String>) {
        tabsRow.removeAllViews()
        itemViews.clear()
        labels.forEach { title ->
            val label = TextView(context).apply {
                text = title
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                gravity = Gravity.CENTER
                contentDescription = title
            }
            itemViews += label
            tabsRow.addView(label, LinearLayout.LayoutParams(0, ui.dp(34), 1f))
        }
        selected = 0
        updateLabels()
        indicator.visibility = if (itemViews.isEmpty()) GONE else VISIBLE
        requestLayout()
    }

    fun setSelectedQuietly(index: Int) {
        if (index == selected && (dragging || settleAnimator?.isRunning == true)) return
        selectSegment(index, animate = true, notify = false)
    }

    private fun updateLabels() {
        val normalColor = if (light) 0x99000000.toInt() else 0xb8ffffff.toInt()
        itemViews.forEachIndexed { index, label ->
            val active = index == selected
            label.setTextColor(if (active) ui.palette.text else normalColor)
            label.typeface = if (active) activeTypeface else Typeface.DEFAULT
            label.isSelected = active
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!dragging && settleAnimator?.isRunning != true) {
            syncIndicator()
        }
    }

    override fun onDetachedFromWindow() {
        post {
            if (!isAttachedToWindow) {
                settleAnimator?.cancel()
                settleAnimator = null
            }
        }
        super.onDetachedFromWindow()
    }

    private fun syncIndicator() {
        val item = itemViews.getOrNull(selected)
        if (item == null || item.width <= 0 || item.height <= 0) {
            indicator.visibility = GONE
            return
        }
        val lp = indicator.layoutParams as LayoutParams
        if (lp.width != item.width || lp.height != item.height) {
            lp.width = item.width
            lp.height = item.height
            indicator.layoutParams = lp
        }
        indicator.translationX = (tabsRow.left + item.left).toFloat()
        indicator.translationY = (tabsRow.top + item.top).toFloat()
        indicator.visibility = VISIBLE
    }

    private fun selectSegment(index: Int, animate: Boolean, notify: Boolean) {
        if (itemViews.isEmpty()) return
        val clamped = index.coerceIn(0, itemViews.lastIndex)
        val changed = clamped != selected
        selected = clamped
        if (changed) updateLabels()
        if (animate && width > 0 && height > 0) {
            animateIndicatorTo(clamped)
        } else {
            settleAnimator?.cancel()
            syncIndicator()
        }
        if (changed && notify) onSelected?.invoke(clamped)
    }

    private fun animateIndicatorTo(index: Int) {
        val item = itemViews.getOrNull(index) ?: return
        if (item.width <= 0 || item.height <= 0) return
        val lp = indicator.layoutParams as LayoutParams
        if (lp.width != item.width || lp.height != item.height) {
            lp.width = item.width
            lp.height = item.height
            indicator.layoutParams = lp
        }
        indicator.visibility = VISIBLE
        indicator.translationY = (tabsRow.top + item.top).toFloat()

        val startX = indicator.translationX
        val targetX = (tabsRow.left + item.left).toFloat()
        val dist = targetX - startX
        if (abs(dist) < 0.5f) {
            syncIndicator()
            return
        }
        settleAnimator?.cancel()
        val minX = barPaddingPx.toFloat()
        val maxX = (width - barPaddingPx - item.width).toFloat().coerceAtLeast(minX)
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            interpolator = overshoot
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                indicator.translationX = (startX + dist * f).coerceIn(minX, maxX)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) { canceled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!canceled) syncIndicator()
                }
            })
            start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (itemViews.isEmpty()) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!dragging && dx > touchSlop && dx > dy) {
                    dragging = true
                    settleAnimator?.cancel()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) dragIndicatorTo(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (dragging) {
                    dragging = false
                    val nearest = nearestIndex()
                    if (nearest == selected) animateIndicatorTo(nearest)
                    else selectSegment(nearest, animate = true, notify = true)
                } else {
                    val hit = indexAt(event.x)
                    if (hit != selected) {
                        selectSegment(hit, animate = true, notify = true)
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                dragging = false
                animateIndicatorTo(selected)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun dragIndicatorTo(x: Float) {
        val w = indicator.width.toFloat()
        if (w <= 0f || width <= 0) return
        val minX = barPaddingPx.toFloat()
        val maxX = (width - barPaddingPx - w).coerceAtLeast(minX)
        indicator.visibility = VISIBLE
        indicator.translationX = (x - w * 0.5f).coerceIn(minX, maxX)
    }

    private fun nearestIndex(): Int {
        val centerX = indicator.translationX + indicator.width * 0.5f
        var best = selected
        var bestDist = Float.MAX_VALUE
        itemViews.forEachIndexed { index, item ->
            val itemCenter = tabsRow.left + item.left + item.width * 0.5f
            val dist = abs(itemCenter - centerX)
            if (dist < bestDist) {
                bestDist = dist
                best = index
            }
        }
        return best
    }

    private fun indexAt(x: Float): Int {
        val local = x - tabsRow.left
        itemViews.forEachIndexed { index, item ->
            if (local < item.right) return index
        }
        return itemViews.lastIndex.coerceAtLeast(0)
    }
}
