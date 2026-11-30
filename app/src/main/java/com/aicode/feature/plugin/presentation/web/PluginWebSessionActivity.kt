package com.aicode.feature.plugin.presentation.web

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity

class PluginWebSessionActivity : ComponentActivity() {
    private var pageKey = ""
    private var instanceId = -1
    private var currentUrl = ""
    private var callbackScheme = ""
    private var commandReceiverRegistered = false
    private var webView: WebView? = null

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != PluginWebSessionBus.ACTION_COMMAND) return
            if (intent.getStringExtra(PluginWebSessionBus.EXTRA_PAGE_KEY) != pageKey) return
            if (intent.getIntExtra(PluginWebSessionBus.EXTRA_INSTANCE_ID, -1) != instanceId) return
            when (intent.getStringExtra(PluginWebSessionBus.EXTRA_COMMAND)) {
                "refresh" -> webView?.reload()
                "reset" -> {
                    val resetUrl = intent.getStringExtra(PluginWebSessionBus.EXTRA_URL)
                        ?.takeUnless { it.isBlank() } ?: currentUrl
                    resetSession(resetUrl)
                }
                "close" -> finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        instanceId = intent.getIntExtra(PluginWebSessionBus.EXTRA_INSTANCE_ID, -1)
        if (instanceId !in 0 until PluginWebSessionBus.MAX_INSTANCES) {
            super.onCreate(savedInstanceState)
            finish()
            return
        }
        // 该进程的数据目录后缀已在 AIEditorApp.attachBaseContext 设置；
        // 此处仅兜底，WebView 已初始化时会抛异常，忽略即可。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { WebView.setDataDirectorySuffix("plugin_web_$instanceId") }
        }
        super.onCreate(savedInstanceState)
        pageKey = intent.getStringExtra(PluginWebSessionBus.EXTRA_PAGE_KEY).orEmpty()
        currentUrl = intent.getStringExtra(PluginWebSessionBus.EXTRA_URL).orEmpty()
        callbackScheme = intent.getStringExtra("callbackScheme").orEmpty()
        if (pageKey.isBlank() || currentUrl.isBlank() || callbackScheme.isBlank()) {
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 4, 8, 4)
        }
        topBar.addView(createButton("返回") { finish() })
        topBar.addView(TextView(this).apply {
            text = "插件网页"
            textSize = 16f
            setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            gravity = Gravity.CENTER
        })
        topBar.addView(createButton("刷新") { webView?.reload() })
        topBar.addView(createButton("重置") { resetSession(currentUrl) })
        root.addView(topBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val browser = WebView(this)
        webView = browser
        browser.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
        browser.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(browser, true)
        }
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return handleNavigation(request.url)
            }

            @Deprecated("兼容旧版网页导航回调")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                return handleNavigation(Uri.parse(url))
            }
        }
        root.addView(browser)
        setContentView(root)
        registerCommandReceiver()
        browser.loadUrl(currentUrl)
    }

    private fun createButton(label: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setOnClickListener { action() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getIntExtra(PluginWebSessionBus.EXTRA_INSTANCE_ID, -1) != instanceId) return
        val owner = PluginWebSessionBus.sessionOwner(instanceId)
        pageKey = owner ?: intent.getStringExtra(PluginWebSessionBus.EXTRA_PAGE_KEY) ?: pageKey
        currentUrl = intent.getStringExtra(PluginWebSessionBus.EXTRA_URL) ?: currentUrl
        callbackScheme = intent.getStringExtra("callbackScheme") ?: callbackScheme
        webView?.loadUrl(currentUrl)
    }

    internal fun handleNavigation(uri: Uri): Boolean {
        val scheme = uri.scheme ?: return true
        if (scheme.equals(callbackScheme, ignoreCase = true)) {
            // 本进程没有宿主侧 owner 表，key 交给 Receiver 按最新归属解析。
            PluginWebSessionBus.sendCallback(this, pageKey, instanceId, uri.toString())
            Toast.makeText(this, "授权回调已提交，返回页面后会自动入库", Toast.LENGTH_LONG).show()
            return true
        }
        if (scheme.equals("intent", ignoreCase = true)) {
            // 页面常走 intent:// 包装自定义 scheme（含 fallback）；解析出真实目标再判。
            val inner = runCatching {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            }.getOrNull()?.data
            if (inner != null) return handleNavigation(inner)
            return true
        }
        return !scheme.equals("http", ignoreCase = true) &&
            !scheme.equals("https", ignoreCase = true)
    }

    private fun resetSession(url: String) {
        val browser = webView ?: return
        browser.stopLoading()
        WebStorage.getInstance().deleteAllData()
        browser.clearCache(true)
        browser.clearHistory()
        browser.clearFormData()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            currentUrl = url
            browser.loadUrl(url)
        }
    }

    private fun registerCommandReceiver() {
        val filter = IntentFilter(PluginWebSessionBus.ACTION_COMMAND)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(commandReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(commandReceiver, filter)
        }
        commandReceiverRegistered = true
    }

    override fun onDestroy() {
        if (commandReceiverRegistered) {
            unregisterReceiver(commandReceiver)
            commandReceiverRegistered = false
        }
        webView?.let { browser ->
            browser.stopLoading()
            browser.webViewClient = WebViewClient()
            browser.loadUrl("about:blank")
            browser.destroy()
        }
        webView = null
        super.onDestroy()
    }
}
