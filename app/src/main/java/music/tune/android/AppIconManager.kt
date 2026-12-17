package music.tune.android

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes

internal enum class AppIconGroup(val title: String) {
    CLASSIC("Tune"),
    ALTERNATIVE("Tune Альтернатива"),
    OTHER("Другие"),
}

internal enum class BuiltinAppIcon(
    val id: String,
    val group: AppIconGroup,
    val title: String,
    val displayTitle: String,
    val subtitle: String,
    val aliasClass: String,
    @DrawableRes val previewRes: Int,
) {
    TUNE(
        id = "tune",
        group = AppIconGroup.CLASSIC,
        title = "Tune",
        displayTitle = "Tune",
        subtitle = "Классическая с кружками",
        aliasClass = "music.tune.android.LauncherTune",
        previewRes = R.drawable.app_icon_tune,
    ),
    DARK(
        id = "dark",
        group = AppIconGroup.CLASSIC,
        title = "Ночная",
        displayTitle = "Ночная",
        subtitle = "Тёмный фон, кружки с золотом",
        aliasClass = "music.tune.android.LauncherDark",
        previewRes = R.drawable.app_icon_dark,
    ),
    LIGHT(
        id = "light",
        group = AppIconGroup.CLASSIC,
        title = "Светлая",
        displayTitle = "Светлая",
        subtitle = "Светлый фон и золотые акценты",
        aliasClass = "music.tune.android.LauncherLight",
        previewRes = R.drawable.app_icon_light,
    ),
    MONO(
        id = "mono",
        group = AppIconGroup.CLASSIC,
        title = "Монохром",
        displayTitle = "Монохром",
        subtitle = "Спокойный графит и белый",
        aliasClass = "music.tune.android.LauncherMono",
        previewRes = R.drawable.app_icon_mono,
    ),
    BARS(
        id = "bars",
        group = AppIconGroup.ALTERNATIVE,
        title = "Tune Альтернатива",
        displayTitle = "Tune Альтернатива",
        subtitle = "Классическая с полосками",
        aliasClass = "music.tune.android.LauncherBars",
        previewRes = R.drawable.app_icon_bars,
    ),
    DARK_BARS(
        id = "dark_bars",
        group = AppIconGroup.ALTERNATIVE,
        title = "Ночная",
        displayTitle = "Ночная · Альтернатива",
        subtitle = "Тёмный фон и полоски",
        aliasClass = "music.tune.android.LauncherDarkBars",
        previewRes = R.drawable.app_icon_dark_bars,
    ),
    LIGHT_BARS(
        id = "light_bars",
        group = AppIconGroup.ALTERNATIVE,
        title = "Светлая",
        displayTitle = "Светлая · Альтернатива",
        subtitle = "Светлый фон и полоски",
        aliasClass = "music.tune.android.LauncherLightBars",
        previewRes = R.drawable.app_icon_light_bars,
    ),
    MONO_BARS(
        id = "mono_bars",
        group = AppIconGroup.ALTERNATIVE,
        title = "Монохром",
        displayTitle = "Монохром · Альтернатива",
        subtitle = "Спокойный графит и полоски",
        aliasClass = "music.tune.android.LauncherMonoBars",
        previewRes = R.drawable.app_icon_mono_bars,
    ),
    REBEL(
        id = "rebel",
        group = AppIconGroup.OTHER,
        title = "Без цензуры",
        displayTitle = "Без цензуры",
        subtitle = "Перечёркнутый символ Яндекса",
        aliasClass = "music.tune.android.LauncherRebel",
        previewRes = R.drawable.app_icon_rebel,
    ),
}

internal object AppIconManager {
    private const val PREF_KEY = "appIcon"
    private const val PENDING_KEY = "appIconPending"

    fun current(context: Context): BuiltinAppIcon {
        val prefs = context.getSharedPreferences("tune", Context.MODE_PRIVATE)
        val saved = prefs.getString(PREF_KEY, null)
        BuiltinAppIcon.entries.firstOrNull { it.id == saved }?.let { return it }
        val pm = context.packageManager
        return BuiltinAppIcon.entries.firstOrNull { icon ->
            val state = pm.getComponentEnabledSetting(ComponentName(context.packageName, icon.aliasClass))
            state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } ?: BuiltinAppIcon.TUNE
    }

    fun select(context: Context, target: BuiltinAppIcon) {
        context.getSharedPreferences("tune", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_KEY, target.id)
            .putString(PENDING_KEY, target.id)
            .apply()
    }

    fun applyPendingIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences("tune", Context.MODE_PRIVATE)
        val pendingId = prefs.getString(PENDING_KEY, null) ?: return
        val target = BuiltinAppIcon.entries.firstOrNull { it.id == pendingId } ?: run {
            prefs.edit().remove(PENDING_KEY).apply()
            return
        }
        prefs.edit().remove(PENDING_KEY).apply()
        applyNow(context, target)
    }

    private fun applyNow(context: Context, target: BuiltinAppIcon) {
        val pm = context.packageManager
        val pkg = context.packageName
        val targetComponent = ComponentName(pkg, target.aliasClass)
        val targetState = pm.getComponentEnabledSetting(targetComponent)
        val targetAlreadyActive = targetState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            (target == BuiltinAppIcon.TUNE && targetState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        if (!targetAlreadyActive) {
            pm.setComponentEnabledSetting(
                targetComponent,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        BuiltinAppIcon.entries.filter { it != target }.forEach { other ->
            val component = ComponentName(pkg, other.aliasClass)
            val state = pm.getComponentEnabledSetting(component)
            val shouldDisable = state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                (other == BuiltinAppIcon.TUNE && state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            if (shouldDisable) {
                pm.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }
}
