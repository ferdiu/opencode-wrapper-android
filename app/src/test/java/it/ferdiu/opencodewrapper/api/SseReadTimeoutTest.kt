package it.ferdiu.opencodewrapper.api

import it.ferdiu.opencodewrapper.data.ServerConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The SSE stream must never be read with an infinite timeout: a half-open
 *  connection (server restart, reverse-proxy or Tailscale flap) would
 *  otherwise hang forever and notifications would silently stop until the
 *  app restarts.
 *
 *  The watchdog tests use `runBlocking` rather than `runTest` on purpose: the
 *  read timeout is a real socket timeout, so it has to run on real time. */
class SseReadTimeoutTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() = server.shutdown()

    private fun serverConfig(): ServerConfig =
        ServerConfig(baseUrl = server.url("/").toString().trimEnd('/'), authHeaderValue = null)

    @Test
    fun `default http client keeps a finite read timeout`() {
        // Regression guard: 0 (infinite) means a dead stream never errors.
        assertEquals(45_000, OpenCodeClientV1.defaultHttpClient().readTimeoutMillis)
        assertEquals(45_000, OpenCodeClientV2.defaultHttpClient().readTimeoutMillis)
    }

    @Test
    fun `silent v2 stream fails on the read timeout instead of hanging`() = runBlocking {
        server.enqueue(keepaliveThenSilence())

        val client = OpenCodeClientV2(
            serverConfig(),
            OpenCodeClientV2.defaultHttpClient(readTimeoutMs = 500),
        )

        val error = runCatching {
            withTimeout(5_000) { client.events().collect { } }
        }.exceptionOrNull()

        assertTrue("expected the SSE read timeout to fail the stream, got $error", error is IOException)
        assertEquals("/api/event", server.takeRequest(2, TimeUnit.SECONDS)?.path)
    }

    @Test
    fun `silent v1 stream fails on the read timeout instead of hanging`() = runBlocking {
        server.enqueue(keepaliveThenSilence())

        val client = OpenCodeClientV1(
            serverConfig(),
            OpenCodeClientV1.defaultHttpClient(readTimeoutMs = 500),
        )

        val error = runCatching {
            withTimeout(5_000) { client.events().collect { } }
        }.exceptionOrNull()

        assertTrue("expected the SSE read timeout to fail the stream, got $error", error is IOException)
        assertEquals("/global/event", server.takeRequest(2, TimeUnit.SECONDS)?.path)
    }

    /** An SSE response that sends one keepalive and then goes silent while the
     *  socket stays open - the half-open stream a dead proxy or a restarted
     *  server leaves behind. Content-Length is dropped on purpose: a real
     *  event stream is open-ended, so the client blocks waiting for more bytes
     *  (and hits the read timeout) instead of seeing a clean end-of-body. */
    private fun keepaliveThenSilence(): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(": heartbeat\n\n")
        .removeHeader("Content-Length")
        .setSocketPolicy(SocketPolicy.KEEP_OPEN)
}
