/*
 * BitChord Spot, phase S. Ported from Square's playback/soloist/SoloistEngine.kt
 * (github.com/Lelonio/Square, GPL-3.0), package renamed: the run of Soloist
 * (launch, log, restarts, the build running out), its local WebSocket, the
 * Connect play with its retries, and the setup state. Left out, as BitChord's
 * own player keeps the queue and asks for one track at a time: Soloist's
 * queue and its edits, smart shuffle, Spotify's DJ, Square's own lists, the
 * crossfade settings and the song-placement clock Square's player drew from.
 */
package com.music.bitchord.playback.soloist

import android.content.Context
import android.os.Build
import android.util.Log
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.librespot.NativeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Spotify Soloist, Spotify's own headless player, run inside this app.
 *
 * Soloist is a glibc program; it runs on a glibc of our own (Debian's, with
 * the few system calls Android's app sandbox refuses answered the way glibc
 * already handles), its audio comes through our libpulse.so.0 into
 * [SoloistAudio] and from there into BitChord's own player. It is driven two
 * ways, as in Square:
 *
 *  - its local WebSocket, for what it says about itself (signed in, what is
 *    playing) and for pause, resume and seek;
 *  - Spotify Connect, through the librespot session ([NativeBridge.remoteCommand]),
 *    for starting a track: the play a Spotify app sends a speaker.
 *
 * Soloist signs in once, by being picked in a Spotify app on the same network
 * (Connect pairing, see [ZeroConf]); after that it restores its session by
 * itself on every start.
 *
 * [isSetUp] is what the rest of the app asks: a key, the binary and a
 * sign-in, and not given up on. Then Soloist is the player and librespot the
 * fallback (and the player of downloads).
 */
object SoloistEngine {
    private const val TAG = "Soloist"

    /** How long a run started for refused plays is given to sign in before another; see [play]. */
    private const val RESTART_PATIENCE_MS = 30_000L

    /** How long a new run is given for Spotify to know its device; see [play]. */
    private const val REGISTER_GRACE_MS = 30_000L

    /**
     * The stream quality, as Soloist's prefs number it: 5 lossless, 4 very
     * high (320 kbps), 3 high, 2 normal. Very high, as librespot plays here.
     */
    private const val QUALITY = 4

