package com.nxredux.cloudsync

import android.content.Context
import com.nxredux.mobile.runner.CoreRegistry
import com.nxredux.mobile.runner.writeAtomically
import com.nxredux.mobile.storage.DataRoot
import com.nxredux.mobile.storage.NxPaths
import com.swordfish.libretrodroid.NxLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs

/**
 * Bidirectional cloud save sync against `/saves/{console}/{rom_stem}`:
 * 1. Before core boot (`pullBeforeBoot`): pulls any newer save / `.rtc` clock file from the server into `Saves/<TAG>/`.
 * 2. On game pause/exit (`pushGameSaves` / `onGameSessionEnded`): pushes updated saves from `Saves/<TAG>/` to the server,
 *    persisting an offline retry queue (`noBackupFilesDir/cloudsync/save-ledger.json`) whenever unreachable.
 */
object CloudSaveSync {
    private const val TAG = "NxCloudSave"
    private const val LEDGER_FILE = "save-ledger.json"
    private const val CLOCK_SKEW_TOLERANCE_MS = 2_000L
    private val SAVE_EXTENSIONS = setOf("srm", "sav", "dsv", "rtc", "bkr", "brm", "bin", "mcr", "mcd", "eep", "fla", "sra")
    private val BAK_REGEX = Regex("""\.\d{8}-\d{6}(-\d+)?\.bak$""", RegexOption.IGNORE_CASE)

    private val ledgerLock = Any()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Pulls newer saves for [paths] into `<dataRoot>/Saves/<ConsoleTag>/` right before the Libretro core loads SRAM.
     * Returns `true` when a non-RTC battery save was downloaded over an older or missing local file (so any stale
     * local auto-resume save state is skipped in favor of the newer cloud save).
     */
    fun pullBeforeBoot(
        context: Context,
        rawServerUrl: String,
        dataRoot: File,
        paths: NxPaths,
    ): Boolean = pullBeforeBootWithDir(cloudSyncDir(context), rawServerUrl, dataRoot, paths)

    internal fun pullBeforeBootWithDir(
        ledgerDir: File,
        rawServerUrl: String,
        dataRoot: File,
        paths: NxPaths,
    ): Boolean {
        val serverUrl = normalizeServerUrl(rawServerUrl)
        if (serverUrl.isEmpty()) return false

        // Flush any queued offline uploads first so we never pull an older server copy over our own queued save!
        flushPendingSyncWithDir(ledgerDir, serverUrl)

        val consoleTag = paths.savesDir.substringAfterLast('/')
        val stems = listOf(paths.saveStem, paths.stem).distinct()
        val savesDir = File(dataRoot, paths.savesDir)
        var batteryUpdated = false

        for (stem in stems) {
            val meta = runCatching { CloudHttpClient.fetchSaveMeta(serverUrl, consoleTag, stem) }
                .onFailure { NxLog.w(TAG, "pullBeforeBoot meta check skipped (offline): ${it.message}") }
                .getOrNull() ?: continue

            if (meta.files.isEmpty()) continue

            val pendingPaths = readLedger(ledgerDir).pending.mapTo(HashSet()) { it.localPath }

            for (remote in meta.files) {
                if (remote.sizeBytes <= 0L) continue
                val localFile = File(savesDir, remote.filename)
                if (localFile.absolutePath in pendingPaths) {
                    // Local file has an unsent offline update queued; never overwrite it!
                    continue
                }

                val shouldPull = if (!localFile.isFile || localFile.length() == 0L) {
                    true
                } else {
                    val localMtime = localFile.lastModified()
                    val remoteNewer = remote.mtimeMs > localMtime + CLOCK_SKEW_TOLERANCE_MS
                    if (!remoteNewer) {
                        false
                    } else {
                        val localSha = sha256Of(localFile)
                        localSha != remote.sha256
                    }
                }

                if (!shouldPull) continue

                runCatching {
                    val (bytes, headerMtime) = CloudHttpClient.downloadSaveBytes(serverUrl, consoleTag, stem, remote.filename)
                    if (bytes.isNotEmpty()) {
                        savesDir.mkdirs()
                        localFile.writeAtomically(bytes)
                        val mtimeToSet = headerMtime ?: remote.mtimeMs
                        if (mtimeToSet > 0L) {
                            localFile.setLastModified(mtimeToSet)
                        }
                        val sha = remote.sha256.ifEmpty { sha256Of(bytes) }
                        recordSynced(ledgerDir, ledgerKey(consoleTag, remote.filename), sha)
                        if (!remote.isRtc && !remote.filename.endsWith(".rtc", ignoreCase = true)) {
                            batteryUpdated = true
                        }
                        NxLog.i(TAG, "Pulled newer cloud save: $consoleTag/${remote.filename} (${bytes.size} bytes)")
                    }
                }.onFailure {
                    NxLog.w(TAG, "Failed pulling cloud save ${remote.filename}: ${it.message}")
                }
            }
        }
        return batteryUpdated
    }

