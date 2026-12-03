/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 */
package com.paradox.vm.vspace

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Milestone 21: Isolated In-VM Browser & OAuth / CustomTabs Handler (`:vbrowser` process).
 *
 * Keeps external `ACTION_VIEW http(s)://` and CustomTabs login flows (e.g. DeepSeek OAuth,
 * Google/GitHub/Discord web login, links inside games and social apps) 100% INSIDE Paradox VM
 * instead of escaping out to the host phone's browser (Opera Mini, host Chrome, vivo Browser):
 *  - Runs in dedicated `:vbrowser` process with isolated `paradox_vbrowser` WebView storage so
 *    cookies and logins NEVER leak to or from the host phone's browsers.
 *  - Leaves the calling guest app's `:vpX` process 100% ALIVE underneath on the same task stack,
 *    preserving in-memory OAuth state, PKCE verifiers, and `onActivityResult` tokens.
 *  - Strips `; wv` / `Version/4.0` from the WebView User-Agent so Google Sign-In & OAuth pages
 *    do not block login with `403 disallowed_useragent`.
 *  - Supports OAuth popup windows (`window.open` / `onCreateWindow` / `onCloseWindow`).
 *  - Automatically intercepts custom-scheme & `intent://` OAuth callbacks (e.g. `deepseek://...`)
 *    and routes them straight back into the calling `:vpX` guest Activity!
 */
class VirtualBrowserActivity : Activity() {

    enum class NavAction {
        ALLOW_IN_WEBVIEW,
        REDIRECT_TO_GUEST,
        LOAD_FALLBACK_URL,
        BLOCK_HOST_ESCAPE,
    }

    data class NavDecision(
        val action: NavAction,
        val targetUrl: String = "",
        val callbackScheme: String = "",
    )

