package com.nxredux.cloudsync

import com.nxredux.mobile.library.GameEntry
import com.nxredux.mobile.library.Names
import com.nxredux.mobile.library.SystemFolder
import com.nxredux.mobile.runner.ContentRef
import com.nxredux.mobile.runner.CoreRegistry
import com.nxredux.mobile.storage.GamePath
import com.nxredux.mobile.storage.GameRef
import com.nxredux.mobile.storage.Recents
import com.nxredux.mobile.ui.Listed

/**
 * Merges remote `/catalog` games with NX Redux's scanned local `SystemFolder` list:
 * - Local games remain offline-ready as scanned (never duplicated by a Cloud entry).
 * - Remote-only games appear in their console's `SystemFolder` wearing the `Cloud` badge and formatted file size.
 */
object CloudCatalogMerger {

    fun merge(
        localSystems: List<SystemFolder>,
        catalog: CloudCatalogResponse?,
        defaultTags: Map<String, String>,
        hidden: Set<String> = emptySet(),
        serverUrl: String = "",
    ): List<SystemFolder> {
        val remoteGames = catalog?.games?.takeIf { it.isNotEmpty() } ?: return localSystems

        // Collect all local files per canonical console tag so downloaded games stay local/offline
        val localKeys = HashSet<String>()
        for (sys in localSystems) {
            if (sys.unassigned || sys.android) continue
            val cTag = CoreRegistry.consoleTag(sys.tag)
            for (g in sys.games) {
                if (!isCloudOnly(g)) {
                    localKeys += cloudLookupKey(cTag, g.fileName)
                }
            }
        }

        // Map each remote-only game to its effective phone tag (respecting user's Default Emulators setting)
        val remoteByTag = LinkedHashMap<String, MutableList<GameEntry>>()
        val folderHintByConsoleTag = HashMap<String, String>()
        for (sys in localSystems) {
            if (!sys.unassigned && !sys.android && sys.folderName.isNotEmpty()) {
                folderHintByConsoleTag.getOrPut(CoreRegistry.consoleTag(sys.tag)) { sys.folderName }
            }
        }

        for (cg in remoteGames) {
            val console = CoreRegistry.consoleOf(cg.console) ?: continue
            val cTag = console.defaultTag
            if (cloudLookupKey(cTag, cg.filename) in localKeys) continue

            val effectiveTag = console.defaultTagFor(defaultTags[console.id])
            if (CoreRegistry.forTag(effectiveTag) == null) continue

            val sysFolderName = folderHintByConsoleTag[cTag]
                ?: cg.consoleFolder.ifEmpty { Names.systemFolderName(console, cTag) }
            val lookupDir = "Roms/$sysFolderName"
            val relDir = if (!cg.discSubfolder.isNullOrEmpty()) "$lookupDir/${cg.discSubfolder}" else lookupDir
            val gamePath = GamePath.of(GameRef(CLOUD_SOURCE_ID, relDir, cg.filename))
            if (hidden.isNotEmpty() && gamePath in hidden) continue

            val cleanBase = normalizeServerUrl(serverUrl)
            val resolvedArtRef = cg.artUrl?.takeIf { it.isNotBlank() }?.let { raw ->
                when {
                    raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> ContentRef(raw)
                    cleanBase.isNotEmpty() -> ContentRef("$cleanBase${if (raw.startsWith('/')) raw else "/$raw"}")
                    else -> null
                }
            }
            val entry = GameEntry(
                ref = ContentRef("$CLOUD_REF_PREFIX${cg.id}"),
                fileName = cg.filename,
                shownName = cg.displayName?.takeIf { it.isNotBlank() }
                    ?: cg.title.ifEmpty { Names.plainName(Names.stripExtension(cg.filename)) },
                folder = ContentRef("$CLOUD_REF_PREFIX$cTag"),
                sourceId = CLOUD_SOURCE_ID,
                relativeDir = relDir,
                lookupDir = lookupDir,
                boxartRef = resolvedArtRef,
                subtitle = formatCloudSize(cg.sizeBytes),
                hiddenCopies = listOf(GameRef(Recents.HOME, relDir, cg.filename)),
                badge = CLOUD_BADGE,
                genre = cg.genre,
                developer = cg.developer,
                publisher = cg.publisher,
                releaseYear = cg.releaseYear,
                maxPlayers = cg.maxPlayers,
                topRank = cg.topRank,
                isHiddenGem = cg.isHiddenGem,
            )
            remoteByTag.getOrPut(effectiveTag) { ArrayList() } += entry
        }

        // Ensure local games that also exist on the server carry their cloud GameRef in hiddenCopies and server metadata
        val cloudByKey = remoteGames.associateBy { cloudLookupKey(CoreRegistry.consoleTag(it.console), it.filename) }
        val (unassigned, regularRaw) = localSystems.partition { it.unassigned }
        val regular = regularRaw.map { sys ->
            if (sys.android) return@map sys
            val cTag = CoreRegistry.consoleTag(sys.tag)
            var changed = false
            val nextGames = sys.games.map { g ->
                val cg = if (!isCloudOnly(g)) cloudByKey[cloudLookupKey(cTag, g.fileName)] else null
                if (cg != null) {
                    val cloudAlias = GameRef(CLOUD_SOURCE_ID, g.relativeDir, g.fileName)
                    val nextHidden = if (g.sourceId == Recents.HOME && cloudAlias !in g.hiddenCopies) g.hiddenCopies + cloudAlias else g.hiddenCopies
                    if (nextHidden !== g.hiddenCopies ||
                        g.genre != cg.genre || g.developer != cg.developer || g.publisher != cg.publisher ||
                        g.releaseYear != cg.releaseYear || g.maxPlayers != cg.maxPlayers ||
                        g.topRank != cg.topRank || g.isHiddenGem != cg.isHiddenGem
                    ) {
                        changed = true
                        g.copy(
                            hiddenCopies = nextHidden,
                            genre = cg.genre ?: g.genre,
                            developer = cg.developer ?: g.developer,
                            publisher = cg.publisher ?: g.publisher,
                            releaseYear = cg.releaseYear ?: g.releaseYear,
                            maxPlayers = cg.maxPlayers ?: g.maxPlayers,
                            topRank = cg.topRank ?: g.topRank,
                            isHiddenGem = cg.isHiddenGem || g.isHiddenGem,
                        )
                    } else g
                } else g
            }
            if (changed) sys.copy(games = nextGames) else sys
        }

        if (remoteByTag.isEmpty()) return regular + unassigned

        val existingByTag = regular.associateBy { it.tag }.toMutableMap()

        for ((tag, cloudEntries) in remoteByTag) {
            val existing = existingByTag[tag]
            if (existing != null) {
                val combined = (existing.games + cloudEntries).sortedBy { it.shownName.lowercase() }
                existingByTag[tag] = existing.copy(games = combined)
            } else {
                val console = CoreRegistry.consoleOf(tag)
                val cTag = CoreRegistry.consoleTag(tag)
                val folderName = folderHintByConsoleTag[cTag]
                    ?: console?.let { Names.systemFolderName(it, cTag) }.orEmpty()
                existingByTag[tag] = SystemFolder(
                    displayName = console?.displayName ?: tag,
                    tag = tag,
                    core = CoreRegistry.forTag(tag),
                    games = cloudEntries.sortedBy { it.shownName.lowercase() },
                    folderName = folderName,
                )
            }
        }

        val sortedRegular = existingByTag.values.sortedWith(
            compareBy({ it.displayName.lowercase() }, { it.tag }),
        )
        return sortedRegular + unassigned
    }

    /**
     * True when [entry] is a downloaded local ROM inside the phone's home `Roms/` directory that also exists on the
     * cloud server (either in the current `/catalog` or recorded when downloaded), so its context menu offers
     * `Delete from Device`.
     */
    fun canDeleteFromDevice(
        entry: Listed,
        catalog: CloudCatalogResponse?,
        downloadedKeys: Set<String>,
    ): Boolean {
        val g = entry.game
        if (entry.system.unassigned || entry.system.android || isCloudOnly(g)) return false
        if (g.sourceId != Recents.HOME) return false
        val key = cloudLookupKey(CoreRegistry.consoleTag(entry.system.tag), g.fileName)
        if (key in downloadedKeys) return true
        val games = catalog?.games ?: return false
        val cTag = CoreRegistry.consoleTag(entry.system.tag)
        return games.any { CoreRegistry.consoleTag(it.console) == cTag && it.filename.equals(g.fileName, ignoreCase = true) }
    }
}
