package com.hazbu.xcam.core.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.core.net.toUri
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Hardware/framework-based audio decoder that extracts PCM 16-bit audio from the video source,
 * providing streaming audio samples for AudioRecord replacement (aligned with CamSwap).
 */
class MediaCodecAudioDecoder(
    private val context: Context,
    private val mediaPath: String,
    private val logAction: (String) -> Unit
) {
    @Volatile
    private var isRunning = false
    private var decodeThread: Thread? = null

    private val pcmQueue = ConcurrentLinkedQueue<ByteArray>()
    private var currentPcmChunk: ByteArray? = null
    private var currentPcmOffset = 0

    // Resampling state: pending decoded (source-format) PCM samples + fractional read position.
    private val srcBuf = ArrayList<Short>(65536)
    private var srcPos = 0.0

    @Volatile
    var sampleRate = 44100
        private set

    @Volatile
    var channelCount = 2
        private set

    fun start() {
        if (isRunning) return
        isRunning = true
        decodeThread = Thread({ decodeLoop() }, "xCam-AudioDecoder").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        isRunning = false
        decodeThread?.interrupt()
        try {
            decodeThread?.join(500)
        } catch (_: InterruptedException) {}
        decodeThread = null
        pcmQueue.clear()
        currentPcmChunk = null
        currentPcmOffset = 0
    }

    private fun decodeLoop() {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null

        try {
            extractor = MediaExtractor().apply {
                setDataSource(context, mediaPath.toUri(), null)
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }

            if (audioTrackIndex == -1 || audioFormat == null) {
                logAction("[AUDIO-DECODER] No audio track found in $mediaPath")
                return
            }

            extractor.selectTrack(audioTrackIndex)
            sampleRate = audioFormat.runCatching { getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(44100)
            channelCount = audioFormat.runCatching { getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(2)

            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(audioFormat, null, null, 0)
                start()
            }

            val bufferInfo = MediaCodec.BufferInfo()
            val timeoutUs = 10_000L

            while (isRunning) {
                if (pcmQueue.size > 50) {
                    Thread.sleep(20)
                    continue
                }

                val inIndex = codec.dequeueInputBuffer(timeoutUs)
                if (inIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inIndex)
                    if (inputBuffer != null) {
                        var sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            sampleSize = extractor.readSampleData(inputBuffer, 0)
                        }

                        if (sampleSize > 0) {
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                sampleSize,
                                extractor.sampleTime,
                                0
                            )
                            extractor.advance()
                        } else {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, 0)
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                if (outIndex >= 0) {
                    val outputBuffer = codec.getOutputBuffer(outIndex)
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        outputBuffer.position(bufferInfo.offset)
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        val chunk = ByteArray(bufferInfo.size)
                        outputBuffer.get(chunk)
                        pcmQueue.add(chunk)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            logAction("[AUDIO-DECODER] Error: ${e.message}")
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    /**
     * Reads decoded PCM audio into the target buffer, converting the decoded
     * format (sampleRate/channelCount) into the consuming app's AudioRecord format.
     * Linear resampling + channel up/down-mix. Returns true if data was written.
     */
    fun readBytes(
        target: ByteArray,
        offset: Int,
        length: Int,
        dstRate: Int = sampleRate,
        dstChannels: Int = channelCount
    ): Boolean {
        // Pull all queued decoded chunks into the working source buffer.
        while (true) {
            val chunk = pcmQueue.poll() ?: break
            var i = 0
            while (i + 1 < chunk.size) {
                val s = (((chunk[i + 1].toInt() and 0xFF) shl 8) or (chunk[i].toInt() and 0xFF)).toShort()
                srcBuf.add(s)
                i += 2
            }
        }

        val srcCh = if (channelCount > 0) channelCount else 2
        val dstCh = if (dstChannels > 0) dstChannels else 2
        val srcR = if (sampleRate > 0) sampleRate else 44100
        val dstR = if (dstRate > 0) dstRate else srcR

        val bytesPerFrame = dstCh * 2
        var written = 0

        while (written < length) {
            if (length - written < bytesPerFrame) break

            val srcFrames = srcBuf.size / srcCh
            val fi = srcPos.toInt()
            if (fi + 1 >= srcFrames) break

            val frac = srcPos - fi
            val base = fi * srcCh
            val next = (fi + 1) * srcCh

            for (ch in 0 until dstCh) {
                val a: Int
                val b: Int
                when {
                    srcCh == 1 -> {
                        a = srcBuf[base].toInt()
                        b = srcBuf[next].toInt()
                    }
                    srcCh == 2 && dstCh == 1 -> {
                        a = (srcBuf[base].toInt() + srcBuf[base + 1].toInt()) / 2
                        b = (srcBuf[next].toInt() + srcBuf[next + 1].toInt()) / 2
                    }
                    else -> {
                        a = srcBuf[base + ch].toInt()
                        b = srcBuf[next + ch].toInt()
                    }
                }

                val v = (a + ((b - a) * frac)).toInt().toShort()
                val idx = offset + written
                target[idx] = (v.toInt() and 0xFF).toByte()
                target[idx + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
                written += 2
            }
            srcPos += srcR.toDouble() / dstR
        }

        // Trim fully-consumed source frames so the buffer stays bounded.
        val consumed = srcPos.toInt()
        if (consumed > 0) {
            val toRemove = consumed * srcCh
            if (toRemove < srcBuf.size) {
                srcBuf.subList(0, toRemove).clear()
                srcPos -= consumed
            } else {
                srcBuf.clear()
                srcPos = 0.0
            }
        }

        if (written > 0) {
            if (written < length) {
                target.fill(0, offset + written, offset + length)
            }
            return true
        }
        return false
    }

    /**
     * Reads decoded PCM audio as 16-bit shorts into target buffer.
     */
    fun readShorts(
        target: ShortArray,
        offset: Int,
        length: Int,
        dstRate: Int = sampleRate,
        dstChannels: Int = channelCount
    ): Boolean {
        val byteLen = length * 2
        val tempBytes = ByteArray(byteLen)
        if (!readBytes(tempBytes, 0, byteLen, dstRate, dstChannels)) return false

        for (i in 0 until length) {
            val low = tempBytes[i * 2].toInt() and 0xFF
            val high = tempBytes[i * 2 + 1].toInt()
            target[offset + i] = ((high shl 8) or low).toShort()
        }
        return true
    }

    /**
     * Reads decoded PCM audio directly into ByteBuffer.
     */
    fun readByteBuffer(
        target: ByteBuffer,
        length: Int,
        dstRate: Int = sampleRate,
        dstChannels: Int = channelCount
    ): Boolean {
        val tempBytes = ByteArray(length)
        if (!readBytes(tempBytes, 0, length, dstRate, dstChannels)) return false
        val currentPos = target.position()
        target.put(tempBytes, 0, length.coerceAtMost(target.remaining()))
        target.position(currentPos)
        return true
    }
}
