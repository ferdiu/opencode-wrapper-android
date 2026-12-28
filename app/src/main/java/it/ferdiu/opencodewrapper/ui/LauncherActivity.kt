package it.ferdiu.opencodewrapper.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/**
 * Exported launcher entry point. [MainActivity] stays non-exported so other
 * apps cannot supply session deep-link extras to it; this trampoline owns the
 * MAIN/LAUNCHER filter and forwards a clean intent without extras.
 */
class LauncherActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                // Bring an existing MainActivity back to the front instead of
                // stacking a duplicate when the launcher icon is tapped.
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        )
        finish()
    }
}
