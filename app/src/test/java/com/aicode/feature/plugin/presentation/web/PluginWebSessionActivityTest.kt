package com.aicode.feature.plugin.presentation.web

import android.app.Application
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PluginWebSessionActivityTest {

    private lateinit var activity: PluginWebSessionActivity
    private lateinit var application: Application

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        activity = PluginWebSessionActivity()
        ContextWrapper::class.java.getDeclaredField("mBase").apply {
            isAccessible = true
            set(activity, application)
        }
        mapOf("callbackScheme" to "office-raccoon", "pageKey" to "test-page", "instanceId" to 1)
            .forEach { (name, value) ->
                PluginWebSessionActivity::class.java.getDeclaredField(name).apply {
                    isAccessible = true
                    set(activity, value)
                }
            }
    }

    private fun navigate(url: String): Boolean =
        PluginWebSessionActivity::class.java.getDeclaredMethod("handleNavigation", Uri::class.java).run {
            isAccessible = true
            invoke(activity, Uri.parse(url)) as Boolean
        }

    @Test
    fun `callback scheme is intercepted and delivered through an explicit broadcast`() {
        val url = "office-raccoon://auth?token=test-value"
        assertTrue(navigate(url))

        val callback = shadowOf(application).broadcastIntents.single {
            it.action == PluginWebSessionBus.ACTION_CALLBACK
        }
        assertEquals(PluginWebSessionReceiver::class.java.name, callback.component?.className)
        assertEquals("test-page", callback.getStringExtra(PluginWebSessionBus.EXTRA_PAGE_KEY))
        assertEquals(1, callback.getIntExtra(PluginWebSessionBus.EXTRA_INSTANCE_ID, -1))
        assertEquals(url, callback.getStringExtra(PluginWebSessionBus.EXTRA_URL))
    }

    @Test
    fun `http and https keep loading inside the session`() {
        assertFalse(navigate("https://example.com/login"))
        assertFalse(navigate("http://example.com/"))
        assertTrue(shadowOf(application).broadcastIntents.none {
            it.action == PluginWebSessionBus.ACTION_CALLBACK
        })
    }

    @Test
    fun `unmatched external schemes are blocked without an auth callback`() {
        assertTrue(navigate("tel:10086"))
        assertTrue(navigate("market://details?id=x"))
        assertTrue(navigate("intent://auth#Intent;scheme=other;end"))
        assertTrue(shadowOf(application).broadcastIntents.none {
            it.action == PluginWebSessionBus.ACTION_CALLBACK
        })
    }

    @Test
    fun `missing scheme is blocked`() {
        assertTrue(navigate("/relative/path"))
    }
}
