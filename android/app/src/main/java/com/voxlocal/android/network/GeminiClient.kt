package com.voxlocal.android.network

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class ExecutionMode(val id: String) {
    OFFLINE("offline"),
    ONLINE("online");

    companion object {
        fun fromId(id: String?): ExecutionMode =
            if (id == ONLINE.id) ONLINE else OFFLINE
    }
}

enum class GeminiPreset(val id: String) {
    GRAMMAR("grammar"),
    FORMAL("formal"),
    SUMMARIZE("summarize"),
    TRANSLATE_FA_EN("translate_fa_en"),
    CUSTOM("custom");

    fun instruction(customPrompt: String): String = when (this) {
        GRAMMAR -> "Correct punctuation, half-spaces (ZWNJ in Persian), spelling, and minor ASR recognition errors in the following transcript. Preserve the original language, meaning, and tone. Return ONLY the corrected text without commentary."
        FORMAL -> "Rewrite the following dictated transcript into clear, polite, formal business prose in the same language. Fix grammar and punctuation without inventing facts. Return ONLY the rewritten text."
        SUMMARIZE -> "Summarize the key points of the following transcript concisely as clean bullet points in the original language. Return ONLY the summary."
        TRANSLATE_FA_EN -> "If the transcript is mainly Persian, translate it into natural fluent English. If it is mainly English, translate it into natural fluent Persian with proper half-spaces (ZWNJ). Return ONLY the translation."
        CUSTOM -> customPrompt.trim().ifEmpty { GRAMMAR.instruction("") }
    }

    companion object {
        fun fromId(id: String?): GeminiPreset =
            entries.firstOrNull { it.id == id } ?: GRAMMAR
    }
}

data class GeminiTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String
)

object GeminiClient {
    private const val PREFS = "voxalocal_gemini"
    private const val KEY_API = "api_key"
    private const val KEY_MODEL = "model"
    private const val KEY_PRESET = "preset"
    private const val KEY_CUSTOM = "custom_prompt"
    private const val KEY_MODE = "exec_mode"
    const val DEFAULT_MODEL = "gemini-2.5-flash"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getApiKey(context: Context): String =
        prefs(context).getString(KEY_API, "")?.trim().orEmpty()

    fun hasApiKey(context: Context): Boolean = getApiKey(context).isNotEmpty()

    fun getMaskedApiKey(context: Context): String {
        val k = getApiKey(context)
        if (k.isEmpty()) return ""
        if (k.length <= 8) return "••••••••"
        return "${k.take(4)}••••${k.takeLast(4)}"
    }

    fun getModel(context: Context): String =
        prefs(context).getString(KEY_MODEL, DEFAULT_MODEL)?.trim().orEmpty().ifEmpty { DEFAULT_MODEL }

    fun getPreset(context: Context): GeminiPreset =
        GeminiPreset.fromId(prefs(context).getString(KEY_PRESET, GeminiPreset.GRAMMAR.id))

    fun getCustomPrompt(context: Context): String =
        prefs(context).getString(KEY_CUSTOM, "")?.trim().orEmpty()

    fun getExecutionMode(context: Context): ExecutionMode {
        if (!hasApiKey(context)) return ExecutionMode.OFFLINE
        return ExecutionMode.fromId(prefs(context).getString(KEY_MODE, ExecutionMode.OFFLINE.id))
    }

    fun setExecutionMode(context: Context, mode: ExecutionMode): Result<ExecutionMode> {
        if (mode == ExecutionMode.ONLINE && !hasApiKey(context)) {
            return Result.failure(IllegalStateException("GEMINI_KEY_REQUIRED"))
        }
        prefs(context).edit().putString(KEY_MODE, mode.id).apply()
        return Result.success(mode)
    }

    fun saveSettings(
        context: Context,
        newApiKey: String?,
        model: String,
        preset: GeminiPreset,
        customPrompt: String
    ): Result<Unit> {
        val editor = prefs(context).edit()
        val trimmedKey = newApiKey?.trim().orEmpty()
        if (trimmedKey.isNotEmpty()) {
            if (trimmedKey.any { it.isWhitespace() } || trimmedKey.length < 16) {
                return Result.failure(IllegalArgumentException("Invalid Gemini API key format."))
            }
            editor.putString(KEY_API, trimmedKey)
        }
        editor.putString(KEY_MODEL, model.trim().ifEmpty { DEFAULT_MODEL })
        editor.putString(KEY_PRESET, preset.id)
        editor.putString(KEY_CUSTOM, customPrompt.trim())
        editor.apply()
        return Result.success(Unit)
    }

    fun deleteApiKey(context: Context) {
        prefs(context).edit()
            .remove(KEY_API)
            .putString(KEY_MODE, ExecutionMode.OFFLINE.id)
            .apply()
    }

