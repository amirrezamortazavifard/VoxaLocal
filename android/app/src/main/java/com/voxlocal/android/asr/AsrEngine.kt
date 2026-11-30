package com.voxlocal.android.asr

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream

object AsrEngine {
    private const val TAG = "VoxaLocalASR"
    private const val ASR_ASSET = "models/en-fa.tzf.gz"
    private const val VAD_ASSET = "models/silero_vad.onnx.gz"
    const val ASR_FILENAME = "en-fa.tzf"
    const val VAD_FILENAME = "silero_vad.onnx"
    const val SAMPLE_RATE = 16000

    private val lock = Any()
    private var handle: Long = 0

    fun modelDir(context: Context): File = File(context.filesDir, "models").apply { mkdirs() }
    fun asrFile(context: Context): File = File(modelDir(context), ASR_FILENAME)
    fun vadFile(context: Context): File = File(modelDir(context), VAD_FILENAME)

    fun areModelsUnpacked(context: Context): Boolean {
        val asr = asrFile(context)
        val vad = vadFile(context)
        return asr.isFile && asr.length() > 1_000_000 && vad.isFile && vad.length() > 100_000
    }

    fun ensureModelsUnpacked(context: Context): Boolean {
        if (areModelsUnpacked(context)) return true
        return try {
            unpackGzipAsset(context, ASR_ASSET, asrFile(context))
            unpackGzipAsset(context, VAD_ASSET, vadFile(context))
            areModelsUnpacked(context)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unpack bundled models", e)
            false
        }
    }

    private fun unpackGzipAsset(context: Context, assetPath: String, destFile: File) {
        if (destFile.isFile && destFile.length() > 100_000) return
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        context.assets.open(assetPath).use { raw ->
            GZIPInputStream(raw).use { gz ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = gz.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }
        }
        if (destFile.exists()) destFile.delete()
        tmp.renameTo(destFile)
    }

    fun getHandle(context: Context): Long {
        synchronized(lock) {
            if (handle != 0L) return handle
            if (!ensureModelsUnpacked(context)) return 0L
            val loaded = NativeAsr.nativeLoad(
                asrFile(context).absolutePath,
                vadFile(context).absolutePath
            )
            handle = loaded
            return loaded
        }
    }

    fun startSession(context: Context, langs: String, beam: Int = 1): Long {
        val h = getHandle(context)
        if (h == 0L) return 0L
        return NativeAsr.nativeStartSession(h, langs, beam)
    }

    fun pushAudio(sessionHandle: Long, pcm: FloatArray): String {
        if (sessionHandle == 0L) return """{"commit":"","partial":""}"""
        return NativeAsr.nativePushAudio(sessionHandle, pcm)
    }

    fun finishSession(sessionHandle: Long): String {
        if (sessionHandle == 0L) return """{"commit":"","partial":""}"""
        return NativeAsr.nativeFinishSession(sessionHandle)
    }

    fun freeSession(sessionHandle: Long) {
        if (sessionHandle != 0L) NativeAsr.nativeFreeSession(sessionHandle)
    }

    fun transcribeFilePcm(context: Context, pcm: FloatArray, langs: String, beam: Int = 4): String {
        val h = getHandle(context)
        if (h == 0L) return ""
        return NativeAsr.nativeTranscribeFile(h, pcm, langs, beam)
    }
}
