package com.aicode.feature.plugin.presentation.web

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PluginWebSessionBusTest {

    private val keys = mutableListOf<String>()

    @After
    fun tearDown() {
        keys.forEach { PluginWebSessionBus.removeListener(it) }
        for (id in 0 until PluginWebSessionBus.MAX_INSTANCES) {
            PluginWebSessionBus.releaseSession(id, "owner-$id")
            PluginWebSessionBus.releaseSession(id, "stale-$id")
        }
    }

    private fun listen(key: String, sink: MutableList<Pair<Int, String>>) {
        keys += key
        PluginWebSessionBus.addListener(key) { id, url -> sink += id to url }
    }

    @Test
    fun `callback follows the current session owner instead of the stale page key`() {
        val stale = mutableListOf<Pair<Int, String>>()
        val fresh = mutableListOf<Pair<Int, String>>()
        listen("stale-3", stale)
        listen("owner-3", fresh)
        PluginWebSessionBus.claimSession(3, "owner-3")

        PluginWebSessionBus.dispatchCallback("stale-3", 3, "office-raccoon://done")

        assertEquals(emptyList<Pair<Int, String>>(), stale)
        assertEquals(listOf(3 to "office-raccoon://done"), fresh)
    }

    @Test
    fun `releasing only drops ownership held by the same page`() {
        val fresh = mutableListOf<Pair<Int, String>>()
        listen("owner-4", fresh)
        PluginWebSessionBus.claimSession(4, "owner-4")

        PluginWebSessionBus.releaseSession(4, "stale-4")
        PluginWebSessionBus.dispatchCallback("x", 4, "office-raccoon://a")
        assertEquals(1, fresh.size)

        PluginWebSessionBus.releaseSession(4, "owner-4")
        assertNull(PluginWebSessionBus.sessionOwner(4))
    }

    @Test
    fun `duplicate broadcast delivery is deduplicated by callback marker`() {
        val sink = mutableListOf<Pair<Int, String>>()
        listen("owner-5", sink)
        PluginWebSessionBus.claimSession(5, "owner-5")

        val context = ApplicationProvider.getApplicationContext<Application>()
        PluginWebSessionBus.sendCallback(context, "owner-5", 5, "office-raccoon://ok")

        // 广播随后到达时同一条回调已被标记，Receiver 不再二次投递。
        assertEquals(false,
            PluginWebSessionBus.markDelivered("owner-5", 5, "office-raccoon://ok"))
        assertEquals(listOf(5 to "office-raccoon://ok"), sink)
    }

    @Test
    fun `unknown instance callback is dropped`() {
        val sink = mutableListOf<Pair<Int, String>>()
        listen("owner-9", sink)
        PluginWebSessionBus.dispatchCallback("owner-9", PluginWebSessionBus.MAX_INSTANCES, "x://")
        assertEquals(emptyList<Pair<Int, String>>(), sink)
    }
}
