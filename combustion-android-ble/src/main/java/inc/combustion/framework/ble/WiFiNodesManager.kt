/*
 * Project: Combustion Inc. Android Framework
 * File: WifiNodesManager.kt
 * Author:
 *
 * MIT License
 *
 * Copyright (c) 2025. Combustion Inc.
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
import inc.combustion.framework.LOG_TAG
import inc.combustion.framework.analytics.AnalyticsTracker
import inc.combustion.framework.analytics.ExceptionEvent
import inc.combustion.framework.ble.device.NodeBleDevice
import inc.combustion.framework.ble.uart.meatnet.GenericNodeRequest
import inc.combustion.framework.ble.uart.meatnet.GenericNodeResponse
import inc.combustion.framework.ble.uart.meatnet.NodeReadFeatureFlagsRequest
import inc.combustion.framework.ble.uart.meatnet.NodeReadFeatureFlagsResponse
import inc.combustion.framework.service.utils.StateFlowMutableMap
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.random.nextUInt

internal class WiFiNodesManager(
    private val scope: CoroutineScope,
    private val commandCoordinator: CommandCoordinator = CommandCoordinator(),
    private val analyticsTracker: AnalyticsTracker = AnalyticsTracker.instance,
    /** Returns the Node with this device ID, or null if no known Node has that ID. */
    private val getNodeDevice: (deviceId: String) -> NodeBleDevice?,
) {
    private val connectedWiFiNodes = StateFlowMutableMap<String, NodeBleDevice>()
    private val nonWiFiNodes: MutableSet<String> = mutableSetOf()
    private val nodeToMutexMap: MutableMap<String, Semaphore> = ConcurrentHashMap()

    /** The collector started by [subscribeToNodeFlow] for each device manager. */
    private val nodeFlowJobs: MutableMap<BleManager, Job> = ConcurrentHashMap()

    /**
     * "<device ID>:<serial number>" of each Node already reported for a serial number of the wrong
     * length, so a Node that stays connected is reported once, not on every connection event.
     */
    private val invalidSerialNumbersReported: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Stops handling all device managers' Node connection events and forgets connected Nodes. */
    fun clear() {
        // Removes and cancels each Job, so one added meanwhile is never dropped uncancelled.
        nodeFlowJobs.keys.forEach { unsubscribeFromNodeFlow(it) }
        connectedWiFiNodes.clear()
    }

    val discoveredWiFiNodesFlow: StateFlow<List<String>> by lazy {
        val mutableDiscoveredWiFiNodesFlow = MutableStateFlow<List<String>>(emptyList())
        connectedWiFiNodes.stateFlow.onEach { nodes ->
            mutableDiscoveredWiFiNodesFlow.value = nodes.keys.toList()
        }.launchIn(scope)
        mutableDiscoveredWiFiNodesFlow.asStateFlow()
    }

    private fun getNodeMutex(deviceId: String): Semaphore =
        // computeIfAbsent, not a plain get-then-put: the latter isn't atomic, so two callers
        // racing to create the very first Semaphore for a given deviceId could each end up
        // holding a different instance and never actually serialize against each other.
        nodeToMutexMap.computeIfAbsent(deviceId) { Semaphore(1) }

    /**
     * Sends via [commandCoordinator]. Unlike Engine/Gauge/Probe's `set*` functions, [request] is
     * a generic, consumer-supplied payload with no
     * corresponding [SpecializedDeviceStatus] field to confirm against, so [isConfirmed] is always
     * `false` -- this can only complete via a matching response (see [CommandCoordinator.completeAttempt]),
     * not [CommandCoordinator.confirmCommandStatus].
     *
     * A fresh [GenericNodeRequest] (same payload, a new request ID) is built on every attempt --
     * [request]'s own `requestId` is unused, since callers can only construct one via the public
     * 2-arg constructor, which always sets it to null; reusing that null on every retry would key
     * every attempt to the same [NodeBleDevice] response handler slot, which rejects a repeat wait
     * on the same key while the previous one is still outstanding (see
     * [UartBleDevice.MessageCompletionHandler.wait]).
     *
     * [getNodeMutex] still serializes concurrent calls for the same [deviceId] as before, but now
     * held for the duration of the whole retry cycle rather than a single attempt.
     *
     * [retriesEnabled] defaults to `false` -- unlike Engine/Gauge/Probe's `set*` commands, whose
     * effects the framework authored and knows to be idempotent, [request]'s payload is opaque
     * (see this function's own vendor/custom-message-ID use case). With no way to judge
     * idempotency and no [isConfirmed] signal to stop early on a merely slow (not lost) response,
     * blindly retrying could re-execute an arbitrary command up to five extra times -- the same
     * reasoning `ProbeManager.resetProbe`/`resetFoodSafe` apply to opt out of
     * [commandCoordinator] retries entirely, except here the framework has even less basis to
     * judge, since it can't inspect the payload at all. Callers that know their specific request
     * is safe to retry (e.g. a pure read) can pass `true`.
     *
     * @param retriesEnabled Forwarded to [CommandCoordinator.sendRoutedCommand]; see its KDoc.
     */
    suspend fun sendNodeRequestRequiringWiFi(
        deviceId: String,
        request: GenericNodeRequest,
        retriesEnabled: Boolean = false,
        completionHandler: (Boolean, GenericNodeResponse?) -> Unit,
    ) {
        if (connectedWiFiNodes[deviceId] == null) {
            // Fail fast, matching the pre-CommandCoordinator behavior (see git history): unlike
            // Engine/Gauge/Probe managers, this function was never designed to wait out a
            // reconnection, so retrying via CommandCoordinator's 30s window when nothing is
            // connected right now buys nothing -- it can only ever register an empty key set (see
            // `send` below) -- and just turns an instant failure into a 30s hang for the caller.
            completionHandler(false, null)
            return
        }

        val mutex = getNodeMutex(deviceId)
        mutex.acquire()
        try {
            var responseData: GenericNodeResponse? = null

            val result = commandCoordinator.sendRoutedCommand(
                targetSerialNumber = deviceId,
                send = {
                    val node = connectedWiFiNodes[deviceId]
                    if (node == null) {
                        emptySet()
                    } else {
                        val requestId = Random.nextUInt()
                        val key = CommandAttemptKey.Node(request.messageId, requestId)
                        val freshRequest = GenericNodeRequest(
                            outgoingPayload = request.outgoingPayload,
                            nodeSerialNumber = request.nodeSerialNumber,
                            requestId = requestId,
                            payloadLength = request.payloadLength,
                            messageId = request.messageId,
                        )

                        node.sendNodeRequest(freshRequest) { success, data ->
                            // Assigning only under success, not unconditionally, matters once
                            // retriesEnabled allows more than one attempt: an earlier attempt's
                            // own per-transmission timeout (independent of CommandCoordinator's
                            // bookkeeping -- nothing cancels it once a later attempt wins) can
                            // still fire its callback with (false, null) after a later attempt
                            // already succeeded. Writing responseData only here keeps every write
                            // on the same happens-before edge as completeAttempt -> deferred.complete()
                            // -> the awaiting coroutine, so a losing attempt's stale write can
                            // never race the read below.
                            if (success) {
                                responseData = data as? GenericNodeResponse
                                commandCoordinator.completeAttempt(key, success = true)
                            }
                        }

                        setOf(key)
                    }
                },
                isConfirmed = { false },
                retriesEnabled = retriesEnabled,
            )

            completionHandler(result == CommandResult.SUCCESS, responseData)
        } finally {
            mutex.release()
        }
    }

    /**
     * Checks each Node that [deviceManager] reports as connected for WiFi support, until
     * [unsubscribeFromNodeFlow] or [clear] is called.
     */
    fun subscribeToNodeFlow(deviceManager: BleManager) {
        // Started only once stored, so unsubscribeFromNodeFlow or clear can always cancel it.
        val job = scope.launch(CoroutineName("NodeConnectionFlow"), start = CoroutineStart.LAZY) {
            deviceManager.nodeConnectionFlow
                .collect { deviceIds ->
                    deviceIds.forEach { deviceId ->
                        // Null if the Node was removed from NetworkManager's devices before this
                        // event was handled. NetworkManager unsubscribes before removing devices,
                        // so this is unexpected and reported.
                        val node = getNodeDevice(deviceId)
                        if (node == null) {
                            val message = "Skipping WiFi check for unknown node $deviceId"
                            Log.w(LOG_TAG, message)
                            reportNonFatal(IllegalStateException(message))
                            return@forEach
                        }
                        updateConnectedWiFiNodes(node)
                    }
                }
        }
        nodeFlowJobs.put(deviceManager, job)?.cancel()
        job.start()
    }

    /**
     * Stops handling [deviceManager]'s Node connection events. Call before finishing and removing
     * it, so events it emits while finishing aren't handled after its Nodes are gone.
     */
    fun unsubscribeFromNodeFlow(deviceManager: BleManager) {
        nodeFlowJobs.remove(deviceManager)?.cancel()
    }

    fun discoveredWiFiNodes(): List<String> = discoveredWiFiNodesFlow.value

    /**
     * Reports [exception] to the app as a non-fatal (Crashlytics in the app). Callers create the
     * exception themselves, so its stack trace starts at the call site and Crashlytics keeps the
     * different causes apart.
     */
    private fun reportNonFatal(exception: Exception) {
        analyticsTracker.trackExceptionEvent(ExceptionEvent.NonFatalException(exception))
    }

    private suspend fun updateConnectedWiFiNodes(node: NodeBleDevice) {
        if (node.deviceInfoSerialNumber == null) {
            node.readSerialNumber()
        }
        node.deviceInfoSerialNumber?.let {
            // The Get Feature Flags payload is exactly the Node's serial number, so a serial of any
            // other length can't be sent. Skip without adding the Node to nonWiFiNodes, so the
            // next connection reads the serial again and retries.
            val serialLength = it.toByteArray().size
            if (serialLength != NodeReadFeatureFlagsRequest.PAYLOAD_LENGTH.toInt()) {
                // The value is included because it shows where it came from, e.g. a hardware
                // revision such as "v1.0-A1" points to a mixed-up Device Information read.
                val message = "Skipping WiFi check for node ${node.id}: serial number '$it' is " +
                    "$serialLength bytes, expected ${NodeReadFeatureFlagsRequest.PAYLOAD_LENGTH}"
                Log.w(LOG_TAG, message)
                if (invalidSerialNumbersReported.add("${node.id}:$it")) {
                    reportNonFatal(IllegalStateException(message))
                }
                return
            }
            if (!connectedWiFiNodes.containsKey(it) && !nonWiFiNodes.contains(it)) {
                node.sendFeatureFlagRequest(Random.nextUInt()) { success: Boolean, data: Any? ->
                    if (success) {
                        val featureFlags =
                            data as NodeReadFeatureFlagsResponse
                        if (featureFlags.wifi) {
                            Log.d(
                                LOG_TAG,
                                "Node $it supports WiFi feature flag: add to connectedWiFiNodes",
                            )
                            connectedWiFiNodes[it] = node
                            UUID.randomUUID().toString().let { key ->
                                node.observeDisconnected(key) {
                                    Log.d(
                                        LOG_TAG,
                                        "Node $it disconnected: remove from connectedWiFiNodes",
                                    )
                                    connectedWiFiNodes.remove(it)
                                    node.removeDisconnectedObserver(key)
                                }
                            }
                        } else {
                            Log.d(LOG_TAG, "Node doesn't support WiFi feature flag: $it")
                            nonWiFiNodes.add(it)
                        }
                    }
                }
            }
        }
    }
}