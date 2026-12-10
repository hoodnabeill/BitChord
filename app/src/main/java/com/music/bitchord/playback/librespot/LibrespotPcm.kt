/*
 * BitChord Spot. Replaces Square's AudioOutput (an AudioTrack) as the object
 * the native sink writes to (github.com/Lelonio/Square, GPL-3.0): the PCM goes
 * to BitChord's own ExoPlayer instead, through [LibrespotDataSource].
 */
package com.music.bitchord.playback.librespot

import android.os.SystemClock
import androidx.annotation.Keep
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.min

/**
 * The hand-over between librespot's player thread and the ExoPlayer loader
 * thread reading a Spotify track.
 *
 * The native sink (`native/src/sink.rs`) calls [write] with interleaved
 * little-endian 16-bit stereo PCM at 44.1 kHz, and [mark] before the first
 * packet of each track start or seek, saying which track and where. One
 * reader at a time asks for a track from a byte offset ([begin]); only
 * packets after a [mark] for that track at about that place are kept, lined
 * up to the exact byte it asked for, and everything else is dropped. The
 * buffer is bounded: a full one blocks [write], which is what paces the
 * decoder to ExoPlayer's reading, the way an AudioTrack paced it in Square.
 *
 * Offsets here are into the track's PCM, not into the WAV stream around it:
 * byte 0 is the first sample of the song.
 *
 * [start], [stop], [mark], [write] and [writeVoice] are called from native
 * code by name and signature; keep them in step with `native/src/sink.rs`.
 */
@Keep
object LibrespotPcm {

    const val SAMPLE_RATE = 44_100
    const val CHANNELS = 2
    const val BYTES_PER_FRAME = 2 * CHANNELS

    /** About twelve seconds of audio: room enough that the decoder never waits on a reader that is keeping up. */
    private const val CAPACITY = 2 * 1024 * 1024

    /** How far a mark may land from the asked-for place and still be the answer to it. */
    private const val TOLERANCE_BYTES = 3L * SAMPLE_RATE * BYTES_PER_FRAME

    /** Silence after a song's last packet, when the decoder ran a little short of its stated length. */
    private const val NEAR_END_BYTES = 4L * SAMPLE_RATE * BYTES_PER_FRAME

    /** How long a song that is nearly done may go quiet before it counts as finished. */
    private const val END_QUIET_MS = 1_500L

    /** How long a song may go quiet anywhere else before the reader asks for it again. */
    private const val STALL_MS = 10_000L

    private const val NOTHING_YET = Int.MIN_VALUE

    /** The reader was replaced by a newer one; its load has been abandoned. */
    class Superseded : IOException("another Spotify read took over the engine")

    /** No audio arrived for too long; the reader should ask the engine again. */
    class Stalled : IOException("Spotify stopped sending audio")

    /** Spotify says this track can't be played here. */
    class Unavailable(uri: String) : IOException("Spotify can't play $uri")

    private val lock = Object()
    private val ring = ByteArray(CAPACITY)
    private var head = 0
    private var count = 0

    private var tokens = 0L

    /** The reader's id; 0 when nobody is reading. */
    private var token = 0L
    private var wantUri: String? = null

    /** The offset the reader asked for. */
    private var wantByte = 0L

    /** Whether packets are being kept: a mark answering the reader has arrived. */
    private var accepting = false

    /** The offset the next kept byte will have. */
    private var cursor = 0L

    /** Incoming bytes still to drop to reach [cursor]. */
    private var skip = 0L

    /** Zeros owed to the reader ahead of the buffer: the decoder landed a little after the asked-for place. */
    private var pendingZeros = 0L

    /** The song's length as the player knows it, once a mark has been accepted; -1 before. */
    private var durationMs = -1L

    /** The song's PCM length in bytes, from [durationMs]. */
    private var expectedBytes = Long.MAX_VALUE

