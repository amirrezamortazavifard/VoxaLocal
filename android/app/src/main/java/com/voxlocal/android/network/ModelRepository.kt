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
        val body = ProDownloader.fetchText(MODELS_API, "application/vnd.github+json")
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
    }

    private fun fetchFromGitHubWeb(
        installed: Map<String, com.voxlocal.android.asr.InstalledModel>,
        activeName: String
    ): List<RemoteModelItem> {
        val html = ProDownloader.fetchText(MODELS_WEB, "text/html")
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
    }

    fun downloadAndInstall(
        context: Context,
        item: RemoteModelItem,
        onProgress: (Int) -> Unit
    ) {
        val mirrors = linkedSetOf(
            item.downloadUrl,
            "https://raw.githubusercontent.com/amirrezamortazavifard/VoxaLocal/main/models/${item.name}",
            "$MODELS_RAW_BASE${item.name}",
            "https://cdn.jsdelivr.net/gh/amirrezamortazavifard/VoxaLocal@main/models/${item.name}",
            "https://fastly.jsdelivr.net/gh/amirrezamortazavifard/VoxaLocal@main/models/${item.name}"
        ).toList()

        val dest = File(AsrEngine.modelDir(context), item.cleanName)
        val downloadTmp = File(dest.parentFile, "${item.cleanName}.dl.tmp")
        val extractTmp = File(dest.parentFile, "${item.cleanName}.tmp")

        try {
            ProDownloader.downloadToFile(mirrors, downloadTmp, item.sizeBytes) { prog ->
                onProgress(prog.percent.coerceIn(0, 95))
            }

            if (downloadTmp.length() < 4) {
                throw IllegalStateException("Downloaded model is empty or corrupt.")
            }

            val header2 = ByteArray(2)
            downloadTmp.inputStream().use { it.read(header2) }
            val isGzip = header2[0] == 0x1F.toByte() && header2[1] == 0x8B.toByte()

            if (isGzip) {
                GZIPInputStream(downloadTmp.inputStream().buffered(32 * 1024)).use { gzin ->
                    FileOutputStream(extractTmp).use { fos ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = gzin.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                        fos.fd.sync()
                    }
                }
                downloadTmp.delete()
            } else {
                if (extractTmp.exists()) extractTmp.delete()
                downloadTmp.renameTo(extractTmp)
            }

            val magicBytes = ByteArray(4)
            extractTmp.inputStream().use { it.read(magicBytes) }
            val magic = String(magicBytes, Charsets.US_ASCII)
            if (!magic.startsWith("TZF")) {
                throw IllegalStateException("Invalid TinyASR model header: $magic")
            }

            if (dest.exists()) dest.delete()
            if (!extractTmp.renameTo(dest)) {
                extractTmp.copyTo(dest, overwrite = true)
                extractTmp.delete()
            }
            onProgress(100)
        } finally {
            if (downloadTmp.exists()) downloadTmp.delete()
            if (extractTmp.exists()) extractTmp.delete()
        }
    }
}
