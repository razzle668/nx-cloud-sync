package com.nxredux.cloudsync

import com.nxredux.mobile.storage.FileRefs
import com.nxredux.mobile.storage.NxPaths
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.random.Random

class CloudSyncAndroidTest {

    private lateinit var tempDir: File
    private lateinit var ledgerDir: File
    private lateinit var server: HttpServer
    private var baseUrl: String = ""

    private val romPayloads = ConcurrentHashMap<String, ByteArray>()
    private val rangeHeadersSeen = Collections.synchronizedList(ArrayList<String>())
    private val serverSaves = ConcurrentHashMap<String, StoredSave>()

    private data class StoredSave(val filename: String, val bytes: ByteArray, val mtimeMs: Long, val sha256: String)

    @Before
    fun setUp() {
        tempDir = kotlin.io.path.createTempDirectory("nx-cloud-test-").toFile()
        ledgerDir = File(tempDir, "cloudsync").apply { mkdirs() }

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()

        server.createContext("/download/") { ex -> handleDownload(ex) }
        server.createContext("/art/") { ex ->
            val pngStub = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            ex.sendResponseHeaders(200, pngStub.size.toLong())
            ex.responseBody.use { it.write(pngStub) }
        }
        server.createContext("/saves/") { ex -> handleSaves(ex) }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
        tempDir.deleteRecursively()
    }

    private fun handleDownload(ex: HttpExchange) {
        val id = ex.requestURI.path.substringAfter("/download/")
        val data = romPayloads[id]
        if (data == null) {
            ex.sendResponseHeaders(404, -1)
            ex.close()
            return
        }
        ex.responseHeaders.add("Accept-Ranges", "bytes")
        if (ex.requestMethod == "HEAD") {
            ex.responseHeaders.add("Content-Length", data.size.toString())
            ex.sendResponseHeaders(200, -1)
            ex.close()
            return
        }
        val range = ex.requestHeaders.getFirst("Range")
        if (range != null && range.startsWith("bytes=")) {
            rangeHeadersSeen += range
            val parts = range.removePrefix("bytes=").split('-')
            val start = parts[0].toInt()
            val end = parts[1].takeIf { it.isNotEmpty() }?.toInt() ?: (data.size - 1)
            val slice = data.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        } else {
            ex.sendResponseHeaders(200, data.size.toLong())
            ex.responseBody.use { it.write(data) }
        }
    }

