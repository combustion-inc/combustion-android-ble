/*
 * Project: Combustion Inc. Android Framework
 * File: NetworkManager.kt
 * Author: https://github.com/miwright2
 *
 * MIT License
 *
 * Copyright (c) 2023. Combustion Inc.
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

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.Build
import android.util.Log
import inc.combustion.framework.LOG_TAG
import inc.combustion.framework.ble.device.*
import inc.combustion.framework.ble.scanning.*
import inc.combustion.framework.ble.uart.meatnet.GenericNodeRequest
import inc.combustion.framework.ble.uart.meatnet.GenericNodeResponse
import inc.combustion.framework.ble.uart.meatnet.NodeUARTMessage
import inc.combustion.framework.log.LogManager
import inc.combustion.framework.service.*
import inc.combustion.framework.service.CombustionProductType.ENGINE
import inc.combustion.framework.service.CombustionProductType.GAUGE
import inc.combustion.framework.service.CombustionProductType.NODE
import inc.combustion.framework.service.CombustionProductType.PROBE
import inc.combustion.framework.service.utils.ConcurrentSnapshotMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.random.nextUInt

private val SPECIALIZED_DEVICES = setOf(PROBE, GAUGE, ENGINE)

private val SUPPORTED_ADVERTISING_PRODUCTS = setOf(
    PROBE,
    NODE,
    GAUGE,
    ENGINE,
)

internal class NetworkManager(
    private val scope: CoroutineScope,
    private val context: Context, // Application context
    private val adapter: BluetoothAdapter,
    private val settings: DeviceManager.Settings,
) {
    private sealed class DeviceHolder {
        data class ProbeHolder(val probe: ProbeBleDevice) : DeviceHolder()
        data class RepeaterHolder(val repeater: NodeBleDevice) : DeviceHolder()
    }

    private sealed class LinkHolder {
        data class ProbeHolder(val probe: ProbeBleDevice) : LinkHolder()
        data class RepeatedProbeHolder(val repeatedProbe: RepeatedProbeBleDevice) : LinkHolder()
    }

    internal data class FlowHolder(
        val mutableDiscoveredDevicesFlow: MutableSharedFlow<DeviceDiscoveryEvent>,
        val mutableNetworkState: MutableStateFlow<NetworkState>,
        val mutableFirmwareUpdateState: MutableStateFlow<FirmwareState>,
        val mutableDeviceInProximityFlow: MutableSharedFlow<DeviceInProximityEvent>,
        val mutableGenericNodeMessageFlow: MutableSharedFlow<NodeUARTMessage>,
    )

    companion object {
        private const val FLOW_CONFIG_NO_REPLAY = 0
        private const val FLOW_CONFIG_REPLAY = 5
        private const val FLOW_CONFIG_BUFFER = FLOW_CONFIG_REPLAY * 2

        // when a repeater doesn't have connections, it uses the following serial number in its advertising data.
        internal const val REPEATER_NO_PROBES_SERIAL_NUMBER = "0"

        private lateinit var INSTANCE: NetworkManager
        private val initialized = AtomicBoolean(false)

        internal var flowHolder = FlowHolder(
            mutableDiscoveredDevicesFlow = MutableSharedFlow(
                FLOW_CONFIG_REPLAY, FLOW_CONFIG_BUFFER, BufferOverflow.SUSPEND
            ),
            mutableNetworkState = MutableStateFlow(NetworkState()),
            mutableFirmwareUpdateState = MutableStateFlow(FirmwareState(listOf())),
            mutableDeviceInProximityFlow = MutableSharedFlow(
                FLOW_CONFIG_REPLAY, FLOW_CONFIG_BUFFER, BufferOverflow.SUSPEND
            ),
            mutableGenericNodeMessageFlow = MutableSharedFlow(
                FLOW_CONFIG_NO_REPLAY, FLOW_CONFIG_BUFFER, BufferOverflow.DROP_OLDEST
            ),
        )

        fun initialize(
            scope: CoroutineScope,
            context: Context, // Application context
            adapter: BluetoothAdapter,
            settings: DeviceManager.Settings,
        ) {
            val shouldRecreate = if (!initialized.get()) {
                true
            } else {
                // INSTANCE is guaranteed safe to access here
                (INSTANCE.adapter != adapter) || (INSTANCE.settings != settings)
            }

            if (shouldRecreate) {
                if (initialized.get()) {
                    // Only call finish() if an old instance exists
                    INSTANCE.finish()
                }

                INSTANCE = NetworkManager(scope, context, adapter, settings)
                _instanceFlow.value = INSTANCE
                initialized.set(true)
            }

            // Always initialize the active instance
            INSTANCE.start()
        }

        val instance: NetworkManager
            get() {
                if (!initialized.get()) {
                    throw IllegalStateException("NetworkManager has not been initialized")
                }

                return INSTANCE
            }

        private val _instanceFlow = MutableStateFlow<NetworkManager?>(null)
        val instanceFlow: StateFlow<NetworkManager?> = _instanceFlow.asStateFlow()

        val discoveredDevicesFlow: SharedFlow<DeviceDiscoveryEvent>
            get() {
                return flowHolder.mutableDiscoveredDevicesFlow.asSharedFlow()
            }

        val networkStateFlow: StateFlow<NetworkState>
            get() {
                return flowHolder.mutableNetworkState.asStateFlow()
            }

        val firmwareUpdateStateFlow: StateFlow<FirmwareState>
            get() {
                return flowHolder.mutableFirmwareUpdateState.asStateFlow()
            }

        val deviceProximityFlow: SharedFlow<DeviceInProximityEvent>
            get() {
                return flowHolder.mutableDeviceInProximityFlow.asSharedFlow()
            }

        val genericNodeMessageFlow: SharedFlow<NodeUARTMessage>
            get() {
                return flowHolder.mutableGenericNodeMessageFlow.asSharedFlow()
            }
    }

    private val jobManager = JobManager()
    private val devices = ConcurrentSnapshotMap<DeviceID, DeviceHolder>()
    private val meatNetLinks = ConcurrentSnapshotMap<LinkID, LinkHolder>()
    private val probeManagers = ConcurrentSnapshotMap<String, ProbeManager>()
    private val gaugeManagers = ConcurrentSnapshotMap<String, GaugeManager>()
    private val engineManagers = ConcurrentSnapshotMap<String, EngineManager>()
    private val deviceInformationDevices =
        ConcurrentSnapshotMap<DeviceID, DeviceInformationBleDevice>()
    private var proximityDevices = ConcurrentSnapshotMap<String, ProximityDevice>()
    private val wifiNodesManager = WiFiNodesManager(
        scope = scope,
        // Null for a probe, or for a Node already removed from devices (unlinkDevice,
        // clearDevices) by the time its connection event is handled.
        getNodeDevice = { deviceId ->
            (devices[deviceId] as? DeviceHolder.RepeaterHolder)?.repeater
        },
    )
    private val nodeLinkingManager = NodeLinkingManager(
        scope = scope,
        findConnectedNode = { serialNumber -> connectedNode(serialNumber) },
        hasLinkingTables = { serialNumber -> nodeConnectionManager.hasLinkingTables(serialNumber) },
    )
    private val nodeConnectionManager = NodeConnectionManager(
        scope = scope,
        nodeDevice = { id -> (devices[id] as? DeviceHolder.RepeaterHolder)?.repeater },
        createNodeDevice = { advertisement ->
            trackProbeAdvertisingDeviceIfNew(advertisement.id, advertisement)
            (devices[advertisement.id] as DeviceHolder.RepeaterHolder).repeater
        },
        isNeededByFramework = { id -> isNodeNeededByFramework(id) },
    )

    private val probeIdManager = DeviceIdManager<ProbeID, Probe>(
        logTag = "ProbeIdManager",
        allIds = ProbeID.entries,
        extractId = { it.id },
        // Probe serial numbers are always hex-encoded numbers -- see NodeSetProbeIDRequest --
        // so a higher numeric value wins. Null if either can't be parsed as one, matching the
        // pre-generic behavior of aborting rather than guessing.
        serialNumberWinsOver = { candidate, other ->
            val candidateNumeric = candidate.toLongOrNull(16)
            val otherNumeric = other.toLongOrNull(16)
            if (candidateNumeric == null || otherNumeric == null) null
            else candidateNumeric > otherNumeric
        },
        setId = ::setProbeID,
        scope = scope,
    )
    private val setProbeIdLock = Mutex()

    private val gaugeIdManager = DeviceIdManager<GaugeID, Gauge>(
        logTag = "GaugeIdManager",
        allIds = GaugeID.entries,
        // Only a gauge's *known* ID (one of the 8 this enum models) ever competes for a slot --
        // see Gauge.knownId's KDoc -- so a gauge reporting an ID this manager doesn't recognize
        // simply never enters conflict tracking.
        extractId = { it.knownId },
        // Gauge serial numbers are arbitrary UTF-8 strings (see NodeSetGaugeIDRequest), not
        // hex-encoded numbers like a probe's, so there's no numeric parse to fail -- plain
        // lexicographic order always ranks the two.
        serialNumberWinsOver = { candidate, other -> candidate > other },
        setId = ::setGaugeID,
        scope = scope,
    )
    private val setGaugeIdLock = Mutex()

    var deviceAllowlist: Set<String>? = settings.probeAllowlist
        private set

    internal val bluetoothAdapterStateIntentFilter =
        IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)

    internal val bluetoothAdapterStateReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent) {
            val action = intent.action
            if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(
                    BluetoothAdapter.EXTRA_STATE,
                    BluetoothAdapter.ERROR,
                )
                when (state) {
                    BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_ON -> {
                        flowHolder.mutableNetworkState.value =
                            flowHolder.mutableNetworkState.value.copy(bluetoothAvailability = computeBluetoothAvailability())
                    }

                    else -> {}
                }
            }
        }
    }

    private val locationStateIntentFilter =
        IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION)

    @Volatile
    private var lastLocationEnabled: Boolean = locationServiceEnabled

    private val locationStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!locationServiceRequiredForBluetooth) return
            if (intent?.action != LocationManager.PROVIDERS_CHANGED_ACTION) return

            val nowEnabled = locationServiceEnabled
            val wasEnabled = lastLocationEnabled
            lastLocationEnabled = nowEnabled
            if (nowEnabled == wasEnabled) return

            flowHolder.mutableNetworkState.value = flowHolder.mutableNetworkState.value.copy(
                bluetoothAvailability = computeBluetoothAvailability()
            )
        }
    }

    // map tracking the firmware of devices
    private val firmwareStateOfNetwork = ConcurrentSnapshotMap<DeviceID, FirmwareState.Node>()

    internal val bluetoothAdapterEnabled: Boolean
        get() {
            return adapter.isEnabled
        }

    private val locationServiceRequiredForBluetooth: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S

    private val locationServiceEnabled: Boolean
        get() {
            if (!locationServiceRequiredForBluetooth) return true

            val locationManager =
                context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

            return locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }

    internal val deviceDiscoveryModeEnabled: Boolean
        get() = networkStateFlow.value.scanningPurpose == ScanningPurpose.DeviceDiscovery

    private var modeOnDfuCompletion: ScanningPurpose =
        ScanningPurpose.Idle

    internal val dfuModeEnabled: Boolean
        get() = networkStateFlow.value.scanningPurpose == ScanningPurpose.Dfu

    private val fastScanScheduler = FastScanScheduler(
        scope = scope,
        restartScan = { DeviceScanner.restart(scope) },
        isRestartAllowed = { !dfuModeEnabled },
    )

    internal fun setFastScanning(enabled: Boolean) {
        fastScanScheduler.setEnabled(enabled)
    }

    internal val discoveredProbes: List<String>
        get() {
            return probeManagers.snapshotKeys().toList()
        }

    internal val discoveredGauges: List<String>
        get() {
            return gaugeManagers.snapshotKeys().toList()
        }

    internal val discoveredEngines: List<String>
        get() {
            return engineManagers.snapshotKeys().toList()
        }

    internal val discoveredSpecializedDevices: List<String>
        get() {
            return discoveredProbes + discoveredGauges
        }

    internal val discoveredWiFiNodes: List<String>
        get() {
            return wifiNodesManager.discoveredWiFiNodes()
        }

    internal val discoveredWiFiNodesFlow: StateFlow<List<String>>
        get() = wifiNodesManager.discoveredWiFiNodesFlow

    private val _silenceAlarmsRequestFlow =
        MutableSharedFlow<SilenceAlarmsRequest>(
            extraBufferCapacity = 5,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    val silenceAlarmsRequestFlow: SharedFlow<SilenceAlarmsRequest>
        get() = _silenceAlarmsRequestFlow.asSharedFlow()

    val availableProbeIDs: Flow<List<ProbeID>> = probeIdManager.availableIds
    val availableGaugeIDs: Flow<List<GaugeID>> = gaugeIdManager.availableIds

    init {
        require(context.applicationContext === context) {
            "NetworkManager must be given application context"
        }
    }

    private fun computeBluetoothAvailability(): BluetoothAvailability =
        BluetoothAvailability.computeBluetoothAvailability(
            bluetoothAdapterEnabled = bluetoothAdapterEnabled,
            locationServiceRequiredForBluetooth = locationServiceRequiredForBluetooth,
            locationServiceEnabled = locationServiceEnabled,
        )

    fun setDeviceAllowlist(allowlist: Set<String>?) {
        // Make sure that the new allowlist is set before we get another advertisement sneak in and
        // try to kick off a connection to a probe that is no longer in the allowlist.
        deviceAllowlist = allowlist

        Log.i(LOG_TAG, "Setting the probe allowlist to $deviceAllowlist")

        // If the allowlist is null, we don't want to remove any probes.
        if (allowlist == null) {
            return
        }

        // We want to remove probes that are in the discoveredProbes list but not the allowlist.
        discoveredSpecializedDevices.filterNot {
            allowlist.contains(it)
        }.forEach { serialNumber ->
            unlinkDevice(serialNumber)
        }
    }

    /**
     * Start interpreting DeviceScanner's scanned advertisements to for devices. e.g. finding devices.
     */
    fun enableDeviceDiscovery(): Boolean {
        switchScanningPurpose(ScanningPurpose.DeviceDiscovery)
        return deviceDiscoveryModeEnabled
    }

    /**
     * Stops interpreting DeviceScanner's scanned advertisements for devices.
     * NB, doesn't stop the actual scanning since needed for DFU
     */
    fun disableDeviceDiscovery(): Boolean {
        if (networkStateFlow.value.scanningPurpose == ScanningPurpose.DeviceDiscovery) {
            switchScanningPurpose(ScanningPurpose.Idle)
        }
        modeOnDfuCompletion = ScanningPurpose.Idle
        return deviceDiscoveryModeEnabled
    }

    private fun switchScanningPurpose(mode: ScanningPurpose) {
        flowHolder.mutableNetworkState.value =
            flowHolder.mutableNetworkState.value.copy(scanningPurpose = mode)
    }

    fun startDfuMode() {
        if (dfuModeEnabled) return
        modeOnDfuCompletion = networkStateFlow.value.scanningPurpose

        // if MeatNet is managing network, then stop returning probe scan results
        switchScanningPurpose(ScanningPurpose.Dfu)

        // DFU disconnects everything, including Nodes the app asked to stay connected to; their
        // holds resume when DFU mode ends
        nodeConnectionManager.pauseHolds()

        // disconnect everything at this level
        devices.forEach { (_, device) ->
            when (device) {
                is DeviceHolder.ProbeHolder -> {
                    device.probe.isInDfuMode = true
                    device.probe.disconnect()
                }

                is DeviceHolder.RepeaterHolder -> {
                    device.repeater.isInDfuMode = true
                    device.repeater.disconnect()
                }
            }
        }
    }

    fun stopDfuMode() {
        if (!dfuModeEnabled) return

        // take all of the devices out of DFU mode.  we will automatically reconnect to
        // them as they are discovered during scanning
        devices.forEach { (_, device) ->
            when (device) {
                is DeviceHolder.ProbeHolder -> {
                    device.probe.isInDfuMode = false
                }

                is DeviceHolder.RepeaterHolder -> {
                    device.repeater.isInDfuMode = false
                }
            }
        }

        // Before scanning resumes, so the first advertisements handled can reconnect held Nodes.
        nodeConnectionManager.resumeHolds()

        switchScanningPurpose(modeOnDfuCompletion)
    }

    fun addSimulatedProbe(serialNumber: String? = null, completionHandler: (String) -> Unit = {}) {
        val probe = SimulatedProbeBleDevice(
            serialNumber = serialNumber ?: SimulatedBleDeviceValues.randomSerialNumber(),
            scope = scope,
        )
        val manager = ProbeManager(
            serialNumber = probe.serialNumber,
            scope = scope,
            settings = settings,
            dfuDisconnectedNodeCallback = { }
        )

        probeManagers[manager.serialNumber] = manager
        LogManager.instance.manageProbe(scope, manager)

        manager.addSimulatedProbe(probe)

        scope.launch {
            flowHolder.mutableDiscoveredDevicesFlow.emit(
                DeviceDiscoveryEvent.ProbeDiscovered(probe.serialNumber)
            )
            updateDeviceProximity(
                serialNumber = probe.serialNumber,
                productType = PROBE,
                rssi = probe.rssi,
            )
            completionHandler(probe.serialNumber)
        }
    }

    fun addSimulatedGauge(serialNumber: String? = null, completionHandler: (String) -> Unit = {}) {
        val gauge = SimulatedGaugeBleDevice(
            serialNumber = serialNumber ?: SimulatedBleDeviceValues.randomSerialNumber(),
            scope = scope,
        )
        val manager = GaugeManager(
            mac = gauge.mac,
            serialNumber = gauge.serialNumber,
            scope = scope,
            settings = settings,
            dfuDisconnectedNodeCallback = { },
        )

        gaugeManagers[manager.serialNumber] = manager
        LogManager.instance.manageGauge(scope, manager)

        manager.addSimulatedGauge(gauge)

        scope.launch {
            flowHolder.mutableDiscoveredDevicesFlow.emit(
                DeviceDiscoveryEvent.GaugeDiscovered(gauge.serialNumber)
            )
            updateDeviceProximity(
                serialNumber = gauge.serialNumber,
                productType = GAUGE,
                rssi = gauge.rssi,
            )
            completionHandler(gauge.serialNumber)
        }
    }

    fun addSimulatedEngine(
        serialNumber: String? = null,
        appMode: Boolean = true,
        completionHandler: (String) -> Unit = {},
    ) {
        val engine = SimulatedEngineBleDevice(
            serialNumber = serialNumber ?: SimulatedBleDeviceValues.randomSerialNumber(),
            appMode = appMode,
            scope = scope,
        )
        val manager = EngineManager(
            mac = engine.mac,
            serialNumber = engine.serialNumber,
            scope = scope,
            settings = settings,
            initialEngineAdvertisingData = null,
            dfuDisconnectedNodeCallback = { },
        )

        engineManagers[manager.serialNumber] = manager
        LogManager.instance.manageEngine(scope, manager)

        manager.addSimulatedEngine(engine)

        scope.launch {
            flowHolder.mutableDiscoveredDevicesFlow.emit(
                DeviceDiscoveryEvent.EngineDiscovered(engine.serialNumber)
            )
            updateDeviceProximity(
                serialNumber = engine.serialNumber,
                productType = ENGINE,
                rssi = engine.rssi,
            )
            completionHandler(engine.serialNumber)
        }
    }

    internal fun probeFlow(serialNumber: String): StateFlow<Probe>? {
        return probeManagers[serialNumber]?.deviceFlow
    }

    internal fun probeState(serialNumber: String): Probe? {
        return probeManagers[serialNumber]?.device
    }

    internal fun gaugeFlow(serialNumber: String): StateFlow<Gauge>? {
        return gaugeManagers[serialNumber]?.deviceFlow
    }

    internal fun gaugeState(serialNumber: String): Gauge? {
        return gaugeManagers[serialNumber]?.device
    }

    internal fun engineFlow(serialNumber: String): StateFlow<Engine>? {
        return engineManagers[serialNumber]?.deviceFlow
    }

    internal fun engineState(serialNumber: String): Engine? {
        return engineManagers[serialNumber]?.device
    }

    internal fun deviceSmoothedRssiFlow(serialNumber: String): StateFlow<Double?>? {
        return proximityDevices[serialNumber]?.probeSmoothedRssiFlow
    }

    internal fun connect(serialNumber: String) {
        probeManagers[serialNumber]?.connect()
        gaugeManagers[serialNumber]?.connect()
        engineManagers[serialNumber]?.connect()
    }

    internal fun disconnect(serialNumber: String, canDisconnectMeatNetDevices: Boolean = false) {
        probeManagers[serialNumber]?.disconnect(canDisconnectMeatNetDevices)
        gaugeManagers[serialNumber]?.disconnect()
        engineManagers[serialNumber]?.disconnect()
    }

    internal fun setProbeColor(
        serialNumber: String,
        color: ProbeColor,
        completionHandler: (Boolean) -> Unit,
    ) {
        probeManagers[serialNumber]?.setProbeColor(color, completionHandler) ?: run {
            completionHandler(false)
        }
    }

    internal fun setProbeID(
        serialNumber: String,
        probeId: ProbeID,
        completionHandler: (Boolean) -> Unit,
    ) {
        scope.launch {
            // Serializes concurrent explicit setProbeID calls against each other's conflict check.
            // Does NOT protect against the gap between dispatching the BLE write and the
            // observation flow updating the manager's known-assignment map; any collision that
            // slips through that window is caught and resolved by DeviceIdManager.addDevice.
            setProbeIdLock.withLock {
                Log.v(LOG_TAG, "setProbeID: assign $probeId to $serialNumber")
                if (probeIdManager.hasIdConflict(serialNumber, probeId)) {
                    Log.w(
                        LOG_TAG,
                        "setProbeID: unable to perform since there is an existing probe assigned to $probeId",
                    )
                    completionHandler(false)
                } else {
                    probeManagers[serialNumber]?.setProbeID(probeId, completionHandler)
                        ?: completionHandler(false)
                }
            }
        }
    }

    internal fun setRemovalPrediction(
        serialNumber: String,
        removalTemperatureC: Double,
        completionHandler: (Boolean) -> Unit,
    ) {
        probeManagers[serialNumber]?.setPrediction(
            removalTemperatureC,
            ProbePredictionMode.TIME_TO_REMOVAL,
            completionHandler,
        ) ?: run {
            completionHandler(false)
        }
    }

    internal fun cancelPrediction(serialNumber: String, completionHandler: (Boolean) -> Unit) {
        probeManagers[serialNumber]?.setPrediction(
            DeviceManager.MINIMUM_PREDICTION_SETPOINT_CELSIUS,
            ProbePredictionMode.NONE,
            completionHandler,
        ) ?: run {
            completionHandler(false)
        }
    }

    internal fun configureFoodSafe(
        serialNumber: String,
        foodSafeData: FoodSafeData,
        completionHandler: (Boolean) -> Unit,
    ) {
        probeManagers[serialNumber]?.configureFoodSafe(foodSafeData, completionHandler) ?: run {
            completionHandler(false)
        }
    }

    internal fun resetFoodSafe(serialNumber: String, completionHandler: (Boolean) -> Unit) {
        probeManagers[serialNumber]?.resetFoodSafe(completionHandler) ?: run {
            completionHandler(false)
        }
    }

    internal fun setPowerMode(
        serialNumber: String,
        powerMode: ProbePowerMode,
        completionHandler: (Boolean) -> Unit,
    ) {
        probeManagers[serialNumber]?.setPowerMode(powerMode, completionHandler) ?: run {
            completionHandler(false)
        }
    }

    internal fun resetProbe(serialNumber: String, completionHandler: (Boolean) -> Unit) {
        probeManagers[serialNumber]?.resetProbe(completionHandler) ?: run {
            completionHandler(false)
        }
    }

    internal fun setGaugeID(
        serialNumber: String,
        gaugeId: GaugeID,
        completionHandler: (Boolean) -> Unit,
    ) {
        scope.launch {
            // See setProbeID's KDoc for the lock's purpose and its one known gap.
            setGaugeIdLock.withLock {
                Log.v(LOG_TAG, "setGaugeID: assign $gaugeId to $serialNumber")
                if (gaugeIdManager.hasIdConflict(serialNumber, gaugeId)) {
                    Log.w(
                        LOG_TAG,
                        "setGaugeID: unable to perform since there is an existing gauge assigned to $gaugeId",
                    )
                    completionHandler(false)
                } else {
                    gaugeManagers[serialNumber]?.setGaugeID(gaugeId, completionHandler)
                        ?: completionHandler(false)
                }
            }
        }
    }

    internal fun setGaugeHighLowAlarmStatus(
        serialNumber: String,
        highLowAlarmStatus: HighLowAlarmStatus,
        completionHandler: (Boolean) -> Unit,
    ) {
        gaugeManagers[serialNumber]?.setHighLowAlarmStatus(highLowAlarmStatus, completionHandler)
            ?: run {
                completionHandler(false)
            }
    }

    internal fun setProbeHighLowAlarmStatus(
        serialNumber: String,
        probeHighLowAlarmStatus: ProbeHighLowAlarmStatus,
        completionHandler: (Boolean) -> Unit,
    ) {
        probeManagers[serialNumber]?.setProbeHighLowAlarmStatus(
            probeHighLowAlarmStatus,
            completionHandler,
        ) ?: run {
            completionHandler(false)
        }
    }

    internal fun silenceAllAlarms(completionHandler: ((Boolean) -> Unit)?) {
        val connectedRepeaterNodes = devices.getRepeaterNodes()
            .filter {
                it.isConnected
            }
        val connectedProbes = devices.getProbes().filter {
            it.isConnected
        }
        val completion = AnySuccessCompletion(
            linkCount = connectedRepeaterNodes.size + connectedProbes.size,
            completionHandler,
        )

        if (connectedRepeaterNodes.isNotEmpty()) {
            val requestId = Random.nextUInt()
            connectedRepeaterNodes.forEach { node ->
                node.silenceAllAlarms(
                    reqId = requestId,
                ) { success, _ ->
                    completion.complete(success)
                }
            }
        }

        if (connectedProbes.isNotEmpty()) {
            connectedProbes.forEach { probe ->
                probe.silenceProbeAlarms { success, _ ->
                    completion.complete(success)
                }
            }
        }

        if (connectedRepeaterNodes.isEmpty() && connectedProbes.isEmpty()) {
            completion.complete(true)
        }
    }

    internal fun setEngineTemperatureSetPoint(
        serialNumber: String,
        temperature: SensorTemperature,
        completionHandler: (Boolean) -> Unit,
    ) {
        engineManagers[serialNumber]?.setTemperatureSetPoint(temperature, completionHandler)
            ?: run {
                completionHandler(false)
            }
    }

    internal fun setEngineControlDevice(
        serialNumber: String,
        controlDeviceType: CombustionProductType,
        controlSerialNumber: String,
        completionHandler: (Boolean) -> Unit,
    ) {
        engineManagers[serialNumber]?.setControlDevice(
            controlDeviceType,
            controlSerialNumber,
            completionHandler,
        ) ?: run {
            completionHandler(false)
        }
    }

    internal suspend fun sendNodeRequestRequiringWiFi(
        deviceId: String,
        request: GenericNodeRequest,
        retriesEnabled: Boolean = false,
        completionHandler: (Boolean, GenericNodeResponse?) -> Unit,
    ) {
        wifiNodesManager.sendNodeRequestRequiringWiFi(
            deviceId,
            request,
            retriesEnabled = retriesEnabled,
            completionHandler = completionHandler,
        )
    }

    val nodeHeartbeatFlow: SharedFlow<NodeHeartbeat>
        get() = nodeLinkingManager.heartbeatFlow

    val meatNetNodesFlow: StateFlow<List<MeatNetNode>>
        get() = nodeConnectionManager.nodesFlow

    internal fun connectToNode(serialNumber: String) {
        nodeConnectionManager.connect(serialNumber)
    }

    internal fun disconnectFromNode(serialNumber: String) {
        nodeConnectionManager.disconnect(serialNumber)
    }

    /**
     * Whether the framework itself uses the connection to the Node [id]: it relays an allowed
     * probe (or, in MeatNet mode, it's one of the Nodes kept connected for relaying no probes), or
     * it is an allowed Gauge or Engine.
     */
    private fun isNodeNeededByFramework(id: DeviceID): Boolean {
        val relaysTrackedProbe = meatNetLinks.snapshotValues().any {
            it is LinkHolder.RepeatedProbeHolder && it.repeatedProbe.id == id
        }
        val hybridSerialNumber = devices[id].hybridDeviceChild?.serialNumber
        val isTrackedDevice = hybridSerialNumber != null &&
                (gaugeManagers.containsKey(hybridSerialNumber) || engineManagers.containsKey(hybridSerialNumber))
        return relaysTrackedProbe || isTrackedDevice
    }

    fun nodeLinkedDevicesFlow(serialNumber: String): StateFlow<List<NodeLinkingTableEntry>?> =
        nodeLinkingManager.linkedDevicesFlow(serialNumber)

    fun nodeUnlinkedDevicesFlow(serialNumber: String): StateFlow<List<NodeLinkingTableEntry>?> =
        nodeLinkingManager.unlinkedDevicesFlow(serialNumber)

    fun nodeProximityLinkingFlow(serialNumber: String): StateFlow<Boolean?> =
        nodeLinkingManager.proximityLinkingFlow(serialNumber)

    internal fun readNodeLinkingTable(
        serialNumber: String,
        kind: LinkingTableKind,
        progressHandler: ((NodeLinkingTableProgress) -> Unit)?,
        completionHandler: (NodeLinkingResult<List<NodeLinkingTableEntry>>) -> Unit,
    ) {
        nodeLinkingManager.readTable(serialNumber, kind, progressHandler, completionHandler)
    }

    internal fun setDeviceLinkedToNode(
        serialNumber: String,
        linked: Boolean,
        deviceType: CombustionProductType,
        deviceSerialNumber: String,
        timestamp: Date?,
        completionHandler: (NodeLinkingResult<Unit>) -> Unit,
    ) {
        nodeLinkingManager.setDeviceLinked(
            serialNumber,
            linked,
            deviceType,
            deviceSerialNumber,
            timestamp,
            completionHandler,
        )
    }

    internal fun setNodeProximityLinking(
        serialNumber: String,
        enabled: Boolean,
        completionHandler: (NodeLinkingResult<Unit>) -> Unit,
    ) {
        nodeLinkingManager.setProximityLinking(serialNumber, enabled, completionHandler)
    }

    internal fun readNodeProximityLinking(
        serialNumber: String,
        completionHandler: (NodeLinkingResult<Boolean>) -> Unit,
    ) {
        nodeLinkingManager.readProximityLinking(serialNumber, completionHandler)
    }

    /**
     * The Node the phone is connected to with serial number [serialNumber], or null. A Node's
     * serial number comes from its Device Information Service, which is read here if it hasn't
     * been yet; a Gauge's or Engine's is also known from its advertising.
     */
    private suspend fun connectedNode(serialNumber: String): NodeBleDevice? {
        nodeConnectionManager.connectedNodeDevice(serialNumber)?.let { return it }
        val target = serialNumber.uppercase()
        devices.getRepeaterNodes().filter { it.isConnected }.forEach { node ->
            if (node.hybridDeviceChild?.serialNumber?.uppercase() == target) return node
            if (node.deviceInfoSerialNumber == null) node.readSerialNumber()
            if (node.deviceInfoSerialNumber?.uppercase() == target) return node
        }
        return null
    }

    @ExperimentalCoroutinesApi
    fun clearDevices() {
        // Before anything is disconnected or removed: stops handling Node connection events, which
        // would otherwise be handled after the Nodes are gone.
        wifiNodesManager.clear()
        // Then, while the Node devices are still known: releases and disconnects held Nodes.
        nodeConnectionManager.clear()
        (probeManagers.snapshot() + gaugeManagers.snapshot() + engineManagers.snapshot()).forEach { (_, manager) -> manager.finish() }
        probeIdManager.clear()
        gaugeIdManager.clear()
        deviceInformationDevices.snapshot().forEach { (_, device) -> device.finish() }
        deviceInformationDevices.clear()
        probeManagers.clear()
        gaugeManagers.clear()
        engineManagers.clear()
        devices.snapshotValues().forEach(::stopConnecting)
        devices.clear()
        meatNetLinks.clear()
        proximityDevices.clear()
        nodeLinkingManager.clear()

        // clear the discovered probes flow
        flowHolder.mutableDiscoveredDevicesFlow.resetReplayCache()
        flowHolder.mutableDiscoveredDevicesFlow.tryEmit(DeviceDiscoveryEvent.DevicesCleared)

        flowHolder.mutableNetworkState.value = NetworkState()
        flowHolder.mutableFirmwareUpdateState.value = FirmwareState(listOf())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun finish() {
        try {
            if (locationServiceRequiredForBluetooth) {
                context.unregisterReceiver(locationStateReceiver)
            }
        } catch (_: IllegalArgumentException) {
            // Receiver already unregistered — safe to ignore
        }

        fastScanScheduler.setEnabled(false)
        DeviceScanner.stop()
        jobManager.cancelJobs()
        clearDevices()
        nodeConnectionManager.finish()
        nodeLinkingManager.finish()
        _instanceFlow.value = null
        initialized.set(false)
    }

    /**
     * If we have not seen this device by its uid [deviceId], then track in the device map.
     */
    private fun trackProbeAdvertisingDeviceIfNew(
        deviceId: String,
        advertisement: ProbeAdvertisingData,
    ) {
        // Atomic, because a Node can also be tracked from an API call (connectToNode) while
        // advertising is being handled: two devices for one MAC would mean two BLE peripherals.
        devices.computeIfAbsent(deviceId) {
            when (advertisement.productType) {
                PROBE -> {
                    DeviceHolder.ProbeHolder(
                        ProbeBleDevice(advertisement.mac, scope = scope, advertisement, adapter)
                    )
                }

                NODE -> {
                    DeviceHolder.RepeaterHolder(createNodeBleDevice(advertisement))
                }

                else -> NOT_IMPLEMENTED("Unknown product type")
            }
        }
    }

    private fun trackNodeHybridDeviceIfNew(
        deviceId: String,
        advertisement: DeviceAdvertisingData,
    ) {
        if (devices[deviceId].hybridDeviceChild == null) {
            val device = (devices[deviceId] as? DeviceHolder.RepeaterHolder)?.repeater
                ?: createNodeBleDevice(advertisement)
            device.createAndAssignNodeHybridDevice { nodeParent ->
                when (advertisement) {
                    is GaugeAdvertisingData -> GaugeBleDevice(
                        nodeParent = nodeParent,
                        gaugeAdvertisingData = advertisement,
                    )

                    is EngineAdvertisingData -> EngineBleDevice(
                        nodeParent = nodeParent,
                        engineAdvertisingData = advertisement,
                    )

                    else -> throw RuntimeException("trackNodeHybridDeviceIfNew does not support $advertisement")
                }
            }
            val deviceHolder = DeviceHolder.RepeaterHolder(device)
            devices[deviceId] = deviceHolder
        }
    }

    private fun createNodeBleDevice(advertisement: DeviceAdvertisingData): NodeBleDevice {
        val device = NodeBleDevice(
            advertisement.mac,
            scope = scope,
            advertisement,
            adapter,
            observeGaugeStatusCallback = { serialNumber, gaugeStatus ->
                gaugeManagers[serialNumber]?.observedGaugeStatus(gaugeStatus)
            },
            observeEngineStatusCallback = { serialNumber, engineStatus ->
                engineManagers[serialNumber]?.observedEngineStatus(engineStatus)
            },
            observeSilenceAlarmsCallback = { request ->
                Log.v(LOG_TAG, "observeSilenceAlarms: $request")
                _silenceAlarmsRequestFlow.tryEmit(request)
            },
            observeHeartbeatCallback = { request ->
                nodeLinkingManager.handleHeartbeat(request)
            },
        )
        publishNodeFirmwareOnConnectedState(device.getDevice())
        return device
    }

    /**
     * if we haven't seen [probeSerialNumber], then create a manager for it.
     * @return true if new manager was created
     */
    private fun createProbeManagerIfNew(probeSerialNumber: String): Boolean =
        if (!probeManagers.containsKey(probeSerialNumber)) {
            val manager = ProbeManager(
                serialNumber = probeSerialNumber,
                scope = scope,
                settings = settings,
                // called by the ProbeManager whenever a MeatNet node is disconnected
                dfuDisconnectedNodeCallback = {
                    firmwareStateOfNetwork.remove(it)

                    // publish the list of firmware details for the network
                    flowHolder.mutableFirmwareUpdateState.value = FirmwareState(
                        nodes = firmwareStateOfNetwork.snapshotValues().toList()
                    )
                }
            )

            probeManagers[probeSerialNumber] = manager
            LogManager.instance.manageProbe(scope, manager)
            wifiNodesManager.subscribeToNodeFlow(manager)
            probeIdManager.addDevice(probeSerialNumber, manager.deviceFlow)

            true
        } else {
            false
        }

    /**
     * if we haven't seen [gaugeSerialNumber], then create a manager for it.
     * @return true if new manager was created
     */
    private fun createGaugeManagerIfNew(mac: String, gaugeSerialNumber: String): Boolean =
        if (!gaugeManagers.containsKey(gaugeSerialNumber)) {
            val manager = GaugeManager(
                mac = mac,
                serialNumber = gaugeSerialNumber,
                scope = scope,
                settings = settings,
                dfuDisconnectedNodeCallback = {
                    firmwareStateOfNetwork.remove(it)

                    // publish the list of firmware details for the network
                    flowHolder.mutableFirmwareUpdateState.value = FirmwareState(
                        nodes = firmwareStateOfNetwork.snapshotValues().toList()
                    )
                }
            )

            gaugeManagers[gaugeSerialNumber] = manager
            LogManager.instance.manageGauge(scope, manager)

            wifiNodesManager.subscribeToNodeFlow(manager)
            gaugeIdManager.addDevice(gaugeSerialNumber, manager.deviceFlow)
            true
        } else {
            false
        }

    /**
     * if we haven't seen [engineSerialNumber], then create a manager for it.
     * @return true if new manager was created
     */
    private fun createEngineManagerIfNew(
        advertisement: EngineAdvertisingData,
        engineSerialNumber: String
    ): Boolean = if (!engineManagers.containsKey(engineSerialNumber)) {
        val manager = EngineManager(
            mac = advertisement.mac,
            serialNumber = engineSerialNumber,
            initialEngineAdvertisingData = advertisement,
            scope = scope,
            settings = settings,
            dfuDisconnectedNodeCallback = {
                firmwareStateOfNetwork.remove(it)

                // publish the list of firmware details for the network
                flowHolder.mutableFirmwareUpdateState.value = FirmwareState(
                    nodes = firmwareStateOfNetwork.snapshotValues().toList()
                )
            },
        )

        engineManagers[engineSerialNumber] = manager
        LogManager.instance.manageEngine(scope, manager)
        true
    } else {
        false
    }

    private fun createManagerForDevicesWithoutProbeIfItDoesNotExist() {
        createProbeManagerIfNew(REPEATER_NO_PROBES_SERIAL_NUMBER)
    }

    /**
     * if we haven't seen link [linkId] before, then create it and add it to the right probe manager
     */
    private fun createMeatNetLinkIfNewAndAddToProbeManager(
        linkId: LinkID,
        deviceId: String,
        probeSerialNumber: String,
        advertisement: ProbeAdvertisingData,
    ) {
        if (!meatNetLinks.containsKey(linkId)) {
            // get reference to the source device for this link
            val deviceHolder = devices[deviceId]
            val probeManger = probeManagers[probeSerialNumber]
            when (deviceHolder) {
                is DeviceHolder.ProbeHolder -> {
                    meatNetLinks[linkId] = LinkHolder.ProbeHolder(deviceHolder.probe)
                    probeManger?.addProbe(
                        deviceHolder.probe,
                        deviceHolder.probe.baseDevice,
                        advertisement,
                    )
                }

                is DeviceHolder.RepeaterHolder -> {
                    val repeatedProbe = RepeatedProbeBleDevice(
                        probeSerialNumber,
                        deviceHolder.repeater,
                        advertisement,
                    )
                    meatNetLinks[linkId] = LinkHolder.RepeatedProbeHolder(repeatedProbe)
                    probeManger?.addRepeatedProbe(
                        repeatedProbe,
                        deviceHolder.repeater.getDevice(),
                        advertisement,
                    )
                }

                else -> NOT_IMPLEMENTED("Unknown type of device holder")
            }
        }
    }

    private fun createMeatNetLinkIfNewAndAddToProbelessDevicesManager(
        deviceId: String,
        advertisement: ProbeAdvertisingData,
    ) {
        createMeatNetLinkIfNewAndAddToProbeManager(
            linkId = UartCapableProbe.makeLinkId(advertisement),
            deviceId = deviceId,
            probeSerialNumber = REPEATER_NO_PROBES_SERIAL_NUMBER,
            advertisement = advertisement,
        )
    }

    private fun manageNodeWithoutProbe(
        advertisement: ProbeAdvertisingData,
    ) {
        // Not supported if MeatNet is disabled
        if (!settings.meatNetEnabled) {
            return
        }

        val deviceId = advertisement.id
        trackProbeAdvertisingDeviceIfNew(deviceId, advertisement)
        createManagerForDevicesWithoutProbeIfItDoesNotExist()
        createMeatNetLinkIfNewAndAddToProbelessDevicesManager(
            deviceId = deviceId,
            advertisement = advertisement,
        )
    }

    private fun manageMeatNetDeviceWithProbe(
        advertisement: ProbeAdvertisingData,
    ): Boolean {
        // if MeatNet isn't enabled and we see anything other than a probe, then return out now
        // because that product type isn't supported in this mode.
        if (!settings.meatNetEnabled && advertisement.productType != PROBE) {
            return false
        }

        val probeSerialNumber = advertisement.serialNumber
        val deviceId = advertisement.id
        val linkId = UartCapableProbe.makeLinkId(advertisement)

        // If the advertised probe isn't in the subscriber list, don't bother connecting
        deviceAllowlist?.let {
            if (!it.contains(probeSerialNumber)) {
                return false
            }
        }

        trackProbeAdvertisingDeviceIfNew(deviceId, advertisement)

        val isNewlyDiscovered = createProbeManagerIfNew(probeSerialNumber)

        createMeatNetLinkIfNewAndAddToProbeManager(
            linkId = linkId,
            deviceId = deviceId,
            probeSerialNumber = probeSerialNumber,
            advertisement = advertisement,
        )

        return isNewlyDiscovered
    }

    private fun manageGaugeDevice(
        advertisement: GaugeAdvertisingData,
    ): Boolean {
        val serialNumber = advertisement.serialNumber
        val deviceId = advertisement.id
        deviceAllowlist?.let {
            if (!it.contains(serialNumber)) {
                return false
            }
        }

        trackNodeHybridDeviceIfNew(deviceId, advertisement)
        val isNewlyDiscovered = createGaugeManagerIfNew(advertisement.mac, serialNumber)

        if (gaugeManagers[serialNumber]?.hasGauge() == false) {
            (devices[deviceId] as? DeviceHolder.RepeaterHolder)?.gauge?.let { gaugeBleDevice ->
                gaugeManagers[serialNumber]?.let { manager ->
                    manager.addGauge(
                        gauge = gaugeBleDevice,
                        baseDevice = gaugeBleDevice.baseDevice,
                        advertisement = advertisement,
                    )
                    manager.addRepeaters {
                        devices.getRepeaterNodes()
                            .filter {
                                it.gaugeHybridDevice?.serialNumber != gaugeBleDevice.serialNumber
                            }
                    }
                }
            }
        }

        return isNewlyDiscovered
    }

    private fun manageEngineDevice(
        advertisement: EngineAdvertisingData,
    ): Boolean {
        val serialNumber = advertisement.serialNumber
        val deviceId = advertisement.id
        deviceAllowlist?.let {
            if (!it.contains(serialNumber)) {
                return false
            }
        }

        trackNodeHybridDeviceIfNew(deviceId, advertisement)
        val isNewlyDiscovered = createEngineManagerIfNew(advertisement, serialNumber)

        if (engineManagers[serialNumber]?.hasEngine() == false) {
            (devices[deviceId] as? DeviceHolder.RepeaterHolder)?.engine?.let { engineBleDevice ->
                engineManagers[serialNumber]?.let { manager ->
                    manager.addEngine(
                        engine = engineBleDevice,
                        baseDevice = engineBleDevice.baseDevice,
                        advertisement = advertisement,
                    )
                    manager.addRepeaters {
                        devices.getRepeaterNodes()
                            .filter {
                                it.engineHybridDevice?.serialNumber != engineBleDevice.serialNumber
                            }
                    }
                }
            }
        }

        return isNewlyDiscovered
    }

    private suspend fun collectAdvertisingData() {
        DeviceScanner.advertisements.collect { advertisingData ->
            if (!deviceDiscoveryModeEnabled) return@collect

            if (settings.meatNetEnabled) {
                nodeConnectionManager.handleAdvertisement(advertisingData)
            }

            val serialNumber = advertisingData.serialNumber
            val productType = advertisingData.productType
            if (!SUPPORTED_ADVERTISING_PRODUCTS.contains(productType)) return@collect

            when (advertisingData) {
                is ProbeAdvertisingData -> if (serialNumber == REPEATER_NO_PROBES_SERIAL_NUMBER) {
                    manageNodeWithoutProbe(advertisingData)
                } else if (manageMeatNetDeviceWithProbe(advertisingData)) {
                    flowHolder.mutableDiscoveredDevicesFlow.emit(
                        DeviceDiscoveryEvent.ProbeDiscovered(serialNumber)
                    )
                }

                is GaugeAdvertisingData -> if (manageGaugeDevice(advertisingData)) {
                    flowHolder.mutableDiscoveredDevicesFlow.emit(
                        DeviceDiscoveryEvent.GaugeDiscovered(serialNumber)
                    )
                }

                is EngineAdvertisingData -> if (manageEngineDevice(advertisingData)) {
                    flowHolder.mutableDiscoveredDevicesFlow.emit(
                        DeviceDiscoveryEvent.EngineDiscovered(serialNumber)
                    )
                }
            }

            if (SPECIALIZED_DEVICES.contains(productType)) {
                updateDeviceProximity(serialNumber, productType, advertisingData.rssi)
            }
        }
    }

    private suspend fun updateDeviceProximity(
        serialNumber: String,
        productType: CombustionProductType,
        rssi: Int,
    ) {
        // If we haven't seen this probe before, then add it to our list of devices
        // that we track proximity for and publish the addition.
        if (!proximityDevices.containsKey(serialNumber)) {
            Log.i(LOG_TAG, "Adding ${productType.name} $serialNumber to devices in proximity")

            // Guarantee that the device has a valid RSSI value before flowing out
            // the discovery event.
            proximityDevices[serialNumber] = ProximityDevice()
            proximityDevices[serialNumber]?.handleRssiUpdate(rssi)
            when (productType) {
                PROBE -> DeviceInProximityEvent.ProbeDiscovered(serialNumber)
                GAUGE -> DeviceInProximityEvent.GaugeDiscovered(serialNumber)
                ENGINE -> DeviceInProximityEvent.EngineDiscovered(serialNumber)
                else -> null
            }?.let { inProximityEvent ->
                flowHolder.mutableDeviceInProximityFlow.emit(inProximityEvent)
            }
        } else {
            // Update the smoothed RSSI value for this device
            proximityDevices[serialNumber]?.handleRssiUpdate(rssi)
        }
    }

    private fun publishNodeFirmwareOnConnectedState(
        device: DeviceInformationBleDevice,
        onDeviceConnectedState: () -> Unit = {},
    ): Boolean = if (!deviceInformationDevices.containsKey(device.id)) {
        deviceInformationDevices[device.id] = device

        // read details once connected
        device.observeConnectionState { connectionState ->
            if (connectionState == DeviceConnectionState.CONNECTED) {
                device.firmwareVersion ?: run {
                    device.readFirmwareVersion()
                    device.readModelInformation()

                    device.firmwareVersion?.let { firmwareVersion ->
                        // Add to firmware state map
                        val node =
                            FirmwareState.Node(
                                device.id,
                                device.dfuProductType,
                                firmwareVersion
                            )
                        firmwareStateOfNetwork[device.id] = node

                        // publish the list of firmware details for the network
                        flowHolder.mutableFirmwareUpdateState.value = FirmwareState(
                            nodes = firmwareStateOfNetwork.snapshotValues().toList()
                        )
                    }
                }
                onDeviceConnectedState()
            }
        }
        true
    } else {
        false
    }

    private fun start() {
        flowHolder.mutableNetworkState.value = flowHolder.mutableNetworkState.value.copy(
            bluetoothAvailability = computeBluetoothAvailability(),
            scanningRequested = settings.meatNetEnabled,
        )

        jobManager.addJob(
            scope.launch(CoroutineName("collectAdvertisingData")) {
                collectAdvertisingData()
            }
        )

        // if MeatNet is enabled,then automatically start and stop scanning state
        // based on current bluetooth state.  this code cannot handle application permissions
        // in that case, the client app needs to start scanning once bluetooth permissions are allowed.
        if (settings.meatNetEnabled) {
            jobManager.addJob(
                scope.launch(CoroutineName("networkStateFlow")) {
                    var bluetoothIsReady = false
                    networkStateFlow.collect {
                        when {
                            !bluetoothIsReady && it.bluetoothReady -> DeviceScanner.ensureScanning(
                                scope
                            )

                            bluetoothIsReady && !it.bluetoothReady -> DeviceScanner.stop()
                            else -> {}
                        }

                        bluetoothIsReady = it.bluetoothReady
                    }
                }
            )

            // MeatNet automatically starts scanning without API call.
            enableDeviceDiscovery()
            if (networkStateFlow.value.bluetoothReady) {
                DeviceScanner.ensureScanning(scope)
            }
        }

        if (locationServiceRequiredForBluetooth) {
            @SuppressLint("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(
                locationStateReceiver,
                locationStateIntentFilter,
            )
        }
    }

    private fun unlinkDevice(serialNumber: String) {
        Log.i(LOG_TAG, "Unlinking device: $serialNumber")

        // Remove the device from the discovered devices list
        val deviceManager = probeManagers.remove(serialNumber)
            ?: gaugeManagers.remove(serialNumber)
            ?: engineManagers.remove(serialNumber)

        // Before its Nodes are disconnected and removed below: connection events the manager
        // emits from here on would otherwise be handled after its Nodes are gone.
        deviceManager?.let { wifiNodesManager.unsubscribeFromNodeFlow(it) }

        // Remove from id-conflict tracking
        if (deviceManager is ProbeManager) {
            probeIdManager.removeDevice(serialNumber)
        } else if (deviceManager is GaugeManager) {
            gaugeIdManager.removeDevice(serialNumber)
        }

        val deviceId = deviceManager?.device?.baseDevice?.id

        // We need to figure out which repeated probe devices (nodes, essentially) are solely
        // repeating the probe that we want to disconnect from. So, for example, from the following
        // list of link IDs to pseudo-RepeatedProbeHolders:
        //
        // "id1_sn1" to RepeatedProbeHolder("id1", "s1"),
        // "id1_sn2" to RepeatedProbeHolder("id1", "s2"),
        //
        // "id2_sn2" to RepeatedProbeHolder("id2", "s2"),
        //
        // "id3_sn1" to RepeatedProbeHolder("id3", "s1"),
        // "id3_sn2" to RepeatedProbeHolder("id3", "s2"),
        // "id3_sn3" to RepeatedProbeHolder("id3", "s3"),
        //
        // We'd want the following list of nodes to disconnect from: [id2]. To do this we get the:
        //
        // - Set of all Device IDs of nodes (repeated devices) that do provide this serial number.
        //   [id1, id2, id3] in this case
        // - Set of all Device IDs of nodes (repeated devices) that provide other serial numbers as
        //   well.
        //   [id1, id3] in this case
        //
        // The difference in these sets is the set of repeated devices that only repeat this serial
        // number.

        val meatNetLinkHolders = meatNetLinks.snapshotValues()

        // Set of all Device IDs of nodes (repeated devices) that do provide this serial number
        val providers = meatNetLinkHolders
            .filterIsInstance<LinkHolder.RepeatedProbeHolder>()
            .filter { it.repeatedProbe.serialNumber == serialNumber }
            .map { it.repeatedProbe.id }
            .toSet()

        // Set of all Device IDs of nodes (repeated devices) that provide other serial numbers
        val nonProviders = meatNetLinkHolders
            .filterIsInstance<LinkHolder.RepeatedProbeHolder>()
            .filterNot { it.repeatedProbe.serialNumber == serialNumber }
            .map { it.repeatedProbe.id }
            .toSet()

        val soleProviders = (providers - nonProviders).mapNotNull { id ->
            meatNetLinkHolders
                .filterIsInstance<LinkHolder.RepeatedProbeHolder>()
                .firstOrNull { it.repeatedProbe.id == id }
        }

        soleProviders.forEach {
            it.repeatedProbe.disconnect()
        }

        // Remove the MeatNet links supporting this probe
        meatNetLinks.removeIf { entry ->
            when (val value = entry.value) {
                is LinkHolder.ProbeHolder ->
                    value.probe.serialNumber == serialNumber

                is LinkHolder.RepeatedProbeHolder ->
                    value.repeatedProbe.serialNumber == serialNumber
            }
        }

        // Clean up the device manager's resources, disconnecting only those nodes that are sole
        // providers.
        LogManager.instance.finish(serialNumber)
        deviceManager?.finish(soleProviders.map { it.repeatedProbe.id }.toSet())

        deviceId?.let {
            val deviceHolder = devices[it]
            if ((deviceHolder is DeviceHolder.RepeaterHolder) && (deviceHolder.hybridDeviceChild != null)) {
                // node component of hybridDevice might still be connected to devices
                deviceHolder.repeater.clearNodeHybridDevice()
            } else {
                // Remove the device from the device list -- this should be the last reference to the held device.
                devices.remove(it)?.let(::stopConnecting)
            }
        }

        // Event out the removal
        flowHolder.mutableDiscoveredDevicesFlow.tryEmit(
            when (deviceManager) {
                is GaugeManager -> DeviceDiscoveryEvent.GaugeRemoved(serialNumber)
                is EngineManager -> DeviceDiscoveryEvent.EngineRemoved(serialNumber)
                else -> DeviceDiscoveryEvent.ProbeRemoved(serialNumber)
            }
        )
    }

    /**
     * Stops a removed device's connect that hasn't finished (see
     * DeviceInformationBleDevice.stopConnecting).
     */
    private fun stopConnecting(holder: DeviceHolder) {
        when (holder) {
            is DeviceHolder.ProbeHolder -> holder.probe.stopConnecting()
            is DeviceHolder.RepeaterHolder -> holder.repeater.getDevice().stopConnecting()
        }
    }

    private val NodeBleDevice.gaugeHybridDevice: GaugeBleDevice?
        get() = hybridDeviceChild as? GaugeBleDevice

    private val NodeBleDevice.engineHybridDevice: EngineBleDevice?
        get() = hybridDeviceChild as? EngineBleDevice

    private val DeviceHolder.RepeaterHolder.gauge: GaugeBleDevice?
        get() = repeater.gaugeHybridDevice

    private val DeviceHolder.RepeaterHolder.engine: EngineBleDevice?
        get() = repeater.engineHybridDevice

    private val DeviceHolder?.hybridDeviceChild: NodeHybridDevice?
        get() = (this as? DeviceHolder.RepeaterHolder)?.repeater?.hybridDeviceChild

    private fun ConcurrentSnapshotMap<DeviceID, DeviceHolder>.getRepeaterNodes(): List<NodeBleDevice> =
        snapshotValues().toList().filterIsInstance<DeviceHolder.RepeaterHolder>()
            .map {
                it.repeater
            }

    private fun ConcurrentSnapshotMap<DeviceID, DeviceHolder>.getProbes(): List<ProbeBleDevice> =
        snapshotValues().toList().filterIsInstance<DeviceHolder.ProbeHolder>()
            .map {
                it.probe
            }
}