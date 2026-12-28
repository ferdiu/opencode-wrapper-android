package it.ferdiu.opencodewrapper.ui

import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Extracts the visited session ID from an OpenCode WebView URL, accepting
 * both web-UI generations:
 *  - v1: `/session/{id}` or `/{base64url(directory)}/session/{id}`
 *  - v2: `/server/{base64url(serverBaseUrl)}/session/{id}`
 *
 * Returns null for anything that is not a session route on the configured
 * server (scheme, host, and effective port must match [expectedBaseUrl]).
 */
object SessionUrlParser {

    fun sessionId(url: String?, expectedBaseUrl: String): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val base = runCatching { URI(expectedBaseUrl.trimEnd('/')) }.getOrNull() ?: return null

        if (!matchesServer(uri, base)) return null

        val baseSegments = decodeSegments(base.rawPath) ?: return null
        val urlSegments = decodeSegments(uri.rawPath) ?: return null
        if (urlSegments.size < baseSegments.size) return null
        if (urlSegments.take(baseSegments.size) != baseSegments) return null

        val route = urlSegments.drop(baseSegments.size)
        return when {
            route.size == 2 && route[0] == "session" ->
                route[1].takeIf { it.isNotBlank() }

            route.size == 3 && route[1] == "session" -> {
                decodeBase64UrlText(route[0]) ?: return null
                route[2].takeIf { it.isNotBlank() }
            }

            route.size == 4 && route[0] == "server" && route[2] == "session" -> {
                decodeBase64UrlText(route[1]) ?: return null
                route[3].takeIf { it.isNotBlank() }
            }

            else -> null
        }
    }

    private fun matchesServer(uri: URI, base: URI): Boolean {
        val baseScheme = base.scheme?.lowercase() ?: return false
        if (baseScheme != "http" && baseScheme != "https") return false
        val urlScheme = uri.scheme?.lowercase() ?: return false
        if (urlScheme != baseScheme) return false
        val baseHost = base.host?.lowercase() ?: return false
        val urlHost = uri.host?.lowercase() ?: return false
        if (urlHost != baseHost) return false
        return effectivePort(uri) == effectivePort(base)
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }

    private fun decodeSegments(rawPath: String?): List<String>? {
        if (rawPath.isNullOrEmpty()) return emptyList()
        val trimmed = rawPath.trim('/')
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.split('/').map { segment ->
            runCatching {
                URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            }.getOrNull() ?: return null
        }
    }

    private fun decodeBase64UrlText(segment: String): String? = runCatching {
        val bytes = Base64.getUrlDecoder().decode(segment)
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()?.takeIf { it.isNotEmpty() }
}
