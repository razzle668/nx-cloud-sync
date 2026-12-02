package com.nxredux.cloudsync

import com.nxredux.mobile.runner.ContentRef
import com.nxredux.mobile.storage.IosStoragePaths
import com.nxredux.mobile.ui.nowMs
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.fileHandleForWritingAtPath
import platform.Foundation.writeData
import com.nxredux.mobile.storage.toNSData
import kotlinx.cinterop.ExperimentalForeignApi

/**
 * iOS implementation of [CloudSyncPlatform] using Ktor's [Darwin] HTTP engine and `Application Support/nx-cloud-sync/cloudsync/`
 * for ETag, catalog cache, downloaded-ROM keys, and offline save-sync ledger persistence.
 */
@OptIn(ExperimentalForeignApi::class)
class IosCloudSyncPlatform : CloudSyncPlatform {
    private val dir = IosStoragePaths.cloudSyncDir
    private val cachePath = "$dir/catalog-cache.json"
    private val etagPath = "$dir/catalog-etag.txt"
    private val downloadedPath = "$dir/downloaded-keys.txt"
    private val ledgerPath = "$dir/save-ledger.json"

    private val fileMutex = Mutex()
    private val ledgerMutex = Mutex()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client by lazy {
        HttpClient(Darwin) {
            expectSuccess = false
        }
    }

