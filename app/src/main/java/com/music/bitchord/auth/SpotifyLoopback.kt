/*
 * Ported from Square's auth/SpotifyOAuth.kt (github.com/Lelonio/Square,
 * GPL-3.0): the loopback redirect, its listener and the PKCE pair. Adapted to
 * BitChord's HTTP client and log, and split from the token storage, which
 * lives in SpotifyAuth (Web API) and SpotifyStreamingAuth (librespot).
 */
package com.music.bitchord.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.music.bitchord.data.Http
import com.music.bitchord.data.DebugLog as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.FormBody
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Spotify's authorization code flow with PKCE, coming back over a loopback
 * listener on `http://127.0.0.1:5588/login` instead of an app link or a custom
 * scheme, the way Square does it.
 *
 * One redirect for both sign-ins the app needs:
 * - **Playback** signs in as librespot's own client ([SpotifyStreamingAuth]),
 *   the only Client ID Spotify's access point accepts. The only redirect URIs
 *   registered for it are this loopback address, so nothing else would do.
 * - **The Web API** signs in with the Client ID the user registered
 *   themselves ([SpotifyAuth]). Spotify's dashboard accepts `http://` only for
 *   loopback addresses, so this URI is one every user can register, and it
 *   needs no app link, package name or signing fingerprint.
 *
 * Loopback redirects for native apps are RFC 8252 §7.3. The listener binds
 * only 127.0.0.1, so only the phone's own browser can reach it.
 */
internal object SpotifyLoopback {

    private const val TAG = "SpotifyLoopback"

    /** Fixed: Spotify matches redirect URIs literally, port included. */
    const val PORT = 5588

    /** The redirect every sign-in sends, and the one users register in their dashboard. */
    const val REDIRECT_URI = "http://127.0.0.1:$PORT/login"

    private const val AUTHORIZE_URL = "https://accounts.spotify.com/authorize"
    private const val TOKEN_URL = "https://accounts.spotify.com/api/token"

    /** What the browser shows once the redirect lands. Set from strings.xml by [authorize]. */
    private const val PAGE_TITLE_FALLBACK = "You can go back to the app."

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val random = SecureRandom()

    private val lock = Any()
    @Volatile private var active: LoopbackReceiver? = null

    /** What Spotify sent back: a code to trade, with the verifier that proves it is ours. */
    class Grant(val code: String, val verifier: String, val clientId: String) {
        val redirectUri: String get() = REDIRECT_URI
    }

    /** The user pressed Cancel on Spotify's page. Nothing to report. */
    class Denied : IOException("access_denied")

    /** The code or refresh token is gone for good (`invalid_grant`): only a new sign-in helps. */
    class TokenRejected(message: String) : IOException(message)

    /** Closes a listener left waiting by an abandoned attempt, which frees the port. */
    fun cancel() {
        synchronized(lock) {
            active?.close()
            active = null
        }
    }

