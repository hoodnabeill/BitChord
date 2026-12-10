/*
 * Ported from Square (github.com/Lelonio/Square), GPL-3.0, file
 * app/src/main/java/dev/lelonio/square/playback/AudioOutput.kt.
 *
 * Kept: the AudioTrack, its sizing, the fades and the gate that drops the old
 * track's packets during a change. Left out: Square's time stretcher (Bungee),
 * reverb, karaoke, its own equaliser and the Soloist float path. BitChord's
 * equaliser and crossfade come back on this output when playback is wired to
 * the engine; nothing calls this class yet.
 */
package com.music.bitchord.playback.librespot

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * PCM output for the native engine.
 *
 * The Rust sink (`native/src/sink.rs`) calls [write] from librespot's playback
 * thread with interleaved little-endian 16-bit samples. Writes block, which is
 * deliberate: the track's own buffer is the only queue in the pipeline, and
 * blocking on it is what paces the decoder.
 *
 * [start], [stop], [write] and [writeVoice] are called from native code by name
 * and signature; keep them in step with `native/src/sink.rs`.
 */
class LibrespotAudioOutput {

    private var track: AudioTrack? = null
    private var configuredSampleRate = 0
    private var configuredChannels = 0

    private var writtenFrames = 0L
    private var lastPlaybackHead = 0L
    private var playbackHeadWraps = 0L

    @Volatile
    private var bufferGeneration = 0L

    /** Where the fade currently is, so a new ramp starts from it. */
    @Volatile
    private var currentGain = 1f

    /** How far another app has asked this output to step back: 1 for not at all. */
    @Volatile
    private var duckFactor = 1f

    /** Whether the sink has been told to play; [start] can arrive before the track exists. */
    @Volatile
    private var playing = false

    /** Paused by the player while the sink stays open; see [setPlaybackActive]. */
    @Volatile
    private var held = false

    /**
     * Drops incoming PCM instead of writing it, while a track change is in
     * flight: librespot keeps pushing the old track's packets until the load
     * takes effect, and they would play at full level once the fade-in starts.
     */
    @Volatile
    private var discarding = false

    /** Which fade is the current one; a ramp stops as soon as a later one is asked for. */
    private val fadeGeneration = AtomicLong(0)

