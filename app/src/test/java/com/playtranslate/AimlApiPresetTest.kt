package com.playtranslate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.translation.KeyStatus
import com.playtranslate.translation.KeyValidator
import com.playtranslate.translation.OnlineBackendFactory
import com.playtranslate.translation.OnlineServiceInstance
import com.playtranslate.translation.OpenAiPreset
import com.playtranslate.translation.ServiceType
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress
import java.util.Collections

/**
 * The AI/ML API preset: its endpoint is pinned to api.aimlapi.com whatever
 * URL the record carries, its key is checked on GET /key (its /models is
 * public, like OpenRouter's), and the key does not follow a redirect to
 * another host.
 */
@RunWith(RobolectricTestRunner::class)
class AimlApiPresetTest {

    private val servers = mutableListOf<HttpServer>()

    @After fun tearDown() {
        servers.forEach { it.stop(0) }
    }

    private fun instance(baseUrl: String = "") = OnlineServiceInstance(
        id = "aimlapi-test", type = ServiceType.OPENAI, enabled = true,
        preset = OpenAiPreset.AIMLAPI, baseUrl = baseUrl,
    )

    private fun start(configure: (HttpServer) -> Unit): String {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        configure(http)
        http.start()
        servers += http
        return "http://127.0.0.1:${http.address.port}"
    }

    private fun validate(baseUrl: String, key: String): KeyStatus {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = OnlineBackendFactory.build(
            context, context.getSharedPreferences("test_prefs", Context.MODE_PRIVATE),
            instance(), live = false,
        )
        return runBlocking { (backend as KeyValidator).validateKey(key, baseUrl) }
    }

    /** A stale or hand-edited baseUrl on the record never moves the key
     *  off api.aimlapi.com: the preset pins the exact host, over https. */
    @Test fun `the endpoint is pinned to api aimlapi com`() {
        listOf("", "https://evil.example/v1", "https://api.aimlapi.com.evil.example/v1").forEach { stored ->
            val url = OnlineBackendFactory.resolveBaseUrl(instance(stored)).toHttpUrl()
            assertEquals(stored, "api.aimlapi.com", url.host)
            assertTrue(stored, url.isHttps)
            assertEquals(stored, "https://api.aimlapi.com/v1/key", url.toString().trimEnd('/') + "/key")
        }
    }

    /** /models answers 200 to anyone, so only /key can tell a good key from
     *  a bad one. Probing /models would report every key as unverifiable. */
    @Test fun `the key is checked on key, not on the public models list`() {
        val base = start { http ->
            http.createContext("/models") { ex ->
                val body = """{"object":"list","data":[]}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            http.createContext("/key") { ex ->
                val good = ex.requestHeaders.getFirst("Authorization") == "Bearer good-key"
                val body = (if (good) """{"data":{}}""" else """{"status":401}""").toByteArray()
                ex.sendResponseHeaders(if (good) 200 else 401, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        assertEquals(KeyStatus.Ok, validate(base, "good-key"))
        assertEquals(KeyStatus.Invalid("HTTP 401"), validate(base, "bad-key"))
    }

    /** A redirect from the AI/ML API endpoint to another host reaches that
     *  host without the Bearer key. */
    @Test fun `the key does not follow a redirect to another host`() {
        val seenElsewhere = Collections.synchronizedList(mutableListOf<String?>())
        val elsewhere = start { http ->
            http.createContext("/") { ex ->
                seenElsewhere += ex.requestHeaders.getFirst("Authorization")
                ex.sendResponseHeaders(401, -1)
                ex.close()
            }
        }
        val seenAtOrigin = Collections.synchronizedList(mutableListOf<String?>())
        val origin = start { http ->
            http.createContext("/key") { ex ->
                seenAtOrigin += ex.requestHeaders.getFirst("Authorization")
                ex.responseHeaders.add("Location", "$elsewhere/key")
                ex.sendResponseHeaders(307, -1)
                ex.close()
            }
        }
        validate(origin, "secret-key")
        assertEquals("the origin got the key", "Bearer secret-key", seenAtOrigin.first())
        assertTrue("the redirect was followed", seenElsewhere.isNotEmpty())
        seenElsewhere.forEach { assertNull("no key on the other host", it) }
    }
}
