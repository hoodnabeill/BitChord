package com.music.bitchord.auth

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Catches the browser's return to the Spotify redirect URI after
 * [SpotifyAuth.loginIntent], hands the URI to [SpotifyAuth.completeRedirect]
 * and brings the app's own task back to the front, the way tapping its
 * launcher icon would. It never draws anything.
 */
class SpotifyRedirectActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent?.data?.let(SpotifyAuth::completeRedirect)
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(launch)
        }
        finish()
    }
}
