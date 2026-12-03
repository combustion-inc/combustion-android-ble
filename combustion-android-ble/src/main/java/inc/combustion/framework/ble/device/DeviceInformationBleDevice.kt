/*
 * Project: Combustion Inc. Android Framework
 * File: DeviceInformationBleDevice.kt
 * Author: http://github.com/miwright2
 *
 * MIT License
 *
 * Copyright (c) 2023. Combustion Inc.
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
package inc.combustion.framework.ble.device

import android.bluetooth.BluetoothAdapter
import android.util.Log
import inc.combustion.framework.LOG_TAG
import inc.combustion.framework.ble.scanning.DeviceAdvertisingData
import inc.combustion.framework.service.FirmwareVersion
import inc.combustion.framework.service.ModelInformation
import inc.combustion.framework.service.dfu.DfuProductType
import kotlinx.coroutines.CoroutineScope

internal open class DeviceInformationBleDevice(
    mac: String,
    advertisement: DeviceAdvertisingData,
    scope: CoroutineScope,
    adapter: BluetoothAdapter,
) : BleDevice(mac, advertisement, scope, adapter) {

    var serialNumber: String? = null
    var firmwareVersion: FirmwareVersion? = null
    var hardwareRevision: String? = null
    var modelInformation: ModelInformation? = null

    val dfuProductType: DfuProductType
        get() = modelInformation?.dfuProductType ?: DfuProductType.fromCombustionProductType(
            productType
        )

    /**
     * While true, [disconnect] does nothing, so none of the framework's own disconnects drop a
     * connection the app asked to keep (see `DeviceManager.connectToNode`). Cleared by whoever
     * set it before it disconnects deliberately.
     */
    @Volatile
    var isConnectionHeld: Boolean = false

    override fun disconnect() {
        if (isConnectionHeld) {
            Log.d(LOG_TAG, "Not disconnecting $mac: connection is held")
            return
        }
        if (isConnected.get()) {
            serialNumber = null
            firmwareVersion = null
            hardwareRevision = null
            super.disconnect()
        }
    }

    override fun finish(jobKey: String?, disconnect: Boolean) {
        super.finish(jobKey, disconnect)

        // A device that isn't connected yet is skipped by disconnect(). If it's still connecting,
        // it would connect anyway and keep the device locked (see DeviceConnectionLock) with
        // nothing left to disconnect it, so stop that connect too.
        if (disconnect && !isConnectionHeld && !isConnected.get()) {
            stopConnectingAndDisconnect()
        }
    }

    suspend fun readSerialNumber() {
        if (isConnected.get()) {
            serialNumber = readSerialNumberCharacteristic()?.uppercase()
        }
    }

    suspend fun readFirmwareVersion() {
        if (isConnected.get()) {
            firmwareVersion = try {
                readFirmwareVersionCharacteristic()?.let { versionString ->
                    FirmwareVersion.fromString(versionString = versionString)
                }
            } catch (e: IllegalArgumentException) {
                Log.e(LOG_TAG, "Parsing firmware version failed, message = ${e.message}", e)
                FirmwareVersion.INVALID
            }
        }
    }

    suspend fun readHardwareRevision() {
        if (isConnected.get()) {
            hardwareRevision = readHardwareRevisionCharacteristic()
        }
    }

    suspend fun readModelInformation() {
        if (isConnected.get()) {
            modelInformation = readModelNumberCharacteristic()?.let { infoString ->
                ModelInformation.fromString(infoString)
            }
        }
    }
}