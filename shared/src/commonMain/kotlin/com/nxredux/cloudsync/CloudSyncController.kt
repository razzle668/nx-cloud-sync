package com.nxredux.cloudsync

import com.nxredux.mobile.library.GameEntry
import com.nxredux.mobile.library.IndexedGame
import com.nxredux.mobile.library.IndexedSystem
import com.nxredux.mobile.library.LibraryIndex
import com.nxredux.mobile.library.Names
import com.nxredux.mobile.library.RomsSource
import com.nxredux.mobile.library.SystemFolder
import com.nxredux.mobile.runner.ContentRef
import com.nxredux.mobile.runner.CoreRegistry
import com.nxredux.mobile.settings.AppSettings
import com.nxredux.mobile.storage.GamePath
import com.nxredux.mobile.storage.GameRef
import com.nxredux.mobile.storage.Recents
import com.nxredux.mobile.ui.Listed
import com.nxredux.mobile.ui.keyboard.EntryField
import com.nxredux.mobile.ui.keyboard.PromptSpec
import com.nxredux.mobile.ui.nx.NxButton
import com.nxredux.mobile.ui.promptFocusStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates NX Cloud Sync state on the menu side:
 * - Cached & live `/catalog` merging
 * - Configurable Server URL modal (`Settings -> Library -> Cloud server`)
 * - Multi-connection HTTP Range ROM download into `NXRedux/Roms/<Console>/` with progress modal + auto-launch
 * - Pre-launch save pull and `Delete from Device` local ROM cleanup
 */
