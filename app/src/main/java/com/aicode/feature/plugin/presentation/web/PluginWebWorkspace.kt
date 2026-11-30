package com.aicode.feature.plugin.presentation.web

import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.net.Uri
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.aicode.feature.plugin.domain.PluginHostException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class PluginWebWorkspaceState(
    val pluginId: String = "",
    val pageKey: String = "",
    val instanceIds: List<Int> = emptyList(),
    val columns: Int = 2,
    val focusId: Int? = null,
    val focused: Boolean = false,
    val pendingDeletionIds: List<Int> = emptyList(),
    val deletionErrors: Map<Int, String> = emptyMap(),
    /** 插件为每个实例推送的简短文字（如接码号码/验证码），显示在实例标题旁，点按复制。 */
    val labels: Map<Int, String> = emptyMap()
)

internal object PluginWebWorkspace {
    private class Entry(
        val pluginId: String,
        val instanceId: Int,
        var pageKey: String,
        var url: String,
        val callbackScheme: String,
        val context: MutableContextWrapper,
        val browser: WebView
    ) {
        var retired = false
    }

    private val entries = linkedMapOf<String, Entry>()
    private val cleanupErrors = mutableMapOf<String, String>()
    private val inUseProfiles = mutableSetOf<String>()
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(PluginWebWorkspaceState())
    val state = mutableState.asStateFlow()

    suspend fun open(
        context: Context,
        pluginId: String,
        pageKey: String,
        request: PluginWebWorkspaceRequest
    ): JsonObject = withContext(Dispatchers.Main.immediate) {
        mutex.withLock {
            requireSupport()
            cleanupProfiles(context, pluginId)
            val resolved = request.instances.map { spec ->
                spec to (entries[key(pluginId, spec.instanceId)]?.let {
                    PluginWebWorkspaceInstance(it.instanceId, it.url, it.callbackScheme)
                } ?: restore(context, pluginId, spec.instanceId) ?: spec)
            }
            val missing = resolved.filter { (spec, saved) -> spec.url == null && saved.url == null }
                .map { it.first.instanceId }
            if (missing.isNotEmpty()) return@withLock buildJsonObject {
                put("opened", false)
                put("missingInstanceIds", idsJson(missing))
            }
            val created = mutableListOf<Entry>()
            try {
                resolved.forEach { (spec, saved) ->
                    val name = key(pluginId, spec.instanceId)
                    val existing = entries[name]
                    if (existing == null) {
                        val url = spec.url ?: saved.url!!
                        val scheme = saved.callbackScheme ?: spec.callbackScheme ?: "office-raccoon"
                        created += create(context, pluginId, pageKey, spec.instanceId, url, scheme)
                    } else {
                        // 换页/桥重建后回调仍要能找到新监听器，key 与归属一起转交。
                        existing.pageKey = pageKey
                        PluginWebSessionBus.claimSession(pluginId, spec.instanceId, pageKey)
                        // 省略 URL 原样恢复；显式新 URL 在原 profile 内重新导航。
                        if (spec.url != null && spec.url != existing.url) {
                            existing.url = spec.url
                            existing.browser.loadUrl(spec.url)
                            save(context, existing)
                        }
                    }
                }
                created.forEach { entries[key(pluginId, it.instanceId)] = it; save(context, it) }
                // 归属先全部转交给本页面，再发布状态；任一已建实例的回调即刻可投递。
                resolved.forEach { (spec, _) ->
                    PluginWebSessionBus.claimSession(pluginId, spec.instanceId, pageKey)
                }
                show(context, pluginId, pageKey, request).also { trimCache(context) }
            } catch (error: Exception) {
                created.forEach { entries.remove(key(pluginId, it.instanceId)); destroy(it) }
                throw error
            }
        }
    }

