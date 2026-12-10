package com.music.bitchord.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyLoopbackTest {

    @Test
    fun `the redirect is the fixed loopback address users register`() {
        assertEquals("http://127.0.0.1:5588/login", SpotifyLoopback.REDIRECT_URI)
        assertEquals(SpotifyLoopback.REDIRECT_URI, SpotifyAuth.REDIRECT_URI)
    }

    @Test
    fun `the PKCE challenge is the base64url SHA-256 of the verifier, unpadded`() {
        assertEquals(
            "am0gIx1bhrE1gzk0w-PHFnVgmWqWTZNYLt7weBsTcY4",
            SpotifyLoopback.challengeFor("dBjftJeZ4CVP-mJ92K9WqkHb7xgBaHPfLM5mX3yQhwhI"),
        )
    }

    @Test
    fun `the authorize URL carries every parameter, encoded`() {
        val url = SpotifyLoopback.authorizeUrl(
            clientId = "abc123",
            scopes = listOf("streaming", "user-read-private"),
            challenge = "chal",
            state = "st/ate",
        )
        assertTrue(url.startsWith("https://accounts.spotify.com/authorize?"))
        assertTrue(url.contains("client_id=abc123"))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A5588%2Flogin"))
        assertTrue(url.contains("scope=streaming%20user-read-private"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("code_challenge=chal"))
        assertTrue(url.contains("state=st%2Fate"))
    }

    @Test
    fun `a redirect request line yields its code and state`() {
        val callback = SpotifyLoopback.parseRequestLine("GET /login?code=AQ%2Bx&state=s1 HTTP/1.1")
        assertEquals(SpotifyLoopback.Callback(code = "AQ+x", state = "s1", error = null), callback)
    }

    @Test
    fun `a refusal comes back as an error`() {
        val callback = SpotifyLoopback.parseRequestLine("GET /login?error=access_denied&state=s1 HTTP/1.1")
        assertEquals("access_denied", callback?.error)
        assertNull(callback?.code)
    }

    @Test
    fun `other requests are not the redirect`() {
        assertNull(SpotifyLoopback.parseRequestLine("GET /favicon.ico HTTP/1.1"))
        assertNull(SpotifyLoopback.parseRequestLine("GET /loginx?code=1 HTTP/1.1"))
        assertNull(SpotifyLoopback.parseRequestLine(""))
    }

    @Test
    fun `librespot's client id is the one playback signs in with`() {
        assertEquals("65b708073fc0480ea92a077233ca87bd", SpotifyStreamingAuth.CLIENT_ID)
        assertTrue("streaming" in SpotifyStreamingAuth.SCOPES)
    }
}
