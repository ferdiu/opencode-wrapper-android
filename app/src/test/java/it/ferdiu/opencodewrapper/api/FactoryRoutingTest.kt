package it.ferdiu.opencodewrapper.api

import it.ferdiu.opencodewrapper.OpenCodeApp
import it.ferdiu.opencodewrapper.data.ServerConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Verifies that the detector and both clients consume the injected role
 *  factories instead of constructing production-owned OkHttp clients, and
 *  that streaming/cancellation semantics survive the factory boundary. */
class FactoryRoutingTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        ApiVersionDetector.invalidate()
        OpenCodeApp.clearTestFactories()
    }

    @After fun tearDown() {
        OpenCodeApp.clearTestFactories()
        ApiVersionDetector.invalidate()
        server.shutdown()
    }

    private fun config(authHeaderValue: String? = null) = ServerConfig(
        baseUrl = server.url("/").toString().trimEnd('/'),
        authHeaderValue = authHeaderValue,
    )

    @Test
    fun `clientFor routes probe rest and sse through the process wide factories`() = runBlocking {
        val probe = RecordingCallFactory(OkHttpClient())
        val rest = RecordingCallFactory(OkHttpClient())
        val sse = RecordingCallFactory(OkHttpClient())
        OpenCodeApp.installTestFactories(OpenCodeHttpFactories(probe, rest, sse))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"version":"2.2.5"}"""))
        val client = ApiVersionDetector.clientFor(config())

        assertEquals("/api/info", server.takeRequest().path)
        assertEquals(1, probe.callCount)
        assertEquals(0, rest.callCount)
        assertEquals(0, sse.callCount)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"version":"2.2.5"}"""))
        assertTrue(client.healthCheck())
        assertEquals("/api/info", server.takeRequest().path)
        assertEquals(1, rest.callCount)
        assertEquals(0, sse.callCount)

        server.enqueue(sseResponse(V2_EVENT))
        val envelope = withTimeout(3_000) { client.events().first() }
        assertEquals("ses_1", (envelope.event as OcEvent.SessionIdle).sessionId)
        assertEquals("/api/event", server.takeRequest().path)
        assertEquals(1, sse.callCount)
        assertEquals(1, probe.callCount)
        assertEquals(1, rest.callCount)
    }

    @Test
    fun `injected factories reach mock web server with auth headers for every role`() = runBlocking {
        OpenCodeApp.installTestFactories(
            OpenCodeHttpFactories(
                probe = OkHttpClient(),
                rest = OkHttpClient(),
                sse = OkHttpClient(),
            ),
        )
        val cfg = config(authHeaderValue = "X-OpenCode-Key: top-secret")

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"version":"2.2.5"}"""))
        val client = ApiVersionDetector.clientFor(cfg)
        val probeRequest = server.takeRequest()
        assertEquals("/api/info", probeRequest.path)
        assertEquals("top-secret", probeRequest.getHeader("X-OpenCode-Key"))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"version":"2.2.5"}"""))
        assertTrue(client.healthCheck())
        val restRequest = server.takeRequest()
        assertEquals("/api/info", restRequest.path)
        assertEquals("top-secret", restRequest.getHeader("X-OpenCode-Key"))

        server.enqueue(sseResponse(V2_EVENT))
        withTimeout(3_000) { client.events().first() }
        val sseRequest = server.takeRequest()
        assertEquals("/api/event", sseRequest.path)
        assertEquals("top-secret", sseRequest.getHeader("X-OpenCode-Key"))
    }

    @Test
    fun `v1 clientFor routes rest and sse through injected factories`() = runBlocking {
        val probe = RecordingCallFactory(OkHttpClient())
        val rest = RecordingCallFactory(OkHttpClient())
        val sse = RecordingCallFactory(OkHttpClient())
        OpenCodeApp.installTestFactories(OpenCodeHttpFactories(probe, rest, sse))

        server.enqueue(MockResponse().setResponseCode(404))
        val client = ApiVersionDetector.clientFor(config(authHeaderValue = "Bearer bare-token"))
        assertTrue(client is OpenCodeClientV1)
        val probeRequest = server.takeRequest()
        assertEquals("/api/info", probeRequest.path)
        assertEquals("Bearer bare-token", probeRequest.getHeader("Authorization"))

        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        assertTrue(client.healthCheck())
        val restRequest = server.takeRequest()
        assertEquals("/global/health", restRequest.path)
        assertEquals("Bearer bare-token", restRequest.getHeader("Authorization"))

        server.enqueue(sseResponse(V1_EVENT))
        val envelope = withTimeout(3_000) { client.events().first() }
        assertEquals("ses_1", (envelope.event as OcEvent.SessionIdle).sessionId)
        assertEquals("/workspace", envelope.directory)
        assertEquals("/global/event", server.takeRequest().path)
        assertEquals(1, probe.callCount)
        assertEquals(1, rest.callCount)
        assertEquals(1, sse.callCount)
    }

    @Test
    fun `streaming sse delivers an event before eof and cancellation cancels the call`() = runBlocking {
        val sse = RecordingCallFactory(OkHttpClient())
        OpenCodeApp.installTestFactories(
            OpenCodeHttpFactories(
                probe = OkHttpClient(),
                rest = OkHttpClient(),
                sse = sse,
            ),
        )

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"version":"2.2.5"}"""))
        val client = ApiVersionDetector.clientFor(config())
        assertEquals("/api/info", server.takeRequest().path)

        // KEEP_OPEN without Content-Length: the event must be delivered while
        // the stream is still open, not only when the body ends.
        server.enqueue(sseResponse(V2_EVENT))
        val startedAt = System.currentTimeMillis()
        val envelope = withTimeout(3_000) { client.events().first() }
        assertEquals("ses_1", (envelope.event as OcEvent.SessionIdle).sessionId)
        assertTrue("event waited for EOF instead of streaming", System.currentTimeMillis() - startedAt < 3_000)

        val call = sse.calls.single()
        assertTrue("flow cancellation must invoke Call.cancel()", call.canceled.await(2, TimeUnit.SECONDS))
        assertTrue(call.isDelegateCanceled)
        assertEquals("/api/event", server.takeRequest().path)
    }

    @Test
    fun `production defaults fail without cronet instead of falling back to okhttp`() = runBlocking {
        OpenCodeApp.clearTestFactories()
        ApiVersionDetector.invalidate()

        try {
            ApiVersionDetector.detect(config())
            fail("expected IllegalStateException without Cronet initialization")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("OpenCodeCronet.initialize"))
        }

        assertEquals(0, server.requestCount)
    }

    private fun sseResponse(eventData: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody("data: $eventData\n\n")
        .removeHeader("Content-Length")
        .setSocketPolicy(SocketPolicy.KEEP_OPEN)

    private class RecordingCallFactory(
        private val delegate: Call.Factory,
    ) : Call.Factory {
        val calls = CopyOnWriteArrayList<RecordingCall>()
        val callCount: Int get() = calls.size

        override fun newCall(request: Request): Call =
            RecordingCall(delegate.newCall(request)).also { calls += it }
    }

    private class RecordingCall(private val delegate: Call) : Call {
        val canceled = CountDownLatch(1)
        val isDelegateCanceled: Boolean get() = delegate.isCanceled()

        override fun request(): Request = delegate.request()

        override fun execute(): Response = delegate.execute()

        override fun enqueue(responseCallback: Callback) = delegate.enqueue(responseCallback)

        override fun cancel() {
            canceled.countDown()
            delegate.cancel()
        }

        override fun isExecuted(): Boolean = delegate.isExecuted()

        override fun isCanceled(): Boolean = delegate.isCanceled()

        override fun timeout(): Timeout = delegate.timeout()

        override fun addEventListener(eventListener: EventListener) {
            delegate.addEventListener(eventListener)
        }

        override fun <T : Any> tag(type: KClass<T>): T? = delegate.tag(type)

        override fun <T> tag(type: Class<out T>): T? = delegate.tag(type)

        override fun <T : Any> tag(type: KClass<T>, computeIfAbsent: () -> T): T =
            delegate.tag(type, computeIfAbsent)

        override fun <T : Any> tag(type: Class<T>, computeIfAbsent: () -> T): T =
            delegate.tag(type, computeIfAbsent)

        override fun clone(): Call = RecordingCall(delegate.clone())
    }

    private companion object {
        const val V2_EVENT =
            """{"id":"evt_1","created":1,"type":"session.idle","data":{"sessionID":"ses_1"}}"""
        const val V1_EVENT =
            """{"directory":"/workspace","payload":{"type":"session.idle","properties":{"sessionID":"ses_1"}}}"""
    }
}
