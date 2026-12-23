/*
 * Project: Combustion Inc. Android Framework
 * File: FastScanSchedulerTest.kt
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

import inc.combustion.framework.ble.scanning.FastScanScheduler.Companion.MIN_TIME_BETWEEN_RESTARTS
import inc.combustion.framework.ble.scanning.FastScanScheduler.Companion.RESTART_INTERVAL
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class FastScanSchedulerTest {
    private var restarts = 0
    private var restartAllowed = true

    private fun TestScope.scheduler() = FastScanScheduler(
        scope = backgroundScope,
        restartScan = { restarts++ },
        isRestartAllowed = { restartAllowed },
        timeSource = testScheduler.timeSource,
    )

    @Test
    fun `enabling restarts the scan right away and then every interval`() = runTest {
        val scheduler = scheduler()

        scheduler.setEnabled(true)
        runCurrent()
        assertEquals(1, restarts)

        advanceTimeBy(RESTART_INTERVAL)
        runCurrent()
        assertEquals(2, restarts)

        advanceTimeBy(RESTART_INTERVAL)
        runCurrent()
        assertEquals(3, restarts)
    }

    @Test
    fun `a disabled scheduler doesn't restart the scan`() = runTest {
        val scheduler = scheduler()

        scheduler.setEnabled(true)
        runCurrent()
        scheduler.setEnabled(false)
        advanceTimeBy(RESTART_INTERVAL * 3)
        runCurrent()

        assertEquals(1, restarts)
    }

    @Test
    fun `enabling again soon after a restart waits for the next interval`() = runTest {
        val scheduler = scheduler()

        scheduler.setEnabled(true)
        runCurrent()
        scheduler.setEnabled(false)
        advanceTimeBy(MIN_TIME_BETWEEN_RESTARTS - 1.seconds)
        scheduler.setEnabled(true)
        runCurrent()
        assertEquals(1, restarts)

        advanceTimeBy(RESTART_INTERVAL)
        runCurrent()
        assertEquals(2, restarts)
    }

    @Test
    fun `enabling again after the minimum time restarts right away`() = runTest {
        val scheduler = scheduler()

        scheduler.setEnabled(true)
        runCurrent()
        scheduler.setEnabled(false)
        advanceTimeBy(MIN_TIME_BETWEEN_RESTARTS)
        scheduler.setEnabled(true)
        runCurrent()

        assertEquals(2, restarts)
    }

    @Test
    fun `enabling twice doesn't restart twice as often`() = runTest {
        val scheduler = scheduler()

        scheduler.setEnabled(true)
        scheduler.setEnabled(true)
        runCurrent()
        advanceTimeBy(RESTART_INTERVAL)
        runCurrent()

        assertEquals(2, restarts)
    }

    @Test
    fun `no restarts while not allowed, and they resume at the next interval`() = runTest {
        val scheduler = scheduler()
        restartAllowed = false

        scheduler.setEnabled(true)
        runCurrent()
        assertEquals(0, restarts)

        restartAllowed = true
        advanceTimeBy(RESTART_INTERVAL)
        runCurrent()
        assertEquals(1, restarts)
    }
}