    /**
     * Opens Spotify's authorize page in the browser for [clientId] and waits
     * for the browser to come back to [REDIRECT_URI]. Suspends until then, or
     * until the listener gives up after two minutes; cancelling the caller
     * closes the socket.
     *
     * @param returnLink a URI the page the browser lands on offers as a link
     *   back into the app; see [SpotifyRedirectActivity]
     */
    suspend fun authorize(
        context: Context,
        clientId: String,
        scopes: List<String>,
        doneMessage: String = PAGE_TITLE_FALLBACK,
        returnLabel: String? = null,
        returnLink: String? = null,
    ): Grant = withContext(Dispatchers.IO) {
        val verifier = randomVerifier()
        val state = randomToken(16)
        cancel()
        val receiver = LoopbackReceiver(PORT, donePage(doneMessage, returnLabel, returnLink))
        synchronized(lock) { active = receiver }

        // The browser is in front for the whole wait, and Android freezes a
        // background app; see LoginKeepAlive.
        val app = context.applicationContext
        LoginKeepAlive.start(app)
        coroutineContext.job.invokeOnCompletion {
            receiver.close()
            LoginKeepAlive.stop(app)
        }

        receiver.use {
            val url = authorizeUrl(clientId, scopes, challengeFor(verifier), state)
            withContext(Dispatchers.Main) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                app.startActivity(intent)
            }
            Log.i(TAG, "listening for the Spotify redirect on $REDIRECT_URI")
            val callback = receiver.awaitRedirect()
            when {
                callback.error == "access_denied" -> throw Denied()
                callback.error != null -> throw IOException("Spotify sign-in failed: ${callback.error}")
                callback.state != state -> throw IOException("Spotify sign-in answered a different request. Try again.")
                callback.code.isNullOrBlank() -> throw IOException("Spotify sign-in didn't return a code. Try again.")
            }
            Grant(callback.code!!, verifier, clientId)
        }
    }

    /** Trades [grant] for tokens at Spotify's token endpoint. */
    suspend fun exchange(grant: Grant): JsonObject = postToken(
        FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", grant.code)
            .add("redirect_uri", grant.redirectUri)
            .add("client_id", grant.clientId)
            .add("code_verifier", grant.verifier)
            .build(),
    )

    /** Trades a refresh token for a new access token, for the client it was issued to. */
    suspend fun refresh(refreshToken: String, clientId: String): JsonObject = postToken(
        FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", clientId)
            .build(),
    )

    private suspend fun postToken(body: FormBody): JsonObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(TOKEN_URL).post(body).build()
        Http.client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val parsed = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val (message, revoked) = SpotifyTokens.failure(response.code, parsed)
                if (revoked) throw TokenRejected(message)
                throw IOException("Spotify token request failed: $message")
            }
            parsed ?: throw IOException("Spotify token response was not JSON")
        }
    }

    // ---- Pure helpers, unit tested in SpotifyLoopbackTest ----

    fun authorizeUrl(clientId: String, scopes: List<String>, challenge: String, state: String): String =
        AUTHORIZE_URL + "?" + listOf(
            "client_id" to clientId,
            "response_type" to "code",
            "redirect_uri" to REDIRECT_URI,
            "scope" to scopes.joinToString(" "),
            "code_challenge_method" to "S256",
            "code_challenge" to challenge,
            "state" to state,
        ).joinToString("&") { (k, v) -> "$k=${encode(v)}" }

    fun challengeFor(verifier: String): String =
        base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    data class Callback(val code: String?, val state: String?, val error: String?)

    /**
     * The redirect an HTTP request line carries ("GET /login?code=…&state=… HTTP/1.1"),
     * or null for any other request (a favicon, a stray path).
     */
    fun parseRequestLine(line: String): Callback? {
        val target = line.split(' ').getOrNull(1) ?: return null
        if (target != "/login" && !target.startsWith("/login?")) return null
        val query = target.substringAfter('?', "")
        val params = query.split('&').filter { it.isNotEmpty() }.associate { pair ->
            val key = decode(pair.substringBefore('='))
            val value = decode(pair.substringAfter('=', ""))
            key to value
        }
        return Callback(code = params["code"], state = params["state"], error = params["error"])
    }

    private fun randomVerifier(): String = randomToken(64)

    private fun randomToken(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).let(::base64Url)

    private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun decode(value: String): String = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun donePage(message: String, returnLabel: String?, returnLink: String?): String = buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        append("</head><body style=\"font-family:sans-serif;padding:24px\"><h2>")
        append(escapeHtml(message))
        append("</h2>")
        if (returnLabel != null && returnLink != null) {
            append("<p><a href=\"").append(escapeHtml(returnLink)).append("\">")
            append(escapeHtml(returnLabel)).append("</a></p>")
        }
        append("</body></html>")
    }
}

/**
 * Single-shot loopback HTTP listener for the redirect (Square's
 * LoopbackReceiver). Binds 127.0.0.1 on the registered port, waits for the one
 * request that matters, answers it with [page] and closes.
 */
private class LoopbackReceiver(port: Int, page: String) : AutoCloseable {

    /**
     * Bound to the IPv4 loopback by name: `InetAddress.getLoopbackAddress()`
     * is `::1` on Android, which leaves nothing listening on 127.0.0.1 and the
     * browser failing with ERR_CONNECTION_REFUSED. SO_REUSEADDR and a few
     * retries for a port still in TIME_WAIT from the last attempt.
     */
    private val server: ServerSocket

    init {
        var bound: ServerSocket? = null
        var last: IOException? = null
        for (attempt in 1..5) {
            try {
                bound = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
                    soTimeout = REDIRECT_TIMEOUT_MS
                }
                break
            } catch (e: IOException) {
                last = e
                if (attempt < 5) {
                    try {
                        Thread.sleep(120L * attempt)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }
        server = bound ?: throw (last ?: IOException("Couldn't listen on 127.0.0.1:$port"))
    }

    private val response: String = buildString {
        val bytes = page.toByteArray(Charsets.UTF_8).size
        append("HTTP/1.1 200 OK\r\n")
        append("Content-Type: text/html; charset=utf-8\r\n")
        append("Content-Length: $bytes\r\n")
        append("Connection: close\r\n\r\n")
        append(page)
    }

    /**
     * Waits for the browser to ask for `/login`, however many connections it
     * opens first: Chromium opens a spare one it says nothing on, and asks for
     * `/favicon.ico` beside the page.
     */
    fun awaitRedirect(): SpotifyLoopback.Callback {
        while (true) {
            val socket = try {
                server.accept()
            } catch (e: SocketTimeoutException) {
                throw IOException("Spotify sign-in timed out. Try again.", e)
            } catch (e: SocketException) {
                if (server.isClosed) throw CancellationException("Spotify sign-in listener closed")
                throw e
            }
            serve(socket)?.let { return it }
        }
    }

    private fun serve(socket: Socket): SpotifyLoopback.Callback? = socket.use {
        it.soTimeout = REQUEST_TIMEOUT_MS
        val line = try {
            it.getInputStream().bufferedReader().readLine()
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: IOException) {
            null
        } ?: return null
        val callback = SpotifyLoopback.parseRequestLine(line)
        val out = it.getOutputStream().writer(Charsets.UTF_8)
        out.write(if (callback == null) NOT_FOUND else response)
        out.flush()
        callback
    }

    override fun close() {
        runCatching { server.close() }
    }

    private companion object {
        const val REDIRECT_TIMEOUT_MS = 2 * 60 * 1000
        const val REQUEST_TIMEOUT_MS = 5_000
        const val NOT_FOUND = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    }
}
