package com.nxredux.cloudsync

import com.nxredux.mobile.library.FakeRomsSource
import com.nxredux.mobile.library.GameEntry
import com.nxredux.mobile.library.ensureDirs
import com.nxredux.mobile.library.SystemFolder
import com.nxredux.mobile.runner.ContentRef
import com.nxredux.mobile.runner.CoreRegistry
import com.nxredux.mobile.runner.EmulatorRunner
import com.nxredux.mobile.runner.GameSession
import com.nxredux.mobile.settings.FakeAppSettings
import com.nxredux.mobile.settings.MenuCategory
import com.nxredux.mobile.settings.MenuStyle
import com.nxredux.mobile.storage.GamePath
import com.nxredux.mobile.storage.MemoryPrivateFiles
import com.nxredux.mobile.storage.Recent
import com.nxredux.mobile.storage.Recents
import com.nxredux.mobile.storage.ResumeInfo
import com.nxredux.mobile.storage.SaveFormat
import com.nxredux.mobile.storage.Shortcut
import com.nxredux.mobile.storage.StateFormat
import com.nxredux.mobile.storage.UserDataStore
import com.nxredux.mobile.ui.AppDeps
import com.nxredux.mobile.ui.AppState
import com.nxredux.mobile.ui.ContextKind
import com.nxredux.mobile.ui.MainRow
import com.nxredux.mobile.ui.MenuPrompt
import com.nxredux.mobile.ui.NoopFolderPicker
import com.nxredux.mobile.ui.Screen
import com.nxredux.mobile.ui.SettingsKind
import com.nxredux.mobile.ui.SettingsSection
import com.nxredux.mobile.ui.nx.NxButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CloudSyncTest {

    private class TestSettings(
        treeRef: ContentRef? = ContentRef("Home"),
        override var cloudServerUrl: String = "",
    ) : FakeAppSettings(
        treeRef = treeRef,
        menuStyles = MenuCategory.entries.associateWith { MenuStyle.LIST },
        gameListStyle = MenuStyle.LIST,
    ) {
        override var onboardingDone: Boolean? = true
        override var saveFormat = SaveFormat.DEFAULT
        override var stateFormat = StateFormat.DEFAULT
        override var useExtractedFileName = false
    }

    private class TestRunner : EmulatorRunner {
        val launched = ArrayList<GameSession>()
        override suspend fun launch(session: GameSession, recent: Recent) {
            launched += session
        }
    }

    private class TestUserData : UserDataStore {
        var recents: List<Recent> = emptyList()
        var pins: List<Shortcut> = emptyList()
        var hidden: List<String> = emptyList()
        override suspend fun readRecents() = recents
        override suspend fun writeRecents(list: List<Recent>) { recents = list }
        override suspend fun readPins() = pins
        override suspend fun writePins(list: List<Shortcut>): Boolean { pins = list; return true }
        override suspend fun readHidden() = hidden
        override suspend fun writeHidden(list: List<String>): Boolean { hidden = list; return true }
        override suspend fun resumeInfo(tag: String, fileName: String) = ResumeInfo.NONE
    }

    private class FakeCloudPlatform(
        private val roms: FakeRomsSource,
        var remoteCatalog: CloudCatalogResponse,
    ) : CloudSyncPlatform {
        var cached: CloudCatalogResponse? = null
        val downloadedKeys = LinkedHashSet<String>()
        val pulledSaves = ArrayList<Pair<String, String>>()
        var flushedUrl: String? = null
        val progressEvents = ArrayList<CloudDownloadProgress>()

        override suspend fun fetchCatalog(serverUrl: String): Result<CloudCatalogResponse> =
            Result.success(remoteCatalog)

        override suspend fun readCachedCatalog(): CloudCatalogResponse? = cached
        override suspend fun writeCachedCatalog(catalog: CloudCatalogResponse) { cached = catalog }
        override suspend fun readDownloadedKeys(): Set<String> = downloadedKeys.toSet()
        override suspend fun recordDownloadedKey(key: String) { downloadedKeys += key }
        override suspend fun removeDownloadedKey(key: String) { downloadedKeys -= key }

        override suspend fun downloadCloudGame(
            serverUrl: String,
            home: ContentRef,
            targetSystemFolder: String,
            game: CloudGame,
            onProgress: (CloudDownloadProgress) -> Unit,
        ): Result<DownloadedRom> {
            onProgress(CloudDownloadProgress(game.title, game.sizeBytes / 2, game.sizeBytes, 8_000_000L))
            progressEvents += CloudDownloadProgress(game.title, game.sizeBytes, game.sizeBytes, 8_000_000L)
            onProgress(progressEvents.last())

            val romsDir = roms.ensureDirs(home, listOf("Roms", targetSystemFolder))!!
            val destDir = if (!game.discSubfolder.isNullOrEmpty()) {
                roms.ensureDirs(romsDir, listOf(game.discSubfolder))!!
            } else {
                romsDir
            }
            roms.writeText(destDir, game.filename, "ROM-BYTES:${game.id}")
            game.companions.forEach { comp ->
                roms.writeText(destDir, comp.filename, "COMP-BYTES:${comp.id}")
            }
            val romEntry = roms.child(destDir, game.filename)!!
            val lookupDir = "Roms/$targetSystemFolder"
            val relDir = if (!game.discSubfolder.isNullOrEmpty()) "$lookupDir/${game.discSubfolder}" else lookupDir
            return Result.success(
                DownloadedRom(
                    romRef = romEntry.ref,
                    folderRef = destDir,
                    relativeDir = relDir,
                    lookupFolderRef = romsDir,
                    lookupDir = lookupDir,
                    fileName = game.filename,
                ),
            )
        }

        override suspend fun pullNewerSavesBeforeLaunch(serverUrl: String, consoleTag: String, romFileName: String) {
            pulledSaves += consoleTag to romFileName
        }

        override fun flushPendingSavesAsync(serverUrl: String) {
            flushedUrl = serverUrl
        }
    }

    @Test
    fun url_normalization_and_size_formatting_handle_tailscale_and_units() {
        assertEquals("", normalizeServerUrl("   "))
        assertEquals("http://100.90.12.34:8095", normalizeServerUrl("100.90.12.34:8095/"))
        assertEquals("http://192.168.1.50:8095", normalizeServerUrl("http://192.168.1.50:8095///"))
        assertEquals("https://roms.example.ts.net", normalizeServerUrl("https://roms.example.ts.net/"))

        assertEquals("512 B", formatCloudSize(512))
        assertEquals("256 KB", formatCloudSize(256L * 1024L))
        assertEquals("16.0 MB", formatCloudSize(16L * 1024L * 1024L))
        assertEquals("1.25 GB", formatCloudSize((1.25 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun catalog_merger_keeps_local_games_offline_and_adds_cloud_badges_for_remote_only() {
        val gbCore = CoreRegistry.forTag("GB")
        val localTetris = GameEntry(
            ref = ContentRef("Home/Roms/Game Boy (GB)/Tetris (World).gb"),
            fileName = "Tetris (World).gb",
            shownName = "Tetris",
            folder = ContentRef("Home/Roms/Game Boy (GB)"),
            sourceId = Recents.HOME,
            relativeDir = "Roms/Game Boy (GB)",
        )
        val localSystems = listOf(
            SystemFolder("Game Boy", "GB", gbCore, listOf(localTetris), folderName = "Game Boy (GB)"),
        )
        val catalog = CloudCatalogResponse(
            count = 3,
            games = listOf(
                // Duplicate of local Tetris -> must NOT create a second Cloud entry
                CloudGame(
                    id = "gb_tetris",
                    title = "Tetris",
                    console = "GB",
                    consoleFolder = "Game Boy (GB)",
                    filename = "Tetris (World).gb",
                    sizeBytes = 32_768L,
                ),
                // Remote-only GB game -> added to existing GB folder with Cloud badge
                CloudGame(
                    id = "gb_zelda",
                    title = "Zelda: Link's Awakening",
                    console = "GB",
                    consoleFolder = "Game Boy (GB)",
                    filename = "Zelda (USA).gb",
                    sizeBytes = 524_288L,
                ),
                // Remote-only N64 game -> creates N64 SystemFolder automatically
                CloudGame(
                    id = "n64_sm64",
                    title = "Super Mario 64",
                    console = "N64",
                    consoleFolder = "Nintendo 64 (N64)",
                    filename = "Super Mario 64 (USA).z64",
                    sizeBytes = 8L * 1024L * 1024L,
                ),
            ),
        )

        val merged = CloudCatalogMerger.merge(localSystems, catalog, defaultTags = emptyMap())
        val gb = merged.first { it.tag == "GB" }
        assertEquals(2, gb.games.size)

        val tetrisAfter = gb.games.first { it.fileName == "Tetris (World).gb" }
        assertFalse(isCloudOnly(tetrisAfter))
        assertNull(tetrisAfter.badge)

        val zelda = gb.games.first { it.fileName == "Zelda (USA).gb" }
        assertTrue(isCloudOnly(zelda))
        assertEquals(CLOUD_BADGE, zelda.badge)
        assertEquals("512 KB", zelda.subtitle)

        val n64 = merged.first { it.tag == "N64" }
        assertEquals(1, n64.games.size)
        assertEquals("Super Mario 64", n64.games.single().shownName)
        assertEquals(CLOUD_BADGE, n64.games.single().badge)
        assertEquals("8.0 MB", n64.games.single().subtitle)
    }

    @Test
    fun full_cloud_flow_configure_url_download_launch_and_delete_from_device() = runTest {
        val roms = FakeRomsSource(
            dirs = mapOf(
                "Home" to listOf("Roms"),
                "Home/Roms" to listOf("Game Boy (GB)"),
                "Home/Roms/Game Boy (GB)" to listOf("LocalOnly.gb"),
            ),
        )
        val catalog = CloudCatalogResponse(
            count = 1,
            games = listOf(
                CloudGame(
                    id = "n64_mk64",
                    title = "Mario Kart 64",
                    console = "N64",
                    consoleFolder = "Nintendo 64 (N64)",
                    filename = "Mario Kart 64 (USA).z64",
                    sizeBytes = 12L * 1024L * 1024L,
                ),
            ),
        )
        val platform = FakeCloudPlatform(roms, catalog)
        val runner = TestRunner()
        val settings = TestSettings()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val state = AppState(
            AppDeps(
                settings = settings,
                source = roms,
                runner = runner,
                folderPicker = NoopFolderPicker,
                userData = TestUserData(),
                privateFiles = MemoryPrivateFiles(),
                now = { 1_700_000_000_000L },
                compute = dispatcher,
                cloudPlatform = platform,
            ),
            CoroutineScope(dispatcher),
        )
        state.load()
        advanceUntilIdle()

        // 1. Open Settings -> Library and verify "Cloud server" row starts as "Not set"
        state.openSettings(SettingsSection.LIBRARY)
        val libBefore = assertIs<Screen.Settings>(state.screen.value)
        val cloudRowIdx = libBefore.rows.indexOfFirst { it.kind == SettingsKind.CLOUD_SERVER }
        assertTrue(cloudRowIdx >= 0, "Expected CLOUD_SERVER row in Settings -> Library")
        assertEquals("Not set", libBefore.rows[cloudRowIdx].secondary)

        // 2. Open Server URL prompt, enter Tailscale IP:port, and confirm with A
        state.select(cloudRowIdx)
        state.openSelected()
        assertIs<CloudUiModal.ServerUrlPrompt>(state.cloudSync.modal.value)
        state.cloudSync.updateServerUrlDraft("100.88.1.10:8095")
        state.onButton(NxButton.A)
        advanceUntilIdle()

        assertNull(state.cloudSync.modal.value)
        assertEquals("http://100.88.1.10:8095", settings.cloudServerUrl)
        val libAfter = assertIs<Screen.Settings>(state.screen.value)
        assertEquals("http://100.88.1.10:8095 · 1 games", libAfter.rows[cloudRowIdx].secondary)

        // 3. Navigate to N64 console list and verify Mario Kart 64 shows with Cloud badge + 12.0 MB
        state.goHome()
        advanceUntilIdle()
        state.selectTab(2) // Consoles tab (HOME, GAMES, CONSOLES)
        val consolesScreen = assertIs<Screen.Systems>(state.screen.value)
        val n64RowIdx = consolesScreen.rows.indexOfFirst { it is MainRow.System && it.system.tag == "N64" }
        assertTrue(n64RowIdx >= 0, "Expected N64 console from cloud catalog")
        state.select(n64RowIdx)
        state.openSelected()

        val n64Games = assertIs<Screen.Games>(state.screen.value)
        val mkCloud = n64Games.entries.single()
        assertTrue(isCloudOnly(mkCloud.game))
        assertEquals(CLOUD_BADGE, mkCloud.game.badge)
        assertEquals("12.0 MB", mkCloud.game.subtitle)

        // 4. Tap A on the Cloud game -> downloads into Home/Roms/Nintendo 64 (N64)/, pulls cloud saves, and launches!
        state.onButton(NxButton.A)
        advanceUntilIdle()

        assertEquals(1, platform.progressEvents.size)
        assertEquals(1, runner.launched.size)
        assertEquals("Mario Kart 64 (USA).z64", runner.launched.single().fileName)
        assertEquals(listOf("N64" to "Mario Kart 64 (USA).z64"), platform.pulledSaves)
        assertNotNull(roms.child(ContentRef("Home/Roms/Nintendo 64 (N64)"), "Mario Kart 64 (USA).z64"))

        // Verify the open list entry is now local (offline-ready, no Cloud badge)
        val n64AfterDl = assertIs<Screen.Games>(state.screen.value)
        val mkLocal = n64AfterDl.entries.single()
        assertFalse(isCloudOnly(mkLocal.game))
        assertEquals(GamePath.HOME, mkLocal.game.sourceId)

        // 5. Open context menu on downloaded cloud game -> verify "Delete from Device" removes local ROM ONLY
        state.openContextMenu()
        advanceUntilIdle()
        val menuScreen = assertIs<Screen.Games>(state.screen.value)
        val menu = assertNotNull(menuScreen.menu)
        val deleteIdx = menu.items.indexOfFirst { it.kind == ContextKind.DELETE_FROM_DEVICE }
        assertTrue(deleteIdx >= 0, "Expected Delete from Device on downloaded cloud game")
        assertEquals("Delete from Device", menu.items[deleteIdx].label)

        state.menuSelect(deleteIdx)
        state.menuOpen()
        val promptScreen = assertIs<Screen.Games>(state.screen.value)
        assertIs<MenuPrompt.DeleteFromDevice>(promptScreen.menu?.prompt)

        // Confirm Delete from Device
        state.onButton(NxButton.A)
        advanceUntilIdle()

        // Local ROM is gone from phone storage, while remote Cloud game is still in the list with Cloud badge!
        assertNull(roms.child(ContentRef("Home/Roms/Nintendo 64 (N64)"), "Mario Kart 64 (USA).z64"))
        assertEquals(1, platform.remoteCatalog.games.size) // Server catalog untouched
        val n64Reverted = assertIs<Screen.Games>(state.screen.value)
        val mkReverted = n64Reverted.entries.single()
        assertTrue(isCloudOnly(mkReverted.game))
        assertEquals(CLOUD_BADGE, mkReverted.game.badge)

        // 6. Verify local-only ROM ("LocalOnly.gb") does NOT offer Delete from Device
        state.onButton(NxButton.B) // Back to Consoles
        val consolesAgain = assertIs<Screen.Systems>(state.screen.value)
        val gbIdx = consolesAgain.rows.indexOfFirst { it is MainRow.System && it.system.tag == "GB" }
        state.select(gbIdx)
        state.openSelected()
        state.openContextMenu()
        advanceUntilIdle()
        val gbMenu = assertNotNull(assertIs<Screen.Games>(state.screen.value).menu)
        assertTrue(gbMenu.items.none { it.kind == ContextKind.DELETE_FROM_DEVICE })
    }
}
