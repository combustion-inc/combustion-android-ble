/*
 * Project: Combustion Inc. Android Framework
 * File: DevicePresenceService.kt
 * Author:
 *
 * MIT License
 *
 * Copyright (c) 2026. Combustion Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package inc.combustion.framework.service

import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import inc.combustion.framework.LOG_TAG

/**
 * Bound by Android, starting the app's process if needed, when a device watched through
 * [DeviceManager.requestServiceStartWhenDeviceNearby] comes nearby or goes away. When it comes
 * nearby, starts [CombustionService] (see [DeviceManager.onWatchedDeviceNearby]).
 *
 * Android 12 to 15 call [onDeviceAppeared] and [onDeviceDisappeared] with the device's address
 * (on 13 to 15 through the default `AssociationInfo` overloads). Android 16 and later call
 * [onDevicePresenceEvent], and the older two as well, so those two ignore their calls there and
 * each event is handled once.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal class DevicePresenceService : CompanionDeviceService() {

    @Deprecated("Replaced by onDevicePresenceEvent on Android 16")
    override fun onDeviceAppeared(address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) return
        onNearby(address)
    }

    @Deprecated("Replaced by onDevicePresenceEvent on Android 16")
    override fun onDeviceDisappeared(address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) return
        Log.i(LOG_TAG, "Device presence: $address went away")
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        val device = "association ${event.associationId}"
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED -> onNearby(device)
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED ->
                Log.i(LOG_TAG, "Device presence: $device went away")
        }
    }

    private fun onNearby(device: String) {
        Log.i(LOG_TAG, "Device presence: $device nearby")
        DeviceManager.onWatchedDeviceNearby()
    }
}
