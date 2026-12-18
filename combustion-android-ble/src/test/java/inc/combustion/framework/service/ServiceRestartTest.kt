/*
 * Project: Combustion Inc. Android Framework
 * File: ServiceRestartTest.kt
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

import org.junit.Test
import kotlin.test.assertEquals

class ServiceRestartTest {
    @Test
    fun `a service that was running comes back when the app asks for restarts`() {
        val restart = serviceRestart(
            restartIfKilled = true,
            wasRunning = true,
            stoppedByUser = false,
        )

        assertEquals(ServiceRestart.START, restart)
    }

    @Test
    fun `a service that wasn't running stays stopped`() {
        val restart = serviceRestart(
            restartIfKilled = true,
            wasRunning = false,
            stoppedByUser = false,
        )

        assertEquals(ServiceRestart.NONE, restart)
    }

    @Test
    fun `without restarts asked for, a service that wasn't running stays stopped`() {
        val restart = serviceRestart(
            restartIfKilled = false,
            wasRunning = false,
            stoppedByUser = false,
        )

        assertEquals(ServiceRestart.NONE, restart)
    }

    @Test
    fun `without restarts asked for, a record left over is forgotten`() {
        val restart = serviceRestart(
            restartIfKilled = false,
            wasRunning = true,
            stoppedByUser = false,
        )

        assertEquals(ServiceRestart.FORGET, restart)
    }

    @Test
    fun `a service the user stopped through Android stays stopped and is forgotten`() {
        val restart = serviceRestart(
            restartIfKilled = true,
            wasRunning = true,
            stoppedByUser = true,
        )

        assertEquals(ServiceRestart.FORGET, restart)
    }
}
