package com.nxredux.cloudsync

import com.nxredux.mobile.library.GameEntry
import com.nxredux.mobile.runner.ContentRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.roundToLong

const val CLOUD_SOURCE_ID = "cloud"
const val CLOUD_REF_PREFIX = "nxcloud://"
const val CLOUD_BADGE = "Cloud"

@Serializable
data class CloudCompanion(
    val id: String,
    val filename: String,
    @SerialName("size_bytes") val sizeBytes: Long,
)

@Serializable
data class CloudGame(
    val id: String,
    val title: String,
    val console: String,
    @SerialName("console_folder") val consoleFolder: String = "",
    val filename: String,
    @SerialName("rom_stem") val romStem: String = "",
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("file_size_bytes") val fileSizeBytes: Long = sizeBytes,
    val source: String = "local",
    @SerialName("art_url") val artUrl: String? = null,
    @SerialName("full_mame_name") val fullMameName: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("disc_subfolder") val discSubfolder: String? = null,
    val companions: List<CloudCompanion> = emptyList(),
    val genre: String? = null,
    val developer: String? = null,
    val publisher: String? = null,
    @SerialName("release_year") val releaseYear: Int? = null,
    @SerialName("max_players") val maxPlayers: Int? = null,
    @SerialName("top_rank") val topRank: Int? = null,
    @SerialName("is_hidden_gem") val isHiddenGem: Boolean = false,
)

@Serializable
data class CloudCatalogResponse(
    @SerialName("scanned_at") val scannedAt: Double? = null,
    val count: Int = 0,
    val games: List<CloudGame> = emptyList(),
)

data class CloudDownloadProgress(
    val title: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long = 0L,
)

data class DownloadedRom(
    val romRef: ContentRef,
    val folderRef: ContentRef,
    val relativeDir: String,
    val lookupFolderRef: ContentRef,
    val lookupDir: String,
    val fileName: String,
    val boxartRef: ContentRef? = null,
)

sealed interface CloudUiModal {
    data class ServerUrlPrompt(val draft: String, val focus: Int = -1) : CloudUiModal
    data class Downloading(val progress: CloudDownloadProgress) : CloudUiModal
}

interface CloudSyncPlatform {
    suspend fun fetchCatalog(serverUrl: String): Result<CloudCatalogResponse>
    suspend fun readCachedCatalog(): CloudCatalogResponse?
    suspend fun writeCachedCatalog(catalog: CloudCatalogResponse)
    suspend fun readDownloadedKeys(): Set<String> = emptySet()
    suspend fun recordDownloadedKey(key: String) {}
    suspend fun removeDownloadedKey(key: String) {}
    suspend fun downloadCloudGame(
        serverUrl: String,
        home: ContentRef,
        targetSystemFolder: String,
        game: CloudGame,
        onProgress: (CloudDownloadProgress) -> Unit,
    ): Result<DownloadedRom>

    suspend fun pullNewerSavesBeforeLaunch(serverUrl: String, consoleTag: String, romFileName: String) {}
    fun flushPendingSavesAsync(serverUrl: String) {}
}

object NoCloudSyncPlatform : CloudSyncPlatform {
    override suspend fun fetchCatalog(serverUrl: String): Result<CloudCatalogResponse> =
        Result.failure(UnsupportedOperationException("Cloud sync not configured"))

    override suspend fun readCachedCatalog(): CloudCatalogResponse? = null
    override suspend fun writeCachedCatalog(catalog: CloudCatalogResponse) {}
    override suspend fun downloadCloudGame(
        serverUrl: String,
        home: ContentRef,
        targetSystemFolder: String,
        game: CloudGame,
        onProgress: (CloudDownloadProgress) -> Unit,
    ): Result<DownloadedRom> = Result.failure(UnsupportedOperationException("Cloud sync not configured"))
}

fun normalizeServerUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) return ""
    return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
        trimmed
    } else {
        "http://$trimmed"
    }
}

fun formatCloudSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> {
            val hundredths = ((bytes / gb) * 100.0).roundToLong()
            "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')} GB"
        }
        bytes >= mb -> {
            val tenths = ((bytes / mb) * 10.0).roundToLong()
            "${tenths / 10}.${tenths % 10} MB"
        }
        bytes >= kb -> "${(bytes / kb).roundToLong().coerceAtLeast(1)} KB"
        else -> "$bytes B"
    }
}

fun isCloudOnly(game: GameEntry): Boolean =
    game.sourceId == CLOUD_SOURCE_ID || game.ref.value.startsWith(CLOUD_REF_PREFIX)

fun cloudGameIdOf(game: GameEntry): String? =
    game.ref.value.removePrefix(CLOUD_REF_PREFIX).takeIf { game.ref.value.startsWith(CLOUD_REF_PREFIX) && it.isNotEmpty() }

fun cloudLookupKey(consoleTag: String, fileName: String): String =
    "${consoleTag.trim().uppercase()}/${fileName.lowercase()}"

fun minarchStemForCloud(fileName: String): String {
    val dot = fileName.lastIndexOf('.')
    return if (dot >= 0 && fileName.length - dot in 3..5) fileName.substring(0, dot) else fileName
}

@Serializable
data class CloudSaveFileMeta(
    val filename: String,
    @SerialName("size_bytes") val sizeBytes: Long = 0L,
    @SerialName("mtime_ms") val mtimeMs: Long = 0L,
    val sha256: String = "",
    @SerialName("is_rtc") val isRtc: Boolean = false,
)

@Serializable
data class CloudSaveMetaResponse(
    val console: String = "",
    @SerialName("rom_stem") val romStem: String = "",
    val files: List<CloudSaveFileMeta> = emptyList(),
)

@Serializable
data class PendingSaveUpload(
    val consoleTag: String,
    val romStem: String,
    val fileName: String,
    val localPath: String,
    val mtimeMs: Long,
    val sha256: String,
)

@Serializable
data class CloudSaveLedger(
    val syncedShaByKey: Map<String, String> = emptyMap(),
    val pending: List<PendingSaveUpload> = emptyList(),
)

object CloudJson {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodeCatalog(text: String): CloudCatalogResponse = json.decodeFromString(text)
    fun encodeCatalog(catalog: CloudCatalogResponse): String = json.encodeToString(catalog)
    fun decodeSaveMeta(text: String): CloudSaveMetaResponse = json.decodeFromString(text)
    fun decodeLedger(text: String): CloudSaveLedger = json.decodeFromString(text)
    fun encodeLedger(ledger: CloudSaveLedger): String = json.encodeToString(ledger)
}