    /** Pre-launch convenience wrapper called from the menu side before starting `:game`. */
    fun pullForMenuLaunch(context: Context, rawServerUrl: String, consoleTag: String, romFileName: String) {
        val serverUrl = normalizeServerUrl(rawServerUrl)
        if (serverUrl.isEmpty()) return
        val dataRoot = runCatching { DataRoot.of(context) }.getOrNull() ?: return
        val canonTag = CoreRegistry.consoleTag(consoleTag)
        val coreId = CoreRegistry.forTag(consoleTag)?.id ?: "core"
        val paths = NxPaths(canonTag, coreId, romFileName)
        pullBeforeBoot(context, serverUrl, dataRoot, paths)
    }

    /**
     * Scans `<dataRoot>/Saves/<ConsoleTag>/` for save files belonging to [paths] (battery SRAM, DS `.dsv`, Dreamcast
     * VMU, Saturn `.bkr`, and `.rtc` clock), uploads any modified files to `/saves/{console}/{rom_stem}`, and queues
     * them on disk if the server is offline/unreachable.
     */
    fun pushGameSavesSync(
        context: Context,
        rawServerUrl: String,
        dataRoot: File,
        paths: NxPaths,
    ) = pushGameSavesSyncWithDir(cloudSyncDir(context), rawServerUrl, dataRoot, paths)

    internal fun pushGameSavesSyncWithDir(
        ledgerDir: File,
        rawServerUrl: String,
        dataRoot: File,
        paths: NxPaths,
    ) {
        val consoleTag = paths.savesDir.substringAfterLast('/')
        val savesDir = File(dataRoot, paths.savesDir)
        if (!savesDir.isDirectory) return

        val stems = listOf(paths.saveStem, paths.stem).distinct()
        val files = savesDir.listFiles()?.filter { f ->
            f.isFile && f.length() > 0L && !isBackupOrTemp(f.name) && stems.any { matchesStem(f.name, it) }
        }.orEmpty()
        if (files.isEmpty()) return

        val serverUrl = normalizeServerUrl(rawServerUrl)
        val ledger = readLedger(ledgerDir)

        for (file in files) {
            val matchedStem = stems.first { matchesStem(file.name, it) }
            val sha = runCatching { sha256Of(file) }.getOrNull() ?: continue
            val key = ledgerKey(consoleTag, file.name)
            if (ledger.syncedShaByKey[key] == sha && ledger.pending.none { it.localPath == file.absolutePath }) {
                continue
            }

            val mtime = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
            if (serverUrl.isNotEmpty()) {
                val uploaded = runCatching {
                    CloudHttpClient.uploadSaveFile(serverUrl, consoleTag, matchedStem, file.name, file, mtime)
                }.onSuccess {
                    recordSynced(ledgerDir, key, sha, clearPendingPath = file.absolutePath)
                    NxLog.i(TAG, "Pushed updated save to cloud: $consoleTag/${file.name}")
                }.isSuccess
                if (uploaded) continue
            }

            enqueuePending(
                ledgerDir,
                PendingSaveUpload(
                    consoleTag = consoleTag,
                    romStem = matchedStem,
                    fileName = file.name,
                    localPath = file.absolutePath,
                    mtimeMs = mtime,
                    sha256 = sha,
                ),
            )
            NxLog.i(TAG, "Queued save for offline cloud sync: $consoleTag/${file.name}")
        }
    }

    /** Fire-and-forget push of modified saves on pause (non-blocking). */
    fun pushGameSavesAsync(context: Context, rawServerUrl: String, dataRoot: File, paths: NxPaths) {
        val dir = cloudSyncDir(context.applicationContext)
        bgScope.launch {
            pushGameSavesSyncWithDir(dir, rawServerUrl, dataRoot, paths)
        }
    }

    /** Fire-and-forget flush of any offline-queued saves (called on app resume and before launches). */
    fun flushPendingAsync(context: Context, rawServerUrl: String) {
        val dir = cloudSyncDir(context.applicationContext)
        val serverUrl = normalizeServerUrl(rawServerUrl)
        if (serverUrl.isEmpty()) return
        bgScope.launch {
            flushPendingSyncWithDir(dir, serverUrl)
        }
    }

