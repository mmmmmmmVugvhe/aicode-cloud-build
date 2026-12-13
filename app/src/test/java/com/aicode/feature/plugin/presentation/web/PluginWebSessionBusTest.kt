package com.aicode.feature.plugin.presentation.web

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PluginWebSessionBusTest {

    private val keys = mutableListOf<String>()

    @After
    fun tearDown() {
        keys.forEach { PluginWebSessionBus.removeListener(it) }
    }

    private fun listen(key: String, sink: MutableList<Pair<Int, String>>) {
        keys += key
        PluginWebSessionBus.addListener(key) { id, url -> sink += id to url }
    }

    @Test
    fun `callback is delivered to its page with the instance id and url`() {
        val sink = mutableListOf<Pair<Int, String>>()
        listen("page-3", sink)

        PluginWebSessionBus.dispatchCallback("page-3", 3, "office-raccoon://done")

        assertEquals(listOf(3 to "office-raccoon://done"), sink)
    }

    @Test
    fun `callback for one page does not reach a different page listener`() {
        val first = mutableListOf<Pair<Int, String>>()
        val second = mutableListOf<Pair<Int, String>>()
        listen("page-a", first)
        listen("page-b", second)

        PluginWebSessionBus.dispatchCallback("page-b", 4, "office-raccoon://done")

        assertEquals(emptyList<Pair<Int, String>>(), first)
        assertEquals(listOf(4 to "office-raccoon://done"), second)
    }

    @Test
    fun `removed listener no longer receives callbacks`() {
        val sink = mutableListOf<Pair<Int, String>>()
        listen("page-removed", sink)
        PluginWebSessionBus.removeListener("page-removed")

        PluginWebSessionBus.dispatchCallback("page-removed", 5, "office-raccoon://done")

        assertEquals(emptyList<Pair<Int, String>>(), sink)
    }

    @Test
    fun `callback broadcast reaches the listener through the receiver`() {
        val sink = mutableListOf<Pair<Int, String>>()
        listen("page-5", sink)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val url = "office-raccoon://done"

        PluginWebSessionBus.sendCallback(context, "page-5", 5, url)
        val callback = shadowOf(context).broadcastIntents.single {
            it.action == PluginWebSessionBus.ACTION_CALLBACK
        }
        assertEquals(PluginWebSessionReceiver::class.java.name, callback.component?.className)
        PluginWebSessionReceiver().onReceive(context, callback)

        assertEquals(listOf(5 to url), sink)
    }

    @Test
    fun `out of range instance callbacks are dropped`() {
        val sink = mutableListOf<Pair<Int, String>>()
        listen("page-9", sink)

        PluginWebSessionBus.dispatchCallback("page-9", -1, "office-raccoon://done")
        PluginWebSessionBus.dispatchCallback("page-9", PluginWebSessionBus.MAX_INSTANCES, "office-raccoon://done")

        assertEquals(emptyList<Pair<Int, String>>(), sink)
    }
}
