package com.nxredux.cloudsync

import android.content.Context
import android.net.Uri
import com.nxredux.mobile.library.Names
import com.nxredux.mobile.runner.ContentRef
import com.nxredux.mobile.storage.FileRefs
import com.nxredux.mobile.storage.SafTree
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-connection HTTP Range downloader (`Accept-Ranges: bytes`, `206 Partial Content`) writing raw ROM streams
 * directly into `NXRedux/Roms/<ConsoleFolder>/` (and companion tracks for `.cue`/`.m3u` sets) without zipping.
 */
object RangeDownloader {
    private const val PARALLEL_CONNECTIONS = 4
    private const val MIN_PARALLEL_BYTES = 2L * 1024L * 1024L // 2 MiB
    private const val BUFFER_BYTES = 128 * 1024               // 128 KiB per worker
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val PROGRESS_INTERVAL_MS = 80L

    private data class TransferUnit(val id: String, val filename: String, val expectedBytes: Long)

    suspend fun downloadGame(
        context: Context?,
        serverUrl: String,
        home: ContentRef,
        targetSystemFolder: String,
        game: CloudGame,
        onProgress: (CloudDownloadProgress) -> Unit,
    ): Result<DownloadedRom> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanBase = normalizeServerUrl(serverUrl)
            require(cleanBase.isNotEmpty()) { "Server URL is empty" }

            val units = buildList {
                add(TransferUnit(game.id, game.filename, game.fileSizeBytes))
                game.companions.forEach { comp ->
                    add(TransferUnit(comp.id, comp.filename, comp.sizeBytes))
                }
            }
            val grandTotal = units.sumOf { it.expectedBytes }.coerceAtLeast(game.sizeBytes)
            val cumulativeBytes = AtomicLong(0L)
            val startedElapsed = System.nanoTime() / 1_000_000L
            val lastReportElapsed = AtomicLong(0L)

            fun emitProgress(force: Boolean = false) {
                val now = System.nanoTime() / 1_000_000L
                val prev = lastReportElapsed.get()
                if (!force && now - prev < PROGRESS_INTERVAL_MS) return
                if (!force && !lastReportElapsed.compareAndSet(prev, now)) return
                if (force) lastReportElapsed.set(now)
                val done = cumulativeBytes.get().coerceAtMost(grandTotal)
                val dtMs = (now - startedElapsed).coerceAtLeast(1L)
                val bps = (done * 1000L) / dtMs
                onProgress(
                    CloudDownloadProgress(
                        title = game.title,
                        downloadedBytes = done,
                        totalBytes = grandTotal,
                        speedBytesPerSec = bps,
                    ),
                )
            }

            emitProgress(force = true)

