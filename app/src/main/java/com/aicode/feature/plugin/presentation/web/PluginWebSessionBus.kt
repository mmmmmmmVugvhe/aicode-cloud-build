package com.aicode.feature.plugin.presentation.web

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.serialization.json.JsonObject

object PluginWebSessionBus {
    const val MAX_INSTANCES = 16

    internal const val ACTION_COMMAND = "com.aicode.feature.plugin.web.COMMAND"
    internal const val ACTION_CALLBACK = "com.aicode.feature.plugin.web.CALLBACK"
    internal const val EXTRA_PAGE_KEY = "pageKey"
    internal const val EXTRA_INSTANCE_ID = "instanceId"
    internal const val EXTRA_COMMAND = "command"
    internal const val EXTRA_URL = "url"

    private val listeners = ConcurrentHashMap<String, (Int, String) -> Unit>()
    private val workspaceListeners = ConcurrentHashMap<String, (JsonObject) -> Unit>()

    /**
     * 网页实例当前归属的宿主页面标识。独立 Session Activity 的槽位全局唯一
     * （`.plugin.web.SessionN` 一槽一进程），键就是 instanceId；工作台条目按
     * `pluginId|instanceId` 区分，避免多插件同编号互相抢归属。桥实例随
     * WebView 缓存复用/重建会更换 key，实例侧从这里取「现在是谁的」，回调
     * 才能跨过旧 key 投递到还活着的监听器。
     */
    private val sessionOwners = ConcurrentHashMap<String, String>()
    private val schemePattern = Regex("^[a-z][a-z0-9+.-]*$", RegexOption.IGNORE_CASE)

    // activity-alias 的 android:name 相对 namespace（Java 包名）解析，而 ComponentName 的类名部分
    // 只能用 Java 类名：beta/debug 变体带 applicationIdSuffix，用 context.packageName 会拼成
    // com.aicode.beta.plugin.web.SessionN，导致 ActivityNotFoundException。
    private val sessionClassPackage: String =
        PluginWebSessionActivity::class.java.name.substringBefore(".feature.")

    private fun slotKey(instanceId: Int) = "$instanceId"
    private fun slotKey(pluginId: String, instanceId: Int) = "$pluginId|$instanceId"

    fun open(
        context: Context,
        pageKey: String,
        instanceId: Int,
        url: String,
        callbackScheme: String
    ) {
        require(pageKey.isNotBlank()) { "页面标识不能为空" }
        require(instanceId in 0 until MAX_INSTANCES) { "实例编号超出范围" }
        require(url.isNotBlank()) { "页面地址不能为空" }
        require(
            callbackScheme.matches(schemePattern) &&
                !callbackScheme.equals("http", ignoreCase = true) &&
                !callbackScheme.equals("https", ignoreCase = true)
        ) { "回调协议无效" }
        claimSession(instanceId, pageKey)
        val intent = Intent().apply {
            component = ComponentName(
                context.packageName,
                "$sessionClassPackage.plugin.web.Session$instanceId"
            )
            putExtra(EXTRA_PAGE_KEY, pageKey)
            putExtra(EXTRA_INSTANCE_ID, instanceId)
            putExtra(EXTRA_URL, url)
            putExtra("callbackScheme", callbackScheme)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun command(
        context: Context,
        pageKey: String,
        instanceId: Int,
        command: String,
        url: String? = null
    ) {
        require(pageKey.isNotBlank()) { "页面标识不能为空" }
        require(instanceId in 0 until MAX_INSTANCES) { "实例编号超出范围" }
        require(command in setOf("refresh", "reset", "close")) { "会话命令无效" }
        val intent = Intent(ACTION_COMMAND).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_PAGE_KEY, pageKey)
            putExtra(EXTRA_INSTANCE_ID, instanceId)
            putExtra(EXTRA_COMMAND, command)
            if (url != null) putExtra(EXTRA_URL, url)
        }
        context.sendBroadcast(intent)
    }

    /** 独立 Session Activity 槽位：键只有 instanceId（一槽一进程，全局唯一）。 */
    internal fun claimSession(instanceId: Int, pageKey: String) {
        if (instanceId in 0 until MAX_INSTANCES && pageKey.isNotBlank()) {
            sessionOwners[slotKey(instanceId)] = pageKey
        }
    }

    internal fun releaseSession(instanceId: Int, pageKey: String) {
        sessionOwners.remove(slotKey(instanceId), pageKey)
    }

    internal fun sessionOwner(instanceId: Int): String? = sessionOwners[slotKey(instanceId)]