    private fun show(
        context: Context,
        pluginId: String,
        pageKey: String,
        request: PluginWebWorkspaceRequest
    ): JsonObject {
        val ids = request.instances.map { it.instanceId }
        val previous = mutableState.value
        val carried = if (previous.pluginId == pluginId) previous.labels.filterKeys { it in ids } else emptyMap()
        mutableState.value = PluginWebWorkspaceState(pluginId, pageKey, ids, request.columns,
            request.focusId ?: ids.first(), focused = request.focusId != null, labels = carried)
        updateCleanupState(context, pluginId)
        context.startActivity(Intent(context, PluginWebWorkspaceActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        changed(pageKey, "opened", ids, request.focusId,
            cleanupPendingIds = mutableState.value.pendingDeletionIds)
        return buildJsonObject {
            put("opened", true)
            put("instanceIds", idsJson(ids))
            put("columns", request.columns)
            put("focusId", mutableState.value.focusId)
            put("cleanupPendingInstanceIds", idsJson(mutableState.value.pendingDeletionIds))
        }
    }

    suspend fun command(
        context: Context,
        pluginId: String,
        pageKey: String,
        command: String,
        ids: List<Int>
    ): JsonObject = withContext(Dispatchers.Main.immediate) {
        mutex.withLock {
            requireSupport()
            PluginWebWorkspaceRules.requireIds(ids)
            if (command !in setOf("refresh", "close", "delete", "reset")) {
                throw PluginHostException("PARAM_INVALID", "unsupported workspace command")
            }
            cleanupProfiles(context, pluginId)
            if (command == "refresh" && ids.any { key(pluginId, it) !in entries }) {
                throw PluginHostException("WEB_INSTANCE_MISSING", "open the workspace before refreshing")
            }
            val completed = mutableListOf<Int>()
            try {
                ids.forEach { id ->
                    when (command) {
                        "refresh" -> entries.getValue(key(pluginId, id)).browser.reload()
                        "close" -> entries[key(pluginId, id)]?.let {
                            save(context, it)
                            detach(it)
                            PluginWebSessionBus.releaseSession(pluginId, id, pageKey)
                        }
                        "delete", "reset" -> retireProfile(context, pluginId, id)
                    }
                    completed += id
                }
            } finally {
                if (completed.isNotEmpty()) {
                    if (command != "refresh") removeVisible(pluginId, completed)
                    cleanupProfiles(context, pluginId)
                    changed(pageKey, when (command) {
                        "refresh" -> "refreshed"
                        "close", "reset" -> "closed"
                        else -> "deleted"
                    }, completed, cleanupPendingIds = pendingDeletionIds(context, pluginId))
                }
            }
            buildJsonObject {
                put("command", command)
                put("instanceIds", idsJson(completed))
                put("cleanupPendingInstanceIds", idsJson(pendingDeletionIds(context, pluginId)))
            }
        }
    }

    fun focus(instanceId: Int?) {
        val current = mutableState.value
        if (instanceId != null && instanceId !in current.instanceIds) return
        mutableState.value = current.copy(focusId = instanceId ?: current.focusId, focused = instanceId != null)
        changed(current.pageKey, "focused", current.instanceIds, instanceId)
    }

    fun columns(columns: Int) {
        require(columns in 2..4)
        mutableState.value = mutableState.value.copy(columns = columns, focused = false)
    }

    /** 插件推送实例旁文字（如接码号码/验证码）；空串清除，超长截断，只作用于当前可见实例。 */
    fun setLabels(pluginId: String, updates: Map<Int, String>) {
        val current = mutableState.value
        if (current.pluginId != pluginId) return
        val next = current.labels.toMutableMap()
        updates.forEach { (id, raw) ->
            if (id !in current.instanceIds) return@forEach
            val text = raw.trim().take(MAX_LABEL)
            if (text.isEmpty()) next.remove(id) else next[id] = text
        }
        if (next != current.labels) mutableState.value = current.copy(labels = next)
    }

    fun attach(context: Context, pluginId: String, instanceId: Int, parent: ViewGroup) {
        val entry = entries[key(pluginId, instanceId)] ?: return
        if (entry.browser.parent !== parent) {
            detach(entry)
            entry.context.baseContext = context
            parent.addView(entry.browser, ViewGroup.LayoutParams(-1, -1))
        }
        entry.browser.onResume()
    }

    fun release(pluginId: String, instanceId: Int, parent: ViewGroup) {
        val entry = entries[key(pluginId, instanceId)] ?: return
        if (entry.browser.parent === parent) detach(entry)
    }

    fun resumeActivity(activity: Context) {
        entries.values.filter { it.context.baseContext === activity }.forEach {
            it.browser.onResume()
        }
    }

    fun pauseActivity(activity: Context) {
        entries.values.filter { it.context.baseContext === activity }.forEach {
            it.browser.onPause()
            WebViewCompat.getProfile(it.browser).cookieManager.flush()
        }
    }

    fun releaseActivity(activity: Context) {
        entries.values.filter { it.context.baseContext === activity }.forEach(::detach)
    }

    fun releasePage(pageKey: String) {
        entries.values.filter { it.pageKey == pageKey }.forEach {
            detach(it)
            it.pageKey = ""
            PluginWebSessionBus.releaseSession(it.pluginId, it.instanceId, pageKey)
        }
        if (mutableState.value.pageKey == pageKey) {
            mutableState.value = PluginWebWorkspaceState()
        }
    }

    /** 该插件的网页工作台当前是否打开（用于在插件页后台时保留其轮询，让旁注能实时刷新）。 */
    fun isOpenFor(pluginId: String): Boolean {
        val current = mutableState.value
        return current.pluginId == pluginId && current.instanceIds.isNotEmpty()
    }

    private fun create(
        context: Context, pluginId: String, pageKey: String, id: Int, url: String, scheme: String
    ): Entry {
        PluginWebWorkspaceRules.requireWebUrl(url)
        PluginWebWorkspaceRules.requireCallbackScheme(scheme)
        val wrapper = MutableContextWrapper(context.applicationContext)
        val browser = WebView(wrapper)
        try {
            // Profile 必须在设置、CookieManager 和任何导航之前绑定。
            WebViewCompat.setProfile(browser, profileLifecycle(context, pluginId, id).active)
            val entry = Entry(pluginId, id, pageKey, url, scheme, wrapper, browser)
            configure(entry)
            browser.loadUrl(url)
            return entry
        } catch (error: Exception) {
            browser.destroy()
            throw error
        }
    }

    private fun configure(entry: Entry) {
        entry.browser.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }
        WebViewCompat.getProfile(entry.browser).cookieManager.apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(entry.browser, true)
        }
        entry.browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                navigate(entry, request.url, request.isForMainFrame)

            @Deprecated("Legacy WebView callback")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                navigate(entry, Uri.parse(url), true)

            override fun onPageFinished(view: WebView, url: String) {
                if (entries[key(entry.pluginId, entry.instanceId)] !== entry) return
                if (runCatching { PluginWebWorkspaceRules.requireWebUrl(url) }.isSuccess) {
                    entry.url = url
                    save(entry.context.applicationContext, entry)
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (entries[key(entry.pluginId, entry.instanceId)] !== entry) return true
                entries.remove(key(entry.pluginId, entry.instanceId))
                destroy(entry)
                PluginWebSessionBus.releaseSession(entry.pluginId, entry.instanceId, entry.pageKey)
                removeVisible(entry.pluginId, listOf(entry.instanceId))
                changed(entry.pageKey, "closed", listOf(entry.instanceId))
                return true
            }
        }
    }

