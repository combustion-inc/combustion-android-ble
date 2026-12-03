/*
 * Project: Combustion Inc. Android Framework
 * File: BleDeviceConnectionTest.kt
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
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import com.juul.kable.Characteristic
import com.juul.kable.Peripheral
import com.juul.kable.State
import inc.combustion.framework.ble.dfu.PerformDfuDelegate
import inc.combustion.framework.ble.scanning.DeviceAdvertisingData
import inc.combustion.framework.service.CombustionProductType
import inc.combustion.framework.service.Device
import inc.combustion.framework.service.dfu.DfuState
import inc.combustion.framework.service.dfu.DfuStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.nordicsemi.android.dfu.DfuBaseService
import no.nordicsemi.android.dfu.DfuLogListener
import no.nordicsemi.android.dfu.DfuProgressListener
import no.nordicsemi.android.dfu.DfuServiceListenerHelper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the real BleDevice, UartBleDevice, DfuBleDevice and DeviceConnectionLock code against a fake
 * Kable Peripheral, to check that only one connection per device is open and that a connection
 * nothing will close can't keep a device locked.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BleDeviceConnectionTest {

    /**
     * Stands in for a Kable Peripheral: connect() goes Connecting, then Connected (held open while
     * [holdConnect] is set); disconnect() and close() go Disconnected; [loseLink] simulates the link
     * dropping.
     */
    private class FakePeripheral {
        val state = MutableStateFlow<State>(State.Disconnected())
        val scope = CoroutineScope(SupervisorJob())
        var holdConnect = false
        private var connectGate = CompletableDeferred<Unit>()
        var connectCalls = 0
        var closed = false
        val peripheral = mockk<Peripheral>(relaxed = true)

        init {
            every { peripheral.state } returns state
            every { peripheral.scope } returns scope
            coEvery { peripheral.read(any<Characteristic>()) } returns "T100000IP9".toByteArray()
            coEvery { peripheral.connect() } coAnswers {
                connectCalls++
                if (closed) throw IllegalStateException("closed")
                state.value = State.Connecting.Bluetooth
                if (holdConnect) {
                    try {
                        connectGate.await()
                    } catch (e: CancellationException) {
                        // Kable 0.42.0 reports a cancelled connect this way.
                        throw IllegalStateException("Cannot connect peripheral that has been cancelled", e)
                    }
                }
                if (state.value is State.Disconnected) {
                    throw IllegalStateException("disconnected while connecting")
                }
                state.value = State.Connected(scope)
                scope
            }
            coEvery { peripheral.disconnect() } coAnswers {
                state.value = State.Disconnected()
                connectGate.complete(Unit)
            }
            every { peripheral.close() } answers {
                closed = true
                scope.cancel()
                state.value = State.Disconnected()
                connectGate.complete(Unit)
            }
        }

        /** Lets a held connect() finish. */
        fun finishConnect() {
            connectGate.complete(Unit)
            connectGate = CompletableDeferred()
        }

        fun loseLink() {
            state.value = State.Disconnected()
        }
    }

    private val fakes = mutableListOf<FakePeripheral>()
    private val adapter = mockk<BluetoothAdapter>()

    // DeviceConnectionLock.instance is shared, so each test uses its own MAC addresses.
    private fun newMac(): String {
        val n = MAC_COUNTER.incrementAndGet()
        return "AA:BB:CC:DD:%02X:%02X".format(n / 256, n % 256)
    }

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.e(any(), any()) } returns 0
        every { adapter.getRemoteDevice(any<String>()) } returns mockk<BluetoothDevice>(relaxed = true)
        mockkStatic("com.juul.kable.PeripheralKt")
        every { com.juul.kable.Peripheral(any<BluetoothDevice>(), any()) } answers {
            FakePeripheral().also { fakes.add(it) }.peripheral
        }
        // DeviceScanner, which DfuBleDevice observes, builds ParcelUuids when it's first used.
        mockkStatic(ParcelUuid::class)
        every { ParcelUuid.fromString(any()) } returns mockk(relaxed = true)
        mockkStatic("com.juul.kable.ScannerKt")
        every { com.juul.kable.Scanner(any()) } returns mockk(relaxed = true)
        mockkStatic(DfuServiceListenerHelper::class)
        every {
            DfuServiceListenerHelper.registerProgressListener(any(), any<DfuProgressListener>(), any())
        } just runs
        every {
            DfuServiceListenerHelper.registerLogListener(any(), any<DfuLogListener>(), any())
        } just runs
        every {
            DfuServiceListenerHelper.unregisterProgressListener(any(), any<DfuProgressListener>())
        } just runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun advertisement(mac: String, productType: CombustionProductType) =
        mockk<DeviceAdvertisingData>(relaxed = true).also {
            every { it.mac } returns mac
            every { it.productType } returns productType
            every { it.isConnectable } returns true
            every { it.rssi } returns -50
        }

    /** Observes its connection state, as the device managers do, so isConnected is kept up to date. */
    private fun TestScope.uartDevice(
        mac: String,
        productType: CombustionProductType = CombustionProductType.NODE,
    ) = UartBleDevice(mac, advertisement(mac, productType), backgroundScope, adapter)
        .also { it.observeConnectionState() } to fakes.last()

    private fun TestScope.dfuDevice(mac: String): Pair<DfuBleDevice, FakePeripheral> {
        val state = MutableStateFlow(
            DfuState(
                device = Device(mac = mac),
                status = DfuStatus.NotReady(DfuStatus.NotReady.Status.DISCONNECTED),
            )
        )
        val device = DfuBleDevice(
            state,
            mockk<Context>(relaxed = true),
            backgroundScope,
            adapter,
            advertisement(mac, CombustionProductType.NODE),
        )
        return device to fakes.last()
    }

    @Test
    fun `a second connection to a device waits until the first has disconnected`() = runTest {
        val mac = newMac()
        val (first, firstFake) = uartDevice(mac)
        val (second, secondFake) = uartDevice(mac)

        first.connect()
        runCurrent()
        second.connect()
        runCurrent()
        assertTrue(firstFake.state.value is State.Connected)
        assertEquals(0, secondFake.connectCalls)

        firstFake.loseLink()
        runCurrent()
        assertEquals(1, secondFake.connectCalls)
        assertTrue(secondFake.state.value is State.Connected)
    }

    @Test
    fun `connect calls while waiting for the device don't queue extra connects`() = runTest {
        val mac = newMac()
        val (first, firstFake) = uartDevice(mac)
        val (second, secondFake) = uartDevice(mac)
        first.connect()
        runCurrent()

        // One connect() per advertisement for a minute while the device is locked.
        repeat(240) {
            second.connect()
            advanceTimeBy(250)
            runCurrent()
        }
        firstFake.loseLink()
        runCurrent()
        assertEquals(1, secondFake.connectCalls)

        // Without new connect() calls, nothing reconnects after later disconnects.
        repeat(3) {
            secondFake.loseLink()
            runCurrent()
        }
        assertEquals(1, secondFake.connectCalls)
    }

    @Test
    fun `a device can connect again once its disconnect has finished`() = runTest {
        val (device, fake) = uartDevice(newMac())
        device.connect()
        runCurrent()

        device.disconnect()
        runCurrent()
        assertTrue(fake.state.value is State.Disconnected)
        device.connect()
        runCurrent()

        assertEquals(2, fake.connectCalls)
        assertTrue(fake.state.value is State.Connected)
    }

    /**
     * Regression test: ProbeManager's and NodeHybridManager's "is disconnected" cleanup calls
     * disconnect() just after a connect starts. That must not cancel the connect.
     */
    @Test
    fun `disconnect on a device still connecting doesn't stop the connect`() = runTest {
        val (device, fake) = uartDevice(newMac())
        fake.holdConnect = true
        device.connect()
        runCurrent()

        device.disconnect()
        fake.finishConnect()
        runCurrent()

        assertTrue(fake.state.value is State.Connected)
    }

    @Test
    fun `a connect we cancel isn't logged as a connect error`() = runTest {
        val (device, fake) = uartDevice(newMac())
        fake.holdConnect = true
        device.connect()
        runCurrent()

        device.isInDfuMode = true
        runCurrent()

        // The connect was in progress and was stopped.
        assertEquals(1, fake.connectCalls)
        assertTrue(fake.state.value is State.Disconnected)
        verify(exactly = 0) { Log.e(any(), match<String> { it.startsWith("Connect Error") }) }
    }

    @Test
    fun `a device finished while connecting doesn't connect or keep the device locked`() = runTest {
        val mac = newMac()
        val (device, fake) = uartDevice(mac)
        fake.holdConnect = true
        device.connect()
        runCurrent()

        device.finish(jobKey = null, disconnect = true)
        fake.finishConnect()
        runCurrent()
        assertTrue(fake.state.value is State.Disconnected)

        val (next, nextFake) = uartDevice(mac)
        next.connect()
        runCurrent()
        assertTrue(nextFake.state.value is State.Connected)
    }

    /**
     * What NetworkManager.unlinkDevice does for a probe still connecting: the manager finishes it
     * without disconnecting and its disconnect() skips it, then removing it from the devices calls
     * stopConnecting().
     */
    @Test
    fun `a probe removed while connecting doesn't connect or keep the probe locked`() = runTest {
        val mac = newMac()
        val (probe, fake) = uartDevice(mac, CombustionProductType.PROBE)
        fake.holdConnect = true
        probe.connect()
        runCurrent()

        probe.finish(jobKey = "12345678", disconnect = false)
        probe.disconnect()
        probe.stopConnecting()
        fake.finishConnect()
        runCurrent()
        assertTrue(fake.state.value is State.Disconnected)

        val (next, nextFake) = uartDevice(mac, CombustionProductType.PROBE)
        next.connect()
        runCurrent()
        assertTrue(nextFake.state.value is State.Connected)
    }

    @Test
    fun `DFU mode stops a connect in progress and doesn't allow new ones`() = runTest {
        val (device, fake) = uartDevice(newMac())
        fake.holdConnect = true
        device.connect()
        runCurrent()

        device.isInDfuMode = true
        fake.finishConnect()
        runCurrent()
        assertTrue(fake.state.value is State.Disconnected)

        device.connect()
        runCurrent()
        assertEquals(1, fake.connectCalls)
    }

    @Test
    fun `leaving DFU mode closes the firmware update connection so the Node can reconnect`() = runTest {
        val mac = newMac()
        val (dfu, dfuFake) = dfuDevice(mac)
        runCurrent()
        assertTrue(dfuFake.state.value is State.Connected)

        dfu.finish()
        runCurrent()
        assertTrue(dfuFake.closed)

        val (node, nodeFake) = uartDevice(mac)
        node.connect()
        runCurrent()
        assertTrue(nodeFake.state.value is State.Connected)
    }

    @Test
    fun `a failed firmware update doesn't leave the device locked`() = runTest {
        val mac = newMac()
        val (dfu, dfuFake) = dfuDevice(mac)
        runCurrent()
        assertTrue(dfuFake.state.value is State.Connected)

        // As performDfu does, then a failure before the device reboots.
        dfu.performDfuDelegate.internalDfuState.status = PerformDfuDelegate.InternalDfuState.Status.IN_PROGRESS
        dfu.onError(mac, DfuBaseService.ERROR_FILE_INVALID, 0, "Unsupported file")
        dfu.finish()
        runCurrent()
        assertTrue(dfuFake.closed)

        val (node, nodeFake) = uartDevice(mac)
        node.connect()
        runCurrent()
        assertTrue(nodeFake.state.value is State.Connected)
    }

    @Test
    fun `an aborted firmware update doesn't leave the device locked`() = runTest {
        val mac = newMac()
        val (dfu, dfuFake) = dfuDevice(mac)
        runCurrent()

        dfu.performDfuDelegate.internalDfuState.status = PerformDfuDelegate.InternalDfuState.Status.IN_PROGRESS
        dfu.onDfuAborted(mac)
        dfu.finish()
        runCurrent()
        assertTrue(dfuFake.closed)

        val (node, nodeFake) = uartDevice(mac)
        node.connect()
        runCurrent()
        assertTrue(nodeFake.state.value is State.Connected)
    }

    private companion object {
        val MAC_COUNTER = AtomicInteger(0)
    }
}
