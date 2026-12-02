package com.nxredux.mobile.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.ComposeUIViewController
import com.nxredux.cloudsync.IosCloudSyncPlatform
import com.nxredux.mobile.gametime.IosGameTimeProvider
import com.nxredux.mobile.runner.IosEmulatorRunner
import com.nxredux.mobile.settings.IosAppSettings
import com.nxredux.mobile.storage.IosFolderPicker
import com.nxredux.mobile.storage.IosHomeLocator
import com.nxredux.mobile.storage.IosLibraryIndexStore
import com.nxredux.mobile.storage.IosPrivateFiles
import com.nxredux.mobile.storage.IosRomsSource
import com.nxredux.mobile.storage.IosSidecarStore
import com.nxredux.mobile.ui.nx.LocalRestingBars
import com.nxredux.mobile.ui.nx.NxButton
import com.nxredux.mobile.ui.nx.PadEvent
import com.nxredux.mobile.ui.nx.TouchLockOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import platform.UIKit.UIViewController

/**
 * Shared iOS controller event bus so native `GCController` inputs in `iosApp/` can drive
 * the Compose Multiplatform menu (D-pad, A/B/X/Y, L/R, Start/Select) seamlessly.
 */
object IosPadInputBus {
    val events = MutableSharedFlow<PadEvent>(extraBufferCapacity = 64)

    fun emit(button: NxButton, down: Boolean) {
        events.tryEmit(if (down) PadEvent.Down(button) else PadEvent.Up(button))
    }

    fun emit(event: PadEvent) {
        events.tryEmit(event)
    }
}

/**
 * Entry point called from SwiftUI (`ContentView.swift`) to host the shared Compose Multiplatform UI.
 */
fun MainViewController(): UIViewController = ComposeUIViewController {
    IosNxAppRoot()
}

@Composable
private fun IosNxAppRoot() {
    val appScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main) }
    val state = remember {
        val settings = IosAppSettings()
        val source = IosRomsSource()
        val cloudSync = IosCloudSyncPlatform()
        val runner = IosEmulatorRunner(settings, cloudSync)
        val deps = AppDeps(
            settings = settings,
            source = source,
            runner = runner,
            folderPicker = IosFolderPicker(),
            sidecarStore = IosSidecarStore(),
            indexStore = IosLibraryIndexStore(),
            appInfo = AppInfo(version = "1.0.0", versionCode = 1L, platform = "iOS"),
            gameTime = IosGameTimeProvider.data(),
            privateFiles = IosPrivateFiles(),
            homes = IosHomeLocator(),
            cloudPlatform = cloudSync,
            now = { nowMs() },
        )
        AppState(deps, appScope)
    }

    var touchLocked by remember { mutableStateOf(false) }

    LaunchedEffect(state) {
        IosPadInputBus.events.collect { event ->
            if (event is PadEvent.Down) state.onButton(event.button)
        }
    }

    CompositionLocalProvider(LocalRestingBars provides true) {
        Box(Modifier.fillMaxSize()) {
            App(
                state = state,
                onPadEvent = { event -> if (event is PadEvent.Down) state.onButton(event.button) },
            )
            if (touchLocked) {
                TouchLockOverlay(
                    promptVisible = false,
                    promptFocus = 0,
                    onUnlock = { touchLocked = false },
                    onDismissPrompt = {},
                )
            }
        }
    }
}