    private var ended = false
    private var failure: IOException? = null
    private var lastProgressAt = 0L

    /** Bytes the native side hands over, copied out of its short-lived direct buffer. */
    private var scratch = ByteArray(16 * 1024)

    fun msToByte(ms: Long): Long = ms * SAMPLE_RATE / 1000 * BYTES_PER_FRAME

    fun byteToMs(byte: Long): Long = byte / BYTES_PER_FRAME * 1000 / SAMPLE_RATE

    /** A song's PCM length in bytes, whole frames only. */
    fun dataBytesFor(durationMs: Long): Long = msToByte(durationMs.coerceAtLeast(0))

    /**
     * Starts a read of [uri] from PCM offset [fromByte], replacing any other.
     * The caller then asks the engine to load the track at that place.
     *
     * @return the read's id, for every later call
     */
    fun begin(uri: String, fromByte: Long): Long = synchronized(lock) {
        token = ++tokens
        wantUri = uri
        wantByte = fromByte.coerceAtLeast(0)
        accepting = false
        head = 0
        count = 0
        cursor = wantByte
        skip = 0
        pendingZeros = 0
        durationMs = -1
        expectedBytes = Long.MAX_VALUE
        ended = false
        failure = null
        lastProgressAt = SystemClock.elapsedRealtime()
        lock.notifyAll()
        token
    }

