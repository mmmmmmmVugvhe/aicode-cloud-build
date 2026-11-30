package com.aicode.feature.plugin.presentation.web

import android.app.Application
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PluginWebSessionActivityTest {

    private val activity = PluginWebSessionActivity()

    init {
        // 未走 onCreate 的裸实例：挂上 base context 让 sendBroadcast 可用。
        val base = ContextWrapper::class.java.getDeclaredField("mBase")
        base.isAccessible = true
        base.set(activity, ApplicationProvider.getApplicationContext<Application>())
        val field = PluginWebSessionActivity::class.java.getDeclaredField("callbackScheme")
        field.isAccessible = true
        field.set(activity, "office-raccoon")
        val key = PluginWebSessionActivity::class.java.getDeclaredField("pageKey")
        key.isAccessible = true
        key.set(activity, "test-page")
        val id = PluginWebSessionActivity::class.java.getDeclaredField("instanceId")
        id.isAccessible = true
        id.set(activity, 1)
    }

    @Test
    fun `callback scheme is intercepted as auth delivery`() {
        assertTrue(activity.handleNavigation(Uri.parse("office-raccoon://auth?token=t")))
    }

    @Test
    fun `intent wrapper is unwrapped before scheme matching`() {
        val wrapped = "intent://auth?token=t#Intent;scheme=office-raccoon;end"
        assertTrue(activity.handleNavigation(Uri.parse(wrapped)))
    }

    @Test
    fun `http and https keep loading inside the session`() {
        assertFalse(activity.handleNavigation(Uri.parse("https://example.com/login")))
        assertFalse(activity.handleNavigation(Uri.parse("http://example.com/")))
    }

    @Test
    fun `other external schemes are blocked`() {
        assertTrue(activity.handleNavigation(Uri.parse("tel:10086")))
        assertTrue(activity.handleNavigation(Uri.parse("market://details?id=x")))
    }
}
