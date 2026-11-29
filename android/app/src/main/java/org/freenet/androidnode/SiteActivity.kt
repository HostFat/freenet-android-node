package org.freenet.androidnode

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import java.io.ByteArrayInputStream

/**
 * Shows one Freenet contract in a WebView. A dedicated Activity keeps the
 * WebView out of Compose interop and restricts navigation to the local node.
 */
class SiteActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var loadingOverlay: View
    private lateinit var loadingLabelView: TextView
    private lateinit var backButton: Button
    private lateinit var forwardButton: Button
    private lateinit var refreshButton: Button
    private var currentUrl = ""
    private var pageTitle = ""
    private var lastLoadedTitle = ""
    private var pageLoaded = false
    private var isLoading = false
    private var canAddSite = false
    private var documentStartShimInstalled = false
    private var renderProcessGone = false
    private var savedUrls: Set<String> = emptySet()
    private var savedSiteNamesByRoot: Map<String, String> = emptyMap()
    private var popup: WebView? = null
    private var activeJsDialog: AlertDialog? = null
    private var activeJsResult: JsResult? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_site)
        val rawUrl = intent.getStringExtra(EXTRA_URL) ?: run {
            finish()
            return
        }
        val url = FreenetOpenLink.toLocalUrl(rawUrl) ?: rawUrl
        val initialUri = runCatching { Uri.parse(url) }.getOrNull()
        if (initialUri == null || !isAllowedLoopbackUri(initialUri)) {
            finish()
            return
        }
        val sites = FreenetSites.load(this)
        savedUrls = sites.map { it.url.trimEnd('/') }.toSet()
        savedSiteNamesByRoot = buildSavedSiteNamesByRoot(sites)
        pageTitle = intent.getStringExtra(EXTRA_NAME).orEmpty().ifBlank {
            savedNameForUrl(url).orEmpty()
        }
        lastLoadedTitle = pageTitle
        currentUrl = url

        titleView = findViewById(R.id.site_title)
        statusView = findViewById(R.id.site_status)
        progressBar = findViewById(R.id.site_progress)
        loadingOverlay = findViewById(R.id.site_loading_overlay)
        loadingLabelView = findViewById(R.id.site_loading_label)
        backButton = findViewById(R.id.site_back)
        forwardButton = findViewById(R.id.site_forward)
        refreshButton = findViewById(R.id.site_refresh)
        titleView.text = pageTitle.ifBlank { getString(R.string.site_loading) }
        titleView.setOnClickListener { showFullTitle() }
        backButton.setOnClickListener {
            if (renderProcessGone) return@setOnClickListener
            if (isLoading && loadingOverlay.visibility == View.VISIBLE && webView.url != null) {
                cancelPendingLoad()
            } else if (webView.canGoBack()) {
                webView.goBack()
            }
        }
        forwardButton.setOnClickListener {
            if (!renderProcessGone && webView.canGoForward()) webView.goForward()
        }
        refreshButton.setOnClickListener {
            if (renderProcessGone) {
                recreate()
                return@setOnClickListener
            }
            if (isLoading) {
                cancelPendingLoad()
            } else {
                val targetUrl = webView.url ?: currentUrl
                beginLoading(
                    targetUrl = targetUrl,
                    showOverlay = true,
                    overlayAlpha = REFRESH_OVERLAY_ALPHA,
                    updateHeaderTitle = false,
                    preferredName = pageTitle.ifBlank { null },
                )
                if (webView.url == null) {
                    webView.loadUrl(currentUrl)
                } else {
                    webView.reload()
                }
            }
        }
        findViewById<Button>(R.id.site_menu).setOnClickListener { button ->
            val menu = PopupMenu(this, button)
            if (canAddSite) {
                menu.menu.add(0, MENU_ADD, 0, getString(R.string.add_this_site))
            }
            menu.menu.add(0, MENU_BROWSER, 1, getString(R.string.open_in_browser))
            menu.menu.add(0, MENU_CLOSE, 2, getString(R.string.config_close))
            menu.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_ADD -> addCurrentSite()
                    MENU_BROWSER -> {
                        val activeUrl = if (renderProcessGone) currentUrl else (webView.url ?: currentUrl)
                        val target = runCatching { Uri.parse(activeUrl) }.getOrNull()
                        if (target != null && isHttpOrHttps(target)) {
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, target)) }
                        }
                    }
                    MENU_CLOSE -> finish()
                }
                true
            }
            menu.show()
        }

        webView = findViewById(R.id.site_webview)
        configureWebView()
        updateHistoryButtons()
        onBackPressedDispatcher.addCallback(this) {
            if (!renderProcessGone && isLoading && loadingOverlay.visibility == View.VISIBLE && webView.url != null) {
                cancelPendingLoad()
            } else if (!renderProcessGone && webView.canGoBack()) {
                webView.goBack()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
        beginLoading(
            targetUrl = url,
            showOverlay = true,
            overlayAlpha = FULL_OVERLAY_ALPHA,
            updateHeaderTitle = pageTitle.isBlank(),
            preferredName = pageTitle.ifBlank { null },
        )
        webView.loadUrl(url)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    NOTIFICATION_SHIM_JS,
                    setOf(LOOPBACK_ORIGIN),
                )
                documentStartShimInstalled = true
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                if (!request.isForMainFrame) return false
                val uri = request.url
                if (isAllowedLoopbackUri(uri)) {
                    onStartingNavigation(uri.toString())
                    return false
                }
                val localUrl = FreenetOpenLink.toLocalUrl(uri)
                if (localUrl != null) {
                    onStartingNavigation(localUrl)
                    view.loadUrl(localUrl)
                    return true
                }
                if (request.hasGesture() && isHttpOrHttps(uri)) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val uri = request.url
                val scheme = uri.scheme?.lowercase()
                val network = scheme == "http" || scheme == "https"
                return if (!network || isAllowedLoopbackUri(uri)) {
                    null
                } else {
                    blockedResponse()
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (!documentStartShimInstalled) {
                    view.evaluateJavascript(NOTIFICATION_SHIM_JS, null)
                }
                val previousUrl = currentUrl
                if (url != null) currentUrl = url
                pageLoaded = false
                statusView.visibility = View.GONE
                if (!isLoading) {
                    val crossSite = isDifferentContract(previousUrl, url)
                    beginLoading(
                        targetUrl = url,
                        showOverlay = crossSite,
                        overlayAlpha = FULL_OVERLAY_ALPHA,
                        updateHeaderTitle = crossSite,
                    )
                } else {
                    updateSiteActions()
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                if (url != null) currentUrl = url
                hideLoadingOverlay()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                updateHistoryButtons()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (url != null) currentUrl = url
                pageLoaded = true
                finishLoading()
                view.evaluateJavascript("document.title") { raw ->
                    val title = decodeJsStringResult(raw)
                    if (!title.isNullOrBlank()) {
                        pageTitle = title
                        lastLoadedTitle = title
                        titleView.text = title
                    } else if (titleView.text == getString(R.string.site_loading)) {
                        val fallback = savedNameForUrl(currentUrl)
                            ?: contractRoot(currentUrl).orEmpty()
                        pageTitle = fallback
                        lastLoadedTitle = fallback
                        titleView.text = fallback
                    } else {
                        lastLoadedTitle = pageTitle
                    }
                    updateSiteActions()
                }
                updateSiteActions()
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    pageLoaded = false
                    finishLoading()
                    if (titleView.text == getString(R.string.site_loading)) {
                        val fallback = savedNameForUrl(currentUrl).orEmpty()
                        pageTitle = fallback
                        titleView.text = fallback
                    }
                    statusView.text = getString(
                        R.string.site_load_error,
                        "${error.errorCode}: ${error.description}",
                        currentUrl,
                    )
                    statusView.visibility = View.VISIBLE
                    updateSiteActions()
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                Log.w(TAG, "WebView render process gone (didCrash=${detail.didCrash()})")
                renderProcessGone = true
                pageLoaded = false
                dismissActiveJsDialog()
                finishLoading()
                (view.parent as? ViewGroup)?.removeView(view)
                runCatching { view.destroy() }
                statusView.text = getString(R.string.site_renderer_crashed)
                statusView.visibility = View.VISIBLE
                updateSiteActions()
                return true
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (!isLoading) return
                if (newProgress in 1..99) {
                    progressBar.isIndeterminate = false
                    progressBar.progress = newProgress
                } else if (newProgress >= 100) {
                    progressBar.isIndeterminate = false
                    progressBar.progress = 100
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                // Deny WebView permission prompts (e.g. camera/mic/notifications) promptly
                // so pages never hang waiting on an unhandled host dialog.
                request.deny()
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?,
            ) {
                callback?.invoke(origin, false, false)
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult,
            ): Boolean = showJsDialog(
                message = message,
                result = result,
                confirmable = false,
            )

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult,
            ): Boolean = showJsDialog(
                message = message,
                result = result,
                confirmable = true,
            )

            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult,
            ): Boolean = showJsDialog(
                message = message,
                result = result,
                confirmable = true,
            )

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult,
            ): Boolean {
                dismissActiveJsDialog()
                if (isFinishing || isDestroyed) {
                    result.cancel()
                    return true
                }
                val input = EditText(this@SiteActivity).apply {
                    setText(defaultValue.orEmpty())
                }
                var handled = false
                fun finishPrompt(confirmed: Boolean) {
                    if (handled) return
                    handled = true
                    if (activeJsResult === result) {
                        activeJsResult = null
                        activeJsDialog = null
                    }
                    if (confirmed) {
                        result.confirm(input.text?.toString().orEmpty())
                    } else {
                        result.cancel()
                    }
                }
                activeJsResult = result
                activeJsDialog = AlertDialog.Builder(this@SiteActivity)
                    .setMessage(message.orEmpty())
                    .setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ -> finishPrompt(true) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> finishPrompt(false) }
                    .setOnCancelListener { finishPrompt(false) }
                    .show()
                return true
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                if (!isUserGesture) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                this@SiteActivity.popup?.destroy()
                val popupView = WebView(this@SiteActivity)
                this@SiteActivity.popup = popupView
                popupView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        childView: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                        val uri = request.url
                        val localUrl = FreenetOpenLink.toLocalUrl(uri)
                        when {
                            isAllowedLoopbackUri(uri) -> {
                                val target = uri.toString()
                                onStartingNavigation(target)
                                view.loadUrl(target)
                            }
                            localUrl != null -> {
                                onStartingNavigation(localUrl)
                                view.loadUrl(localUrl)
                            }
                            isHttpOrHttps(uri) -> runCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, uri))
                            }
                        }
                        popupView.destroy()
                        if (this@SiteActivity.popup === popupView) {
                            this@SiteActivity.popup = null
                        }
                        return true
                    }

                    override fun shouldInterceptRequest(
                        childView: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? = blockedResponse()
                }
                transport.webView = popupView
                resultMsg.sendToTarget()
                return true
            }

            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.e(TAG, message.message())
                }
                return true
            }
        }
    }

    private fun showJsDialog(
        message: String?,
        result: JsResult,
        confirmable: Boolean,
    ): Boolean {
        dismissActiveJsDialog()
        if (isFinishing || isDestroyed) {
            result.cancel()
            return true
        }
        var handled = false
        fun finishDialog(confirmed: Boolean) {
            if (handled) return
            handled = true
            if (activeJsResult === result) {
                activeJsResult = null
                activeJsDialog = null
            }
            if (confirmed) result.confirm() else result.cancel()
        }
        activeJsResult = result
        val builder = AlertDialog.Builder(this)
            .setMessage(message.orEmpty())
            .setPositiveButton(android.R.string.ok) { _, _ -> finishDialog(true) }
            .setOnCancelListener { finishDialog(false) }
        if (confirmable) {
            builder.setNegativeButton(android.R.string.cancel) { _, _ -> finishDialog(false) }
        }
        activeJsDialog = builder.show()
        return true
    }

    private fun dismissActiveJsDialog() {
        val pendingResult = activeJsResult
        val pendingDialog = activeJsDialog
        activeJsResult = null
        activeJsDialog = null
        pendingResult?.cancel()
        runCatching { pendingDialog?.dismiss() }
    }

    private fun onStartingNavigation(targetUrl: String) {
        if (isSameDocumentFragmentNavigation(currentUrl, targetUrl)) return
        val crossSite = isDifferentContract(currentUrl, targetUrl)
        beginLoading(
            targetUrl = targetUrl,
            showOverlay = crossSite,
            overlayAlpha = FULL_OVERLAY_ALPHA,
            updateHeaderTitle = crossSite,
        )
    }

    private fun beginLoading(
        targetUrl: String?,
        showOverlay: Boolean,
        overlayAlpha: Float,
        updateHeaderTitle: Boolean,
        preferredName: String? = null,
    ) {
        isLoading = true
        statusView.visibility = View.GONE
        progressBar.isIndeterminate = true
        progressBar.progress = 0
        progressBar.visibility = View.VISIBLE
        refreshButton.text = "✕"
        refreshButton.contentDescription = getString(R.string.stop_loading_site)

        val knownName = preferredName?.takeIf { it.isNotBlank() } ?: savedNameForUrl(targetUrl)
        if (updateHeaderTitle) {
            pageTitle = knownName.orEmpty()
            titleView.text = loadingDisplayTitle(
                targetUrl = targetUrl,
                savedSiteNamesByRoot = savedSiteNamesByRoot,
                fallbackTitle = getString(R.string.site_loading),
            )
        }
        if (showOverlay) {
            loadingOverlay.alpha = overlayAlpha
            loadingLabelView.text = if (knownName != null) {
                getString(R.string.site_loading_named, knownName)
            } else {
                getString(R.string.site_loading)
            }
            loadingOverlay.visibility = View.VISIBLE
        }
        updateSiteActions()
    }

    private fun cancelPendingLoad() {
        if (!renderProcessGone) {
            webView.stopLoading()
        }
        finishLoading()
        if (lastLoadedTitle.isNotBlank() && titleView.text != lastLoadedTitle) {
            pageTitle = lastLoadedTitle
            titleView.text = lastLoadedTitle
        }
    }

    private fun hideLoadingOverlay() {
        loadingOverlay.visibility = View.GONE
    }

    private fun finishLoading() {
        isLoading = false
        progressBar.visibility = View.GONE
        loadingOverlay.visibility = View.GONE
        refreshButton.text = "↻"
        refreshButton.contentDescription = getString(R.string.refresh_site)
        updateSiteActions()
    }

    private fun savedNameForUrl(url: String?): String? =
        contractRoot(url)?.trimEnd('/')?.let { savedSiteNamesByRoot[it] }?.takeIf { it.isNotBlank() }

    private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        403,
        "Blocked",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0)),
    )

    private fun updateSiteActions() {
        updateHistoryButtons()
        val root = contractRoot(currentUrl)
        canAddSite = !renderProcessGone && root != null && pageLoaded && root.trimEnd('/') !in savedUrls
    }

    private fun updateHistoryButtons() {
        if (!::webView.isInitialized) return
        if (renderProcessGone) {
            backButton.isEnabled = false
            forwardButton.isEnabled = false
            backButton.alpha = 0.35f
            forwardButton.alpha = 0.35f
            return
        }
        val canCancelOverlay = isLoading &&
            loadingOverlay.visibility == View.VISIBLE &&
            webView.url != null
        backButton.isEnabled = canCancelOverlay || webView.canGoBack()
        forwardButton.isEnabled = webView.canGoForward()
        backButton.alpha = if (backButton.isEnabled) 1f else 0.35f
        forwardButton.alpha = if (forwardButton.isEnabled) 1f else 0.35f
    }

    private fun addCurrentSite() {
        val root = contractRoot(currentUrl) ?: return
        val name = pageTitle.ifBlank { root }
        val updated = FreenetSites.add(this, name, root)
        savedUrls = updated.map { it.url.trimEnd('/') }.toSet()
        savedSiteNamesByRoot = buildSavedSiteNamesByRoot(updated)
        updateSiteActions()
    }

    private fun showFullTitle() {
        val title = pageTitle.ifBlank { titleView.text?.toString().orEmpty() }
        if (title.isBlank()) return
        AlertDialog.Builder(this)
            .setMessage(title)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    override fun onPause() {
        if (::webView.isInitialized && !renderProcessGone) webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized && !renderProcessGone) webView.onResume()
    }

    override fun onDestroy() {
        dismissActiveJsDialog()
        popup?.destroy()
        popup = null
        if (::webView.isInitialized && !renderProcessGone) {
            webView.loadUrl("about:blank")
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FreenetSite"
        private const val EXTRA_URL = "url"
        private const val EXTRA_NAME = "name"
        private const val MENU_ADD = 0
        private const val MENU_BROWSER = 1
        private const val MENU_CLOSE = 2
        private const val FULL_OVERLAY_ALPHA = 1f
        private const val REFRESH_OVERLAY_ALPHA = 0.88f
        private const val LOOPBACK_ORIGIN = "http://127.0.0.1:7509"
        private val CONTRACT_ROOT = Regex(
            """^(http://127\.0\.0\.1:7509/v1/contract/web/[^/?#]+)(?:/|$|[?#])""",
        )

        /**
         * Android WebView does not implement browser Web Notifications UI; calling
         * `Notification.requestPermission()` or `new Notification(...)` can hang a
         * Promise indefinitely or throw inside WASM/JS apps. This document-start
         * shim resolves notification/push permission queries to `"denied"`
         * immediately and provides a no-op `Notification` constructor.
         */
        internal const val NOTIFICATION_SHIM_JS = """
(function() {
  if (window.__freenetAndroidNotificationShim) return;
  window.__freenetAndroidNotificationShim = true;
  function SafeNotification(title, options) {
    this.title = String(title || '');
    this.body = options && options.body ? String(options.body) : '';
    this.icon = options && options.icon ? String(options.icon) : '';
    this.tag = options && options.tag ? String(options.tag) : '';
    this.data = options && 'data' in options ? options.data : null;
    this.onclick = null;
    this.onclose = null;
    this.onerror = null;
    this.onshow = null;
  }
  SafeNotification.prototype.close = function() {};
  SafeNotification.prototype.addEventListener = function() {};
  SafeNotification.prototype.removeEventListener = function() {};
  SafeNotification.prototype.dispatchEvent = function() { return false; };
  SafeNotification.permission = 'denied';
  SafeNotification.maxActions = 0;
  SafeNotification.requestPermission = function(callback) {
    var result = Promise.resolve('denied');
    if (typeof callback === 'function') {
      result.then(function(state) {
        try { callback(state); } catch (_) {}
      });
    }
    return result;
  };
  try {
    Object.defineProperty(window, 'Notification', {
      value: SafeNotification,
      configurable: true,
      writable: true
    });
  } catch (_) {
    try {
      if (window.Notification) {
        window.Notification.requestPermission = SafeNotification.requestPermission;
      }
    } catch (_) {}
  }
  try {
    if (navigator.permissions && typeof navigator.permissions.query === 'function') {
      var origQuery = navigator.permissions.query.bind(navigator.permissions);
      navigator.permissions.query = function(desc) {
        if (desc && (desc.name === 'notifications' || desc.name === 'push')) {
          return Promise.resolve({
            name: desc.name,
            state: 'denied',
            onchange: null,
            addEventListener: function() {},
            removeEventListener: function() {},
            dispatchEvent: function() { return false; }
          });
        }
        return origQuery(desc);
      };
    }
  } catch (_) {}
})();
"""

        internal fun contractRoot(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val prefix = CONTRACT_ROOT.find(url)?.groupValues?.getOrNull(1) ?: return null
            return "$prefix/"
        }

        internal fun isSameDocumentFragmentNavigation(
            currentUrl: String?,
            targetUrl: String?,
        ): Boolean {
            if (currentUrl.isNullOrBlank() || targetUrl.isNullOrBlank()) return false
            if (!targetUrl.contains('#')) return false
            return currentUrl.substringBefore('#') == targetUrl.substringBefore('#')
        }

        internal fun isDifferentContract(currentUrl: String?, targetUrl: String?): Boolean {
            val targetRoot = contractRoot(targetUrl) ?: return false
            val currentRoot = contractRoot(currentUrl) ?: return true
            return currentRoot != targetRoot
        }

        internal fun buildSavedSiteNamesByRoot(sites: List<FreenetSite>): Map<String, String> =
            buildMap {
                for (site in sites) {
                    val resolved = FreenetOpenLink.toLocalUrl(site.url) ?: site.url
                    val root = contractRoot(resolved)?.trimEnd('/') ?: continue
                    val name = site.name.trim()
                    if (name.isNotBlank() && root !in this) {
                        put(root, name)
                    }
                }
            }

        internal fun loadingDisplayTitle(
            targetUrl: String?,
            savedSiteNamesByRoot: Map<String, String>,
            fallbackTitle: String,
        ): String {
            val saved = contractRoot(targetUrl)
                ?.trimEnd('/')
                ?.let { savedSiteNamesByRoot[it] }
                ?.takeIf { it.isNotBlank() }
            return saved ?: fallbackTitle
        }

        internal fun isAllowedLoopbackUri(uri: Uri): Boolean =
            uri.scheme.equals("http", ignoreCase = true) &&
                uri.host == "127.0.0.1" &&
                uri.port == 7509

        internal fun isHttpOrHttps(uri: Uri): Boolean {
            val scheme = uri.scheme?.lowercase()
            return scheme == "http" || scheme == "https"
        }

        internal fun decodeJsStringResult(raw: String?): String? {
            if (raw.isNullOrBlank() || raw == "null" || raw == "undefined") return null
            return runCatching {
                val arr = JSONArray("[$raw]")
                if (arr.isNull(0)) null else arr.optString(0)
            }.getOrElse { raw.trim('"') }
        }

        internal fun intent(context: Context, site: FreenetSite): Intent =
            Intent(context, SiteActivity::class.java)
                .putExtra(EXTRA_URL, site.url)
                .putExtra(EXTRA_NAME, site.name)
    }
}
