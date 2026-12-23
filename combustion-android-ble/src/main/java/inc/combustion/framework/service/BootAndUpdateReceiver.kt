/*
 * Project: Combustion Inc. Android Framework
 * File: BootAndUpdateReceiver.kt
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

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * Restores what a reboot or an app update stops: registers [ServiceStartWhenDevicesNearbyScan]
 * again, and starts [CombustionService] again if it was running and the app asked for that
 * ([ServiceConfig.restartIfKilled]; see [ServiceRestartRecord]). Switched on only while one of the
 * two applies (see [updateEnabled]), so other apps aren't woken.
 */
internal class BootAndUpdateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ServiceStartWhenDevicesNearbyScan.forgetLastSeen(context)
                    ServiceStartWhenDevicesNearbyScan.registerAgain(context)
                }
                restartServiceIfItWasRunning(context, "Restart after reboot")
            }

            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ServiceStartWhenDevicesNearbyScan.registerAgain(context)
                }
                restartServiceIfItWasRunning(context, "Restart after app update")
            }
        }
    }

    private fun restartServiceIfItWasRunning(context: Context, reason: String) {
        val wasRunning = ServiceRestartRecord.shouldRestart(context)
        val restart = serviceRestart(
            restartIfKilled = DeviceManager.serviceConfig?.restartIfKilled == true,
            wasRunning = wasRunning,
            // Only looked up when it matters, as it asks Android for the app's past exits.
            stoppedByUser = wasRunning &&
                stoppedByUserSince(context, ServiceRestartRecord.startedAtMs(context)),
        )
        when (restart) {
            ServiceRestart.START -> DeviceManager.startServiceFromBackground(reason)
            ServiceRestart.FORGET -> ServiceRestartRecord.clear(context)
            ServiceRestart.NONE -> {}
        }
    }

    // Whether the user ended the app's process after [sinceMs], e.g. by stopping it from Android's
    // list of apps with foreground services (Android 13 and later), which doesn't let the app stop
    // the service. Only from Android 14: before, the same reason also marked an app update.
    private fun stoppedByUserSince(context: Context, sinceMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val activityManager = context.getSystemService(ActivityManager::class.java) ?: return false
        return activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 0).any {
            it.reason == ApplicationExitInfo.REASON_USER_REQUESTED && it.timestamp > sinceMs
        }
    }

    companion object {
        /**
         * Switches the receiver on while the nearby scan has devices or the service should be
         * restarted, and off otherwise.
         */
        @Synchronized
        fun updateEnabled(context: Context) {
            val hasScannableDevices = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                ServiceStartWhenDevicesNearbyScan.hasScannableDevices(context)
            val isNeeded = hasScannableDevices || ServiceRestartRecord.shouldRestart(context)
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, BootAndUpdateReceiver::class.java),
                if (isNeeded) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                },
                PackageManager.DONT_KILL_APP,
            )
        }
    }
}

/** What [BootAndUpdateReceiver] does about the service after a reboot or an app update. */
internal enum class ServiceRestart {
    /** Start it again. */
    START,

    /** Leave it stopped, and forget that it was running, so the receiver can switch off. */
    FORGET,

    /** Leave it stopped. */
    NONE,
}

/**
 * Whether to start the service again: only if it [wasRunning] when Android stopped it and the app
 * still asks for that ([restartIfKilled]). A record left from an app that no longer asks, or from
 * a process the user stopped ([stoppedByUser]), is forgotten.
 */
internal fun serviceRestart(
    restartIfKilled: Boolean,
    wasRunning: Boolean,
    stoppedByUser: Boolean,
): ServiceRestart = when {
    !wasRunning -> ServiceRestart.NONE
    restartIfKilled && !stoppedByUser -> ServiceRestart.START
    else -> ServiceRestart.FORGET
}
