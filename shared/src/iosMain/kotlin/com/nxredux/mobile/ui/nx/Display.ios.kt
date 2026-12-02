package com.nxredux.mobile.ui.nx

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.GameController.GCController
import platform.GameController.GCControllerDidConnectNotification
import platform.GameController.GCControllerDidDisconnectNotification

private fun hasPhysicalController(): Boolean =
    GCController.controllers().any { item ->
        val c = item as? GCController ?: return@any false
        c.extendedGamepad != null || c.microGamepad != null
    }

@Composable
actual fun rememberControllerConnected(): Boolean {
    var connected by remember { mutableStateOf(hasPhysicalController()) }
    DisposableEffect(Unit) {
        val nc = NSNotificationCenter.defaultCenter
        val queue = NSOperationQueue.mainQueue
        val connectObs = nc.addObserverForName(
            name = GCControllerDidConnectNotification,
            `object` = null,
            queue = queue,
        ) { _ ->
            connected = hasPhysicalController()
        }
        val disconnectObs = nc.addObserverForName(
            name = GCControllerDidDisconnectNotification,
            `object` = null,
            queue = queue,
        ) { _ ->
            connected = hasPhysicalController()
        }
        onDispose {
            nc.removeObserver(connectObs)
            nc.removeObserver(disconnectObs)
        }
    }
    return connected
}

@Composable
actual fun rememberHasTouchscreen(): Boolean = true
