package com.localdex

import android.content.Context

object Prefs {
    private const val PREFS_NAME = "localdex_prefs"
    private const val KEY_HAS_PAIRED = "has_paired_before"
    private const val KEY_RESOLUTION = "resolution"
    private const val KEY_DPI = "dpi"
    private const val KEY_ROTATION = "rotation"
    private const val KEY_VIDEO_BITRATE = "video_bitrate"
    private const val KEY_MAX_FPS = "max_fps"
    private const val KEY_VIDEO_CODEC = "video_codec"
    private const val KEY_AUDIO_OUTPUT = "audio_output"
    private const val KEY_REMOTE_ENABLED = "remote_enabled"
    private const val KEY_REMOTE_HOST = "remote_host"
    private const val KEY_REMOTE_ADB_PORT = "remote_adb_port"
    private const val KEY_SESSION_MODE = "session_mode"
    private const val KEY_FREEFORM_SET = "freeform_set"

    /** "auto" = resolved from the target device (wm size / wm density). */
    const val DEFAULT_RESOLUTION = "auto"
    const val DEFAULT_DPI = "auto"
    const val AUTO = "auto"

    /** Smart default: the FPS cap follows the target device's refresh rate. */
    const val FPS_AUTO = -1

    /** 0 = uncapped: the frame rate is not limited by scrcpy at all. */
    const val FPS_NO_LIMIT = 0

    /** Smart default bitrate cap: the encoder clamps to what it supports. */
    const val BITRATE_AUTO = 0

    /** -1 = explicitly unlimited: pass a very high bitrate to the encoder. */
    const val BITRATE_NO_LIMIT = -1

    /** The bitrate passed for "no limit": far beyond any wireless link; the encoder clamps. */
    const val NO_LIMIT_BITRATE = 500_000_000

    /** Blank = auto: the current default (h264) is passed to the server. */
    const val CODEC_AUTO = ""

    const val ROTATION_AUTO = ""
    const val ROTATION_PORTRAIT = "portrait"
    const val ROTATION_LANDSCAPE = "landscape"

    const val MODE_DEX = "dex"
    const val MODE_MIRROR = "mirror"

    /** Audio output: stay on the phone, or stream it to the viewing device. */
    const val AUDIO_PHONE = "phone"
    const val AUDIO_STREAM = "stream"

    /** "Maximum" bitrate: the encoder clamps to what it supports. */
    const val MAX_BITRATE = 100_000_000

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Older saves may contain a localized "Авто"/"Auto" instead of the canonical
     * "auto": normalize on read so the auto detection in the session never breaks
     * (Cyrillic "авто" does not match Latin "auto" even case-insensitively).
     */
    private fun normalizeAuto(value: String): String {
        val v = value.trim()
        return if (v.equals(AUTO, true) || v.equals("авто", true)) AUTO else v
    }

    fun hasPairedBefore(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HAS_PAIRED, false)

    fun setHasPairedBefore(context: Context) {
        prefs(context).edit().putBoolean(KEY_HAS_PAIRED, true).apply()
    }

    fun getResolution(context: Context): String =
        normalizeAuto(prefs(context).getString(KEY_RESOLUTION, DEFAULT_RESOLUTION) ?: DEFAULT_RESOLUTION)

    fun setResolution(context: Context, resolution: String) {
        prefs(context).edit().putString(KEY_RESOLUTION, normalizeAuto(resolution)).apply()
    }

    fun getDpi(context: Context): String =
        normalizeAuto(prefs(context).getString(KEY_DPI, DEFAULT_DPI) ?: DEFAULT_DPI)

    fun setDpi(context: Context, dpi: String) {
        prefs(context).edit().putString(KEY_DPI, normalizeAuto(dpi)).apply()
    }

    fun getRotation(context: Context): String =
        prefs(context).getString(KEY_ROTATION, ROTATION_AUTO) ?: ROTATION_AUTO

