package com.nxredux.cloudsync

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream

sealed interface CatalogFetchOutcome {
    data class Fresh(val catalog: CloudCatalogResponse, val etag: String?) : CatalogFetchOutcome
    data object NotModified : CatalogFetchOutcome
}

object CloudHttpClient {
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val SAVE_CONNECT_TIMEOUT_MS = 2_500
    private const val SAVE_READ_TIMEOUT_MS = 8_000

    fun encodeSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    fun fetchCatalog(baseUrl: String, etag: String? = null): CatalogFetchOutcome {
        val cleanBase = normalizeServerUrl(baseUrl)
        require(cleanBase.isNotEmpty()) { "Server URL is empty" }
        val conn = (URL("$cleanBase/catalog").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept-Encoding", "gzip")
            if (!etag.isNullOrEmpty()) {
                setRequestProperty("If-None-Match", etag)
            }
        }
        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return CatalogFetchOutcome.NotModified
            }
            if (code !in 200..299) {
                throw IOException("HTTP $code from /catalog")
            }
            val newEtag = conn.getHeaderField("ETag")
            val text = readStreamAsUtf8(conn.inputStream, conn.contentEncoding)
            return CatalogFetchOutcome.Fresh(CloudJson.decodeCatalog(text), newEtag)
        } finally {
            conn.disconnect()
        }
    }

    fun fetchSaveMeta(baseUrl: String, consoleTag: String, romStem: String): CloudSaveMetaResponse? {
        val cleanBase = normalizeServerUrl(baseUrl)
        if (cleanBase.isEmpty()) return null
        val url = "$cleanBase/saves/${encodeSegment(consoleTag)}/${encodeSegment(romStem)}/meta"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = SAVE_CONNECT_TIMEOUT_MS
            readTimeout = SAVE_READ_TIMEOUT_MS
            setRequestProperty("Accept-Encoding", "gzip")
        }
        return try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return null
            if (code !in 200..299) throw IOException("HTTP $code from /saves/meta")
            val text = readStreamAsUtf8(conn.inputStream, conn.contentEncoding)
            CloudJson.decodeSaveMeta(text)
        } finally {
            conn.disconnect()
        }
    }

    fun downloadSaveBytes(baseUrl: String, consoleTag: String, romStem: String, fileName: String): Pair<ByteArray, Long?> {
        val cleanBase = normalizeServerUrl(baseUrl)
        val url = "$cleanBase/saves/${encodeSegment(consoleTag)}/${encodeSegment(romStem)}?filename=${encodeSegment(fileName)}"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = SAVE_CONNECT_TIMEOUT_MS
            readTimeout = SAVE_READ_TIMEOUT_MS
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code downloading save $fileName")
            val mtimeMs = conn.getHeaderField("X-Save-Mtime-Ms")?.toLongOrNull()
            val bytes = conn.inputStream.use { it.readBytes() }
            return bytes to mtimeMs
        } finally {
            conn.disconnect()
        }
    }

    fun uploadSaveFile(
        baseUrl: String,
        consoleTag: String,
        romStem: String,
        fileName: String,
        file: File,
        mtimeMs: Long,
    ) {
        val cleanBase = normalizeServerUrl(baseUrl)
        require(cleanBase.isNotEmpty()) { "Server URL is empty" }
        val url = "$cleanBase/saves/${encodeSegment(consoleTag)}/${encodeSegment(romStem)}"
        val bytes = file.readBytes()
        if (bytes.isEmpty()) return

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = SAVE_CONNECT_TIMEOUT_MS
            readTimeout = SAVE_READ_TIMEOUT_MS
            setFixedLengthStreamingMode(bytes.size)
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("X-Save-Filename", fileName)
            setRequestProperty("X-Save-Mtime-Ms", mtimeMs.toString())
        }
        try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code uploading save $fileName")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun readStreamAsUtf8(raw: InputStream, encoding: String?): String {
        val wrapped = if (encoding?.equals("gzip", ignoreCase = true) == true) GZIPInputStream(raw) else raw
        return wrapped.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }
}
