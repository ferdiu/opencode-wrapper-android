package it.ferdiu.opencodewrapper.api

import com.google.net.cronet.okhttptransport.RedirectStrategy
import it.ferdiu.opencodewrapper.OpenCodeApp
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.chromium.net.CronetProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenCodeHttpFactoriesTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        server.shutdown()
        OpenCodeApp.clearTestFactories()
    }

    @Test
    fun `probe role has a five second overall deadline`() {
        assertEquals(
            OpenCodeCronet.FactoryTimeouts(
                callTimeoutMillis = 5_000,
                readTimeoutMillis = 5_000,
                writeTimeoutMillis = 5_000,
                startupTimeoutMillis = 0,
            ),
            OpenCodeCronet.timeoutsFor(OpenCodeCronet.FactoryRole.PROBE),
        )
    }

    @Test
    fun `rest role has a thirty second overall deadline and finite read write timeouts`() {
        val timeouts = OpenCodeCronet.timeoutsFor(OpenCodeCronet.FactoryRole.REST)

        assertEquals(30_000, timeouts.callTimeoutMillis)
        assertEquals(45_000, timeouts.readTimeoutMillis)
        assertEquals(15_000, timeouts.writeTimeoutMillis)
        assertEquals(0, timeouts.startupTimeoutMillis)
        assertTrue(timeouts.readTimeoutMillis > 0)
        assertTrue(timeouts.writeTimeoutMillis > 0)
    }

    @Test
    fun `sse role has a startup deadline and read watchdog without an overall body deadline`() {
        assertEquals(
            OpenCodeCronet.FactoryTimeouts(
                callTimeoutMillis = 0,
                readTimeoutMillis = 45_000,
                writeTimeoutMillis = 15_000,
                startupTimeoutMillis = 15_000,
            ),
            OpenCodeCronet.timeoutsFor(OpenCodeCronet.FactoryRole.SSE),
        )
    }

    @Test
    fun `explicit okhttp backed factories are exposed unchanged`() {
        val probe = OkHttpClient()
        val rest = OkHttpClient()
        val sse = OkHttpClient()
        val factories = OpenCodeHttpFactories(probe, rest, sse)

        assertSame(probe, factories.probe)
        assertSame(rest, factories.rest)
        assertSame(sse, factories.sse)

        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        val request = Request.Builder().url(server.url("/explicit")).build()
        factories.rest.newCall(request).execute().use { response ->
            assertEquals(200, response.code)
        }
        assertEquals("/explicit", server.takeRequest().path)
    }

    @Test
    fun `process wide factories can be injected explicitly for tests`() {
        val probe = OkHttpClient()
        val rest = OkHttpClient()
        val sse = OkHttpClient()
        val factories = OpenCodeHttpFactories(probe, rest, sse)

        OpenCodeApp.installTestFactories(factories)

        assertSame(factories, OpenCodeApp.factories)

        OpenCodeApp.clearTestFactories()
    }

    @Test
    fun `api factories never follow redirects`() {
        assertSame(RedirectStrategy.withoutRedirects(), OpenCodeCronet.redirectStrategy())
    }

    @Test
    fun `provider selection chooses only an enabled app packaged provider`() {
        val fallback = TestProvider(CronetProvider.PROVIDER_NAME_FALLBACK, enabled = true)
        val platform = TestProvider(CronetProvider.PROVIDER_NAME_HTTPENGINE_NATIVE, enabled = true)
        val appPackaged = TestProvider(CronetProvider.PROVIDER_NAME_APP_PACKAGED, enabled = true)

        val selected = OpenCodeCronet.selectAppPackagedProvider(
            providers = listOf(fallback, platform, appPackaged),
            name = { it.name },
            enabled = { it.enabled },
        )

        assertSame(appPackaged, selected)
    }

    @Test
    fun `disabled app packaged provider is not replaced by a fallback provider`() {
        val fallback = TestProvider(CronetProvider.PROVIDER_NAME_FALLBACK, enabled = true)
        val disabledAppPackaged = TestProvider(CronetProvider.PROVIDER_NAME_APP_PACKAGED, enabled = false)

        val selected = OpenCodeCronet.selectAppPackagedProvider(
            providers = listOf(fallback, disabledAppPackaged),
            name = { it.name },
            enabled = { it.enabled },
        )

        assertNull(selected)
    }

    @Test
    fun `missing app packaged provider yields no selection`() {
        val fallback = TestProvider(CronetProvider.PROVIDER_NAME_FALLBACK, enabled = true)
        val platform = TestProvider(CronetProvider.PROVIDER_NAME_HTTPENGINE_NATIVE, enabled = true)

        val selected = OpenCodeCronet.selectAppPackagedProvider(
            providers = listOf(fallback, platform),
            name = { it.name },
            enabled = { it.enabled },
        )

        assertNull(selected)
    }

    @Test
    fun `sse startup deadline cancels a call whose headers do not arrive`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "startup-deadline-test").apply { isDaemon = true }
        }
        try {
            val factory = StartupDeadlineCallFactory(OkHttpClient(), 100L, scheduler)
            val call = factory.newCall(Request.Builder().url(server.url("/stalled")).build())
            val failed = CountDownLatch(1)
            var failure: IOException? = null
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    failure = e
                    failed.countDown()
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })

            assertTrue("call was not canceled by the startup deadline", failed.await(3, TimeUnit.SECONDS))
            assertTrue("startup deadline must cancel the underlying call", call.isCanceled())
            assertTrue(failure is IOException)
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `sse startup deadline is disarmed after response headers arrive`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("event: ready\n\n"))
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "startup-deadline-test").apply { isDaemon = true }
        }
        try {
            val factory = StartupDeadlineCallFactory(OkHttpClient(), 50L, scheduler)
            val call = factory.newCall(Request.Builder().url(server.url("/stream")).build())
            val opened = CountDownLatch(1)
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    opened.countDown()
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                    opened.countDown()
                }
            })

            assertTrue("response did not arrive", opened.await(3, TimeUnit.SECONDS))
            Thread.sleep(150)
            assertFalse("startup deadline must not cancel a stream after headers", call.isCanceled())
        } finally {
            scheduler.shutdownNow()
        }
    }

    private data class TestProvider(val name: String, val enabled: Boolean)
}
