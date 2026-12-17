/*
 * Project: Combustion Inc. Android Framework
 * File: DevicePresenceWatcher.kt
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

import android.app.Activity
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import inc.combustion.framework.LOG_TAG

/**
 * Has Android watch for a device, once the user approves it, so that Android binds
 * [DevicePresenceService] when the device is nearby. Uses Android's CompanionDeviceManager, which
 * asks for the approval and needs Android 12 (API 31) to watch for presence. Used on the main
 * thread.
 */
@RequiresApi(Build.VERSION_CODES.S)
@MainThread
internal class DevicePresenceWatcher(context: Context) {
    private class Pending(val address: String, val onResult: (ServiceStartRequestResult) -> Unit)

    private val companionDeviceManager =
        context.getSystemService(CompanionDeviceManager::class.java)
    private var pending: Pending? = null

    /** Requests watching for the device with Bluetooth [address]; [onResult] gets each step. */
    fun watch(address: String, onResult: (ServiceStartRequestResult) -> Unit) {
        pending?.onResult?.invoke(ServiceStartRequestResult.Failed("Replaced by a new request"))
        val request = Pending(address, onResult)
        pending = request

        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setDeviceAddress(address).build())
            .build()
        val associationRequest = AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(true)
            .build()

        companionDeviceManager.associate(
            associationRequest,
            object : CompanionDeviceManager.Callback() {
                // Android 13+ calls this through onAssociationPending's default implementation.
                @Deprecated("Replaced by onAssociationPending on Android 13+")
                override fun onDeviceFound(intentSender: IntentSender) {
                    if (pending === request) {
                        onResult(ServiceStartRequestResult.ApprovalNeeded(intentSender))
                    }
                }

                // Android 13+ only. On Android 12, onApprovalResult completes the request.
                @RequiresApi(Build.VERSION_CODES.TIRAMISU)
                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    complete(request) { startObserving(associationInfo.id, address) }
                }

                override fun onFailure(error: CharSequence?) {
                    complete(request) {
                        ServiceStartRequestResult.Failed(error?.toString() ?: "Association failed")
                    }
                }
            },
            Handler(Looper.getMainLooper()),
        )
    }

    /**
     * Takes the result code of the approval launched for
     * [ServiceStartRequestResult.ApprovalNeeded].
     */
    fun onApprovalResult(resultCode: Int) {
        val request = pending ?: return
        when {
            resultCode != Activity.RESULT_OK ->
                complete(request) { ServiceStartRequestResult.Failed("Cancelled") }

            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ->
                complete(request) { startObserving(associationId = null, request.address) }

            else -> {} // onAssociationCreated completes it.
        }
    }

    // Completes [request] only while it's still the pending one, so a late callback of a replaced
    // request can't complete the new one.
    private fun complete(request: Pending, result: () -> ServiceStartRequestResult) {
        if (pending !== request) return
        pending = null
        request.onResult(result())
    }

    private fun startObserving(associationId: Int?, address: String): ServiceStartRequestResult =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && associationId != null) {
                companionDeviceManager.startObservingDevicePresence(
                    ObservingDevicePresenceRequest.Builder().setAssociationId(associationId).build()
                )
            } else {
                @Suppress("DEPRECATION")
                companionDeviceManager.startObservingDevicePresence(address)
            }
            Log.i(LOG_TAG, "Device presence: approved $address and watching for it")
            ServiceStartRequestResult.Enabled
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Device presence: can't watch for $address", e)
            ServiceStartRequestResult.Failed(e.message ?: e.javaClass.simpleName)
        }
}
