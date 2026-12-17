/*
 * Project: Combustion Inc. Android Framework
 * File: ServiceStartRequestResult.kt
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

import android.content.IntentSender

/** Progress and outcome of [DeviceManager.requestServiceStartWhenDeviceNearby]. */
sealed interface ServiceStartRequestResult {
    /**
     * Android needs the user's approval. Launch [intentSender] from an Activity (e.g. with
     * `ActivityResultContracts.StartIntentSenderForResult`) and pass the result code to
     * [DeviceManager.onServiceStartApprovalResult].
     */
    class ApprovalNeeded(val intentSender: IntentSender) : ServiceStartRequestResult

    /** Android now starts the service whenever the device is nearby. */
    data object Enabled : ServiceStartRequestResult

    class Failed(val reason: String) : ServiceStartRequestResult
}