    companion object {
        const val EXTRA_URL = "paradox.vbrowser.URL"
        const val EXTRA_VM_ID = "paradox.vbrowser.VM_ID"
        const val EXTRA_CALLER_PKG = "paradox.vbrowser.CALLER_PKG"
        const val EXTRA_CALLER_LABEL = "paradox.vbrowser.CALLER_LABEL"
        const val EXTRA_CALLER_SLOT = "paradox.vbrowser.CALLER_SLOT"
        const val EXTRA_CALLER_LAUNCHER = "paradox.vbrowser.CALLER_LAUNCHER"
        const val EXTRA_CALLER_TOP_ACTIVITY = "paradox.vbrowser.CALLER_TOP_ACTIVITY"
        const val EXTRA_CALLER_TOP_STUB = "paradox.vbrowser.CALLER_TOP_STUB"
        const val EXTRA_CALLER_SCHEME_KEYS = "paradox.vbrowser.CALLER_SCHEME_KEYS"
        const val EXTRA_CALLER_SCHEME_VALS = "paradox.vbrowser.CALLER_SCHEME_VALS"

        private const val DEFAULT_HOME_URL = "https://www.google.com/"

        /**
         * Pure JVM-testable User-Agent sanitizer: removes Android WebView `; wv` marker and
         * `Version/4.0 ` so Google OAuth / Cloudflare / modern sign-in flows accept the in-VM
         * browser instead of rejecting it with `403 disallowed_useragent`.
         */
        internal fun sanitizeWebViewUserAgent(rawUa: String?): String {
            val base = rawUa?.trim().orEmpty()
            if (base.isEmpty()) {
                return "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            }
            return base
                .replace("; wv)", ")")
                .replace("; wv;", ";")
                .replace(Regex("\\bVersion/\\d+\\.\\d+\\s*"), "")
                .replace(Regex("\\s{2,}"), " ")
                .trim()
        }

        /**
         * Pure JVM-testable navigation classifier: keeps all `http`/`https` traffic inside the
         * in-VM WebView, extracts `S.browser_fallback_url` from `intent://` URLs when appropriate,
         * and routes custom-scheme OAuth callbacks directly back to the calling guest app.
         */
        internal fun classifyNavigationUrl(
            rawUrl: String?,
            callerPkg: String,
            callerSchemes: Set<String>,
        ): NavDecision {
            val url = rawUrl?.trim().orEmpty()
            if (url.isEmpty()) return NavDecision(NavAction.BLOCK_HOST_ESCAPE)

            val colonIdx = url.indexOf(':')
            if (colonIdx <= 0) return NavDecision(NavAction.ALLOW_IN_WEBVIEW, url)
            val scheme = url.substring(0, colonIdx).lowercase()

            when (scheme) {
                "http", "https", "about", "javascript", "data", "blob" -> {
                    return NavDecision(NavAction.ALLOW_IN_WEBVIEW, url)
                }
                "intent" -> {
                    val intentScheme = extractIntentParam(url, "scheme").lowercase()
                    val intentPkg = extractIntentParam(url, "package")
                    val fallback = extractIntentParam(url, "S.browser_fallback_url")
                    val decodedFallback = decodeUriComponent(fallback)

                    // If the intent:// URI targets the calling guest app or one of its registered custom schemes,
                    // reconstruct a clean callback URL and deliver it back to the live guest in :vpX!
                    val matchesCaller = (callerPkg.isNotBlank() && intentPkg == callerPkg) ||
                        (intentScheme.isNotBlank() && intentScheme != "http" && intentScheme != "https" && intentScheme in callerSchemes)
                    if (matchesCaller) {
                        val hashIdx = url.indexOf("#Intent;")
                        val body = if (hashIdx > "intent://".length) url.substring("intent://".length, hashIdx) else ""
                        val reconstructed = if (intentScheme.isNotBlank()) "$intentScheme://$body" else url
                        return NavDecision(NavAction.REDIRECT_TO_GUEST, reconstructed, intentScheme)
                    }
                    if (decodedFallback.startsWith("http://", ignoreCase = true) ||
                        decodedFallback.startsWith("https://", ignoreCase = true)
                    ) {
                        return NavDecision(NavAction.LOAD_FALLBACK_URL, decodedFallback)
                    }
                    if (intentScheme == "http" || intentScheme == "https") {
                        val hashIdx = url.indexOf("#Intent;")
                        val body = if (hashIdx > "intent://".length) url.substring("intent://".length, hashIdx) else ""
                        if (body.isNotBlank()) {
                            return NavDecision(NavAction.LOAD_FALLBACK_URL, "$intentScheme://$body")
                        }
                    }
                    // If the caller exists and intent uses a non-http custom scheme, try delivering back to caller
                    if (callerPkg.isNotBlank() && intentScheme.isNotBlank() && intentScheme != "http" && intentScheme != "https") {
                        val hashIdx = url.indexOf("#Intent;")
                        val body = if (hashIdx > "intent://".length) url.substring("intent://".length, hashIdx) else ""
                        return NavDecision(NavAction.REDIRECT_TO_GUEST, "$intentScheme://$body", intentScheme)
                    }
                    return NavDecision(NavAction.BLOCK_HOST_ESCAPE)
                }
                "tel", "mailto", "sms", "smsto", "geo", "market" -> {
                    return if (scheme in callerSchemes && callerPkg.isNotBlank()) {
                        NavDecision(NavAction.REDIRECT_TO_GUEST, url, scheme)
                    } else {
                        NavDecision(NavAction.BLOCK_HOST_ESCAPE)
                    }
                }
                else -> {
                    // Custom app/OAuth callback scheme (e.g. deepseek://, com.googleusercontent.apps.xxx://, oauth://)
                    return if (callerPkg.isNotBlank()) {
                        NavDecision(NavAction.REDIRECT_TO_GUEST, url, scheme)
                    } else {
                        NavDecision(NavAction.BLOCK_HOST_ESCAPE)
                    }
                }
            }
        }

        private fun extractIntentParam(intentUrl: String, key: String): String {
            val idx = intentUrl.indexOf("#Intent;")
            if (idx < 0) return ""
            val fragment = intentUrl.substring(idx + "#Intent;".length)
            val prefix = "$key="
            for (part in fragment.split(';')) {
                if (part.startsWith(prefix)) {
                    return part.substring(prefix.length)
                }
            }
            return ""
        }

        private fun decodeUriComponent(raw: String): String {
            if (raw.isEmpty() || '%' !in raw) return raw
            return runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
    }

    private lateinit var webContainer: FrameLayout
    private lateinit var mainWebView: WebView
    private var popupWebView: WebView? = null
    private lateinit var titleView: TextView
    private lateinit var urlView: TextView
    private lateinit var backBtn: TextView
    private lateinit var forwardBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var progressBar: ProgressBar

    private var vmId: String = "default"
    private var callerPkg: String = ""
    private var callerLabel: String = ""
    private var callerSlot: Int = 0
    private var callerLauncher: String = ""
    private var callerTopActivity: String = ""
    private var callerTopStub: String = ""
    private val callerSchemeMap = LinkedHashMap<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.statusBarColor = Color.parseColor("#0F172A")
        window.navigationBarColor = Color.parseColor("#0F172A")

        readLaunchExtras(intent)
        setContentView(buildBrowserLayout())

        val initialUrl = intent.getStringExtra(EXTRA_URL)?.trim().orEmpty()
            .takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            ?: DEFAULT_HOME_URL

        VirtualSpaceDebugger.log(
            "VBROWSER",
            "Opened in-VM VirtualBrowserActivity for $callerPkg (slot=:vp$callerSlot, schemes=${callerSchemeMap.keys.size}) -> ${initialUrl.take(96)}",
            applicationContext,
        )
        updateHeader(callerLabel.ifBlank { "Paradox VM Browser" }, initialUrl)
        mainWebView.loadUrl(initialUrl)
    }

    override fun onNewIntent(newIntent: Intent?) {
        super.onNewIntent(newIntent)
        if (newIntent == null) return
        setIntent(newIntent)
        readLaunchExtras(newIntent)
        val nextUrl = newIntent.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        if (nextUrl.startsWith("http://", ignoreCase = true) || nextUrl.startsWith("https://", ignoreCase = true)) {
            closePopupIfOpen()
            mainWebView.loadUrl(nextUrl)
        }
    }

    private fun readLaunchExtras(src: Intent?) {
        if (src == null) return
        vmId = src.getStringExtra(EXTRA_VM_ID).orEmpty().ifBlank { "default" }
        callerPkg = src.getStringExtra(EXTRA_CALLER_PKG).orEmpty()
        callerLabel = src.getStringExtra(EXTRA_CALLER_LABEL).orEmpty()
        callerSlot = src.getIntExtra(EXTRA_CALLER_SLOT, 0)
        callerLauncher = src.getStringExtra(EXTRA_CALLER_LAUNCHER).orEmpty()
        callerTopActivity = src.getStringExtra(EXTRA_CALLER_TOP_ACTIVITY).orEmpty()
        callerTopStub = src.getStringExtra(EXTRA_CALLER_TOP_STUB).orEmpty()
        callerSchemeMap.clear()
        val keys = src.getStringArrayListExtra(EXTRA_CALLER_SCHEME_KEYS)
        val vals = src.getStringArrayListExtra(EXTRA_CALLER_SCHEME_VALS)
        if (keys != null && vals != null) {
            val n = minOf(keys.size, vals.size)
            for (i in 0 until n) {
                val k = keys[i]?.trim()?.lowercase().orEmpty()
                val v = vals[i]?.trim().orEmpty()
                if (k.isNotBlank() && v.isNotBlank()) callerSchemeMap[k] = v
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildBrowserLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Top toolbar
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val closeBtn = makeToolbarButton("✕") {
            setResult(RESULT_CANCELED)
            finish()
        }
        backBtn = makeToolbarButton("←") {
            val active = popupWebView ?: mainWebView
            if (active.canGoBack()) {
                active.goBack()
            } else if (popupWebView != null) {
                closePopupIfOpen()
            }
        }
        forwardBtn = makeToolbarButton("→") {
            val active = popupWebView ?: mainWebView
            if (active.canGoForward()) active.goForward()
        }
        reloadBtn = makeToolbarButton("↻") {
            val active = popupWebView ?: mainWebView
            active.reload()
        }

        val addressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = dp(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, dp(4), 0)
            }
        }

        titleView = TextView(this).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "Paradox VM Browser"
        }
        urlView = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            text = "VM Isolated"
        }
        addressBox.addView(titleView)
        addressBox.addView(urlView)

