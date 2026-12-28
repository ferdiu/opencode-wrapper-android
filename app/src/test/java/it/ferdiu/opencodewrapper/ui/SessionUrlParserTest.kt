package it.ferdiu.opencodewrapper.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class SessionUrlParserTest {

    private val base = "https://opencode.example:4096"

    private fun base64Url(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())

    private fun base64UrlWithPaddingEncoded(value: String): String =
        Base64.getUrlEncoder().encodeToString(value.toByteArray()).replace("=", "%3D")

    @Test
    fun `parses plain v1 session urls`() {
        assertEquals("ses_1", SessionUrlParser.sessionId("$base/session/ses_1", base))
        assertEquals("ses_1", SessionUrlParser.sessionId("$base/session/ses_1", "$base/"))
    }

    @Test
    fun `parses v1 base64 directory session urls`() {
        val encodedDirectory = base64Url("/home/dev/shop-api")
        assertEquals(
            "ses_2",
            SessionUrlParser.sessionId("$base/$encodedDirectory/session/ses_2", base),
        )
    }

    @Test
    fun `parses v2 server session urls`() {
        val encodedServer = base64Url(base)
        assertEquals(
            "ses_3",
            SessionUrlParser.sessionId("$base/server/$encodedServer/session/ses_3", base),
        )
    }

    @Test
    fun `handles encoded components query and fragment`() {
        val encodedDirectory = base64UrlWithPaddingEncoded("/home/dev/shop api")
        val encodedServer = base64UrlWithPaddingEncoded(base)
        val queryAndFragment = "?tab=chat#latest"

        assertEquals(
            "ses_4",
            SessionUrlParser.sessionId(
                "$base/$encodedDirectory/session/ses%5F4$queryAndFragment",
                base,
            ),
        )
        assertEquals(
            "ses_5",
            SessionUrlParser.sessionId(
                "$base/server/$encodedServer/session/ses_5$queryAndFragment",
                base,
            ),
        )
    }

    @Test
    fun `handles base url with a path prefix`() {
        val prefixedBase = "$base/opencode"

        assertEquals(
            "ses_6",
            SessionUrlParser.sessionId("$prefixedBase/session/ses_6", prefixedBase),
        )
        assertNull(
            SessionUrlParser.sessionId("$base/other/session/ses_6", prefixedBase),
        )
    }

    @Test
    fun `treats default ports as matching`() {
        assertEquals(
            "ses_7",
            SessionUrlParser.sessionId("https://opencode.example:443/session/ses_7", "https://opencode.example"),
        )
    }

    @Test
    fun `rejects urls whose scheme host or port differ`() {
        assertNull(SessionUrlParser.sessionId("http://opencode.example:4096/session/ses_1", base))
        assertNull(SessionUrlParser.sessionId("https://evil.example:4096/session/ses_1", base))
        assertNull(SessionUrlParser.sessionId("https://opencode.example:4097/session/ses_1", base))
    }

    @Test
    fun `returns null for home non-session malformed and external urls`() {
        assertNull(SessionUrlParser.sessionId(null, base))
        assertNull(SessionUrlParser.sessionId("", base))
        assertNull(SessionUrlParser.sessionId("not a url", base))
        assertNull(SessionUrlParser.sessionId("$base/", base))
        assertNull(SessionUrlParser.sessionId("$base/settings", base))
        assertNull(SessionUrlParser.sessionId("$base/session", base))
        assertNull(SessionUrlParser.sessionId("$base/session/", base))
        assertNull(SessionUrlParser.sessionId("$base/session/ses_1/message", base))
        assertNull(SessionUrlParser.sessionId("$base/server/${base64Url(base)}/session/", base))
        assertNull(SessionUrlParser.sessionId("$base/session/%ZZ", base))
        assertNull(SessionUrlParser.sessionId("not a url", "also not a url"))
    }
}
