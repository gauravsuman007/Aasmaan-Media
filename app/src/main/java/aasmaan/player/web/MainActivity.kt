package aasmaan.player.web

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.ProgressBar
import android.view.View
import android.view.ViewGroup
import android.app.AlertDialog
import android.text.InputType
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.widget.EditText
import android.widget.LinearLayout
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import aasmaan.player.BuildConfigLite
import aasmaan.player.app
import aasmaan.player.offline.OfflineActivity
import aasmaan.player.settings.SettingsActivity
import aasmaan.player.shell.BarTab
import aasmaan.player.shell.BottomBar
import aasmaan.player.shell.openBarTab
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The multiplexer, every app behind it, unchanged, in one WebView. All this
 * activity adds is the `MuxNative` bridge, cookie persistence and an offline
 * fallback instead of a WebView error page.
 */
class MainActivity : ComponentActivity() {

    lateinit var web: WebView; private set
    private lateinit var frame: FrameLayout
    private lateinit var root: LinearLayout
    private lateinit var bar: ComposeView
    private lateinit var spinner: ProgressBar
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    /** Read by the bridge, which runs on a binder thread and must not touch the WebView. */
    @Volatile var currentUrl: String? = null; private set

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (app.prefs.muxUrl.isBlank()) {
            startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_FIRST_RUN, true))
            finish()
            return
        }

        frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        web = WebView(this)
        frame.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        spinner = ProgressBar(this)
        frame.addView(spinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        bar = ComposeView(this).apply {
            setContent { BottomBar(null) { openBarTab(it, null, slugOfPage()) } }
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)
        keepClearOfSystemBars()

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = "$userAgentString MuxShell/${BuildConfigLite.VERSION}"
        }
        web.addJavascriptInterface(MuxNativeBridge(this), "MuxNative")
        // A fresh start after every update, so nothing cached by the old build lingers.
        if (app.prefs.getBlob("cacheVersion") != BuildConfigLite.VERSION) {
            web.clearCache(true)
            app.prefs.putBlob("cacheVersion", BuildConfigLite.VERSION)
        }

        web.webViewClient = object : WebViewClient() {
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                currentUrl = url
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                currentUrl = url
                painted = false
                spinner.visibility = View.VISIBLE
                watchForBlank()
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                hideLauncher(view)
                loaded()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                currentUrl = url
                authTries = 0
                loaded()
                view.evaluateJavascript(BADGE_SCRIPT, null)
                hideLauncher(view)
                syncHiddenApps()
                CookieManager.getInstance().flush()
                // An app was just (re)loaded: anything that waited for a login can try again.
                app.downloads.resumeAllWaiting()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.scheme == "http" || url.scheme == "https") {
                    // Stay inside for the multiplexer; anything else goes to the browser.
                    if (app.http.isMuxUrl(url.toString())) return false
                    if (!request.isForMainFrame) return false
                }
                return runCatching {
                    val intent = if (url.scheme == "intent") Intent.parseUri(url.toString(), Intent.URI_INTENT_SCHEME)
                    else Intent(Intent.ACTION_VIEW, url)
                    startActivity(intent)
                    true
                }.getOrDefault(true)
            }

            /**
             * Basic auth from the reverse proxy. The saved credentials are tried
             * once per challenge; a second challenge for the same page means they
             * are wrong, so ask instead of looping.
             */
            override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String?, realm: String?) {
                val p = app.prefs
                if (p.hasAuth && handler.useHttpAuthUsernamePassword() && authTries++ < 1) {
                    handler.proceed(p.authUser, p.authPass)
                    return
                }
                askForAuth(handler, host, realm)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) goOffline()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                healBrokenScripts(message.message())
                return false
            }

            // The WebView's own stand-in for a video with no poster is a large grey play button.
            override fun getDefaultVideoPoster(): android.graphics.Bitmap =
                android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView = view
                customCallback = callback
                frame.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                immersive(true)
            }

            override fun onHideCustomView() {
                customView?.let { frame.removeView(it) }
                customView = null
                customCallback?.onCustomViewHidden()
                immersive(false)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    web.webChromeClient?.onHideCustomView()
                    return
                }
                askPageThenGoBack()
            }
        })

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else start(intent?.data)
    }

    private fun start(deepLink: Uri?) {
        lifecycleScope.launch {
            val code = withContext(Dispatchers.IO) { app.http.probeCode() }
            // 401 = the server is there and wants a password: load it and let the
            // WebView's auth prompt handle it rather than calling that "offline".
            if (code !in 200..499) {
                goOffline()
                return@launch
            }
            web.loadUrl(deepLink?.toString() ?: app.prefs.muxUrl + "/")
        }
    }

    private var authTries = 0

    private fun slugOfPage(): String? {
        val segments = currentUrl?.let { Uri.parse(it).pathSegments } ?: return null
        return if (segments.size >= 2 && segments[0] == "app") segments[1] else null
    }

    /** The multiplexer's floating "back to the apps" button: the bottom bar's Apps replaces it. */
    private fun hideLauncher(view: WebView) {
        if (!app.http.isMuxUrl(view.url)) return
        view.evaluateJavascript(
            """(function(){if(document.getElementById("shell-no-launcher"))return;
                var s=document.createElement("style");s.id="shell-no-launcher";
                s.textContent="#mux-launcher{display:none!important}";
                (document.head||document.documentElement).appendChild(s)})()""",
            null,
        )
    }

    /**
     * One list of hidden apps for the native Apps screen and the multiplexer's
     * web picker, which keeps its own in this origin's storage.
     */
    private fun syncHiddenApps() {
        if (!::web.isInitialized || !app.http.isMuxUrl(web.url)) return
        if (app.apps.hiddenDirty) {
            val onPicker = web.url?.let { Uri.parse(it).path?.trimEnd('/') } == "/apps"
            web.evaluateJavascript(
                """(function(){try{var k="mux.device.v1";var s=JSON.parse(localStorage.getItem(k)||"{}");
                    s.hidden=${app.apps.hiddenJson()};localStorage.setItem(k,JSON.stringify(s));return true}catch(e){return false}})()""",
            ) { written ->
                if (written == "true") {
                    app.apps.hiddenDirty = false
                    if (onPicker) web.reload()
                }
            }
        } else {
            web.evaluateJavascript(
                """(function(){try{return JSON.parse(localStorage.getItem("mux.device.v1")||"{}").hidden||null}catch(e){return null}})()""",
            ) { found ->
                if (found != null && found.startsWith("[")) runCatching {
                    val array = org.json.JSONArray(found)
                    app.apps.adoptHidden((0 until array.length()).map { array.getString(it) })
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (::web.isInitialized) app.apps.refreshSessions()
    }

    private val main = Handler(Looper.getMainLooper())
    private var painted = false
    private var blankDialog: AlertDialog? = null
    private val blankCheck = Runnable {
        // The multiplexer can be up while the app behind it is hung: the load then
        // never ends and never errors, which without this is a blank screen.
        if (painted || isFinishing || blankDialog?.isShowing == true) return@Runnable
        blankDialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("The server isn't answering")
            .setMessage("The page has not loaded after 20 seconds.")
            .setPositiveButton("Retry") { _, _ -> web.stopLoading(); web.loadUrl(currentUrl ?: (app.prefs.muxUrl + "/")) }
            .setNeutralButton("Downloads") { _, _ -> openBarTab(BarTab.DOWNLOADS, null) }
            .setNegativeButton("Keep waiting") { _, _ -> watchForBlank() }
            .show()
    }

    private fun watchForBlank() {
        main.removeCallbacks(blankCheck)
        main.postDelayed(blankCheck, 20_000)
    }

    private fun loaded() {
        painted = true
        spinner.visibility = View.GONE
        main.removeCallbacks(blankCheck)
        blankDialog?.dismiss()
    }

    private var lastHeal = 0L

    /**
     * A page whose scripts will not load is a dead page: it shows the server's
     * first draft and no button works. That happened when a wrong reply had
     * been CACHED as a script. Empty the cache and load again -- at most once a
     * minute, so a server that really is broken cannot cause a reload loop.
     * Cookies and logins are not part of the cache.
     */
    private fun healBrokenScripts(console: String) {
        val broken = "Failed to fetch dynamically imported module" in console ||
            "Importing a module script failed" in console ||
            "Failed to load module script" in console
        val now = System.currentTimeMillis()
        if (!broken || now - lastHeal < 60_000) return
        lastHeal = now
        main.post {
            web.clearCache(true)
            // A service worker and its own caches survive clearCache, and one that
            // saved a wrong reply serves it for ever. Cookies and settings stay.
            web.evaluateJavascript(
                """(async () => {
                    for (const r of await navigator.serviceWorker?.getRegistrations() ?? []) await r.unregister();
                    for (const k of await window.caches?.keys() ?? []) await caches.delete(k);
                    location.reload();
                })()""",
                null,
            )
        }
    }

    private var backPending = false

    /**
     * Back goes to the page first (an open web player is an overlay, not a
     * history entry). Bounded: a page whose scripts are stuck must not make the
     * gesture do nothing.
     */
    private fun askPageThenGoBack() {
        if (backPending) return
        backPending = true
        var answered = false
        fun proceed(consumed: Boolean) {
            if (answered) return
            answered = true
            backPending = false
            if (consumed) return
            if (web.canGoBack()) web.goBack() else finish()
        }
        main.postDelayed({ proceed(false) }, 700)
        web.evaluateJavascript("!!(window.__aasmaanBack && window.__aasmaanBack())") { proceed(it == "true") }
    }

    private fun askForAuth(handler: HttpAuthHandler, host: String?, realm: String?) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val user = EditText(this).apply { hint = "Username"; setText(app.prefs.authUser); isSingleLine = true }
        val pass = EditText(this).apply {
            hint = "Password"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(user)
            addView(pass)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Sign in to ${host ?: "the server"}")
            .setMessage(realm?.takeIf { it.isNotBlank() })
            .setView(box)
            .setCancelable(false)
            .setPositiveButton("Sign in") { _, _ ->
                app.prefs.authUser = user.text.toString().trim()
                app.prefs.authPass = pass.text.toString()
                authTries = 1
                handler.proceed(app.prefs.authUser, app.prefs.authPass)
            }
            .setNegativeButton("Cancel") { _, _ -> handler.cancel() }
            .show()
    }

    private var offlineShown = false
    fun goOffline() {
        if (offlineShown) return
        offlineShown = true
        startActivity(Intent(this, OfflineActivity::class.java).putExtra(OfflineActivity.EXTRA_FROM_START, true))
    }

    override fun onResume() {
        super.onResume()
        syncHiddenApps()
        if (offlineShown) {
            offlineShown = false
            if (web.url == null) start(null)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let { web.loadUrl(it.toString()) }
        if (intent.getBooleanExtra(EXTRA_RELOAD, false)) web.loadUrl(app.prefs.muxUrl + "/")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::web.isInitialized) web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    /**
     * Android 15+ draws every app edge to edge, so without this the status bar
     * sits on top of the page's header and eats its taps. The pages are padded
     * clear of the status bar, navigation bar, camera cutout and keyboard; a
     * page's full-screen video (and the player activity) use the whole screen.
     * The insets are consumed so the page does not add the same space again.
     */
    private fun keepClearOfSystemBars() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            // Out of the way of full-screen video and of the keyboard.
            bar.visibility = if (customView != null || insets.isVisible(WindowInsetsCompat.Type.ime())) View.GONE else View.VISIBLE
            if (customView != null) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
                )
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            WindowInsetsCompat.CONSUMED
        }
        // Light icons: the bars sit over the black frame.
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun immersive(on: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !on)
        val c = WindowInsetsControllerCompat(window, window.decorView)
        if (on) {
            c.hide(WindowInsetsCompat.Type.systemBars())
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else c.show(WindowInsetsCompat.Type.systemBars())
        if (on) bar.visibility = View.GONE
        ViewCompat.requestApplyInsets(root)
    }

    /** Run JS on the page; used to answer bridge calls asynchronously. */
    fun js(code: String) = runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(code, null) }

    companion object {
        const val EXTRA_RELOAD = "reload"
    }
}
