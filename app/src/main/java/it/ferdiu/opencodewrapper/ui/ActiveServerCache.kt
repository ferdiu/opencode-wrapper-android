package it.ferdiu.opencodewrapper.ui

import it.ferdiu.opencodewrapper.data.ServerConfig

/**
 * In-memory snapshot of the active server used by the WebView's hot-path
 * callbacks. Avoids re-reading EncryptedSharedPreferences on every page or
 * history event; [MainActivity] refreshes it whenever the active config or
 * profile may have changed.
 */
internal class ActiveServerCache {

    data class DismissalTarget(val profileId: String, val sessionId: String)

    var normalizedBaseUrl: String? = null
        private set

    var profileId: String? = null
        private set

    fun update(config: ServerConfig?, profileId: String?) {
        normalizedBaseUrl = config?.normalizedBaseUrl
        this.profileId = if (config == null) null else profileId?.takeIf { it.isNotBlank() }
    }

    fun dismissalTarget(visitedUrl: String?): DismissalTarget? {
        val baseUrl = normalizedBaseUrl ?: return null
        val profileId = profileId ?: return null
        val sessionId = SessionUrlParser.sessionId(visitedUrl, baseUrl) ?: return null
        return DismissalTarget(profileId, sessionId)
    }
}
