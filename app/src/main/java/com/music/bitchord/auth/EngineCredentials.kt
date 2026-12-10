/*
 * Ported from Square's auth/EngineCredentials.kt (github.com/Lelonio/Square,
 * GPL-3.0).
 */
package com.music.bitchord.auth

import android.content.Context
import java.io.File

/**
 * The credential Spotify's access point hands librespot after its first
 * handshake, as seen from Kotlin.
 *
 * The OAuth token lives an hour; the blob the access point answers a
 * successful login with does not, and the native engine keeps it in
 * [dir]`/reusable/credentials.json` and logs in with it from then on. Signing
 * out has to delete it too, or the next start would log itself back in.
 */
object EngineCredentials {

    /** Where librespot keeps its own copy; the native engine is given this path. */
    fun dir(context: Context): File = context.applicationContext.filesDir.resolve("librespot")

    /**
     * True when the engine has a credential of its own to log in with. Read,
     * not only found: a file left empty by a process killed mid-write holds
     * nothing.
     */
    fun exist(context: Context): Boolean {
        val file = dir(context).resolve(KEPT).resolve(FILE)
        if (!file.isFile || file.length() == 0L) return false
        return runCatching { org.json.JSONObject(file.readText()) }.isSuccess
    }

    /** Dropped with the OAuth session, so signing out really signs out. */
    fun clear(context: Context) {
        dir(context).deleteRecursively()
    }

    /** Matches the directory the native engine keeps the reusable blob in. */
    private const val KEPT = "reusable"
    private const val FILE = "credentials.json"
}