        toolbar.addView(closeBtn)
        toolbar.addView(backBtn)
        toolbar.addView(addressBox)
        toolbar.addView(forwardBtn)
        toolbar.addView(reloadBtn)

        // Slim cyan progress bar
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(3),
            )
        }

        webContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        mainWebView = createConfiguredWebView(isPopup = false)
        webContainer.addView(
            mainWebView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        root.addView(toolbar)
        root.addView(progressBar)
        root.addView(webContainer)
        return root
    }

    private fun makeToolbarButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            val size = dp(36)
            layoutParams = LinearLayout.LayoutParams(size, size)
            setOnClickListener { onClick() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(isPopup: Boolean): WebView {
        return WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                loadsImagesAutomatically = true
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(true)
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = sanitizeWebViewUserAgent(userAgentString)
            }
            runCatching {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString() ?: return false
                    return handleNavigation(view ?: this@apply, target)
                }

                @Suppress("DEPRECATION")
                @Deprecated("Deprecated in API 24")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    return handleNavigation(view ?: this@apply, url.orEmpty())
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    updateHeader(view?.title, url)
                    updateNavButtons()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    updateHeader(view?.title, url)
                    updateNavButtons()
                    runCatching { CookieManager.getInstance().flush() }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress in 1..99) {
                        progressBar.visibility = View.VISIBLE
                        progressBar.progress = newProgress
                    } else {
                        progressBar.visibility = View.GONE
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    updateHeader(title, view?.url)
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    closePopupIfOpen()
                    val popup = createConfiguredWebView(isPopup = true)
                    popupWebView = popup
                    webContainer.addView(
                        popup,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    transport.webView = popup
                    resultMsg.sendToTarget()
                    updateNavButtons()
                    return true
                }

                override fun onCloseWindow(window: WebView?) {
                    if (isPopup || window === popupWebView) {
                        closePopupIfOpen()
                    }
                }
            }
        }
    }

    private fun handleNavigation(view: WebView, url: String): Boolean {
        val decision = classifyNavigationUrl(url, callerPkg, callerSchemeMap.keys)
        return when (decision.action) {
            NavAction.ALLOW_IN_WEBVIEW -> false
            NavAction.LOAD_FALLBACK_URL -> {
                if (decision.targetUrl.isNotBlank()) {
                    view.loadUrl(decision.targetUrl)
                }
                true
            }
            NavAction.REDIRECT_TO_GUEST -> {
                deliverCallbackToGuest(decision.targetUrl, decision.callbackScheme)
                true
            }
            NavAction.BLOCK_HOST_ESCAPE -> {
                VirtualSpaceDebugger.warn(
                    "VBROWSER",
                    "Blocked external host-escape URL in VirtualBrowserActivity: ${url.take(96)}",
                    applicationContext,
                )
                true
            }
        }
    }

    private fun deliverCallbackToGuest(callbackUrl: String, scheme: String) {
        if (callerPkg.isBlank() || callbackUrl.isBlank()) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        val uri = runCatching { Uri.parse(callbackUrl) }.getOrNull() ?: run {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        val targetActivity = callerSchemeMap[scheme.lowercase()]
            ?.takeIf { it.isNotBlank() }
            ?: callerTopActivity.takeIf { it.isNotBlank() }
            ?: callerLauncher

        val callbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (targetActivity.isNotBlank()) {
                component = ComponentName(callerPkg, targetActivity)
            } else {
                `package` = callerPkg
            }
        }

        VirtualSpaceDebugger.log(
            "VBROWSER",
            "Routing OAuth/deep-link callback ($scheme://) back to $callerPkg/$targetActivity in :vp$callerSlot",
            applicationContext,
        )

        runCatching { CookieManager.getInstance().flush() }

        // Deliver directly into the calling guest's live :vpX StubActivity!
        val deliverToSameTop = targetActivity.isNotBlank() &&
            targetActivity == callerTopActivity &&
            callerTopStub.isNotBlank()

        val stubIntent = if (deliverToSameTop) {
            Intent().apply {
                component = ComponentName(packageName, callerTopStub)
                putExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT, callbackIntent)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        } else {
            val stdStub = StubActivityRegistry.standardStubForSlot(callerSlot)
            Intent(this, stdStub).apply {
                putExtra(VirtualSpaceRuntime.EXTRA_STUB_TARGET_INTENT, callbackIntent)
            }
        }

        setResult(RESULT_OK, callbackIntent)
        runCatching { startActivity(stubIntent) }
            .onFailure { err ->
                VirtualSpaceDebugger.warn("VBROWSER", "Callback handoff warning: ${err.message}", applicationContext)
            }
        finish()
    }

    private fun updateHeader(pageTitle: String?, pageUrl: String?) {
        val cleanTitle = pageTitle?.trim().orEmpty().takeIf { it.isNotBlank() && it != "about:blank" }
            ?: callerLabel.ifBlank { "Paradox VM Browser" }
        titleView.text = cleanTitle

        val rawUrl = pageUrl?.trim().orEmpty()
        val host = runCatching { Uri.parse(rawUrl).host.orEmpty() }.getOrDefault("")
        val lock = if (rawUrl.startsWith("https://", ignoreCase = true)) "🔒 " else ""
        urlView.text = if (host.isNotBlank()) {
            "${lock}$host · VM Isolated"
        } else {
            "VM Isolated Browser"
        }
    }

    private fun updateNavButtons() {
        val active = popupWebView ?: mainWebView
        backBtn.alpha = if (active.canGoBack() || popupWebView != null) 1.0f else 0.35f
        forwardBtn.alpha = if (active.canGoForward()) 1.0f else 0.35f
    }

    private fun closePopupIfOpen() {
        val popup = popupWebView ?: return
        popupWebView = null
        webContainer.removeView(popup)
        runCatching {
            popup.stopLoading()
            popup.destroy()
        }
        updateNavButtons()
        updateHeader(mainWebView.title, mainWebView.url)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val popup = popupWebView
            if (popup != null) {
                if (popup.canGoBack()) {
                    popup.goBack()
                } else {
                    closePopupIfOpen()
                }
                return true
            }
            if (mainWebView.canGoBack()) {
                mainWebView.goBack()
                return true
            }
            setResult(RESULT_CANCELED)
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        closePopupIfOpen()
        runCatching {
            mainWebView.stopLoading()
            mainWebView.destroy()
        }
        super.onDestroy()
    }
}