    /**
     * Waits for the engine to answer read [id]: the track's length in ms.
     *
     * @throws Superseded if another read began meanwhile
     * @throws Unavailable if Spotify refused the track
     * @throws Stalled if nothing came within [timeoutMs]
     */
    fun awaitStart(id: Long, timeoutMs: Long): Long = synchronized(lock) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var started = false
        while (!started) {
            if (id != token) throw Superseded()
            failure?.let { throw it }
            if (accepting) {
                started = true
            } else {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) throw Stalled()
                waitOn(min(left, 250L))
            }
        }
        durationMs
    }

    /**
     * Reads PCM for read [id] into [dst], blocking until there is some.
     *
     * @return the number of bytes read, or -1 when the song has ended short of
     *   its stated length (the reader fills the rest with silence)
     */
    fun read(id: Long, dst: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
        var result = NOTHING_YET
        while (result == NOTHING_YET) {
            if (id != token) throw Superseded()
            failure?.let { throw it }
            val quiet = SystemClock.elapsedRealtime() - lastProgressAt
            if (pendingZeros > 0) {
                val n = min(length.toLong(), pendingZeros).toInt()
                dst.fill(0, offset, offset + n)
                pendingZeros -= n
                result = n
            } else if (count > 0) {
                val n = min(length, count)
                val first = min(n, CAPACITY - head)
                System.arraycopy(ring, head, dst, offset, first)
                if (n > first) System.arraycopy(ring, 0, dst, offset + first, n - first)
                head = (head + n) % CAPACITY
                count -= n
                lock.notifyAll()
                result = n
            } else if (accepting && (ended || (cursor >= expectedBytes - NEAR_END_BYTES && quiet > END_QUIET_MS))) {
                result = -1
            } else if (quiet > STALL_MS) {
                throw Stalled()
            } else {
                waitOn(100L)
            }
        }
        result
    }

    /**
     * Ends read [id]. True if it was the current one, in which case the engine
     * has nobody to decode for and the caller pauses it.
     */
    fun end(id: Long): Boolean = synchronized(lock) {
        if (id != token) return false
        token = 0
        wantUri = null
        accepting = false
        head = 0
        count = 0
        lock.notifyAll()
        true
    }

    /** An engine event, from the event pump's thread; see [LibrespotEngine]. */
    fun onEngineEvent(type: String, uri: String) {
        synchronized(lock) {
            if (token == 0L || uri != wantUri) return
            when (type) {
                // Only near the end: a late event about the previous play of
                // this same song (repeat, a seek back from its end) must not
                // end the one just begun.
                "end_of_track" -> if (accepting && cursor >= expectedBytes - NEAR_END_BYTES) {
                    ended = true
                    lock.notifyAll()
                }
                "unavailable" -> if (!accepting) {
                    failure = Unavailable(uri)
                    lock.notifyAll()
                }
            }
        }
    }

    // ---- Called from native code (native/src/sink.rs) ----------------------

    @Keep
    fun start() = Unit

    @Keep
    fun stop() = Unit

    /** What the packets after this one are: [uri] from [positionMs], [durationMsOfTrack] long. */
    @Keep
    fun mark(uri: String, positionMs: Long, durationMsOfTrack: Long) {
        synchronized(lock) {
            if (token == 0L) return
            val markByte = msToByte(positionMs)
            if (!accepting) {
                if (uri != wantUri) return
                val diff = wantByte - markByte
                if (abs(diff) > TOLERANCE_BYTES) return
                accepting = true
                durationMs = durationMsOfTrack
                expectedBytes = dataBytesFor(durationMsOfTrack)
                if (diff >= 0) {
                    skip = diff
                    cursor = wantByte
                } else {
                    pendingZeros = -diff
                    cursor = markByte
                }
                lastProgressAt = SystemClock.elapsedRealtime()
                lock.notifyAll()
                return
            }
            // A second mark mid-read: a command older than this read landing
            // late. The same song further back is caught up by dropping; any
            // other jump stops the read here, and the reader's stall recovery
            // asks for its place again.
            if (uri == wantUri && markByte <= cursor && cursor - markByte <= TOLERANCE_BYTES * 4) {
                skip = cursor - markByte
            } else {
                accepting = false
            }
        }
    }

    @Keep
    fun write(buffer: ByteBuffer, size: Int, rate: Int, channels: Int) {
        if (size <= 0) return
        if (scratch.size < size) scratch = ByteArray(size)
        buffer.rewind()
        buffer.get(scratch, 0, size)
        val kept = synchronized(lock) { append(scratch, size) }
        // Nobody reading: let the decoder run no faster than the music would
        // have, rather than flat out through a song nobody hears.
        if (!kept) {
            val frames = size / BYTES_PER_FRAME
            runCatching { Thread.sleep(frames * 1000L / SAMPLE_RATE) }
        }
    }

    /** Square's DJ voice; BitChord Spot has no DJ, so it is ordinary audio. */
    @Keep
    fun writeVoice(buffer: ByteBuffer, size: Int, rate: Int, channels: Int) =
        write(buffer, size, rate, channels)

    /** Under [lock]. False when nobody is reading at all. */
    private fun append(bytes: ByteArray, size: Int): Boolean {
        val id = token
        if (id == 0L) return false
        if (!accepting) return true
        var at = 0
        if (skip > 0) {
            val dropped = min(skip, size.toLong()).toInt()
            skip -= dropped
            at += dropped
        }
        while (at < size) {
            if (token != id || !accepting) return true
            // Past the song's stated length: the reader stops there.
            val room = expectedBytes - cursor
            if (room <= 0) return true
            val space = CAPACITY - count
            if (space == 0) {
                try {
                    lock.wait(200L)
                } catch (_: InterruptedException) {
                    return true
                }
                continue
            }
            val n = min(min(space, size - at).toLong(), room).toInt()
            val tail = (head + count) % CAPACITY
            val first = min(n, CAPACITY - tail)
            System.arraycopy(bytes, at, ring, tail, first)
            if (n > first) System.arraycopy(bytes, at + first, ring, 0, n - first)
            count += n
            at += n
            cursor += n
            lastProgressAt = SystemClock.elapsedRealtime()
            lock.notifyAll()
        }
        return true
    }

    /** Under [lock]. */
    private fun waitOn(ms: Long) {
        try {
            lock.wait(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("interrupted waiting for Spotify audio")
        }
    }
}
