package com.aicode.feature.plugin.presentation.web

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

class PluginWebSessionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PluginWebSessionBus.ACTION_CALLBACK) return
        val pageKey = intent.getStringExtra(PluginWebSessionBus.EXTRA_PAGE_KEY) ?: return
        val instanceId = intent.getIntExtra(PluginWebSessionBus.EXTRA_INSTANCE_ID, -1)
        val url = intent.getStringExtra(PluginWebSessionBus.EXTRA_URL) ?: return
        val pluginId = intent.getStringExtra("pluginId")
        // 工作台已在主进程同步投递过同一条回调，广播到达时跳过，避免事件发两次。
        if (!PluginWebSessionBus.markDelivered(pluginId, pageKey, instanceId, url)) return
        PluginWebSessionBus.dispatchCallback(pluginId, pageKey, instanceId, url)
        // 回调从独立 Session 进程送达：页面监听器不在了也给用户一个可见结果，
        // 否则「输了验证码但页面没反应」看起来像没提交。
        val delivered = PluginWebSessionBus.hasListener(pluginId, pageKey, instanceId)
        val text = if (delivered) "授权回调已提交" else "授权回调已收到，页面已更新后才会生效"
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }
}
