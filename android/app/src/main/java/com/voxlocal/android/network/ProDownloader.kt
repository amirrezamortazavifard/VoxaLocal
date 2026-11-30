package com.voxlocal.android.network

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class DownloadProgress(
    val percent: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val bytesPerSec: Long
)

object ProDownloader {
    private val GITHUB_CDN_IPS = listOf(
        "185.199.108.133",
        "185.199.109.133",
        "185.199.110.133",
        "185.199.111.133"
    )

    fun resolveViaDoh(host: String): List<String> {
        val ips = linkedSetOf<String>()
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$host&type=A",
            "https://dns.google/resolve?name=$host&type=A"
        )
        for (ep in endpoints) {
            runCatching {
                val conn = (URL(ep).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5_000
                    readTimeout = 6_000
                    setRequestProperty("Accept", "application/dns-json")
                }
                try {
                    if (conn.responseCode in 200..299) {
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val answers = JSONObject(body).optJSONArray("Answer")
                        if (answers != null) {
                            for (i in 0 until answers.length()) {
                                val ans = answers.optJSONObject(i) ?: continue
                                if (ans.optInt("type") == 1) {
                                    val data = ans.optString("data").trim()
                                    if (data.isNotEmpty()) ips.add(data)
                                }
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }
            if (ips.isNotEmpty()) break
        }
        if (ips.isEmpty() && (host.endsWith("githubusercontent.com") || host == "github.com")) {
            ips.addAll(GITHUB_CDN_IPS)
        }
        return ips.toList()
    }

    fun fetchText(urlStr: String, acceptHeader: String = "*/*"): String {
        val baos = ByteArrayOutputStream()
        downloadToStream(urlStr, 0L, acceptHeader, { _, _, _, _ -> }) { buf, len ->
            baos.write(buf, 0, len)
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    fun downloadToFile(
        urls: List<String>,
        destTmp: File,
        fallbackSizeBytes: Long,
        onProgress: (DownloadProgress) -> Unit
    ) {
        var lastError: Exception? = null
        for (url in urls) {
            try {
                if (destTmp.exists()) destTmp.delete()
                FileOutputStream(destTmp).use { fos ->
                    downloadToStream(
                        urlStr = url,
                        fallbackSizeBytes = fallbackSizeBytes,
                        acceptHeader = "*/*",
                        onProgressObj = onProgress
                    ) { buf, len ->
                        fos.write(buf, 0, len)
                    }
                    fos.fd.sync()
                }
                return
            } catch (err: Exception) {
                lastError = err
            }
        }
        throw lastError ?: IllegalStateException("All download mirrors failed")
    }

    private fun downloadToStream(
        urlStr: String,
        fallbackSizeBytes: Long,
        acceptHeader: String,
        onProgress: (Int, Long, Long, Long) -> Unit,
        onChunk: (ByteArray, Int) -> Unit
    ) {
        downloadToStream(
            urlStr = urlStr,
            fallbackSizeBytes = fallbackSizeBytes,
            acceptHeader = acceptHeader,
            onProgressObj = { p -> onProgress(p.percent, p.downloadedBytes, p.totalBytes, p.bytesPerSec) },
            onChunk = onChunk
        )
    }

    private fun downloadToStream(
        urlStr: String,
        fallbackSizeBytes: Long,
        acceptHeader: String,
        onProgressObj: (DownloadProgress) -> Unit,
        onChunk: (ByteArray, Int) -> Unit
    ) {
        // 1. Try standard OS DNS connection first
        try {
            streamViaHttpUrlConnection(urlStr, fallbackSizeBytes, acceptHeader, onProgressObj, onChunk)
            return
        } catch (primaryErr: Exception) {
            // 2. Fallback: bypass poisoned DNS using DoH + direct TLS with strict SNI & HostnameVerifier
            val parsed = URL(urlStr)
            if (parsed.protocol != "https") throw primaryErr
            val ips = resolveViaDoh(parsed.host)
            if (ips.isEmpty()) throw primaryErr

            var lastDohErr: Exception = primaryErr
            for (ip in ips) {
                try {
                    streamViaDirectTlsIp(urlStr, ip, fallbackSizeBytes, acceptHeader, onProgressObj, onChunk, 0)
                    return
                } catch (err: Exception) {
                    lastDohErr = err
                }
            }
            throw lastDohErr
        }
    }

    private fun streamViaHttpUrlConnection(
        urlStr: String,
        fallbackSizeBytes: Long,
        acceptHeader: String,
        onProgress: (DownloadProgress) -> Unit,
        onChunk: (ByteArray, Int) -> Unit
    ) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 8_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android) VoxaLocal")
            setRequestProperty("Accept", acceptHeader)
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val total = conn.contentLengthLong.coerceAtLeast(fallbackSizeBytes)
            copyWithProgress(conn.inputStream, total, onProgress, onChunk)
        } finally {
            conn.disconnect()
        }
    }

    private fun streamViaDirectTlsIp(
        urlStr: String,
        ip: String,
        fallbackSizeBytes: Long,
        acceptHeader: String,
        onProgress: (DownloadProgress) -> Unit,
        onChunk: (ByteArray, Int) -> Unit,
        depth: Int
    ) {
        if (depth > 4) throw IllegalStateException("Too many redirects")
        val url = URL(urlStr)
        val port = if (url.port > 0) url.port else 443
        val path = (url.path.ifEmpty { "/" }) + (if (!url.query.isNullOrEmpty()) "?${url.query}" else "")

        val raw = Socket()
        raw.soTimeout = 30_000
        raw.connect(InetSocketAddress(InetAddress.getByName(ip), port), 10_000)

        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(raw, url.host, port, true) as SSLSocket
        try {
            val params = ssl.sslParameters
            params.serverNames = listOf(SNIHostName(url.host))
            ssl.sslParameters = params
            ssl.startHandshake()

            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(url.host, ssl.session)) {
                throw javax.net.ssl.SSLPeerUnverifiedException("Hostname verification failed for ${url.host}")
            }

            val req = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(url.host).append("\r\n")
                append("User-Agent: Mozilla/5.0 (Android) VoxaLocal\r\n")
                append("Accept: ").append(acceptHeader).append("\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Connection: close\r\n\r\n")
            }
            ssl.outputStream.write(req.toByteArray(Charsets.US_ASCII))
            ssl.outputStream.flush()

            val bis = BufferedInputStream(ssl.inputStream, 32 * 1024)
            val statusLine = readAsciiLine(bis) ?: throw IllegalStateException("Empty HTTP response")
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw IllegalStateException("Invalid HTTP status: $statusLine")

            val headers = hashMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(bis) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    headers[k] = v
                }
            }

