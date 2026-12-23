/*
 * Project: Combustion Inc. Android Framework
 * File: ServiceRestartRecord.kt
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

import android.content.Context
import androidx.core.content.edit

private const val PREFERENCES = "inc.combustion.framework.service_restart"
private const val SHOULD_RESTART_KEY = "should_restart"
private const val STARTED_AT_KEY = "started_at"

/**
 * Whether [CombustionService] should be started again after a reboot or an app update (see
 * [BootAndUpdateReceiver]): set when it starts with [ServiceConfig.restartIfKilled], cleared when
 * the app stops it or it can't run (it stopped itself, its start failed, or [BootAndUpdateReceiver]
 * forgets it). Android stopping it (a kill, a reboot, an update) leaves it set. Kept on disk,
 * as those end the app's process, and written straight away, as the process may end right after a
 * change (e.g. a kill after a stop).
 */
internal object ServiceRestartRecord {

    fun shouldRestart(context: Context): Boolean =
        preferences(context).getBoolean(SHOULD_RESTART_KEY, false)

    /** When the service last started with the record set, in [System.currentTimeMillis] time. */
    fun startedAtMs(context: Context): Long = preferences(context).getLong(STARTED_AT_KEY, 0)

    /** Sets the record as the service starts. */
    @Synchronized
    fun onServiceStarted(context: Context) {
        val wasSet = shouldRestart(context)
        preferences(context).edit(commit = true) {
            putBoolean(SHOULD_RESTART_KEY, true)
            putLong(STARTED_AT_KEY, System.currentTimeMillis())
        }
        if (!wasSet) {
            BootAndUpdateReceiver.updateEnabled(context)
        }
    }

    /** Clears the record, so the service stays stopped. */
    @Synchronized
    fun clear(context: Context) {
        if (!shouldRestart(context)) return
        preferences(context).edit(commit = true) { putBoolean(SHOULD_RESTART_KEY, false) }
        BootAndUpdateReceiver.updateEnabled(context)
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
