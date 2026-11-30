package com.voxlocal.android.network

import android.content.Context
import com.voxlocal.android.asr.AsrEngine
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

data class RemoteModelItem(
    val name: String,
    val cleanName: String,
    val titleFa: String,
    val titleEn: String,
    val sizeBytes: Long,
    val downloadUrl: String,
    val isInstalled: Boolean,
    val isActive: Boolean
)

object ModelRepository {
    private const val MODELS_API =
        "https://api.github.com/repos/amirrezamortazavifard/VoxaLocal/contents/models"
    private const val MODELS_WEB =
        "https://github.com/amirrezamortazavifard/VoxaLocal/tree/main/models"
    private const val MODELS_RAW_BASE =
        "https://github.com/amirrezamortazavifard/VoxaLocal/raw/main/models/"

    private val KNOWN_MODELS = listOf(
        "en-fa.tzf.gz" to 29_500_000L,
        "ar.tzf.gz" to 30_000_000L,
        "fr-de.tzf.gz" to 30_000_000L,
        "en-es-it-pt.tzf.gz" to 30_000_000L,
        "en-ru-uk.tzf.gz" to 30_000_000L,
        "en-km.tzf.gz" to 30_000_000L,
        "id-ms.tzf.gz" to 30_000_000L,
        "uz.tzf.gz" to 30_000_000L
    )

    private fun describe(cleanName: String): Pair<String, String> = when (cleanName) {
        "en-fa.tzf" -> "فارسی + انگلیسی (پیش‌فرض)" to "Persian + English (Default)"
        "ar.tzf" -> "عربی (استاندارد و گویش‌ها)" to "Arabic (Standard & Dialects)"
        "fr-de.tzf" -> "فرانسوی + آلمانی" to "French + German"
        "en-es-it-pt.tzf" -> "انگلیسی + اسپانیایی + ایتالیایی + پرتغالی" to "English + Spanish + Italian + Portuguese"
        "en-ru-uk.tzf" -> "انگلیسی + روسی + اوکراینی" to "English + Russian + Ukrainian"
        "en-km.tzf" -> "انگلیسی + خمری" to "English + Khmer"
        "id-ms.tzf" -> "اندونزیایی + مالایی" to "Indonesian + Malay"
        "uz.tzf" -> "ازبکی (لاتین و سیریلیک)" to "Uzbek (Latin & Cyrillic)"
        else -> "مدل گفتار TinyASR" to "TinyASR Speech Model"
    }

    fun fetchRemoteModels(context: Context): List<RemoteModelItem> {
        val installed = AsrEngine.listInstalledModels(context).associateBy { it.filename }
        val activeName = AsrEngine.getActiveModelFilename(context)

        val apiResult = runCatching { fetchFromGitHubApi(installed, activeName) }.getOrNull()
        if (!apiResult.isNullOrEmpty()) return apiResult

        val webResult = runCatching { fetchFromGitHubWeb(installed, activeName) }.getOrNull()
        if (!webResult.isNullOrEmpty()) return webResult

        return KNOWN_MODELS.map { (name, approxSize) ->
            val clean = name.removeSuffix(".gz")
            val (fa, en) = describe(clean)
            RemoteModelItem(
                name = name,
                cleanName = clean,
                titleFa = fa,
                titleEn = en,
                sizeBytes = approxSize,
                downloadUrl = "$MODELS_RAW_BASE$name",
                isInstalled = installed.containsKey(clean),
                isActive = clean == activeName
            )
        }
    }

