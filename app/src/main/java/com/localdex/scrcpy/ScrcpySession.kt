package com.localdex.scrcpy

import android.content.Context
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.localdex.Adb
import com.localdex.Prefs
import com.localdex.R
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * One DeX session: starts scrcpy-server on the device (over the device's own wireless
 * debugging), which creates a virtual display, and owns the video/control sockets
 * until stopped.
 *
 * A virtual display shows no preview window on the main screen (unlike an overlay
 * display) and touches no global display settings. On Android 16 QPR2+ / One UI 8.5+
 * such displays default to fullscreen windowing (scrcpy issue #6143), so once the
 * display id is known the session forces it to freeform with
 * `wm set-display-windowing-mode` — giving movable, resizable windows.
 */
class ScrcpySession(
    private val context: Context,
    private val displaySpec: String,
    private val videoBitrate: Int = Prefs.BITRATE_AUTO,
    private val maxFps: Int = Prefs.FPS_AUTO,
    private val videoCodec: String = Prefs.CODEC_AUTO,
    private val host: String = LOCAL_HOST,
    private val adbPort: Int = 0,
    private val mode: String = Prefs.MODE_DEX,
    private val audioOutput: String = Prefs.AUDIO_PHONE,
) {
    sealed class State {
        data class Starting(val message: String) : State()
        data class Running(val videoWidth: Int, val videoHeight: Int, val displayId: Int) : State()
        data class Stopped(val error: String?) : State()
    }

    /** How one session attempt ended. */
    private sealed class Outcome {
        object UserStop : Outcome()
        data class Fatal(val message: String) : Outcome()
        data class CodecUnsupported(val message: String) : Outcome()

        /** The display did not come up in time: restart the whole session. */
        data class Restart(val message: String) : Outcome()
    }

    companion object {
        private const val TAG = "ScrcpySession"

        private const val SERVER_ASSET = "scrcpy-server"
        private const val SERVER_REMOTE_PATH = "/data/local/tmp/localdex-scrcpy-server.jar"
        private const val SERVER_VERSION = "4.1"

        private const val LOCAL_HOST = "127.0.0.1"

        private const val CONNECT_RETRIES = 40
        private const val CONNECT_RETRY_DELAY_MS = 250L

        /**
         * If the virtual display has not opened its sockets within this window, the
         * server is usually stuck in a bad state — a fresh start is faster than
         * waiting out the long retry loop.
         */
        private const val DISPLAY_CONNECT_TIMEOUT_MS = 5_000L

        /** How many times a stuck display start may be auto-restarted. */
        private const val MAX_DISPLAY_RESTARTS = 2

        /**
         * Auto codec: prefer H265 (better quality/bitrate), fall back to the
         * universally supported H264, then AV1 as a last resort.
         */
        private val AUTO_CODEC_CHAIN = listOf("h265", "h264", "av1")

        /** The one live session, owned by DexService. */
        @Volatile
        var current: ScrcpySession? = null
    }

    private val _state = MutableStateFlow<State>(State.Starting(context.getString(R.string.starting_connecting)))
    val state: StateFlow<State> = _state

    // Survives cancellation of callers: stop() must always run to completion so
    // nothing (server process, streams) leaks past the session.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val stopped = AtomicBoolean(false)

    private var manager: AbsAdbConnectionManager? = null
    private var shellStream: AdbStream? = null
    private var videoStream: AdbStream? = null
    private var audioStream: AdbStream? = null
    private var controlStream: AdbStream? = null

    var videoDecoder: VideoDecoder? = null
        private set
    var audioDecoder: AudioDecoder? = null
        private set
    var controller: Controller? = null
        private set

    @Volatile
    var videoWidth = 0
        private set

    @Volatile
    var videoHeight = 0
        private set

    /** The Android display id of the virtual display, for `scrcpy --display-id=N`. */
    @Volatile
    var displayId = -1
        private set

    /** Tail of the server's stdout/stderr, kept for error reporting. */
    private val serverLog = StringBuilder()

    // Forced rotation (ГОРИЗОНТАЛЬНО/ВЕРТИКАЛЬНО): previous system values, so the
    // phone can be put back exactly the way it was when the session stops.
    private var savedAccelerometerRotation: String? = null
    private var savedUserRotation: String? = null

    @Volatile
    private var rotationForced = false

    private val displayIdPattern = Regex("New display: .*\\(id=(\\d+)\\)")

    fun start() {
        scope.launch {
            // Auto codec walks the fallback chain; an explicit codec is used as-is.
            val chain = if (videoCodec.isBlank()) AUTO_CODEC_CHAIN else listOf(videoCodec)
            var restarts = 0
            attempt@ while (true) {
                for ((index, codec) in chain.withIndex()) {
                    if (index > 0) {
                        setStarting(
                            context.getString(R.string.starting_codec_fallback, codec.uppercase())
                        )
                    }
                    val outcome = try {
                        runSession(codec)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Session failed", e)
                        Outcome.Fatal(errorForUser(e))
                    }
                    when (outcome) {
                        is Outcome.CodecUnsupported -> {
                            Log.w(TAG, "Codec $codec not supported: ${outcome.message}")
                            if (index == chain.lastIndex) {
                                stop(outcome.message)
                                return@launch
                            }
                            teardownForRetry()
                        }
                        is Outcome.Restart -> {
                            Log.w(TAG, "Display start timed out (${outcome.message})")
                            if (restarts++ >= MAX_DISPLAY_RESTARTS) {
                                stop(outcome.message)
                                return@launch
                            }
                            setStarting(context.getString(R.string.starting_retry))
                            teardownForRetry()
                            continue@attempt
                        }
                        is Outcome.Fatal -> {
                            stop(outcome.message)
                            return@launch
                        }
                        Outcome.UserStop -> {
                            stop(null)
                            return@launch
                        }
                    }
                }
                break
            }
        }
    }

    /** Closes everything from a failed attempt without emitting a Stopped state. */
    private suspend fun teardownForRetry() {
        videoDecoder?.stop()
        audioDecoder?.stop()
        controller?.stop()
        videoDecoder = null
        audioDecoder = null
        controller = null
        listOf(videoStream, audioStream, controlStream, shellStream).forEach { stream ->
            try {
                stream?.close()
            } catch (_: Exception) {
                // Best effort.
            }
        }
        videoStream = null
        audioStream = null
        controlStream = null
        shellStream = null
        try {
            manager?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        manager = null
        videoWidth = 0
        videoHeight = 0
        displayId = -1
        synchronized(serverLog) { serverLog.setLength(0) }
        delay(300)
    }

    private suspend fun runSession(codec: String): Outcome {
        val failure = CompletableDeferred<Outcome>()
        val manager = Adb.createManager(context)
        this.manager = manager

        val connected = if (host == LOCAL_HOST) {
            manager.autoConnect(context, 10_000)
        } else {
            withTimeoutOrNull(15_000) {
                runInterruptible { manager.connect(host, adbPort) }
            } == true
        }
        if (!connected) {
            return Outcome.Fatal(
                if (host == LOCAL_HOST) context.getString(R.string.err_adb_not_connected)
                else context.getString(R.string.err_remote_connect, host)
            )
        }

        setStarting(context.getString(R.string.starting_preparing_display))
        applyForcedRotation(manager)
        // Read into memory (~700 KB): AssetFileDescriptor can't report the size of a
        // compressed asset, and pushFile needs the exact byte count for `head -c`.
        val serverBytes = context.assets.open(SERVER_ASSET).use { it.readBytes() }
        Adb.pushFile(manager, serverBytes.inputStream(), serverBytes.size.toLong(), SERVER_REMOTE_PATH)

        // "Enable freeform windows" (a standard developer option). Without it, apps on
        // the DeX display open full screen with no window controls. The global setting
        // persists, so it only needs to be applied once per install.
        if (mode == Prefs.MODE_DEX && !Prefs.isFreeformSet(context)) {
            try {
                Adb.runShell(manager, "settings put global enable_freeform_support 1")
                Prefs.setFreeformSet(context)
            } catch (e: Exception) {
                Log.w(TAG, "Could not enable freeform windows", e)
            }
        }

        // Per-setting auto: resolution/DPI marked "auto" are resolved from the target
        // device; auto bitrate = smart cap; auto fps = the device's refresh rate;
        // "no limit" bitrate/fps = uncapped.
        val needsAutoSpec = mode == Prefs.MODE_DEX &&
            (displaySpec.isBlank() || displaySpec.contains(Prefs.AUTO, ignoreCase = true))
        val effectiveSpec = if (needsAutoSpec) {
            resolveAutoSpec(manager, displaySpec)
        } else {
            displaySpec
        }
        val effectiveBitrate = when {
            videoBitrate > 0 -> videoBitrate
            videoBitrate == Prefs.BITRATE_NO_LIMIT -> Prefs.NO_LIMIT_BITRATE
            else -> Prefs.MAX_BITRATE
        }
        val effectiveFps = when {
            maxFps > 0 -> maxFps
            maxFps == Prefs.FPS_AUTO -> resolveDeviceRefreshRate(manager) ?: 0
            else -> 0
        }
        val audioEnabled = audioOutput == Prefs.AUDIO_STREAM

        val scid = Random.nextInt(1, Int.MAX_VALUE)
        val scidHex = String.format("%08x", scid)
        val command = buildString {
            append("CLASSPATH=$SERVER_REMOTE_PATH app_process / com.genymobile.scrcpy.Server ")
            append("$SERVER_VERSION scid=$scidHex log_level=info ")
            append("video=true control=true ")
            if (audioEnabled) append("audio=true audio_codec=aac ") else append("audio=false ")
            if (effectiveBitrate > 0) append("video_bit_rate=$effectiveBitrate ")
            if (effectiveFps > 0) append("max_fps=$effectiveFps ")
            append("video_codec=$codec ")
            append("tunnel_forward=true send_device_meta=false send_dummy_byte=false")
            // DeX mode: a virtual display with the DeX desktop. Mirror mode: the
            // device's real screen, no virtual display at all.
            if (mode == Prefs.MODE_DEX) append(" new_display=$effectiveSpec")
        }

        val shell = manager.openStream("shell:$command")
        shellStream = shell
        checkNotStopped(shell)
        startServerLogReader(shell) {
            failure.complete(serverOutcomeFromLog())
        }

        setStarting(context.getString(R.string.starting_waiting_display))
        val socketName = "localabstract:scrcpy_$scidHex"
        val connectedInTime = try {
            withTimeoutOrNull(DISPLAY_CONNECT_TIMEOUT_MS) {
                val video = connectWithRetry(manager, socketName)
                videoStream = video
                checkNotStopped(video)
                // Socket order matters: video, then audio (only when enabled), then
                // control — the server accepts them in exactly this sequence.
                if (audioEnabled) {
                    val audio = connectWithRetry(manager, socketName)
                    audioStream = audio
                    checkNotStopped(audio)
                }
                // Same server spawns all sockets; give control the same retry budget
                // as video so a slow start never fails the whole session.
                val control = connectWithRetry(manager, socketName, retries = CONNECT_RETRIES)
                controlStream = control
                checkNotStopped(control)
                true
            } == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The server may have exited because it cannot open the requested codec
            // (e.g. no H265 encoder); its log decides between retry and fatal.
            return serverOutcomeFromLog(fallback = errorForUser(e))
        }
        if (!connectedInTime) {
            if (stopped.get()) return Outcome.UserStop
            // Stuck start: tear everything down and let the caller run a fresh
            // session instead of waiting out the long retry loop.
            return Outcome.Restart(context.getString(R.string.err_display_not_started, serverLogTail()))
        }

        val decoder = VideoDecoder(
            input = videoStream!!.openInputStream(),
            codecName = codec,
            onVideoSize = { w, h ->
                videoWidth = w
                videoHeight = h
                _state.value = State.Running(w, h, displayId)
            },
            onFatal = { message ->
                failure.complete(Outcome.Fatal(context.getString(R.string.err_video_ended, message)))
            },
            onCodecUnsupported = { message ->
                failure.complete(Outcome.CodecUnsupported(message))
            },
        )
        videoDecoder = decoder
        decoder.start()

        audioStream?.let { audio ->
            try {
                val audioDec = AudioDecoder(audio.openInputStream())
                audioDecoder = audioDec
                audioDec.start()
            } catch (e: Exception) {
                // Audio is a bonus: a failed stream must not kill the video session.
                Log.w(TAG, "Audio decoder failed to start", e)
            }
        }

        val ctrl = Controller(controlStream!!.openOutputStream(), controlStream!!.openInputStream())
        controller = ctrl
        ctrl.start()

        setStarting(context.getString(R.string.starting_waiting_display))

        // The session lives in its threads; this coroutine just waits for the first
        // failure signal or a user stop.
        while (true) {
            if (stopped.get()) return Outcome.UserStop
            if (failure.isCompleted) return failure.await()
            delay(100)
        }
    }

    /**
     * Classifies a server-side failure. If the server log mentions codec/encoder
     * problems, the attempt counts as "codec unsupported" (a fallback chain step);
     * otherwise it is fatal.
     */
    private fun serverOutcomeFromLog(fallback: String? = null): Outcome {
        val tail = serverLogTail().lowercase()
        val codecHint = listOf("encoder", "codec", "av1", "h265", "h264", "not supported")
            .any { it in tail }
        return if (codecHint) {
            Outcome.CodecUnsupported(context.getString(R.string.err_display_not_started, serverLogTail()))
        } else {
            Outcome.Fatal(fallback ?: context.getString(R.string.err_display_not_started, serverLogTail()))
        }
    }

    /**
     * If stop() ran while a stream was being opened, its cleanup may have missed the
     * stream that was just assigned — close it here and bail out of startup.
     */
    private fun checkNotStopped(stream: AdbStream) {
        if (stopped.get()) {
            try {
                stream.close()
            } catch (e: Exception) {
                // Best effort.
            }
            throw CancellationException("Session stopped during startup")
        }
    }

    private fun setStarting(message: String) {
        if (_state.value !is State.Stopped) {
            _state.value = State.Starting(message)
        }
    }

    /**
     * Actual current orientation of the target device. The local device's display
     * rotation is read straight from the WindowManager; a remote one is asked via
     * the input subsystem (SurfaceOrientation 0/2 = portrait, 1/3 = landscape).
     * Returns null when it cannot be determined.
     */
    private fun localDeviceLandscape(): Boolean? {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null
        val display = wm.defaultDisplay ?: return null
        return when (display.rotation) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> true
            Surface.ROTATION_0, Surface.ROTATION_180 -> false
            else -> null
        }
    }

    /**
     * The active refresh rate (Hz) of the target device's default display, used for
     * the "auto" FPS preset so the stream follows what the panel actually shows.
     * Returns null when it cannot be determined.
     */
    private suspend fun resolveDeviceRefreshRate(manager: AbsAdbConnectionManager): Int? = try {
        val out = Adb.runShell(manager, "dumpsys display", timeoutMs = 10_000)
        val activeId = Regex("mActiveModeId=(\\d+)").find(out)?.groupValues?.get(1)
        val modePattern = Regex("mode (\\d+): \\d+x\\d+@([\\d.]+)")
        val fps = if (activeId != null) {
            modePattern.findAll(out)
                .firstOrNull { it.groupValues[1] == activeId }
                ?.groupValues?.get(2)?.toFloatOrNull()?.toInt()
        } else {
            null
        }
        fps?.takeIf { it in 10..500 }
    } catch (e: Exception) {
        Log.w(TAG, "Could not resolve device refresh rate", e)
        null
    }

    private suspend fun remoteDeviceLandscape(manager: AbsAdbConnectionManager): Boolean? {
        return try {
            // No shell pipes here: Adb.runShell uses `exec:`, which does not run a shell.
            val out = Adb.runShell(manager, "dumpsys input", timeoutMs = 10_000)
            Regex("SurfaceOrientation\\s*:\\s*(\\d)").find(out)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?.let { it % 2 == 1 }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read device orientation", e)
            null
        }
    }

    /**
     * Resolves "auto" parts of the display spec from the target device: `wm size`
     * and `wm density` report the real screen (Override wins — that is what is
     * actually shown). Works identically for the local device and a remote one.
     * Auto orientation resolves to landscape for the DeX display.
     */
    private suspend fun resolveAutoSpec(
        manager: AbsAdbConnectionManager,
        spec: String
    ): String {
        return try {
            val parts = spec.split("/")
            val resPart = parts.getOrNull(0)?.trim()?.lowercase().orEmpty()
            val dpiPart = parts.getOrNull(1)?.trim()?.lowercase().orEmpty()

            var w = 0
            var h = 0
            var dpi = 0
            if (resPart.isBlank() || resPart == Prefs.AUTO) {
                val sizeOut = Adb.runShell(manager, "wm size")
                val sizeMatch = Regex("Override size: (\\d+)x(\\d+)").find(sizeOut)
                    ?: Regex("Physical size: (\\d+)x(\\d+)").find(sizeOut)
                if (sizeMatch == null) {
                    Log.w(TAG, "Could not parse wm size; falling back to 1920x1080")
                    return displaySpec.replace(Prefs.AUTO, "1920x1080").ifBlank { "1920x1080/240" }
                }
                w = sizeMatch.groupValues[1].toInt()
                h = sizeMatch.groupValues[2].toInt()
            } else {
                val dims = resPart.split("x")
                w = dims.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                h = dims.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
            }

            if (dpiPart.isBlank() || dpiPart == Prefs.AUTO) {
                val densityOut = Adb.runShell(manager, "wm density")
                val densityMatch = Regex("(?:Override|Physical) density: (\\d+)").find(densityOut)
                if (densityMatch == null) {
                    Log.w(TAG, "Could not parse wm density; falling back to 240")
                    return displaySpec.replace(Prefs.AUTO, "240").ifBlank { "1920x1080/240" }
                }
                dpi = densityMatch.groupValues[1].toInt()
            } else {
                dpi = dpiPart.toIntOrNull() ?: 0
            }

            when (Prefs.getRotation(context)) {
                Prefs.ROTATION_PORTRAIT -> if (w > h) { val t = w; w = h; h = t }
                Prefs.ROTATION_LANDSCAPE -> if (h > w) { val t = w; w = h; h = t }
                // Auto orientation = follow the device's actual current position.
                else -> {
                    val landscape = if (host == LOCAL_HOST) {
                        localDeviceLandscape() ?: remoteDeviceLandscape(manager)
                    } else {
                        remoteDeviceLandscape(manager) ?: localDeviceLandscape()
                    }
                    // Undetermined: keep the panel's native dimensions untouched.
                    if (landscape == true && h > w) { val t = w; w = h; h = t }
                    if (landscape == false && w > h) { val t = w; w = h; h = t }
                }
            }
            val resolved = "${w}x${h}/$dpi"
            Log.i(TAG, "Resolved display spec: $resolved (was: $spec)")
            resolved
        } catch (e: Exception) {
            Log.w(TAG, "Auto spec resolution failed; falling back to $displaySpec", e)
            displaySpec
        }
    }

    /**
     * Explicit orientation choice (portrait/landscape) also rotates the phone itself:
     * auto-rotate is switched off and the user rotation is pinned. The previous
     * values are remembered so stop() can restore them. Auto orientation leaves the
     * device alone.
     */
    private suspend fun applyForcedRotation(manager: AbsAdbConnectionManager) {
        val rotation = Prefs.getRotation(context)
        val userRotation = when (rotation) {
            Prefs.ROTATION_PORTRAIT -> "0"   // ROTATION_0
            Prefs.ROTATION_LANDSCAPE -> "1"  // ROTATION_90
            else -> return
        }
        try {
            savedAccelerometerRotation = Adb.runShell(manager, "settings get system accelerometer_rotation")
                .trim().takeIf { it.isNotEmpty() && it != "null" } ?: "1"
            savedUserRotation = Adb.runShell(manager, "settings get system user_rotation")
                .trim().takeIf { it.isNotEmpty() && it != "null" }
            Adb.runShell(manager, "settings put system accelerometer_rotation 0")
            Adb.runShell(manager, "settings put system user_rotation $userRotation")
            rotationForced = true
            Log.i(TAG, "Forced device rotation: $userRotation (was accel=${savedAccelerometerRotation}, user=${savedUserRotation})")
        } catch (e: Exception) {
            Log.w(TAG, "Could not force device rotation", e)
        }
    }

    /** Restores accelerometer_rotation/user_rotation captured by applyForcedRotation. */
    private suspend fun restoreRotation(manager: AbsAdbConnectionManager?) {
        if (!rotationForced) return
        rotationForced = false
        if (manager == null) return
        try {
            Adb.runShell(manager, "settings put system accelerometer_rotation ${savedAccelerometerRotation ?: "1"}")
            val user = savedUserRotation
            if (user != null) {
                Adb.runShell(manager, "settings put system user_rotation $user")
            } else {
                Adb.runShell(manager, "settings delete system user_rotation")
            }
            Log.i(TAG, "Restored device rotation (accel=${savedAccelerometerRotation}, user=$user)")
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore device rotation", e)
        }
    }

    private suspend fun connectWithRetry(
        manager: AbsAdbConnectionManager,
        socketName: String,
        retries: Int = CONNECT_RETRIES,
    ): AdbStream {
        var lastError: Exception? = null
        repeat(retries) {
            try {
                val stream = withTimeoutOrNull(3000L) {
                    runInterruptible { manager.openStream(socketName) }
                }
                if (stream != null) return stream
            } catch (e: Exception) {
                lastError = e
            }
            delay(CONNECT_RETRY_DELAY_MS)
        }
        throw IOException(
            context.getString(R.string.err_display_not_started, serverLogTail()),
            lastError
        )
    }

    private fun startServerLogReader(shell: AdbStream, onServerExit: () -> Unit) {
        Thread({
            try {
                val input = shell.openInputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val text = String(buffer, 0, read)
                    synchronized(serverLog) {
                        serverLog.append(text)
                        if (serverLog.length > 8192) serverLog.delete(0, serverLog.length - 8192)
                    }
                    parseDisplayId(text)
                    Log.i(TAG, "[server] ${text.trim()}")
                }
                // EOF: the server process exited on its own (e.g. codec unsupported).
                if (!stopped.get()) onServerExit()
            } catch (e: IOException) {
                // Stream closed on stop; done.
            }
        }, "localdex-server-log").start()
    }

    private fun parseDisplayId(logChunk: String) {
        if (displayId != -1) return
        val id = displayIdPattern.find(logChunk)?.groupValues?.get(1)?.toIntOrNull() ?: return
        displayId = id
        Log.i(TAG, "Virtual display id: $id")

        // Freeform is not activated on app-created virtual displays on this Android
        // generation, but the per-display windowing mode (checked before all desktop
        // mode heuristics in DisplayWindowSettings.getWindowingModeLocked) can simply
        // be forced. Mode 5 = WINDOWING_MODE_FREEFORM. Mirror mode touches the real
        // screen, so the windowing mode must be left alone there.
        if (mode == Prefs.MODE_DEX) {
            scope.launch {
                try {
                    val manager = this@ScrcpySession.manager ?: return@launch
                    Adb.runShell(manager, "wm set-display-windowing-mode -d $id 5")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not force freeform on display $id", e)
                }
            }
        }

        // If video is already running, re-emit so observers pick up the id.
        val current = _state.value
        if (current is State.Running) {
            _state.value = current.copy(displayId = id)
        }
    }

    private fun serverLogTail(): String = synchronized(serverLog) {
        serverLog.toString().trim().takeLast(500).ifEmpty { "(no output)" }
    }

    private fun errorForUser(e: Exception): String {
        return e.message ?: e.javaClass.simpleName
    }

    /** Idempotent; safe from any thread. Tears everything down, then reports [error]. */
    fun stop(error: String? = null) {
        if (!stopped.compareAndSet(false, true)) return

        scope.launch {
            videoDecoder?.stop()
            audioDecoder?.stop()
            controller?.stop()

            restoreRotation(manager)

            listOf(videoStream, audioStream, controlStream, shellStream).forEach { stream ->
                try {
                    stream?.close()
                } catch (e: Exception) {
                    // Best effort.
                }
            }

            try {
                manager?.close()
            } catch (e: Exception) {
                // Best effort.
            }

            _state.value = State.Stopped(error)
            if (current === this@ScrcpySession) current = null
            scope.cancel()
        }
    }
}
