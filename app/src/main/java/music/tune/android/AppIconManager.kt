package music.tune.android

import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.DrawableRes
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal enum class BuiltinAppIcon(
    val id: String,
    val title: String,
    val subtitle: String,
    val aliasClass: String,
    @DrawableRes val previewRes: Int,
) {
    TUNE(
        id = "tune",
        title = "Tune",
        subtitle = "Классическая с кружками",
        aliasClass = "music.tune.android.LauncherTune",
        previewRes = R.drawable.app_icon_tune,
    ),
    BARS(
        id = "bars",
        title = "Tune · Полосочки",
        subtitle = "Классическая с полосочками",
        aliasClass = "music.tune.android.LauncherBars",
        previewRes = R.drawable.app_icon_bars,
    ),
    DARK(
        id = "dark",
        title = "Ночная",
        subtitle = "Тёмный фон, кружки с золотом",
        aliasClass = "music.tune.android.LauncherDark",
        previewRes = R.drawable.app_icon_dark,
    ),
    DARK_BARS(
        id = "dark_bars",
        title = "Ночная · Полосочки",
        subtitle = "Тёмный фон и полосочки",
        aliasClass = "music.tune.android.LauncherDarkBars",
        previewRes = R.drawable.app_icon_dark_bars,
    ),
    LIGHT(
        id = "light",
        title = "Светлая",
        subtitle = "Светлый фон и золотые акценты",
        aliasClass = "music.tune.android.LauncherLight",
        previewRes = R.drawable.app_icon_light,
    ),
    MONO(
        id = "mono",
        title = "Монохром",
        subtitle = "Спокойный графит и белый",
        aliasClass = "music.tune.android.LauncherMono",
        previewRes = R.drawable.app_icon_mono,
    ),
    REBEL(
        id = "rebel",
        title = "Без цензуры",
        subtitle = "Перечёркнутый символ Яндекса",
        aliasClass = "music.tune.android.LauncherRebel",
        previewRes = R.drawable.app_icon_rebel,
    ),
}

internal data class SavedCustomIcon(
    val id: String,
    val label: String,
    val previewPath: String,
    val adaptivePath: String,
    val createdAt: Long,
)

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

    private fun customDir(context: Context): File =
        File(context.filesDir, "custom_icons").apply { mkdirs() }

    private fun indexFile(context: Context): File =
        File(customDir(context), "index.json")

    fun listCustom(context: Context): List<SavedCustomIcon> {
        val file = indexFile(context)
        if (!file.isFile) return emptyList()
        val raw = optional { file.readText() } ?: return emptyList()
        return optional {
            JSONArray(raw).objects().mapNotNull { row ->
                val id = row.text("id") ?: return@mapNotNull null
                val preview = row.text("previewPath") ?: return@mapNotNull null
                val adaptive = row.text("adaptivePath") ?: return@mapNotNull null
                if (!File(preview).isFile || !File(adaptive).isFile) return@mapNotNull null
                SavedCustomIcon(
                    id = id,
                    label = row.text("label") ?: "Tune",
                    previewPath = preview,
                    adaptivePath = adaptive,
                    createdAt = row.optLong("createdAt", 0L),
                )
            }
        }.orEmpty()
    }

    fun saveCustom(
        context: Context,
        label: String,
        preview: Bitmap,
        adaptive: Bitmap,
    ): SavedCustomIcon {
        val dir = customDir(context)
        val id = UUID.randomUUID().toString()
        val previewFile = File(dir, "$id-preview.png")
        val adaptiveFile = File(dir, "$id-adaptive.png")
        previewFile.outputStream().use { out -> preview.compress(Bitmap.CompressFormat.PNG, 100, out) }
        adaptiveFile.outputStream().use { out -> adaptive.compress(Bitmap.CompressFormat.PNG, 100, out) }
        val entry = SavedCustomIcon(
            id = id,
            label = label.trim().ifBlank { "Tune" },
            previewPath = previewFile.absolutePath,
            adaptivePath = adaptiveFile.absolutePath,
            createdAt = System.currentTimeMillis(),
        )
        val updated = listOf(entry) + listCustom(context)
        writeIndex(context, updated)
        return entry
    }

    fun deleteCustom(context: Context, id: String) {
        val remaining = listCustom(context).filter { item ->
            if (item.id == id) {
                File(item.previewPath).delete()
                File(item.adaptivePath).delete()
                false
            } else true
        }
        writeIndex(context, remaining)
    }

    private fun writeIndex(context: Context, items: List<SavedCustomIcon>) {
        val array = JSONArray(items.map { item ->
            JSONObject()
                .put("id", item.id)
                .put("label", item.label)
                .put("previewPath", item.previewPath)
                .put("adaptivePath", item.adaptivePath)
                .put("createdAt", item.createdAt)
        })
        indexFile(context).writeText(array.toString())
    }

    fun canPinShortcut(context: Context): Boolean {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        return manager.isRequestPinShortcutSupported
    }

    fun pinShortcut(context: Context, shortcutId: String, label: String, adaptiveBitmap: Bitmap): Boolean {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        if (!manager.isRequestPinShortcutSupported) return false
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val info = ShortcutInfo.Builder(context, "tune_custom_$shortcutId")
            .setShortLabel(label.trim().ifBlank { "Tune" }.take(24))
            .setLongLabel(label.trim().ifBlank { "Tune" }.take(40))
            .setIcon(Icon.createWithAdaptiveBitmap(adaptiveBitmap))
            .setIntent(launchIntent)
            .build()
        return manager.requestPinShortcut(info, null)
    }

    fun pinSaved(context: Context, saved: SavedCustomIcon): Boolean {
        val adaptive = BitmapFactory.decodeFile(saved.adaptivePath) ?: return false
        return try {
            pinShortcut(context, saved.id, saved.label, adaptive)
        } finally {
            adaptive.recycle()
        }
    }

    fun savePngToGallery(context: Context, bitmap: Bitmap, title: String): Boolean {
        val safeName = title.trim().ifBlank { "Tune" }.replace(Regex("[^a-zA-Zа-яА-Я0-9_-]+"), "_")
        val fileName = "${safeName}_${System.currentTimeMillis()}.png"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Tune")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            val wrote = resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            } == true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            wrote
        } catch (_: Exception) {
            optional { resolver.delete(uri, null, null) }
            false
        }
    }
}
