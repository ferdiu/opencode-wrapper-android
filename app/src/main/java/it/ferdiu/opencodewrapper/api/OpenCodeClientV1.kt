package it.ferdiu.opencodewrapper.api

import android.util.Log
import it.ferdiu.opencodewrapper.data.ServerConfig
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Implements the OpenCode **1.x** server API (`/global/event`, `/session/…`
 * style endpoints). Verified against upstream anomalyco/opencode (formerly
 * sst/opencode) tags v1.18.18–v1.19.5 (the route handlers the app depends on
 * are byte-identical across those tags). Named V1 after the server major
 * version; the OpenCode 2.x implementation is [OpenCodeClientV2].
 *
 * Endpoints verified against the source:
 *
 *  - `GET  /global/health`            confirmed  - liveness/version check
 *  - `GET  /event`                    confirmed  - instance-scoped SSE stream
 *      (this is the *non*-legacy path: legacy is `GET /global/event`, which
 *      this app deliberately avoids per the design brief). Adding
 *      `?session={id}` filters the stream to that session's events plus
 *      connection-level `server.*` events - this filtering was added
 *      specifically for the V2 SDK (upstream PR #6729,
 *      "@opencode-ai/sdk/v2 - Fully supported") and is the "V2 event API"
 *      referenced in the brief; there is no separate `/v2/event` URL.
 *  - `GET  /session/status`           confirmed  - all session statuses
 *  - `GET  /session/{id}`             confirmed  - single session detail
 *  - `GET  /session`                  confirmed  - list sessions
 *
 * ASSUMPTION CALLED OUT EXPLICITLY: I could not find a documented, stable
 * "durable event log with a replay cursor" endpoint distinct from the
 * session/status/detail endpoints above. What v1.18.18 actually exposes for
 * "catch up after a reconnect" is: (a) session status/detail, which is
 * itself durable server state, and (b) the session-scoped `/event` filter.
 * So the recovery strategy implemented here is: reconnect the SSE stream,
 * and separately re-fetch session status/detail for whatever sessions we
 * care about to detect any idle/error/permission transition that happened
 * while disconnected. If a future OpenCode release adds an explicit
 * cursor/replay endpoint, only [getSessionSnapshot]/[listActiveSessions]
 * and the reconnect flow in OpenCodeEventService should need to change.
 *
 * Auth: OpenCode's own HTTP server does not document a built-in bearer-auth
 * scheme for v1.18.18 (the `/auth/{providerID}` endpoints configure *LLM
 * provider* credentials, not access to the OpenCode server itself). Server
 * access control is typically handled by whatever reverse proxy sits in
 * front of `opencode serve`. So this client just attaches the raw header
 * the user configured, if any, on every request - it works with any
 * bearer/API-key style proxy without hard-coding a specific header name.
 */