    /** 工作台条目：键带 pluginId，不同插件的同编号实例互不干扰。 */
    internal fun claimSession(pluginId: String, instanceId: Int, pageKey: String) {
        if (instanceId in 0 until MAX_INSTANCES && pageKey.isNotBlank()) {
            sessionOwners[slotKey(pluginId, instanceId)] = pageKey
        }
    }

    internal fun releaseSession(pluginId: String, instanceId: Int, pageKey: String) {
        sessionOwners.remove(slotKey(pluginId, instanceId), pageKey)
    }

    internal fun sessionOwner(pluginId: String, instanceId: Int): String? =
        sessionOwners[slotKey(pluginId, instanceId)]

    fun addListener(pageKey: String, listener: (instanceId: Int, url: String) -> Unit) {
        require(pageKey.isNotBlank()) { "页面标识不能为空" }
        listeners[pageKey] = listener
    }

    fun removeListener(pageKey: String) {
        listeners.remove(pageKey)
        workspaceListeners.remove(pageKey)
    }

    internal fun addWorkspaceListener(pageKey: String, listener: (JsonObject) -> Unit) {
        workspaceListeners[pageKey] = listener
    }

    internal fun dispatchWorkspaceEvent(pageKey: String, payload: JsonObject) {
        workspaceListeners[pageKey]?.invoke(payload)
    }

    /**
     * 实例侧 scheme 命中的统一出口：先经显式广播走 Receiver（保留跨进程路径），
     * 同时同进程同步投递。Receiver 端按本条标记去重，二者只生效一份。
     */
    internal fun sendCallback(context: Context, pageKey: String, instanceId: Int, url: String) {
        sendCallback(context, pluginId = null, pageKey, instanceId, url)
    }

    internal fun sendCallback(
        context: Context,
        pluginId: String?,
        pageKey: String,
        instanceId: Int,
        url: String
    ) {
        // Session Activity 在独立 :pluginWebN 进程，listeners 只存在于主进程，
        // 这里的同步投递对它是无害空转；真正的送达仍靠广播。工作台 WebView 在
        // 主进程则直接命中，广播到达时按标记跳过。
        if (markDelivered(pluginId, pageKey, instanceId, url)) {
            dispatchCallback(pluginId, pageKey, instanceId, url)
        }
        val intent = Intent(ACTION_CALLBACK).apply {
            component = ComponentName(context, PluginWebSessionReceiver::class.java)
            putExtra(EXTRA_PAGE_KEY, pageKey)
            putExtra(EXTRA_INSTANCE_ID, instanceId)
            putExtra(EXTRA_URL, url)
            if (pluginId != null) putExtra("pluginId", pluginId)
        }
        context.sendBroadcast(intent)
    }

    internal fun dispatchCallback(pageKey: String, instanceId: Int, url: String) {
        dispatchCallback(null, pageKey, instanceId, url)
    }

    internal fun dispatchCallback(pluginId: String?, pageKey: String, instanceId: Int, url: String) {
        if (instanceId !in 0 until MAX_INSTANCES) return
        // 实例已转交给新页面时按最新归属投递；intent 里陈旧的 key 只作兜底。
        val key = when {
            pluginId != null -> sessionOwner(pluginId, instanceId)
            else -> sessionOwner(instanceId)
        } ?: pageKey
        listeners[key]?.invoke(instanceId, url)
    }

    /** 当前是否有活着的回调监听器会消费该实例（给用户可见反馈用）。 */
    internal fun hasListener(pluginId: String?, pageKey: String, instanceId: Int): Boolean {
        val key = when {
            pluginId != null -> sessionOwner(pluginId, instanceId)
            else -> sessionOwner(instanceId)
        } ?: pageKey
        return listeners.containsKey(key)
    }

    /** Receiver 去重窗口：同一条回调已同步投递过时跳过。 */
    private val deliveredCallbacks = CopyOnWriteArraySet<String>()
    private const val MAX_DELIVERED = 64

    internal fun markDelivered(pageKey: String, instanceId: Int, url: String): Boolean =
        markDelivered(null, pageKey, instanceId, url)

    internal fun markDelivered(pluginId: String?, pageKey: String, instanceId: Int, url: String): Boolean {
        val key = callbackKey(pluginId, pageKey, instanceId, url)
        if (!deliveredCallbacks.add(key)) return false
        if (deliveredCallbacks.size > MAX_DELIVERED) {
            deliveredCallbacks.iterator().let { if (it.hasNext()) deliveredCallbacks.remove(it.next()) }
        }
        return true
    }

    private fun callbackKey(pluginId: String?, pageKey: String, instanceId: Int, url: String) =
        "${pluginId.orEmpty()}|$pageKey|$instanceId|$url"
}