    fun testConnection(context: Context, candidateKey: String?, model: String): GeminiTestResult {
        val effectiveKey = candidateKey?.trim().orEmpty().ifEmpty { getApiKey(context) }
        val effectiveModel = model.trim().ifEmpty { getModel(context) }
        if (effectiveKey.length < 16 || effectiveKey.any { it.isWhitespace() }) {
            return GeminiTestResult(false, 0, "Invalid API key.")
        }

        val started = System.currentTimeMillis()
        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", "Reply with exactly the word: OK")))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", "ping")))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.0)
                put("maxOutputTokens", 512)
            })
        }

        return try {
            val reply = postGenerate(effectiveKey, effectiveModel, payload, readTimeoutMs = 20_000)
            val elapsed = System.currentTimeMillis() - started
            GeminiTestResult(true, elapsed, "OK ($reply)")
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - started
            GeminiTestResult(false, elapsed, e.message ?: "Connection failed")
        }
    }

    fun enhanceText(context: Context, text: String, presetOverride: GeminiPreset? = null): String {
        val key = getApiKey(context)
        require(key.isNotEmpty()) { "GEMINI_KEY_REQUIRED" }
        val model = getModel(context)
        val preset = presetOverride ?: getPreset(context)
        val instruction = preset.instruction(getCustomPrompt(context))

        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", instruction)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", text)))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                put("maxOutputTokens", 4096)
            })
        }

        return postGenerate(key, model, payload, readTimeoutMs = 30_000)
    }

    fun transcribeAudioPcm(
        context: Context,
        pcm: FloatArray,
        sampleRate: Int,
        langHint: String
    ): String {
        val key = getApiKey(context)
        require(key.isNotEmpty()) { "GEMINI_KEY_REQUIRED" }
        val model = getModel(context)
        val wav = pcmToWav(pcm, sampleRate)
        return transcribeAudioBytes(key, model, wav, "audio/wav", langHint)
    }

    fun transcribeAudioFileBytes(
        context: Context,
        bytes: ByteArray,
        mimeType: String,
        langHint: String
    ): String {
        require(bytes.size <= 20 * 1024 * 1024) { "Audio file exceeds 20 MB inline limit." }
        val key = getApiKey(context)
        require(key.isNotEmpty()) { "GEMINI_KEY_REQUIRED" }
        return transcribeAudioBytes(key, getModel(context), bytes, mimeType, langHint)
    }

    private fun transcribeAudioBytes(
        apiKey: String,
        model: String,
        bytes: ByteArray,
        mimeType: String,
        langHint: String
    ): String {
        val instruction = when {
            langHint.startsWith("fa") -> "The audio is in Persian (Farsi). Transcribe every spoken word exactly as said, with correct Persian spelling and half-spaces (ZWNJ). Return ONLY the transcribed text."
            langHint.startsWith("en") -> "Transcribe this audio in English exactly as spoken. Return ONLY the transcribed text."
            else -> "The audio may be in Persian, English, or both. Transcribe every word exactly as spoken with proper Persian spelling/ZWNJ where Persian is spoken. Return ONLY the transcribed text."
        }
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().apply {
                    put(JSONObject().put("text", instruction))
                    put(JSONObject().put("inline_data", JSONObject().apply {
                        put("mime_type", mimeType)
                        put("data", b64)
                    }))
                })
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.0)
                put("maxOutputTokens", 8192)
            })
        }
        return postGenerate(apiKey, model, payload, readTimeoutMs = 60_000)
    }

    private fun pcmToWav(pcm: FloatArray, sampleRate: Int): ByteArray {
        val dataBytes = pcm.size * 2
        val out = ByteArrayOutputStream(44 + dataBytes)
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36 + dataBytes)
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1)
        hdr.putShort(1)
        hdr.putInt(sampleRate)
        hdr.putInt(sampleRate * 2)
        hdr.putShort(2)
        hdr.putShort(16)
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(dataBytes)
        out.write(hdr.array())

        val sampleBuf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) {
            val v = (s.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            sampleBuf.clear()
            sampleBuf.putShort(v)
            out.write(sampleBuf.array())
        }
        return out.toByteArray()
    }

    private fun postGenerate(
        apiKey: String,
        model: String,
        payload: JSONObject,
        readTimeoutMs: Int
    ): String {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bodyStr = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = runCatching {
                    JSONObject(bodyStr).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("")
                throw IllegalStateException(if (detail.isNotEmpty()) "HTTP $code: $detail" else "HTTP $code")
            }
            val json = JSONObject(bodyStr)
            val cand = json.optJSONArray("candidates")?.optJSONObject(0)
            val text = cand?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.trim()
            if (!text.isNullOrEmpty()) return text
            val reason = cand?.optString("finishReason").orEmpty()
            throw IllegalStateException(
                if (reason.isNotEmpty()) "Gemini returned empty content (finishReason: $reason)."
                else "Gemini returned an empty response."
            )
        } finally {
            conn.disconnect()
        }
    }
}