    data class State(
        val running: Boolean = false,
        val loggedIn: Boolean = false,
        val active: Boolean = false,
        /** idle, playing, paused or buffering, as Soloist says it. */
        val status: String = "idle",
        val uri: String? = null,
        val durationMs: Long = 0,
    ) {
        val playing get() = status == "playing" || status == "buffering"
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Soloist's Connect device id, once it has said it. */
    @Volatile
    var deviceId: String? = null
        private set

    private lateinit var app: Context
    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var socket: WebSocket? = null

    /** The name the account's devices list Soloist under. */
    fun deviceName(context: Context): String = "${phoneName(context)} (BitChord Spot)"

    private fun phoneName(context: Context): String = runCatching {
        android.provider.Settings.Global.getString(context.contentResolver, "device_name")
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        ?: listOfNotNull(Build.MANUFACTURER?.replaceFirstChar { it.uppercase() }, Build.MODEL)
            .joinToString(" ").trim().ifEmpty { "Android" }

    // ------------------------------------------------------------- settings

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("soloist", Context.MODE_PRIVATE)

    /**
     * Why Soloist was given up on for now, librespot playing meanwhile: it
     * would not stay up, or its build ran out. Cleared by anything that may
     * have mended it (a key, a new build, a new run of the app).
     */
    private val _failed = MutableStateFlow<String?>(null)
    val failed: StateFlow<String?> = _failed.asStateFlow()

    /** Exits in a row, each soon after it started. */
    @Volatile
    private var crashes = 0

    private fun giveUp(reason: String?) {
        Log.w(TAG, "giving up on Soloist for now: $reason")
        _failed.value = reason ?: "Soloist stopped"
        refresh(app)
        // A build past its date is the likeliest cause, and the cure.
        CoroutineScope(Dispatchers.IO).launch { SoloistDownload.fetch(app, force = true) }
    }

    /** Something changed that may let Soloist run again. */
    fun retry(context: Context) {
        crashes = 0
        if (_failed.value == null) return
        _failed.value = null
        refresh(context)
    }

    /** A key and the binary, on a phone the runtime runs on: all Soloist needs to start. */
    fun canStart(context: Context): Boolean =
        SoloistRuntime.isSupported(context) && SoloistRuntime.isInstalled(context) &&
            SoloistRuntime.key(context).isNotEmpty()

    /**
     * Whether Soloist is the player: it can start, it has signed in once (it
     * keeps its credentials), and it has not been given up on. False, librespot
     * plays. For the playback path and for anything else that needs to know.
     */
    fun isSetUp(context: Context): Boolean =
        canStart(context) && signedInAccount(context) != null && _failed.value == null

    /** The account Soloist last signed in to, remembered across its restarts. */
    fun signedInAccount(context: Context): String? = prefs(context).getString("account", null)

    private val _setUp = MutableStateFlow<Boolean?>(null)

    /** [isSetUp] as it changes. */
    fun setUp(context: Context): StateFlow<Boolean?> {
        if (_setUp.value == null) refresh(context)
        return _setUp.asStateFlow()
    }

    /** Re-reads what Soloist has, after a key, a download or a sign-in. */
    fun refresh(context: Context) {
        _setUp.value = isSetUp(context)
    }

    /** What the setup shows: the account Soloist is in, its build's days left, what went wrong. */
    data class Setup(
        val account: String? = null,
        val expiresInDays: Int? = null,
        val error: String? = null,
        val launchFailed: Boolean = false,
    )

    private val _setup = MutableStateFlow(Setup())
    val setup: StateFlow<Setup> = _setup.asStateFlow()

    /** Forgets Soloist's sign-in and key: librespot plays from here on. */
    fun forget(context: Context) {
        stop()
        prefs(context).edit().remove("account").apply()
        SoloistRuntime.setKey(context, "")
        File(SoloistRuntime.home(context), "data").deleteRecursively()
        _setup.value = Setup()
        refresh(context)
    }

    // ------------------------------------------------------------- lifecycle

    /** Between a start and its process being there: a second start meanwhile ran a second Soloist. */
    @Volatile
    private var launching = false

    /** Starts Soloist when it has a key and the binary, so it is signed in by the time a song is asked for. */
    fun startIfPossible(context: Context) {
        if (canStart(context) && _failed.value == null) start(context)
    }

    @Synchronized
    fun start(context: Context) {
        app = context.applicationContext
        if (process?.isAlive == true || launching) return
        launching = true
        _setup.update { it.copy(launchFailed = false) }
        thread(name = "soloist-launch") {
            try {
                launch()
            } catch (t: Throwable) {
                Log.e(TAG, "start failed", t)
                _setup.update { it.copy(launchFailed = true) }
            } finally {
                launching = false
            }
        }
    }

    @Synchronized
    fun stop() {
        socket?.close(1000, null)
        socket = null
        process?.let { running ->
            running.destroy()
            runCatching { running.waitFor(3, TimeUnit.SECONDS) }
            if (running.isAlive) running.destroyForcibly()
            runCatching { running.waitFor(2, TimeUnit.SECONDS) }
        }
        process = null
        // And any other: one the app lost track of holds Soloist's data
        // directory, and every new run stops at once on "another session is
        // running" until the app itself is killed.
        killStrays()
        _state.value = State()
        deviceId = null
        if (::app.isInitialized) ZeroConf.withdraw(app)
    }

    /** Stops Soloist and starts it again. The session is restored by Soloist itself. */
    fun restart(context: Context) {
        stop()
        start(context)
    }

    @Volatile private var restarting = false

    /** When a refused play last started Soloist again; see [play]. */
    @Volatile private var restartedForPlayAt = 0L

    /** When the running Soloist was started; see [play]. */
    @Volatile private var runStartedAt = 0L

    /**
     * Kills every Soloist of this app's that is still alive, found by its
     * command line: the app's own processes are the only ones it can see.
     */
    private fun killStrays() {
        val data = "/soloist/data"
        val found = File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            if (pid == android.os.Process.myPid()) return@mapNotNull null
            val cmdline = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: return@mapNotNull null
            val args = String(cmdline).split('\u0000')
            pid.takeIf { args.firstOrNull()?.endsWith("libsqld.so") == true && args.any { data in it } }
        }
        if (found.isEmpty()) return
        found.forEach {
            Log.w(TAG, "killing a Soloist left running (pid $it)")
            android.os.Process.sendSignal(it, android.os.Process.SIGNAL_KILL)
        }
        val until = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < until && found.any { File("/proc/$it").exists() }) Thread.sleep(50)
    }

