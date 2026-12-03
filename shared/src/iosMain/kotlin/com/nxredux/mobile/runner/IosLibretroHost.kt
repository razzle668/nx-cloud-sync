package com.nxredux.mobile.runner

import com.nxredux.cloudsync.IosCloudSyncPlatform
import com.nxredux.cloudsync.minarchStemForCloud
import com.nxredux.mobile.settings.AppSettings
import com.nxredux.mobile.storage.IosStoragePaths
import com.nxredux.mobile.storage.Recent
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager

/**
 * Launch payload passed from Kotlin (:shared) to the native iOS Libretro host in `iosApp/`.
 *
 * iOS prohibits runtime `.dylib` downloads, so cores are resolved from bundled `.framework`
 * packages inside `Bundle.main.privateFrameworksPath` (`iosApp/Frameworks/`).
 */
data class IosGameLaunchRequest(
    val systemTag: String,
    val displayName: String,
    val coreId: String,
    val coreFrameworkName: String,
    val coreFrameworkPath: String?,
    val romPath: String,
    val fileName: String,
    val savesDir: String,
    val statesDir: String,
    val systemDir: String,
    val resumeSlot: Int?,
    val coreOptions: Map<String, String>,
)

/**
 * Swift-side bridge implemented by `LibretroHost` in `iosApp/` and registered on app launch.
 */
interface IosLibretroBridge {
    fun launchGame(request: IosGameLaunchRequest, onSessionEnded: () -> Unit)
}

object IosLibretroHost {
    private var bridge: IosLibretroBridge? = null

    fun register(host: IosLibretroBridge) {
        bridge = host
    }

    /**
     * Maps Android `.so` core names (e.g. `libmgba_libretro_android.so`) or core IDs
     * to bundled iOS `.framework` names (e.g. `mgba_libretro_ios.framework`).
     */
    fun coreFrameworkNameFor(core: CoreDescriptor): String {
        val base = core.libraryFileName
            .removePrefix("lib")
            .removeSuffix("_libretro_android.so")
            .removeSuffix("_libretro.so")
            .removeSuffix(".so")
            .removeSuffix("_gles3")
            .ifEmpty { core.id }
        return "${base}_libretro_ios.framework"
    }

    fun resolveBundledCorePath(core: CoreDescriptor): String? {
        val frameworksDir = NSBundle.mainBundle.privateFrameworksPath ?: return null
        val candidates = listOf(
            coreFrameworkNameFor(core),
            "${core.id}_libretro_ios.framework",
        ).distinct()
        for (frameworkName in candidates) {
            val binaryName = frameworkName.removeSuffix(".framework")
            val candidate = "$frameworksDir/$frameworkName/$binaryName"
            if (NSFileManager.defaultManager.fileExistsAtPath(candidate)) {
                return candidate
            }
        }
        return null
    }

    internal suspend fun launch(request: IosGameLaunchRequest) {
        val host = bridge ?: error("IosLibretroBridge is not registered")
        val done = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main) {
            host.launchGame(request) {
                done.complete(Unit)
            }
        }
        done.await()
    }
}

class IosEmulatorRunner(
    private val settings: AppSettings,
    private val cloudSync: IosCloudSyncPlatform,
) : EmulatorRunner {

    override suspend fun launch(session: GameSession, recent: Recent) {
        val serverUrl = settings.cloudServerUrl.trim()
        if (serverUrl.isNotEmpty()) {
            runCatching {
                cloudSync.pullNewerSavesBeforeLaunch(serverUrl, session.systemTag, session.fileName)
            }
        }

        val home = IosStoragePaths.homeDir
        val savesDir = "$home/Saves/${session.systemTag}".also { IosStoragePaths.ensureDir(it) }
        val statesDir = "$home/States/${session.systemTag}".also { IosStoragePaths.ensureDir(it) }
        val systemDir = "$home/Bios/${session.systemTag}".also { IosStoragePaths.ensureDir(it) }

        val request = IosGameLaunchRequest(
            systemTag = session.systemTag,
            displayName = session.displayName,
            coreId = session.core.id,
            coreFrameworkName = IosLibretroHost.coreFrameworkNameFor(session.core),
            coreFrameworkPath = IosLibretroHost.resolveBundledCorePath(session.core),
            romPath = session.content.value,
            fileName = session.fileName,
            savesDir = savesDir,
            statesDir = statesDir,
            systemDir = systemDir,
            resumeSlot = session.resumeSlot,
            coreOptions = session.core.defaultOptions,
        )

        IosLibretroHost.launch(request)

        if (serverUrl.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                pushUpdatedSaves(serverUrl, session.systemTag, session.fileName, savesDir)
            }
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private suspend fun pushUpdatedSaves(
        serverUrl: String,
        consoleTag: String,
        romFileName: String,
        savesDir: String,
    ) {
        val stem = minarchStemForCloud(romFileName)
        val fm = NSFileManager.defaultManager
        val files = fm.contentsOfDirectoryAtPath(savesDir, error = null) ?: return
        for (item in files) {
            val name = item as? String ?: continue
            if (!name.startsWith(stem)) continue
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in SAVE_EXTENSIONS) continue
            val path = "$savesDir/$name"
            if (IosStoragePaths.fileExists(path)) {
                runCatching {
                    cloudSync.pushSaveFile(serverUrl, consoleTag, stem, name, path)
                }
            }
        }
    }

    private companion object {
        val SAVE_EXTENSIONS = setOf("srm", "sav", "dsv", "rtc", "bkr", "brm", "bin", "mcr", "mcd", "eep", "fla", "sra")
    }
}
