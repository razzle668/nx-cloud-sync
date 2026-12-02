package com.nxredux.mobile.gametime

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.nxredux.mobile.gametime.db.GameTimeDb
import com.nxredux.mobile.ui.nowMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.Foundation.NSUUID
import platform.UIKit.UIDevice

/**
 * Provides the iOS [GameTimeStore] and [GameTimeData] backed by SQLDelight's [NativeSqliteDriver].
 */
object IosGameTimeProvider {
    private val store: GameTimeStore by lazy {
        val driver = NativeSqliteDriver(GameTimeDb.Schema, "gametime.db")
        val db = GameTimeDb(driver)
        val device = UIDevice.currentDevice
        val deviceId = device.identifierForVendor?.UUIDString ?: "ios-device"
        val deviceName = device.name
        GameTimeStore(
            db = db,
            deviceId = deviceId,
            deviceName = deviceName,
            now = { nowMs() },
            newId = { NSUUID().UUIDString },
        ).apply { prepare() }
    }

    fun data(): GameTimeData = StoreGameTimeData(store, Dispatchers.IO)

    fun store(): GameTimeStore = store
}