    fun flushPendingSync(context: Context, rawServerUrl: String) =
        flushPendingSyncWithDir(cloudSyncDir(context), rawServerUrl)

    internal fun flushPendingSyncWithDir(ledgerDir: File, rawServerUrl: String) {
        val serverUrl = normalizeServerUrl(rawServerUrl)
        if (serverUrl.isEmpty()) return
        val current = readLedger(ledgerDir)
        if (current.pending.isEmpty()) return

        for (item in current.pending) {
            val file = File(item.localPath)
            if (!file.isFile || file.length() == 0L) {
                removePending(ledgerDir, item.localPath)
                continue
            }
            val liveSha = runCatching { sha256Of(file) }.getOrNull() ?: continue
            val liveMtime = file.lastModified().takeIf { it > 0L } ?: item.mtimeMs
            runCatching {
                CloudHttpClient.uploadSaveFile(serverUrl, item.consoleTag, item.romStem, item.fileName, file, liveMtime)
            }.onSuccess {
                recordSynced(ledgerDir, ledgerKey(item.consoleTag, item.fileName), liveSha, clearPendingPath = item.localPath)
                NxLog.i(TAG, "Flushed queued offline save: ${item.consoleTag}/${item.fileName}")
            }.onFailure {
                // Server still unreachable; leave remaining items queued
                return
            }
        }
    }

    private fun isBackupOrTemp(name: String): Boolean {
        val low = name.lowercase()
        return name.startsWith(".") ||
            low.endsWith(".bak") ||
            low.endsWith(".tmp") ||
            low.endsWith(".part") ||
            BAK_REGEX.containsMatchIn(low)
    }

    private fun matchesStem(fileName: String, stem: String): Boolean {
        if (isBackupOrTemp(fileName)) return false
        val low = fileName.lowercase()
        val stemLow = stem.lowercase()
        if (!low.startsWith(stemLow)) return false
        val tail = low.substring(stemLow.length)
        if (!tail.startsWith(".")) return false
        val ext = tail.removePrefix(".")
        if (ext in SAVE_EXTENSIONS || tail == ".a1.bin") return true
        val secondDot = tail.indexOf('.', 1)
        if (secondDot > 0) {
            val finalExt = tail.substring(secondDot + 1)
            if (finalExt in setOf("sav", "srm", "rtc", "bkr", "brm") || tail.substring(secondDot) == ".a1.bin") {
                return true
            }
        }
        return minarchStemForCloud(fileName).equals(stem, ignoreCase = true)
    }

    private fun ledgerKey(consoleTag: String, fileName: String): String =
        "${consoleTag.trim().uppercase()}/$fileName"

    private fun cloudSyncDir(context: Context): File =
        File(context.noBackupFilesDir, "cloudsync").apply { mkdirs() }

    private fun ledgerFile(ledgerDir: File): File =
        File(ledgerDir.apply { mkdirs() }, LEDGER_FILE)

    private fun readLedger(ledgerDir: File): CloudSaveLedger = synchronized(ledgerLock) {
        val f = ledgerFile(ledgerDir)
        if (!f.isFile) return CloudSaveLedger()
        runCatching { CloudJson.decodeLedger(f.readText()) }.getOrDefault(CloudSaveLedger())
    }

    private fun recordSynced(ledgerDir: File, key: String, sha: String, clearPendingPath: String? = null) = synchronized(ledgerLock) {
        val cur = readLedger(ledgerDir)
        val nextMap = cur.syncedShaByKey + (key to sha)
        val nextPending = if (clearPendingPath == null) cur.pending else cur.pending.filterNot { it.localPath == clearPendingPath }
        writeLedgerLocked(ledgerDir, CloudSaveLedger(nextMap, nextPending))
    }

    private fun enqueuePending(ledgerDir: File, item: PendingSaveUpload) = synchronized(ledgerLock) {
        val cur = readLedger(ledgerDir)
        val nextPending = cur.pending.filterNot { it.localPath == item.localPath } + item
        writeLedgerLocked(ledgerDir, cur.copy(pending = nextPending))
    }

    private fun removePending(ledgerDir: File, localPath: String) = synchronized(ledgerLock) {
        val cur = readLedger(ledgerDir)
        writeLedgerLocked(ledgerDir, cur.copy(pending = cur.pending.filterNot { it.localPath == localPath }))
    }

    private fun writeLedgerLocked(ledgerDir: File, ledger: CloudSaveLedger) {
        runCatching {
            ledgerFile(ledgerDir).writeAtomically(CloudJson.encodeLedger(ledger).encodeToByteArray())
        }.onFailure {
            NxLog.w(TAG, "Could not persist cloud save ledger", it)
        }
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Of(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