    private fun navigate(entry: Entry, uri: Uri, mainFrame: Boolean): Boolean {
        if (entry.retired) return true
        val scheme = uri.scheme.orEmpty()
        if (scheme.equals(entry.callbackScheme, ignoreCase = true)) {
            if (mainFrame) {
                val pageKey = entry.pageKey.ifBlank {
                    PluginWebSessionBus.sessionOwner(entry.pluginId, entry.instanceId).orEmpty()
                }
                if (pageKey.isNotBlank()) {
                    PluginWebSessionBus.sendCallback(entry.context.applicationContext,
                        entry.pluginId, pageKey, entry.instanceId, uri.toString())
                }
            }
            return true
        }
        if (scheme.equals("intent", ignoreCase = true)) {
            // intent:// 包装页同样可能装着回调 scheme，解开内层再判一次。
            val inner = runCatching {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            }.getOrNull()?.data ?: return true
            return navigate(entry, inner, mainFrame)
        }
        return scheme.lowercase() !in setOf("http", "https")
    }

    private fun retireProfile(context: Context, pluginId: String, id: Int) {
        val name = key(pluginId, id)
        val lifecycle = profileLifecycle(context, pluginId, id)
        val next = lifecycle.rotate(name, UUID.randomUUID().toString().replace("-", ""))
        // 保存代次与待清理名单必须先于销毁；进程中断后也不能重新打开旧登录环境。
        val saved = preferences(context).edit()
            .putString(lifecycleKey(name), next.encode())
            .remove(name)
            .commit()
        if (!saved) throw PluginHostException("WEB_PROFILE_STATE_FAILED", "could not persist profile cleanup")
        try {
            entries.remove(name)?.let {
                PluginWebSessionBus.releaseSession(pluginId, id, it.pageKey)
                destroy(it)
            }
        } catch (error: Exception) {
            cleanupErrors[lifecycle.active] = "WEB_PROFILE_RELEASE_FAILED"
            throw PluginHostException("WEB_PROFILE_RELEASE_FAILED", "could not release the retired WebView")
        } finally {
            removeVisible(pluginId, listOf(id))
            updateCleanupState(context, pluginId)
        }
    }

