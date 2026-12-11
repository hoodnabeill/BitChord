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
 * threads reading Spotify tracks.
 *
 * The native sink (`native/src/sink.rs`) calls [write] with interleaved
 * little-endian 16-bit stereo PCM at 44.1 kHz, and [mark] before the first
 * packet of each track start or seek, saying which track and where. A reader
 * asks for a track from a byte offset ([begin]); only packets after a [mark]
 * for that track at about that place are kept, lined up to the exact byte it
 * asked for, and everything else is dropped. Each read has its own bounded
 * buffer: a full one blocks [write], which is what paces the decoder to
 * ExoPlayer's reading, the way an AudioTrack paced it in Square.
 *
 * There is one decoder and there can be two readers: BitChord's crossfade and
 * Automix play the incoming track on a second ExoPlayer while the outgoing one
 * finishes (see `CrossfadeController`). So the engine belongs to one read at a
 * time, the [owner], and a new read waits a little ([HANDOVER_WAIT_MS]) for
 * the owner to be done with it: to have its whole song in hand, or to have
 * stopped taking audio because its player has buffered all it wants. A read
 * that loses the engine keeps what it has buffered and plays it out; if its
 * player then wants more, [read] answers [NEED_ENGINE] and the reader asks for
 * its place again, which waits for the engine the same way.
 *
 * Offsets here are into the track's PCM, not into the WAV stream around it:
 * byte 0 is the first sample of the song.
 *
 * [start], [stop], [mark], [write] and [writeVoice] are called from native
 * code by name and signature; keep them in step with `native/src/sink.rs`.
 *
 * Phase S: Spotify's Soloist (see `playback/soloist/`) is a second decoder
 * that feeds the same reads. A read is begun for one of the two ([begin]'s
 * `soloist`), and only that one's audio lands in it: librespot's calls skip a
 * Soloist read, and Soloist's PCM comes through [markSoloist] and
 * [offerSoloist], which name the read they are for.
 */
@Keep
object LibrespotPcm {

    const val SAMPLE_RATE = 44_100
    const val CHANNELS = 2
    const val BYTES_PER_FRAME = 2 * CHANNELS

    /**
     * What [read] answers when a read has played out what it buffered and the
     * engine is decoding for another one: the reader asks for its place again.
     */
    const val NEED_ENGINE = -2

    /** About twelve seconds of audio per read: room enough that the decoder never waits on a reader that is keeping up. */
    private const val CAPACITY = 2 * 1024 * 1024

    /** How far a mark may land from the asked-for place and still be the answer to it. */
    private const val TOLERANCE_BYTES = 3L * SAMPLE_RATE * BYTES_PER_FRAME

    /** Silence after a song's last packet, when the decoder ran a little short of its stated length. */
    private const val NEAR_END_BYTES = 4L * SAMPLE_RATE * BYTES_PER_FRAME

    /** How long a song that is nearly done may go quiet before it counts as finished. */
    private const val END_QUIET_MS = 1_500L

    /** How long a song may go quiet anywhere else before the reader asks for it again. */
    private const val STALL_MS = 10_000L

    /** How long a new read waits for the engine while the read that has it still needs it. */
    private const val HANDOVER_WAIT_MS = 6_000L

    /** A read whose player has taken none of its buffered audio for this long does not need the engine now. */
    private const val IDLE_MS = 750L

    private const val NOTHING_YET = Int.MIN_VALUE

    /** The reader was closed under itself; its load has been abandoned. */
    class Superseded : IOException("another Spotify read took over the engine")

    /** No audio arrived for too long; the reader should ask the engine again. */
    class Stalled : IOException("Spotify stopped sending audio")

    /** Spotify says this track can't be played here. */
    class Unavailable(uri: String) : IOException("Spotify can't play $uri")

    /** One reader's request: a track from a place, and the audio kept for it. */
    private class Read(val id: Long, val uri: String, val wantByte: Long, now: Long, val soloist: Boolean) {
        val ring = ByteArray(CAPACITY)
        var head = 0
        var count = 0

        /** Whether packets are being kept: a mark answering this read has arrived. */
        var accepting = false

        /** The offset the next kept byte will have. */
        var cursor = wantByte

        /** Incoming bytes still to drop to reach [cursor]. */
        var skip = 0L

