package com.aicode.feature.plugin.presentation.web

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap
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
    private val schemePattern = Regex("^[a-z][a-z0-9+.-]*$", RegexOption.IGNORE_CASE)

    // activity-alias 的 android:name 相对 namespace（Java 包名）解析，而 ComponentName 的类名部分
    // 只能用 Java 类名：beta/debug 变体带 applicationIdSuffix，用 context.packageName 会拼成
    // com.aicode.beta.plugin.web.SessionN，导致 ActivityNotFoundException。
    private val sessionClassPackage: String =
        PluginWebSessionActivity::class.java.name.substringBefore(".feature.")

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

    internal fun sendCallback(context: Context, pageKey: String, instanceId: Int, url: String) {
        val intent = Intent(ACTION_CALLBACK).apply {
            component = ComponentName(context, PluginWebSessionReceiver::class.java)
            putExtra(EXTRA_PAGE_KEY, pageKey)
            putExtra(EXTRA_INSTANCE_ID, instanceId)
            putExtra(EXTRA_URL, url)
        }
        context.sendBroadcast(intent)
    }

    internal fun dispatchCallback(pageKey: String, instanceId: Int, url: String) {
        if (instanceId !in 0 until MAX_INSTANCES) return
        listeners[pageKey]?.invoke(instanceId, url)
    }
}