    private fun cleanupProfiles(context: Context, pluginId: String) {
        val store = ProfileStore.getInstance()
        for (id in 0 until PluginWebSessionBus.MAX_INSTANCES) {
            val name = key(pluginId, id)
            var lifecycle = profileLifecycle(context, pluginId, id)
            for (profileName in lifecycle.retired) {
                if (profileName in inUseProfiles) continue
                try {
                    // 已加载的 Chromium BrowserContext 无法卸载；只能在后续冷进程、绑定前清理。
                    if (profileName in store.allProfileNames) {
                        store.deleteProfile(profileName)
                        if (profileName in store.allProfileNames) {
                            cleanupErrors[profileName] = "WEB_PROFILE_DELETE_FAILED"
                            continue
                        }
                    }
                    val cleaned = lifecycle.cleaned(name, profileName)
                    if (preferences(context).edit().putString(lifecycleKey(name), cleaned.encode()).commit()) {
                        lifecycle = cleaned
                        cleanupErrors.remove(profileName)
                    } else {
                        cleanupErrors[profileName] = "WEB_PROFILE_STATE_FAILED"
                    }
                } catch (_: IllegalStateException) {
                    inUseProfiles += profileName
                    cleanupErrors[profileName] = "WEB_PROFILE_IN_USE"
                } catch (_: Exception) {
                    cleanupErrors[profileName] = "WEB_PROFILE_DELETE_FAILED"
                }
            }
        }
        updateCleanupState(context, pluginId)
    }

    private fun profileLifecycle(context: Context, pluginId: String, id: Int): PluginWebProfileLifecycle {
        val name = key(pluginId, id)
        return try {
            PluginWebProfileLifecycle.restore(name, preferences(context).getString(lifecycleKey(name), null))
        } catch (_: Exception) {
            throw PluginHostException("WEB_PROFILE_STATE_FAILED", "invalid isolated profile cleanup state")
        }
    }

    private fun pendingDeletionIds(context: Context, pluginId: String): List<Int> =
        (0 until PluginWebSessionBus.MAX_INSTANCES).filter {
            profileLifecycle(context, pluginId, it).retired.isNotEmpty()
        }