class CloudSyncController(
    private val scope: CoroutineScope,
    private val settings: AppSettings,
    private val source: RomsSource,
    private val platform: CloudSyncPlatform,
    private val clock: () -> Long? = { null },
    private val onCatalogChanged: suspend () -> Unit,
    private val onSettingsRefreshed: () -> Unit,
    private val onModalChanged: () -> Unit = {},
    private val onShowNotice: (String) -> Unit,
    private val onShowError: (String) -> Unit,
) {
    private val _modal = MutableStateFlow<CloudUiModal?>(null)
    val modal: StateFlow<CloudUiModal?> = _modal.asStateFlow()

    val isTextEntryOpen: Boolean
        get() = _modal.value is CloudUiModal.ServerUrlPrompt

    private fun setModal(next: CloudUiModal?) {
        val wasPrompt = _modal.value is CloudUiModal.ServerUrlPrompt
        _modal.value = next
        if (wasPrompt || next is CloudUiModal.ServerUrlPrompt) {
            onModalChanged()
        }
    }

    @kotlin.concurrent.Volatile
    var catalog: CloudCatalogResponse? = null
        private set

    @kotlin.concurrent.Volatile
    private var catalogById: Map<String, CloudGame> = emptyMap()

    @kotlin.concurrent.Volatile
    var downloadedKeys: Set<String> = emptySet()
        private set

    private var refreshJob: Job? = null
    private var activeDownloadJob: Job? = null

    val serverUrl: String
        get() = normalizeServerUrl(settings.cloudServerUrl)

    fun serverSecondaryLabel(): String {
        val url = serverUrl
        if (url.isEmpty()) return "Not set"
        val count = catalog?.count
        return if (count != null && count > 0) "$url · $count games" else url
    }

    /** Load cached catalog + downloaded keys on startup, then refresh `/catalog` in background if configured. */
    fun initialize() {
        scope.launch {
            downloadedKeys = runCatching { platform.readDownloadedKeys() }.getOrDefault(emptySet())
            val cached = runCatching { platform.readCachedCatalog() }.getOrNull()
            if (cached != null && serverUrl.isNotEmpty()) {
                setCatalogInternal(cached)
                onCatalogChanged()
            }
            if (serverUrl.isNotEmpty()) {
                platform.flushPendingSavesAsync(serverUrl)
                refreshCatalog(silent = true)
            }
        }
    }

    fun onAppResumed() {
        val url = serverUrl
        if (url.isNotEmpty()) {
            platform.flushPendingSavesAsync(url)
        }
    }

    fun refreshCatalog(silent: Boolean = false) {
        val url = serverUrl
        if (url.isEmpty()) {
            if (catalog != null) {
                catalog = null
                catalogById = emptyMap()
                scope.launch { onCatalogChanged() }
            }
            return
        }
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val res = platform.fetchCatalog(url)
            res.onSuccess { fresh ->
                setCatalogInternal(fresh)
                runCatching { platform.writeCachedCatalog(fresh) }
                onCatalogChanged()
                onSettingsRefreshed()
                if (!silent) onShowNotice("Cloud catalog synced (${fresh.games.size} games)")
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!silent) onShowNotice("Cloud server unreachable (${err.message ?: "offline"})")
            }
        }
    }

    private fun setCatalogInternal(next: CloudCatalogResponse) {
        catalog = next
        catalogById = next.games.associateBy { it.id }
    }

    fun mergeSystems(
        localSystems: List<SystemFolder>,
        defaultTags: Map<String, String>,
        hidden: Set<String>,
    ): List<SystemFolder> {
        if (serverUrl.isEmpty()) return localSystems
        return CloudCatalogMerger.merge(localSystems, catalog, defaultTags, hidden, serverUrl = serverUrl)
    }

    fun canDeleteFromDevice(entry: Listed): Boolean =
        CloudCatalogMerger.canDeleteFromDevice(entry, catalog, downloadedKeys)

    fun openServerUrlPrompt() {
        setModal(CloudUiModal.ServerUrlPrompt(draft = settings.cloudServerUrl))
    }

    fun updateServerUrlDraft(text: String) {
        val current = _modal.value as? CloudUiModal.ServerUrlPrompt ?: return
        _modal.value = current.copy(draft = text.take(256))
        onModalChanged()
    }

    internal fun promptSpec(): PromptSpec? {
        val m = _modal.value as? CloudUiModal.ServerUrlPrompt ?: return null
        return PromptSpec(
            id = "cloud-server-url",
            fields = listOf(EntryField("Cloud server URL (e.g. http://100.x.x.x:8095)", m.draft)),
            setters = listOf(::updateServerUrlDraft),
            confirmLabel = "Save",
        )
    }

    /** Intercepts controller/touch buttons while a Cloud modal is open. Returns true if consumed. */
    fun onButton(button: NxButton): Boolean {
        return when (val m = _modal.value) {
            null -> false
            is CloudUiModal.ServerUrlPrompt -> {
                promptFocusStep(m.focus, button)?.let {
                    _modal.value = m.copy(focus = it)
                    return true
                }
                if (button == NxButton.A && m.focus == 1) {
                    setModal(null)
                    return true
                }
                when (button) {
                    NxButton.A, NxButton.START -> {
                        val cleaned = normalizeServerUrl(m.draft)
                        val changed = cleaned != serverUrl
                        settings.cloudServerUrl = cleaned
                        setModal(null)
                        onSettingsRefreshed()
                        if (cleaned.isEmpty()) {
                            catalog = null
                            catalogById = emptyMap()
                            scope.launch { onCatalogChanged() }
                            onShowNotice("Cloud sync disabled")
                        } else if (changed || catalog == null) {
                            refreshCatalog(silent = false)
                        }
                        true
                    }
                    NxButton.B, NxButton.MENU -> {
                        setModal(null)
                        true
                    }
                    else -> true
                }
            }
            is CloudUiModal.Downloading -> {
                if (button == NxButton.B) cancelDownload()
                true
            }
        }
    }

    fun onBack(): Boolean {
        return when (_modal.value) {
            null -> false
            is CloudUiModal.ServerUrlPrompt -> {
                setModal(null)
                true
            }
            is CloudUiModal.Downloading -> {
                cancelDownload()
                true
            }
        }
    }

    fun cancelDownload() {
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        setModal(null)
        onShowNotice("Download cancelled")
    }

    /**
     * Downloads a Cloud-only game into `NXRedux/Roms/<ConsoleFolder>/` with live progress, inserts it into the
     * persisted [LibraryIndex] via [insertIntoIndex], and returns the updated local [Listed] entry so [LaunchController]
     * launches it immediately.
     */
    suspend fun downloadForLaunch(
        entry: Listed,
        home: ContentRef?,
        insertIntoIndex: suspend (DownloadedRom, CloudGame, SystemFolder) -> Listed?,
    ): Listed? {
        val url = serverUrl
        if (url.isEmpty()) {
            onShowError("Set your Cloud server URL in Settings → Library first.")
            return null
        }
        if (home == null) {
            onShowError("Pick a Home folder in Settings → Library before downloading cloud games.")
            return null
        }
        val gameId = cloudGameIdOf(entry.game)
        val cloudGame = gameId?.let { catalogById[it] } ?: run {
            onShowError("Cloud catalog entry not found. Try Rescan in Settings → Library.")
            return null
        }

        val console = CoreRegistry.consoleOf(entry.system.tag)
        val cTag = CoreRegistry.consoleTag(entry.system.tag)
        val folderName = entry.system.folderName.ifEmpty {
            cloudGame.consoleFolder.ifEmpty {
                console?.let { Names.systemFolderName(it, cTag) } ?: cTag
            }
        }

        _modal.value = CloudUiModal.Downloading(
            CloudDownloadProgress(
                title = entry.game.shownName,
                downloadedBytes = 0L,
                totalBytes = cloudGame.sizeBytes,
            ),
        )

        val deferred = CompletableDeferred<Result<DownloadedRom>>()
        val dlJob = scope.launch {
            val res = platform.downloadCloudGame(url, home, folderName, cloudGame) { prog ->
                if (_modal.value is CloudUiModal.Downloading) {
                    _modal.value = CloudUiModal.Downloading(prog.copy(title = entry.game.shownName))
                }
            }
            deferred.complete(res)
        }
        activeDownloadJob = dlJob

        val result = try {
            deferred.await()
        } catch (e: CancellationException) {
            dlJob.cancel()
            if (_modal.value is CloudUiModal.Downloading) _modal.value = null
            return null
        } finally {
            if (activeDownloadJob === dlJob) activeDownloadJob = null
            if (_modal.value is CloudUiModal.Downloading) _modal.value = null
        }

        val downloaded = result.getOrElse { err ->
            if (err !is CancellationException) {
                onShowError("Download failed: ${err.message ?: err::class.simpleName}")
            }
            return null
        }

        val key = cloudLookupKey(cTag, downloaded.fileName)
        downloadedKeys = downloadedKeys + key
        runCatching { platform.recordDownloadedKey(key) }

        return insertIntoIndex(downloaded, cloudGame, entry.system)
    }

    /** Inserts a freshly downloaded ROM into [LibraryIndex] without requiring a full storage tree walk. */
    fun withDownloadedGame(
        index: LibraryIndex,
        downloaded: DownloadedRom,
        cloudGame: CloudGame,
        system: SystemFolder,
    ): LibraryIndex {
        val now = clock()
        val newGame = IndexedGame(
            source = Recents.HOME,
            dir = downloaded.relativeDir,
            file = downloaded.fileName,
            ref = downloaded.romRef.value,
            folder = downloaded.folderRef.value,
            name = cloudGame.displayName?.takeIf { it.isNotBlank() }
                ?: cloudGame.title.ifEmpty { Names.plainName(Names.stripExtension(downloaded.fileName)) },
            boxart = downloaded.boxartRef?.value,
            lookupDir = downloaded.lookupDir,
            firstSeen = now,
            hiddenCopies = listOf(GamePath.of(GameRef(CLOUD_SOURCE_ID, downloaded.relativeDir, downloaded.fileName))),
        )
        val targetTag = system.tag
        val existingSys = index.systems.firstOrNull { !it.unassigned && it.tag == targetTag }
        val updatedSystems = if (existingSys != null) {
            index.systems.map { s ->
                if (s !== existingSys) s
                else {
                    val filtered = s.games.filterNot {
                        it.source == Recents.HOME && it.dir == newGame.dir && it.file.equals(newGame.file, ignoreCase = true)
                    }
                    s.copy(games = (filtered + newGame).sortedBy { it.name.lowercase() })
                }
            }
        } else {
            val console = CoreRegistry.consoleOf(targetTag)
            index.systems + IndexedSystem(
                tag = targetTag,
                displayName = system.displayName.ifEmpty { console?.displayName ?: targetTag },
                folderName = system.folderName,
                games = listOf(newGame),
            )
        }
        return index.copy(systems = updatedSystems)
    }

    /** Pulls newer cloud saves before launching a local game (silent no-op if offline or unconfigured). */
    suspend fun pullSavesBeforeLaunch(entry: Listed) {
        val url = serverUrl
        if (url.isEmpty() || isCloudOnly(entry.game)) return
        val cTag = CoreRegistry.consoleTag(entry.system.tag)
        runCatching { platform.pullNewerSavesBeforeLaunch(url, cTag, entry.game.fileName) }
    }

    /**
     * Deletes ONLY the local ROM (and its local disc-folder companions if inside a dedicated disc folder) from the
     * phone to reclaim storage, leaving the server ROM and both local & server saves untouched.
     */
    suspend fun deleteLocalRomOnly(
        entry: Listed,
        removeFromIndex: suspend (GameEntry) -> Unit,
    ): Boolean {
        val g = entry.game
        if (isCloudOnly(g) || g.sourceId != Recents.HOME) return false

        val isDiscFolder = g.lookupDir != g.relativeDir
        if (isDiscFolder) {
            // Delete companion tracks inside the dedicated disc subfolder, then remove the empty subfolder
            val children = runCatching { source.listChildren(g.folder) }.getOrDefault(emptyList())
            var deletedMain = false
            for (child in children) {
                if (!child.isDirectory) {
                    val ok = source.delete(g.folder, child.name)
                    if (child.name == g.fileName && ok) deletedMain = true
                }
            }
            if (!deletedMain) return false
            // Best-effort cleanup of the now-empty disc directory under Roms/<System>/
            val discDirName = g.relativeDir.substringAfterLast('/')
            val parentPath = g.folder.value.substringBeforeLast('/')
            if (discDirName.isNotEmpty() && parentPath.isNotEmpty() && parentPath != g.folder.value) {
                runCatching { source.deleteEmptyDirectory(ContentRef(parentPath), discDirName) }
            }
        } else {
            // Also delete companion .bin/.chd tracks if this game was a loose .cue/.m3u with known cloud companions
            val cTag = CoreRegistry.consoleTag(entry.system.tag)
            val matchedCloud = catalog?.games?.firstOrNull {
                CoreRegistry.consoleTag(it.console) == cTag && it.filename.equals(g.fileName, ignoreCase = true)
            }
            if (!source.delete(g.folder, g.fileName)) return false
            matchedCloud?.companions?.forEach { comp ->
                runCatching { source.delete(g.folder, comp.filename) }
            }
        }

        removeFromIndex(g)
        return true
    }

    /** Removes a deleted local ROM from [LibraryIndex] so the Cloud catalog entry re-appears immediately. */
    fun withoutLocalGame(index: LibraryIndex, game: GameEntry): LibraryIndex {
        var changed = false
        val nextSystems = index.systems.mapNotNull { s ->
            val remaining = s.games.filterNot {
                it.source == game.sourceId && it.dir == game.relativeDir && it.file == game.fileName
            }
            if (remaining.size != s.games.size) changed = true
            if (remaining.isEmpty() && s.folderName.isEmpty()) null else s.copy(games = remaining)
        }
        return if (changed) index.copy(systems = nextSystems) else index
    }
}
