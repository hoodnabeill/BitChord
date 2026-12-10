package com.music.bitchord.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SpotifyTokensTest {

    private val now = 1_700_000_000_000L
    private val hour = 3_600_000L
    private val minute = 60_000L

    private fun session(issuedAt: Long, expiresAt: Long) = SpotifyAuth.Session(
        accessToken = "access",
        refreshToken = "refresh",
        expiresAtMs = expiresAt,
        scope = null,
        displayName = null,
        userId = null,
        issuedAtMs = issuedAt,
    )

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `an hour-long token is refreshed five minutes before it runs out`() {
        val s = session(issuedAt = now, expiresAt = now + hour)
        assertEquals(55 * minute, SpotifyTokens.refreshDelayMs(s, now))
        assertTrue(SpotifyTokens.isFresh(s, now))
        assertTrue(SpotifyTokens.isFresh(s, now + 55 * minute - 1))
        assertFalse(SpotifyTokens.isFresh(s, now + 55 * minute))
    }

    @Test
    fun `an expired token is due at once`() {
        val s = session(issuedAt = now - 2 * hour, expiresAt = now - hour)
        assertEquals(0L, SpotifyTokens.refreshDelayMs(s, now))
        assertFalse(SpotifyTokens.isFresh(s, now))
    }

    @Test
    fun `a short-lived token is used for half its life instead of refreshed in a loop`() {
        val s = session(issuedAt = now, expiresAt = now + minute)
        assertEquals(30_000L, SpotifyTokens.refreshDelayMs(s, now))
        assertTrue(SpotifyTokens.isFresh(s, now + 29_000L))
        assertFalse(SpotifyTokens.isFresh(s, now + 30_000L))
    }

    @Test
    fun `a session saved without its issue time keeps the five minute margin`() {
        val s = session(issuedAt = 0L, expiresAt = now + hour)
        assertEquals(55 * minute, SpotifyTokens.refreshDelayMs(s, now))
    }

    @Test
    fun `margin is five minutes for normal tokens and half the life of short ones`() {
        assertEquals(SpotifyTokens.REFRESH_MARGIN_MS, SpotifyTokens.marginFor(hour))
        assertEquals(SpotifyTokens.REFRESH_MARGIN_MS, SpotifyTokens.marginFor(10 * minute))
        assertEquals(4 * minute, SpotifyTokens.marginFor(8 * minute))
        assertEquals(SpotifyTokens.REFRESH_MARGIN_MS, SpotifyTokens.marginFor(0L))
    }

    @Test
    fun `a token response becomes a session expiring expires_in from now`() {
        val token = obj(
            """{"access_token":"A1","token_type":"Bearer","expires_in":3600,"refresh_token":"R1","scope":"user-library-read"}""",
        )
        val s = SpotifyTokens.session(token, previous = null, nowMs = now)
        assertEquals("A1", s.accessToken)
        assertEquals("R1", s.refreshToken)
        assertEquals(now + hour, s.expiresAtMs)
        assertEquals(now, s.issuedAtMs)
        assertEquals("user-library-read", s.scope)
    }

    @Test
    fun `a refresh without a new refresh token keeps the old one and the profile`() {
        val previous = session(issuedAt = now - hour, expiresAt = now).copy(displayName = "Listener", userId = "u1", scope = "s")
        val token = obj("""{"access_token":"A2","expires_in":3600}""")
        val s = SpotifyTokens.session(token, previous, nowMs = now)
        assertEquals("A2", s.accessToken)
        assertEquals("refresh", s.refreshToken)
        assertEquals("Listener", s.displayName)
        assertEquals("u1", s.userId)
        assertEquals("s", s.scope)
    }

    @Test
    fun `a rotated refresh token replaces the old one`() {
        val previous = session(issuedAt = now - hour, expiresAt = now)
        val s = SpotifyTokens.session(obj("""{"access_token":"A","refresh_token":"R2","expires_in":3600}"""), previous, now)
        assertEquals("R2", s.refreshToken)
    }

    @Test
    fun `missing or nonsense expires_in falls back to an hour`() {
        assertEquals(now + hour, SpotifyTokens.session(obj("""{"access_token":"A"}"""), null, now).expiresAtMs)
        assertEquals(now + hour, SpotifyTokens.session(obj("""{"access_token":"A","expires_in":0}"""), null, now).expiresAtMs)
        assertEquals(now + hour, SpotifyTokens.session(obj("""{"access_token":"A","expires_in":null}"""), null, now).expiresAtMs)
    }

    @Test(expected = IOException::class)
    fun `a response without an access token is an error`() {
        SpotifyTokens.session(obj("""{"token_type":"Bearer","expires_in":3600}"""), null, now)
    }

    @Test
    fun `invalid_grant means the sign-in is gone for good`() {
        val (message, revoked) = SpotifyTokens.failure(
            400,
            obj("""{"error":"invalid_grant","error_description":"Refresh token revoked"}"""),
        )
        assertTrue(revoked)
        assertEquals("invalid_grant: Refresh token revoked", message)
    }

    @Test
    fun `other token failures are retried`() {
        val (message, revoked) = SpotifyTokens.failure(503, null)
        assertFalse(revoked)
        assertEquals("HTTP 503", message)
        val (_, clientRevoked) = SpotifyTokens.failure(400, obj("""{"error":"invalid_client"}"""))
        assertFalse(clientRevoked)
    }

    @Test
    fun `sessions default to no issue time`() {
        val s = SpotifyAuth.Session("a", null, 0L, null, null, null)
        assertEquals(0L, s.issuedAtMs)
        assertNull(s.refreshToken)
    }
}
