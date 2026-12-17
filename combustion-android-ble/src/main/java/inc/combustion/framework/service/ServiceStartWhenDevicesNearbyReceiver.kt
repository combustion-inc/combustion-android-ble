/*
 * Project: Combustion Inc. Android Framework
 * File: ServiceStartWhenDevicesNearbyReceiver.kt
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

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import inc.combustion.framework.LOG_TAG

/** Starts [CombustionService] when [ServiceStartWhenDevicesNearbyScan] finds one of its devices. */
internal class ServiceStartWhenDevicesNearbyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (intent.action != ACTION_NEARBY_SCAN_RESULT) return
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (error != 0) {
            ServiceStartWhenDevicesNearbyScan.onScanFailed(context, error)
            return
        }
        val callbackType = intent.getIntExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, 0)
        val results = scanResults(intent)
        logMatches(results, callbackType)
        if (callbackType == ScanSettings.CALLBACK_TYPE_MATCH_LOST) return
        if (callbackType == ScanSettings.CALLBACK_TYPE_ALL_MATCHES) {
            val addresses = results.map { it.device.address }.toSet()
            val comeNearby =
                ServiceStartWhenDevicesNearbyScan.addressesComeNearby(context, addresses)
            if (comeNearby.isEmpty()) return
        }
        DeviceManager.startServiceForNearbyDevice()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun scanResults(intent: Intent): List<ScanResult> =
        @Suppress("DEPRECATION")
        intent.getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
            .orEmpty()

    // Which devices matched and how old their newest result is, to tell a fresh match from one
    // Android delivered from earlier; one line per device, as a batch can hold many results each.
    private fun logMatches(results: List<ScanResult>, callbackType: Int) {
        val now = SystemClock.elapsedRealtimeNanos()
        results.groupBy { it.device.address }.forEach { (address, deviceResults) ->
            val newest = deviceResults.maxBy { it.timestampNanos }
            val ageMs = (now - newest.timestampNanos) / 1_000_000
            Log.i(
                LOG_TAG,
                "Nearby scan: callback $callbackType, $address, ${deviceResults.size} results, " +
                    "rssi ${newest.rssi}, ${ageMs}ms old",
            )
        }
    }

    companion object {
        const val ACTION_NEARBY_SCAN_RESULT = "inc.combustion.framework.action.NEARBY_SCAN_RESULT"
    }
}
