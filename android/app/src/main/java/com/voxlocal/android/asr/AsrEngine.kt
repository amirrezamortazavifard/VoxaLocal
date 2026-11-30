package com.voxlocal.android.asr

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

data class InstalledModel(
    val filename: String,
    val sizeBytes: Long,
    val isActive: Boolean
)

object AsrEngine {
    private const val TAG = "VoxaLocalASR"
    private const val PREFS = "voxalocal_models"
    private const val KEY_ACTIVE_MODEL = "active_asr_filename"

    private val ASR_ASSETS = listOf("models/en-fa.tzf", "models/en-fa.tzf.gz")
    private val VAD_ASSETS = listOf("models/silero_vad.onnx", "models/silero_vad.onnx.gz")
    const val DEFAULT_ASR_FILENAME = "en-fa.tzf"
    const val VAD_FILENAME = "silero_vad.onnx"
    const val SAMPLE_RATE = 16000

    private val lock = Any()
    private var handle: Long = 0
    private var loadedFilename: String? = null

    fun modelDir(context: Context): File = File(context.filesDir, "models").apply { mkdirs() }

    fun getActiveModelFilename(context: Context): String {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_MODEL, DEFAULT_ASR_FILENAME)
            ?.trim()
            .orEmpty()
        val candidate = File(modelDir(context), saved)
        return if (saved.isNotEmpty() && candidate.isFile) saved else DEFAULT_ASR_FILENAME
    }

    fun asrFile(context: Context): File = File(modelDir(context), getActiveModelFilename(context))
    fun vadFile(context: Context): File = File(modelDir(context), VAD_FILENAME)

    fun areModelsUnpacked(context: Context): Boolean {
        val asr = asrFile(context)
        val vad = vadFile(context)
        return asr.isFile && asr.length() > 1_000_000 && vad.isFile && vad.length() > 100_000
    }

    fun listInstalledModels(context: Context): List<InstalledModel> {
        val active = getActiveModelFilename(context)
        return modelDir(context)
            .listFiles { f -> f.isFile && f.name.endsWith(".tzf") }
            ?.sortedBy { it.name }
            ?.map { InstalledModel(it.name, it.length(), it.name == active) }
            ?: emptyList()
    }

    fun setActiveModel(context: Context, filename: String): Boolean {
        val target = File(modelDir(context), filename)
        if (!target.isFile) return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_MODEL, filename)
            .apply()
        synchronized(lock) {
            if (handle != 0L && loadedFilename != filename) {
                NativeAsr.nativeFree(handle)
                handle = 0L
                loadedFilename = null
            }
        }
        return getHandle(context) != 0L
    }

    fun deleteInstalledModel(context: Context, filename: String): Boolean {
        val all = listInstalledModels(context)
        if (all.size <= 1) return false
        val target = File(modelDir(context), filename)
        if (!target.isFile) return false
        val wasActive = getActiveModelFilename(context) == filename
        val deleted = target.delete()
        if (deleted && wasActive) {
            val fallback = listInstalledModels(context).firstOrNull()?.filename ?: DEFAULT_ASR_FILENAME
            setActiveModel(context, fallback)
        }
        return deleted
    }

    fun ensureModelsUnpacked(context: Context): Boolean {
        if (areModelsUnpacked(context)) return true
        return try {
            unpackAssetCandidates(context, ASR_ASSETS, File(modelDir(context), DEFAULT_ASR_FILENAME))
            unpackAssetCandidates(context, VAD_ASSETS, vadFile(context))
            areModelsUnpacked(context)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to unpack bundled models", e)
            false
        }
    }

    private fun openFirstAsset(context: Context, candidates: List<String>): InputStream {
        for (path in candidates) {
            try {
                return context.assets.open(path)
            } catch (_: FileNotFoundException) {
                // Try next
            }
        }
        throw FileNotFoundException("None of the asset paths found: $candidates")
    }

    private fun unpackAssetCandidates(context: Context, candidates: List<String>, destFile: File) {
        if (destFile.isFile && destFile.length() > 100_000) return
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        BufferedInputStream(openFirstAsset(context, candidates), 32 * 1024).use { bis ->
            bis.mark(4)
            val b0 = bis.read()
            val b1 = bis.read()
            bis.reset()
            val isGzip = (b0 == 0x1F && b1 == 0x8B)
            val src: InputStream = if (isGzip) GZIPInputStream(bis) else bis
            src.use { stream ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = stream.read(buf)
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
            val activeName = getActiveModelFilename(context)
            if (handle != 0L && loadedFilename == activeName) return handle
            if (handle != 0L) {
                NativeAsr.nativeFree(handle)
                handle = 0L
                loadedFilename = null
            }
            if (!ensureModelsUnpacked(context)) return 0L
            val loaded = NativeAsr.nativeLoad(
                asrFile(context).absolutePath,
                vadFile(context).absolutePath
            )
            if (loaded != 0L) {
                handle = loaded
                loadedFilename = activeName
            }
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

    fun startFileTranscription(context: Context, pcm: FloatArray, langs: String, beam: Int = 4): Long {
        val h = getHandle(context)
        if (h == 0L) return 0L
        return NativeAsr.nativeStartFileTranscription(h, pcm, langs, beam)
    }

    fun nextFilePiece(jobHandle: Long): String {
        if (jobHandle == 0L) return """{"done":true,"progress":1.0,"currentSecs":0.0,"totalSecs":0.0,"words":[]}"""
        return NativeAsr.nativeNextFilePiece(jobHandle)
    }

    fun freeFileJob(jobHandle: Long) {
        if (jobHandle != 0L) NativeAsr.nativeFreeFileJob(jobHandle)
    }
}