    /**
     * How many megabytes Soloist may keep of what it plays: a tenth of the
     * space the phone has free, between 300 MB and 2 GB.
     */
    private fun cacheSizeMb(dir: File): Long {
        val free = runCatching { android.os.StatFs(dir.path).availableBytes / (1024 * 1024) }.getOrDefault(0L)
        return (free / 10).coerceIn(300L, 2048L)
    }

    private fun launch() {
        killStrays()
        val dir = SoloistRuntime.install(app)
        if (!SoloistRuntime.binary(app).exists()) {
            Log.w(TAG, "Soloist not downloaded")
            return
        }
        // A newer build, when Spotify has one: Soloist builds stop working
        // about ninety days after release. Taken at the next start.
        CoroutineScope(Dispatchers.IO).launch { SoloistDownload.fetch(app) }
        SoloistRuntime.writeResolver(app, dir)
        // BitChord's Loudness row, read by Soloist on start.
        SoloistRuntime.writeQuality(dir, QUALITY, AppSettings.loudnessNormalization.value)
        val key = SoloistRuntime.key(app)
        if (key.isEmpty()) {
            Log.w(TAG, "no Soloist key")
            return
        }
        keyInUse = key
        val fifo = File(app.cacheDir, "soloist-pcm")
        SoloistAudio.open(fifo)
        val builder = ProcessBuilder(
            SoloistRuntime.command(app, dir) + listOf(
                "-n", deviceName(app),
                "-D", File(dir, "data").path,
                "-C", File(dir, "cache").path,
                "-z", cacheSizeMb(dir).toString(),
                "-i", "100",
                "-w", "127.0.0.1:0",
                "-v",
                "-k", key,
            ),
        ).directory(dir).redirectErrorStream(true)
        SoloistRuntime.environment(app, dir, builder.environment())
        builder.environment()["SQUARE_PCM_FIFO"] = fifo.path
        // No dissolves of libpulse's own: BitChord's player makes the
        // crossfades, and the PCM must be each song as decoded.
        builder.environment()["SQUARE_XFADE_MS"] = "0"
        builder.environment()["SQUARE_XFADE_MAX_MS"] = "0"

        val started = builder.start()
        val startedAt = System.currentTimeMillis()
        runStartedAt = startedAt
        process = started
        launching = false
        _state.update { it.copy(running = true) }
        Log.i(TAG, "started")
        val recent = ArrayDeque<String>()
        runCatching {
            started.inputStream.bufferedReader().forEachLine { line ->
                recent.addLast(line)
                if (recent.size > 30) recent.removeFirst()
                readLog(line)
            }
        }
        val code = runCatching { started.waitFor() }.getOrNull()
        Log.i(TAG, "exited $code")
        // What it said last, when it did not mean to stop.
        val unasked = process === started
        var said: String? = null
        if (code != 0 && unasked) {
            recent.forEach { Log.w(TAG, "| ${it.replace(key, "<key>")}") }
            said = (recent.lastOrNull { " E [" in it || "rror" in it } ?: recent.lastOrNull())
                ?.replace(colour, "")?.substringAfter("] ")?.replace(key, "<key>")?.trim()
            _setup.update { it.copy(error = said) }
        }
        ZeroConf.withdraw(app)
        if (unasked) {
            process = null
            socket = null
            deviceId = null
            _state.value = State()
        }
        // Not asked to stop: up again, once, unless it keeps falling over
        // soon after starting or its build has run out; then librespot plays
        // until something changes.
        if (unasked && canStart(app)) {
            val soon = System.currentTimeMillis() - startedAt < 30_000
            crashes = if (soon) crashes + 1 else 1
            val expired = (_setup.value.expiresInDays ?: 1) <= 0
            if (expired || crashes >= 2) {
                giveUp(said)
            } else {
                Thread.sleep(2000)
                start(app)
            }
        }
    }

    private val zeroconfLine = Regex("""ZeroConf service on port (\d+) path (\S+)""")
    private val expiresLine = Regex("""client expires in (-?\d+) days""")
    private val accountLine = Regex("""logged in as (\S+)""")
    private val deviceLine = Regex("""device_id=([0-9a-f-]{8,})""")
    private val socketLine = Regex("""websocket server listening on 127\.0\.0\.1:(\d+)""")

