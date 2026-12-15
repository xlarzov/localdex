package com.localdex.scrcpy

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads the scrcpy audio stream (audio_codec=aac, send_dummy_byte=false), decodes
 * it and plays it on the viewing device.
 *
 * Wire format mirrors the video stream: [4B codec id] then packets with a 12-byte
 * header ([8B pts+flags][4B size][payload]); bit62 marks the AudioSpecificConfig
 * packet. Failures are non-fatal: the session keeps running without sound.
 */
class AudioDecoder(private val input: InputStream) {

    companion object {
        private const val TAG = "AudioDecoder"

        private const val FLAG_CONFIG = 1L shl 62
        private const val PTS_MASK = (1L shl 61) - 1

        private const val MAX_PACKET = 1 shl 20
    }

    private val running = AtomicBoolean(true)

    private var codec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null

    private val thread = Thread({ run() }, "localdex-audio")

    fun start() {
        thread.start()
    }

    fun stop() {
        running.set(false)
        thread.interrupt()
        try {
            input.close()
        } catch (_: IOException) {
            // Closing is what unblocks the reader.
        }
    }

    private fun run() {
        var decoder: MediaCodec? = null
        try {
            val dis = DataInputStream(input)

            val idBytes = ByteArray(4)
            dis.readFully(idBytes)
            Log.i(TAG, "Audio codec id: ${idBytes.joinToString("") { "%02x".format(it) }}")

            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2
            )
            decoder.configure(format, null, null, 0)
            decoder.start()
            codec = decoder

            val header = ByteArray(12)
            val info = MediaCodec.BufferInfo()
            while (running.get()) {
                dis.readFully(header)
                val ptsAndFlags = readLong(header, 0)
                val size = readInt(header, 8)
                if (size <= 0 || size > MAX_PACKET) {
                    throw IOException("Implausible audio packet size $size")
                }
                val payload = ByteArray(size)
                dis.readFully(payload)

                val index = decoder.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer = decoder.getInputBuffer(index) ?: continue
                    buffer.clear()
                    buffer.put(payload)
                    val flags =
                        if ((ptsAndFlags and FLAG_CONFIG) != 0L) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                    decoder.queueInputBuffer(index, 0, size, ptsAndFlags and PTS_MASK, flags)
                }

                drain(decoder, info)
            }
        } catch (e: Exception) {
            if (running.get()) Log.w(TAG, "Audio stream ended", e)
        } finally {
            try {
                decoder?.stop()
            } catch (_: IllegalStateException) {
            }
            try {
                decoder?.release()
            } catch (_: Exception) {
            }
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
            audioTrack = null
        }
    }

    private fun drain(decoder: MediaCodec, info: MediaCodec.BufferInfo) {
        while (running.get()) {
            when (val index = decoder.dequeueOutputBuffer(info, 100_000)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val of = decoder.outputFormat
                    setupTrack(
                        of.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    )
                }
                else -> {
                    if (index < 0) return
                    val buffer = decoder.getOutputBuffer(index) ?: return
                    val track = audioTrack
                    if (track != null && info.size > 0) {
                        track.write(buffer, info.size, AudioTrack.WRITE_BLOCKING)
                    }
                    decoder.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    private fun setupTrack(sampleRate: Int, channels: Int) {
        audioTrack?.release()
        val channelMask =
            if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(minBuffer * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack?.play()
        Log.i(TAG, "Audio track started: ${sampleRate}Hz x$channels")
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
