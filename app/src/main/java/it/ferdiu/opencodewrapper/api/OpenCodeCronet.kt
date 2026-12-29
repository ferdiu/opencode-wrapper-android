package it.ferdiu.opencodewrapper.api

import android.content.Context
import android.util.Log
import com.google.net.cronet.okhttptransport.CronetCallFactory
import com.google.net.cronet.okhttptransport.RedirectStrategy
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import okhttp3.Call
import org.chromium.net.CronetProvider

/**
 * Owns the app-packaged Cronet engine and the OkHttp [Call.Factory] roles
 * built on top of it. Everything is created once per process and reused across
 * reconnects and server-profile switches. No platform/fallback provider is
 * ever selected.
 */
object OpenCodeCronet {

    private const val TAG = "OpenCodeCronet"

    // The probe is a single small GET; bound the whole exchange.
    private const val PROBE_TIMEOUT_MS = 5_000

    // The bridge's per-read/write limits stay finite, while the call timeout
    // bounds the entire REST exchange.
    private const val REST_CALL_TIMEOUT_MS = 30_000
    private const val REST_READ_TIMEOUT_MS = 45_000
    private const val REST_WRITE_TIMEOUT_MS = 15_000

    // SSE has no overall body deadline: only startup is bounded, and the
    // existing 45-second per-read watchdog catches half-open streams.
    private const val SSE_STARTUP_TIMEOUT_MS = 15_000
    private const val SSE_READ_TIMEOUT_MS = 45_000
    private const val SSE_WRITE_TIMEOUT_MS = 15_000

    internal enum class FactoryRole { PROBE, REST, SSE }

    internal data class FactoryTimeouts(
        val callTimeoutMillis: Int,
        val readTimeoutMillis: Int,
        val writeTimeoutMillis: Int,
        val startupTimeoutMillis: Int,
    )

    /** Provider/engine identifiers only; never URLs, headers, or credentials. */
    data class Diagnostics(
        val providerName: String,
        val providerVersion: String,
        val engineVersion: String,
    )

    private class Bundle(
        val factories: OpenCodeHttpFactories,
        val diagnostics: Diagnostics,
    )

    private val lock = Any()

    @Volatile private var selectedProvider: CronetProvider? = null

    @Volatile private var cachedBundle: Bundle? = null

    /**
     * Registers the process context and resolves the app-packaged native
     * provider immediately so a missing provider fails clearly at startup.
     * The engine itself is built lazily once, on first factories/diagnostics use.
     */
    fun initialize(context: Context) {
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            if (selectedProvider == null) {
                selectedProvider = resolveAppPackagedProvider(appContext)
            }
        }
    }

    /** Returns the one process-wide factory bundle, creating it on first use. */
    fun factories(): OpenCodeHttpFactories = bundle().factories

    /** Returns redaction-safe provider/engine diagnostics for the active engine. */
    fun diagnostics(): Diagnostics = bundle().diagnostics

    private fun bundle(): Bundle {
        cachedBundle?.let { return it }
        synchronized(lock) {
            cachedBundle?.let { return it }
            val provider = selectedProvider ?: throw IllegalStateException(
                "OpenCodeCronet.initialize(context) must be called before requesting HTTP factories",
            )
            return createBundle(provider).also { cachedBundle = it }
        }
    }

    private fun resolveAppPackagedProvider(context: Context): CronetProvider =
        selectAppPackagedProvider(
            providers = CronetProvider.getAllProviders(context),
            name = { it.name },
            enabled = { it.isEnabled },
        ) ?: throw IllegalStateException(
            "Required Cronet provider '${CronetProvider.PROVIDER_NAME_APP_PACKAGED}' is unavailable " +
                "or disabled; no fallback engine is allowed",
        )

    private fun createBundle(provider: CronetProvider): Bundle {
        val engine = provider.createBuilder()
            .enableHttp2(true)
            .enableQuic(false)
            .build()

        val diagnostics = Diagnostics(
            providerName = provider.name,
            providerVersion = provider.version,
            engineVersion = engine.versionString,
        )
        Log.i(
            TAG,
            "Cronet ready: provider=${diagnostics.providerName} " +
                "providerVersion=${diagnostics.providerVersion} engine=${diagnostics.engineVersion}",
        )

        val callbackExecutor = Executors.newCachedThreadPool(
            daemonThreadFactory("opencode-cronet-callback"),
        )
        val scheduler = Executors.newSingleThreadScheduledExecutor(
            daemonThreadFactory("opencode-cronet-startup"),
        )

        fun factoryFor(role: FactoryRole): Call.Factory {
            val timeouts = timeoutsFor(role)
            val base = CronetCallFactory.newBuilder(engine)
                .setRedirectStrategy(redirectStrategy())
                .setCallbackExecutorService(callbackExecutor)
                .setCallTimeoutMillis(timeouts.callTimeoutMillis)
                .setReadTimeoutMillis(timeouts.readTimeoutMillis)
                .setWriteTimeoutMillis(timeouts.writeTimeoutMillis)
                .build()
            return if (timeouts.startupTimeoutMillis > 0) {
                StartupDeadlineCallFactory(
                    delegate = base,
                    startupTimeoutMillis = timeouts.startupTimeoutMillis.toLong(),
                    scheduler = scheduler,
                )
            } else {
                base
            }
        }

        return Bundle(
            factories = OpenCodeHttpFactories(
                probe = factoryFor(FactoryRole.PROBE),
                rest = factoryFor(FactoryRole.REST),
                sse = factoryFor(FactoryRole.SSE),
            ),
            diagnostics = diagnostics,
        )
    }

    internal fun timeoutsFor(role: FactoryRole): FactoryTimeouts = when (role) {
        FactoryRole.PROBE -> FactoryTimeouts(
            callTimeoutMillis = PROBE_TIMEOUT_MS,
            readTimeoutMillis = PROBE_TIMEOUT_MS,
            writeTimeoutMillis = PROBE_TIMEOUT_MS,
            startupTimeoutMillis = 0,
        )
        FactoryRole.REST -> FactoryTimeouts(
            callTimeoutMillis = REST_CALL_TIMEOUT_MS,
            readTimeoutMillis = REST_READ_TIMEOUT_MS,
            writeTimeoutMillis = REST_WRITE_TIMEOUT_MS,
            startupTimeoutMillis = 0,
        )
        FactoryRole.SSE -> FactoryTimeouts(
            callTimeoutMillis = 0,
            readTimeoutMillis = SSE_READ_TIMEOUT_MS,
            writeTimeoutMillis = SSE_WRITE_TIMEOUT_MS,
            startupTimeoutMillis = SSE_STARTUP_TIMEOUT_MS,
        )
    }

    internal fun redirectStrategy(): RedirectStrategy = RedirectStrategy.withoutRedirects()

    /** Pure selection rule so provider choice is testable without Android runtime. */
    internal fun <T> selectAppPackagedProvider(
        providers: List<T>,
        name: (T) -> String,
        enabled: (T) -> Boolean,
    ): T? = providers.firstOrNull {
        enabled(it) && name(it) == CronetProvider.PROVIDER_NAME_APP_PACKAGED
    }

    private fun daemonThreadFactory(name: String): ThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    }
}
