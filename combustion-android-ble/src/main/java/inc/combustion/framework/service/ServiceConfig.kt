/*
 * Project: Combustion Inc. Android Framework
 * File: ServiceConfig.kt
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
import android.app.Notification
import android.content.Context

/**
 * Lets [CombustionService] start, and restart after Android kills the app's process, without the
 * app's UI. Pass it to [DeviceManager.initialize] from `Application.onCreate()`, so it is in place
 * before Android restarts the service in a new process.
 *
 * A restarted service can only become a foreground service again if the app first started it
 * while it was allowed to start foreground services (e.g. with a screen open): Android keeps that
 * permission for the restarts. If becoming a foreground service fails when no app is waiting on
 * the start (a restart by Android, or a start by the framework after a reboot, an app update or a
 * device coming nearby), for example because Bluetooth permission was revoked, the service logs
 * why and stops itself, and [DeviceManager.serviceRunning] turns false.
 *
 * After a restart, the `onServiceStarted` callback passed to
 * [DeviceManager.startCombustionService] isn't called again. Set anything the app needs, such as
 * [DeviceManager.setDeviceAllowList], when the app's process starts.
 *
 * @param notificationId ID of the service's notification. Must not be 0.
 * @param notificationProvider Builds the service's notification. Called each time the service
 *  starts, including restarts, on the main thread.
 * @param dfuNotificationTarget Activity opened from the firmware update notification. Used when
 *  [DeviceManager.startCombustionService] isn't given one.
 * @param restartIfKilled If true, the service comes back after Android stopped it while it was
 *  running: Android restarts it after killing the app's process (`START_STICKY`), and the
 *  framework starts it again after a reboot (once the user has unlocked the phone) or an app
 *  update. It stays stopped after [DeviceManager.stopCombustionService], so stop it when nothing
 *  is in use, and after it stopped itself (see above). On Android 14 and later it also stays
 *  stopped after the user stops the app from Android's list of apps with foreground services. If
 *  false, the service stays stopped until the app starts it (`START_NOT_STICKY`).
 */
class ServiceConfig(
    val notificationId: Int,
    val notificationProvider: (context: Context) -> Notification,
    val dfuNotificationTarget: Class<out Activity?>? = null,
    val restartIfKilled: Boolean = false,
) {
    init {
        require(notificationId != 0) { "notificationId must not be 0" }
    }
}
