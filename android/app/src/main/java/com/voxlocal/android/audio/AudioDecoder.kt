package com.voxlocal.android.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

object AudioDecoder {
    private const val TARGET_RATE = 16000

    /**
     * Decodes any Android-supported audio/video URI into 16 kHz mono FloatArray [-1.0, 1.0].
     * Uses ParcelFileDescriptor for reliable access across all content:// providers.
     */
    fun decodeTo16kMono(context: Context, uri: Uri): FloatArray {
        val extractor = MediaExtractor()
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Cannot open selected audio file.")

        try {
            extractor.setDataSource(pfd.fileDescriptor)

            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            require(trackIndex >= 0 && format != null) { "No audio track found in selected file." }
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var actualRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var actualChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                1
            }
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            }

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcmBytes = ByteArrayOutputStream(256 * 1024)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            try {
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(
                                    inIdx, 0, sampleSize, extractor.sampleTime, 0
                                )
                                extractor.advance()
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx >= 0 -> {
                            if (info.size > 0) {
                                val outBuf = codec.getOutputBuffer(outIdx)!!
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val chunk = ByteArray(info.size)
                                outBuf.get(chunk)
                                pcmBytes.write(chunk)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = codec.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                actualRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                actualChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }

            val raw = pcmBytes.toByteArray()
            require(raw.isNotEmpty()) { "Decoded audio stream is empty." }
            val mono = bytesToMonoFloat(raw, actualChannels, pcmEncoding)
            return if (actualRate == TARGET_RATE) mono else resampleLinear(mono, actualRate, TARGET_RATE)
        } finally {
            runCatching { extractor.release() }
            runCatching { pfd.close() }
        }
    }

    fun computeWaveformPeaks(samples: FloatArray, numBars: Int = 56): FloatArray {
        if (samples.isEmpty() || numBars <= 0) return FloatArray(numBars.coerceAtLeast(1)) { 0.2f }
        val chunkSize = max(1, samples.size / numBars)
        val raw = FloatArray(numBars)
        var maxVal = 0.001f
        for (i in 0 until numBars) {
            val start = i * chunkSize
            val end = ((i + 1) * chunkSize).coerceAtMost(samples.size)
            if (start >= samples.size) break
            var peak = 0f
            for (j in start until end) {
                val a = abs(samples[j])
                if (a > peak) peak = a
            }
            raw[i] = peak
            if (peak > maxVal) maxVal = peak
        }
        return FloatArray(numBars) { idx ->
            0.15f + (raw[idx] / maxVal).coerceIn(0f, 1f) * 0.85f
        }
    }

    private fun bytesToMonoFloat(bytes: ByteArray, channels: Int, pcmEncoding: Int): FloatArray {
        val isFloat = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val totalSamples = bytes.size / bytesPerSample
        val frames = totalSamples / channels
        val out = FloatArray(frames)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += if (isFloat) bb.float else (bb.short.toFloat() / 32768f)
            }
            out[i] = (sum / channels).coerceIn(-1f, 1f)
        }
        return out
    }

    private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (input.isEmpty() || srcRate <= 0) return input
        val outLen = ((input.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt()
            val frac = (pos - idx).toFloat()
            val s0 = input[idx.coerceIn(0, input.lastIndex)]
            val s1 = input[(idx + 1).coerceIn(0, input.lastIndex)]
            out[i] = s0 + (s1 - s0) * frac
        }
        return out
    }
}
