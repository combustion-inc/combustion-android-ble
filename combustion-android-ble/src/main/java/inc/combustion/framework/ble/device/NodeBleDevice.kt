package inc.combustion.framework.ble.device

import android.bluetooth.BluetoothAdapter
import android.util.Log
import inc.combustion.framework.LOG_TAG
import inc.combustion.framework.ble.EngineStatus
import inc.combustion.framework.ble.GaugeStatus
import inc.combustion.framework.ble.NetworkManager
import inc.combustion.framework.ble.device.UartCapableProbe.Companion.MEATNET_MESSAGE_RESPONSE_TIMEOUT_MS
import inc.combustion.framework.ble.scanning.DeviceAdvertisingData
import inc.combustion.framework.ble.uart.meatnet.*
import inc.combustion.framework.service.*
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class NodeBleDevice(
    mac: String,
    scope: CoroutineScope,
    nodeAdvertisingData: DeviceAdvertisingData,
    adapter: BluetoothAdapter,
    private val uart: UartBleDevice = UartBleDevice(mac, nodeAdvertisingData, scope, adapter),
    private val observeGaugeStatusCallback: suspend (String, GaugeStatus) -> Unit,
    private val observeEngineStatusCallback: suspend (String, EngineStatus) -> Unit,
    private val observeSilenceAlarmsCallback: suspend (SilenceAlarmsRequest) -> Unit,
    private val observeHeartbeatCallback: suspend (NodeHeartbeatRequest) -> Unit = {},
) : UartCapableDevice {

    override val id: DeviceID
        get() = uart.id

    private val genericRequestHandler = UartBleDevice.MessageCompletionHandler()
    private val readFeatureFlagsRequest = UartBleDevice.MessageCompletionHandler()
    private val setGaugeHighLowAlarmStatusHandler = UartBleDevice.MessageCompletionHandler()
    private val setGaugeIdHandler = UartBleDevice.MessageCompletionHandler()
    private val silenceAlarmsHandler = UartBleDevice.MessageCompletionHandler()
    private val setEngineTemperatureSetPointHandler = UartBleDevice.MessageCompletionHandler()
    private val setEngineControlDeviceHandler = UartBleDevice.MessageCompletionHandler()

    // Shared by every linking request (0x73-0x7B); responses are matched by request ID.
    private val linkingHandler = UartBleDevice.MessageCompletionHandler()

    companion object {
        const val NODE_MESSAGE_RESPONSE_TIMEOUT_MS = 120000L
    }

    override val isSimulated: Boolean = false
    override val isRepeater: Boolean = true

    override val rssi: Int
        get() {
            return uart.rssi
        }
    override val connectionState: DeviceConnectionState
        get() {
            return uart.connectionState
        }
    override val isConnected: Boolean
        get() {
            return uart.isConnected.get()
        }
    override val isDisconnected: Boolean
        get() {
            return uart.isDisconnected.get()
        }
    override val isInRange: Boolean
        get() {
            return uart.isInRange.get()
        }
    override val isConnectable: Boolean
        get() {
            return uart.isConnectable.get()
        }

    val deviceInfoSerialNumber: String?
        get() {
            return uart.serialNumber
        }

    val deviceInfoFirmwareVersion: FirmwareVersion?
        get() = uart.firmwareVersion

    val deviceInfoHardwareRevision: String?
        get() = uart.hardwareRevision

    val deviceInfoModelInformation: ModelInformation?
        get() = uart.modelInformation

    /** See [DeviceInformationBleDevice.isConnectionHeld]. */
    var isConnectionHeld: Boolean
        get() = uart.isConnectionHeld
        set(value) {
            uart.isConnectionHeld = value
        }

    // Both used from this Node's UART coroutine and from other coroutines.
    private val disconnectedCallbacks = ConcurrentHashMap<String, () -> Unit>()

    private val logResponseCallbackForSerialNumber =
        ConcurrentHashMap<String, suspend (NodeReadGaugeLogsResponse) -> Unit>()

    override var isInDfuMode: Boolean
        get() = uart.isInDfuMode
        set(value) {
            uart.isInDfuMode = value
        }

    /**
     * Representation of hybrid device's specialized abilities, device such as [GaugeBleDevice]
     *
     * Set by [NetworkManager], read by this Node's UART coroutine for every message.
     */
    @Volatile
    var hybridDeviceChild: NodeHybridDevice? = null
        private set

    init {
        processUartMessages()
        processConnectionState()
    }

    fun createAndAssignNodeHybridDevice(create: (NodeBleDevice) -> NodeHybridDevice) {
        this.hybridDeviceChild = create(this)
    }

    fun clearNodeHybridDevice() {
        this.hybridDeviceChild = null
    }

    fun sendNodeRequest(request: GenericNodeRequest, callback: ((Boolean, Any?) -> Unit)?) {
        val nodeRequest = request.toNodeRequest()
        genericRequestHandler.wait(
            uart.scope,
            NODE_MESSAGE_RESPONSE_TIMEOUT_MS,
            nodeRequest.requestId,
            callback,
        )
        sendUartRequest(nodeRequest)
    }

    fun sendFeatureFlagRequest(reqId: UInt?, callback: ((Boolean, Any?) -> Unit)?) {
        val nodeSerialNumber = deviceInfoSerialNumber ?: return
        readFeatureFlagsRequest.wait(uart.scope, NODE_MESSAGE_RESPONSE_TIMEOUT_MS, reqId, callback)
        sendUartRequest(NodeReadFeatureFlagsRequest(nodeSerialNumber, reqId))
    }

    fun sendSetGaugeHighLowAlarmStatus(
        serialNumber: String,
        highLowAlarmStatus: HighLowAlarmStatus,
        reqId: UInt?,
        callback: ((Boolean, Any?) -> Unit)?,
    ) {
        setGaugeHighLowAlarmStatusHandler.wait(
            uart.scope,
            MEATNET_MESSAGE_RESPONSE_TIMEOUT_MS,
            reqId,
            callback,
        )
        sendUartRequest(NodeSetGaugeHighLowAlarmRequest(serialNumber, highLowAlarmStatus, reqId))
    }

    fun sendSetGaugeID(
        serialNumber: String,
        gaugeId: GaugeID,
        reqId: UInt?,
        callback: ((Boolean, Any?) -> Unit)?,
    ) {
        setGaugeIdHandler.wait(
            uart.scope,
            MEATNET_MESSAGE_RESPONSE_TIMEOUT_MS,
            reqId,
            callback,
        )
        sendUartRequest(NodeSetGaugeIDRequest(serialNumber, gaugeId, reqId))
    }

    fun sendGaugeLogRequest(
        serialNumber: String,
        minSequence: UInt,
        maxSequence: UInt,
        reqId: UInt?,
        callback: suspend (NodeReadGaugeLogsResponse) -> Unit,
    ) {
        logResponseCallbackForSerialNumber[serialNumber] = callback
        sendUartRequest(NodeReadGaugeLogsRequest(serialNumber, minSequence, maxSequence, reqId))
    }

    fun silenceAllAlarms(
        reqId: UInt,
        callback: ((Boolean, Any?) -> Unit)?,
    ) {
        silenceAlarms(
            global = true,
            productType = CombustionProductType.UNKNOWN,
            serialNumber = null,
            reqId = reqId,
            callback = callback,
        )
    }

    private fun silenceAlarms(
        global: Boolean,
        productType: CombustionProductType,
        serialNumber: String?,
        reqId: UInt,
        callback: ((Boolean, Any?) -> Unit)?,
    ) {
        silenceAlarmsHandler.wait(
            uart.scope,
            MEATNET_MESSAGE_RESPONSE_TIMEOUT_MS,
            reqId,
            callback,
        )
        sendUartRequest(
            NodeSilenceAlarmsRequest(
                serialNumber = serialNumber,
                global = global,
                productType = productType,
                reqId
            )
        )
    }

    fun sendSetEngineTemperatureSetPoint(
        serialNumber: String,
        temperature: SensorTemperature,
        reqId: UInt?,
        callback: ((Boolean, Any?) -> Unit)?,
    ) {
        setEngineTemperatureSetPointHandler.wait(
            uart.scope,
            MEATNET_MESSAGE_RESPONSE_TIMEOUT_MS,
            reqId,
            callback,
        )
        sendUartRequest(NodeSetEngineTemperatureSetPointRequest(serialNumber, temperature, reqId))
    }

    fun sendSetEngineControlDevice(
        serialNumber: String,
        controlDeviceType: CombustionProductType,
        controlSerialNumber: String,
        reqId: UInt?,
        callback: ((Boolean, Any?) -> Unit)?,
    ) {
        setEngineControlDeviceHandler.wait(
            uart.scope,
            MEATNET_MESSAGE_RESPONSE_TIMEOUT_MS,
            reqId,
            callback,
        )
        sendUartRequest(
            NodeSetEngineControlDeviceRequest(
                serialNumber,
                controlDeviceType,
                controlSerialNumber,
                reqId,
            )
        )
    }

    /**
     * Sends a linking request (0x73-0x7A) to this Node. [callback] gets the matching
     * [NodeLinkingResponse] on a response, or `(false, null)` if none arrives in time. The wait
     * is keyed by [request]'s own request ID, so several linking requests can be pending at once.
     */
    fun sendLinkingRequest(request: NodeRequest, callback: ((Boolean, Any?) -> Unit)?) {
        linkingHandler.wait(
            uart.scope,
            MEATNET_MESSAGE_RESPONSE_TIMEOUT_MS,
            request.requestId,
            callback,
        )
        sendUartRequest(request)
    }

    /** Stops waiting for the response to the linking request [requestId], without calling back. */
    fun cancelLinkingRequest(requestId: UInt) {
        linkingHandler.cancel(requestId)
    }

    override fun connect() {
        uart.connect()
    }

    override fun disconnect() {
        uart.disconnect()
    }

    fun getDevice() = uart

    fun observeDisconnected(key: String = UUID.randomUUID().toString(), callback: () -> Unit) {
        disconnectedCallbacks[key] = callback
    }

    fun removeDisconnectedObserver(key: String) {
        disconnectedCallbacks.remove(key)
    }

    private fun processConnectionState() {
        uart.observeConnectionState { newConnectionState ->
            if (newConnectionState == DeviceConnectionState.DISCONNECTED) {
                disconnectedCallbacks.toMap().forEach { entry ->
                    entry.value.invoke()
                }
            }
        }
    }

    private fun sendUartRequest(request: NodeRequest) {
        uart.scope.launch(Dispatchers.IO) {
            if (DebugSettings.DEBUG_LOG_BLE_UART_IO) {
                val packet = request.data.joinToString("") {
                    it.toString(16).padStart(2, '0').uppercase()
                }
                Log.d(LOG_TAG, "UART-TX: $packet")
            }
            uart.writeUartCharacteristic(request.sData)
        }
    }

    private fun observeUartMessages(callback: (suspend (messages: List<NodeUARTMessage>) -> Unit)) {
        uart.jobManager.addJob(
            key = uart.serialNumber,
            job = uart.scope.launch(CoroutineName("UartResponseObserver")) {
                uart.observeUartCharacteristic { data ->
                    callback.invoke(NodeUARTMessage.fromData(data.toUByteArray()))
                }
            }
        )
    }

    private fun processUartMessages() {
        observeUartMessages { messages ->
            messages.forEach { message ->
                when {
                    message is NodeReadFeatureFlagsResponse -> {
                        readFeatureFlagsRequest.handled(message.success, message, message.requestId)
                    }

                    message is GenericNodeResponse -> {
                        val handled = genericRequestHandler.handled(
                            message.success,
                            message,
                            message.requestId,
                        )
                        // If the response wasn't handled then pass it up to the NetworkManager, allows us to handle asynchronous response messages
                        if (!handled) {
                            Log.w(
                                LOG_TAG,
                                "NodeBLEDevice: GenericNodeResponse not handled; Passing on to the NetworkManager GenericNodeMessageFlow: $message",
                            )
                            NetworkManager.flowHolder.mutableGenericNodeMessageFlow.emit(message)
                        }
                    }

                    message is GenericNodeRequest -> {
                        // Publish the request to the flow so it can be handled by the user.
                        NetworkManager.flowHolder.mutableGenericNodeMessageFlow.emit(message)
                    }

                    message is NodeSetGaugeHighLowAlarmResponse -> {
                        setGaugeHighLowAlarmStatusHandler.handled(
                            message.success,
                            null,
                            message.requestId
                        )
                    }

                    message is NodeSetGaugeIDResponse -> {
                        setGaugeIdHandler.handled(
                            message.success,
                            null,
                            message.requestId
                        )
                    }

                    message is NodeReadGaugeLogsResponse -> {
                        handleGaugeLogResponse(message)
                    }

                    message is NodeSilenceAlarmsResponse -> {
                        silenceAlarmsHandler.handled(
                            message.success,
                            null,
                            message.requestId
                        )
                    }

                    message is NodeGaugeStatusRequest -> {
                        message.serialNumber?.let { serialNumber ->
                            observeGaugeStatusCallback(serialNumber, message.gaugeStatus)
                        }
                    }

                    message is NodeEngineStatusRequest -> {
                        message.serialNumber?.let { serialNumber ->
                            observeEngineStatusCallback(serialNumber, message.engineStatus)
                        }
                    }

                    message is NodeSilenceAlarmsRequest -> {
                        when (message.global) {
                            true -> SilenceAlarmsRequest.All(message.requestId)
                            else -> message.serialNumber?.let {
                                SilenceAlarmsRequest.Device(
                                    serialNumber = it,
                                    id = message.requestId,
                                )
                            }
                        }?.let {
                            observeSilenceAlarmsCallback(it)
                        }
                    }

                    message is NodeSetEngineTemperatureSetPointResponse -> {
                        setEngineTemperatureSetPointHandler.handled(
                            message.success,
                            null,
                            message.requestId
                        )
                    }

                    message is NodeSetEngineControlDeviceResponse -> {
                        setEngineControlDeviceHandler.handled(
                            message.success,
                            null,
                            message.requestId
                        )
                    }

                    message is NodeLinkingResponse -> {
                        linkingHandler.handled(message.success, message, message.requestId)
                    }

                    // Checked before the hybrid child, which a gauge's or engine's own heartbeat
                    // would otherwise match by serial number.
                    message is NodeHeartbeatRequest -> {
                        observeHeartbeatCallback(message)
                    }

                    message is NodeIncomingLinkingRequest -> {
                        // Node-to-Node linking traffic; nothing for the phone to do.
                    }

                    (message is NodeRequest) && (message.serialNumber == hybridDeviceChild?.serialNumber) -> {
                        hybridDeviceChild?.processNodeRequest(message)
                    }

                    (message is NodeResponse) && (message is TargetedNodeResponse) && (message.serialNumber == hybridDeviceChild?.serialNumber) -> {
                        hybridDeviceChild?.processNodeResponse(message)
                    }

                    else -> {
                        // drop the message
                        //Log.w(LOG_TAG, "NodeBLEDevice: Unhandled response: $response")
                    }
                }
            }
        }
    }

    private suspend fun handleGaugeLogResponse(message: NodeReadGaugeLogsResponse) {
        // Send log response to matching callback
        logResponseCallbackForSerialNumber[message.serialNumber]?.invoke(message)
    }

    // Read the serial number from the device
    suspend fun readSerialNumber() {
        uart.readSerialNumber()
    }

    // Read the model information, which tells a Display from a Booster
    suspend fun readModelInformation() {
        uart.readModelInformation()
    }
}