    /** Soloist colours its warnings: the codes are not part of what it says. */
    private val colour = Regex("\u001B\\[[0-9;]*m")

    /** Whether Soloist makes its own crossfade between songs (the account's setting on Spotify's side). */
    @Volatile
    var ownCrossfade = false
        private set

    /** When Soloist was last started again for a sign-in the network failed. */
    @Volatile
    private var offlineRestartAt = 0L

    /** A restart for a failed sign-in already waiting; see [afterFailedSignIn]. */
    @Volatile
    private var retryPending = false

    /** How long after a sign-in the network failed Soloist is started again. */
    private const val OFFLINE_RETRY_MS = 10_000L

    /**
     * Soloist started while the phone kept the app off the network (asleep,
     * just installed) never signs in afterwards: its resolver stays without an
     * answer ("CURL error: 6") and it does not try again by itself. Started
     * again a little later, with the network's servers read anew.
     */
    private fun afterFailedSignIn() {
        if (_state.value.loggedIn || retryPending) return
        val now = System.currentTimeMillis()
        val wait = maxOf(OFFLINE_RETRY_MS, offlineRestartAt + 60_000 - now)
        retryPending = true
        Log.w(TAG, "sign-in failed on the network: starting Soloist again in ${wait / 1000} s")
        thread(name = "soloist-retry") {
            Thread.sleep(wait)
            retryPending = false
            offlineRestartAt = System.currentTimeMillis()
            if (!_state.value.loggedIn && process?.isAlive == true && canStart(app)) restart(app)
        }
    }

    /** The key the running Soloist was started with: scrubbed from anything logged. */
    @Volatile
    private var keyInUse = ""

    private fun readLog(raw: String) {
        val line = raw.replace(colour, "").let { if (keyInUse.isNotEmpty()) it.replace(keyInUse, "<key>") else it }
        if ("CURL error: 6" in line || "CURL error: 7" in line) afterFailedSignIn()
        // Never the key: Soloist is started with it on its command line.
        if (line.startsWith("SQ") || " E [" in line || " W [" in line || "getAudioTransition" in line) {
            Log.i(TAG, line)
        }
        if ("getAudioTransition: crossfade" in line) {
            if (!ownCrossfade) Log.w(TAG, "the account has Spotify's own crossfade on; turn it off in a Spotify app's playback settings")
            ownCrossfade = true
        }
        if ("getAudioTransition: gapless" in line) ownCrossfade = false
        deviceLine.find(line)?.let { deviceId = it.groupValues[1] }
        socketLine.find(line)?.let { connect(it.groupValues[1].toInt()) }
        // Soloist's own mDNS finds no IPv4 address in the app sandbox: the
        // device is announced for it, so a Spotify app sees it to sign in.
        zeroconfLine.find(line)?.let { ZeroConf.announce(app, it.groupValues[1].toInt(), it.groupValues[2]) }
        expiresLine.find(line)?.let { m ->
            val days = m.groupValues[1].toInt()
            _setup.update { it.copy(expiresInDays = days) }
            if (days <= 0) Log.w(TAG, "this Soloist build has expired")
        }
        accountLine.find(line)?.let { m ->
            _setup.update { it.copy(account = m.groupValues[1], error = null) }
            _state.update { it.copy(loggedIn = true) }
            prefs(app).edit().putString("account", m.groupValues[1]).apply()
            refresh(app)
            restarting = false
        }
    }

    // ------------------------------------------------------------- WebSocket