class OpenCodeClientV1(
    private val config: ServerConfig,
    private val http: OkHttpClient = defaultHttpClient(),
) : OpenCodeClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Bounded client for one-shot REST calls (replies, snapshots, health).
     *  The generous-read-timeout [http] stays dedicated to the SSE stream
     *  only. */
    private val restHttp = http.newBuilder()
        .callTimeout(REST_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    override fun events(): Flow<OcEnvelope> = callbackFlow {
        // /global/event (root scope) forwards ALL instance events on the
        // GlobalBus, regardless of project directory. The instance-scoped
        // /event endpoint silently filters events to one instance directory
        // (server-side: event.location?.directory === instance.directory),
        // which made every session/permission/question event invisible to us.
        // Global payloads arrive wrapped in an envelope:
        //   { "directory": "...", "payload": { "id", "type", "properties" } }
        // OcEventParser unwraps it.
        val url = buildString {
            append(config.normalizedBaseUrl)
            append("/global/event")
        }

        val request = authedRequest(url).build()

        val listener = object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) {
                Log.i(TAG, "SSE connected: $url (HTTP ${response.code})")
            }

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                if (data.isBlank()) return
                val parsed = runCatching {
                    val element = json.parseToJsonElement(data).jsonObject
                    val directory = (element["directory"] as? kotlinx.serialization.json.JsonPrimitive)
                        ?.let { runCatching { it.content }.getOrNull() }
                    OcEnvelope(directory, OcEventParser.parse(element))
                }.onFailure { e ->
                    Log.w(TAG, "Skipping malformed SSE payload: ${e.message}")
                }.getOrNull() ?: return
                trySend(parsed)
            }

            override fun onClosed(eventSource: EventSource) {
                close()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                close(t ?: IOException("SSE stream failed with response=$response"))
            }
        }

        val source = EventSources.createFactory(http).newEventSource(request, listener)
        awaitClose { source.cancel() }
    }

    override suspend fun healthCheck(): Boolean = runCatching {
        val request = authedRequest("${config.normalizedBaseUrl}/global/health").build()
        executeAsync(request).use { it.isSuccessful }
    }.getOrDefault(false)

    override suspend fun getSessionSnapshot(sessionId: String): SessionSnapshot? = runCatching {
        val request = authedRequest("${config.normalizedBaseUrl}/session/$sessionId").build()
        val body = executeAsync(request).use { resp ->
            if (!resp.isSuccessful) return null
            resp.body.string()
        }
        if (body.isEmpty()) return null
        val obj = json.parseToJsonElement(body).jsonObject
        sessionSnapshotFromInfo(obj)
    }.getOrNull()

    override suspend fun listActiveSessions(): List<SessionSnapshot> = runCatching {
        val statusRequest = authedRequest("${config.normalizedBaseUrl}/session/status").build()
        val body = executeAsync(statusRequest).use { resp ->
            if (!resp.isSuccessful) return@runCatching emptyList()
            resp.body.string()
        }
        if (body.isEmpty()) return@runCatching emptyList()

        val root = json.parseToJsonElement(body)
        val entries = when {
            root is kotlinx.serialization.json.JsonArray -> root
            else -> root.jsonObject["sessions"]?.jsonArray ?: return@runCatching emptyList()
        }
        entries.mapNotNull { runCatching { sessionSnapshotFromInfo(it.jsonObject) }.getOrNull() }
    }.getOrDefault(emptyList())

    override suspend fun replyPermission(
        sessionId: String,
        requestId: String,
        decision: PermissionDecision,
        directory: String?,
    ): Boolean = runCatching {
        // Verified against live server v1.18.31: legacy global endpoint,
        // field "reply". The directory query parameter is REQUIRED on
        // multi-project servers - without it the server resolves against
        // the default instance and 404s with PermissionNotFoundError.
        // sessionId is part of the interface for future v2-scoped endpoints.
        val url = scopedReplyUrl("permission", requestId, directory)
        val payload = buildJsonObject {
            put("reply", decision.apiValue)
        }.toString()
        val request = authedRequest(url)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        executeAsync(request).use { it.isSuccessful }
    }.getOrDefault(false)

    override suspend fun replyQuestion(
        sessionId: String,
        requestId: String,
        answer: String,
        directory: String?,
    ): Boolean = runCatching {
        // Verified against live server v1.18.31: legacy global endpoint,
        // body {"answers": [[answer]]} (answers is an array of string-arrays).
        // The directory query parameter scopes the call to the project
        // instance that raised the request (see replyPermission).
        // sessionId is part of the interface for future v2-scoped endpoints.
        val url = scopedReplyUrl("question", requestId, directory)
        val payload = buildJsonObject {
            putJsonArray("answers") {
                addJsonArray {
                    add(answer)
                }
            }
        }.toString()
        val request = authedRequest(url)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        executeAsync(request).use { it.isSuccessful }
    }.getOrDefault(false)

    override suspend fun listProjects(): List<OcProject> {
        val request = authedRequest("${config.normalizedBaseUrl}/project").build()
        val body = executeAsync(request).use { resp ->
            if (!resp.isSuccessful) throw IOException("listProjects: HTTP ${resp.code}")
            resp.body.string()
        }
        if (body.isEmpty()) return emptyList()
        val root = json.parseToJsonElement(body)
        if (root !is kotlinx.serialization.json.JsonArray) return emptyList()
        return root.mapNotNull { runCatching {
            val obj = it.jsonObject
            val worktree = obj["worktree"]?.jsonPrimitive?.content ?: error("missing worktree")
            val iconColor = runCatching {
                (obj["icon"] as? JsonObject)?.get("color")
                    ?.takeIf { color -> color !is JsonNull }?.jsonPrimitive?.content
            }.getOrNull()
            OcProject(
                id = obj["id"]?.jsonPrimitive?.content ?: worktree,
                worktree = worktree,
                label = worktree.substringAfterLast('/').ifEmpty { "Global" },
                iconColor = iconColor,
            )
        }.getOrNull() }
    }

    override suspend fun listSessions(limit: Int, directory: String?): List<OcSession> {
        val httpUrl = "${config.normalizedBaseUrl}/session".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.toString())
            .apply { if (directory != null) addQueryParameter("directory", directory) }
            .build()
        val request = authedRequest(httpUrl.toString()).build()
        val body = executeAsync(request).use { resp ->
            if (!resp.isSuccessful) throw IOException("listSessions: HTTP ${resp.code}")
            resp.body.string()
        }
        if (body.isEmpty()) return emptyList()
        val root = json.parseToJsonElement(body)
        val entries = when {
            root is kotlinx.serialization.json.JsonArray -> root
            else -> root.jsonObject["sessions"]?.jsonArray
                ?: root.jsonObject["data"]?.jsonArray
                ?: return emptyList()
        }
        return entries.mapNotNull { entry ->
            runCatching {
                val obj = entry.jsonObject
                // Car lists must not show sub-agent sessions (parentID) or
                // archived ones (time.archived); both are pure noise there.
                if (obj["parentID"]?.takeIf { it !is JsonNull } != null) return@runCatching null
                val time = obj["time"] as? JsonObject
                if (time?.get("archived")?.takeIf { it !is JsonNull } != null) return@runCatching null
                ocSessionFromInfo(obj)
            }.getOrNull()
        }
    }

    override suspend fun listSessionStatuses(directory: String?): Map<String, String> = runCatching {
        val httpUrl = "${config.normalizedBaseUrl}/session/status".toHttpUrl().newBuilder()
            .apply { if (directory != null) addQueryParameter("directory", directory) }
            .build()
        val request = authedRequest(httpUrl.toString()).build()
        val body = executeAsync(request).use { resp ->
            if (!resp.isSuccessful) return@runCatching emptyMap()
            resp.body.string()
        }
        if (body.isEmpty()) return@runCatching emptyMap()
        val root = json.parseToJsonElement(body)
        if (root !is JsonObject) return@runCatching emptyMap()
        root.entries.mapNotNull { (id, value) ->
            val type = runCatching {
                (value as? JsonObject)?.get("type")?.jsonPrimitive?.content
            }.getOrNull()
            type?.let { id to it }
        }.toMap()
    }.getOrDefault(emptyMap())

    override suspend fun getLastMessage(sessionId: String, directory: String?): SessionMessage? {
        val httpUrl = "${config.normalizedBaseUrl}/session/$sessionId/message".toHttpUrl().newBuilder()
            .apply { if (directory != null) addQueryParameter("directory", directory) }
            .build()
        val request = authedRequest(httpUrl.toString()).build()
        val body = executeAsync(request).use { resp ->
            if (!resp.isSuccessful) throw IOException("getLastMessage: HTTP ${resp.code}")
            resp.body.string()
        }
        if (body.isEmpty()) return null
        val root = json.parseToJsonElement(body)
        val messages = when {
            root is kotlinx.serialization.json.JsonArray -> root
            else -> root.jsonObject["messages"]?.jsonArray
                ?: root.jsonObject["data"]?.jsonArray
                ?: root.jsonObject["items"]?.jsonArray
                ?: return null
        }
        return MessageTextExtractor.lastReadableMessage(messages)
    }

    override suspend fun sendPrompt(sessionId: String, text: String, directory: String?): Boolean = runCatching {
        // Verified live (Variant A): POST /session/{id}/message {parts}.
        val httpUrl = "${config.normalizedBaseUrl}/session/$sessionId/message".toHttpUrl().newBuilder()
            .apply { if (directory != null) addQueryParameter("directory", directory) }
            .build()
        val payload = buildJsonObject {
            putJsonArray("parts") {
                addJsonObject {
                    put("type", "text")
                    put("text", text)
                }
            }
        }.toString()
        val request = authedRequest(httpUrl.toString())
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        executeAsync(request).use { it.isSuccessful }
    }.getOrDefault(false)

    override suspend fun listPendingPermissions(sessionId: String, directory: String?): List<PendingPermission> = runCatching {
        // Verified live: GET /permission?directory=<worktree> returns a bare
        // array of pending requests; the directory parameter is what makes
        // non-default project instances visible (same scoping as replies).
        val httpUrl = "${config.normalizedBaseUrl}/permission".toHttpUrl().newBuilder()
            .apply { if (directory != null) addQueryParameter("directory", directory) }
            .build()
        val request = authedRequest(httpUrl.toString()).build()
        val body = executeAsync(request).use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.string()
        }
        if (body.isEmpty()) return emptyList()
        val root = json.parseToJsonElement(body)
        if (root !is kotlinx.serialization.json.JsonArray) return emptyList()
        root.filter { entry ->
            // JsonNull.content returns the literal "null" (see ocSessionFromInfo),
            // so nulls are filtered out before reading the primitive.
            (entry as? JsonObject)?.get("sessionID")
                ?.takeIf { it !is JsonNull }
                ?.jsonPrimitive?.contentOrNull() == sessionId
        }
            .mapNotNull { runCatching { pendingPermissionFromInfo(it.jsonObject) }.getOrNull() }
    }.getOrDefault(emptyList())

    override suspend fun listPendingQuestions(sessionId: String, directory: String?): List<PendingQuestion> = runCatching {
        // Verified live: GET /question?directory=<worktree> returns a bare
        // array of pending questions across all sessions; the directory
        // parameter is what makes non-default project instances visible
        // (same scoping as replies).
        val httpUrl = "${config.normalizedBaseUrl}/question".toHttpUrl().newBuilder()
            .apply { if (directory != null) addQueryParameter("directory", directory) }
            .build()
        val request = authedRequest(httpUrl.toString()).build()
        val body = executeAsync(request).use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.string()
        }
        if (body.isEmpty()) return emptyList()
        val root = json.parseToJsonElement(body)
        if (root !is kotlinx.serialization.json.JsonArray) return emptyList()
        root.filter { entry ->
            // JsonNull.content returns the literal "null" (see ocSessionFromInfo),
            // so nulls are filtered out before reading the primitive.
            (entry as? JsonObject)?.get("sessionID")
                ?.takeIf { it !is JsonNull }
                ?.jsonPrimitive?.contentOrNull() == sessionId
        }
            .mapNotNull { runCatching { pendingQuestionFromInfo(it.jsonObject) }.getOrNull() }
    }.getOrDefault(emptyList())

    private fun pendingPermissionFromInfo(obj: JsonObject): PendingPermission {
        val id = obj["id"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
            ?: error("missing permission id")
        val permission = runCatching {
            obj["permission"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
        }.getOrNull() ?: "permission"
        val patterns = (obj["patterns"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { pattern ->
                pattern.takeIf { it !is JsonNull }?.let { (it as? JsonPrimitive)?.contentOrNull() }
            }
            .orEmpty()
        // Multi-pattern requests (e.g. "allow always") hide context behind the
        // patterns list - show all of them, not just the first.
        val label = if (patterns.isEmpty()) permission else "$permission: " + patterns.joinToString(", ")
        return PendingPermission(id, label)
    }

    private fun pendingQuestionFromInfo(obj: JsonObject): PendingQuestion {
        // Same id/labelling as OcEventParser's v1 "question.asked": older
        // payloads use "requestID", newer ones "id"; the prompt is an explicit
        // prompt/message, else the first question's text or header.
        val id = obj["requestID"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull()
            ?: obj["id"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull()
            ?: error("missing question id")
        val firstQuestion = (obj["questions"] as? kotlinx.serialization.json.JsonArray)
            ?.firstOrNull() as? JsonObject
        val prompt = obj["prompt"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull()
            ?: obj["message"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull()
            ?: firstQuestion?.get("question")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull()
            ?: firstQuestion?.get("header")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull()
        return PendingQuestion(id, prompt)
    }

    private fun JsonPrimitive.contentOrNull(): String? = runCatching { content }.getOrNull()

    private fun ocSessionFromInfo(obj: JsonObject): OcSession {
        val id = obj["id"]?.jsonPrimitive?.content ?: error("missing session id")
        // JsonNull.content returns the literal "null" (it does not throw), so
        // JSON nulls must be filtered out before reading the primitive.
        val title = runCatching {
            obj["title"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
        }.getOrNull()
        val directory = runCatching {
            obj["directory"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
        }.getOrNull()
        val updatedAt = runCatching {
            (obj["time"] as? JsonObject)?.get("updated")?.jsonPrimitive?.long ?: 0L
        }.getOrDefault(0L)
        return OcSession(id, title, directory?.substringAfterLast('/'), directory, updatedAt)
    }

    private fun scopedReplyUrl(kind: String, requestId: String, directory: String?): String =
        "${config.normalizedBaseUrl}/$kind/$requestId/reply"
            .toHttpUrl()
            .newBuilder()
            .apply { if (directory != null) addQueryParameter("directory", directory) }
            .build()
            .toString()

    private fun sessionSnapshotFromInfo(obj: JsonObject): SessionSnapshot {
        val id = obj["id"]?.jsonPrimitive?.content
            ?: obj["sessionID"]?.jsonPrimitive?.content
            ?: error("missing session id")
        val title = runCatching {
            obj["title"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
        }.getOrNull()
        val parentId = runCatching {
            obj["parentID"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
        }.getOrNull()
        val statusType = runCatching {
            (obj["status"]?.jsonObject?.get("type") as? kotlinx.serialization.json.JsonPrimitive)?.content
        }.getOrNull() ?: "unknown"
        return SessionSnapshot(id, title, statusType, parentId)
    }

    private fun authedRequest(url: String): Request.Builder {
        val builder = Request.Builder().url(url)
        config.authHeaderValue?.takeIf { it.isNotBlank() }?.let { raw ->
            // Accept either "HeaderName: value" or a bare value, in which
            // case we default to a standard Authorization bearer header.
            val colonIndex = raw.indexOf(':')
            if (colonIndex > 0) {
                builder.header(raw.substring(0, colonIndex).trim(), raw.substring(colonIndex + 1).trim())
            } else {
                builder.header("Authorization", raw.trim())
            }
        }
        return builder
    }

    private suspend fun executeAsync(request: Request): Response = suspendCancellableCoroutine { cont ->
        val call = restHttp.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response)
            }
        })
    }

    companion object {
        private const val TAG = "OpenCodeClientV1"
        private const val REST_CALL_TIMEOUT_SECONDS = 30L

        /** SSE read timeout. The stream is long-lived but never silent: the
         *  server sends a `server.heartbeat` data event every 10 s, and
         *  OkHttp restarts the read timeout on every byte received. Missing
         *  roughly four in a row therefore means the connection is
         *  dead/half-open (server restart, reverse-proxy or Tailscale flap):
         *  the read timeout fires, the EventSource fails, [events] closes
         *  with that IOException and OpenCodeEventService reconnects. A `0`
         *  (infinite) timeout would hang instead, silently dropping
         *  notifications until the app restarts. */
        internal const val SSE_READ_TIMEOUT_MS = 45_000L

        fun defaultHttpClient(readTimeoutMs: Long = SSE_READ_TIMEOUT_MS): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