        /** Zeros owed to the reader ahead of the buffer: the decoder landed a little after the asked-for place. */
        var pendingZeros = 0L

        /** The song's length as the player knows it, once a mark has been accepted; -1 before. */
        var durationMs = -1L

        /** The song's PCM length in bytes, from [durationMs]. */
        var expectedBytes = Long.MAX_VALUE

        var ended = false
        var failure: IOException? = null

        /** When the decoder last handed this read anything. */
        var lastProgressAt = now

        /** When this read's player last asked for audio. */
        var lastTakenAt = now

        /** The engine has nothing left to do for this read: every byte of its song is here, or the song is over. */
        val decoded: Boolean get() = ended || failure != null || (accepting && cursor >= expectedBytes)

        /** Audio is waiting and nobody has taken any for a while: its player has buffered all it wants for now. */
        fun idle(now: Long): Boolean = count > 0 && now - lastTakenAt > IDLE_MS
    }

    private val lock = Object()
    private val reads = HashMap<Long, Read>()

    /** The read the engine is decoding for; null when nobody is. */
    private var owner: Read? = null

    private var tokens = 0L

    /** Reads in [begin] waiting for the engine. */
    private var waiting = 0

    /** Bytes the native side hands over, copied out of its short-lived direct buffer. */
    private var scratch = ByteArray(16 * 1024)

    fun msToByte(ms: Long): Long = ms * SAMPLE_RATE / 1000 * BYTES_PER_FRAME

    fun byteToMs(byte: Long): Long = byte / BYTES_PER_FRAME * 1000 / SAMPLE_RATE

    /** A song's PCM length in bytes, whole frames only. */
    fun dataBytesFor(durationMs: Long): Long = msToByte(durationMs.coerceAtLeast(0))

    /**
     * Starts a read of [uri] from PCM offset [fromByte] and gives it the
     * engine, once the read that has it is done with it or after
     * [HANDOVER_WAIT_MS]. The caller then asks the engine to load the track at
     * that place.
     *
     * @return the read's id, for every later call
     */
    fun begin(uri: String, fromByte: Long, soloist: Boolean = false): Long {
        synchronized(lock) {
            val read = Read(++tokens, uri, fromByte.coerceAtLeast(0), SystemClock.elapsedRealtime(), soloist)
            reads[read.id] = read
            try {
                awaitEngine()
            } catch (e: IOException) {
                reads.remove(read.id)
                lock.notifyAll()
                throw e
            }
            owner = read
            val now = SystemClock.elapsedRealtime()
            read.lastProgressAt = now
            read.lastTakenAt = now
            lock.notifyAll()
            return read.id
        }
    }

    /** Under [lock]. Waits, a little, for the read that has the engine to be done with it. */
    private fun awaitEngine() {
        val deadline = SystemClock.elapsedRealtime() + HANDOVER_WAIT_MS
        waiting++
        try {
            while (true) {
                val current = owner ?: return
                val now = SystemClock.elapsedRealtime()
                if (current.decoded || current.idle(now)) return
                val left = deadline - now
                if (left <= 0) return
                waitOn(min(left, 100L))
            }
        } finally {
            waiting--
        }
    }

