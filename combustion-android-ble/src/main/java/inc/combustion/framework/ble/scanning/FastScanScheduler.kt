/*
 * Project: Combustion Inc. Android Framework
 * File: FastScanScheduler.kt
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
package inc.combustion.framework.ble.scanning

import inc.combustion.framework.service.DeviceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Keeps the device scan at full speed while enabled (see [DeviceManager.setFastScanning]) by
 * restarting it before Android's scan timeout throttles it: right away when enabled, then every
 * [RESTART_INTERVAL]. The timeout is 5 minutes on some phones and 10 by default.
 *
 * Restarts at most once per [MIN_TIME_BETWEEN_RESTARTS], well within Android's limit of 5 scan
 * starts per 30 s, and never while [isRestartAllowed] returns false (e.g. during a firmware
 * update, which relies on the scan).
 */
internal class FastScanScheduler(
    private val scope: CoroutineScope,
    private val restartScan: () -> Unit,
    private val isRestartAllowed: () -> Boolean,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val lock = Any()

    // Guarded by lock.
    private var restartLoop: Job? = null
    private var lastRestart: TimeMark? = null

    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            if (enabled == (restartLoop != null)) return
            restartLoop?.cancel()
            restartLoop = if (enabled) scope.launch { restartPeriodically() } else null
        }
    }

    private suspend fun restartPeriodically() {
        while (true) {
            restartIfAllowed()
            delay(RESTART_INTERVAL)
        }
    }

    private fun restartIfAllowed() {
        synchronized(lock) {
            if (!isRestartAllowed()) return
            val sinceLastRestart = lastRestart?.elapsedNow()
            if (sinceLastRestart != null && sinceLastRestart < MIN_TIME_BETWEEN_RESTARTS) return
            lastRestart = timeSource.markNow()
        }
        restartScan()
    }

    companion object {
        val RESTART_INTERVAL = 4.minutes
        val MIN_TIME_BETWEEN_RESTARTS = 30.seconds
    }
}
