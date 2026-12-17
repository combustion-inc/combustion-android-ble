/*
 * Project: Combustion Inc. Android Framework
 * File: CompanionApproval.kt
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
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.core.content.edit

private const val PREFERENCES = "inc.combustion.framework.companion_approval"
private const val APPROVALS_KEY = "approvals"

/**
 * The app's companion-device approval through Android's CompanionDeviceManager. While the app
 * holds one, for any device, Android lets the framework start [CombustionService] from the
 * background (see [ServiceStartWhenDevicesNearbyScan]). Only the approvals made here count, so the
 * app's other companion devices are left alone. Needs Android 12 (API 31). [request] and
 * [onApprovalResult] run on the main thread; the other calls may come from any thread.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal class CompanionApproval(context: Context) {
    private class Pending(
        val address: String,
        val onResult: (ApprovalForServiceStartWhenDevicesNearbyResult) -> Unit,
    )

    private val companionDeviceManager =
        context.getSystemService(CompanionDeviceManager::class.java)

    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    // Main thread only, like request() and onApprovalResult().
    private var pending: Pending? = null

    /** Asks the user to approve the device with Bluetooth [address]; [onResult] gets each step. */
    @MainThread
    fun request(
        address: String,
        onResult: (ApprovalForServiceStartWhenDevicesNearbyResult) -> Unit,
    ) {
        pending?.onResult?.invoke(
            ApprovalForServiceStartWhenDevicesNearbyResult.Failed("Replaced by a new request")
        )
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
                        val approvalNeeded =
                            ApprovalForServiceStartWhenDevicesNearbyResult.ApprovalNeeded(
                                intentSender
                            )
                        onResult(approvalNeeded)
                    }
                }

                // Android 13+ only. On Android 12, onApprovalResult completes the request.
                @RequiresApi(Build.VERSION_CODES.TIRAMISU)
                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    // Kept also for a replaced request, so removeAll() can still withdraw it.
                    keep(associationInfo.id.toString())
                    complete(request, ApprovalForServiceStartWhenDevicesNearbyResult.Approved)
                }

                override fun onFailure(error: CharSequence?) {
                    complete(
                        request,
                        ApprovalForServiceStartWhenDevicesNearbyResult.Failed(
                            error?.toString() ?: "Association failed"
                        ),
                    )
                }
            },
            Handler(Looper.getMainLooper()),
        )
    }

    /**
     * Takes the result code of the approval launched for
     * [ApprovalForServiceStartWhenDevicesNearbyResult.ApprovalNeeded].
     */
    @MainThread
    fun onApprovalResult(resultCode: Int) {
        val request = pending ?: return
        when {
            resultCode != Activity.RESULT_OK ->
                complete(
                    request,
                    ApprovalForServiceStartWhenDevicesNearbyResult.Failed("Cancelled"),
                )

            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> {
                keep(request.address)
                complete(request, ApprovalForServiceStartWhenDevicesNearbyResult.Approved)
            }

            // On Android 13 and later, onAssociationCreated completes it.
            else -> {}
        }
    }

    /** Whether an approval made here still exists; the user can remove it in Android's settings. */
    @Synchronized
    fun exists(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            keptAssociations().isNotEmpty()
        } else {
            keptAddresses().isNotEmpty()
        }

    /** Withdraws the approvals made here. */
    @Synchronized
    fun removeAll() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            keptAssociations().forEach { companionDeviceManager.disassociate(it.id) }
        } else {
            @Suppress("DEPRECATION")
            keptAddresses().forEach { companionDeviceManager.disassociate(it) }
        }
        preferences.edit { remove(APPROVALS_KEY) }
    }

    // The app's associations made here: kept by id, or by address when made on Android 12 before
    // an update to 13.
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun keptAssociations(): List<AssociationInfo> {
        val kept = keptApprovals()
        return companionDeviceManager.myAssociations.filter {
            it.id.toString() in kept || it.deviceMacAddress?.toString()?.uppercase() in kept
        }
    }

    // The app's associations made here on Android 12, which lists them by device address.
    private fun keptAddresses(): List<String> {
        val kept = keptApprovals()
        @Suppress("DEPRECATION")
        return companionDeviceManager.associations.filter { it.uppercase() in kept }
    }

    // Association ids (Android 13 and later) and device addresses (Android 12).
    private fun keptApprovals(): Set<String> =
        preferences.getStringSet(APPROVALS_KEY, emptySet()).orEmpty()

    @Synchronized
    private fun keep(approval: String) {
        preferences.edit { putStringSet(APPROVALS_KEY, keptApprovals() + approval.uppercase()) }
    }

    // Completes [request] only while it's still the pending one, so a late callback of a replaced
    // request can't complete the new one.
    private fun complete(request: Pending, result: ApprovalForServiceStartWhenDevicesNearbyResult) {
        if (pending !== request) return
        pending = null
        request.onResult(result)
    }
}
