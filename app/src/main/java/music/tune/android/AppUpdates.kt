package music.tune.android

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

internal data class AppUpdate(val version: String, val downloadUrl: String, val notes: String)

internal object AppUpdates {
    private const val MAX_FEED_BYTES = 64L * 1024
    private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
    private const val UPDATES_DIR = "updates"
    private val http by lazy {
        OkHttpClient.Builder().followSslRedirects(false).callTimeout(15, TimeUnit.SECONDS).build()
    }
    private val downloadHttp by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    val configured get() = BuildConfig.UPDATE_FEED_URL.isNotBlank()

    suspend fun check(): AppUpdate? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(BuildConfig.UPDATE_FEED_URL).header("Accept", "application/json").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw MusicError("Не удалось проверить обновления")
            val source = response.body?.source() ?: throw invalidFeed()
            if (source.request(MAX_FEED_BYTES + 1)) throw invalidFeed()
            val feed = runCatching { JSONObject(source.readUtf8()) }.getOrElse { throw invalidFeed() }
            parse(feed, BuildConfig.APPLICATION_ID, BuildConfig.VERSION_CODE)
        }
    }

    fun parse(feed: JSONObject, applicationId: String, installedVersionCode: Int): AppUpdate? {
        if (feed.opt("packageName") != applicationId) throw invalidFeed()
        val versionCode = (feed.opt("versionCode") as? Int)?.takeIf { it > 0 } ?: throw invalidFeed()
        if (versionCode <= installedVersionCode) return null
        val version = (feed.opt("versionName") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: throw invalidFeed()
        val url = (feed.opt("apkUrl") as? String)?.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
        } ?: throw invalidFeed()
        val notes = (feed.opt("notes") as? String).orEmpty().trim()
        return AppUpdate(version, url.toString(), notes)
    }

    private fun safeName(version: String): String =
        "tune-${version.replace(Regex("[^A-Za-z0-9._-]"), "_")}.apk"

    private fun updatesDir(context: Context): File =
        File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }

    fun cachedApk(context: Context, version: String): File? {
        val file = File(updatesDir(context), safeName(version))
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    fun cleanupOldApks(context: Context, keepVersion: String? = null) {
        val keep = keepVersion?.let(::safeName)
        val dir = File(context.cacheDir, UPDATES_DIR)
        dir.listFiles()?.forEach { file ->
            if (file.name != keep) {
                runCatching { file.delete() }
            }
        }
    }

    suspend fun downloadApk(
        context: Context,
        update: AppUpdate,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = updatesDir(context)
        val target = File(dir, safeName(update.version))
        if (target.isFile && target.length() > 0L) {
            return@withContext target
        }
        cleanupOldApks(context, keepVersion = update.version)
        val part = File(dir, "${target.name}.part")
        try {
            val request = Request.Builder().url(update.downloadUrl).build()
            downloadHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw MusicError("Не удалось скачать обновление (HTTP ${response.code})")
                val body = response.body ?: throw MusicError("Пустой ответ при загрузке обновления")
                val total = body.contentLength().coerceAtLeast(0L)
                var downloaded = 0L
                var lastReportMs = 0L
                onProgress(0L, total)
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 80L || (total > 0L && downloaded >= total)) {
                                lastReportMs = now
                                onProgress(downloaded, total)
                            }
                        }
                        output.flush()
                    }
                }
                if (total > 0L && downloaded != total) {
                    throw MusicError("Обновление скачалось не полностью")
                }
                if (downloaded <= 0L) {
                    throw MusicError("Скачанный файл обновления пуст")
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            target
        } catch (error: Throwable) {
            runCatching { part.delete() }
            throw error
        }
    }

    fun installIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun invalidFeed() = MusicError("Источник обновлений Tune недоступен или повреждён")
}
