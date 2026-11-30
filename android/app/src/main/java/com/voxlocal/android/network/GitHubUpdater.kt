package com.voxlocal.android.network

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val latestVersion: String,
    val apkUrl: String,
    val htmlUrl: String,
    val releaseNotes: String
)

object GitHubUpdater {
    private const val LATEST_API =
        "https://api.github.com/repos/amirrezamortazavifard/VoxaLocal/releases/latest"

    fun checkLatest(currentVersion: String): AppUpdateInfo? {
        val conn = (URL(LATEST_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", "VoxaLocal-Android")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) return null
            val tag = json.optString("tag_name").trim().trimStart('v', 'V')
            if (!isNewerVersion(currentVersion, tag)) return null

            val assets = json.optJSONArray("assets") ?: return null
            var apkUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name").lowercase()
                if (name.endsWith(".apk")) {
                    apkUrl = asset.optString("browser_download_url")
                    break
                }
            }
            val htmlUrl = json.optString("html_url")
            val finalUrl = apkUrl?.takeIf { it.isNotBlank() } ?: htmlUrl
            if (finalUrl.isBlank()) return null

            AppUpdateInfo(
                latestVersion = tag,
                apkUrl = finalUrl,
                htmlUrl = htmlUrl,
                releaseNotes = json.optString("body")
            )
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun parseSemver(raw: String): Triple<Int, Int, Int>? {
        val core = raw.trim().trimStart('v', 'V').split('-', '+').firstOrNull() ?: return null
        val parts = core.split('.')
        if (parts.size < 3) return null
        val maj = parts[0].toIntOrNull() ?: return null
        val min = parts[1].toIntOrNull() ?: return null
        val pat = parts[2].toIntOrNull() ?: return null
        return Triple(maj, min, pat)
    }

    fun isNewerVersion(current: String, candidate: String): Boolean {
        val c = parseSemver(current) ?: return false
        val n = parseSemver(candidate) ?: return false
        if (n.first != c.first) return n.first > c.first
        if (n.second != c.second) return n.second > c.second
        return n.third > c.third
    }
}
