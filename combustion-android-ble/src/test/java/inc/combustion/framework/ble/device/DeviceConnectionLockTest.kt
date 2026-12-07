/*
 * Project: Combustion Inc. Android Framework
 * File: DeviceConnectionLockTest.kt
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
package inc.combustion.framework.ble.device

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceConnectionLockTest {
    private val mac = "AA:BB:CC:DD:EE:FF"
    private val otherMac = "11:22:33:44:55:66"
    private val first = Any()
    private val second = Any()

    @Test
    fun `a second owner waits until the first releases the device`() = runTest {
        val lock = DeviceConnectionLock()
        lock.acquire(mac, first)

        var secondAcquired = false
        launch {
            lock.acquire(mac, second)
            secondAcquired = true
        }
        runCurrent()
        assertFalse(secondAcquired)
        assertTrue(lock.isHeldByOther(mac, second))

        lock.release(mac, first)
        runCurrent()
        assertTrue(secondAcquired)
        assertTrue(lock.isHeldByOther(mac, first))
    }

    @Test
    fun `the same owner can acquire again, and the device is free once each acquire is released`() = runTest {
        val lock = DeviceConnectionLock()
        lock.acquire(mac, first)
        lock.acquire(mac, first)

        lock.release(mac, first)
        assertTrue(lock.isHeldByOther(mac, second))

        lock.release(mac, first)
        assertFalse(lock.isHeldByOther(mac, second))
    }

    @Test
    fun `several waits by the same owner all get the device once it's free`() = runTest {
        val lock = DeviceConnectionLock()
        lock.acquire(mac, first)

        var acquired = 0
        repeat(3) {
            launch {
                lock.acquire(mac, second)
                acquired++
            }
        }
        runCurrent()
        assertEquals(0, acquired)

        lock.release(mac, first)
        runCurrent()
        assertEquals(3, acquired)
    }

    @Test
    fun `a release by an owner that doesn't hold the device does nothing`() = runTest {
        val lock = DeviceConnectionLock()
        lock.acquire(mac, first)

        lock.release(mac, second)

        assertTrue(lock.isHeldByOther(mac, second))
    }

    @Test
    fun `different devices don't block each other`() = runTest {
        val lock = DeviceConnectionLock()
        lock.acquire(mac, first)

        var acquiredOtherDevice = false
        launch {
            lock.acquire(otherMac, second)
            acquiredOtherDevice = true
        }
        runCurrent()

        assertTrue(acquiredOtherDevice)
    }

    @Test
    fun `a waiting acquire that is cancelled doesn't take the device later`() = runTest {
        val lock = DeviceConnectionLock()
        lock.acquire(mac, first)

        val waiting = launch { lock.acquire(mac, second) }
        runCurrent()
        waiting.cancel()
        runCurrent()

        lock.release(mac, first)
        runCurrent()

        assertFalse(lock.isHeldByOther(mac, first))
        assertFalse(lock.isHeldByOther(mac, second))
    }
}
