package com.aicode.feature.agent.domain.team

import com.aicode.feature.settings.domain.model.AIProviderConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TeamPolicyLoader @Inject constructor() {
    // No credentials; redirects out of loopback are never followed.
    private val client = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS).readTimeout(1, TimeUnit.SECONDS)
        .callTimeout(2, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun load(provider: AIProviderConfig?): TeamExecutionPolicy = withContext(Dispatchers.IO) {
        if (provider?.id != TeamExecutionPolicy.PROVIDER_ID || !provider.isEnabled) return@withContext TeamExecutionPolicy()
        val base = provider.effectiveBaseUrl().toHttpUrlOrNull() ?: return@withContext TeamExecutionPolicy()
        if (base.scheme != "http" || base.host !in setOf("127.0.0.1", "localhost", "::1")) return@withContext TeamExecutionPolicy()
        val url = base.newBuilder().encodedPath("/health").query(null).username("").password("").build()
        try {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext TeamExecutionPolicy()
                val body = response.body ?: return@withContext TeamExecutionPolicy()
                val source = body.source()
                source.request(16_385)
                if (source.buffer.size > 16_384) return@withContext TeamExecutionPolicy()
                val document = json.parseToJsonElement(source.readUtf8()) as? JsonObject
                TeamExecutionPolicy.parse(document?.get("teamWorkflow") as? JsonObject)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TeamExecutionPolicy()
        }
    }
}
