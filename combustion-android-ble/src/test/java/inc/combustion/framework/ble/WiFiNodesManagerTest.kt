/*
 * Project: Combustion Inc. Android Framework
 * File: WiFiNodesManagerTest.kt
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

package inc.combustion.framework.ble

import android.util.Log
import inc.combustion.framework.analytics.AnalyticsTracker
import inc.combustion.framework.analytics.ExceptionEvent
import inc.combustion.framework.ble.device.NodeBleDevice
import inc.combustion.framework.ble.uart.meatnet.GenericNodeRequest
import inc.combustion.framework.ble.uart.meatnet.GenericNodeResponse
import inc.combustion.framework.ble.uart.meatnet.NodeMessageType
import inc.combustion.framework.ble.uart.meatnet.NodeReadFeatureFlagsResponse
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Covers [WiFiNodesManager.sendNodeRequestRequiringWiFi], which sends via [CommandCoordinator].
 * Covers both the "nothing connected" retry-then-fail path and, by driving a fake
 * [BleManager.nodeConnectionFlow] through [WiFiNodesManager.subscribeToNodeFlow], the success
 * path via a connected WiFi-capable node.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WiFiNodesManagerTest {

    @Before
    fun setup() {
        mockkStatic(Log::class)
        every { Log.v(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    @Test
    fun `sendNodeRequestRequiringWiFi fails immediately when no WiFi node is connected for the device, without waiting out the retry window`() =
        runTest {
            // Regression test: this must fail fast (matching the pre-CommandCoordinator
            // behavior), not retry CommandCoordinator's window out -- see
            // WiFiNodesManager.sendNodeRequestRequiringWiFi's KDoc. A deliberately large
            // timeout/retry window here proves the assertion below isn't just "it happened to
            // finish before the window closed."
            val manager = WiFiNodesManager(
                scope = backgroundScope,
                commandCoordinator = CommandCoordinator(requestTimeoutMs = 30_000, retryIntervalMs = 5_000),
                getNodeDevice = { mockk<NodeBleDevice>(relaxed = true) },
            )

            var result: Pair<Boolean, Any?>? = null
            manager.sendNodeRequestRequiringWiFi(
                deviceId = "DEVICE0001",
                request = GenericNodeRequest(ubyteArrayOf(1u, 2u), NodeMessageType.SESSION_INFO),
            ) { success, data ->
                result = success to data
            }

            // No virtual time needed to elapse at all -- returns synchronously, never touching
            // CommandCoordinator's retry/timeout machinery.
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(false, result?.first)
            assertNull(result?.second)
        }

    /**
     * Drives a connected WiFi node through the real (non-mocked) path: emits a device ID on a
     * fake [BleManager.nodeConnectionFlow], which [WiFiNodesManager.subscribeToNodeFlow] observes
     * and probes via [NodeBleDevice.sendFeatureFlagRequest] -- exactly what happens in production
     * when a node with the WiFi feature flag connects.
     */
    @Test
    fun `sendNodeRequestRequiringWiFi succeeds once a WiFi-capable node connects and responds`() =
        runTest {
            val nodeConnectionFlow = MutableSharedFlow<Set<String>>()
            val deviceManager = mockk<BleManager>(relaxed = true)
            every { deviceManager.nodeConnectionFlow } returns nodeConnectionFlow

            val node = mockk<NodeBleDevice>(relaxed = true)
            every { node.deviceInfoSerialNumber } returns "DEVICE0001"
            every { node.sendFeatureFlagRequest(any(), any()) } answers {
                secondArg<((Boolean, Any?) -> Unit)?>()?.invoke(
                    true,
                    NodeReadFeatureFlagsResponse(
                        nodeSerialNumber = "DEVICE0001",
                        wifi = true,
                        success = true,
                        requestId = 1u,
                        responseId = 1u,
                        payloadLength = NodeReadFeatureFlagsResponse.PAYLOAD_LENGTH,
                    ),
                )
            }

            // Captures the callback instead of resolving it immediately -- a real NodeBleDevice
            // response arrives asynchronously (see UartBleDevice.MessageCompletionHandler), and
            // CommandCoordinator's registerAttempt must run before completion is signaled, or the
            // completion is silently lost (the same race fixed for the simulated devices -- see
            // SimulatedProbeBleDevice.sendSetPowerMode).
            val sendNodeRequestCallbacks = mutableListOf<(Boolean, Any?) -> Unit>()
            every { node.sendNodeRequest(any(), any()) } answers {
                secondArg<((Boolean, Any?) -> Unit)?>()?.let { sendNodeRequestCallbacks.add(it) }
            }

            val manager = WiFiNodesManager(
                scope = backgroundScope,
                commandCoordinator = CommandCoordinator(requestTimeoutMs = 10_000, retryIntervalMs = 5_000),
                getNodeDevice = { node },
            )
            manager.subscribeToNodeFlow(deviceManager)
            runCurrent()

            nodeConnectionFlow.emit(setOf("DEVICE0001"))
            runCurrent()

            var result: Pair<Boolean, Any?>? = null
            launch {
                manager.sendNodeRequestRequiringWiFi(
                    deviceId = "DEVICE0001",
                    request = GenericNodeRequest(ubyteArrayOf(1u, 2u), NodeMessageType.SESSION_INFO),
                ) { success, data ->
                    result = success to data
                }
            }
            runCurrent()

            assertEquals(1, sendNodeRequestCallbacks.size)
            assertNull(result)

            sendNodeRequestCallbacks[0](
                true,
                GenericNodeResponse(
                    payload = ubyteArrayOf(),
                    success = true,
                    requestId = 1u,
                    responseId = 1u,
                    payloadLength = 0u,
                    messageId = NodeMessageType.SESSION_INFO,
                ),
            )
            runCurrent()

            assertTrue(result?.first == true)
        }

    @Test
    fun `sendNodeRequestRequiringWiFi does not retry by default when a connected node never responds`() =
        runTest {
            // Regression test: retriesEnabled defaults to false for this generic, opaque-payload
            // path (unlike Engine/Gauge/Probe's set* commands) -- see the KDoc. A merely slow or
            // lost response must not cause the framework to silently re-send an arbitrary
            // consumer-supplied command.
            val nodeConnectionFlow = MutableSharedFlow<Set<String>>()
            val deviceManager = mockk<BleManager>(relaxed = true)
            every { deviceManager.nodeConnectionFlow } returns nodeConnectionFlow

            val node = mockk<NodeBleDevice>(relaxed = true)
            every { node.deviceInfoSerialNumber } returns "DEVICE0001"
            every { node.sendFeatureFlagRequest(any(), any()) } answers {
                secondArg<((Boolean, Any?) -> Unit)?>()?.invoke(
                    true,
                    NodeReadFeatureFlagsResponse(
                        nodeSerialNumber = "DEVICE0001",
                        wifi = true,
                        success = true,
                        requestId = 1u,
                        responseId = 1u,
                        payloadLength = NodeReadFeatureFlagsResponse.PAYLOAD_LENGTH,
                    ),
                )
            }

            var sendCount = 0
            every { node.sendNodeRequest(any(), any()) } answers { sendCount++ }

            val manager = WiFiNodesManager(
                scope = backgroundScope,
                commandCoordinator = CommandCoordinator(requestTimeoutMs = 3_000, retryIntervalMs = 1_000),
                getNodeDevice = { node },
            )
            manager.subscribeToNodeFlow(deviceManager)
            runCurrent()

            nodeConnectionFlow.emit(setOf("DEVICE0001"))
            runCurrent()

            var result: Pair<Boolean, Any?>? = null
            launch {
                manager.sendNodeRequestRequiringWiFi(
                    deviceId = "DEVICE0001",
                    request = GenericNodeRequest(ubyteArrayOf(1u, 2u), NodeMessageType.SESSION_INFO),
                ) { success, data ->
                    result = success to data
                }
            }
            runCurrent()
            assertEquals(1, sendCount)

            // Past what would have been the first retry interval if retries were enabled.
            advanceTimeBy(1001)
            runCurrent()
            assertEquals(1, sendCount)

            // Out to the overall timeout -- still only ever sent once.
            advanceTimeBy(2000)
            runCurrent()
            assertEquals(1, sendCount)
            assertEquals(false, result?.first)
        }

    @Test
    fun `sendNodeRequestRequiringWiFi retries when a caller opts in with retriesEnabled = true`() =
        runTest {
            val nodeConnectionFlow = MutableSharedFlow<Set<String>>()
            val deviceManager = mockk<BleManager>(relaxed = true)
            every { deviceManager.nodeConnectionFlow } returns nodeConnectionFlow

            val node = mockk<NodeBleDevice>(relaxed = true)
            every { node.deviceInfoSerialNumber } returns "DEVICE0001"
            every { node.sendFeatureFlagRequest(any(), any()) } answers {
                secondArg<((Boolean, Any?) -> Unit)?>()?.invoke(
                    true,
                    NodeReadFeatureFlagsResponse(
                        nodeSerialNumber = "DEVICE0001",
                        wifi = true,
                        success = true,
                        requestId = 1u,
                        responseId = 1u,
                        payloadLength = NodeReadFeatureFlagsResponse.PAYLOAD_LENGTH,
                    ),
                )
            }

            var sendCount = 0
            every { node.sendNodeRequest(any(), any()) } answers { sendCount++ }

            val manager = WiFiNodesManager(
                scope = backgroundScope,
                commandCoordinator = CommandCoordinator(requestTimeoutMs = 3_000, retryIntervalMs = 1_000),
                getNodeDevice = { node },
            )
            manager.subscribeToNodeFlow(deviceManager)
            runCurrent()

            nodeConnectionFlow.emit(setOf("DEVICE0001"))
            runCurrent()

            var result: Pair<Boolean, Any?>? = null
            launch {
                manager.sendNodeRequestRequiringWiFi(
                    deviceId = "DEVICE0001",
                    request = GenericNodeRequest(ubyteArrayOf(1u, 2u), NodeMessageType.SESSION_INFO),
                    retriesEnabled = true,
                ) { success, data ->
                    result = success to data
                }
            }
            runCurrent()
            assertEquals(1, sendCount)

            advanceTimeBy(1001)
            runCurrent()
            assertEquals(2, sendCount)

            // Out to the overall 3s timeout.
            advanceTimeBy(2000)
            runCurrent()
            assertEquals(false, result?.first)
        }

    @Test
    fun `sendNodeRequestRequiringWiFi keeps the winning attempt's response data despite a losing attempt's stale callback`() =
        runTest {
            // Regression test: with retriesEnabled = true, an earlier attempt's own
            // per-transmission wait (independent of CommandCoordinator, never cancelled by a
            // later attempt winning) can still fire its callback after the command has already
            // completed via a different attempt. That stale (false, null) callback must not be
            // able to clobber the response data a winning attempt already delivered.
            val nodeConnectionFlow = MutableSharedFlow<Set<String>>()
            val deviceManager = mockk<BleManager>(relaxed = true)
            every { deviceManager.nodeConnectionFlow } returns nodeConnectionFlow

            val node = mockk<NodeBleDevice>(relaxed = true)
            every { node.deviceInfoSerialNumber } returns "DEVICE0001"
            every { node.sendFeatureFlagRequest(any(), any()) } answers {
                secondArg<((Boolean, Any?) -> Unit)?>()?.invoke(
                    true,
                    NodeReadFeatureFlagsResponse(
                        nodeSerialNumber = "DEVICE0001",
                        wifi = true,
                        success = true,
                        requestId = 1u,
                        responseId = 1u,
                        payloadLength = NodeReadFeatureFlagsResponse.PAYLOAD_LENGTH,
                    ),
                )
            }

            val sendNodeRequestCallbacks = mutableListOf<(Boolean, Any?) -> Unit>()
            every { node.sendNodeRequest(any(), any()) } answers {
                secondArg<((Boolean, Any?) -> Unit)?>()?.let { sendNodeRequestCallbacks.add(it) }
            }

            val manager = WiFiNodesManager(
                scope = backgroundScope,
                commandCoordinator = CommandCoordinator(requestTimeoutMs = 3_000, retryIntervalMs = 1_000),
                getNodeDevice = { node },
            )
            manager.subscribeToNodeFlow(deviceManager)
            runCurrent()

            nodeConnectionFlow.emit(setOf("DEVICE0001"))
            runCurrent()

            var result: Pair<Boolean, Any?>? = null
            launch {
                manager.sendNodeRequestRequiringWiFi(
                    deviceId = "DEVICE0001",
                    request = GenericNodeRequest(ubyteArrayOf(1u, 2u), NodeMessageType.SESSION_INFO),
                    retriesEnabled = true,
                ) { success, data ->
                    result = success to data
                }
            }
            runCurrent()

            // Trigger a retry -- now two attempts, and two independent callbacks, are in flight.
            advanceTimeBy(1001)
            runCurrent()
            assertEquals(2, sendNodeRequestCallbacks.size)

            val realResponse = GenericNodeResponse(
                payload = ubyteArrayOf(9u),
                success = true,
                requestId = 2u,
                responseId = 2u,
                payloadLength = 1u,
                messageId = NodeMessageType.SESSION_INFO,
            )
            // The second (later) attempt's response arrives and wins -- completes the deferred,
            // but the coroutine hasn't resumed to read responseData yet (no runCurrent() here).
            sendNodeRequestCallbacks[1](true, realResponse)
            // The first (earlier) attempt's own per-transmission timeout fires its stale
            // callback in that same window, before the winning completion has been processed.
            sendNodeRequestCallbacks[0](false, null)

            runCurrent()

            assertEquals(true, result?.first)
            assertEquals(realResponse, result?.second)
        }

    /**
     * Regression test for a crash: a 7-byte serial number reached NodeReadFeatureFlagsRequest,
     * which copies exactly 10 bytes. A serial of the wrong length must skip the WiFi check and be
     * reported once per Node and value, and the Node must not be remembered as non-WiFi, so a later
     * connection with a valid serial retries.
     */
    @Test
    fun `node with a serial number that isn't 10 bytes is skipped, then checked once its serial is valid`() =
        runTest {
            val nodeConnectionFlow = MutableSharedFlow<Set<String>>()
            val deviceManager = mockk<BleManager>(relaxed = true)
            every { deviceManager.nodeConnectionFlow } returns nodeConnectionFlow

            val node = mockk<NodeBleDevice>(relaxed = true)
            every { node.deviceInfoSerialNumber } returnsMany listOf(
                // First two events: the null check, then the 7-byte value.
                "SHORT01", "SHORT01",
                "SHORT01", "SHORT01",
                // Third event: a valid serial.
                "DEVICE0001", "DEVICE0001",
            )
            val (analyticsTracker, reportedMessages) = analyticsTrackerReportingMessages()

            val manager = WiFiNodesManager(
                scope = backgroundScope,
                analyticsTracker = analyticsTracker,
                getNodeDevice = { node },
            )
            manager.subscribeToNodeFlow(deviceManager)
            runCurrent()

            nodeConnectionFlow.emit(setOf("node-1"))
            runCurrent()
            verify(exactly = 0) { node.sendFeatureFlagRequest(any(), any()) }
            // Reported as a non-fatal, with the value, so the cause can be seen in Crashlytics.
            assertEquals(1, reportedMessages.size)
            assertTrue(reportedMessages.single().contains("'SHORT01' is 7 bytes"))

            // Same Node, same bad serial: skipped again, but not reported again.
            nodeConnectionFlow.emit(setOf("node-1"))
            runCurrent()
            verify(exactly = 0) { node.sendFeatureFlagRequest(any(), any()) }
            assertEquals(1, reportedMessages.size)

            nodeConnectionFlow.emit(setOf("node-1"))
            runCurrent()
            verify(exactly = 1) { node.sendFeatureFlagRequest(any(), any()) }
            assertEquals(1, reportedMessages.size)
        }

    /**
     * Regression test for a crash: a connection event for a Node already removed from
     * NetworkManager's devices used to throw NotImplementedError. An unknown ID must be skipped,
     * and the collector must keep handling later events.
     */
    @Test
    fun `unknown node ID is skipped and later connection events are still handled`() =
        runTest {
            val nodeConnectionFlow = MutableSharedFlow<Set<String>>()
            val deviceManager = mockk<BleManager>(relaxed = true)
            every { deviceManager.nodeConnectionFlow } returns nodeConnectionFlow

            val node = mockk<NodeBleDevice>(relaxed = true)
            every { node.deviceInfoSerialNumber } returns "DEVICE0001"
            val (analyticsTracker, reportedMessages) = analyticsTrackerReportingMessages()

            val manager = WiFiNodesManager(
                scope = backgroundScope,
                analyticsTracker = analyticsTracker,
                getNodeDevice = { deviceId -> node.takeIf { deviceId == "known-node" } },
            )
            manager.subscribeToNodeFlow(deviceManager)
            runCurrent()

            nodeConnectionFlow.emit(setOf("removed-node"))
            runCurrent()
            nodeConnectionFlow.emit(setOf("known-node"))
            runCurrent()

            verify(exactly = 1) { node.sendFeatureFlagRequest(any(), any()) }
            // Only the unknown ID is reported as a non-fatal.
            assertEquals(1, reportedMessages.size)
            assertTrue(reportedMessages.single().contains("unknown node removed-node"))
        }

    /**
     * NetworkManager.unlinkDevice unsubscribes a removed device's manager before disconnecting its
     * Nodes, so events that manager emits while finishing must no longer be handled, while other
     * managers' events still are.
     */
    @Test
    fun `after unsubscribeFromNodeFlow only that manager's connection events are ignored`() =
        runTest {
            val removedManagerFlow = MutableSharedFlow<Set<String>>()
            val removedManager = mockk<BleManager>(relaxed = true)
            every { removedManager.nodeConnectionFlow } returns removedManagerFlow
            val otherManagerFlow = MutableSharedFlow<Set<String>>()
            val otherManager = mockk<BleManager>(relaxed = true)
            every { otherManager.nodeConnectionFlow } returns otherManagerFlow

            val node = mockk<NodeBleDevice>(relaxed = true)
            every { node.deviceInfoSerialNumber } returns "DEVICE0001"

            val manager = WiFiNodesManager(
                scope = backgroundScope,
                getNodeDevice = { node },
            )
            manager.subscribeToNodeFlow(removedManager)
            manager.subscribeToNodeFlow(otherManager)
            runCurrent()

            manager.unsubscribeFromNodeFlow(removedManager)
            runCurrent()

            removedManagerFlow.emit(setOf("node-1"))
            runCurrent()
            verify(exactly = 0) { node.sendFeatureFlagRequest(any(), any()) }

            otherManagerFlow.emit(setOf("node-1"))
            runCurrent()
            verify(exactly = 1) { node.sendFeatureFlagRequest(any(), any()) }
        }

    /**
     * NetworkManager.clearDevices calls clear before finishing any manager, so no connection
     * events may be handled afterwards.
     */
    @Test
    fun `after clear no manager's connection events are handled`() =
        runTest {
            val nodeConnectionFlow = MutableSharedFlow<Set<String>>()
            val deviceManager = mockk<BleManager>(relaxed = true)
            every { deviceManager.nodeConnectionFlow } returns nodeConnectionFlow

            val node = mockk<NodeBleDevice>(relaxed = true)
            every { node.deviceInfoSerialNumber } returns "DEVICE0001"

            val manager = WiFiNodesManager(
                scope = backgroundScope,
                getNodeDevice = { node },
            )
            manager.subscribeToNodeFlow(deviceManager)
            runCurrent()

            manager.clear()
            runCurrent()

            nodeConnectionFlow.emit(setOf("node-1"))
            runCurrent()
            verify(exactly = 0) { node.sendFeatureFlagRequest(any(), any()) }
        }

    /**
     * Returns a mock [AnalyticsTracker] and the messages of the non-fatal exceptions reported to
     * it, in order.
     */
    private fun analyticsTrackerReportingMessages(): Pair<AnalyticsTracker, List<String>> {
        val analyticsTracker = mockk<AnalyticsTracker>(relaxed = true)
        val reportedMessages = mutableListOf<String>()
        every { analyticsTracker.trackExceptionEvent(any()) } answers {
            val event = firstArg<ExceptionEvent>()
            reportedMessages.add((event as ExceptionEvent.NonFatalException).exception.message.orEmpty())
        }
        return analyticsTracker to reportedMessages
    }
}
