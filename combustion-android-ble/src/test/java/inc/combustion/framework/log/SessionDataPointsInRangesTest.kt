/*
 * Project: Combustion Inc. Android Framework
 * File: SessionDataPointsInRangesTest.kt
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

package inc.combustion.framework.log

import inc.combustion.framework.ble.uart.ProbeLogResponse
import inc.combustion.framework.service.LoggedDataPoint
import inc.combustion.framework.service.PredictionLog
import inc.combustion.framework.service.ProbeTemperatures
import inc.combustion.framework.service.SessionInformation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests [TemperatureLog.sessionDataPointsInRanges]: which session it reads, its results for
 * overlapping ranges and missing data points, and null for an unknown session; and null for an
 * unknown device from [LogManager.exportLogsForDeviceSessionInRanges].
 */
class SessionDataPointsInRangesTest {
    private val serialNumber = "10005205"

    /**
     * Starts session [sessionId] in this log, as a log transfer does, and adds [sequenceNumbers].
     */
    private fun ProbeTemperatureLog.addSession(sessionId: UInt, sequenceNumbers: UIntRange) {
        prepareForLogRequest(
            deviceMinSequence = sequenceNumbers.first,
            deviceMaxSequence = sequenceNumbers.last,
            sessionInfo = SessionInformation(sessionID = sessionId, samplePeriod = 5000u),
        )
        sequenceNumbers.forEach { addFromLogResponse(logResponse(it)) }
    }

    private fun logResponse(sequenceNumber: UInt) = ProbeLogResponse(
        sequenceNumber = sequenceNumber,
        temperature = ProbeTemperatures(List(8) { 20.0 }),
        predictionLog = PredictionLog.fromRawData(UByteArray(7)),
        success = true,
        payLoadLength = 24u,
    )

    private fun List<LoggedDataPoint>?.sessionsAndSequenceNumbers() =
        this?.map { it.sessionId to it.sequenceNumber }

    @Test
    fun `returns the data points of the requested session`() {
        val log = ProbeTemperatureLog(serialNumber).apply {
            addSession(sessionId = 1u, sequenceNumbers = 0u..9u)
            addSession(sessionId = 2u, sequenceNumbers = 0u..9u)
        }

        assertEquals(
            listOf(1u to 3u, 1u to 4u),
            log.sessionDataPointsInRanges(1u, listOf(3u..4u)).sessionsAndSequenceNumbers(),
        )
    }

    @Test
    fun `returns the newest session if two have the same ID`() {
        val log = ProbeTemperatureLog(serialNumber).apply {
            addSession(sessionId = 1u, sequenceNumbers = 0u..9u)
            addSession(sessionId = 2u, sequenceNumbers = 0u..9u)
            addSession(sessionId = 1u, sequenceNumbers = 20u..29u)
        }

        assertEquals(
            listOf(1u to 20u, 1u to 21u),
            log.sessionDataPointsInRanges(1u, listOf(0u..21u)).sessionsAndSequenceNumbers(),
        )
    }

    @Test
    fun `returns each data point once in order for unsorted and overlapping ranges`() {
        val log = ProbeTemperatureLog(serialNumber).apply {
            addSession(sessionId = 1u, sequenceNumbers = 0u..9u)
        }

        assertEquals(
            listOf(2u, 3u, 4u, 5u, 8u),
            log.sessionDataPointsInRanges(1u, listOf(8u..8u, 3u..5u, 2u..4u))
                ?.map { it.sequenceNumber },
        )
    }

    @Test
    fun `returns null for an unknown session`() {
        val log = ProbeTemperatureLog(serialNumber).apply {
            addSession(sessionId = 1u, sequenceNumbers = 0u..9u)
        }

        assertNull(log.sessionDataPointsInRanges(2u, listOf(0u..9u)))
    }

    @Test
    fun `returns an empty list for a known session without data points in the ranges`() {
        val log = ProbeTemperatureLog(serialNumber).apply {
            addSession(sessionId = 1u, sequenceNumbers = 0u..9u)
        }

        assertEquals(
            emptyList<LoggedDataPoint>(),
            log.sessionDataPointsInRanges(1u, listOf(10u..20u)),
        )
    }

    @Test
    fun `returns null for an unknown device`() {
        assertNull(
            LogManager().exportLogsForDeviceSessionInRanges(serialNumber, 1u, listOf(0u..9u)),
        )
    }
}
