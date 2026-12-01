package music.tune.android

import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.example.liquidglass.GlassMaterial
import com.example.liquidglass.LiquidGlassTabBar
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
    dynamic: Boolean = true,
    tintColor: Int? = null,
    tintAlpha: Float = 0f,
    darkOverride: Boolean? = null,
) {
    val light = !(darkOverride ?: !ui.palette.light)
    val density = resources.displayMetrics.density
    fun dpF(v: Float) = v * density

    if (backdrop != null) backdropSource = backdrop
    enableDynamicBackground = dynamic
    enableSensorHighlight = true
    enableEdgeHighlight = true
    enableShadow = false
    collectFrameStats = false
    enableAdaptiveTint = false
    overLight = light

    when (kind) {
        GlassKind.DOCK_BAR -> {
            cornerRadius = 999f
            material = GlassMaterial.REGULAR
            refractionHeight = dpF(12f)
            bevelWidth = dpF(22f)
            refractionFalloff = 2f
            dispersionStrength = 0.08f
            blurAmount = 0.06f
            saturation = 135f
            enablePressEffect = false
            setGlassTint(if (light) 0xfffafafa.toInt() else 0xff161616.toInt(), if (light) 0.56f else 0.44f)
        }
        GlassKind.MINI_PLAYER -> {
            cornerRadius = dpF(20f)
            material = GlassMaterial.REGULAR
            refractionHeight = dpF(10f)
            bevelWidth = dpF(20f)
            refractionFalloff = 2f
            dispersionStrength = 0.07f
            blurAmount = 0.065f
            saturation = 130f
            enablePressEffect = false
            setGlassTint(0xff1a1a1a.toInt(), 0.62f)
        }
        GlassKind.PILL_BUTTON -> {
            cornerRadius = 999f
            material = GlassMaterial.REGULAR
            refractionHeight = dpF(10f)
            bevelWidth = dpF(18f)
            refractionFalloff = 2f
            dispersionStrength = 0.08f
            blurAmount = 0.055f
            saturation = 135f
            enablePressEffect = true
            pressScale = 0.95f
            setGlassTint(if (light) Color.WHITE else 0xff1c1c1c.toInt(), if (light) 0.52f else 0.36f)
        }
        GlassKind.CIRCLE_BUTTON -> {
            cornerRadius = 999f
            material = GlassMaterial.CLEAR
            refractionHeight = dpF(8f)
            bevelWidth = dpF(14f)
            refractionFalloff = 2f
            dispersionStrength = 0.07f
            blurAmount = 0.05f
            saturation = 130f
            enablePressEffect = true
            pressScale = 0.92f
            setGlassTint(if (light) Color.WHITE else 0xff1c1c1c.toInt(), if (light) 0.54f else 0.34f)
        }
        GlassKind.SEARCH_PILL -> {
            cornerRadius = 999f
            material = GlassMaterial.REGULAR
            refractionHeight = dpF(9f)
            bevelWidth = dpF(18f)
            refractionFalloff = 2f
            dispersionStrength = 0.06f
            blurAmount = 0.06f
            saturation = 125f
            enablePressEffect = false
            setGlassTint(if (light) 0xfff5f5f5.toInt() else 0xff1c1c1c.toInt(), if (light) 0.68f else 0.56f)
        }
        GlassKind.TOAST -> {
            cornerRadius = 999f
            material = GlassMaterial.REGULAR
            refractionHeight = dpF(8f)
            bevelWidth = dpF(16f)
            refractionFalloff = 2f
            dispersionStrength = 0.06f
            blurAmount = 0.06f
            saturation = 130f
            enablePressEffect = false
            isClickable = false
            isFocusable = false
            setGlassTint(if (light) Color.WHITE else 0xff1e1e1e.toInt(), if (light) 0.78f else 0.68f)
        }
    }

    if (tintColor != null && tintAlpha > 0f) {
        setGlassTint(tintColor, tintAlpha)
    }
}

internal fun TuneUi.glassContainer(
    kind: GlassKind,
    backdrop: View? = null,
    dynamic: Boolean = true,
    tintColor: Int? = null,
    tintAlpha: Float = 0f,
    darkOverride: Boolean? = null,
): LiquidGlassView = LiquidGlassView(context).apply {
    applyTuneGlass(this@glassContainer, kind, backdrop, dynamic, tintColor, tintAlpha, darkOverride)
}

internal class TuneGlassTabBar(
    context: Context,
    private val light: Boolean,
) : LiquidGlassTabBar(context) {
    var onTabReselected: ((Int) -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var tabCount = 0
    private var downSelected = -1
    private var downX = 0f
    private var moved = false

    fun bindTuneTabs(items: List<TabItem>) {
        tabCount = items.size
        setTabs(items)
        applyThemeAppearance()
    }

    fun applyThemeAppearance() {
        overLight = light
        onAppearanceChanged(light)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downSelected = selectedIndex
                downX = event.x
                moved = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - downX) > touchSlop) moved = true
            }
            MotionEvent.ACTION_CANCEL -> {
                downSelected = -1
                moved = false
            }
        }
        val handled = super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val hit = hitTabIndex(event.x)
            if (!moved && downSelected >= 0 && hit == downSelected && selectedIndex == downSelected) {
                onTabReselected?.invoke(selectedIndex)
            }
            downSelected = -1
            moved = false
        }
        return handled
    }

    private fun hitTabIndex(x: Float): Int {
        if (tabCount <= 0) return -1
        val innerW = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val relX = (x - paddingLeft).coerceIn(0f, innerW - 1f)
        return ((relX / innerW) * tabCount).toInt().coerceIn(0, tabCount - 1)
    }
}