    /**
     * Waits for the engine to answer read [id]: the track's length in ms.
     *
     * @throws Superseded if the read lost the engine meanwhile
     * @throws Unavailable if Spotify refused the track
     * @throws Stalled if nothing came within [timeoutMs]
     */
    fun awaitStart(id: Long, timeoutMs: Long): Long = synchronized(lock) {
        val read = reads[id] ?: throw Superseded()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var started = false
        while (!started) {
            read.failure?.let { throw it }
            if (read.accepting) {
                started = true
            } else {
                if (owner !== read || reads[id] !== read) throw Superseded()
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) throw Stalled()
                waitOn(min(left, 250L))
            }
        }
        read.durationMs
    }

    /**
     * Reads PCM for read [id] into [dst], blocking until there is some.
     *
     * @return the number of bytes read; -1 when the song has ended short of
     *   its stated length (the reader fills the rest with silence); or
     *   [NEED_ENGINE] when this read has played out what it had and the engine
     *   is decoding for another one
     */
    fun read(id: Long, dst: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
        val read = reads[id] ?: throw Superseded()
        var result = NOTHING_YET
        while (result == NOTHING_YET) {
            if (reads[id] !== read) throw Superseded()
            read.failure?.let { throw it }
            val now = SystemClock.elapsedRealtime()
            read.lastTakenAt = now
            val quiet = now - read.lastProgressAt
            if (read.pendingZeros > 0) {
                val n = min(length.toLong(), read.pendingZeros).toInt()
                dst.fill(0, offset, offset + n)
                read.pendingZeros -= n
                result = n
            } else if (read.count > 0) {
                val n = min(length, read.count)
                val first = min(n, CAPACITY - read.head)
                System.arraycopy(read.ring, read.head, dst, offset, first)
                if (n > first) System.arraycopy(read.ring, 0, dst, offset + first, n - first)
                read.head = (read.head + n) % CAPACITY
                read.count -= n
                lock.notifyAll()
                result = n
            } else if (read.accepting && (read.ended || read.cursor >= read.expectedBytes)) {
                result = -1
            } else if (owner !== read) {
                result = NEED_ENGINE
            } else if (read.accepting && read.cursor >= read.expectedBytes - NEAR_END_BYTES && quiet > END_QUIET_MS) {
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
     * Ends read [id]. True if it had the engine and nobody is waiting for it,
     * in which case the engine has nobody to decode for and the caller pauses it.
     */
    fun end(id: Long): Boolean {
        synchronized(lock) {
            val read = reads.remove(id) ?: return false
            lock.notifyAll()
            if (owner !== read) return false
            owner = null
            return waiting == 0
        }
    }

    /** An engine event, from the event pump's thread; see [LibrespotEngine]. */
    fun onEngineEvent(type: String, uri: String) {
        synchronized(lock) {
            val read = owner ?: return
            if (read.soloist || uri != read.uri) return
            when (type) {
                // Only near the end: a late event about the previous play of
                // this same song (repeat, a seek back from its end) must not
                // end the one just begun.
                "end_of_track" -> if (read.accepting && read.cursor >= read.expectedBytes - NEAR_END_BYTES) {
                    read.ended = true
                    lock.notifyAll()
                }
                "unavailable" -> if (!read.accepting) {
                    read.failure = Unavailable(uri)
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
            val read = owner ?: return
            if (read.soloist) return
            markRead(read, uri, positionMs, durationMsOfTrack)
        }
    }

    /** Under [lock]. [mark] for [read]. */
    private fun markRead(read: Read, uri: String, positionMs: Long, durationMsOfTrack: Long) {
        run {
            val markByte = msToByte(positionMs)
            if (!read.accepting) {
                if (uri != read.uri) return
                val diff = read.wantByte - markByte
                if (abs(diff) > TOLERANCE_BYTES) return
                read.accepting = true
                read.durationMs = durationMsOfTrack
                read.expectedBytes = dataBytesFor(durationMsOfTrack)
                if (diff >= 0) {
                    read.skip = diff
                    read.cursor = read.wantByte
                } else {
                    read.pendingZeros = -diff
                    read.cursor = markByte
                }
                read.lastProgressAt = SystemClock.elapsedRealtime()
                lock.notifyAll()
                return
            }
            // A second mark mid-read: a command older than this read landing
            // late. The same song further back is caught up by dropping; any
            // other jump stops the read here, and the reader's stall recovery
            // asks for its place again.
            if (uri == read.uri && markByte <= read.cursor && read.cursor - markByte <= TOLERANCE_BYTES * 4) {
                read.skip = read.cursor - markByte
            } else {
                read.accepting = false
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

    /** Under [lock]. False when the engine is decoding for nobody at all. */
    private fun append(bytes: ByteArray, size: Int): Boolean {
        val read = owner ?: return false
        // Soloist decodes for this read: librespot has nothing to give it.
        if (read.soloist) return false
        if (!read.accepting) return true
        var at = 0
        if (read.skip > 0) {
            val dropped = min(read.skip, size.toLong()).toInt()
            read.skip -= dropped
            at += dropped
        }
        while (at < size) {
            // The engine went to another read, or this one stopped keeping.
            if (owner !== read || !read.accepting) return true
            // Past the song's stated length: the reader stops there.
            val room = read.expectedBytes - read.cursor
            if (room <= 0) return true
            val space = CAPACITY - read.count
            if (space == 0) {
                try {
                    lock.wait(200L)
                } catch (_: InterruptedException) {
                    return true
                }
                continue
            }
            val n = min(min(space, size - at).toLong(), room).toInt()
            val tail = (read.head + read.count) % CAPACITY
            val first = min(n, CAPACITY - tail)
            System.arraycopy(bytes, at, read.ring, tail, first)
            if (n > first) System.arraycopy(bytes, at + first, read.ring, 0, n - first)
            read.count += n
            at += n
            read.cursor += n
            read.lastProgressAt = SystemClock.elapsedRealtime()
            lock.notifyAll()
        }
        return true
    }

    // ---- Called by Soloist's audio reader (playback/soloist/SoloistAudio) ---

    /** Whether read [id] is the one the decoders work for, and is Soloist's. */
    fun isSoloistOwner(id: Long): Boolean = synchronized(lock) { owner?.let { it.id == id && it.soloist } == true }

    /**
     * [mark] for Soloist: the PCM [offerSoloist] hands over next for read [id]
     * is [uri] from [positionMs]. False when [id] is no longer the read
     * Soloist decodes for, or the mark is not the answer to it.
     */
    fun markSoloist(id: Long, uri: String, positionMs: Long, durationMsOfTrack: Long): Boolean {
        synchronized(lock) {
            val read = owner?.takeIf { it.id == id && it.soloist } ?: return false
            markRead(read, uri, positionMs, durationMsOfTrack)
            return read.accepting
        }
    }

    /**
     * Soloist's 16-bit stereo 44.1 kHz PCM for read [id]: as much of
     * [bytes] (from [from], [size] long) as fits, waiting up to [waitMs] for
     * room. Bytes before the asked-for place or past the song's end count as
     * taken (they are dropped).
     *
     * @return how many bytes were taken, or -1 when [id] is no longer the read
     *   Soloist decodes for (or stopped keeping audio): the caller drops the rest
     */
    fun offerSoloist(id: Long, bytes: ByteArray, from: Int, size: Int, waitMs: Long): Int {
        synchronized(lock) {
            val deadline = SystemClock.elapsedRealtime() + waitMs
            var at = from
            val end = from + size
            while (at < end) {
                val read = owner?.takeIf { it.id == id && it.soloist && it.accepting } ?: return -1
                if (read.skip > 0) {
                    val dropped = min(read.skip, (end - at).toLong()).toInt()
                    read.skip -= dropped
                    at += dropped
                    continue
                }
                val room = read.expectedBytes - read.cursor
                if (room <= 0) return end - from
                val space = CAPACITY - read.count
                if (space == 0) {
                    val left = deadline - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    try {
                        lock.wait(min(left, 200L))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return -1
                    }
                    continue
                }
                val n = min(min(space, end - at).toLong(), room).toInt()
                val tail = (read.head + read.count) % CAPACITY
                val first = min(n, CAPACITY - tail)
                System.arraycopy(bytes, at, read.ring, tail, first)
                if (n > first) System.arraycopy(bytes, at + first, read.ring, 0, n - first)
                read.count += n
                at += n
                read.cursor += n
                read.lastProgressAt = SystemClock.elapsedRealtime()
                lock.notifyAll()
            }
            return at - from
        }
    }

    /**
     * Soloist's music broke off under read [id] with no command of ours
     * behind it (a flush or a new stream: its song ended into another, or
     * something else moved it). Near the song's end the song is over, and the
     * rest is silence; anywhere else the reader asks for its place again.
     */
    fun soloistBroke(id: Long) {
        synchronized(lock) {
            val read = owner?.takeIf { it.id == id && it.soloist && it.accepting } ?: return
            if (read.cursor >= read.expectedBytes - NEAR_END_BYTES) {
                read.ended = true
            } else {
                read.failure = Stalled()
            }
            lock.notifyAll()
        }
    }

    /** Soloist refused or never started read [id]'s song: its start gives up now rather than waiting out the timeout. */
    fun soloistFailed(id: Long, error: IOException) {
        synchronized(lock) {
            val read = reads[id] ?: return
            if (read.accepting) return
            read.failure = error
            lock.notifyAll()
        }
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
