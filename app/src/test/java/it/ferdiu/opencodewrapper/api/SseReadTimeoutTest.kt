package it.ferdiu.opencodewrapper.api

import it.ferdiu.opencodewrapper.data.ServerConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun sseClient(readTimeoutMs: Long = 500): OkHttpClient =
        OkHttpClient.Builder()
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

    @Test
    fun `production sse role keeps a finite read timeout`() {
        // The read timeout is deliberately pinned and must never be 0:
        // 0 means infinite, so a dead stream would never error.
        val timeouts = OpenCodeCronet.timeoutsFor(OpenCodeCronet.FactoryRole.SSE)
        assertEquals(45_000L, timeouts.readTimeoutMillis.toLong())
        assertTrue(timeouts.readTimeoutMillis > 0)
    }

    @Test
    fun `silent v2 stream fails on the read timeout instead of hanging`() = runBlocking {
        server.enqueue(keepaliveThenSilence())

        val client = OpenCodeClientV2(
            serverConfig(),
            rest = OkHttpClient(),
            sse = sseClient(readTimeoutMs = 500),
        )

        val startedAt = System.currentTimeMillis()
        val error = runCatching {
            withTimeout(5_000) { client.events().collect { } }
        }.exceptionOrNull()
        val elapsedMs = System.currentTimeMillis() - startedAt

        assertTrue("expected the SSE read timeout to fail the stream, got $error", error is IOException)
        // It must have opened the stream and waited out the 500 ms read
        // timeout: a fast connect error (no stream, immediate failure) can't
        // satisfy this. The upper bound keeps a genuinely hung read from
        // slipping through.
        assertTrue("failed too fast ($elapsedMs ms) to be the read timeout", elapsedMs >= 400)
        assertTrue("took too long ($elapsedMs ms); the watchdog should have fired", elapsedMs < 4_000)
        assertEquals("/api/event", server.takeRequest(2, TimeUnit.SECONDS)?.path)
    }

    @Test
    fun `silent v1 stream fails on the read timeout instead of hanging`() = runBlocking {
        server.enqueue(keepaliveThenSilence())

        val client = OpenCodeClientV1(
            serverConfig(),
            rest = OkHttpClient(),
            sse = sseClient(readTimeoutMs = 500),
        )

        val startedAt = System.currentTimeMillis()
        val error = runCatching {
            withTimeout(5_000) { client.events().collect { } }
        }.exceptionOrNull()
        val elapsedMs = System.currentTimeMillis() - startedAt

        assertTrue("expected the SSE read timeout to fail the stream, got $error", error is IOException)
        // Same lower/upper bounds as the v2 case: prove the timeout waited for
        // a real read instead of failing on connect.
        assertTrue("failed too fast ($elapsedMs ms) to be the read timeout", elapsedMs >= 400)
        assertTrue("took too long ($elapsedMs ms); the watchdog should have fired", elapsedMs < 4_000)
        assertEquals("/global/event", server.takeRequest(2, TimeUnit.SECONDS)?.path)
    }

    @Test
    fun `a stream that keeps receiving bytes is not killed by the read timeout`() = runBlocking {
        // The watchdog is a per-read socket timeout: every byte (even an SSE
        // comment heartbeat) resets it. This response streams `: heartbeat`
        // comments for ~2 s, so a 500 ms read timeout must never fire while
        // they flow. The outer withTimeout - not the socket - ends collection.
        server.enqueue(streamingHeartbeats())

        val client = OpenCodeClientV2(
            serverConfig(),
            rest = OkHttpClient(),
            sse = sseClient(readTimeoutMs = 500),
        )

        val error = runCatching {
            withTimeout(1_000) { client.events().collect { } }
        }.exceptionOrNull()

        // Cancelled by our own deadline: the bytes kept the socket alive.
        assertTrue(
            "expected the outer timeout to cancel a live stream, got $error",
            error is TimeoutCancellationException,
        )
        // An IOException would mean the read timeout fired despite the bytes -
        // i.e. the heartbeat did not reset the watchdog.
        assertFalse(
            "the watchdog must not kill a streaming connection, got $error",
            error is IOException,
        )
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

    /** A live event stream: a run of `: heartbeat` comment lines (13 bytes
     *  each) paced by `throttleBody`, whose contract is "write this many body
     *  bytes, then sleep for this period" - so 13 bytes every 100 ms, i.e. a
     *  heartbeat well inside any 500 ms read timeout. 20 lines span ~2 s, past
     *  the 1 s test deadline, so the body is still streaming when the test
     *  cancels. Open-ended like a real stream (no Content-Length, KEEP_OPEN). */
    private fun streamingHeartbeats(): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(": heartbeat\n\n".repeat(20))
        .removeHeader("Content-Length")
        .throttleBody(13, 100, TimeUnit.MILLISECONDS)
        .setSocketPolicy(SocketPolicy.KEEP_OPEN)
}
