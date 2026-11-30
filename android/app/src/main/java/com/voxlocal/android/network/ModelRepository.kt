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

        val conn = (URL(MODELS_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "VoxaLocal-Android")
            setRequestProperty("Accept", "application/vnd.github+json")
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API HTTP $code")
            }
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

    fun downloadAndInstall(
        context: Context,
        item: RemoteModelItem,
        onProgress: (Int) -> Unit
    ) {
        val conn = (URL(item.downloadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "VoxaLocal-Android")
        }

        val rawBytes = try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("Download failed: HTTP $code")
            val total = conn.contentLengthLong.coerceAtLeast(item.sizeBytes)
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
            out.toByteArray()
        } finally {
            conn.disconnect()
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
}