    override suspend fun fetchCatalog(serverUrl: String): Result<CloudCatalogResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanBase = normalizeServerUrl(serverUrl)
            require(cleanBase.isNotEmpty()) { "Server URL is empty" }
            val prevEtag = fileMutex.withLock {
                IosStoragePaths.readText(etagPath)?.trim()?.ifEmpty { null }
            }
            val resp = client.get("$cleanBase/catalog") {
                header(HttpHeaders.AcceptEncoding, "gzip")
                if (!prevEtag.isNullOrEmpty()) {
                    header(HttpHeaders.IfNoneMatch, prevEtag)
                }
            }
            when (resp.status) {
                HttpStatusCode.NotModified -> {
                    readCachedCatalog() ?: run {
                        val fresh = client.get("$cleanBase/catalog") {
                            header(HttpHeaders.AcceptEncoding, "gzip")
                        }
                        if (!fresh.status.isSuccess()) error("HTTP ${fresh.status.value} from /catalog")
                        fresh.headers[HttpHeaders.ETag]?.let { etag ->
                            fileMutex.withLock { IosStoragePaths.writeTextAtomically(etagPath, etag) }
                        }
                        CloudJson.decodeCatalog(fresh.bodyAsText())
                    }
                }
                else -> {
                    if (!resp.status.isSuccess()) error("HTTP ${resp.status.value} from /catalog")
                    resp.headers[HttpHeaders.ETag]?.let { etag ->
                        fileMutex.withLock { IosStoragePaths.writeTextAtomically(etagPath, etag) }
                    }
                    CloudJson.decodeCatalog(resp.bodyAsText())
                }
            }
        }
    }

    override suspend fun readCachedCatalog(): CloudCatalogResponse? = withContext(Dispatchers.IO) {
        fileMutex.withLock {
            val text = IosStoragePaths.readText(cachePath) ?: return@withLock null
            runCatching { CloudJson.decodeCatalog(text) }.getOrNull()
        }
    }

    override suspend fun writeCachedCatalog(catalog: CloudCatalogResponse) {
        withContext(Dispatchers.IO) {
            fileMutex.withLock {
                runCatching { IosStoragePaths.writeTextAtomically(cachePath, CloudJson.encodeCatalog(catalog)) }
            }
        }
    }

    override suspend fun readDownloadedKeys(): Set<String> = withContext(Dispatchers.IO) {
        fileMutex.withLock {
            val text = IosStoragePaths.readText(downloadedPath) ?: return@withLock emptySet()
            text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }
    }

    override suspend fun recordDownloadedKey(key: String) {
        withContext(Dispatchers.IO) {
            fileMutex.withLock {
                val existing = (IosStoragePaths.readText(downloadedPath) ?: "")
                    .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
                if (existing.add(key)) {
                    IosStoragePaths.writeTextAtomically(downloadedPath, existing.joinToString("\n"))
                }
            }
        }
    }

    override suspend fun removeDownloadedKey(key: String) {
        withContext(Dispatchers.IO) {
            fileMutex.withLock {
                val existing = IosStoragePaths.readText(downloadedPath) ?: return@withLock
                val next = existing.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && it != key }.toList()
                IosStoragePaths.writeTextAtomically(downloadedPath, next.joinToString("\n"))
            }
        }
    }

    override suspend fun downloadCloudGame(
        serverUrl: String,
        home: ContentRef,
        targetSystemFolder: String,
        game: CloudGame,
        onProgress: (CloudDownloadProgress) -> Unit,
    ): Result<DownloadedRom> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanBase = normalizeServerUrl(serverUrl)
            require(cleanBase.isNotEmpty()) { "Server URL is empty" }

            val romsBase = "${home.value}/Roms/$targetSystemFolder"
            val sub = game.discSubfolder?.trim('/')?.takeIf { it.isNotEmpty() }
            val targetDir = if (sub != null) "$romsBase/$sub" else romsBase
            IosStoragePaths.ensureDir(targetDir)

            val totalBytes = (game.fileSizeBytes.takeIf { it > 0L } ?: game.sizeBytes) +
                game.companions.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            var downloadedSoFar = 0L
            val startedMs = nowMs()

            suspend fun downloadToFile(itemId: String, destPath: String) {
                val partPath = "$destPath.part"
                IosStoragePaths.deleteFile(partPath)
                NSFileManager.defaultManager.createFileAtPath(partPath, contents = null, attributes = null)
                val handle = NSFileHandle.fileHandleForWritingAtPath(partPath)
                    ?: error("Cannot open $partPath for writing")
                try {
                    client.prepareGet("$cleanBase/download/${itemId.encodeURLPathPart()}").execute { resp ->
                        if (!resp.status.isSuccess()) error("HTTP ${resp.status.value} downloading $itemId")
                        val channel = resp.bodyAsChannel()
                        val buf = ByteArray(64 * 1024)
                        while (!channel.isClosedForRead) {
                            val read = channel.readAvailable(buf, 0, buf.size)
                            if (read <= 0) break
                            val slice = if (read == buf.size) buf else buf.copyOf(read)
                            handle.writeData(slice.toNSData())
                            downloadedSoFar += read
                            val elapsedSec = ((nowMs() - startedMs).coerceAtLeast(1L)) / 1000.0
                            val speed = (downloadedSoFar / elapsedSec).toLong()
                            onProgress(
                                CloudDownloadProgress(
                                    title = game.title,
                                    downloadedBytes = downloadedSoFar,
                                    totalBytes = totalBytes.coerceAtLeast(downloadedSoFar),
                                    speedBytesPerSec = speed,
                                ),
                            )
                        }
                    }
                } catch (t: Throwable) {
                    handle.closeAndReturnError(null)
                    IosStoragePaths.deleteFile(partPath)
                    throw t
                }
                handle.closeAndReturnError(null)
                check(IosStoragePaths.moveFile(partPath, destPath)) { "Could not move $partPath to $destPath" }
            }

            val romPath = "$targetDir/${game.filename}"
            downloadToFile(game.id, romPath)
            for (comp in game.companions) {
                downloadToFile(comp.id, "$targetDir/${comp.filename}")
            }

            var boxartRef: ContentRef? = null
            val artUrl = game.artUrl?.takeIf { it.isNotBlank() }
            if (artUrl != null) {
                val fullArtUrl = if (artUrl.startsWith("http://") || artUrl.startsWith("https://")) {
                    artUrl
                } else {
                    "$cleanBase/${artUrl.trimStart('/')}"
                }
                val stem = minarchStemForCloud(game.filename)
                val artDir = "${home.value}/BoxArt/$targetSystemFolder"
                val artPath = "$artDir/$stem.png"
                runCatching {
                    val resp = client.get(fullArtUrl)
                    if (resp.status.isSuccess()) {
                        val bytes = resp.readRawBytes()
                        if (bytes.isNotEmpty() && IosStoragePaths.writeBytesAtomically(artPath, bytes)) {
                            boxartRef = ContentRef(artPath)
                        }
                    }
                }
            }

            val relDir = if (sub != null) "Roms/$targetSystemFolder/$sub" else "Roms/$targetSystemFolder"
            DownloadedRom(
                romRef = ContentRef(romPath),
                folderRef = ContentRef(targetDir),
                relativeDir = relDir,
                lookupFolderRef = ContentRef(romsBase),
                lookupDir = "Roms/$targetSystemFolder",
                fileName = game.filename,
                boxartRef = boxartRef,
            )
        }
    }

    override suspend fun pullNewerSavesBeforeLaunch(serverUrl: String, consoleTag: String, romFileName: String) {
        val cleanBase = normalizeServerUrl(serverUrl)
        if (cleanBase.isEmpty()) return
        withContext(Dispatchers.IO) {
            flushPendingSync(cleanBase)
            val stem = minarchStemForCloud(romFileName)
            val savesDir = "${IosStoragePaths.homeDir}/Saves/$consoleTag"
            val metaUrl = "$cleanBase/saves/${consoleTag.encodeURLPathPart()}/${stem.encodeURLPathPart()}/meta"
            val meta = runCatching {
                val resp = client.get(metaUrl)
                if (resp.status == HttpStatusCode.NotFound) return@runCatching null
                if (!resp.status.isSuccess()) return@runCatching null
                CloudJson.decodeSaveMeta(resp.bodyAsText())
            }.getOrNull() ?: return@withContext

            if (meta.files.isEmpty()) return@withContext
            val pendingPaths = ledgerMutex.withLock { readLedger().pending.mapTo(HashSet()) { it.localPath } }

            for (remote in meta.files) {
                if (remote.sizeBytes <= 0L) continue
                val localPath = "$savesDir/${remote.filename}"
                if (localPath in pendingPaths) continue

                val shouldPull = if (!IosStoragePaths.fileExists(localPath) || IosStoragePaths.fileSize(localPath) == 0L) {
                    true
                } else {
                    val localMtime = IosStoragePaths.fileMtimeMs(localPath)
                    if (remote.mtimeMs <= localMtime + CLOCK_SKEW_TOLERANCE_MS) {
                        false
                    } else {
                        val localBytes = IosStoragePaths.readBytes(localPath)
                        localBytes == null || IosStoragePaths.sha256Hex(localBytes) != remote.sha256
                    }
                }
                if (!shouldPull) continue

                runCatching {
                    val dlUrl = "$cleanBase/saves/${consoleTag.encodeURLPathPart()}/${stem.encodeURLPathPart()}?filename=${remote.filename.encodeURLPathPart()}"
                    val resp = client.get(dlUrl) { header(HttpHeaders.AcceptEncoding, "identity") }
                    if (resp.status.isSuccess()) {
                        val bytes = resp.readRawBytes()
                        if (bytes.isNotEmpty() && IosStoragePaths.writeBytesAtomically(localPath, bytes)) {
                            val headerMtime = resp.headers["X-Save-Mtime-Ms"]?.toLongOrNull()
                            val mtimeToSet = headerMtime ?: remote.mtimeMs
                            if (mtimeToSet > 0L) IosStoragePaths.setFileMtimeMs(localPath, mtimeToSet)
                            val sha = remote.sha256.ifEmpty { IosStoragePaths.sha256Hex(bytes) }
                            ledgerMutex.withLock {
                                val current = readLedger()
                                writeLedger(current.copy(syncedShaByKey = current.syncedShaByKey + ("${consoleTag.uppercase()}/${remote.filename}" to sha)))
                            }
                        }
                    }
                }
            }
        }
    }

    override fun flushPendingSavesAsync(serverUrl: String) {
        val cleanBase = normalizeServerUrl(serverUrl)
        if (cleanBase.isEmpty()) return
        bgScope.launch {
            flushPendingSync(cleanBase)
        }
    }

    suspend fun pushSaveFile(serverUrl: String, consoleTag: String, romStem: String, fileName: String, localPath: String) {
        val cleanBase = normalizeServerUrl(serverUrl)
        if (cleanBase.isEmpty()) return
        withContext(Dispatchers.IO) {
            val bytes = IosStoragePaths.readBytes(localPath) ?: return@withContext
            if (bytes.isEmpty()) return@withContext
            val sha = IosStoragePaths.sha256Hex(bytes)
            val mtimeMs = IosStoragePaths.fileMtimeMs(localPath).takeIf { it > 0L } ?: nowMs()
            val key = "${consoleTag.uppercase()}/$fileName"
            val alreadySynced = ledgerMutex.withLock { readLedger().syncedShaByKey[key] == sha }
            if (alreadySynced) return@withContext

            val uploaded = runCatching { uploadSaveBytes(cleanBase, consoleTag, romStem, fileName, bytes, mtimeMs) }.isSuccess
            ledgerMutex.withLock {
                val cur = readLedger()
                if (uploaded) {
                    writeLedger(
                        cur.copy(
                            syncedShaByKey = cur.syncedShaByKey + (key to sha),
                            pending = cur.pending.filterNot { it.localPath == localPath },
                        ),
                    )
                } else {
                    val item = PendingSaveUpload(consoleTag, romStem, fileName, localPath, mtimeMs, sha)
                    writeLedger(cur.copy(pending = cur.pending.filterNot { it.localPath == localPath } + item))
                }
            }
        }
    }

    private suspend fun flushPendingSync(cleanBase: String) {
        val pending = ledgerMutex.withLock { readLedger().pending }
        if (pending.isEmpty()) return
        for (item in pending) {
            val bytes = IosStoragePaths.readBytes(item.localPath) ?: continue
            val ok = runCatching {
                uploadSaveBytes(cleanBase, item.consoleTag, item.romStem, item.fileName, bytes, item.mtimeMs)
            }.isSuccess
            if (ok) {
                val key = "${item.consoleTag.uppercase()}/${item.fileName}"
                ledgerMutex.withLock {
                    val cur = readLedger()
                    writeLedger(
                        cur.copy(
                            syncedShaByKey = cur.syncedShaByKey + (key to item.sha256),
                            pending = cur.pending.filterNot { it.localPath == item.localPath && it.sha256 == item.sha256 },
                        ),
                    )
                }
            }
        }
    }

    private suspend fun uploadSaveBytes(
        cleanBase: String,
        consoleTag: String,
        romStem: String,
        fileName: String,
        bytes: ByteArray,
        mtimeMs: Long,
    ) {
        val url = "$cleanBase/saves/${consoleTag.encodeURLPathPart()}/${romStem.encodeURLPathPart()}"
        val resp = client.post(url) {
            contentType(ContentType.Application.OctetStream)
            header("X-Save-Filename", fileName)
            header("X-Save-Mtime-Ms", mtimeMs.toString())
            setBody(bytes)
        }
        if (!resp.status.isSuccess()) error("HTTP ${resp.status.value} uploading save $fileName")
    }

    private fun readLedger(): CloudSaveLedger {
        val text = IosStoragePaths.readText(ledgerPath) ?: return CloudSaveLedger()
        return runCatching { CloudJson.decodeLedger(text) }.getOrDefault(CloudSaveLedger())
    }

    private fun writeLedger(ledger: CloudSaveLedger) {
        runCatching { IosStoragePaths.writeTextAtomically(ledgerPath, CloudJson.encodeLedger(ledger)) }
    }

    private companion object {
        const val CLOCK_SKEW_TOLERANCE_MS = 2_000L
    }
}
