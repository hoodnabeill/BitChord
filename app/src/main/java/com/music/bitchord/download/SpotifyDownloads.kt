/*
 * BitChord Spot: Spotify downloads the way Square keeps them
 * (github.com/Lelonio/Square, GPL-3.0; native/src/downloads.rs, ported in
 * phase A). The Rust core saves the file exactly as Spotify's CDN serves it,
 * still encrypted, plus a JSON sidecar with its key; nothing is decrypted to
 * disk. librespot's player finds a download by itself when the track is
 * loaded and plays it through the same path as a stream, into BitChord's own
 * player, with or without a network.
 */
package com.music.bitchord.download

import android.content.Context
import android.net.Uri
import android.util.Log
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.DownloadQuality
import com.music.bitchord.playback.librespot.LibrespotEngine
import com.music.bitchord.playback.librespot.LibrespotSession
import com.music.bitchord.playback.librespot.NativeBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Spotify half of [Downloads]: what a download of a `spotify:` track is.
 *
 * [Downloads] keeps its queue, its notification, its records and its pages
 * as they are; for a Spotify track it asks this object for the file instead
 * of resolving a stream. The record it keeps names the encrypted file (a
 * `file://` uri under [root]), so "is it here?" and the Downloads page work as
 * for any download, but nothing plays that file directly: a Spotify track's
 * playback uri is always the engine's (see `Song.toMediaItem`), and the engine
 * reads the download from disk.
 */
internal object SpotifyDownloads {

    private const val TAG = "SpotifyDownloads"

    /** Under `filesDir`: never in the shared Music folder, never seen by a media scanner. */
    private const val DIR = "spotify-downloads"

    /** What the core says when Spotify refuses audio keys for going too fast (downloads.rs `KEY_THROTTLED`). */
    private const val KEY_THROTTLED = "audio keys are being refused"

    /** How many times a refused key is waited out before the track is given up. */
    private const val KEY_RETRIES = 2

    /** How long to wait out a refused key: Spotify's hold on a session lasts several seconds. */
    private const val KEY_COOL_OFF_MS = 15_000L

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var rootSet = false

    /**
     * One at a time. Spotify hands out one key per file and puts a session on
     * hold when it is asked too fast, and that hold stops playback too; the
     * core already lets playback go first (downloads.rs, `PLAYBACK_PRIORITY`).
     */
    private val one = Mutex()

    /** Whether [videoId] is a Spotify track this object downloads. */
    fun handles(videoId: String): Boolean =
        videoId.startsWith("spotify:track:") || videoId.startsWith("spotify:episode:")

    fun root(context: Context): File = File(context.applicationContext.filesDir, DIR)

    /** Tells the engine where downloads live. Safe to call again; loads the native library. */
    @Synchronized
    fun prepare(context: Context) {
        if (rootSet) return
        NativeBridge.setDownloadRoot(root(context).absolutePath)
        rootSet = true
    }

    /** A finished download: the encrypted file and the badge the Downloads page shows. */
    class Saved(val uri: Uri, val badge: String?)

    /**
     * Downloads [song] (or answers at once if it is already here at this
     * quality or better), reporting progress from 0 to 1.
     *
     * @throws IllegalStateException with a message worth showing when it fails
     */
    suspend fun fetch(context: Context, song: Song, onProgress: (Float) -> Unit): Saved = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val uri = song.videoId
        val kbps = kbpsFor(AppSettings.downloadQuality.value)
        one.withLock {
            // The core downloads over the engine's session.
            LibrespotSession.ensureReady(app)
            prepare(app)
            val sidecar = fetchWithRetries(uri, kbps, onProgress)
            val meta = json.parseToJsonElement(sidecar).jsonObject
            val trackId = meta["trackId"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalStateException("Spotify didn't say what it saved")
            val file = audioFile(app, trackId)
                ?: throw IllegalStateException("Spotify didn't say what it saved")
            if (!file.exists()) throw IllegalStateException("The download went missing")
            Log.i(TAG, "saved $uri (${meta["format"]?.jsonPrimitive?.contentOrNull})")
            Saved(Uri.fromFile(file), badgeFor(meta["format"]?.jsonPrimitive?.contentOrNull))
        }
    }

    /**
     * Removes the download of [videoId]: its sidecar first, so the engine stops
     * looking for it, then the file.
     *
     * @return whether the core was asked without an error
     */
    fun remove(context: Context, videoId: String): Boolean = runCatching {
        prepare(context)
        NativeBridge.removeDownload(videoId)
        true
    }.onFailure { Log.w(TAG, "could not remove $videoId: ${it.message}") }.getOrDefault(false)

