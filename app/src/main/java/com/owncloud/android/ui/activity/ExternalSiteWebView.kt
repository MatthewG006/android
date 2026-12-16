/*
 * Nextcloud - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Alper Ozturk <alper.ozturk@nextcloud.com>
 * SPDX-FileCopyrightText: 2017 Tobias Kaminsky <tobias@kaminsky.me>
 * SPDX-FileCopyrightText: 2017 Nextcloud GmbH
 * SPDX-License-Identifier: AGPL-3.0-or-later OR GPL-2.0-only
 */
package com.owncloud.android.ui.activity

import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Base64
import android.view.MenuItem
import androidx.core.net.toUri
import android.view.View
import android.view.Window
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import com.nextcloud.client.utils.IntentUtil
import com.nextcloud.utils.RawResourceReader
import com.nextcloud.utils.SnackbarUtil
import com.nextcloud.utils.extensions.isWebViewAvailable
import com.owncloud.android.MainApp
import com.owncloud.android.R
import com.owncloud.android.databinding.ExternalsiteWebviewBinding
import com.owncloud.android.lib.common.OwnCloudClientFactory
import com.owncloud.android.lib.common.utils.Log_OC
import com.owncloud.android.ui.NextcloudWebViewClient
import com.owncloud.android.ui.navigation.model.ActionBarStyle
import com.owncloud.android.utils.ProxyUtil
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings
import java.lang.ref.WeakReference

/**
 * This activity shows an URL as a web view
 */
open class ExternalSiteWebView : FileActivity() {
    private lateinit var binding: ExternalsiteWebviewBinding

    private var showToolbar = true
    private var showSidebar = false
    protected var url: String? = null
    protected var proxyUtil: ProxyUtil? = null

    private val isDebuggable: Boolean
        get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    final override fun onCreate(savedInstanceState: Bundle?) {
        Log_OC.v(TAG, "onCreate() start")

        if (!this.isWebViewAvailable()) {
            super.onCreate(savedInstanceState)
            SnackbarUtil.show(this, R.string.webview_not_available)
            finish()
            return
        }

        proxyUtil = ProxyUtil(WeakReference(this))

        bindView()
        readIntentExtras()
        window?.requestFeature(Window.FEATURE_PROGRESS)

        super.onCreate(savedInstanceState)
        setContentView(rootView)
        postOnCreate()
    }

    private fun readIntentExtras() {
        url = intent.getStringExtra(EXTRA_URL)
        showToolbar = intent.getBooleanExtra(EXTRA_SHOW_TOOLBAR, showToolbarByDefault())
        showSidebar = intent.getBooleanExtra(EXTRA_SHOW_SIDEBAR, false)
    }

    protected open fun postOnCreate() {
        webView.run {
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
        }

        // allow debugging (when building the debug version); see details in
        // https://developers.google.com/web/tools/chrome-devtools/remote-debugging/webviews
        if (isDebuggable || resources.getBoolean(R.bool.is_beta)) {
            Log_OC.d(this, "Enable debug for webView")
            WebView.setWebContentsDebuggingEnabled(true)
        }

        setupToolbarAndDrawer()
        setupWebSettings(webView.settings)
        webView.webViewClient = createWebViewClient()

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        proxyUtil?.applyProxy {
            url?.let { loadWithAutoSignIn(it) }
        }
    }

