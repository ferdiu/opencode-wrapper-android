package it.ferdiu.opencodewrapper.service

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import it.ferdiu.opencodewrapper.api.ApiConfigurationException
import it.ferdiu.opencodewrapper.api.ApiVersionException
import it.ferdiu.opencodewrapper.api.OcEnvelope
import it.ferdiu.opencodewrapper.api.OcEvent
import it.ferdiu.opencodewrapper.api.OpenCodeClient
import it.ferdiu.opencodewrapper.api.SessionSnapshot
import it.ferdiu.opencodewrapper.data.ServerConfig
import it.ferdiu.opencodewrapper.data.ServerProfileStore
import it.ferdiu.opencodewrapper.notifications.NotificationHelper
import it.ferdiu.opencodewrapper.notifications.NotificationRouter
import it.ferdiu.opencodewrapper.notifications.SessionNotificationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.collect

/**
 * Keeps a single OpenCode event connection alive for as long as Android will
 * let us, independent of whether MainActivity/WebView is visible or has been
 * suspended by the OS.
 *
 * This is a `specialUse` foreground service (see manifest) rather than
 * `dataSync`, because "maintain an indefinite live connection to a
 * self-hosted dev-tool server" doesn't fit any of the other declared
 * foreground service types and isn't a bounded data-transfer task.
 */
class OpenCodeEventService : LifecycleService() {

    private lateinit var profileStore: ServerProfileStore
    private lateinit var notificationRouter: NotificationRouter
    private lateinit var notificationRegistry: SessionNotificationRegistry
    private val reconnectPolicy = ReconnectPolicy()

    private var running = false

    /** Last text posted to the foreground notification, so a repeated
     *  onStartCommand (every activity resume re-starts the service) leaves the
     *  visible status alone instead of resetting it to "Connecting…".
     *
     *  Needs no synchronisation: both onStartCommand and the event-loop
     *  coroutine run on the main dispatcher (lifecycleScope defaults to Main),
     *  so writes are serialised. A future `launch(Dispatchers.IO)` would break
     *  that invariant and require a thread-safe field. */
    private var serviceStatusText: String? = null

    override fun onCreate() {
        super.onCreate()
        profileStore = ServerProfileStore(this)
        notificationRouter = NotificationRouter(this)
        notificationRegistry = SessionNotificationRegistry(this)
        NotificationHelper.ensureChannels(this)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        val notification = NotificationHelper.buildServiceNotification(
            this,
            serviceStatusText ?: getString(it.ferdiu.opencodewrapper.R.string.service_notif_connecting)
        )
        ServiceCompat.startForeground(
            this,
            NotificationHelper.SERVICE_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )

        if (!running) {
            running = true
            startEventLoop()
        }
        return START_STICKY
    }

