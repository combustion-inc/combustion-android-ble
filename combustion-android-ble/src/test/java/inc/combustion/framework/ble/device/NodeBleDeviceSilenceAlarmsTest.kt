/*
 * Project: Combustion Inc. Android Framework
 * File: NodeBleDeviceSilenceAlarmsTest.kt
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

import android.bluetooth.BluetoothAdapter
import android.util.Log
import inc.combustion.framework.ble.getCRC16CCITT
import inc.combustion.framework.ble.scanning.DeviceAdvertisingData
import inc.combustion.framework.ble.uart.meatnet.NodeResponse
import inc.combustion.framework.ble.uart.meatnet.NodeSilenceAlarmsResponse
import inc.combustion.framework.service.CombustionProductType
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Feeds silence-alarms responses, encoded as the Node firmware encodes them, into a real
 * NodeBleDevice through a fake UART notification flow.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NodeBleDeviceSilenceAlarmsTest {
    private val main = StandardTestDispatcher()
    private val uartMessages = MutableSharedFlow<UByteArray>(extraBufferCapacity = 16)
    private val requestId = 0x12345678u

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    private fun TestScope.node(): NodeBleDevice {
        val uart = mockk<UartBleDevice>(relaxed = true)
        every { uart.scope } returns backgroundScope
        coEvery { uart.observeUartCharacteristic(any()) } coAnswers {
            val callback = firstArg<(suspend (UByteArray) -> Unit)?>()
            uartMessages.collect { callback?.invoke(it) }
        }
        return NodeBleDevice(
            mac = "AA:BB:CC:DD:EE:01",
            scope = backgroundScope,
            nodeAdvertisingData = mockk<DeviceAdvertisingData>(relaxed = true),
            adapter = mockk<BluetoothAdapter>(relaxed = true),
            uart = uart,
            observeGaugeStatusCallback = { _, _ -> },
            observeEngineStatusCallback = { _, _ -> },
            observeSilenceAlarmsCallback = {},
        ).also { runCurrent() }
    }

    /**
     * A Node SilenceAlarmsResponse: header (sync, CRC, type, request ID, response ID, success,
     * payload length), then product type, probe serial number and Node serial number.
     */
    private fun silenceAlarmsResponse(
        productType: CombustionProductType,
        probeSerialNumber: UInt = 0u,
        nodeSerialNumber: String = "",
        success: Boolean = true,
    ): UByteArray {
        val payload = UByteArray(15)
        payload[0] = productType.type
        for (i in 0..3) payload[1 + i] = (probeSerialNumber shr (8 * i)).toUByte()
        nodeSerialNumber.encodeToByteArray().toUByteArray().copyInto(payload, 5)

        val body = UByteArray(11 + payload.size)
        body[0] = (0x0C or 0x80).toUByte()
        for (i in 0..3) body[1 + i] = (requestId shr (8 * i)).toUByte()
        for (i in 0..3) body[5 + i] = (0x0BADBEEFu shr (8 * i)).toUByte()
        body[9] = if (success) 1u else 0u
        body[10] = payload.size.toUByte()
        payload.copyInto(body, 11)

        val crc = body.getCRC16CCITT().toInt()
        return ubyteArrayOf(0xCAu, 0xFEu, (crc and 0xFF).toUByte(), (crc shr 8).toUByte()) + body
    }

    private val displayResponse =
        silenceAlarmsResponse(CombustionProductType.DISPLAY, nodeSerialNumber = "T100000IP9")
    private val relayedProbeResponse =
        silenceAlarmsResponse(CombustionProductType.PROBE, probeSerialNumber = 0x10005205u)

    @Test
    fun `a Node's own and a relayed probe's responses parse with the request ID`() {
        val display = NodeResponse.responseFromData(displayResponse)
        assertTrue(display is NodeSilenceAlarmsResponse)
        display as NodeSilenceAlarmsResponse
        assertEquals(requestId, display.requestId)
        assertEquals(CombustionProductType.DISPLAY, display.productType)
        assertEquals("T100000IP9", display.serialNumber)

        val probe = NodeResponse.responseFromData(relayedProbeResponse)
        assertTrue(probe is NodeSilenceAlarmsResponse)
        probe as NodeSilenceAlarmsResponse
        assertEquals(requestId, probe.requestId)
        assertEquals(CombustionProductType.PROBE, probe.productType)
        assertEquals("10005205", probe.serialNumber)
    }

    @Test
    fun `silenceAllAlarms completes when the Node's response arrives, not at the timeout`() =
        runTest(main) {
            val node = node()
            val results = mutableListOf<Pair<Long, Boolean>>()
            node.silenceAllAlarms(requestId) { success, _ -> results += currentTime to success }
            runCurrent()

            advanceTimeBy(200)
            uartMessages.emit(displayResponse)
            runCurrent()
            assertEquals(listOf(200L to true), results)

            // A later response to the same request, such as a relayed probe's, is ignored.
            uartMessages.emit(relayedProbeResponse)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(listOf(200L to true), results)
        }

    @Test
    fun `silenceAllAlarms reports a failed response`() = runTest(main) {
        val node = node()
        val results = mutableListOf<Boolean>()
        node.silenceAllAlarms(requestId) { success, _ -> results += success }
        runCurrent()

        uartMessages.emit(silenceAlarmsResponse(CombustionProductType.DISPLAY, success = false))
        runCurrent()
        assertEquals(listOf(false), results)
    }

    @Test
    fun `silenceAllAlarms fails at the timeout when no response arrives`() = runTest(main) {
        val node = node()
        val results = mutableListOf<Pair<Long, Boolean>>()
        node.silenceAllAlarms(requestId) { success, _ -> results += currentTime to success }
        runCurrent()

        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(listOf(30_000L to false), results)
    }
}
