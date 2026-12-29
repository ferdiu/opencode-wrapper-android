package it.ferdiu.opencodewrapper.api

import it.ferdiu.opencodewrapper.OpenCodeApp
import it.ferdiu.opencodewrapper.data.ServerConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The server rejected the 2.x probe while the profile forbids v1 fallback. */
open class ApiVersionException(message: String) : IOException(message)

/**
 * The server configuration cannot be probed safely (for example a 3xx
 * redirect, which API traffic never follows). Not evidence of a V1 server.
 */
class ApiConfigurationException(message: String) : ApiVersionException(message)

/**
 * Picks the right [OpenCodeClient] implementation per server profile.
 *
 * Detection probes `GET {baseUrl}/api/info`: OpenCode 2.x answers 200 with a
 * JSON body containing a `version` field; OpenCode 1.x has no `/api/…` routes
 * at all (verified: no such routes in the v1.19.5 source), so any other HTTP
 * answer (404, SPA catch-all HTML, malformed body) means "not v2".
 *
 * Honours ServerProfile.v1CompatMode ([ServerConfig.v1CompatMode]):
 *  - true  → probe; fall back to [OpenCodeClientV1] on a non-v2 HTTP answer.
 *  - false → probe; if the server doesn't answer as v2, throw
 *    [ApiVersionException] so the caller can surface "not an OpenCode 2.x
 *    server" instead of silently downgrading.
 *
 * API traffic never follows redirects: a 3xx probe answer is
 * [ApiConfigurationException], neither cached nor treated as V1.
 * Only definitive HTTP answers are cached (2xx → V2, other non-3xx HTTP
 * response → V1), with a TTL of 10 minutes: transport failures
 * (IOException/timeout) propagate to the caller so the service's
 * reconnect/backoff can retry the probe later instead of serving a
 * poisoned "V1" result for a merely unreachable server. [invalidate] is
 * called from the profile store on any add/update/delete (editing a server
 * clears the cache, so a changed URL or toggle is picked up immediately).
 */
object ApiVersionDetector {

    enum class ServerApi { V1, V2 }

    private data class CachedResult(val api: ServerApi, val timestampMillis: Long)

    private val cache = ConcurrentHashMap<String, CachedResult>()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Last detection result for [baseUrl], or null when not probed yet or
     *  the cached result has expired ([cacheTtlMillis]). */
    fun cached(baseUrl: String): ServerApi? = cache[baseUrl.trimEnd('/')].let { entry ->
        when {
            entry == null -> null
            isFresh(entry) -> entry.api
            else -> {
                cache.remove(baseUrl.trimEnd('/'), entry)
                null
            }
        }
    }

    /** Clears every cached detection result (profile add/update/delete). */
    fun invalidate() = cache.clear()

    /**
     * Probes the server (unless cached within the TTL) and returns the
     * detected generation. Never throws for "server is not v2" - that
     * outcome is [ServerApi.V1]; transport failures (IOException/timeout)
     * propagate so the caller's reconnect/backoff retries the probe later.
     */
    suspend fun detect(config: ServerConfig): ServerApi =
        detect(config) { OpenCodeApp.factories.probe }

    /**
     * Builds the client for [config] honouring v1CompatMode. Throws
     * [ApiVersionException] when the profile requires v2 and the server
     * doesn't speak it.
     */
    suspend fun clientFor(config: ServerConfig): OpenCodeClient {
        val factories = OpenCodeApp.factories
        return when (detect(config) { factories.probe }) {
            ServerApi.V2 -> OpenCodeClientV2(config, factories.rest, factories.sse)
            ServerApi.V1 ->
                if (config.v1CompatMode) {
                    OpenCodeClientV1(config, factories.rest, factories.sse)
                } else {
                    throw ApiVersionException(
                        "${config.normalizedBaseUrl} does not answer the OpenCode 2.x API " +
                            "(GET /api/info) and this server is configured to require v2",
                    )
                }
        }
    }

    private suspend fun detect(config: ServerConfig, probeFactory: () -> Call.Factory): ServerApi {
        val key = config.normalizedBaseUrl
        cached(key)?.let { return it }
        val detected = probe(config, probeFactory())
        cache[key] = CachedResult(detected, System.currentTimeMillis())
        return detected
    }

    /**
     * Builds the web-UI deep link for a session, generation-aware:
     *  - v1 web app: `/{base64url(directory)}/session/{id}` (verified against
     *    the v1.18.18–v1.19.5 web app router).
     *  - v2 web app: `/server/{base64url(baseUrl)}/session/{id}` (verified
     *    against the v2.2.5 web app: the serverKey segment is the URL-safe,
     *  unpadded base64 of the server's own base URL; the project directory
     *    is not part of the route).
     *
     * When no detection result is cached yet, defaults to the v1 format only
     * for v1-compat profiles; strict-v2 profiles get the v2 format.
     */
    fun webUiSessionUrl(config: ServerConfig, sessionId: String, directory: String?): String {
        val base = config.normalizedBaseUrl
        val api = cached(base) ?: if (config.v1CompatMode) ServerApi.V1 else ServerApi.V2
        return when (api) {
            ServerApi.V1 -> {
                val dir = directory ?: return "$base/session/$sessionId"
                "$base/${base64UrlEncode(dir)}/session/$sessionId"
            }
            ServerApi.V2 -> "$base/server/${base64UrlEncode(base)}/session/$sessionId"
        }
    }

    /** URL-safe base64 without padding, matching both web apps' encoding. */
    private fun base64UrlEncode(value: String): String =
        java.util.Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))

    /** 200 + parseable JSON `version` field → V2; 3xx → configuration error;
     *  any other HTTP response → V1. Transport failures propagate uncached. */
    private suspend fun probe(config: ServerConfig, probeFactory: Call.Factory): ServerApi {
        val builder = Request.Builder().url("${config.normalizedBaseUrl}/api/info")
        config.authHeaderValue?.takeIf { it.isNotBlank() }?.let { raw ->
            // Same raw-header logic as the clients: "HeaderName: value" or a
            // bare value sent as Authorization.
            val colonIndex = raw.indexOf(':')
            if (colonIndex > 0) {
                builder.header(raw.substring(0, colonIndex).trim(), raw.substring(colonIndex + 1).trim())
            } else {
                builder.header("Authorization", raw.trim())
            }
        }
        val body = executeAsync(probeFactory, builder.build()).use { resp ->
            if (resp.code in 300..399) {
                throw ApiConfigurationException(
                    "Server answered the OpenCode API probe with HTTP ${resp.code}; " +
                        "redirects are not followed - check the configured server URL",
                )
            }
            if (!resp.isSuccessful) return ServerApi.V1
            resp.body.string()
        }
        val version = runCatching {
            json.parseToJsonElement(body).jsonObject["version"]?.jsonPrimitive?.content
        }.getOrNull()
        return if (version != null) ServerApi.V2 else ServerApi.V1
    }

    private suspend fun executeAsync(factory: Call.Factory, request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = factory.newCall(request)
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

    private fun isFresh(entry: CachedResult): Boolean =
        System.currentTimeMillis() - entry.timestampMillis < cacheTtlMillis

    /** Cache TTL for detection results. Internal so unit tests can
     *  exercise expiry. */
    internal var cacheTtlMillis = 10L * 60_000L
}