    private fun startEventLoop() {
        lifecycleScope.launch {
            while (true) {
                val profile = profileStore.getActive()
                if (profile == null) {
                    updateServiceNotification(getString(it.ferdiu.opencodewrapper.R.string.service_notif_offline))
                    delay(5_000.milliseconds)
                    continue
                }
                val profileId = profile.id
                val config = profile.toServerConfig()

                // Detection is cached per base URL, so reconnects don't re-probe.
                val client: OpenCodeClient = when (val resolution = resolveClientFor(config)) {
                    is ClientForOutcome.Ready -> resolution.client
                    is ClientForOutcome.TerminalRejection -> {
                        // Strict-v2 profile on a non-v2 server, or a probe
                        // configuration error (a 3xx redirect, which API
                        // traffic never follows): surface it and stop the
                        // connection loop for this server instead of
                        // retry-flooding (the loop restarts with the service).
                        Log.w(TAG, "Server probe rejected (${resolution.error.javaClass.simpleName})")
                        updateServiceNotification(getString(terminalRejectionStatusRes(resolution.error)))
                        return@launch
                    }
                    is ClientForOutcome.RetryableFailure -> {
                        // Transport failure (TLS handshake, timeout, reset): the
                        // server may simply be unreachable right now, so retry
                        // with the same backoff as a dropped event stream.
                        val delayMs = reconnectPolicy.nextDelayMs()
                        Log.w(
                            TAG,
                            "API detection failed (${resolution.error.javaClass.simpleName}); " +
                                "reconnecting in ${delayMs}ms (attempt ${reconnectPolicy.currentAttempt})",
                        )
                        updateServiceNotification(getString(it.ferdiu.opencodewrapper.R.string.service_notif_reconnecting))
                        delay(delayMs.milliseconds)
                        continue
                    }
                }

                // Recovery pass: catch up on anything that might have
                // happened while we weren't connected (first loop iteration,
                // or right after a dropped connection).
                runRecoveryPass(client, profileId)

                // The status is not touched here: onStartCommand already posts
                // "Connecting…" for a cold start, and retries are labelled
                // "Reconnecting…" after the stream drops. Only the onConnected
                // callback below upgrades the text, so it can never claim
                // "connected" while the stream is down.
                val outcome = runEventStream(client, config, profileId) {
                    updateServiceNotification(getString(it.ferdiu.opencodewrapper.R.string.service_notif_connected))
                }
                if (!outcome.ended) return@launch // service was stopped

                when {
                    // Long-lived stream: clear the backoff entirely.
                    outcome.durationMs >= HEALTHY_CONNECTION_MS -> reconnectPolicy.reset()
                    // Delivered events but got recycled early (e.g. a proxy
                    // restarting streams every ~20-25 s): ease off, don't grow.
                    outcome.sawEvent && outcome.durationMs >= PARTIAL_HEALTHY_CONNECTION_MS -> reconnectPolicy.decay()
                }

                val delayMs = reconnectPolicy.nextDelayMs()
                updateServiceNotification(getString(it.ferdiu.opencodewrapper.R.string.service_notif_reconnecting))
                Log.i(TAG, "Reconnecting in ${delayMs}ms (attempt ${reconnectPolicy.currentAttempt})")
                delay(delayMs.milliseconds)
            }
        }
    }

    /** Outcome of one stream attempt: [ended] distinguishes a dropped stream
     *  (reconnect) from teardown; [sawEvent] says whether any envelope ever
     *  arrived; [durationMs] is how long the attempt stayed up. */
    private data class StreamOutcome(val ended: Boolean, val sawEvent: Boolean, val durationMs: Long)

    /** Runs one SSE stream attempt. [onConnected] fires exactly once per
     *  attempt, on the first envelope, so callers only announce "connected"
     *  while the stream is actually delivering bytes. */
    private suspend fun runEventStream(
        client: OpenCodeClient,
        config: ServerConfig,
        profileId: String,
        onConnected: () -> Unit,
    ): StreamOutcome {
        val startedAt = SystemClock.elapsedRealtime()
        var sawEvent = false
        var announced = false
        return try {
            client.events() // global stream: all sessions across all projects
                .onEach { envelope ->
                    if (!announced) {
                        announced = true
                        onConnected()
                    }
                    sawEvent = true
                    routeEvent(client, envelope, profileId)
                }
                .catch { e -> Log.w(TAG, "Event stream error", e) }
                .collect()
            // flow completed (server closed the stream) -> reconnect
            StreamOutcome(
                ended = true,
                sawEvent = sawEvent,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
            )
        } catch (e: CancellationException) {
            // service is being torn down, don't reconnect
            StreamOutcome(
                ended = false,
                sawEvent = sawEvent,
                durationMs = SystemClock.elapsedRealtime() - startedAt,
            )
        }
    }

    /** Feeds one stream event to the notification router, fetching the
     *  session title on demand first when a terminal event (idle/error) is
     *  about to surface a notification for a session whose title was never
     *  learned. OpenCode v2 generates titles in a background fiber, so
     *  `session.renamed` can land AFTER `session.execution.succeeded` - and
     *  sessions that existed before we connected never announce a title at
     *  all. One extra REST call only in the unknown-title case. */
    private suspend fun routeEvent(client: OpenCodeClient, envelope: OcEnvelope, profileId: String) {
        val event = envelope.event
        when (event) {
            is OcEvent.SessionUpdated -> event.parentId?.let { notificationRegistry.link(profileId, event.sessionId, it) }
            is OcEvent.SessionDeleted -> notificationRegistry.remove(profileId, event.sessionId)
            else -> Unit
        }
        val sessionId = when (event) {
            is OcEvent.SessionIdle -> event.sessionId
            is OcEvent.SessionError -> event.sessionId
            else -> null
        }
        if (sessionId != null && notificationRouter.needsTitle(sessionId)) {
            val snapshot = runCatching { client.getSessionSnapshot(sessionId) }.getOrNull()
            snapshot?.let { rememberRelationship(it, profileId) }
            val title = snapshot?.title
            if (title != null) {
                notificationRouter.onEvent(OcEvent.SessionUpdated(sessionId, title), envelope.directory)
            }
        }
        notificationRouter.onEvent(event, envelope.directory)
    }