    private fun fetchFromGitHubApi(
        installed: Map<String, com.voxlocal.android.asr.InstalledModel>,
        activeName: String
    ): List<RemoteModelItem> {
        val conn = (URL(MODELS_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", "VoxaLocal-Android")
            setRequestProperty("Accept", "application/vnd.github+json")
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("GitHub API HTTP $code")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONArray(body)
            val items = mutableListOf<RemoteModelItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("type") != "file") continue
                val name = obj.optString("name")
                if (!name.endsWith(".tzf") && !name.endsWith(".tzf.gz")) continue
                val clean = name.removeSuffix(".gz")
                val dl = obj.optString("download_url")
                if (dl.isBlank()) continue
                val (fa, en) = describe(clean)
                items.add(
                    RemoteModelItem(
                        name = name,
                        cleanName = clean,
                        titleFa = fa,
                        titleEn = en,
                        sizeBytes = obj.optLong("size", 0L),
                        downloadUrl = dl,
                        isInstalled = installed.containsKey(clean),
                        isActive = clean == activeName
                    )
                )
            }
            return items
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchFromGitHubWeb(
        installed: Map<String, com.voxlocal.android.asr.InstalledModel>,
        activeName: String
    ): List<RemoteModelItem> {
        val conn = (URL(MODELS_WEB).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android) VoxaLocal")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("GitHub Web HTTP $code")
            val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val regex = Regex("""([A-Za-z0-9_.-]+\.tzf(?:\.gz)?)""")
            val seen = linkedSetOf<String>()
            for (m in regex.findAll(html)) {
                seen.add(m.groupValues[1])
            }
            val sizeMap = KNOWN_MODELS.toMap()
            return seen.sorted().map { name ->
                val clean = name.removeSuffix(".gz")
                val (fa, en) = describe(clean)
                RemoteModelItem(
                    name = name,
                    cleanName = clean,
                    titleFa = fa,
                    titleEn = en,
                    sizeBytes = sizeMap[name] ?: 30_000_000L,
                    downloadUrl = "$MODELS_RAW_BASE$name",
                    isInstalled = installed.containsKey(clean),
                    isActive = clean == activeName
                )
            }
        } finally {
            conn.disconnect()
        }
    }

    fun downloadAndInstall(
        context: Context,
        item: RemoteModelItem,
        onProgress: (Int) -> Unit
    ) {
        val urls = linkedSetOf(item.downloadUrl, "$MODELS_RAW_BASE${item.name}")
        var rawBytes: ByteArray? = null
        var lastErr: Exception? = null

        for (urlStr in urls) {
            try {
                rawBytes = downloadBytesWithProgress(urlStr, item.sizeBytes, onProgress)
                break
            } catch (err: Exception) {
                lastErr = err
            }
        }

        if (rawBytes == null) {
            throw lastErr ?: IllegalStateException("Download failed")
        }

        val finalBytes = if (rawBytes.size >= 2 && rawBytes[0] == 0x1F.toByte() && rawBytes[1] == 0x8B.toByte()) {
            GZIPInputStream(ByteArrayInputStream(rawBytes)).use { it.readBytes() }
        } else {
            rawBytes
        }

        if (finalBytes.size < 4) throw IllegalStateException("Downloaded model is invalid.")
        val magic = String(finalBytes, 0, 4, Charsets.US_ASCII)
        if (!magic.startsWith("TZF")) {
            throw IllegalStateException("Invalid TinyASR model header: $magic")
        }

        val dest = File(AsrEngine.modelDir(context), item.cleanName)
        val tmp = File(dest.parentFile, "${item.cleanName}.tmp")
        FileOutputStream(tmp).use { it.write(finalBytes) }
        if (dest.exists()) dest.delete()
        tmp.renameTo(dest)
        onProgress(100)
    }

    private fun downloadBytesWithProgress(
        urlStr: String,
        fallbackSizeBytes: Long,
        onProgress: (Int) -> Unit
    ): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android) VoxaLocal")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("Download failed: HTTP $code")
            val total = conn.contentLengthLong.coerceAtLeast(fallbackSizeBytes)
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(32 * 1024)
                var downloaded = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    downloaded += n
                    if (total > 0) {
                        onProgress(((downloaded * 100) / total).toInt().coerceIn(0, 99))
                    }
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }
}
