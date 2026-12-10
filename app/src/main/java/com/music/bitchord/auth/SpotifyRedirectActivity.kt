package com.music.bitchord.auth

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * The way back from the browser after a Spotify sign-in.
 *
 * The sign-in itself comes back over the loopback listener
 * ([SpotifyLoopback]), which leaves the browser in front showing "you can go
 * back to the app". That page links to [returnLink]; tapping it lands here,
 * and this brings the app's own task back to the front, the way tapping its
 * launcher icon would. It never draws anything and carries no data.
 */
class SpotifyRedirectActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bringAppForward()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        bringAppForward()
    }

    private fun bringAppForward() {
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(launch)
        }
        finish()
    }

    companion object {
        /**
         * The link the browser's "done" page offers. The scheme is the
         * application id (see the manifest), so the dev and prod builds never
         * claim each other's link.
         */
        fun returnLink(context: Context): String = "${context.packageName}://return"
    }
}
