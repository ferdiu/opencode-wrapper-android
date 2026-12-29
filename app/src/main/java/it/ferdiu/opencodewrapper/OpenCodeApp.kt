package it.ferdiu.opencodewrapper

import android.app.Application
import com.google.android.material.color.DynamicColors
import it.ferdiu.opencodewrapper.api.OpenCodeCronet
import it.ferdiu.opencodewrapper.api.OpenCodeHttpFactories
import it.ferdiu.opencodewrapper.notifications.NotificationHelper

class OpenCodeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Register the process-scoped Cronet transport before any API client
        // can ask for its factories.
        OpenCodeCronet.initialize(this)
        // Material You: follow the user's wallpaper-based accent palette on
        // Android 12+; older devices fall back to the static light/dark palette.
        DynamicColors.applyToActivitiesIfAvailable(this)
        NotificationHelper.ensureChannels(this)
    }

    companion object {
        @Volatile private var testFactories: OpenCodeHttpFactories? = null

        /** Process-wide HTTP factories; production always comes from Cronet. */
        val factories: OpenCodeHttpFactories
            get() = testFactories ?: OpenCodeCronet.factories()

        /** Test seam: inject OkHttp-backed factories without touching Cronet. */
        internal fun installTestFactories(factories: OpenCodeHttpFactories) {
            testFactories = factories
        }

        internal fun clearTestFactories() {
            testFactories = null
        }
    }
}
