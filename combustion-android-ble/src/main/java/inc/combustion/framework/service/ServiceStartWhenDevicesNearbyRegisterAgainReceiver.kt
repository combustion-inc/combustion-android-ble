/*
 * Project: Combustion Inc. Android Framework
 * File: ServiceStartWhenDevicesNearbyRegisterAgainReceiver.kt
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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Registers [ServiceStartWhenDevicesNearbyScan] again after a reboot or an app update, which drop
 * it. Enabled only while that scan has devices.
 */
internal class ServiceStartWhenDevicesNearbyRegisterAgainReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                ServiceStartWhenDevicesNearbyScan.forgetLastSeen(context)
                ServiceStartWhenDevicesNearbyScan.registerAgain(context)
            }

            Intent.ACTION_MY_PACKAGE_REPLACED ->
                ServiceStartWhenDevicesNearbyScan.registerAgain(context)
        }
    }
}