    private fun updateCleanupState(context: Context, pluginId: String) {
        val current = mutableState.value
        if (current.pluginId != pluginId) return
        val pending = pendingDeletionIds(context, pluginId)
        val errors = pending.mapNotNull { id ->
            profileLifecycle(context, pluginId, id).retired.firstNotNullOfOrNull { cleanupErrors[it] }
                ?.let { id to it }
        }.toMap()
        mutableState.value = current.copy(pendingDeletionIds = pending, deletionErrors = errors)
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun lifecycleKey(name: String) = "$name.lifecycle"

    private fun detach(entry: Entry) {
        (entry.browser.parent as? ViewGroup)?.removeView(entry.browser)
        entry.browser.onPause()
        WebViewCompat.getProfile(entry.browser).cookieManager.flush()
        entry.context.baseContext = entry.context.applicationContext
    }

    private fun destroy(entry: Entry) {
        entry.retired = true
        try {
            detach(entry)
        } finally {
            try {
                entry.browser.stopLoading()
            } finally {
                entry.browser.webViewClient = WebViewClient()
                entry.browser.destroy()
            }
        }
    }

    private fun removeVisible(pluginId: String, ids: List<Int>) {
        val current = mutableState.value
        if (current.pluginId != pluginId) return
        val remaining = current.instanceIds - ids.toSet()
        mutableState.value = current.copy(instanceIds = remaining,
            focusId = current.focusId?.takeIf { it in remaining } ?: remaining.firstOrNull(),
            labels = current.labels.filterKeys { it in remaining })
    }

    private fun restore(context: Context, pluginId: String, id: Int): PluginWebWorkspaceInstance? {
        val saved = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key(pluginId, id), null) ?: return null
        return runCatching {
            val obj = Json.parseToJsonElement(saved) as JsonObject
            val url = (obj["url"] as JsonPrimitive).content
            val scheme = (obj["callbackScheme"] as JsonPrimitive).content
            PluginWebWorkspaceRules.requireWebUrl(url)
            PluginWebWorkspaceRules.requireCallbackScheme(scheme)
            PluginWebWorkspaceInstance(id, url, scheme)
        }.getOrNull()
    }

    private fun trimCache(context: Context) {
        val current = mutableState.value
        while (entries.size > MAX_CACHED) {
            val victim = entries.values.firstOrNull {
                it.pluginId != current.pluginId || it.instanceId !in current.instanceIds
            } ?: return
            save(context, victim)
            entries.remove(key(victim.pluginId, victim.instanceId))
            destroy(victim)
            PluginWebSessionBus.releaseSession(victim.pluginId, victim.instanceId, victim.pageKey)
        }
    }

    private fun save(context: Context, entry: Entry) {
        val saved = buildJsonObject { put("url", entry.url); put("callbackScheme", entry.callbackScheme) }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(key(entry.pluginId, entry.instanceId), saved.toString()).apply()
    }

    private fun changed(
        pageKey: String,
        action: String,
        ids: List<Int>,
        focusId: Int? = null,
        cleanupPendingIds: List<Int>? = null
    ) {
        PluginWebSessionBus.dispatchWorkspaceEvent(pageKey, buildJsonObject {
            put("action", action)
            put("instanceIds", idsJson(ids))
            focusId?.let { put("focusId", it) }
            cleanupPendingIds?.let { put("cleanupPendingInstanceIds", idsJson(it)) }
        })
    }

    private fun requireSupport() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            throw PluginHostException("WEBVIEW_MULTI_PROFILE_UNSUPPORTED",
                "Android System WebView does not support isolated multi-profile workspaces")
        }
    }

    private fun key(pluginId: String, id: Int) = PluginWebWorkspaceRules.profileName(pluginId, id)
    private fun idsJson(ids: List<Int>) = JsonArray(ids.map(::JsonPrimitive))
    private const val MAX_CACHED = 32
    private const val MAX_LABEL = 64
    private const val PREFS = "plugin_web_workspace"
}
