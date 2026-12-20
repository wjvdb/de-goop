package com.local.dumbphonedpc

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Collections
import java.util.HashSet
import java.util.LinkedHashSet

/**
 * Filtered System WebView browser blocking Steven Black hosts dataset domains and
 * hardcoded video domains while preserving full login, cookie, popup, and upload support.
 */
class FilteredWebViewActivity : AppCompatActivity() {

    private lateinit var webContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private lateinit var backButton: Button
    private lateinit var forwardButton: Button
    private lateinit var reloadButton: Button
    private lateinit var menuButton: Button
    private lateinit var progressBar: ProgressBar

    private val popupViews = mutableListOf<WebView>()
    private val blockedHosts: MutableSet<String> = Collections.synchronizedSet(HashSet<String>())
    private val sessionAllowedHosts: MutableSet<String> = Collections.synchronizedSet(HashSet<String>())
    private val pageBlockedHosts: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet<String>())
    private val pageErrors: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
    private val userBlockedDomains: MutableSet<String> = Collections.synchronizedSet(HashSet<String>())

    private var defaultMobileUa: String = ""
    private var desktopMode: Boolean = false
    private var loadJob: Job? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null

    private val PREFS_NAME = "dumbphone_browser"
    private val KEY_USER_BLOCKED_DOMAINS = "user_blocked_domains"

    private val EXTRA_BLOCKED_DOMAINS = setOf(
        "youtube.com",
        "youtu.be",
        "youtube-nocookie.com",
        "googlevideo.com",
        // Main social domains missing from the Steven Black list (which mainly covers
        // ad/tracker subdomains, not the sites themselves). Mirrored in the FOSS
        // Browser managed build's assets/hosts.txt.
        "douyin.com", "weibo.com", "zhihu.com", "xiaohongshu.com", "bilibili.com",
        "douban.com", "quora.com", "medium.com", "9gag.com", "dailymotion.com",
        "deviantart.com", "flickr.com", "buzzfeed.com", "imgur.com", "vimeo.com"
    )

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileUploadCallback
        fileUploadCallback = null
        if (callback == null) return@registerForActivityResult

        val data = result.data
        val uris: Array<Uri>? = when {
            result.resultCode != RESULT_OK || data == null -> null
            data.clipData != null -> {
                val clip = data.clipData!!
                Array(clip.itemCount) { idx -> clip.getItemAt(idx).uri }
            }
            data.data != null -> arrayOf(data.data!!)
            else -> null
        }
        callback.onReceiveValue(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        buildUi()
        loadUserBlockedDomains()
        loadBlocklist()
        HostsSyncWorker.schedule(applicationContext)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val topPopup = popupViews.lastOrNull()
                if (topPopup != null) {
                    if (topPopup.canGoBack()) {
                        topPopup.goBack()
                    } else {
                        closePopup(topPopup)
                    }
                    return
                }
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val initialUrl = intent?.data?.toString() ?: "https://en.wikipedia.org"
        webView.loadUrl(initialUrl)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#F1F5F9"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }

        fun navButton(label: String, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                textSize = 14f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(9), dp(4), dp(9), dp(4))
                setOnClickListener { onClick() }
            }
        }

        backButton = navButton("<") {
            val active = activeWebView()
            if (active.canGoBack()) active.goBack()
        }
        forwardButton = navButton(">") {
            val active = activeWebView()
            if (active.canGoForward()) active.goForward()
        }
        reloadButton = navButton("R") {
            activeWebView().reload()
        }
        menuButton = navButton("...") {
            showToolsMenu()
        }

        urlInput = EditText(this).apply {
            hint = "Enter URL or search..."
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            textSize = 14f
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                    event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_GO || isEnter) {
                    navigateToInput()
                    true
                } else {
                    false
                }
            }
        }

        toolbar.addView(backButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        toolbar.addView(forwardButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        toolbar.addView(urlInput, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })
        toolbar.addView(reloadButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        toolbar.addView(menuButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(4)
        })

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }

        webContainer = FrameLayout(this)
        webView = createConfiguredWebView(isPopup = false)
        webContainer.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        root.addView(toolbar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(progressBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(3)
        ))
        root.addView(webContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        updateNavButtons()
    }

    private fun showToolsMenu() {
        val blockedCount = pageBlockedHosts.size
        val errorCount = pageErrors.size
        val options = arrayOf(
            "MDM Apps (Update Browser / Kreving)",
            if (desktopMode) "Switch to Mobile Site" else "Switch to Desktop Site",
            "Blocked Domains on Page ($blockedCount)",
            "Block Domain/App Permanently",
            "Page / DNS Errors ($errorCount)"
        )
        AlertDialog.Builder(this)
            .setTitle("Browser Tools")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> toggleDesktopMode()
                    1 -> showBlockedHostsDialog()
                    2 -> showPermanentBlockDialog()
                    3 -> showPageErrorsDialog()
                }
            }
            .show()
    }

    private fun toggleDesktopMode() {
        desktopMode = !desktopMode
        applyUserAgent(webView)
        for (popup in popupViews) {
            applyUserAgent(popup)
        }
        activeWebView().reload()
        Toast.makeText(
            this,
            if (desktopMode) "Desktop mode enabled" else "Mobile mode enabled",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showBlockedHostsDialog() {
        val items = synchronized(pageBlockedHosts) { pageBlockedHosts.toTypedArray() }
        if (items.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Blocked Domains")
                .setMessage("No domains were blocked by hosts.txt on this page.")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Blocked on Page")
            .setItems(items) { _, idx ->
                val host = items[idx]
                showBlockedHostActions(host)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showBlockedHostActions(host: String) {
        val options = arrayOf("Allow for session", "Block permanently in browser")
        AlertDialog.Builder(this)
            .setTitle(host)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        if (isDomainInSet(host, EXTRA_BLOCKED_DOMAINS) || isUserBlockedDomain(host)) {
                            Toast.makeText(this, "$host is permanently blocked", Toast.LENGTH_SHORT).show()
                        } else {
                            sessionAllowedHosts.add(host)
                            Toast.makeText(this, "Allowed $host for this session", Toast.LENGTH_SHORT).show()
                            activeWebView().reload()
                        }
                    }
                    1 -> addPermanentDomainBlock(host)
                }
            }
            .show()
    }

    private fun showPermanentBlockDialog() {
        val suggested = guessDomainFromUrl(activeWebView().url)
        val input = EditText(this).apply {
            hint = "example.com or com.example.app"
            setText(suggested ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle("Add Permanent Block")
            .setMessage("Enter a website domain (browser) or Android app package name. This cannot be removed in-app.")
            .setView(input)
            .setPositiveButton("Block Domain") { _, _ ->
                val value = normalizeBlockTarget(input.text.toString()) ?: return@setPositiveButton
                addPermanentDomainBlock(value)
            }
            .setNeutralButton("Block App Package") { _, _ ->
                val value = normalizeBlockTarget(input.text.toString()) ?: return@setNeutralButton
                if (!looksLikePackageName(value)) {
                    Toast.makeText(this, "Invalid Android package name", Toast.LENGTH_SHORT).show()
                    return@setNeutralButton
                }
                val added = AppBlocklist.addPermanentBlock(this, value)
                if (added) {
                    val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                    val admin = DumbphoneDeviceAdminReceiver.getComponentName(this)
                    if (dpm != null && dpm.isDeviceOwnerApp(packageName)) {
                        AppBlocklist.blockPackages(this, dpm, admin, arrayOf(value))
                        Toast.makeText(this, "App blocked permanently: $value", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Saved (not Device Owner): $value", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(this, "Already blocked or protected: $value", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPageErrorsDialog() {
        val snapshot = synchronized(pageErrors) {
            if (pageErrors.isEmpty()) "No console or network errors recorded on this page."
            else pageErrors.takeLast(25).joinToString("\n\n")
        }
        AlertDialog.Builder(this)
            .setTitle("Page / DNS Diagnostics")
            .setMessage(snapshot)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun activeWebView(): WebView = popupViews.lastOrNull() ?: webView

    private fun navigateToInput() {
        val raw = urlInput.text.toString().trim()
        if (raw.isEmpty()) return

        val target = when {
            raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true) -> raw
            !raw.contains(' ') && raw.contains('.') -> "https://$raw"
            else -> "https://duckduckgo.com/?q=${Uri.encode(raw)}"
        }

        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(urlInput.windowToken, 0)
        urlInput.clearFocus()
        activeWebView().loadUrl(target)
    }

    private fun updateNavButtons() {
        val active = activeWebView()
        backButton.isEnabled = active.canGoBack() || popupViews.isNotEmpty()
        forwardButton.isEnabled = active.canGoForward()
    }

    private fun applyUserAgent(wv: WebView) {
        if (defaultMobileUa.isEmpty()) {
            defaultMobileUa = wv.settings.userAgentString
                .replace("; wv)", ")")
                .replace("Version/4.0 ", "")
        }
        wv.settings.userAgentString = if (desktopMode) {
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        } else {
            defaultMobileUa
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(isPopup: Boolean): WebView {
        val wv = WebView(this)
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(wv, true)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            allowContentAccess = true
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            safeBrowsingEnabled = true
        }
        applyUserAgent(wv)

        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimeType)
                    val cookies = CookieManager.getInstance().getCookie(url)
                    if (!cookies.isNullOrEmpty()) addRequestHeader("Cookie", cookies)
                    addRequestHeader("User-Agent", userAgent)
                    val filename = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    setTitle(filename)
                    setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                    )
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                }
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(request)
                Toast.makeText(this, "Downloading file...", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {}
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url ?: return super.shouldInterceptRequest(view, request)
                val host = url.host?.lowercase()
                    ?: return super.shouldInterceptRequest(view, request)
                if (isHostBlocked(host)) {
                    pageBlockedHosts.add(host)
                    if (request.isForMainFrame) {
                        return WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            403,
                            "Blocked",
                            emptyMap(),
                            ByteArrayInputStream(
                                "<html><body><h2>Blocked</h2><p>Domain blocked by policy: $host</p></body></html>"
                                    .toByteArray()
                            )
                        )
                    }
                    val path = url.path?.lowercase().orEmpty()
                    val mime = if (path.endsWith(".js")) "application/javascript" else "text/plain"
                    return WebResourceResponse(
                        mime,
                        "UTF-8",
                        200,
                        "OK",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "about" || scheme == "javascript" || scheme == "blob" || scheme == "data") {
                    return false
                }
                if (scheme == "http" || scheme == "https") {
                    val host = uri.host?.lowercase()
                    if (host != null && isHostBlocked(host)) {
                        pageBlockedHosts.add(host)
                        Toast.makeText(
                            this@FilteredWebViewActivity,
                            "Blocked: $host",
                            Toast.LENGTH_SHORT
                        ).show()
                        return true
                    }
                    return false
                }
                return try {
                    val intent = if (scheme == "intent") {
                        Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                    } else {
                        Intent(Intent.ACTION_VIEW, uri)
                    }
                    startActivity(intent)
                    true
                } catch (_: Exception) {
                    true
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (!isPopup) {
                    pageBlockedHosts.clear()
                    pageErrors.clear()
                }
                if (view == activeWebView() && !urlInput.hasFocus() && url != null) {
                    urlInput.setText(url)
                }
                updateNavButtons()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                CookieManager.getInstance().flush()
                if (view == activeWebView() && !urlInput.hasFocus() && url != null) {
                    urlInput.setText(url)
                }
                updateNavButtons()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                val host = request?.url?.host ?: request?.url?.toString() ?: "unknown"
                val desc = error?.description?.toString() ?: "error ${error?.errorCode}"
                pageErrors.add("NET ${error?.errorCode}: $desc ($host)")
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (view != activeWebView()) return
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    pageErrors.add("JS: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})")
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = createConfiguredWebView(isPopup = true)
                popupViews.add(popup)
                webContainer.addView(
                    popup,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                transport.webView = popup
                resultMsg.sendToTarget()
                updateNavButtons()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                if (window != null) {
                    closePopup(window)
                }
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) return false
                AlertDialog.Builder(this@FilteredWebViewActivity)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) return false
                AlertDialog.Builder(this@FilteredWebViewActivity)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                if (isFinishing || isDestroyed) return false
                val input = EditText(this@FilteredWebViewActivity).apply {
                    setText(defaultValue ?: "")
                }
                AlertDialog.Builder(this@FilteredWebViewActivity)
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm(input.text.toString()) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val chooserIntent = fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                    fileChooserLauncher.launch(chooserIntent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }
        }

        return wv
    }

    private fun closePopup(popup: WebView) {
        if (!popupViews.remove(popup)) return
        webContainer.removeView(popup)
        popup.destroy()
        val currentUrl = activeWebView().url
        if (!urlInput.hasFocus() && currentUrl != null) {
            urlInput.setText(currentUrl)
        }
        updateNavButtons()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.toString()?.let { url ->
            webView.loadUrl(url)
        }
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        loadJob?.cancel()
        for (popup in popupViews.toList()) {
            webContainer.removeView(popup)
            popup.destroy()
        }
        popupViews.clear()
        webView.destroy()
        super.onDestroy()
    }

    private fun isHostBlocked(host: String): Boolean {
        if (isDomainInSet(host, EXTRA_BLOCKED_DOMAINS)) return true
        if (isUserBlockedDomain(host)) return true
        if (isDomainInSet(host, sessionAllowedHosts)) return false
        return isDomainInSet(host, blockedHosts)
    }

    private fun isUserBlockedDomain(host: String): Boolean {
        return isDomainInSet(host, userBlockedDomains)
    }

    private fun loadUserBlockedDomains() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getStringSet(KEY_USER_BLOCKED_DOMAINS, emptySet()) ?: emptySet()
        userBlockedDomains.clear()
        userBlockedDomains.addAll(saved.mapNotNull { normalizeBlockTarget(it) })
    }

    private fun addPermanentDomainBlock(host: String) {
        val normalized = normalizeBlockTarget(host) ?: return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_USER_BLOCKED_DOMAINS, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (!current.add(normalized)) {
            Toast.makeText(this, "$normalized is already blocked", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit().putStringSet(KEY_USER_BLOCKED_DOMAINS, current).apply()
        userBlockedDomains.add(normalized)
        sessionAllowedHosts.remove(normalized)
        Toast.makeText(this, "Blocked permanently in browser: $normalized", Toast.LENGTH_SHORT).show()
        activeWebView().reload()
    }

    private fun guessDomainFromUrl(url: String?): String? {
        val host = try {
            Uri.parse(url ?: return null).host?.lowercase()
        } catch (_: Exception) {
            null
        } ?: return null
        return normalizeBlockTarget(host)
    }

    private fun normalizeBlockTarget(raw: String): String? {
        var value = raw.trim().lowercase()
        if (value.isEmpty()) return null
        if (value.startsWith("http://") || value.startsWith("https://")) {
            value = Uri.parse(value).host?.lowercase().orEmpty()
        }
        value = value.removePrefix("*.").trim().trimEnd('.')
        if (value.isEmpty() || value.contains(' ') || value.contains('/')) return null
        return value
    }

    private fun looksLikePackageName(value: String): Boolean {
        return value.matches(Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+$"))
    }

    private fun isDomainInSet(host: String, domainSet: Set<String>): Boolean {
        if (domainSet.contains(host)) return true
        var current = host
        while (true) {
            val dot = current.indexOf('.')
            if (dot < 0 || dot + 1 >= current.length) break
            current = current.substring(dot + 1)
            if (domainSet.contains(current)) return true
        }
        return false
    }

    private fun loadBlocklist() {
        loadJob = CoroutineScope(Dispatchers.IO).launch {
            val localHosts = File(filesDir, "hosts.txt")
            val stream = if (localHosts.exists()) localHosts.inputStream() else assets.open("hosts.txt")
            val parsedHosts = HashSet<String>(200000)

            stream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("0.0.0.0 ")) {
                        val parts = line.split(" ")
                        if (parts.size >= 2) {
                            val domain = parts[1].trim().lowercase()
                            if (domain.isNotEmpty() && domain != "0.0.0.0") {
                                parsedHosts.add(domain)
                            }
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                blockedHosts.clear()
                blockedHosts.addAll(parsedHosts)
            }
        }
    }
}
