/*
 * BitChord Spot: librespot's PCM as a stream BitChord's own ExoPlayer reads.
 * The engine and its sink are ported from Square (github.com/Lelonio/Square,
 * GPL-3.0), which played them through an AudioTrack of its own; here they feed
 * BitChord's playback service instead, so its media session, notification,
 * queue, seek, equaliser and crossfade all apply to Spotify tracks.
 */
package com.music.bitchord.playback.librespot

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.music.bitchord.R
import com.music.bitchord.playback.mediaIdIn
import java.io.IOException
import kotlin.math.min

/**
 * A Spotify track as a 16-bit stereo 44.1 kHz WAV file.
 *
 * Opening it at byte `p` asks librespot (in direct mode, see
 * [LibrespotSession]) to load the track at the matching time, and reads the
 * PCM the native sink hands to [LibrespotPcm]. The header states the length
 * Spotify gives the track, and the stream is exactly that long: a decoder that
 * runs a few milliseconds short is padded with silence, one that runs long is
 * cut. With a fixed length, ExoPlayer's WAV extractor knows the duration and
 * can seek anywhere by reopening at a byte offset, which is a seek in the
 * engine.
 *
 * Nothing here is written to disk: the playback chain routes these URIs around
 * BitChord's audio cache (see [Factory]).
 */
@UnstableApi
class LibrespotDataSource(context: Context) : BaseDataSource(/* isNetwork = */ true) {

    private val app = context.applicationContext

    private var uri: Uri? = null
    private var trackUri = ""
    private var readId = 0L
    private var opened = false

    /** The WAV position of the next byte returned. */
    private var position = 0L
    private var bytesRemaining = 0L
    private var header = ByteArray(0)
    private var recoveries = 0

