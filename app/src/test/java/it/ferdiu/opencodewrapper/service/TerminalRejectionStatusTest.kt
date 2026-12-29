package it.ferdiu.opencodewrapper.service

import it.ferdiu.opencodewrapper.R
import it.ferdiu.opencodewrapper.api.ApiConfigurationException
import it.ferdiu.opencodewrapper.api.ApiVersionException
import org.junit.Assert.assertEquals
import org.junit.Test

/** The service status for a terminal probe rejection distinguishes a
 *  redirecting server URL from a genuine non-v2 server. */
class TerminalRejectionStatusTest {

    @Test
    fun `redirect configuration error maps to redirect status`() {
        assertEquals(
            R.string.service_notif_redirect,
            terminalRejectionStatusRes(ApiConfigurationException("HTTP 302")),
        )
    }

    @Test
    fun `strict v2 non-v2 rejection keeps not v2 status`() {
        assertEquals(
            R.string.service_notif_not_v2_server,
            terminalRejectionStatusRes(ApiVersionException("not v2")),
        )
    }
}
