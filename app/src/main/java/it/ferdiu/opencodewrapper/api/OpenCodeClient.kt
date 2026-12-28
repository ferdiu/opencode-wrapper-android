package it.ferdiu.opencodewrapper.api

import kotlinx.coroutines.flow.Flow

/**
 * Everything the rest of the app needs from an OpenCode server, kept behind
 * this interface on purpose: two implementations exist - [OpenCodeClientV1]
 * (OpenCode 1.x servers, `/global/event` + `/session/…` style endpoints,
 * verified against upstream tags v1.18.18–v1.19.5) and [OpenCodeClientV2]
 * (OpenCode 2.x servers, `/api/…` endpoints) - and [ApiVersionDetector]
 * picks the right one per server profile. The server-side surface is
 * expected to keep shifting release to release; if it changes again, only
 * the implementations below should need to change - nothing in
 * `service/` or `ui/` should know or care about raw endpoint paths.
 */
interface OpenCodeClient {

    /**
     * Opens the live event stream. Emits [OcEnvelope]s (event + originating
     * project directory) until cancelled or the connection drops (in which
     * case the flow completes/throws and the caller -
     * [it.ferdiu.opencodewrapper.service.OpenCodeEventService] - is
     * responsible for reconnect/backoff).
     */
    fun events(): Flow<OcEnvelope>

    /** Simple reachability/auth check, used before starting the foreground service. */
    suspend fun healthCheck(): Boolean

    /**
     * Best-effort reconnect recovery: fetches the current status of a
     * session so the service can tell whether it's idle/busy/errored even
     * if it missed the event that would normally have announced that.
     *
     * This is intentionally *not* a full conversation replay - the app does
     * not keep a local copy of session content, per the design brief. It is
     * only enough state to decide whether a "session finished" or "session
     * errored" notification was missed while disconnected.
     */
    suspend fun getSessionSnapshot(sessionId: String): SessionSnapshot?

    /** All sessions currently known to the server, for the "which sessions
     *  are active" picture used on reconnect when no specific session is
     *  being tracked yet. */
    suspend fun listActiveSessions(): List<SessionSnapshot>

    /**
     * Replies to a pending permission request. Returns true when the server
     * accepted the reply (2xx). Used by the notification action receiver so
     * the user can answer permission prompts without opening the app.
     *
     * [directory] scopes the call to the project instance that raised the
     * request - required on multi-project servers (verified against live
     * v1.18.31: without it the reply 404s with PermissionNotFoundError when
     * the request belongs to a non-default instance).
     */
    suspend fun replyPermission(
        sessionId: String,
        requestId: String,
        decision: PermissionDecision,
        directory: String?,
    ): Boolean

    /**
     * Submits a free-form answer to a pending question. Returns true on 2xx.
     * The answer is the user's whole reply text (typed inline or dictated on
     * Android Auto) - no parsing involved.
     *
     * [directory] scopes the call to the project instance that raised the
     * request (same multi-project reason as [replyPermission]).
     */
    suspend fun replyQuestion(
        sessionId: String,
        requestId: String,
        answer: String,
        directory: String?,
    ): Boolean

    /** All projects known to the server (bare-array shape, field "worktree").
     *  Throws [java.io.IOException] on transport failure. */
    suspend fun listProjects(): List<OcProject>

    /** Newest sessions of ONE project instance ([directory] = project worktree,
     *  required - unscoped calls only see the server's default instance).
     *  Sub-agent sessions (`parentID`) and archived sessions (`time.archived`)
     *  are filtered out. Throws [java.io.IOException] on transport failure so
     *  car screens can distinguish "server down" from "no sessions". */
    suspend fun listSessions(limit: Int = 50, directory: String? = null): List<OcSession>

    /** Per-session status types of ONE project instance, keyed by session id
     *  (values like "busy"/"idle"/"retry"). `GET /session/status?directory=…`.
     *  Empty map on any failure - the car UI simply shows no busy indicators. */
    suspend fun listSessionStatuses(directory: String?): Map<String, String>

    /** The session's last readable message (see [MessageTextExtractor]), or
     *  null if none exists. [directory] scopes to the right instance.
     *  Throws [java.io.IOException] on transport failure. */
    suspend fun getLastMessage(sessionId: String, directory: String?): SessionMessage?

    /** Admits a user text message to the session. True on 2xx.
     *  Verified live: POST /session/{id}/message {parts:[...]}.
     *  [directory] scopes to the right instance. */
    suspend fun sendPrompt(sessionId: String, text: String, directory: String?): Boolean

    /** Currently pending permission requests for a session, oldest first.
     *  [directory] scopes to the session's project instance (verified live:
     *  unscoped calls only see the default instance). Empty on any failure -
     *  the readout screen simply shows the message variant. */
    suspend fun listPendingPermissions(sessionId: String, directory: String?): List<PendingPermission>

    /** Pending questions/forms for one session - i.e. the agent is waiting on
     *  the user. v2 calls them "forms"; both map to [OcEvent.QuestionAsked].
     *  Empty on any failure. On v1, [directory] scopes the listing to that
     *  project instance (unscoped calls only see the server's default
     *  instance); v2's session-scoped endpoint needs none. */
    suspend fun listPendingQuestions(sessionId: String, directory: String?): List<PendingQuestion>
}

data class SessionSnapshot(
    val id: String,
    val title: String?,
    val statusType: String, // "idle" | "busy" | "retry" | "unknown"
    /** Parent session id when this is a subagent session, else null. */
    val parentId: String? = null,
)

data class OcProject(
    val id: String,
    /** Project worktree path; instance-scoping key for every session call. */
    val worktree: String,
    /** Display label: worktree basename ("Global" for the "/" worktree). */
    val label: String,
    /** OpenCode web UI project color key ("pink"/"mint"/…), null when unset. */
    val iconColor: String? = null,
)

data class OcSession(
    val id: String,
    val title: String?,
    val projectLabel: String?,
    /** Full project directory; grouping key for the Projects view and the
     *  instance-scoping key for message/prompt/permission calls. */
    val directory: String?,
    /** time.updated epoch millis; 0 when absent. Used for newest-first sort. */
    val updatedAt: Long = 0,
    /** Project color key copied from the owning [OcProject] by the car layer
     *  (the session JSON itself carries no icon color). */
    val iconColor: String? = null,
    /** True while the session status is "busy"/"retry"; filled by the car
     *  layer from [listSessionStatuses] for the blinking running indicator. */
    val busy: Boolean = false,
)

data class PendingPermission(
    val id: String,
    /** Human-readable label: "permission: firstPattern", or just the permission name. */
    val label: String,
)

data class PendingQuestion(
    val id: String,
    /** First question text (or its description/header) when present. */
    val prompt: String?,
)