    /**
     * Nextcloud accepts HTTP Basic auth with the stored app password for web
     * routes (Session::logClientIn), which establishes a web session cookie.
     * WebView does not reliably send an Authorization extra header, so first
     * make a native request, capture the session cookies, and inject them
     * into the WebView cookie store. Only send credentials to our own host.
     */
    private fun loadWithAutoSignIn(targetUrl: String) {
        val authorization = try {
            val account = userAccountManager.currentAccount
            if (account == null) {
                null
            } else {
                val client = OwnCloudClientFactory.createOwnCloudClient(account, this)
                val targetHost = targetUrl.toUri().host
                if (targetHost == null || targetHost != client.baseUri.host) {
                    null
                } else {
                    val credentials = client.credentials
                    val token = Base64.encodeToString(
                        "${credentials.username}:${credentials.authToken}".toByteArray(),
                        Base64.NO_WRAP
                    )
                    "Basic $token"
                }
            }
        } catch (e: Exception) {
            Log_OC.w(TAG, "Auto sign-in unavailable: ${e.javaClass.simpleName}")
            null
        }

        if (authorization == null) {
            webView.loadUrl(targetUrl)
            return
        }

        Thread {
            try {
                val connection = java.net.URL(targetUrl).openConnection() as java.net.HttpURLConnection
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Authorization", authorization)
                connection.setRequestProperty("User-Agent", MainApp.userAgent)
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                val cookies = connection.headerFields["Set-Cookie"].orEmpty()
                connection.disconnect()
                val cookieManager = CookieManager.getInstance()
                cookies.forEach { cookieManager.setCookie(targetUrl, it) }
                cookieManager.flush()
            } catch (e: Exception) {
                Log_OC.w(TAG, "Auto sign-in cookie capture failed: ${e.javaClass.simpleName}")
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    webView.loadUrl(targetUrl)
                }
            }
        }.start()
    }

    private fun setupToolbarAndDrawer() {
        if (showToolbar) {
            showActionBar(ActionBarStyle.Plain)
        } else {
            findViewById<View?>(R.id.appbar)?.isVisible = false
        }

        setupDrawer(R.id.nav_view)

        if (!showSidebar) {
            setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)
        }

        val title = intent.getStringExtra(EXTRA_TITLE)
        if (!title.isNullOrEmpty()) {
            setupActionBar(title)
        }
    }

    private fun createWebViewClient() = object : NextcloudWebViewClient(supportFragmentManager) {
        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            val customError = RawResourceReader.readText(resources, R.raw.custom_error)
            if (customError.isNotEmpty()) {
                webView.loadData(customError, CUSTOM_ERROR_MIME_TYPE, null)
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
            if (request.isRedirect) {
                return false
            }

            IntentUtil.startLinkIntent(this@ExternalSiteWebView, request.url)
            return true
        }
    }

    override fun onDestroy() {
        if (isWebViewBound) {
            webView.destroy()
        }
        super.onDestroy()
    }

    protected open val isWebViewBound: Boolean
        get() = ::binding.isInitialized

    protected open fun bindView() {
        binding = ExternalsiteWebviewBinding.inflate(layoutInflater)
    }

    protected open fun showToolbarByDefault(): Boolean = true

    protected open val rootView: View
        get() = binding.root

    protected open val webView: WebView
        get() = binding.webView

    @SuppressFBWarnings("ANDROID_WEB_VIEW_JAVASCRIPT")
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebSettings(webSettings: WebSettings) {
        webSettings.run {
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false

            // Non-responsive webs are zoomed out when loaded
            useWideViewPort = true
            loadWithOverviewMode = true

            userAgentString = MainApp.userAgent
            saveFormData = false
            allowFileAccess = false
            javaScriptEnabled = true
            domStorageEnabled = true

            if (isDebuggable) {
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
        }
    }

    private fun setupActionBar(title: String) {
        val actionBar = supportActionBar ?: return
        viewThemeUtils.files.themeActionBar(this, actionBar, title)

        if (showSidebar) {
            actionBar.setDisplayHomeAsUpEnabled(true)
        } else {
            setDrawerIndicatorEnabled(false)
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != android.R.id.home) {
            return super.onOptionsItemSelected(item)
        }

        when {
            !showSidebar -> finish()
            isDrawerOpen -> closeDrawer()
            else -> openDrawer()
        }
        return true
    }

    companion object {
        const val EXTRA_TITLE = "TITLE"
        const val EXTRA_URL = "URL"
        const val EXTRA_SHOW_SIDEBAR = "SHOW_SIDEBAR"
        const val EXTRA_SHOW_TOOLBAR = "SHOW_TOOLBAR"
        const val EXTRA_TEMPLATE = "TEMPLATE"

        private const val CUSTOM_ERROR_MIME_TYPE = "text/html; charset=UTF-8"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private val TAG = ExternalSiteWebView::class.java.simpleName
    }
}
