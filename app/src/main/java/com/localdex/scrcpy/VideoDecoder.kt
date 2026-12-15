package com.localdex.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch

/**
 * Reads the scrcpy v4.1 video stream and decodes it onto a [Surface].
 *
 * Stream layout (send_dummy_byte=false, send_device_meta=false, defaults otherwise):
 *   [4B codec id ("h264")]
 *   then packets, each starting with a 12-byte header:
 *     - session packet (MSB of first byte set): [4B flags][4B width][4B height], no payload
 *     - frame packet: [8B pts+flags][4B size][size bytes of H.264]
 *       flags: bit62 = codec config (SPS/PPS), bit61 = key frame
 */
class VideoDecoder(
    private val input: InputStream,
    private val codecName: String = "h264",
    private val onVideoSize: (Int, Int) -> Unit,
    private val onFatal: (String) -> Unit,
    private val onCodecUnsupported: (String) -> Unit,
) {
    companion object {
        private const val TAG = "VideoDecoder"

        private const val CODEC_ID_H264 = 0x68323634
        private const val CODEC_ID_H265 = 0x68323635
        private const val CODEC_ID_AV1 = 0x61763031 // "av01"
        private const val FLAG_CONFIG = 1L shl 62

        private const val PTS_MASK = (1L shl 61) - 1
    }

    private val expectedCodecId = when (codecName) {
        "h265" -> CODEC_ID_H265
        "av1" -> CODEC_ID_AV1
        else -> CODEC_ID_H264
    }
    private val mimeType = when (codecName) {
        "h265" -> MediaFormat.MIMETYPE_VIDEO_HEVC
        "av1" -> "video/av01" // MIMETYPE_VIDEO_AV1 needs API 31; decode failure falls back anyway
        else -> MediaFormat.MIMETYPE_VIDEO_AVC
    }

    @Volatile
    private var surface: Surface? = null
    private val surfaceLatch = CountDownLatch(1)

    @Volatile
    private var renderEnabled = false

    @Volatile
    private var running = true

    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null

    private var videoWidth = 0
    private var videoHeight = 0
    private var needsReconfigure = false

    /**
     * Reusable frame payload buffer: allocating a fresh ByteArray per frame
     * (hundreds per second at high fps) causes GC pauses that show up as
     * micro-stutter. Grown on demand, never shrunk.
     */
    private var frameBuffer = ByteArray(1 shl 20)

    private val readerThread = Thread({
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Exception) {
        }
        runReader()
    }, "localdex-video")

    fun start() {
        readerThread.start()
    }

    /** Must be called (once the viewer's surface exists) before decoding can begin. */
    fun setSurface(surface: Surface) {
        this.surface = surface
        val currentCodec = codec
        if (currentCodec != null) {
            // Viewer came back after being backgrounded: point the codec at the new surface.
            try {
                currentCodec.setOutputSurface(surface)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Could not switch output surface", e)
            }
        }
        renderEnabled = true
        surfaceLatch.countDown()
    }

    /** The viewer's surface is going away; keep decoding but stop rendering. */
    fun clearSurface() {
        renderEnabled = false
    }

    fun stop() {
        running = false
        readerThread.interrupt()
        try {
            input.close()
        } catch (e: IOException) {
            // Closing is what unblocks the reader; nothing to do.
        }
    }

    private fun runReader() {
        try {
            val dis = DataInputStream(input)

            val codecId = dis.readInt()
            if (codecId != expectedCodecId) {
                throw CodecMismatchException("Unexpected codec id 0x${Integer.toHexString(codecId)}")
            }

            val header = ByteArray(12)
            while (running) {
                dis.readFully(header)

                if ((header[0].toInt() and 0x80) != 0) {
                    // Session packet: capture (re)started, possibly with a new size.
                    val width = readInt(header, 4)
                    val height = readInt(header, 8)
                    Log.i(TAG, "Video session: ${width}x$height")
                    if (videoWidth != 0 && (width != videoWidth || height != videoHeight)) {
                        needsReconfigure = true
                    }
                    videoWidth = width
                    videoHeight = height
                    onVideoSize(width, height)
                    continue
                }

                val ptsAndFlags = readLong(header, 0)
                val size = readInt(header, 8)
                if (size <= 0 || size > 16 * 1024 * 1024) {
                    throw IOException("Implausible packet size $size — stream out of sync")
                }
                if (size > frameBuffer.size) {
                    frameBuffer = ByteArray(size)
                }
                dis.readFully(frameBuffer, 0, size)

                val isConfig = (ptsAndFlags and FLAG_CONFIG) != 0L
                if (isConfig) {
                    // Config packets (SPS/PPS) open every capture session; this is the
                    // safe moment to (re)create the codec.
                    surfaceLatch.await()
                    if (codec == null || needsReconfigure) {
                        recreateCodec()
                        needsReconfigure = false
                    }
                    submit(frameBuffer, 0, size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                } else if (codec != null) {
                    submit(frameBuffer, 0, size, ptsAndFlags and PTS_MASK, 0)
                }
            }
        } catch (e: CodecMismatchException) {
            if (running) {
                Log.w(TAG, "Codec mismatch: ${e.message}")
                onCodecUnsupported(e.message ?: "Codec mismatch")
            }
        } catch (e: Exception) {
            if (running) {
                Log.e(TAG, "Video stream ended", e)
                onFatal(e.message ?: "stream error")
            }
        } finally {
            releaseCodec()
        }
    }

    /** Marks a failure that a different codec could fix. */
    private class CodecMismatchException(message: String) : IOException(message)

    private fun recreateCodec() {
        releaseCodec()

        val format = MediaFormat.createVideoFormat(mimeType, videoWidth, videoHeight)
        // Minimize decoder-side latency: do not let the codec buffer frames deep
        // in its pipeline (API 30+; ignored gracefully where unsupported).
        try {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        } catch (_: Exception) {
        }
        val newCodec = try {
            MediaCodec.createDecoderByType(mimeType)
        } catch (e: Exception) {
            // No hardware/software decoder for this mime type on the phone.
            running = false
            onCodecUnsupported("No decoder for $mimeType: ${e.message}")
            return
        }
        try {
            newCodec.configure(format, surface, null, 0)
            newCodec.start()
        } catch (e: Exception) {
            running = false
            newCodec.release()
            onCodecUnsupported("Cannot configure $mimeType: ${e.message}")
            return
        }
        codec = newCodec

        outputThread = Thread({
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Exception) {
            }
            drainOutput(newCodec)
        }, "localdex-video-out").also { it.start() }
    }

    private fun submit(data: ByteArray, offset: Int, length: Int, ptsUs: Long, flags: Int) {
        val currentCodec = codec ?: return
        while (running) {
            val index = currentCodec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = currentCodec.getInputBuffer(index) ?: continue
                buffer.clear()
                buffer.put(data, offset, length)
                currentCodec.queueInputBuffer(index, 0, length, ptsUs, flags)
                return
            }
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val index = codec.dequeueOutputBuffer(info, 50_000)
                if (index >= 0) {
                    if (renderEnabled) {
                        // Render at the next vsync unconditionally: pacing by the
                        // encoder PTS only reproduces its capture jitter (the stream
                        // has no audio, so there is no A/V sync to preserve).
                        codec.releaseOutputBuffer(index, System.nanoTime())
                    } else {
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            }
        } catch (e: IllegalStateException) {
            // Codec was released under us during stop/reconfigure; expected.
        }
    }

    private fun releaseCodec() {
        val oldCodec = codec
        codec = null
        outputThread?.interrupt()
        outputThread = null
        if (oldCodec != null) {
            try {
                oldCodec.stop()
            } catch (e: IllegalStateException) {
                // Already stopped.
            }
            oldCodec.release()
        }
    }

    private fun readInt(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xff) shl 24) or
            ((data[offset + 1].toInt() and 0xff) shl 16) or
            ((data[offset + 2].toInt() and 0xff) shl 8) or
            (data[offset + 3].toInt() and 0xff)
    }

    private fun readLong(data: ByteArray, offset: Int): Long {
        return (readInt(data, offset).toLong() shl 32) or
            (readInt(data, offset + 4).toLong() and 0xffffffffL)
    }
}
