package com.music.bitchord.data.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class SpotifyRetryTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `429 waits as many seconds as Retry-After says`() {
        assertEquals(5_000L, SpotifyRetry.delayMs(429, "5", attempt = 0, nowMs = now))
        assertEquals(30_000L, SpotifyRetry.delayMs(429, " 30 ", attempt = 2, nowMs = now))
    }

    @Test
    fun `429 without a readable Retry-After waits a second`() {
        assertEquals(1_000L, SpotifyRetry.delayMs(429, null, attempt = 0, nowMs = now))
        assertEquals(1_000L, SpotifyRetry.delayMs(429, "", attempt = 0, nowMs = now))
        assertEquals(1_000L, SpotifyRetry.delayMs(429, "soon", attempt = 0, nowMs = now))
        // Zero would hammer the API; at least a second.
        assertEquals(1_000L, SpotifyRetry.delayMs(429, "0", attempt = 0, nowMs = now))
    }

    @Test
    fun `429 with a long Retry-After is reported instead of waited on`() {
        assertNull(SpotifyRetry.delayMs(429, "31", attempt = 0, nowMs = now))
        assertNull(SpotifyRetry.delayMs(429, "86400", attempt = 0, nowMs = now))
    }

    @Test
    fun `429 gives up after three retries`() {
        assertEquals(1_000L, SpotifyRetry.delayMs(429, "1", attempt = 2, nowMs = now))
        assertNull(SpotifyRetry.delayMs(429, "1", attempt = 3, nowMs = now))
    }

    @Test
    fun `Retry-After as an HTTP date counts from now`() {
        val inTenSeconds = DateTimeFormatter.RFC_1123_DATE_TIME
            .format(Instant.ofEpochMilli(now + 10_000L).atZone(ZoneOffset.UTC))
        assertEquals(10L, SpotifyRetry.retryAfterSeconds(inTenSeconds, now))
        assertEquals(10_000L, SpotifyRetry.delayMs(429, inTenSeconds, attempt = 0, nowMs = now))
    }

    @Test
    fun `Retry-After in the past means no wait`() {
        val past = DateTimeFormatter.RFC_1123_DATE_TIME
            .format(Instant.ofEpochMilli(now - 60_000L).atZone(ZoneOffset.UTC))
        assertEquals(0L, SpotifyRetry.retryAfterSeconds(past, now))
        assertEquals(0L, SpotifyRetry.retryAfterSeconds("-4", now))
        assertNull(SpotifyRetry.retryAfterSeconds(null, now))
        assertNull(SpotifyRetry.retryAfterSeconds("later", now))
    }

    @Test
    fun `server errors get one more try`() {
        for (code in listOf(500, 502, 503, 504)) {
            assertEquals(SpotifyRetry.SERVER_RETRY_MS, SpotifyRetry.delayMs(code, null, attempt = 0, nowMs = now))
            assertNull(SpotifyRetry.delayMs(code, null, attempt = 1, nowMs = now))
        }
    }

    @Test
    fun `client errors are answered at once`() {
        for (code in listOf(400, 401, 403, 404)) {
            assertNull(SpotifyRetry.delayMs(code, "1", attempt = 0, nowMs = now))
        }
    }

    @Test
    fun `offline failures are told apart from other errors`() {
        assertTrue(SpotifyRetry.isNetworkFailure(UnknownHostException("api.spotify.com")))
        assertTrue(SpotifyRetry.isNetworkFailure(ConnectException("refused")))
        assertTrue(SpotifyRetry.isNetworkFailure(SocketTimeoutException("timeout")))
        assertTrue(SpotifyRetry.isNetworkFailure(IOException("wrapped", UnknownHostException("x"))))
        assertFalse(SpotifyRetry.isNetworkFailure(IOException("Spotify didn't answer")))
        assertFalse(SpotifyRetry.isNetworkFailure(IllegalStateException("bug")))
        assertFalse(SpotifyRetry.isNetworkFailure(SpotifyHttp.NotSignedIn()))
    }

    @Test
    fun `bare responses are retried only when delayMs would retry them`() {
        // Likes come back as Response<Unit>, which Retrofit doesn't throw on;
        // SpotifyMusicSource.reqResponse throws exactly these so Retry-After is honoured.
        for (code in listOf(429, 500, 502, 503, 504)) assertTrue("$code", SpotifyRetry.isRetryable(code))
        for (code in listOf(200, 201, 204, 400, 401, 403, 404, 405, 501)) assertFalse("$code", SpotifyRetry.isRetryable(code))
        for (code in 100..599) {
            assertEquals("$code", SpotifyRetry.isRetryable(code), SpotifyRetry.delayMs(code, "1", attempt = 0, nowMs = now) != null)
        }
    }
}