    private suspend fun fetchWithRetries(uri: String, kbps: Int, onProgress: (Float) -> Unit): String {
        for (attempt in 0..KEY_RETRIES) {
            try {
                return transfer(uri, kbps, onProgress)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                // A cancel ends the native call with an error of its own; the
                // coroutine's cancellation is the answer then, not a failure.
                currentCoroutineContext().ensureActive()
                val message = e.message.orEmpty()
                if (!message.contains(KEY_THROTTLED) || attempt == KEY_RETRIES) {
                    Log.w(TAG, "download of $uri failed: $message")
                    throw IllegalStateException(friendly(message), e)
                }
                Log.i(TAG, "Spotify is refusing keys; waiting before $uri")
                delay(KEY_COOL_OFF_MS)
            }
        }
        throw IllegalStateException(friendly(""))
    }

    /**
     * One native download, blocking this thread, with its progress events
     * passed on and a cancellation of the coroutine passed to the core.
     */
    private suspend fun transfer(uri: String, kbps: Int, onProgress: (Float) -> Unit): String = coroutineScope {
        val finished = AtomicBoolean(false)
        val progress = launch {
            LibrespotEngine.events.collect { event ->
                if (event.type == "download_progress" && event.uri == uri) {
                    onProgress((event.positionMs / 1000f).coerceIn(0f, 1f))
                }
            }
        }
        val canceller = launch {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) runCatching { NativeBridge.cancelDownload(uri) }
            }
        }
        try {
            NativeBridge.downloadTrack(uri, kbps)
        } finally {
            finished.set(true)
            progress.cancel()
            canceller.cancel()
        }
    }

    /** The bitrate asked of the core for a Download quality setting. */
    private fun kbpsFor(quality: DownloadQuality): Int = when (quality) {
        DownloadQuality.STANDARD -> 160
        DownloadQuality.HIGH, DownloadQuality.LOSSLESS -> 320
    }

    /**
     * Whether [uri] (a `spotify:track:` uri) is downloaded here: its sidecar
     * is where downloads.rs keeps it, under the track's base-16 id. Such a
     * track is played by librespot from its file, never by Soloist (phase S).
     */
    fun isDownloaded(context: Context, uri: String): Boolean {
        val id = base16Of(uri.substringAfterLast(':')) ?: return false
        return File(File(File(root(context), "meta"), id.substring(0, 2)), id.substring(2) + ".json").exists()
    }

    /** A Spotify base-62 id as the 32 hex digits librespot's `SpotifyId::to_base16` gives. */
    private fun base16Of(base62: String): String? {
        if (base62.length != 22) return null
        var value = java.math.BigInteger.ZERO
        val radix = java.math.BigInteger.valueOf(62)
        for (c in base62) {
            val digit = BASE62.indexOf(c)
            if (digit < 0) return null
            value = value.multiply(radix).add(java.math.BigInteger.valueOf(digit.toLong()))
        }
        return value.toString(16).padStart(32, '0').takeIf { it.length == 32 }
    }

    private const val BASE62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    /** `<root>/audio/<xx>/<rest of the id>`, as downloads.rs lays it out. */
    private fun audioFile(context: Context, trackId: String): File? {
        if (trackId.length < 3) return null
        return File(File(File(root(context), "audio"), trackId.substring(0, 2)), trackId.substring(2))
    }

    /** "OGG · 320 kbps" for `OGG_VORBIS_320`, in the shape of the YouTube downloads' badge. */
    private fun badgeFor(format: String?): String? {
        val name = format ?: return null
        val kbps = name.substringAfterLast('_').toIntOrNull() ?: return null
        val codec = when {
            name.startsWith("OGG") -> "OGG"
            name.startsWith("MP3") -> "MP3"
            name.startsWith("AAC") -> "AAC"
            else -> return null
        }
        return "$codec · $kbps kbps"
    }

    private fun friendly(message: String): String = when {
        message.contains(KEY_THROTTLED) -> "Spotify is holding downloads back for now. Try again later"
        message.contains("not available on this account") ||
            message.contains("no playable file") ||
            message.contains("can be played") ||
            message.contains("no format") -> "Spotify doesn't offer this song for download"
        message.contains("no home") -> "Downloads aren't ready yet. Try again"
        else -> "Download failed — check your connection"
    }
}
