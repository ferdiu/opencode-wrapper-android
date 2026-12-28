package it.ferdiu.opencodewrapper.ui

import android.content.pm.ApplicationInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewDiagnosticsTest {

    @Test
    fun `zero flags do not enable webview debugging`() {
        assertFalse(WebViewDiagnostics.shouldEnableWebViewDebugging(0))
    }

    @Test
    fun `release-like flags without debuggable do not enable webview debugging`() {
        val releaseFlags = ApplicationInfo.FLAG_ALLOW_BACKUP or
            ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC or
            ApplicationInfo.FLAG_LARGE_HEAP

        assertFalse(WebViewDiagnostics.shouldEnableWebViewDebugging(releaseFlags))
    }

    @Test
    fun `debuggable flag enables webview debugging`() {
        assertTrue(
            WebViewDiagnostics.shouldEnableWebViewDebugging(ApplicationInfo.FLAG_DEBUGGABLE),
        )
    }

    @Test
    fun `debuggable flag still enables webview debugging with unrelated flags`() {
        val mixedFlags = ApplicationInfo.FLAG_DEBUGGABLE or
            ApplicationInfo.FLAG_ALLOW_BACKUP or
            ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC

        assertTrue(WebViewDiagnostics.shouldEnableWebViewDebugging(mixedFlags))
    }
}
