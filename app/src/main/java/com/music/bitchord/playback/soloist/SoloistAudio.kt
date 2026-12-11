/*
 * BitChord Spot, phase S. After Square's playback/soloist/SoloistAudio.kt
 * (github.com/Lelonio/Square, GPL-3.0): the same FIFO and packets from
 * Square's libpulse (soloist/pulse/pulse.c), read the same way. Square played
 * them through an AudioTrack of its own; here they go into LibrespotPcm, the
 * buffer BitChord's own ExoPlayer reads Spotify tracks from (phase C), so
 * BitChord's queue, notification, equaliser and crossfade apply to Soloist's
 * audio as they do to librespot's.
 */
package com.music.bitchord.playback.soloist

import android.os.SystemClock
import android.util.Log
import com.music.bitchord.playback.librespot.LibrespotPcm
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Soloist's audio into BitChord's player.
 *
 * Soloist plays through our libpulse.so.0, which with SQUARE_PCM_FIFO set
 * writes packets to a FIFO this reads (see pulse.c's send()):
 *
 *     H  format: u32 rate, u32 channels, u32 encoding (1 s16, 2 float)
 *     A  interleaved PCM in that encoding
 *     P  pause    R  resume    F  flush
 *     N  a dissolve's new song first heard (never here: no dissolves are asked for)
 *     L  u32 ms of music given by Soloist and not yet read
 *
 * BitChord's player asks for one track at a time (LibrespotDataSource). Before
 * it sends Soloist a play or a seek it says what it is waiting for
 * ([expect]); Soloist answers a play or a seek by flushing its stream ('F') or
 * opening a new one ('H'), so the first music after that is the track asked
 * for, from the place asked for. That music is marked for the read
 * ([LibrespotPcm.markSoloist]) and handed to it as 16-bit stereo 44.1 kHz,
 * whatever Soloist decodes (float, other rates and channel counts are
 * converted). The read's buffer paces the reading, and the FIFO paces Soloist.
 *
 * A break with no command of ours behind it (Soloist's song ending into the
 * next one with a new stream, another device moving it) ends what this read
 * gets: see [LibrespotPcm.soloistBroke].
 *
 * Paused in BitChord, the read stops taking audio and Soloist would sit
 * blocked on a full FIFO. After [IDLE_PAUSE_MS] of that it is paused
 * properly: what is still on its way is kept here, handed over first when the
 * player takes audio again, and Soloist is then let go on from where it was.
 */
object SoloistAudio {
    private const val TAG = "SoloistAudio"

    /** A full read nobody has taken audio from for this long has its Soloist paused. */
    private const val IDLE_PAUSE_MS = 20_000L

    /** At most this much of Soloist's music is held back while it pauses (~8 s). */
    private const val STASH_LIMIT = 8 * LibrespotPcm.SAMPLE_RATE * LibrespotPcm.BYTES_PER_FRAME

    /** How long one wait for room in a read's buffer lasts. */
    private const val OFFER_WAIT_MS = 250L

    /** What a read is waiting for: [uri] from [positionMs], [durationMs] long. */
    private class Target(val readId: Long, val uri: String, val positionMs: Long, val durationMs: Long) {
        /** Whether the first music has been marked for the read. */
        var marked = false

        /** Whether any of its music has been handed over (a later break is then a break). */
        var heard = false

        /** Soloist paused here because the player stopped taking audio; see [IDLE_PAUSE_MS]. */
        var idlePaused = false

        /** When the read's buffer was first found full in the current run of it; 0 when it has room. */
        var fullSince = 0L

        /** Music held back while Soloist pauses. */
        val stash = java.io.ByteArrayOutputStream()
    }

    private val lock = Any()

    /** A play or seek sent, whose answer has not begun yet. */
    private var expected: Target? = null

    /** The read the music goes to now. */
    private var target: Target? = null

    @Volatile
    private var reader: Thread? = null

    /**
     * A play or seek for read [readId] is about to be sent to Soloist: the
     * music after Soloist's next flush or new stream is [uri] from
     * [positionMs]. Whatever plays until then is dropped.
     */
    fun expect(readId: Long, uri: String, positionMs: Long, durationMs: Long) {
        synchronized(lock) {
            expected = Target(readId, uri, positionMs, durationMs)
            target = null
        }
    }

    /** Read [readId] is done: nothing more goes to it. */
    fun release(readId: Long) {
        synchronized(lock) {
            if (expected?.readId == readId) expected = null
            if (target?.readId == readId) target = null
        }
    }

    /** Opens [fifo] afresh and starts reading it, for a Soloist about to start. */
    fun open(fifo: File) {
        // A Soloist that was just stopped closes its end a moment after the
        // next one starts; its reader is let finish rather than kept, or the
        // new Soloist writes into a FIFO nobody reads and nothing is heard.
        reader?.let { old ->
            old.join(3000)
            if (old.isAlive) old.interrupt()
        }
        if (fifo.exists()) fifo.delete()
        android.system.Os.mkfifo(fifo.path, "600".toInt(8))
        reader = thread(name = "soloist-audio") {
            try {
                DataInputStream(BufferedInputStream(FileInputStream(fifo), 1 shl 16)).use { input -> pump(input) }
            } catch (_: EOFException) {
                Log.i(TAG, "Soloist closed the stream")
            } catch (t: Throwable) {
                Log.e(TAG, "reader failed", t)
            } finally {
                synchronized(lock) {
                    target = null
                }
                reader = null
            }
        }
    }

    // ------------------------------------------------------------ the pump

    private var rate = LibrespotPcm.SAMPLE_RATE
    private var channels = LibrespotPcm.CHANNELS
    private var float = true

    /** Where the resampler is between two input frames, and the last frame it saw. */
    private var phase = 0.0
    private var lastL = 0f
    private var lastR = 0f

    private var converted = ByteArray(1 shl 16)

    private fun pump(input: DataInputStream) {
        val head = ByteArray(12)
        var bytes = ByteArray(1 shl 16)
        while (true) {
            input.readFully(head)
            check(head[0] == 'S'.code.toByte() && head[1] == 'Q'.code.toByte() &&
                head[2] == 'P'.code.toByte() && head[3] == 'C'.code.toByte()) { "lost framing" }
            val length = ByteBuffer.wrap(head, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            when (head[4].toInt().toChar()) {
                'H' -> {
                    val format = ByteArray(length).also { input.readFully(it) }
                    val b = ByteBuffer.wrap(format).order(ByteOrder.LITTLE_ENDIAN)
                    rate = b.int.takeIf { it > 0 } ?: LibrespotPcm.SAMPLE_RATE
                    channels = b.int.takeIf { it > 0 } ?: LibrespotPcm.CHANNELS
                    // 2 is float, Soloist's own; 1 (or a header without it) 16-bit.
                    float = length >= 12 && b.int == 2
                    Log.i(TAG, "stream: $rate Hz, $channels ch, ${if (float) "float" else "16-bit"}")
                    resetResampler()
                    boundary()
                }
                'F' -> {
                    resetResampler()
                    boundary()
                }
                'A' -> {
                    if (length > bytes.size) bytes = ByteArray(length)
                    input.readFully(bytes, 0, length)
                    audio(bytes, length)
                }
                'P' -> paused()
                else -> input.skipBytes(length)
            }
        }
    }

    /**
     * Soloist flushed its stream or opened a new one: the answer to a play or
     * seek sent, when one is waiting, and a break in the music otherwise.
     */
    private fun boundary() {
        val broke = synchronized(lock) {
            val waiting = expected
            val now = target
            when {
                waiting != null -> {
                    target = waiting
                    expected = null
                    null
                }
                // A play answered with a flush and then a new stream: still
                // the same answer, as no music came in between.
                now != null && !now.heard -> null
                now != null -> {
                    target = null
                    now
                }
                else -> null
            }
        }
        if (broke != null) {
            Log.i(TAG, "Soloist's music broke off under ${broke.uri}")
            LibrespotPcm.soloistBroke(broke.readId)
        }
    }

    private fun audio(bytes: ByteArray, length: Int) {
        val (current, waiting) = synchronized(lock) { target to (expected != null) }
        if (current == null) {
            // Nobody to hand it to. Waiting for an answer, it is gone through
            // as fast as it comes; otherwise at the pace it would play, rather
            // than flat out through a song nobody hears.
            if (!waiting) {
                val perSecond = rate.toLong() * channels * (if (float) 4 else 2)
                if (perSecond > 0) runCatching { Thread.sleep(length * 1000L / perSecond) }
            }
            return
        }
        val n = convert(bytes, length)
        if (n <= 0) return
        if (!current.marked) {
            current.marked = true
            if (!LibrespotPcm.markSoloist(current.readId, current.uri, current.positionMs, current.durationMs)) {
                Log.w(TAG, "read for ${current.uri} no longer waiting")
                drop(current)
                return
            }
            Log.i(TAG, "${current.uri} begins at ${current.positionMs} ms")
        }
        current.heard = true
        if (current.idlePaused) {
            hold(current, n)
            return
        }
        hand(current, converted, 0, n)
    }

    /** [current]'s audio into its read, waiting for room; pauses Soloist when the player stops taking it. */
    private fun hand(current: Target, data: ByteArray, from: Int, size: Int) {
        var at = from
        val end = from + size
        while (at < end) {
            if (synchronized(lock) { target !== current }) return
            val n = LibrespotPcm.offerSoloist(current.readId, data, at, end - at, OFFER_WAIT_MS)
            if (n < 0) {
                drop(current)
                return
            }
            at += n
            val now = SystemClock.elapsedRealtime()
            if (n > 0) {
                current.fullSince = 0L
                continue
            }
            if (current.fullSince == 0L) current.fullSince = now
            if (now - current.fullSince > IDLE_PAUSE_MS) {
                Log.i(TAG, "player not taking audio: pausing Soloist")
                current.idlePaused = true
                current.stash.write(data, at, end - at)
                SoloistEngine.pause()
                return
            }
        }
    }

    /** While Soloist pauses, its music still on the way is kept. */
    private fun hold(current: Target, n: Int) {
        current.stash.write(converted, 0, n)
        // Soloist did not stop: held no further, the read is waited on again.
        if (current.stash.size() > STASH_LIMIT) release(current)
    }

    /** Soloist's stream corked. After an idle pause, the music held back goes first, then Soloist goes on. */
    private fun paused() {
        val current = synchronized(lock) { target } ?: return
        if (current.idlePaused) release(current)
    }

    /**
     * Hands [current] what was held back, as its player takes it again, then
     * lets Soloist go on. Blocks the reader meanwhile: Soloist is paused, so
     * nothing waits behind it.
     */
    private fun release(current: Target) {
        val held = current.stash.toByteArray()
        current.stash.reset()
        current.idlePaused = false
        current.fullSince = 0L
        var at = 0
        while (at < held.size) {
            if (synchronized(lock) { target !== current }) return
            val n = LibrespotPcm.offerSoloist(current.readId, held, at, held.size - at, OFFER_WAIT_MS)
            if (n < 0) {
                drop(current)
                return
            }
            at += n
        }
        if (synchronized(lock) { target === current }) {
            Log.i(TAG, "player taking audio again: Soloist goes on")
            SoloistEngine.resume()
        }
    }

    private fun drop(current: Target) {
        synchronized(lock) {
            if (target === current) target = null
        }
    }

    // ---------------------------------------------------------- conversion

    private fun resetResampler() {
        phase = 0.0
        lastL = 0f
        lastR = 0f
    }

    /**
     * Soloist's [length] bytes in [bytes] as 16-bit stereo 44.1 kHz in
     * [converted]; returns how many bytes that is. Spotify's music is 44.1
     * kHz, so the resampler (linear) is only a net.
     */
    private fun convert(bytes: ByteArray, length: Int): Int {
        val sampleBytes = if (float) 4 else 2
        val frameBytes = sampleBytes * channels
        val frames = length / frameBytes
        if (frames <= 0) return 0
        val input = ByteBuffer.wrap(bytes, 0, frames * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
        fun sample(frame: Int, channel: Int): Float {
            val at = frame * frameBytes + channel * sampleBytes
            return if (float) input.getFloat(at) else input.getShort(at) / 32768f
        }
        fun left(frame: Int) = sample(frame, 0)
        fun right(frame: Int) = if (channels >= 2) sample(frame, 1) else sample(frame, 0)

        val outRate = LibrespotPcm.SAMPLE_RATE
        val maxOut = if (rate == outRate) frames else (frames.toLong() * outRate / rate + 2).toInt()
        val need = maxOut * LibrespotPcm.BYTES_PER_FRAME
        if (converted.size < need) converted = ByteArray(need)
        val out = ByteBuffer.wrap(converted).order(ByteOrder.LITTLE_ENDIAN)
        var written = 0
        if (rate == outRate) {
            for (f in 0 until frames) {
                out.putShort(written, pcm16(left(f)))
                out.putShort(written + 2, pcm16(right(f)))
                written += 4
            }
            return written
        }
        // Linear between frames; frame -1 is the last one of the packet before.
        val step = rate.toDouble() / outRate
        var t = phase
        while (t < frames - 1) {
            val i = kotlin.math.floor(t).toInt()
            val frac = (t - i).toFloat()
            val l0 = if (i < 0) lastL else left(i)
            val r0 = if (i < 0) lastR else right(i)
            val l1 = left(i + 1)
            val r1 = right(i + 1)
            out.putShort(written, pcm16(l0 + (l1 - l0) * frac))
            out.putShort(written + 2, pcm16(r0 + (r1 - r0) * frac))
            written += 4
            t += step
        }
        lastL = left(frames - 1)
        lastR = right(frames - 1)
        phase = t - frames
        return written
    }

    private fun pcm16(value: Float): Short = (value * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
}