            if (statusCode in 300..399) {
                val loc = headers["location"] ?: throw IllegalStateException("Redirect missing Location")
                val nextUrl = URL(url, loc).toString()
                val nextHost = URL(nextUrl).host
                val nextIp = if (nextHost == url.host) ip else resolveViaDoh(nextHost).firstOrNull()
                if (nextIp != null) {
                    streamViaDirectTlsIp(nextUrl, nextIp, fallbackSizeBytes, acceptHeader, onProgress, onChunk, depth + 1)
                } else {
                    streamViaHttpUrlConnection(nextUrl, fallbackSizeBytes, acceptHeader, onProgress, onChunk)
                }
                return
            }

            if (statusCode !in 200..299) throw IllegalStateException("HTTP $statusCode")
            val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
            val total = contentLength.coerceAtLeast(fallbackSizeBytes)

            val bodyStream: InputStream = if (isChunked) ChunkedInputStream(bis) else bis
            copyWithProgress(bodyStream, total, onProgress, onChunk)
        } finally {
            runCatching { ssl.close() }
        }
    }

    private fun copyWithProgress(
        input: InputStream,
        total: Long,
        onProgress: (DownloadProgress) -> Unit,
        onChunk: (ByteArray, Int) -> Unit
    ) {
        val buf = ByteArray(32 * 1024)
        var downloaded = 0L
        val startMs = System.currentTimeMillis()
        var lastEmitMs = 0L

        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            onChunk(buf, n)
            downloaded += n

            val now = System.currentTimeMillis()
            if (now - lastEmitMs >= 150) {
                lastEmitMs = now
                val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                val bps = (downloaded / elapsedSec).toLong()
                val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 99) else 0
                onProgress(DownloadProgress(pct, downloaded, total, bps))
            }
        }
        val elapsedSec = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000.0
        val bps = (downloaded / elapsedSec).toLong()
        onProgress(DownloadProgress(100, downloaded, total.coerceAtLeast(downloaded), bps))
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString(Charsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.US_ASCII)
            }
            baos.write(b)
            prev = b
        }
    }

    private class ChunkedInputStream(private val input: InputStream) : InputStream() {
        private var remaining = 0
        private var eof = false

        override fun read(): Int {
            val b = ByteArray(1)
            val n = read(b, 0, 1)
            return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof) return -1
            if (remaining == 0) {
                val sizeLine = readAsciiLine(input) ?: run { eof = true; return -1 }
                val hex = sizeLine.substringBefore(';').trim()
                remaining = hex.toIntOrNull(16) ?: run { eof = true; return -1 }
                if (remaining == 0) {
                    eof = true
                    readAsciiLine(input)
                    return -1
                }
            }
            val toRead = minOf(len, remaining)
            val n = input.read(b, off, toRead)
            if (n <= 0) {
                eof = true
                return -1
            }
            remaining -= n
            if (remaining == 0) {
                readAsciiLine(input)
            }
            return n
        }
    }
}
