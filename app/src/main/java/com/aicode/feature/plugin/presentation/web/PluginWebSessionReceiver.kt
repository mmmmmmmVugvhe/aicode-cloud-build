package com.aicode.feature.plugin.presentation.web

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class PluginWebSessionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PluginWebSessionBus.ACTION_CALLBACK) return
        val pageKey = intent.getStringExtra(PluginWebSessionBus.EXTRA_PAGE_KEY) ?: return
        val instanceId = intent.getIntExtra(PluginWebSessionBus.EXTRA_INSTANCE_ID, -1)
        val url = intent.getStringExtra(PluginWebSessionBus.EXTRA_URL) ?: return
        PluginWebSessionBus.dispatchCallback(pageKey, instanceId, url)
    }
}
