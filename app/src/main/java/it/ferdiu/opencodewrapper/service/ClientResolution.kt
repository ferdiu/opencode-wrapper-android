package it.ferdiu.opencodewrapper.service

import it.ferdiu.opencodewrapper.api.ApiVersionDetector
import it.ferdiu.opencodewrapper.api.ApiVersionException
import it.ferdiu.opencodewrapper.api.OpenCodeClient
import it.ferdiu.opencodewrapper.data.ServerConfig
import kotlinx.coroutines.CancellationException
import java.io.IOException

/** Classified outcome of resolving the API client for a profile. */
internal sealed interface ClientForOutcome {
    data class Ready(val client: OpenCodeClient) : ClientForOutcome

    /** Strict-v2 profile on a non-v2 server: terminal, do not retry-flood. */
    data class TerminalRejection(val error: ApiVersionException) : ClientForOutcome

    /** Transport failure (TLS, timeout, connection reset): retry with backoff. */
    data class RetryableFailure(val error: IOException) : ClientForOutcome
}

/**
 * Resolves [ApiVersionDetector.clientFor] and classifies failures for the
 * event loop. Cancellation is rethrown so it never looks like a reconnectable
 * transport failure.
 */
internal suspend fun resolveClientFor(
    config: ServerConfig,
    build: suspend (ServerConfig) -> OpenCodeClient = { ApiVersionDetector.clientFor(it) },
): ClientForOutcome =
    try {
        ClientForOutcome.Ready(build(config))
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiVersionException) {
        ClientForOutcome.TerminalRejection(e)
    } catch (e: IOException) {
        ClientForOutcome.RetryableFailure(e)
    }
