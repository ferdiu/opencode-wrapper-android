package it.ferdiu.opencodewrapper.service

import it.ferdiu.opencodewrapper.OpenCodeApp
import it.ferdiu.opencodewrapper.api.ApiConfigurationException
import it.ferdiu.opencodewrapper.api.ApiVersionDetector
import it.ferdiu.opencodewrapper.api.ApiVersionException
import it.ferdiu.opencodewrapper.api.OpenCodeHttpFactories
import it.ferdiu.opencodewrapper.data.ServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import javax.net.ssl.SSLHandshakeException

/** Plain JVM tests for classifying API client resolution failures: the event
 *  loop retries transport errors, stops on strict-v2 rejection, and never
 *  treats coroutine cancellation as reconnectable. */
class ClientResolutionTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        OpenCodeApp.installTestFactories(
            OpenCodeHttpFactories(OkHttpClient(), OkHttpClient(), OkHttpClient()),
        )
        ApiVersionDetector.invalidate()
    }

    @After fun tearDown() {
        OpenCodeApp.clearTestFactories()
        ApiVersionDetector.invalidate()
        server.shutdown()
    }

    private fun config(
        baseUrl: String = server.url("/").toString().trimEnd('/'),
        v1CompatMode: Boolean = true,
    ) = ServerConfig(
        baseUrl = baseUrl,
        authHeaderValue = null,
        v1CompatMode = v1CompatMode,
    )

    @Test
    fun `tls handshake failure is classified retryable and not cached`() = runTest {
        OpenCodeApp.installTestFactories(
            OpenCodeHttpFactories(
                probe = OkHttpClient.Builder()
                    .addInterceptor { throw SSLHandshakeException("handshake failed") }
                    .build(),
                rest = OkHttpClient(),
                sse = OkHttpClient(),
            ),
        )

        val outcome = resolveClientFor(config(baseUrl = "https://localhost:1"))

        assertTrue(outcome is ClientForOutcome.RetryableFailure)
        assertTrue((outcome as ClientForOutcome.RetryableFailure).error is SSLHandshakeException)
        assertNull(ApiVersionDetector.cached("https://localhost:1"))
    }

    @Test
    fun `strict v2 rejection is terminal`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))

        val outcome = resolveClientFor(config(v1CompatMode = false))

        assertTrue(outcome is ClientForOutcome.TerminalRejection)
        assertEquals(ApiVersionException::class.java, (outcome as ClientForOutcome.TerminalRejection).error.javaClass)
    }

    @Test
    fun `redirect probe is terminal configuration rejection`() = runTest {
        OpenCodeApp.installTestFactories(
            OpenCodeHttpFactories(
                probe = OkHttpClient.Builder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build(),
                rest = OkHttpClient(),
                sse = OkHttpClient(),
            ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "https://redirect.invalid/api/info"),
        )

        val outcome = resolveClientFor(config(v1CompatMode = false))

        assertTrue(outcome is ClientForOutcome.TerminalRejection)
        assertTrue((outcome as ClientForOutcome.TerminalRejection).error is ApiConfigurationException)
    }

    @Test
    fun `cancellation is rethrown and not classified as retryable`() = runTest {
        try {
            resolveClientFor(config()) { throw CancellationException("cancelled") }
            fail("expected CancellationException")
        } catch (e: CancellationException) {
            // expected: cancellation must never be treated as reconnectable
        }
    }
}