    /** Runs fade-ins off the caller's thread. Fade-outs block on purpose. */
    private val fadeExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "LibrespotFade").apply { isDaemon = true }
    }

    /** Lowers the output under another app's sound, or brings it back. */
    fun duck(factor: Float) {
        val wanted = factor.coerceIn(0f, 1f)
        if (wanted == duckFactor) return
        duckFactor = wanted
        val output = synchronized(this) { track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED } } ?: return
        runCatching { output.setVolume(currentGain * wanted) }
    }

    /** Called by the sink when playback begins. */
    @Suppress("unused")
    fun start() {
        synchronized(this) {
            val generation = fadeGeneration.incrementAndGet()
            discarding = false
            playing = true
            held = false
            val output = track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED } ?: return
            runCatching {
                output.setVolume(0f)
                currentGain = 0f
                output.play()
            }
            fadeExecutor.execute { ramp(output, 1f, FADE_IN_MS, generation) }
        }
    }

    /**
     * Called by the sink when playback stops; fades out on the caller's thread,
     * then drops anything still buffered.
     */
    @Suppress("unused")
    fun stop() {
        val (output, generation) = synchronized(this) {
            playing = false
            track to fadeGeneration.incrementAndGet()
        }
        if (output != null && !held && output.playState == AudioTrack.PLAYSTATE_PLAYING) {
            ramp(output, 0f, FADE_OUT_MS, generation)
        }
        synchronized(this) {
            if (generation != fadeGeneration.get() || output !== track) return
            discarding = false
            if (output != null) flushBuffered(output, resume = false)
        }
    }

    /**
     * Called by the player on pause and on resume: librespot keeps the sink open
     * across a pause, so [start] and [stop] do not run then.
     */
    fun setPlaybackActive(active: Boolean) {
        synchronized(this) {
            val resumed = active && held
            held = !active
            val output = track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
            if (resumed) {
                val generation = fadeGeneration.incrementAndGet()
                if (output != null && !discarding) {
                    fadeExecutor.execute { ramp(output, 1f, FADE_IN_MS, generation) }
                }
            }
            output?.runCatching {
                if (active && playState != AudioTrack.PLAYSTATE_PLAYING) play()
                if (!active && playState == AudioTrack.PLAYSTATE_PLAYING) pause()
            }
        }
    }

    /** Fades out, closes the gate, then runs [action]: for loading a different track. */
    fun fadeOutThen(action: () -> Unit) {
        fadeOutThen(SKIP_FADE_OUT_MS, action)
    }

    fun fadeOutThen(durationMs: Long, action: () -> Unit) {
        val output = synchronized(this) {
            track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        }
        if (output == null) {
            action()
            return
        }
        val generation = fadeGeneration.incrementAndGet()
        fadeExecutor.execute {
            ramp(output, 0f, durationMs, generation)
            synchronized(this) {
                if (generation == fadeGeneration.get() && output === track) {
                    discarding = true
                    flushBuffered(output, resume = !held)
                }
            }
            action()
        }
    }

    /** Brings the level back up after a load. */
    fun fadeIn() {
        val output = synchronized(this) {
            track?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        } ?: return
        val generation = fadeGeneration.incrementAndGet()
        fadeExecutor.execute {
            synchronized(this) {
                if (generation != fadeGeneration.get() || output !== track) return@execute
                flushBuffered(output, resume = !held)
                discarding = false
            }
            ramp(output, 1f, FADE_IN_MS, generation)
        }
    }

    /** Reopens the PCM gate when the player confirms the replacement track. */
    fun finishTrackChange() {
        synchronized(this) {
            val generation = fadeGeneration.incrementAndGet()
            discarding = false
            val output = track ?: return
            fadeExecutor.execute { ramp(output, 1f, FADE_IN_MS, generation) }
        }
    }

    fun isDiscarding(): Boolean = discarding

    fun flushForSeek() {
        synchronized(this) {
            track?.let {
                flushBuffered(it, resume = !held && (playing || it.playState == AudioTrack.PLAYSTATE_PLAYING))
            }
        }
    }

    /** Milliseconds of audio queued in the AudioTrack ahead of the speaker. */
    fun bufferedLatencyMs(): Long = synchronized(this) {
        val output = track ?: return@synchronized 0L
        if (output.playState != AudioTrack.PLAYSTATE_PLAYING || configuredSampleRate <= 0) {
            return@synchronized 0L
        }
        val head = output.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (lastPlaybackHead - head > 0x80000000L) playbackHeadWraps++
        lastPlaybackHead = head
        val playedFrames = (playbackHeadWraps shl 32) + head
        ((writtenFrames - playedFrames).coerceAtLeast(0L) * 1000L / configuredSampleRate)
            .coerceAtMost(1500L)
    }

    private fun resetBufferedPosition() {
        bufferGeneration++
        writtenFrames = 0L
        lastPlaybackHead = 0L
        playbackHeadWraps = 0L
    }

    private fun flushBuffered(output: AudioTrack, resume: Boolean) {
        runCatching {
            if (output.playState == AudioTrack.PLAYSTATE_PLAYING) output.pause()
            output.flush()
            resetBufferedPosition()
            if (resume) output.play()
        }
    }

    /**
     * Walks the track's volume to [target]: a volume ramp rather than a gain on
     * the samples, so it also reaches the audio already queued in the track.
     */
    private fun ramp(output: AudioTrack, target: Float, durationMs: Long, generation: Long) {
        val steps = (durationMs / FADE_STEP_MS).toInt().coerceAtLeast(1)
        val start = currentGain
        for (step in 1..steps) {
            if (fadeGeneration.get() != generation) return
            val gain = start + (target - start) * step / steps
            currentGain = gain
            if (runCatching { output.setVolume(gain * duckFactor) }.isFailure) return
            try {
                Thread.sleep(durationMs * step / steps - durationMs * (step - 1) / steps)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        if (fadeGeneration.get() == generation) currentGain = target
    }

    /**
     * Writes one packet of PCM. Called by the sink.
     *
     * @param data direct buffer owned by the caller, valid only for this call
     * @param sizeInBytes bytes to consume from [data]
     */
    @Suppress("unused")
    fun write(data: ByteBuffer, sizeInBytes: Int, sampleRate: Int, channels: Int) {
        if (discarding) return
        val (output, generation) = synchronized(this) {
            val output = ensureTrack(sampleRate, channels) ?: return
            output to bufferGeneration
        }
        writeAll(output, data, sizeInBytes, generation)
    }

    /**
     * The sink's entry point for packets the vendored player marks as a spoken
     * voice (Spotify's DJ in Square). BitChord Spot has no DJ, so this is plain
     * [write]; it exists because `sink.rs` may still name it.
     */
    @Suppress("unused")
    fun writeVoice(data: ByteBuffer, sizeInBytes: Int, sampleRate: Int, channels: Int) {
        write(data, sizeInBytes, sampleRate, channels)
    }

    private fun writeAll(output: AudioTrack, buffer: ByteBuffer, sizeInBytes: Int, generation: Long) {
        val bytesPerFrame = synchronized(this) {
            if (output !== track || generation != bufferGeneration || discarding) return
            (configuredChannels * BYTES_PER_SAMPLE).coerceAtLeast(1)
        }
        var written = 0
        while (written < sizeInBytes && generation == bufferGeneration && !discarding) {
            val result = runCatching {
                output.write(buffer, sizeInBytes - written, AudioTrack.WRITE_BLOCKING)
            }.getOrDefault(-1)
            if (result <= 0) return
            synchronized(this) {
                if (generation != bufferGeneration) return
                writtenFrames += (written + result) / bytesPerFrame - written / bytesPerFrame
            }
            written += result
        }
    }

    fun release() {
        synchronized(this) {
            fadeGeneration.incrementAndGet()
            resetBufferedPosition()
            track?.run {
                runCatching { pause() }
                runCatching { flush() }
                release()
            }
            track = null
            configuredSampleRate = 0
            configuredChannels = 0
        }
    }

    /** Rebuilds the track when the stream format changes, otherwise reuses it. */
    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val existing = track
        if (existing != null && configuredSampleRate == sampleRate && configuredChannels == channels) {
            return existing
        }

        existing?.run {
            runCatching { pause() }
            release()
        }
        resetBufferedPosition()

        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        if (minBuffer <= 0) {
            android.util.Log.e(TAG, "unsupported output format: $sampleRate Hz, $channels ch")
            track = null
            return null
        }

        // Four times the reported minimum, and never under half a second of
        // audio: decoding competes with the UI and the network on a phone.
        val bytesPerMs = sampleRate * channels * BYTES_PER_SAMPLE / 1000
        val bufferSize = maxOf(minBuffer * BUFFER_MULTIPLIER, bytesPerMs * 500)

        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (created.state != AudioTrack.STATE_INITIALIZED) {
            android.util.Log.e(TAG, "AudioTrack failed to initialise")
            created.release()
            track = null
            return null
        }

        android.util.Log.i(TAG, "AudioTrack ready: $sampleRate Hz, $channels ch, buffer ${bufferSize}B (min ${minBuffer}B)")

        // Silent until something fades it up, so the first track of a session
        // arrives the same way every later one does.
        runCatching { created.setVolume(0f) }
        currentGain = 0f
        if (!held) created.play()
        if (playing && !held) {
            val generation = fadeGeneration.incrementAndGet()
            fadeExecutor.execute { ramp(created, 1f, FADE_IN_MS, generation) }
        }
        track = created
        configuredSampleRate = sampleRate
        configuredChannels = channels
        return created
    }

    private companion object {
        const val TAG = "LibrespotAudio"
        const val BYTES_PER_SAMPLE = 2
        const val BUFFER_MULTIPLIER = 4

        /** Long enough to soften the edge, short enough that pause still feels immediate. */
        const val FADE_IN_MS = 260L
        const val FADE_OUT_MS = 25L

        /** Default fade for a track change. */
        const val SKIP_FADE_OUT_MS = 70L
        const val FADE_STEP_MS = 10L
    }
}