    override fun open(dataSpec: DataSpec): Long {
        val track = spotifyUriOf(dataSpec.uri)
            ?: throw IOException("not a Spotify track: ${dataSpec.uri}")
        uri = dataSpec.uri
        trackUri = track
        recoveries = 0
        transferInitializing(dataSpec)

        position = dataSpec.position
        val durationMs = start(dataOffset(position))
        val dataBytes = LibrespotPcm.dataBytesFor(durationMs)
        val length = HEADER_BYTES + dataBytes
        if (position > length) {
            finishRead()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        header = wavHeader(dataBytes)
        val left = length - position
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) min(dataSpec.length, left) else left

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val wanted = min(length.toLong(), bytesRemaining).toInt()
        val n = if (position < HEADER_BYTES) {
            val fromHeader = min(wanted.toLong(), HEADER_BYTES - position).toInt()
            System.arraycopy(header, position.toInt(), buffer, offset, fromHeader)
            fromHeader
        } else {
            readPcm(buffer, offset, wanted)
        }
        position += n
        bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    private fun readPcm(buffer: ByteArray, offset: Int, wanted: Int): Int {
        while (true) {
            val n = try {
                LibrespotPcm.read(readId, buffer, offset, wanted)
            } catch (stalled: LibrespotPcm.Stalled) {
                // The session dropped under the song, or a command went
                // missing: ask for it again from where the listener is.
                if (++recoveries > MAX_RECOVERIES) {
                    LibrespotSession.refusalFor(trackUri)?.let { throw it }
                    LibrespotSession.say(R.string.spotify_play_unreachable)
                    throw IOException("Spotify stopped sending audio for $trackUri", stalled)
                }
                start(dataOffset(position))
                continue
            }
            if (n == LibrespotPcm.NEED_ENGINE) {
                // The other player of a crossfade has the engine, and this one
                // has played out what it had: ask for the place again, which
                // waits for the engine to be free (see LibrespotPcm).
                start(dataOffset(position))
                continue
            }
            if (n >= 0) return n
            // The decoder ended a little before the stated length.
            buffer.fill(0, offset, offset + wanted)
            return wanted
        }
    }

    /** Loads the track in the engine at PCM offset [dataByte]; returns its length in ms. */
    private fun start(dataByte: Long): Long {
        LibrespotSession.ensureReady(app)
        // Asked again (a stall, or the engine taken by the other player):
        // the old read goes first, without pausing the engine for it.
        val previous = readId
        if (previous != 0L) {
            readId = 0L
            LibrespotPcm.end(previous)
        }
        val id = LibrespotPcm.begin(trackUri, dataByte)
        readId = id
        try {
            NativeBridge.loadQueue(
                uris = listOf(trackUri),
                index = 0,
                startPlaying = true,
                positionMs = LibrespotPcm.byteToMs(dataByte).toInt(),
            )
            val durationMs = LibrespotPcm.awaitStart(id, START_TIMEOUT_MS)
            // Audio came: Spotify is giving keys again. A download plays with
            // the key it kept, so it says nothing about that.
            if (!isDownloaded(trackUri)) LibrespotSession.onSongStreamed()
            return durationMs
        } catch (unavailable: LibrespotPcm.Unavailable) {
            finishRead()
            // While Spotify refuses keys, a song that can't load is the
            // refusal, not this song: stop on it rather than skip the queue.
            if (!LibrespotSession.offline) LibrespotSession.refusalFor(trackUri)?.let { throw it }
            LibrespotSession.say(
                if (LibrespotSession.offline) R.string.spotify_play_unreachable else R.string.spotify_song_not_playable,
            )
            throw com.music.bitchord.data.innertube.StreamResolver.PermanentlyUnplayableException(
                unavailable.message ?: "Spotify can't play $trackUri",
            )
        } catch (stalled: LibrespotPcm.Stalled) {
            finishRead()
            // The connection is fine while keys are refused: say the refusal.
            if (!LibrespotSession.offline) LibrespotSession.refusalFor(trackUri)?.let { throw it }
            LibrespotSession.say(R.string.spotify_play_unreachable)
            throw IOException("Spotify didn't start $trackUri", stalled)
        } catch (superseded: LibrespotPcm.Superseded) {
            // The other player took the engine before this read got going;
            // ExoPlayer asks again after its retry delay.
            finishRead()
            throw superseded
        } catch (refused: IllegalStateException) {
            // The engine's own error, as NativeBridge reports it.
            finishRead()
            throw IOException("Spotify refused to load $trackUri: ${refused.message}", refused)
        }
    }

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = WAV_HEADERS

    override fun close() {
        uri = null
        finishRead()
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    /** Lets go of the engine; pauses it when nobody else has taken it over. */
    private fun finishRead() {
        val id = readId
        readId = 0L
        if (id != 0L && LibrespotPcm.end(id)) {
            runCatching { NativeBridge.pause() }
        }
    }

    /**
     * Sends Spotify tracks here and everything else to [upstream], untouched.
     * Wraps the whole playback chain, so these bytes never reach the audio
     * cache or the stream resolver below it.
     */
    class Factory(context: Context, private val upstream: DataSource.Factory) : DataSource.Factory {
        private val app = context.applicationContext

        override fun createDataSource(): DataSource = Routing(LibrespotDataSource(app), upstream.createDataSource())
    }

    private class Routing(private val spotify: DataSource, private val inner: DataSource) : DataSource {
        private var active: DataSource = inner

        override fun addTransferListener(transferListener: TransferListener) {
            spotify.addTransferListener(transferListener)
            inner.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            active = if (spotifyUriOf(dataSpec.uri) != null) spotify else inner
            return active.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = active.read(buffer, offset, length)

        override fun getUri(): Uri? = active.uri

        override fun getResponseHeaders(): Map<String, List<String>> = active.responseHeaders

        override fun close() = active.close()
    }

    companion object {
        private const val HEADER_BYTES = 44L
        private const val START_TIMEOUT_MS = 30_000L
        private const val MAX_RECOVERIES = 3

        /** Puts WAV first among the extractors tried. */
        private val WAV_HEADERS = mapOf("Content-Type" to listOf("audio/wav"))

        /** The Spotify URI a playback URI stands for, or null for any other track. */
        fun spotifyUriOf(uri: Uri): String? {
            if (uri.scheme != "bitchord" || uri.authority == "source") return null
            return mediaIdIn(uri)?.takeIf { it.startsWith("spotify:track:") || it.startsWith("spotify:episode:") }
        }

        /** Whether [trackUri] is a download the engine plays from the phone. */
        private fun isDownloaded(trackUri: String): Boolean =
            runCatching { com.music.bitchord.download.Downloads.saved.value.containsKey(trackUri) }.getOrDefault(false)

        private fun dataOffset(wavPosition: Long): Long = (wavPosition - HEADER_BYTES).coerceAtLeast(0L)

        /** The canonical 44-byte header of a PCM WAV holding [dataBytes] of 16-bit stereo 44.1 kHz. */
        private fun wavHeader(dataBytes: Long): ByteArray {
            val data = dataBytes.coerceAtMost(0xFFFF_FFFFL - 36)
            val rate = LibrespotPcm.SAMPLE_RATE
            val channels = LibrespotPcm.CHANNELS
            val blockAlign = LibrespotPcm.BYTES_PER_FRAME
            val out = java.nio.ByteBuffer.allocate(HEADER_BYTES.toInt()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray(Charsets.US_ASCII))
            out.putInt((36 + data).toInt())
            out.put("WAVE".toByteArray(Charsets.US_ASCII))
            out.put("fmt ".toByteArray(Charsets.US_ASCII))
            out.putInt(16)
            out.putShort(1) // PCM
            out.putShort(channels.toShort())
            out.putInt(rate)
            out.putInt(rate * blockAlign)
            out.putShort(blockAlign.toShort())
            out.putShort(16)
            out.put("data".toByteArray(Charsets.US_ASCII))
            out.putInt(data.toInt())
            return out.array()
        }
    }
}
