package com.music.bitchord.data.spotify

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLException

/**
 * When a Web API request is worth sending again, and how long to wait first.
 * Pure (the clock is passed in) so the rules are unit tested.
 *
 * - 429 Too Many Requests: wait out `Retry-After` (seconds, or an HTTP date)
 *   up to [MAX_RETRY_AFTER_S], at most [MAX_RATE_RETRIES] times. A longer
 *   wait is reported to the listener instead of leaving a page spinning.
 * - 500, 502, 503, 504: Spotify's servers hiccup now and then; one more try
 *   after a second.
 * - Anything else is answered at once.
 */
internal object SpotifyRetry {

    const val MAX_RATE_RETRIES = 3
    const val MAX_RETRY_AFTER_S = 30L
    const val MAX_SERVER_RETRIES = 1
    const val SERVER_RETRY_MS = 1_000L

    /** Used when a 429 comes without a readable `Retry-After`. */
    const val DEFAULT_RETRY_AFTER_S = 1L

    /**
     * How long to wait before sending again a request that answered [code],
     * on its [attempt]th retry (0 for the first), or null to give up.
     */
    fun delayMs(code: Int, retryAfter: String?, attempt: Int, nowMs: Long): Long? = when (code) {
        429 -> {
            if (attempt >= MAX_RATE_RETRIES) {
                null
            } else {
                val seconds = retryAfterSeconds(retryAfter, nowMs) ?: DEFAULT_RETRY_AFTER_S
                if (seconds > MAX_RETRY_AFTER_S) null else seconds.coerceAtLeast(1L) * 1000L
            }
        }
        in SERVER_RETRY_CODES -> if (attempt >= MAX_SERVER_RETRIES) null else SERVER_RETRY_MS
        else -> null
    }

    /** Whether an answer of [code] is one [delayMs] may send again (rate limited, or a passing server error). */
    fun isRetryable(code: Int): Boolean = code == 429 || code in SERVER_RETRY_CODES

    private val SERVER_RETRY_CODES = setOf(500, 502, 503, 504)

    /**
     * `Retry-After` in seconds: either a number of seconds or an HTTP date
     * (RFC 7231), counted from [nowMs]. Null when missing or unreadable; never
     * negative.
     */
    fun retryAfterSeconds(header: String?, nowMs: Long): Long? {
        val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        value.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        val at = runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME) }.getOrNull()
            ?: return null
        val waitMs = at.toInstant().toEpochMilli() - nowMs
        // Rounded up: retrying a moment early would only earn another 429.
        return ((waitMs + 999L) / 1000L).coerceAtLeast(0L)
    }

    /** Whether [e] means the phone couldn't reach Spotify at all (offline, airplane mode, captive portal). */
    fun isNetworkFailure(e: Throwable): Boolean = when (e) {
        is SpotifyHttp.NotSignedIn -> false
        // SocketException covers ConnectException and NoRouteToHostException.
        is UnknownHostException, is SocketException, is SSLException -> true
        // OkHttp's call and read timeouts.
        is InterruptedIOException -> true
        is IOException -> e.cause?.let(::isNetworkFailure) == true
        else -> false
    }
}
