package it.ferdiu.opencodewrapper.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import android.webkit.WebView
import androidx.webkit.WebViewCompat

/**
 * Debug-only WebView diagnostics: remote debugging is enabled solely for
 * debuggable builds, and the WebView package/version is logged without any
 * URLs, headers, or credentials so the log stays redaction-safe.
 *
 * Deliberately touches no rendering settings (hardware layers, cache mode,
 * render priority, Chromium flags); those stay untouched until measured on
 * a device.
 */
object WebViewDiagnostics {

    private const val TAG = "WebViewDiagnostics"

    /** Call before the first WebView in the process is created. */
    fun configure(context: Context) {
        WebView.setWebContentsDebuggingEnabled(shouldEnableWebViewDebugging(context.applicationInfo.flags))
        logWebViewPackage(context)
    }

    internal fun shouldEnableWebViewDebugging(applicationFlags: Int): Boolean =
        applicationFlags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private fun logWebViewPackage(context: Context) {
        val packageInfo = runCatching { WebViewCompat.getCurrentWebViewPackage(context) }
            .onFailure { e -> Log.w(TAG, "WebView package unavailable: ${e.message}") }
            .getOrNull() ?: return
        Log.i(TAG, "WebView package=${packageInfo.packageName} version=${packageInfo.versionName ?: "unknown"}")
    }
}