    /** Records the parent/child relationship carried by a session snapshot.
     *  Best effort: snapshots of root sessions simply have no parent. */
    private fun rememberRelationship(snapshot: SessionSnapshot, profileId: String) {
        snapshot.parentId?.let { notificationRegistry.link(profileId, snapshot.id, it) }
    }

    private suspend fun runRecoveryPass(client: OpenCodeClient, profileId: String) {
        withContext(NonCancellable) {
            runCatching {
                val sessions = client.listActiveSessions()
                for (s in sessions) {
                    rememberRelationship(s, profileId)
                    notificationRouter.onRecoveredStatus(s.id, s.statusType)
                    recoverPendingRequests(client, s.id, profileId)
                }
            }.onFailure { e -> Log.w(TAG, "Recovery pass failed: ${e.message}") }
        }
    }

    /** Re-surfaces permission requests and questions/forms that were raised
     *  while the stream was down, so a missed "needs your input" notification
     *  is still posted (and its actions can reply). The listings return empty
     *  on failure, so a broken endpoint never aborts the status replay for
     *  later sessions. */
    private suspend fun recoverPendingRequests(client: OpenCodeClient, sessionId: String, profileId: String) {
        // A SessionSnapshot carries no directory, so the recovery pass cannot
        // scope v1 calls to the session's project instance and passes null
        // (v2's session-scoped endpoints need none). LIMIT: a v1 reply from a
        // recovered notification is only scoped correctly once the directory
        // is learned from a live event - until then the server resolves the
        // default instance and a non-default request may 404.
        if (notificationRouter.needsTitle(sessionId)) {
            val snapshot = runCatching { client.getSessionSnapshot(sessionId) }.getOrNull()
            snapshot?.let { rememberRelationship(it, profileId) }
            val title = snapshot?.title
            if (title != null) {
                notificationRouter.onEvent(OcEvent.SessionUpdated(sessionId, title))
            }
        }
        for (p in client.listPendingPermissions(sessionId, null)) {
            notificationRouter.onEvent(OcEvent.PermissionAsked(p.id, sessionId, p.label))
        }
        for (q in client.listPendingQuestions(sessionId, null)) {
            notificationRouter.onEvent(OcEvent.QuestionAsked(q.id, sessionId, q.prompt))
        }
    }

    private fun updateServiceNotification(text: String) {
        serviceStatusText = text
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        manager.notify(NotificationHelper.SERVICE_NOTIFICATION_ID, NotificationHelper.buildServiceNotification(this, text))
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OpenCodeEventService"

        /** A stream that stayed connected this long is healthy, so clear the
         *  reconnect backoff (covers two 15 s v2 heartbeats); repeated
         *  accept-then-drop cycles keep growing the delay instead. */
        private const val HEALTHY_CONNECTION_MS = 30_000L

        /** A stream that delivered events for at least this long was clearly
         *  working (not an accept-then-drop), so a shorter-than-healthy reuse
         *  counts as progress and steps the backoff back down one notch. */
        private const val PARTIAL_HEALTHY_CONNECTION_MS = 5_000L

        fun start(context: Context) {
            val intent = Intent(context, OpenCodeEventService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OpenCodeEventService::class.java))
        }
    }
}

/** Foreground status text for a terminal probe rejection: a redirecting
 *  server URL is a configuration problem, not evidence of a non-v2 server. */
internal fun terminalRejectionStatusRes(error: ApiVersionException): Int =
    if (error is ApiConfigurationException) {
        it.ferdiu.opencodewrapper.R.string.service_notif_redirect
    } else {
        it.ferdiu.opencodewrapper.R.string.service_notif_not_v2_server
    }
