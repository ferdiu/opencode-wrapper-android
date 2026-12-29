package it.ferdiu.opencodewrapper.api

import java.io.IOException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.Response
import okio.Timeout

/**
 * Process-wide HTTP transports for the three traffic roles. Production builds
 * get these from [OpenCodeCronet]; tests may construct OkHttp-backed instances
 * explicitly without changing the production provider rules.
 */
data class OpenCodeHttpFactories(
    val probe: Call.Factory,
    val rest: Call.Factory,
    val sse: Call.Factory,
)

/**
 * Gives an SSE call until response headers arrive to complete its startup.
 *
 * The Cronet bridge's call timeout covers the whole response body as well, so
 * it cannot express "15-second startup deadline, then a 45-second per-read
 * watchdog and no overall body deadline". This wrapper cancels the underlying
 * call only while waiting for headers and disarms the deadline as soon as a
 * response (or failure) is delivered.
 */
internal class StartupDeadlineCallFactory(
    private val delegate: Call.Factory,
    private val startupTimeoutMillis: Long,
    private val scheduler: ScheduledExecutorService,
) : Call.Factory {

    init {
        require(startupTimeoutMillis > 0) { "Startup timeout must be positive" }
    }

    override fun newCall(request: Request): Call =
        StartupDeadlineCall(delegate.newCall(request), startupTimeoutMillis, scheduler)
}

private class StartupDeadlineCall(
    private val delegate: Call,
    private val startupTimeoutMillis: Long,
    private val scheduler: ScheduledExecutorService,
) : Call {

    private val lock = Any()
    private var finished = false
    private var deadlineExceeded = false
    private var callbackDelivered = false
    private var deadlineTask: ScheduledFuture<*>? = null

    override fun request(): Request = delegate.request()

    override fun execute(): Response {
        arm()
        val response = try {
            delegate.execute()
        } catch (e: IOException) {
            disarmFinished()
            throw e
        }
        val expired: Boolean
        synchronized(lock) {
            finished = true
            expired = deadlineExceeded
            disarmLocked()
        }
        if (expired || delegate.isCanceled()) {
            response.close()
            throw IOException(if (expired) timeoutMessage() else "Canceled")
        }
        return response
    }

    override fun enqueue(responseCallback: Callback) {
        arm()
        try {
            delegate.enqueue(object : Callback {
                override fun onResponse(call: Call, response: Response) {
                    var deliver = false
                    var expired = false
                    synchronized(lock) {
                        if (!callbackDelivered) {
                            callbackDelivered = true
                            finished = true
                            expired = deadlineExceeded
                            disarmLocked()
                            deliver = true
                        }
                    }
                    if (!deliver) {
                        response.close()
                        return
                    }
                    if (expired) {
                        response.close()
                        responseCallback.onFailure(this@StartupDeadlineCall, IOException(timeoutMessage()))
                    } else {
                        responseCallback.onResponse(this@StartupDeadlineCall, response)
                    }
                }

                override fun onFailure(call: Call, e: IOException) {
                    val deliver = synchronized(lock) {
                        if (callbackDelivered) {
                            false
                        } else {
                            callbackDelivered = true
                            finished = true
                            disarmLocked()
                            true
                        }
                    }
                    if (deliver) {
                        responseCallback.onFailure(this@StartupDeadlineCall, e)
                    }
                }
            })
        } catch (t: Throwable) {
            disarmFinished()
            throw t
        }
    }

    override fun cancel() {
        synchronized(lock) {
            finished = true
            disarmLocked()
        }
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

    override fun clone(): Call =
        StartupDeadlineCall(delegate.clone(), startupTimeoutMillis, scheduler)

    private fun arm() {
        synchronized(lock) {
            finished = false
            deadlineExceeded = false
            callbackDelivered = false
            deadlineTask = scheduler.schedule(
                {
                    val shouldCancel = synchronized(lock) {
                        if (finished || deadlineExceeded) {
                            false
                        } else {
                            finished = true
                            deadlineExceeded = true
                            true
                        }
                    }
                    if (shouldCancel) delegate.cancel()
                },
                startupTimeoutMillis,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun disarmFinished() {
        synchronized(lock) {
            finished = true
            disarmLocked()
        }
    }

    private fun disarmLocked() {
        deadlineTask?.cancel(false)
        deadlineTask = null
    }

    private fun timeoutMessage(): String =
        "Cronet request startup deadline exceeded after ${startupTimeoutMillis}ms"
}