    private fun connect(port: Int) {
        val request = Request.Builder().url("ws://127.0.0.1:$port").build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "command").put("command", "get_state").toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { onEvent(JSONObject(text)) }
                    .onFailure { Log.w(TAG, "event not understood: ${text.take(200)}", it) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "socket failed: $t")
                if (socket === webSocket) socket = null
            }
        })
    }

    /**
     * Soloist signed in, as its WebSocket says. Signed in from a Spotify app
     * (the setup's last step), it says so there long before it writes
     * "logged in as" to its log, which it does at its next start.
     */
    private fun signedIn(event: JSONObject) {
        if (signedInAccount(app) != null) return
        val name = listOf("username", "user", "canonical_username", "display_name")
            .firstNotNullOfOrNull { key -> event.optString(key).takeIf(String::isNotEmpty) }
            ?: _setup.value.account ?: "Spotify"
        Log.i(TAG, "signed in")
        _setup.update { it.copy(account = it.account ?: name, error = null) }
        prefs(app).edit().putString("account", name).apply()
        refresh(app)
    }

    private fun onEvent(event: JSONObject) {
        when (event.optString("type")) {
            "auth_state" -> {
                _state.update {
                    it.copy(loggedIn = event.optBoolean("logged_in"), active = event.optBoolean("is_active"))
                }
                if (event.optBoolean("logged_in")) signedIn(event)
            }
            "playback_state", "state", "get_state" -> {
                val item = event.optJSONObject("item")
                val uri = item?.optString("uri")?.takeIf(String::isNotEmpty)
                if (uri != null || event.has("status")) signedIn(event)
                _state.update {
                    it.copy(
                        loggedIn = true,
                        status = event.optString("status", it.status),
                        uri = uri,
                        durationMs = duration(item),
                        active = event.optBoolean("is_active", it.active),
                    )
                }
            }
            "track_changed" -> {
                val item = event.optJSONObject("item")
                _state.update {
                    it.copy(uri = item?.optString("uri")?.takeIf(String::isNotEmpty), durationMs = duration(item))
                }
            }
            "playback_changed" -> _state.update { it.copy(status = event.optString("status", it.status)) }
            "device_changed" -> _state.update { it.copy(active = event.optBoolean("is_active", it.active)) }
            "error" -> Log.w(TAG, "Soloist says: ${event.optString("message")}")
        }
    }

    private fun duration(item: JSONObject?): Long =
        item?.optJSONObject("decorations")?.optJSONObject("playback")?.optLong("duration_ms") ?: 0L

    private fun command(name: String, vararg fields: Pair<String, Any>): Boolean {
        val message = JSONObject().put("type", "command").put("command", name)
        fields.forEach { (k, v) -> message.put(k, v) }
        val sent = socket?.send(message.toString()) ?: false
        if (!sent) Log.w(TAG, "not sent, no socket: $name")
        return sent
    }

    fun resume() {
        command("play")
    }

    fun pause() {
        if (process?.isAlive == true) command("pause")
    }

    // ------------------------------------------------- playing one track

    /** Whether Soloist is up, signed in and reachable for a play. */
    private fun ready(): Boolean =
        process?.isAlive == true && socket != null && deviceId != null && _state.value.loggedIn

    /**
     * Starts Soloist if it is not running and waits up to [timeoutMs] for it to
     * be signed in and reachable. Blocking.
     */
    fun awaitReady(context: Context, timeoutMs: Long): Boolean {
        if (ready()) return true
        if (!isSetUp(context)) return false
        start(context)
        val until = System.currentTimeMillis() + timeoutMs
        while (!ready() && System.currentTimeMillis() < until) Thread.sleep(100)
        return ready()
    }

    private val durations = ConcurrentHashMap<String, Long>()

    /**
     * The length Spotify gives [trackUri], as librespot's player reads it
     * (the same metadata, through the librespot session). Blocking; null when
     * it cannot be had.
     */
    fun durationOf(trackUri: String): Long? {
        durations[trackUri]?.let { return it }
        val found = runCatching {
            val list = JSONArray(NativeBridge.tracksMetadata(JSONArray().put(trackUri).toString()))
            (0 until list.length()).map { list.getJSONObject(it) }
                .firstOrNull { it.optString("uri") == trackUri }
                ?.optLong("durationMs")
                ?.takeIf { it > 0 }
        }.onFailure { Log.w(TAG, "no length for $trackUri: ${it.message}") }.getOrNull() ?: return null
        durations[trackUri] = found
        return found
    }

    /** How [load] sent the track. */
    enum class Sent { SEEK, PLAY, NOT_SENT }

    /**
     * Sends Soloist to [trackUri] at [positionMs]: a seek on its WebSocket
     * when it has that track already (unless [fresh]), else a Connect play of
     * the track on its own. [stillWanted] is asked between retries: false and
     * the play is given up. Blocking; call it off the main thread.
     */
    fun load(trackUri: String, positionMs: Long, fresh: Boolean, stillWanted: () -> Boolean): Sent {
        if (!fresh && _state.value.uri == trackUri && socket != null) {
            // A place chosen in the song Soloist has: its seek flushes the
            // stream, and the music after that is the new place.
            val seeked = command("seek", "position_ms" to positionMs)
            command("play")
            if (seeked) return Sent.SEEK
        }
        return if (playTrack(trackUri, positionMs, stillWanted)) Sent.PLAY else Sent.NOT_SENT
    }

    /**
     * One song as a context of its own, as a Spotify app plays a song picked
     * from search. Soloist's autoplay follows it; BitChord's player cuts the
     * stream at the song's length and asks for its own next song.
     */
    private fun playTrack(trackUri: String, positionMs: Long, stillWanted: () -> Boolean): Boolean {
        val context = JSONObject()
            .put("uri", trackUri)
            .put("url", "context://$trackUri?spotify-apply-lenses=autoplay")
            .put("metadata", JSONObject())
        return play(context, trackUri, 0, positionMs, stillWanted)
    }

    private fun playBody(context: JSONObject, trackUri: String, index: Int, positionMs: Long): JSONObject =
        JSONObject().put(
            "command",
            JSONObject()
                .put("endpoint", "play")
                .put("context", context)
                .put("play_origin", JSONObject().put("feature_identifier", "bitchord").put("feature_version", "1"))
                .put(
                    "options",
                    JSONObject()
                        .put("skip_to", JSONObject().put("track_index", index).put("track_uri", trackUri))
                        .put("seek_to", positionMs)
                        .put("initially_paused", false)
                        .put(
                            "player_options_override",
                            JSONObject()
                                .put("shuffling_context", false)
                                .put("repeating_context", false)
                                .put("repeating_track", false),
                        ),
                ),
        )

    /** Waits [ms], or less: false as soon as the play is no longer wanted. */
    private fun waitWhileWanted(stillWanted: () -> Boolean, ms: Long): Boolean {
        val until = System.currentTimeMillis() + ms
        while (true) {
            if (!stillWanted()) return false
            val left = until - System.currentTimeMillis()
            if (left <= 0) return true
            try {
                Thread.sleep(minOf(left, 50L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    private fun play(
        context: JSONObject,
        trackUri: String,
        index: Int,
        positionMs: Long,
        stillWanted: () -> Boolean,
    ): Boolean {
        val device = deviceId ?: return false
        Log.i(TAG, "play $trackUri at $positionMs ms")
        val body = playBody(context, trackUri, index, positionMs).toString()
        // Refused while Soloist's device is still being registered with the
        // account (a 502 right after it logs in): asked again for a while.
        // A device the account no longer knows (404, 410) is not a matter of
        // waiting: three of those and Soloist is started again at once.
        var unknown = 0
        // Refused for what it is (403), not for where it is going: no new run
        // makes Soloist take it.
        var forbidden = 0
        var attempt = -1
        while (true) {
            attempt++
            if (attempt >= 8 && System.currentTimeMillis() - runStartedAt > REGISTER_GRACE_MS) break
            if (!stillWanted()) return false
            val sent = runCatching { NativeBridge.remoteCommand(device, body) }
            if (sent.isSuccess) return true
            val message = sent.exceptionOrNull()?.message.orEmpty()
            Log.w(TAG, "play did not reach Soloist (try ${attempt + 1}): $message")
            if (("404" in message || "410" in message) && System.currentTimeMillis() - runStartedAt > REGISTER_GRACE_MS) unknown++
            if (unknown >= 3) break
            if ("403" in message) forbidden++ else forbidden = 0
            if (forbidden >= 3) {
                Log.w(TAG, "Soloist will not play $trackUri: not starting it again for it")
                return false
            }
            if (!waitWhileWanted(stillWanted, minOf(750L * (attempt + 1), 3_000L))) return false
        }
        if (!stillWanted()) return false
        // Refused throughout: its Connect device is no longer what the account
        // knows. A new run registers it again; the player asks again meanwhile
        // (or librespot plays). Once: a run started a moment ago is still
        // signing in, and starting it again only began the wait anew.
        val now = System.currentTimeMillis()
        if (restarting && now - restartedForPlayAt < RESTART_PATIENCE_MS) {
            Log.w(TAG, "Soloist refused every play: already starting again")
            return false
        }
        Log.w(TAG, "Soloist refused every play: starting it again")
        restartedForPlayAt = now
        restarting = true
        restart(app)
        return false
    }
}
