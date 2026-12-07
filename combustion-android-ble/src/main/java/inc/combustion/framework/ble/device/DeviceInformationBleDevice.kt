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
import inc.combustion.framework.analytics.AnalyticsTracker
import inc.combustion.framework.analytics.ExceptionEvent
import inc.combustion.framework.ble.scanning.DeviceAdvertisingData
import inc.combustion.framework.service.CombustionProductType
import inc.combustion.framework.service.FirmwareVersion
import inc.combustion.framework.service.ModelInformation
import inc.combustion.framework.service.dfu.DfuProductType
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.ConcurrentHashMap

internal open class DeviceInformationBleDevice(
    mac: String,
    advertisement: DeviceAdvertisingData,
    scope: CoroutineScope,
    adapter: BluetoothAdapter,
) : BleDevice(mac, advertisement, scope, adapter) {

    companion object {
        /** A probe's serial number: its 32-bit serial in hex (firmware writes it with "%08x"). */
        private val PROBE_SERIAL_NUMBER_FORMAT = Regex("[0-9A-F]{8}")

        /** A Node's (Display, Booster, Gauge, Engine) serial number, as programmed in the factory. */
        private val NODE_SERIAL_NUMBER_FORMAT = Regex("[0-9A-Z]{10}")

        /** "<MAC>:<value>" of each wrong serial number already reported, so each is reported once. */
        private val reportedWrongSerialNumbers: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** The format of [productType]'s serial number (uppercase), or null if it isn't known. */
        internal fun serialNumberFormatOf(productType: CombustionProductType): Regex? =
            when (productType) {
                CombustionProductType.PROBE -> PROBE_SERIAL_NUMBER_FORMAT
                CombustionProductType.NODE,
                CombustionProductType.GAUGE,
                CombustionProductType.DISPLAY,
                CombustionProductType.CHARGER,
                CombustionProductType.ENGINE -> NODE_SERIAL_NUMBER_FORMAT
                CombustionProductType.UNKNOWN -> null
            }
    }

    // Written by reads and disconnects on Bluetooth and IO threads, read on others.
    @Volatile
    var serialNumber: String? = null
    @Volatile
    var firmwareVersion: FirmwareVersion? = null
    @Volatile
    var hardwareRevision: String? = null
    @Volatile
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
        if (disconnect) {
            stopConnecting()
        }
    }

    /**
     * Stops a connect that hasn't finished: in progress, or waiting for another connection to this
     * device to end. Does nothing to a connected device or a held connection. For a device being
     * finished or removed: [disconnect] skips a device that isn't connected yet, which would then
     * connect with nothing left to disconnect it, and keep the device locked (see
     * DeviceConnectionLock).
     */
    fun stopConnecting() {
        if (isConnectionHeld || isConnected.get()) return
        stopConnectingAndDisconnect()
    }

    suspend fun readSerialNumber() {
        if (isConnected.get()) {
            val value = readSerialNumberCharacteristic()?.uppercase()
            val format = serialNumberFormatOf(productType)
            serialNumber = if (value == null || format == null || format.matches(value)) {
                value
            } else {
                // Left null, so the next use reads it again.
                reportWrongSerialNumber(value)
                null
            }
        }
    }

    private fun reportWrongSerialNumber(value: String) {
        // The value shows where it came from: a hardware revision such as "V1.0-A1" means the read
        // got another characteristic's reply.
        val problem = "serial number '$value' (${value.toByteArray().size} bytes) isn't a " +
            "$productType serial number; ignoring it"
        Log.w(LOG_TAG, "$mac: $problem")
        // Without the MAC address: it identifies a user's device, and the value is what matters.
        if (reportedWrongSerialNumbers.add("$mac:$value")) {
            AnalyticsTracker.instance.trackExceptionEvent(
                ExceptionEvent.NonFatalException(IllegalStateException(problem))
            )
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