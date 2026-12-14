/*
 * Project: Combustion Inc. Android Framework
 * File: StartCommandOutcomeTest.kt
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

import android.app.Notification
import android.app.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StartCommandOutcomeTest {

    @Test
    fun `an app without a ServiceConfig keeps today's behaviour`() {
        // With a notification: a foreground service that isn't restarted.
        assertEquals(
            StartCommandOutcome(stopService = false, startMode = Service.START_NOT_STICKY),
            startCommandOutcome(isRestart = false, ForegroundResult.STARTED, restartIfKilled = false),
        )
        // Without one: a background service that isn't restarted.
        assertEquals(
            StartCommandOutcome(stopService = false, startMode = Service.START_NOT_STICKY),
            startCommandOutcome(isRestart = false, ForegroundResult.NO_NOTIFICATION, restartIfKilled = false),
        )
    }

    @Test
    fun `restartIfKilled makes a foreground service sticky, on a start and on a restart`() {
        for (isRestart in listOf(false, true)) {
            assertEquals(
                StartCommandOutcome(stopService = false, startMode = Service.START_STICKY),
                startCommandOutcome(isRestart, ForegroundResult.STARTED, restartIfKilled = true),
            )
        }
    }

    @Test
    fun `a restart that can't become a foreground service stops and isn't restarted again`() {
        for (foreground in listOf(ForegroundResult.REFUSED, ForegroundResult.NO_NOTIFICATION)) {
            assertEquals(
                StartCommandOutcome(stopService = true, startMode = Service.START_NOT_STICKY),
                startCommandOutcome(isRestart = true, foreground, restartIfKilled = true),
            )
        }
    }

    @Test
    fun `a ServiceConfig needs a notification ID other than 0`() {
        assertThrows(IllegalArgumentException::class.java) {
            ServiceConfig(notificationId = 0, notificationProvider = { Notification() })
        }
    }
}
