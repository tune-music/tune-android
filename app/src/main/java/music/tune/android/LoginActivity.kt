package music.tune.android

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.UUID
import java.util.concurrent.Executors

class LoginActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private var web: WebView? = null
    private val addingAccount by lazy { intent.getBooleanExtra(ADD_ACCOUNT, false) }
    private val vkLogin by lazy { intent.getBooleanExtra(VK_LOGIN, false) }
    private val vkExecutor = Executors.newSingleThreadExecutor()
    private val vkHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var vkPollRunnable: Runnable? = null
    private var state = ""
    private var finished = false
    @Volatile private var vkExchanging = false
    @Volatile private var lastTriedVkCookie = ""

    override fun onCreate(savedInstanceState: Bundle?) {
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
        root = FrameLayout(this).apply {
            setBackgroundColor(Palette.background)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            insets
        }
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (addingAccount && !vkLogin && web != null) showLanding() else finish()
            }
        })
        when {
            vkLogin -> showVkWeb()
            addingAccount && savedInstanceState?.getBoolean("web") != true -> showLanding()
            else -> showWeb()
        }
    }

    private fun showVkWeb() {
        root.removeAllViews()
        finished = false
        val ui = TuneUi(this)
        val page = ui.column().apply {
            addView(ui.row().apply {
                minimumHeight = ui.dp(48)
                addView(ui.text("Закрыть", 16).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    minHeight = ui.dp(48)
                    setPadding(ui.dp(16), ui.dp(8), 0, ui.dp(8))
                    background = ui.touch()
                    isFocusable = true
                    setOnClickListener { finish() }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.text("Вход во ВКонтакте", 17, bold = true).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(0, -2, 2f))
                addView(ui.text("Готово", 16, ui.palette.accentText, bold = true).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    minHeight = ui.dp(48)
                    setPadding(0, ui.dp(8), ui.dp(16), ui.dp(8))
                    background = ui.touch()
                    isFocusable = true
                    setOnClickListener { tryFinishVkLogin(manual = true) }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }, ui.full())
        }
        val cookieManager = CookieManager.getInstance().apply { setAcceptCookie(true) }
        val browser = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            cookieManager.setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (!request.isForMainFrame) return uri.scheme !in setOf("https", "about")
                    val host = uri.host.orEmpty().lowercase(java.util.Locale.ROOT)
                    return uri.scheme != "https" || VK_DOMAINS.none { host == it || host.endsWith(".$it") }
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    tryFinishVkLogin(manual = false, url = url)
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    tryFinishVkLogin(manual = false, url = url)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && !finished) {
                        Toast.makeText(this@LoginActivity, "Не удалось открыть ВКонтакте", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        web = browser
        page.addView(browser, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(page, FrameLayout.LayoutParams(-1, -1))
        vkPollRunnable?.let(vkHandler::removeCallbacks)
        val poller = object : Runnable {
            override fun run() {
                if (finished || isFinishing || isDestroyed || web !== browser) return
                tryFinishVkLogin(manual = false, url = browser.url)
                vkHandler.postDelayed(this, 1_200L)
            }
        }
        vkPollRunnable = poller
        cookieManager.removeAllCookies {
            if (!isFinishing && !isDestroyed && web === browser) {
                browser.loadUrl("https://m.vk.ru/")
                vkHandler.postDelayed(poller, 1_500L)
            }
        }
    }

    private fun tryFinishVkLogin(manual: Boolean, url: String? = web?.url) {
        if (finished) return
        if (vkExchanging) {
            if (manual) Toast.makeText(this, "Проверяем вход…", Toast.LENGTH_SHORT).show()
            return
        }
        val cookieManager = CookieManager.getInstance()
        val merged = mergedVkCookie(cookieManager)
        val hasSession = "remixsid=" in merged || "remixdsid=" in merged || "remixnsid=" in merged
        if (!hasSession) {
            if (manual) Toast.makeText(this, "Сначала войдите в аккаунт ВКонтакте", Toast.LENGTH_SHORT).show()
            return
        }
        if (!manual && merged == lastTriedVkCookie) return
        lastTriedVkCookie = merged
        vkExchanging = true
        vkExecutor.execute {
            val session = ExternalAudio.exchangeVkWebToken(merged)
            vkExchanging = false
            runOnUiThread {
                if (finished || isFinishing || isDestroyed) return@runOnUiThread
                if (session != null) {
                    finished = true
                    vkPollRunnable?.let(vkHandler::removeCallbacks)
                    setResult(
                        Activity.RESULT_OK,
                        Intent()
                            .putExtra(VK_COOKIE, session.cookie)
                            .putExtra(VK_TOKEN, session.token)
                            .putExtra(VK_EXPIRES, session.expiresSec)
                            .putExtra(VK_USER_NAME, session.userName),
                    )
                    finish()
                } else {
                    val path = url.orEmpty()
                    if (manual || "/feed" in path || "/audio" in path || "/menu" in path) {
                        Toast.makeText(
                            this@LoginActivity,
                            "Не удалось завершить вход во ВКонтакте, попробуйте ещё раз",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }
    }

    private fun mergedVkCookie(cookieManager: CookieManager): String {
        try {
            cookieManager.flush()
        } catch (_: Throwable) {
        }
        val pairs = linkedMapOf<String, String>()
        val hosts = listOf(
            "https://vk.ru",
            "https://m.vk.ru",
            "https://login.vk.ru",
            "https://id.vk.ru",
            "https://vk.com",
            "https://m.vk.com",
            "https://login.vk.com",
            "https://id.vk.com",
        )
        for (domain in hosts) {
            val raw = cookieManager.getCookie(domain).orEmpty()
            for (part in raw.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (name.isNotEmpty()) pairs[name] = value
            }
        }
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun showLanding(failed: Boolean = false) {
        closeWeb()
        root.removeAllViews()
        root.addView(loginLanding(this, failed = failed, cancel = { finish() }) {
            if (web == null) {
                CookieManager.getInstance().removeAllCookies { if (!isFinishing && !isDestroyed && web == null) showWeb() }
            }
        }, FrameLayout.LayoutParams(-1, -1))
    }

    private fun showWeb() {
        root.removeAllViews()
        state = UUID.randomUUID().toString()
        finished = false
        val ui = TuneUi(this)
        val page = ui.column().apply {
            addView(ui.row().apply {
                minimumHeight = ui.dp(48)
                addView(ui.text("Закрыть", 16).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    minHeight = ui.dp(48)
                    setPadding(ui.dp(16), ui.dp(8), 0, ui.dp(8))
                    background = ui.touch()
                    isFocusable = true
                    setOnClickListener { if (addingAccount) showLanding() else finish() }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.text("Вход в Яндекс", 17, bold = true).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(0, -2, 2f))
                addView(android.view.View(this@LoginActivity), LinearLayout.LayoutParams(0, 1, 1f))
            }, ui.full())
        }
        val browser = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true // Required by Yandex Passport.
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (request.isForMainFrame && uri.scheme == "music-application") {
                        if (finished) return true
                        finished = true
                        val token = oauthToken(uri, state)
                        if (token == null) {
                            view.post {
                                if (addingAccount) showLanding(failed = true)
                                else {
                                    setResult(Activity.RESULT_FIRST_USER)
                                    finish()
                                }
                            }
                        } else {
                            setResult(Activity.RESULT_OK, Intent().putExtra(TOKEN, token))
                            finish()
                        }
                        return true
                    }
                    if (!request.isForMainFrame) return uri.scheme !in setOf("https", "about")
                    val host = uri.host.orEmpty().lowercase(java.util.Locale.ROOT)
                    return uri.scheme != "https" || DOMAINS.none { host == it || host.endsWith(".$it") }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && !finished) {
                        Toast.makeText(this@LoginActivity, "Не удалось открыть Яндекс", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        web = browser
        page.addView(browser, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(page, FrameLayout.LayoutParams(-1, -1))
        val authorization = Uri.parse("https://oauth.yandex.ru/authorize").buildUpon()
            .appendQueryParameter("response_type", "token")
            .appendQueryParameter("display", "popup")
            .appendQueryParameter("scope", "music:content")
            .appendQueryParameter("scope", "music:read")
            .appendQueryParameter("scope", "music:write")
            .appendQueryParameter("client_id", "97fe03033fa34407ac9bcf91d5afed5b")
            .appendQueryParameter("redirect_uri", "music-application://desktop/oauth")
            .appendQueryParameter("state", state)
            .appendQueryParameter("origin", "music_desktop")
            .appendQueryParameter("language", "ru")
            .build()
        browser.loadUrl(authorization.toString())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("web", web != null)
        super.onSaveInstanceState(outState)
    }

    private fun closeWeb() {
        vkPollRunnable?.let(vkHandler::removeCallbacks)
        vkPollRunnable = null
        web?.let { browser ->
            (browser.parent as? LinearLayout)?.removeView(browser)
            browser.destroy()
        }
        web = null
    }

    override fun onDestroy() {
        vkPollRunnable?.let(vkHandler::removeCallbacks)
        vkPollRunnable = null
        vkExecutor.shutdownNow()
        closeWeb()
        super.onDestroy()
    }

    companion object {
        internal const val TOKEN = "music.tune.android.token"
        internal const val ADD_ACCOUNT = "music.tune.android.add_account"
        internal const val VK_LOGIN = "music.tune.android.vk_login"
        internal const val VK_COOKIE = "music.tune.android.vk_cookie"
        internal const val VK_TOKEN = "music.tune.android.vk_token"
        internal const val VK_EXPIRES = "music.tune.android.vk_expires"
        internal const val VK_USER_NAME = "music.tune.android.vk_user_name"
        private val DOMAINS = listOf("yandex.ru", "yandex.com", "yandex.kz", "ya.ru")
        private val VK_DOMAINS = listOf(
            "vk.ru",
            "vk.com",
            "vk.me",
            "id.vk.com",
            "id.vk.ru",
            "login.vk.ru",
            "login.vk.com",
            "vkid.ru",
            "mail.ru",
            "my.mail.ru",
            "account.mail.ru",
        )
    }
}

internal fun oauthToken(uri: Uri, expectedState: String): String? {
    if (uri.scheme != "music-application" || uri.host != "desktop" || uri.path != "/oauth") return null
    val fragment = uri.encodedFragment ?: return null
    val fields = Uri.parse("https://localhost/?$fragment")
    if (fields.getQueryParameters("state").singleOrNull() != expectedState) return null
    return fields.getQueryParameters("access_token").singleOrNull()?.takeIf { it.isNotBlank() }
}
