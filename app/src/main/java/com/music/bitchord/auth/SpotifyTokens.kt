package com.music.bitchord.auth

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException

/**
 * The arithmetic and parsing behind [SpotifyAuth], kept free of Android and of
 * the clock so it can be unit tested: when an access token counts as fresh,
 * how long to wait before refreshing it, and how a token response becomes a
 * [SpotifyAuth.Session].
 */
internal object SpotifyTokens {

    /** Refresh this long before the access token runs out. */
    const val REFRESH_MARGIN_MS = 5 * 60_000L

    /** What Spotify grants when a response leaves `expires_in` out. */
    const val DEFAULT_LIFETIME_S = 3_600L

    /**
     * The margin for a token that lives [lifetimeMs]: [REFRESH_MARGIN_MS], or
     * half the lifetime for a token shorter than twice that, so a short-lived
     * token is still used for a while instead of being refreshed in a loop.
     */
    fun marginFor(lifetimeMs: Long): Long =
        if (lifetimeMs in 1 until REFRESH_MARGIN_MS * 2) lifetimeMs / 2 else REFRESH_MARGIN_MS

    /** Whether [session]'s access token can still be sent at [nowMs] without refreshing it first. */
    fun isFresh(session: SpotifyAuth.Session, nowMs: Long): Boolean =
        session.expiresAtMs - margin(session) > nowMs

    /** How long from [nowMs] until [session] should be refreshed; 0 when it is due already. */
    fun refreshDelayMs(session: SpotifyAuth.Session, nowMs: Long): Long =
        (session.expiresAtMs - margin(session) - nowMs).coerceAtLeast(0L)

    private fun margin(session: SpotifyAuth.Session): Long =
        if (session.issuedAtMs > 0L) marginFor(session.expiresAtMs - session.issuedAtMs) else REFRESH_MARGIN_MS

    /**
     * The session a token response describes, received at [nowMs]. A response
     * without a refresh token keeps [previous]'s (Spotify doesn't always rotate
     * it), and the profile fields carry over.
     */
    fun session(token: JsonObject, previous: SpotifyAuth.Session?, nowMs: Long): SpotifyAuth.Session {
        val access = token.string("access_token")?.takeIf { it.isNotBlank() }
            ?: throw IOException("Spotify returned no access token")
        val expiresIn = (token["expires_in"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: DEFAULT_LIFETIME_S
        return SpotifyAuth.Session(
            accessToken = access,
            refreshToken = token.string("refresh_token")?.takeIf { it.isNotBlank() } ?: previous?.refreshToken,
            expiresAtMs = nowMs + expiresIn * 1000L,
            scope = token.string("scope") ?: previous?.scope,
            displayName = previous?.displayName,
            userId = previous?.userId,
            issuedAtMs = nowMs,
        )
    }

    /**
     * Why the token endpoint said no, as a message, and whether the grant is
     * gone for good (`invalid_grant`: the code or refresh token no longer
     * works, so retrying can't help and the user has to sign in again).
     */
    fun failure(httpCode: Int, body: JsonObject?): Pair<String, Boolean> {
        val error = body?.string("error")
        val description = body?.string("error_description")
        val message = listOfNotNull(error, description).joinToString(": ").ifBlank { "HTTP $httpCode" }
        return message to (error == "invalid_grant")
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