    fun setRotation(context: Context, rotation: String) {
        prefs(context).edit().putString(KEY_ROTATION, rotation).apply()
    }

    /**
     * Full scrcpy display spec: WIDTHxHEIGHT/DPI. "auto" parts are passed through so
     * [ScrcpySession][com.localdex.scrcpy.ScrcpySession] resolves them from the target
     * device. Dimensions are swapped when the chosen orientation contradicts them;
     * Auto orientation means landscape for the DeX display.
     */
    fun getDisplaySpec(context: Context): String {
        val res = getResolution(context)
        val dims = res.lowercase().split("x")
        val spec = if (dims.size == 2) {
            val w = dims[0].trim().toIntOrNull()
            val h = dims[1].trim().toIntOrNull()
            val rotated = when (getRotation(context)) {
                ROTATION_PORTRAIT -> if (w != null && h != null && w > h) "${h}x${w}" else res
                ROTATION_LANDSCAPE, ROTATION_AUTO ->
                    if (w != null && h != null && h > w) "${h}x${w}" else res
                else -> res
            }
            rotated
        } else {
            res
        }
        return "$spec/${getDpi(context)}"
    }

    fun getVideoBitrate(context: Context): Int =
        prefs(context).getInt(KEY_VIDEO_BITRATE, BITRATE_AUTO)

    fun setVideoBitrate(context: Context, bitrate: Int) {
        prefs(context).edit().putInt(KEY_VIDEO_BITRATE, bitrate).apply()
    }

    /** Auto bitrate = near-unlimited (the link is loopback or local Wi-Fi). */
    fun isBitrateAuto(context: Context): Boolean = getVideoBitrate(context) == BITRATE_AUTO

    fun getMaxFps(context: Context): Int =
        prefs(context).getInt(KEY_MAX_FPS, FPS_AUTO)

    fun setMaxFps(context: Context, fps: Int) {
        prefs(context).edit().putInt(KEY_MAX_FPS, fps).apply()
    }

    fun getVideoCodec(context: Context): String =
        prefs(context).getString(KEY_VIDEO_CODEC, CODEC_AUTO) ?: CODEC_AUTO

    fun setVideoCodec(context: Context, codec: String) {
        prefs(context).edit().putString(KEY_VIDEO_CODEC, codec).apply()
    }

    fun getAudioOutput(context: Context): String =
        prefs(context).getString(KEY_AUDIO_OUTPUT, AUDIO_PHONE) ?: AUDIO_PHONE

    fun setAudioOutput(context: Context, output: String) {
        prefs(context).edit().putString(KEY_AUDIO_OUTPUT, output).apply()
    }

    fun isRemoteEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REMOTE_ENABLED, false)

    fun setRemoteEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REMOTE_ENABLED, enabled).apply()
    }

    fun getRemoteHost(context: Context): String =
        prefs(context).getString(KEY_REMOTE_HOST, "") ?: ""

    fun setRemoteHost(context: Context, host: String) {
        prefs(context).edit().putString(KEY_REMOTE_HOST, host).apply()
    }

    fun getRemoteAdbPort(context: Context): Int =
        prefs(context).getInt(KEY_REMOTE_ADB_PORT, 0)

    fun setRemoteAdbPort(context: Context, port: Int) {
        prefs(context).edit().putInt(KEY_REMOTE_ADB_PORT, port).apply()
    }

    fun getSessionMode(context: Context): String =
        prefs(context).getString(KEY_SESSION_MODE, MODE_DEX) ?: MODE_DEX

    fun setSessionMode(context: Context, mode: String) {
        prefs(context).edit().putString(KEY_SESSION_MODE, mode).apply()
    }

    fun isFreeformSet(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FREEFORM_SET, false)

    fun setFreeformSet(context: Context) {
        prefs(context).edit().putBoolean(KEY_FREEFORM_SET, true).apply()
    }
}