    private fun handleSaves(ex: HttpExchange) {
        val rel = ex.requestURI.path.removePrefix("/saves/")
        val segs = rel.split('/')
        val console = segs[0]
        val stem = java.net.URLDecoder.decode(segs[1], "UTF-8")
        val isMeta = segs.size >= 3 && segs[2] == "meta"

        if (ex.requestMethod == "GET" && isMeta) {
            val matching = serverSaves.entries
                .filter { it.key.startsWith("$console/$stem/") }
                .map { it.value }
            val filesJson = matching.joinToString(",") {
                """{"filename":"${it.filename}","size_bytes":${it.bytes.size},"mtime_ms":${it.mtimeMs},"sha256":"${it.sha256}","is_rtc":${it.filename.endsWith(".rtc")}}"""
            }
            val body = """{"console":"$console","rom_stem":"$stem","files":[$filesJson]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            return
        }

        if (ex.requestMethod == "GET") {
            val query = ex.requestURI.rawQuery.orEmpty()
            val fileName = query.substringAfter("filename=", "").let { java.net.URLDecoder.decode(it, "UTF-8") }
            val hit = serverSaves["$console/$stem/$fileName"]
            if (hit == null) {
                ex.sendResponseHeaders(404, -1)
                ex.close()
                return
            }
            ex.responseHeaders.add("X-Save-Mtime-Ms", hit.mtimeMs.toString())
            ex.sendResponseHeaders(200, hit.bytes.size.toLong())
            ex.responseBody.use { it.write(hit.bytes) }
            return
        }

        if (ex.requestMethod == "POST") {
            val fileName = ex.requestHeaders.getFirst("X-Save-Filename") ?: "$stem.srm"
            val mtimeMs = ex.requestHeaders.getFirst("X-Save-Mtime-Ms")?.toLongOrNull() ?: System.currentTimeMillis()
            val bytes = ex.requestBody.use { it.readBytes() }
            val sha = sha256(bytes)
            serverSaves["$console/$stem/$fileName"] = StoredSave(fileName, bytes, mtimeMs, sha)
            val resp = """{"status":"saved"}""".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
            return
        }

        ex.sendResponseHeaders(405, -1)
        ex.close()
    }

    @Test
    fun range_downloader_fetches_parallel_206_chunks_and_verifies_sha256() = runTest {
        // 3.5 MiB deterministic payload (> 2 MiB threshold so 4 parallel HTTP 206 Range workers run)
        val payload = Random(42).nextBytes(3 * 1024 * 1024 + 512 * 1024)
        romPayloads["n64_fzero"] = payload

        val homeDir = File(tempDir, "NXRedux").apply { mkdirs() }
        val homeRef = FileRefs.of(homeDir.absolutePath)
        val game = CloudGame(
            id = "n64_fzero",
            title = "F-Zero X",
            console = "N64",
            consoleFolder = "Nintendo 64 (N64)",
            filename = "F-Zero X (USA).z64",
            sizeBytes = payload.size.toLong(),
            artUrl = "/art/n64_fzero",
        )

        val progressUpdates = Collections.synchronizedList(ArrayList<CloudDownloadProgress>())
        val result = RangeDownloader.downloadGame(
            context = null,
            serverUrl = baseUrl,
            home = homeRef,
            targetSystemFolder = "Nintendo 64 (N64)",
            game = game,
            onProgress = { progressUpdates += it },
        )

        assertTrue("Expected Range download to succeed: $result", result.isSuccess)
        val dl = result.getOrThrow()
        val targetFile = File(homeDir, "Roms/Nintendo 64 (N64)/F-Zero X (USA).z64")
        assertTrue(targetFile.isFile)
        assertEquals(payload.size.toLong(), targetFile.length())
        assertArrayEquals(payload, targetFile.readBytes())
        assertEquals("Expected 4 parallel HTTP Range requests", 4, rangeHeadersSeen.size)
        assertTrue(progressUpdates.isNotEmpty())
        assertEquals(payload.size.toLong(), progressUpdates.last().downloadedBytes)

        // Box art also downloaded into .media/boxart/
        assertNotNull(dl.boxartRef)
        assertTrue(File(homeDir, "Roms/Nintendo 64 (N64)/.media/boxart/F-Zero X (USA).png").isFile)
    }

    @Test
    fun save_sync_pulls_newer_remote_pushes_updates_and_queues_offline() {
        val dataRoot = File(tempDir, "dataRoot").apply { mkdirs() }
        val paths = NxPaths("GBA", "mgba", "Metroid Fusion (USA).gba")
        val savesDir = File(dataRoot, paths.savesDir)
        val srmFile = File(savesDir, "Metroid Fusion (USA).srm")

        // 1. Seed a remote save -> pullBeforeBoot downloads it when local save is missing
        val remoteV1 = "CLOUD-SAVE-V1".toByteArray()
        val t1 = 1_700_000_010_000L
        serverSaves["GBA/Metroid Fusion (USA)/Metroid Fusion (USA).srm"] =
            StoredSave("Metroid Fusion (USA).srm", remoteV1, t1, sha256(remoteV1))

        val pulled1 = CloudSaveSync.pullBeforeBootWithDir(ledgerDir, baseUrl, dataRoot, paths)
        assertTrue(pulled1)
        assertArrayEquals(remoteV1, srmFile.readBytes())

        // 2. Local save is updated with newer timestamp -> pullBeforeBoot must NOT overwrite newer local save
        val localV2 = "LOCAL-SAVE-V2-NEWER".toByteArray()
        srmFile.writeBytes(localV2)
        val t2 = t1 + 60_000L
        srmFile.setLastModified(t2)

        val pulled2 = CloudSaveSync.pullBeforeBootWithDir(ledgerDir, baseUrl, dataRoot, paths)
        assertFalse(pulled2)
        assertArrayEquals(localV2, srmFile.readBytes())

        // 3. Server goes unreachable during exit -> pushGameSavesSync queues save in offline ledger
        val unreachableUrl = "http://127.0.0.1:1"
        val localV3 = "OFFLINE-SAVE-V3".toByteArray()
        srmFile.writeBytes(localV3)
        val t3 = t2 + 60_000L
        srmFile.setLastModified(t3)

        CloudSaveSync.pushGameSavesSyncWithDir(ledgerDir, unreachableUrl, dataRoot, paths)
        // Even if server has an "older" or different save, pullBeforeBoot flushes pending queue first when back online!
        CloudSaveSync.flushPendingSyncWithDir(ledgerDir, baseUrl)

        val uploaded = serverSaves["GBA/Metroid Fusion (USA)/Metroid Fusion (USA).srm"]
        assertNotNull(uploaded)
        assertArrayEquals(localV3, uploaded!!.bytes)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