            if (FileRefs.isFile(home)) {
                downloadToFileHome(cleanBase, home, targetSystemFolder, game, units, cumulativeBytes, ::emitProgress)
            } else {
                val ctx = requireNotNull(context) { "Android Context required for SAF downloads" }
                downloadToSafHome(ctx, cleanBase, home, targetSystemFolder, game, units, cumulativeBytes, ::emitProgress)
            }
        }
    }

    /** A companion (not the game itself) whose file is already in the ROM folder at the size the server reports. */
    private fun isSharedCompanionPresent(unit: TransferUnit, game: CloudGame, existingLength: Long?): Boolean =
        unit.filename != game.filename && existingLength != null && existingLength > 0L &&
            (unit.expectedBytes <= 0L || existingLength == unit.expectedBytes)

    private suspend fun downloadToFileHome(
        baseUrl: String,
        home: ContentRef,
        targetSystemFolder: String,
        game: CloudGame,
        units: List<TransferUnit>,
        cumulativeBytes: AtomicLong,
        emitProgress: (Boolean) -> Unit,
    ): DownloadedRom {
        val homeDir = File(FileRefs.path(home))
        val romsRoot = File(homeDir, "Roms")
        val resolvedSystemName = resolveExistingSystemFolderName(romsRoot, targetSystemFolder)
        val systemDir = File(romsRoot, resolvedSystemName)
        val discSub = game.discSubfolder?.takeIf { it.isNotEmpty() }
        val destDir = if (discSub != null) File(systemDir, discSub) else systemDir
        if (!destDir.isDirectory && !destDir.mkdirs()) {
            throw IOException("Cannot create ROM directory: ${destDir.absolutePath}")
        }

        val writtenFiles = ArrayList<File>()
        try {
            for (unit in units) {
                val targetFile = File(destDir, unit.filename)
                // A shared companion (neogeo.zip BIOS for arcade sets) already beside the game stays: no re-download.
                if (isSharedCompanionPresent(unit, game, targetFile.takeIf { it.isFile }?.length())) {
                    cumulativeBytes.addAndGet(unit.expectedBytes)
                    continue
                }
                val partFile = File(destDir, "${unit.filename}${Names.PART}")
                downloadUnitToFile(baseUrl, unit, partFile, cumulativeBytes) { emitProgress(false) }
                if (targetFile.exists() && !targetFile.delete()) {
                    partFile.delete()
                    throw IOException("Could not replace existing file ${targetFile.name}")
                }
                if (!partFile.renameTo(targetFile)) {
                    partFile.delete()
                    throw IOException("Could not finalize ${targetFile.name}")
                }
                writtenFiles += targetFile
            }
            emitProgress(true)
        } catch (t: Throwable) {
            for (unit in units) {
                File(destDir, "${unit.filename}${Names.PART}").delete()
            }
            if (t is CancellationException) {
                writtenFiles.forEach { it.delete() }
            }
            throw t
        }

        val lookupDir = "Roms/$resolvedSystemName"
        val relativeDir = if (discSub != null) "$lookupDir/$discSub" else lookupDir
        val folderRef = FileRefs.of(destDir.absolutePath)
        val lookupFolderRef = FileRefs.of(systemDir.absolutePath)
        val romRef = FileRefs.child(folderRef, game.filename)
        val boxartRef = fetchOptionalBoxArtToFile(baseUrl, game, systemDir)
        return DownloadedRom(
            romRef = romRef,
            folderRef = folderRef,
            relativeDir = relativeDir,
            lookupFolderRef = lookupFolderRef,
            lookupDir = lookupDir,
            fileName = game.filename,
            boxartRef = boxartRef,
        )
    }

    private suspend fun downloadToSafHome(
        context: Context,
        baseUrl: String,
        home: ContentRef,
        targetSystemFolder: String,
        game: CloudGame,
        units: List<TransferUnit>,
        cumulativeBytes: AtomicLong,
        emitProgress: (Boolean) -> Unit,
    ): DownloadedRom {
        val saf = SafTree(context.contentResolver)
        val homeUri = Uri.parse(home.value)
        val romsUri = saf.ensureDir(homeUri, "Roms") ?: throw IOException("Could not access Roms/ in SAF home")
        val resolvedSystemName = resolveExistingSafSystemFolderName(saf, romsUri, targetSystemFolder)
        val systemUri = saf.ensureDir(romsUri, resolvedSystemName)
            ?: throw IOException("Could not create Roms/$resolvedSystemName")
        val discSub = game.discSubfolder?.takeIf { it.isNotEmpty() }
        val destUri = if (discSub != null) {
            saf.ensureDir(systemUri, discSub) ?: throw IOException("Could not create $discSub")
        } else {
            systemUri
        }

        val stageDir = File(context.cacheDir, "cloud-dl").apply { mkdirs() }
        var mainDocUri: Uri? = null
        try {
            for (unit in units) {
                val existing = if (unit.filename == game.filename) null else saf.child(destUri, unit.filename)
                if (existing != null) {   // a shared companion (arcade BIOS) already beside the game
                    cumulativeBytes.addAndGet(unit.expectedBytes)
                    continue
                }
                val stagedFile = File(stageDir, "${unit.id}${Names.PART}")
                try {
                    downloadUnitToFile(baseUrl, unit, stagedFile, cumulativeBytes) { emitProgress(false) }
                    val docUri = saf.createFile(destUri, unit.filename)
                        ?: throw IOException("Could not create SAF file ${unit.filename}")
                    saf.openWrite(docUri)?.use { out ->
                        stagedFile.inputStream().use { input ->
                            input.copyTo(out, 256 * 1024)
                        }
                    } ?: throw IOException("Could not write SAF file ${unit.filename}")
                    if (unit.filename == game.filename) mainDocUri = docUri
                } finally {
                    stagedFile.delete()
                }
            }
            emitProgress(true)
        } catch (t: Throwable) {
            throw t
        }

        val finalMainUri = mainDocUri ?: saf.child(destUri, game.filename)?.uri
            ?: throw IOException("Downloaded SAF document missing")
        val lookupDir = "Roms/$resolvedSystemName"
        val relativeDir = if (discSub != null) "$lookupDir/$discSub" else lookupDir
        val boxartRef = fetchOptionalBoxArtToSaf(saf, baseUrl, game, systemUri)
        return DownloadedRom(
            romRef = ContentRef(finalMainUri.toString()),
            folderRef = ContentRef(destUri.toString()),
            relativeDir = relativeDir,
            lookupFolderRef = ContentRef(systemUri.toString()),
            lookupDir = lookupDir,
            fileName = game.filename,
            boxartRef = boxartRef,
        )
    }

    private fun resolveArtRequestUrl(baseUrl: String, artPath: String): String =
        if (artPath.startsWith("http://", ignoreCase = true) || artPath.startsWith("https://", ignoreCase = true)) {
            artPath
        } else {
            "$baseUrl${if (artPath.startsWith('/')) artPath else "/$artPath"}"
        }

    private fun fetchOptionalBoxArtToFile(baseUrl: String, game: CloudGame, systemDir: File): ContentRef? {
        val artPath = game.artUrl?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val bytes = downloadSmallBytes(resolveArtRequestUrl(baseUrl, artPath)) ?: return null
            val artKey = game.discSubfolder?.takeIf { it.isNotEmpty() } ?: Names.stripExtension(game.filename)
            val artDir = File(systemDir, ".media/boxart").apply { mkdirs() }
            val artFile = File(artDir, "$artKey.png")
            artFile.writeBytes(bytes)
            FileRefs.of(artFile.absolutePath)
        }.getOrNull()
    }

    private fun fetchOptionalBoxArtToSaf(saf: SafTree, baseUrl: String, game: CloudGame, systemUri: Uri): ContentRef? {
        val artPath = game.artUrl?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val bytes = downloadSmallBytes(resolveArtRequestUrl(baseUrl, artPath)) ?: return null
            val mediaUri = saf.ensureDir(systemUri, ".media") ?: return null
            val boxartUri = saf.ensureDir(mediaUri, "boxart") ?: return null
            val artKey = game.discSubfolder?.takeIf { it.isNotEmpty() } ?: Names.stripExtension(game.filename)
            val docUri = saf.createFile(boxartUri, "$artKey.png") ?: return null
            saf.openWrite(docUri)?.use { it.write(bytes) } ?: return null
            ContentRef(docUri.toString())
        }.getOrNull()
    }

    private fun downloadSmallBytes(url: String): ByteArray? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 4_000
            readTimeout = 8_000
        }
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.use { it.readBytes() }.takeIf { it.isNotEmpty() }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadUnitToFile(
        baseUrl: String,
        unit: TransferUnit,
        partFile: File,
        cumulativeBytes: AtomicLong,
        onChunk: () -> Unit,
    ) = coroutineScope {
        val url = "$baseUrl/download/${CloudHttpClient.encodeSegment(unit.id)}"

        // Probe server file length + Range support via HEAD when size unknown, or use catalog size
        val (totalSize, supportsRanges) = probeEndpoint(url, unit.expectedBytes)
        partFile.parentFile?.mkdirs()
        if (partFile.exists()) partFile.delete()

        if (!supportsRanges || totalSize < MIN_PARALLEL_BYTES) {
            downloadSingleStream(url, partFile, totalSize, cumulativeBytes, onChunk)
            return@coroutineScope
        }

        RandomAccessFile(partFile, "rw").use { raf ->
            raf.setLength(totalSize)
            val channel = raf.channel
            val chunkSpan = (totalSize + PARALLEL_CONNECTIONS - 1L) / PARALLEL_CONNECTIONS
            val jobs = (0 until PARALLEL_CONNECTIONS).mapNotNull { idx ->
                val start = idx * chunkSpan
                if (start >= totalSize) return@mapNotNull null
                val end = minOf(totalSize - 1L, (idx + 1) * chunkSpan - 1L)
                async(Dispatchers.IO) {
                    downloadByteRange(url, channel, start, end, cumulativeBytes, onChunk)
                }
            }
            jobs.awaitAll()
            channel.force(true)
        }
    }

    private fun probeEndpoint(url: String, fallbackSize: Long): Pair<Long, Boolean> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept-Encoding", "identity")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code probing ROM")
            val len = conn.contentLengthLong.takeIf { it > 0L } ?: fallbackSize
            val ranges = conn.getHeaderField("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
            len to ranges
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadByteRange(
        url: String,
        channel: FileChannel,
        start: Long,
        end: Long,
        cumulativeBytes: AtomicLong,
        onChunk: () -> Unit,
    ) = coroutineScope {
        val expectedLen = end - start + 1L
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Range", "bytes=$start-$end")
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("Expected HTTP 206 Partial Content for range $start-$end, got HTTP $code")
            }
            var position = start
            var remaining = expectedLen
            val rawBuf = ByteArray(BUFFER_BYTES)
            conn.inputStream.use { input ->
                while (remaining > 0L) {
                    ensureActive()
                    val maxRead = minOf(rawBuf.size.toLong(), remaining).toInt()
                    val n = input.read(rawBuf, 0, maxRead)
                    if (n < 0) break
                    var written = 0
                    val bb = ByteBuffer.wrap(rawBuf, 0, n)
                    while (bb.hasRemaining()) {
                        written += channel.write(bb, position + written)
                    }
                    position += n
                    remaining -= n
                    cumulativeBytes.addAndGet(n.toLong())
                    onChunk()
                }
            }
            if (remaining != 0L) {
                throw IOException("Truncated range $start-$end ($remaining bytes missing)")
            }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadSingleStream(
        url: String,
        partFile: File,
        expectedSize: Long,
        cumulativeBytes: AtomicLong,
        onChunk: () -> Unit,
    ) = coroutineScope {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code downloading ROM")
            var writtenTotal = 0L
            val buf = ByteArray(BUFFER_BYTES)
            conn.inputStream.use { input ->
                partFile.outputStream().use { out ->
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        writtenTotal += n
                        cumulativeBytes.addAndGet(n.toLong())
                        onChunk()
                    }
                    out.fd.sync()
                }
            }
            if (expectedSize > 0L && writtenTotal != expectedSize) {
                throw IOException("Incomplete download ($writtenTotal of $expectedSize bytes)")
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Reuse an existing `Roms/<Name (TAG)>` folder with the same console tag if one already exists on disk. */
    private fun resolveExistingSystemFolderName(romsRoot: File, desired: String): String {
        val desiredTag = Names.parseSystemFolder(desired)?.second?.uppercase() ?: return desired
        val children = romsRoot.listFiles() ?: return desired
        if (children.any { it.isDirectory && it.name == desired }) return desired
        val sameTag = children.firstOrNull {
            it.isDirectory && Names.parseSystemFolder(it.name)?.second?.uppercase() == desiredTag
        }
        return sameTag?.name ?: desired
    }

    private fun resolveExistingSafSystemFolderName(saf: SafTree, romsUri: Uri, desired: String): String {
        val desiredTag = Names.parseSystemFolder(desired)?.second?.uppercase() ?: return desired
        saf.child(romsUri, desired)?.takeIf { it.isDirectory }?.let { return it.name }
        val match = runCatching { saf.listChildren(romsUri) }.getOrNull()?.firstOrNull {
            it.isDirectory && Names.parseSystemFolder(it.name)?.second?.uppercase() == desiredTag
        }
        return match?.name ?: desired
    }
}
