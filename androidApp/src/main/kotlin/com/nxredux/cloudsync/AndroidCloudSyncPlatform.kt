package com.nxredux.cloudsync

import android.content.Context
import com.nxredux.mobile.runner.ContentRef
import com.nxredux.mobile.runner.writeAtomically
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android implementation of [CloudSyncPlatform], persisting cached `/catalog` JSON, ETag, and downloaded-ROM keys
 * inside `noBackupFilesDir/cloudsync/`.
 */
class AndroidCloudSyncPlatform(context: Context) : CloudSyncPlatform {
    private val appContext = context.applicationContext
    private val dir = File(appContext.noBackupFilesDir, "cloudsync").apply { mkdirs() }
    private val cacheFile = File(dir, "catalog-cache.json")
    private val etagFile = File(dir, "catalog-etag.txt")
    private val downloadedFile = File(dir, "downloaded-keys.txt")
    private val fileLock = Any()

    override suspend fun fetchCatalog(serverUrl: String): Result<CloudCatalogResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val prevEtag = synchronized(fileLock) {
                etagFile.takeIf { it.isFile }?.readText()?.trim()?.ifEmpty { null }
            }
            when (val out = CloudHttpClient.fetchCatalog(serverUrl, prevEtag)) {
                is CatalogFetchOutcome.Fresh -> {
                    synchronized(fileLock) {
                        if (!out.etag.isNullOrEmpty()) {
                            etagFile.writeAtomically(out.etag.encodeToByteArray())
                        }
                    }
                    out.catalog
                }
                CatalogFetchOutcome.NotModified -> {
                    readCachedCatalog()
                        ?: (CloudHttpClient.fetchCatalog(serverUrl, null) as CatalogFetchOutcome.Fresh).catalog
                }
            }
        }
    }

    override suspend fun readCachedCatalog(): CloudCatalogResponse? = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            if (!cacheFile.isFile) return@withContext null
            runCatching { CloudJson.decodeCatalog(cacheFile.readText()) }.getOrNull()
        }
    }

    override suspend fun writeCachedCatalog(catalog: CloudCatalogResponse) = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            runCatching {
                cacheFile.writeAtomically(CloudJson.encodeCatalog(catalog).encodeToByteArray())
            }
            Unit
        }
    }

    override suspend fun readDownloadedKeys(): Set<String> = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            if (!downloadedFile.isFile) return@withContext emptySet()
            runCatching {
                downloadedFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }.getOrDefault(emptySet())
        }
    }

    override suspend fun recordDownloadedKey(key: String) = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            val next = (if (downloadedFile.isFile) downloadedFile.readLines() else emptyList())
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableSet()
            if (next.add(key)) {
                runCatching { downloadedFile.writeAtomically(next.joinToString("\n").encodeToByteArray()) }
            }
            Unit
        }
    }

    override suspend fun removeDownloadedKey(key: String): Unit = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            if (!downloadedFile.isFile) return@withContext
            val next = downloadedFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && it != key }
            runCatching { downloadedFile.writeAtomically(next.joinToString("\n").encodeToByteArray()) }
            Unit
        }
    }

    override suspend fun downloadCloudGame(
        serverUrl: String,
        home: ContentRef,
        targetSystemFolder: String,
        game: CloudGame,
        onProgress: (CloudDownloadProgress) -> Unit,
    ): Result<DownloadedRom> =
        RangeDownloader.downloadGame(appContext, serverUrl, home, targetSystemFolder, game, onProgress)

    override suspend fun pullNewerSavesBeforeLaunch(serverUrl: String, consoleTag: String, romFileName: String) =
        withContext(Dispatchers.IO) {
            CloudSaveSync.pullForMenuLaunch(appContext, serverUrl, consoleTag, romFileName)
        }

    override fun flushPendingSavesAsync(serverUrl: String) {
        CloudSaveSync.flushPendingAsync(appContext, serverUrl)
    }
}
