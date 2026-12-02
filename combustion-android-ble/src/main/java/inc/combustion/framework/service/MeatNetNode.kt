/*
 * Project: Combustion Inc. Android Framework
 * File: MeatNetNode.kt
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

import inc.combustion.framework.ble.device.DeviceID

/**
 * A physical MeatNet Node the phone has heard over Bluetooth: a Display, Booster, Gauge or Engine,
 * in its role as a Node (identity, radio and connection). Never a probe, the MeatNet Cloud or
 * this phone. The equivalent of iOS's `MeatNetNode`. See [DeviceManager.meatNetNodesFlow].
 *
 * A Gauge or Engine is listed here as well as being published as a [Gauge] or [Engine], which
 * carries its sensor data.
 *
 * [baseDevice] holds the same fields as for [Probe], [Gauge] and [Engine], with two differences:
 * - [Device.serialNumber] is empty until known: from the Node's advertising (Gauge, Engine, and
 *   Display and Booster firmware that sends Device Info advertisements), otherwise once the phone
 *   has connected to it.
 * - [Device.rssi] is smoothed, rounded to whole dB, and updated at most about once a second, so
 *   the list doesn't change on every advertisement. Other changes are published straight away.
 *
 * @property highRadioPower whether the Node transmits at high radio power (+8 dBm), from its own
 * advertising; false if unknown.
 * @property isInProximityRange whether the Node is close to the phone, judged from [Device.rssi]
 * with the same thresholds as iOS: it becomes true above -48 dBm and false again below -55 dBm,
 * or -40 dBm and -47 dBm when [highRadioPower].
 * @property isConnectionRequested whether the app is keeping the phone connected to this Node; see
 * [DeviceManager.connectToNode].
 */
data class MeatNetNode(
    val baseDevice: Device,
    val highRadioPower: Boolean,
    val isInProximityRange: Boolean,
    val isConnectionRequested: Boolean,
) {
    val id: DeviceID get() = baseDevice.id
    val serialNumber: String get() = baseDevice.serialNumber
    val mac: String get() = baseDevice.mac
    val productType: CombustionProductType? get() = baseDevice.productType
    val connectionState: DeviceConnectionState get() = baseDevice.connectionState
    val rssi: Int get() = baseDevice.rssi

    /**
     * Whether the Node's firmware has the linking tables that the linking methods read and change
     * (e.g. [DeviceManager.readNodeLinkedDevices]): Display and Booster v2.6.0, Gauge v1.2.0 and
     * Engine v1.0.0 onwards. Older firmware links to other Nodes too, but by an older scheme the
     * phone can't read or change, and the linking methods fail for it with
     * [NodeLinkingResult.NotSupported]. Null while the product type or firmware version isn't
     * known; the version needs the phone to have connected to the Node.
     */
    val hasLinkingTables: Boolean?
        get() {
            val firstVersion = FIRST_FIRMWARE_WITH_LINKING_TABLES[productType] ?: return null
            val version = baseDevice.fwVersion?.takeIf { it != FirmwareVersion.INVALID } ?: return null
            return version >= firstVersion
        }

    private companion object {
        val FIRST_FIRMWARE_WITH_LINKING_TABLES = mapOf(
            CombustionProductType.DISPLAY to FirmwareVersion(2, 6, 0, null),
            CombustionProductType.CHARGER to FirmwareVersion(2, 6, 0, null),
            CombustionProductType.GAUGE to FirmwareVersion(1, 2, 0, null),
            CombustionProductType.ENGINE to FirmwareVersion(1, 0, 0, null),
        )
    }
}
