package it.ferdiu.opencodewrapper.ui

import it.ferdiu.opencodewrapper.data.ServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActiveServerCacheTest {

    private val base = "https://opencode.example:4096"

    @Test
    fun `uses normalized base url and active profile id for session urls`() {
        val cache = ActiveServerCache()
        cache.update(ServerConfig(baseUrl = "$base/", authHeaderValue = null), "profile-a")

        assertEquals(
            ActiveServerCache.DismissalTarget("profile-a", "ses_1"),
            cache.dismissalTarget("$base/session/ses_1"),
        )
    }

    @Test
    fun `refresh replaces the cached server and profile`() {
        val cache = ActiveServerCache()
        cache.update(ServerConfig(baseUrl = "https://old.example:4096", authHeaderValue = null), "profile-a")
        cache.update(ServerConfig(baseUrl = "$base/", authHeaderValue = null), "profile-b")

        assertNull(cache.dismissalTarget("https://old.example:4096/session/ses_1"))
        assertEquals(
            ActiveServerCache.DismissalTarget("profile-b", "ses_2"),
            cache.dismissalTarget("$base/session/ses_2"),
        )
    }

    @Test
    fun `clearing the active config clears cached base url and profile`() {
        val cache = ActiveServerCache()
        cache.update(ServerConfig(baseUrl = base, authHeaderValue = null), "profile-a")
        cache.update(null, null)

        assertNull(cache.dismissalTarget("$base/session/ses_1"))
    }

    @Test
    fun `missing profile id disables dismissal`() {
        val cache = ActiveServerCache()
        cache.update(ServerConfig(baseUrl = base, authHeaderValue = null), null)
        assertNull(cache.dismissalTarget("$base/session/ses_1"))

        cache.update(ServerConfig(baseUrl = base, authHeaderValue = null), "  ")
        assertNull(cache.dismissalTarget("$base/session/ses_1"))
    }

    @Test
    fun `non-session urls do not produce dismissal targets`() {
        val cache = ActiveServerCache()
        cache.update(ServerConfig(baseUrl = base, authHeaderValue = null), "profile-a")

        assertNull(cache.dismissalTarget(null))
        assertNull(cache.dismissalTarget("$base/settings"))
        assertNull(cache.dismissalTarget("https://other.example:4096/session/ses_1"))
    }
}
