package com.music.bitchord.data.spotify

import com.music.bitchord.auth.SpotifyAuth
import com.music.bitchord.data.Http
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.IOException

/**
 * The Retrofit client for the Spotify Web API.
 *
 * Rides on the app's shared OkHttp transport ([Http.client]) so it shares the
 * connection pool and DNS, and adds one interceptor that signs every request
 * with the signed-in user's access token. A 401 means the token went stale
 * before its expiry said it would (revoked, or the clock is off): the token is
 * refreshed through [SpotifyAuth] and the request sent once more.
 */
internal object SpotifyHttp {

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        // A field Spotify sends as null falls back to its default instead of failing the page.
        coerceInputValues = true
    }

    /** Signed out: there is no token to send, so nothing is sent. */
    class NotSignedIn : IOException("Sign in to Spotify to see your music.")

    private class BearerInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            // OkHttp runs interceptors on its own worker threads, so waiting on
            // the token (which may refresh it first) blocks no coroutine.
            val token = ioSafe { SpotifyAuth.accessToken() } ?: throw NotSignedIn()
            val response = chain.proceed(signed(chain, token))
            if (response.code != 401) return response
            val fresh = ioSafe { SpotifyAuth.refreshAfterRejection(token) } ?: return response
            response.close()
            return chain.proceed(signed(chain, fresh))
        }

        /**
         * Runs a token lookup for the interceptor. Anything but an
         * IOException escaping an interceptor is rethrown on OkHttp's worker
         * thread and takes the app down, so the rest (an interrupted wait on
         * a cancelled call, say) is reported as an IOException instead.
         */
        private fun <T> ioSafe(block: suspend () -> T): T = try {
            runBlocking { block() }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Couldn't get a Spotify token", e)
        }

        private fun signed(chain: Interceptor.Chain, token: String) =
            chain.request().newBuilder()
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()
    }

    private val client: OkHttpClient by lazy {
        Http.client.newBuilder()
            .addInterceptor(BearerInterceptor())
            .build()
    }

    val api: SpotifyWebApi by lazy {
        Retrofit.Builder()
            .baseUrl(SpotifyWebApi.BASE_URL)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(SpotifyWebApi::class.java)
    }
}
