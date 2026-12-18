/*
 * Project: Combustion Inc. Android Framework
 * File: DeviceManager.kt
 * Author: https://github.com/miwright2
 *
 * MIT License
 *
 * Copyright (c) 2022. Combustion Inc.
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

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import inc.combustion.framework.Combustion
import inc.combustion.framework.LOG_TAG
import inc.combustion.framework.analytics.AnalyticsEvent
import inc.combustion.framework.analytics.AnalyticsTracker
import inc.combustion.framework.analytics.ExceptionEvent
import inc.combustion.framework.ble.LinkingTableKind
import inc.combustion.framework.ble.NetworkManager
import inc.combustion.framework.ble.device.DeviceID
import inc.combustion.framework.ble.dfu.DfuManager
import inc.combustion.framework.ble.uart.meatnet.*
import inc.combustion.framework.log.LogManager
import inc.combustion.framework.service.DeviceManager.Companion.bindCombustionService
import inc.combustion.framework.service.DeviceManager.Companion.startCombustionService
import inc.combustion.framework.service.DeviceManager.Companion.stopCombustionService
import inc.combustion.framework.service.DeviceManager.Companion.unbindCombustionService
import inc.combustion.framework.service.dfu.DfuProductType
import inc.combustion.framework.service.dfu.DfuSystemState
import inc.combustion.framework.service.utils.shareSelected
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val CSV_VERSION = 6
private const val DEFAULT_SAMPLE_PERIOD: UInt = 5000u

/**
 * Singleton instance for managing communications with Combustion Inc. devices.
 *
 * Completion handlers are called on the main thread, except those of the Node linking calls
 * (e.g. [linkDeviceToNode]) and the Wi-Fi Node requests ([sendNodeRequest],
 * [sendNodeRequestRequiringWiFi]), which are called on a background thread.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DeviceManager(
    val settings: Settings,
) {
    private val onBoundInitList = mutableListOf<() -> Unit>()

    private val serviceFlow = MutableStateFlow<CombustionService?>(null)
    private val pendingDfuMode = AtomicBoolean(false)
    private val fastScanning = MutableStateFlow(false)

    @delegate:RequiresApi(Build.VERSION_CODES.S)
    private val companionApproval by lazy { CompanionApproval(appContext) }

    init {
        // Applied to each NetworkManager, including one created again after a service restart,
        // but never to one that has finished (the instance is then null).
        appApiScope.launch {
            combine(NetworkManager.instanceFlow, fastScanning) { network, enabled ->
                network?.setFastScanning(enabled)
            }.collect()
        }
    }

    /**
     * [probeAllowlist] specifies a set of thermometers that will be used to filter devices
     * flowed to the application. Set to null to disable filtering. This can also be set by calling
     * [setProbeAllowlist].
     */
    data class Settings(
        val autoReconnect: Boolean = false,
        val autoLogTransfer: Boolean = false,
        val meatNetEnabled: Boolean = false,
        val probeAllowlist: Set<String>? = null,
        val messageTypeCallback: (UByte) -> NodeMessage? = { messageType: UByte ->
            NodeMessageType.fromUByte(
                messageType
            )
        }
    )

    companion object {
        const val MINIMUM_PREDICTION_SETPOINT_CELSIUS = 0.0
        const val MAXIMUM_PREDICTION_SETPOINT_CELSIUS = 100.0

        const val MINIMUM_ENGINE_SETPOINT_CELSIUS = 65.0
        const val MAXIMUM_ENGINE_SETPOINT_CELSIUS = 302.0

        private lateinit var INSTANCE: DeviceManager

        private lateinit var appContext: Context
        private lateinit var onServiceBound: (deviceManager: DeviceManager) -> Unit

        // Prevent creating Singleton more than once
        private val initialized = AtomicBoolean(false)

        // Prevent duplicate service start/stop
        // startCombustionService() - stopCombustionService()
        private val _serviceRunning = MutableStateFlow(false)

        /**
         * Whether [CombustionService] is running: started by [startCombustionService], by the
         * framework when a device set with [setDevicesThatStartServiceWhenNearby] comes nearby,
         * or by Android after killing the app's process (see
         * [ServiceConfig.restartIfKilled]). The app can bind it with [bindCombustionService] while
         * true.
         */
        val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

        // Prevent duplicate service binding/unbinding
        // bindCombustionService() - unbindCombustionService()
        private val bindingInProgress = AtomicBoolean(false)

        // True if service has been connected
        // onServiceConnected() - onServiceDisconnected()/unbindCombustionService()
        private val connected = AtomicBoolean(false)

        /** The [ServiceConfig] passed to [initialize], or null if none was. */
        @Volatile
        internal var serviceConfig: ServiceConfig? = null
            private set

        private val appApiScope =
            CoroutineScope(SupervisorJob() + Dispatchers.Default)

        private val connection = object : ServiceConnection {

            override fun onServiceConnected(className: ComponentName, serviceBinder: IBinder) {
                connected.set(true)
                val binder = serviceBinder as CombustionServiceBinder
                INSTANCE.serviceFlow.value = binder.getService()

                onServiceBound(INSTANCE)
                INSTANCE.onBoundInitList.forEach { initCallback ->
                    initCallback()
                }
                INSTANCE.onBoundInitList.clear()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                // Android disconnected service
                connected.set(false)
            }
        }

        /**
         * Instance property for the singleton
         */
        val instance: DeviceManager get() = INSTANCE

        /**
         * Initializes the singleton
         * @param application Application context.
         * @param onBound Optional lambda to be called when the service is connected to an Activity.
         */
        fun initialize(
            application: Application,
            settings: Settings = Settings(),
            onBound: (deviceManager: DeviceManager) -> Unit = { _ -> }
        ) {
            initializeOnce(application, settings, serviceConfig = null, onBound)
        }

        /**
         * Initializes the singleton, with a [ServiceConfig] that lets the service start, and
         * restart after Android kills the app's process, without the app's UI. Call it from
         * `Application.onCreate()`.
         * @param application Application context.
         * @param serviceConfig See [ServiceConfig].
         * @param onBound Optional lambda to be called when the service is connected to an Activity.
         */
        fun initialize(
            application: Application,
            settings: Settings,
            serviceConfig: ServiceConfig,
            onBound: (deviceManager: DeviceManager) -> Unit = { _ -> }
        ) {
            initializeOnce(application, settings, serviceConfig, onBound)
        }

        private fun initializeOnce(
            application: Application,
            settings: Settings,
            serviceConfig: ServiceConfig?,
            onBound: (deviceManager: DeviceManager) -> Unit,
        ) {
            if (!initialized.getAndSet(true)) {
                appContext = application.applicationContext
                onServiceBound = onBound
                this.serviceConfig = serviceConfig
                INSTANCE = DeviceManager(settings)
            }
        }

        /**
         * Starts [CombustionService] from a broadcast receiver in the background, if a
         * [ServiceConfig] was passed to [initialize]; [reason] is for the log.
         */
        internal fun startServiceFromBackground(reason: String) {
            if (serviceConfig == null) {
                Log.i(
                    LOG_TAG,
                    "$reason: service not started, no ServiceConfig passed to initialize()",
                )
                return
            }
            try {
                startService(notification = null, startedInBackground = true)
            } catch (e: RuntimeException) {
                // A crash here, in the background, would take down the app.
                Log.w(LOG_TAG, "$reason: Android refused to start the service", e)
            }
        }

        /** The settings passed to [initialize], or null if it hasn't been called. */
        internal val settingsIfInitialized: Settings?
            get() = if (initialized.get()) INSTANCE.settings else null

        /**
         * Called by [CombustionService] when Android restarted it after killing the app's process,
         * so [bindCombustionService] and [stopCombustionService] work on it as on a started one.
         */
        internal fun onServiceRestarted() {
            _serviceRunning.value = true
        }

        /**
         * Called by [CombustionService] when a service no app waited on (restarted by Android, or
         * started by [startServiceFromBackground]) stops itself because it can't become a
         * foreground service, so the app's next [startCombustionService] starts it. Forgets that
         * it was running, so it isn't retried at the next reboot or update; the app may not see
         * [serviceRunning] change, as a refused restart sets it back within the same call.
         */
        internal fun onServiceStoppedItself(context: Context) {
            _serviceRunning.value = false
            // The service's context, as this may run before the app called initialize().
            ServiceRestartRecord.clear(context)
        }

        /**
         * Sets the latest firmware for each product, used to recover a device that is stuck in
         * its bootloader. Can be called at any time, also before the service starts.
         */
        fun setLatestFirmware(latestFirmware: Map<DfuProductType, Uri>) {
            CombustionService.latestFirmware = latestFirmware
        }

        /**
         * Starts the Combustion Android Service as a Foreground Service.
         * Must be called before binding service with [bindCombustionService].
         *
         * @param notification Optional notification for the service.  If provided the service is run
         *  in the foreground. If null and a [ServiceConfig] was passed to [initialize], the
         *  service is run in the foreground with the config's notification.
         * @return notification ID. If the service is already running, the [ServiceConfig]'s
         *  notification ID, or 0 without a config.
         * @throws RuntimeException if Android refuses to start it, e.g.
         *  `ForegroundServiceStartNotAllowedException` when started from the background on
         *  Android 12+. The service then isn't running, and a later call may try again.
         */
        fun startCombustionService(
            notification: Notification?,
            dfuNotificationTarget: Class<out Activity?>? = null,
            latestFirmware: Map<DfuProductType, Uri> = emptyMap(),
            onServiceStarted: (() -> Unit)? = null,
        ): Int = startService(
            notification,
            dfuNotificationTarget,
            latestFirmware,
            onServiceStarted,
            startedInBackground = false,
        )

        private fun startService(
            notification: Notification?,
            dfuNotificationTarget: Class<out Activity?>? = null,
            latestFirmware: Map<DfuProductType, Uri> = emptyMap(),
            onServiceStarted: (() -> Unit)? = null,
            startedInBackground: Boolean,
        ): Int {
            if (!_serviceRunning.compareAndSet(expect = false, update = true)) {
                Log.w(LOG_TAG, "Start Service: service already started")
                return serviceConfig?.notificationId ?: 0
            }

            if (DebugSettings.DEBUG_LOG_SERVICE_LIFECYCLE) {
                Log.d(LOG_TAG, "Start Service")
            }

            // Recorded before the start, so a stop racing it always clears the record.
            if (serviceConfig?.restartIfKilled == true) {
                ServiceRestartRecord.onServiceStarted(appContext)
            }
            return try {
                CombustionService.start(
                    appContext,
                    notification,
                    dfuNotificationTarget,
                    INSTANCE.settings,
                    latestFirmware,
                    onServiceStarted,
                    startedInBackground,
                )
            } catch (e: RuntimeException) {
                _serviceRunning.value = false
                ServiceRestartRecord.clear(appContext)
                throw e
            }
        }

        /**
         * Binds to the Combustion Android Service.
         * Must be called after starting service with [startCombustionService].
         */
        fun bindCombustionService() {
            if (!_serviceRunning.value) {
                Log.e(
                    LOG_TAG,
                    "Binding Service: service not running; call startCombustionService() first"
                )
                return
            }

            if (bindingInProgress.get()) {
                Log.w(LOG_TAG, "Binding Service: already binding or bound")
                return
            }
            bindingInProgress.set(true)

            if (DebugSettings.DEBUG_LOG_SERVICE_LIFECYCLE) {
                Log.d(LOG_TAG, "Binding Service")
            }

            CombustionService.bind(appContext, connection)
        }

        /**
         * Unbinds from the Combustion Android Service.
         * Must be called before stopping service with [stopCombustionService].
         * @return true if the service was unbound, false otherwise.
         */
        fun unbindCombustionService(): Boolean {
            if (!bindingInProgress.get()) {
                Log.w(LOG_TAG, "Unbinding Service: not bound")
                return false
            }
            bindingInProgress.set(false)
            // app voluntarily terminated the connection
            connected.set(false)

            if (DebugSettings.DEBUG_LOG_SERVICE_LIFECYCLE) {
                Log.d(LOG_TAG, "Unbinding Service")
            }

            appContext.unbindService(connection)
            return true
        }

        /**
         * Stops the Combustion Android Service.
         * Must be called after unbinding service with [unbindCombustionService].
         * @return true if the service was stopped, false otherwise.
         */
        fun stopCombustionService(): Boolean {
            if (!_serviceRunning.value) {
                // Android may have stopped it, e.g. by killing the process; the app still wants it
                // to stay stopped.
                if (initialized.get()) {
                    ServiceRestartRecord.clear(appContext)
                }
                Log.w(LOG_TAG, "stopCombustionService: already stopped")
                return false
            }
            if (bindingInProgress.get() || connected.get()) {
                Log.e(LOG_TAG, "stopCombustionService: must unbind first")
                return false
            }
            _serviceRunning.value = false
            // Stopped on purpose, so a reboot or an update doesn't bring it back.
            ServiceRestartRecord.clear(appContext)

            if (DebugSettings.DEBUG_LOG_SERVICE_LIFECYCLE) {
                Log.d(LOG_TAG, "Stopping Service")
            }

            // we might run into situations where the service isn't fully started
            // by the time we reach this call since the operation is asynchronous.
            // do our best effort to stop the service, and log a message if we fall
            // into this occasional situation.
            try {
                CombustionService.stop(appContext)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Exception stopping service ${e.stackTrace}")
            }

            INSTANCE.serviceFlow.value = null
            return true
        }
    }

    /**
     * Return true if the default Bluetooth adapter is enabled, false otherwise.
     */
    val bluetoothIsEnabled: Boolean
        get() {
            return NetworkManager.instance.bluetoothAdapterEnabled
        }

    /**
     * True if scanning for thermometers.  False otherwise.
     */
    val scanningForProbes: Boolean
        get() {
            return NetworkManager.instance.deviceDiscoveryModeEnabled
        }

    /**
     * True if in DFU mode. False otherwise.
     */
    val dfuModeIsEnabled: Boolean
        get() {
            return NetworkManager.instance.dfuModeEnabled
        }

    @Deprecated(
        message = "discoveredProbesFlow is deprecated, use deviceInProximityFlow instead.",
        replaceWith = ReplaceWith("discoveredDevicesFlow"),
        level = DeprecationLevel.WARNING,
    )
    @Suppress("DEPRECATION")
    val discoveredProbesFlow: SharedFlow<ProbeDiscoveredEvent>
        get() {
            return discoveredDevicesFlow.mapNotNull {
                when (it) {
                    is DeviceDiscoveryEvent.ProbeDiscovered -> ProbeDiscoveredEvent.ProbeDiscovered(
                        it.serialNumber
                    )

                    is DeviceDiscoveryEvent.ProbeRemoved -> ProbeDiscoveredEvent.ProbeRemoved(it.serialNumber)
                    is DeviceDiscoveryEvent.DevicesCleared -> ProbeDiscoveredEvent.DevicesCleared
                    else -> null
                }
            }.shareIn(appApiScope, SharingStarted.Lazily)
        }

    /**
     * Kotlin flow for collecting [DeviceDiscoveryEvent] that occur when the service
     * is scanning for devices.  This is a hot flow.
     *
     * @see DeviceDiscoveryEvent
     */
    val discoveredDevicesFlow: SharedFlow<DeviceDiscoveryEvent>
        get() {
            return NetworkManager.discoveredDevicesFlow
        }


    @Deprecated(
        message = "deviceProximityFlow is deprecated, use deviceInProximityFlow instead.",
        replaceWith = ReplaceWith("deviceInProximityFlow"),
        level = DeprecationLevel.WARNING,
    )
    @Suppress("DEPRECATION")
    val deviceProximityFlow: SharedFlow<DeviceDiscoveredEvent>
        get() {
            return deviceInProximityFlow.mapNotNull {
                when (it) {
                    is DeviceInProximityEvent.ProbeDiscovered -> DeviceDiscoveredEvent.ProbeDiscovered(
                        it.serialNumber
                    )

                    is DeviceInProximityEvent.NodeDiscovered -> DeviceDiscoveredEvent.NodeDiscovered(
                        it.serialNumber
                    )

                    is DeviceInProximityEvent.DevicesCleared -> DeviceDiscoveredEvent.DevicesCleared
                    else -> null
                }
            }.shareIn(appApiScope, SharingStarted.Lazily)
        }

    /**
     * Kotlin flow for collecting [DeviceInProximityEvent] that occur when the service encounters a
     * device that is in proximity. To receive updates to the proximity value, collect on the
     * [deviceSmoothedRssiFlow]. This is a hot flow.
     *
     * Note that this flow will emit events for all devices in proximity, disregarding any allowlist
     * information.
     */
    val deviceInProximityFlow: SharedFlow<DeviceInProximityEvent>
        get() {
            return NetworkManager.deviceProximityFlow
        }

    /**
     * Kotlin flow for collecting NetworkState
     *
     * @see NetworkEvent
     */
    val networkFlow: StateFlow<NetworkState>
        get() {
            return NetworkManager.networkStateFlow
        }

    /**
     * Kotlin flow for collecting GenericNodeRequest messages that are sent from nodes.
     */
    val genericNodeRequestFlow: SharedFlow<NodeUARTMessage>
        get() {
            return NetworkManager.genericNodeMessageFlow
        }

    /**
     * Returns a list of device serial numbers, consisting of all probes that have been
     * discovered.
     */
    val discoveredProbes: List<String>
        get() {
            return NetworkManager.instance.discoveredProbes
        }

    /**
     * Returns a list of device serial numbers, consisting of all gauges that have been
     * discovered.
     */
    val discoveredGauges: List<String>
        get() {
            return NetworkManager.instance.discoveredGauges
        }

    /**
     * Returns a list of device serial numbers, consisting of all engines that have been
     * discovered.
     */
    val discoveredEngines: List<String>
        get() {
            return NetworkManager.instance.discoveredEngines
        }

    /**
     * Returns a list of node serial numbers, consisting of all nodes that have been discovered.
     * This will exclude any probe devices.
     */
    val discoveredWiFiNodes: List<String>
        get() {
            return NetworkManager.instance.discoveredWiFiNodes
        }

    @Deprecated(
        message = "discoveredNodesFlow is deprecated because the name does not specify it is only for Wi-Fi-capable nodes. " +
                "Use discoveredWiFiNodesFlow instead.",
        replaceWith = ReplaceWith("discoveredWiFiNodesFlow"),
        level = DeprecationLevel.WARNING,
    )
    val discoveredNodesFlow: StateFlow<List<String>>
        get() = discoveredWiFiNodesFlow

    /**
     * Returns a stateFlow of a list of node serial numbers, consisting of all nodes that have been discovered that support WiFi.
     * This will exclude any probe devices.
     */
    val discoveredWiFiNodesFlow: StateFlow<List<String>>
        get() {
            val initial: List<String> =
                NetworkManager.instanceFlow.value?.discoveredWiFiNodesFlow?.value ?: emptyList()

            return NetworkManager.instanceFlow
                .flatMapLatest { mgr ->
                    mgr?.discoveredWiFiNodesFlow ?: flowOf(emptyList())
                }
                .stateIn(
                    scope = appApiScope,
                    started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
                    initialValue = initial,
                )
        }

    /**
     * Returns a flow of [AnalyticsEvent], tracked analytics events.
     * Note, flow does not suspend and discards old events.
     */
    val analyticsFlow: SharedFlow<AnalyticsEvent>
        get() = AnalyticsTracker.instance.eventFlow

    /**
     * Returns a flow of [ExceptionEvent], tracked analytics exception events.
     * Note, flow does not suspend and discards old events.
     */
    val analyticsExceptionsFlow: SharedFlow<ExceptionEvent>
        get() = AnalyticsTracker.instance.exceptionEventFlow

    /**
     * Returns a flow of [SilenceAlarmsRequest], requests from MeatNet devices to silence alarms in app.
     */
    val silenceAlarmsRequestFlow: SharedFlow<SilenceAlarmsRequest>
        get() = NetworkManager.instanceFlow
            .flatMapLatest { mgr ->
                // If there's no manager yet, placeholder flow
                mgr?.silenceAlarmsRequestFlow?.distinctUntilChanged() ?: emptyFlow()
            }
            .shareIn(
                scope = appApiScope,
                started = SharingStarted.Lazily,
            )

    /**
     * Observe ProbeIDs that are not currently assigned to an active device.
     */
    val availableProbeIDs: StateFlow<List<ProbeID>> = NetworkManager.instanceFlow
        .flatMapLatest { mgr ->
            mgr?.availableProbeIDs ?: flowOf(ProbeID.entries)
        }
        .stateIn(
            scope = appApiScope,
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
            initialValue = ProbeID.entries,
        )

    /**
     * Observe GaugeIDs that are not currently assigned to an active device.
     */
    val availableGaugeIDs: StateFlow<List<GaugeID>> = NetworkManager.instanceFlow
        .flatMapLatest { mgr ->
            mgr?.availableGaugeIDs ?: flowOf(GaugeID.entries)
        }
        .stateIn(
            scope = appApiScope,
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
            initialValue = GaugeID.entries,
        )

    /**
     * Runs [onInitialized] once the NetworkManager is initialized. Calls whose completion handler
     * must be called on the main thread (see the class KDoc) use [sendCommand] instead.
     */
    private fun doWhenNetworkManagerInitialized(onInitialized: suspend (NetworkManager) -> Unit) {
        appApiScope.launch {
            NetworkManager.instanceFlow.first { it != null }?.let {
                onInitialized(it)
            } ?: run {
                throw IllegalStateException("NetworkManager was not initialized")
            }
        }
    }

    /**
     * Runs [command] once the NetworkManager is initialized, giving it [completionHandler] wrapped
     * so that it's called on the main thread.
     */
    private fun sendCommand(
        completionHandler: (Boolean) -> Unit,
        command: (NetworkManager, (Boolean) -> Unit) -> Unit,
    ) {
        val mainThreadHandler = completionHandler.deliveredOnMainThread(appApiScope)
        doWhenNetworkManagerInitialized { command(it, mainThreadHandler) }
    }

    private fun doWhenServiceInitialized(onInitialized: suspend (CombustionService) -> Unit) {
        appApiScope.launch {
            serviceFlow.first { it != null }?.let {
                onInitialized(it)
            } ?: run {
                throw IllegalStateException("CombustionService was not initialized")
            }
        }
    }

    /**
     * Registers a lambda to be called by the DeviceManager upon binding with the
     * Combustion Service and completing initialization.
     *
     * @param callback Lambda to be called by the Device Manager upon completing initialization.
     */
    fun registerOnBoundInitialization(callback: () -> Unit) {
        // if service is already connected, then run the callback right away.
        if (connected.get()) {
            callback()
        }
        // otherwise queue the callback to be run when the service is bound.
        else {
            onBoundInitList.add(callback)
        }
    }

    @Deprecated(
        message = "startScanningForProbes is deprecated, use startScanningForDevices instead.",
        replaceWith = ReplaceWith("startScanningForDevices"),
        level = DeprecationLevel.WARNING
    )
    fun startScanningForProbes(): Boolean = startScanningForDevices()

    /**
     * Starts scanning for devices.  Will generate a [DeviceDiscoveryEvent]
     * to the [discoveredDevicesFlow] property.
     *
     * @return true if scanning has started, false otherwise.
     *
     * @see discoveredDevicesFlow
     * @see DeviceDiscoveryEvent
     */
    fun startScanningForDevices(): Boolean {
        return NetworkManager.instance.enableDeviceDiscovery()
    }

    @Deprecated(
        message = "setProbeAllowlist is deprecated, use setDeviceAllowList instead.",
        replaceWith = ReplaceWith("setDeviceAllowList"),
        level = DeprecationLevel.WARNING
    )
    fun setProbeAllowlist(allowlist: Set<String>?) {
        setDeviceAllowList(allowlist)
    }

    /**
     * Sets the list of devices that the framework will publish data for to [allowlist]. A
     * discovery event will be emitted to [discoveredDevicesFlow] for every device in the list that
     * isn't currently in the internal list maintained by the framework.
     *
     * Passing null for [allowlist] will cause all devices to be published.
     */
    fun setDeviceAllowList(allowlist: Set<String>?) {
        doWhenNetworkManagerInitialized {
            it.setDeviceAllowlist(allowlist)
        }
    }

    @Deprecated(
        message = "setProbeAllowlist is deprecated, use setDeviceAllowList instead.",
        replaceWith = ReplaceWith("setDeviceAllowList"),
        level = DeprecationLevel.WARNING
    )
    val probeAllowlist: Set<String>?
        get() = deviceAllowlist

    /**
     * Returns the current device allowlist.
     */
    val deviceAllowlist: Set<String>?
        get() {
            return NetworkManager.instance.deviceAllowlist
        }


    @Deprecated(
        message = "stopScanningForProbes is deprecated, use stopScanningForDevices instead.",
        replaceWith = ReplaceWith("stopScanningForDevices"),
        level = DeprecationLevel.WARNING
    )
    fun stopScanningForProbes(): Boolean = stopScanningForDevices()

    /**
     * Stops scanning for devices.  Will generate a [DeviceDiscoveryEvent]
     * to the [discoveredDevicesFlow] property.
     *
     * @return true if scanning has stopped, false otherwise.
     *
     * @see discoveredDevicesFlow
     * @see DeviceDiscoveryEvent
     */
    fun stopScanningForDevices(): Boolean {
        return NetworkManager.instance.disableDeviceDiscovery()
    }

    /**
     * Keeps scanning for devices at full speed while [enabled], so that finding devices and
     * their signal strength stay responsive. Without it, Android slows down a scan that has run
     * for a few minutes. Turn it on while the app is on screen and off in the background, where
     * the slower scan saves power. Off by default.
     */
    fun setFastScanning(enabled: Boolean) {
        fastScanning.value = enabled
    }

    /**
     * Asks the user to approve that the framework starts [CombustionService] when devices come
     * nearby (see [setDevicesThatStartServiceWhenNearby]), even if the app isn't running. One
     * approval covers all devices; Android's dialog names the probe, gauge or engine
     * [serialNumber], which has to be advertising nearby while the user is asked, and seen
     * directly (not only through a Node).
     *
     * Needs Android 12 or later. [onResult] first gets
     * [ApprovalForServiceStartWhenDevicesNearbyResult.ApprovalNeeded], whose `intentSender` the
     * app launches to ask the user, passing the result code to
     * [onApprovalForServiceStartWhenDevicesNearbyResult]. Then [onResult] gets
     * [ApprovalForServiceStartWhenDevicesNearbyResult.Approved] or
     * [ApprovalForServiceStartWhenDevicesNearbyResult.Failed]. One request at a time: a new one
     * fails the pending one, so launch only the newest request's dialog. Call on the main thread;
     * [onResult] is called on it.
     */
    fun requestApprovalForServiceStartWhenDevicesNearby(
        serialNumber: String,
        onResult: (ApprovalForServiceStartWhenDevicesNearbyResult) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return onResult(
                ApprovalForServiceStartWhenDevicesNearbyResult.Failed("Needs Android 12 or later")
            )
        }
        // Without it, Android never answers the request.
        val packageManager = appContext.packageManager
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)) {
            return onResult(
                ApprovalForServiceStartWhenDevicesNearbyResult.Failed("No companion device support")
            )
        }
        val address = directAddress(serialNumber) ?: return onResult(
            ApprovalForServiceStartWhenDevicesNearbyResult.Failed(
                "$serialNumber hasn't been seen directly"
            )
        )
        companionApproval.request(address, onResult)
    }

    /**
     * Passes the result code of the approval launched for
     * [ApprovalForServiceStartWhenDevicesNearbyResult.ApprovalNeeded]. Call on the main thread.
     */
    fun onApprovalForServiceStartWhenDevicesNearbyResult(resultCode: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            companionApproval.onApprovalResult(resultCode)
        }
    }

    /**
     * Whether the user's approval from [requestApprovalForServiceStartWhenDevicesNearby] exists.
     * Android removes it when the app's data is cleared, and the user can remove it in Android's
     * settings. Always false before Android 12.
     */
    fun hasApprovalForServiceStartWhenDevicesNearby(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && companionApproval.exists()

    /**
     * Withdraws the approval from [requestApprovalForServiceStartWhenDevicesNearby], leaving the
     * app's other companion devices alone. Without it, devices coming nearby no longer start the
     * service, unless the app holds such a companion device of its own; to stop scanning for them
     * too, pass no devices to [setDevicesThatStartServiceWhenNearby]. Does nothing before Android
     * 12, which needs no approval; there, only passing no devices stops the wake-ups.
     */
    fun removeApprovalForServiceStartWhenDevicesNearby() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            companionApproval.removeAll()
        }
    }

    /**
     * Sets the probes, gauges and engines ([devices], serial number to type) that start
     * [CombustionService] when they come nearby, even if the app isn't running, replacing the
     * previous set; none stops it. Android scans for them in the background, also after a reboot or
     * an app update. Bluetooth being off at a reboot, or turned off later, can drop the scan until
     * the next call; phones whose Bluetooth chip can't filter scans get no scan. Starting the
     * service also needs a [ServiceConfig] passed to [initialize] and, on Android 12 and later, the
     * approval from [requestApprovalForServiceStartWhenDevicesNearby]. On Android 8 to 11, matches
     * arrive in the background only with location permission (and background location permission on
     * Android 10 and 11). Other device types are ignored. Needs Android 8 or later.
     */
    fun setDevicesThatStartServiceWhenNearby(devices: Map<String, CombustionProductType>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ServiceStartWhenDevicesNearbyScan.setDevices(appContext, devices)
        }
    }

    /**
     * Whether [requestApprovalForServiceStartWhenDevicesNearby] can ask for the probe, gauge or
     * engine [serialNumber]: the phone has heard it directly, not only through a Node.
     */
    fun canRequestApprovalForServiceStartWhenDevicesNearby(serialNumber: String): Boolean =
        directAddress(serialNumber) != null

    // The device's own Bluetooth address, known once the phone has heard it directly rather than
    // only through a Node.
    private fun directAddress(serialNumber: String): String? {
        val network = NetworkManager.instanceFlow.value ?: return null
        val device: SpecializedDevice? = network.probeState(serialNumber)
            ?: network.gaugeState(serialNumber)
            ?: network.engineState(serialNumber)
        return device?.mac?.takeIf { it.isNotEmpty() }?.uppercase()
    }

    /**
     * Retrieves the Kotlin flow for collecting Probe state updates for the specified
     * probe serial number.  Note, this is a hot flow.
     *
     * @param serialNumber the serial number of the probe.
     * @return Kotlin flow for collecting Probe state updates.
     *
     * @see Probe
     */
    fun probeFlow(serialNumber: String): StateFlow<Probe>? {
        return NetworkManager.instance.probeFlow(serialNumber)
    }

    /**
     * Retrieves the current probe state for the specified probe serial number.
     *
     * @param serialNumber the serial number of the probe.
     * @return current ProbeState of the probe.
     *
     * @see Probe
     */
    fun probe(serialNumber: String): Probe? {
        return NetworkManager.instance.probeState(serialNumber)
    }

    /**
     * Retrieves the Kotlin flow for collecting Gauge state updates for the specified
     * probe serial number.  Note, this is a hot flow.
     *
     * @param serialNumber the serial number of the gauge.
     * @return Kotlin flow for collecting Gauge state updates.
     *
     * @see Gauge
     */
    fun gaugeFlow(serialNumber: String): StateFlow<Gauge>? {
        return NetworkManager.instance.gaugeFlow(serialNumber)
    }

    /**
     * Retrieves the current probe state for the specified probe serial number.
     *
     * @param serialNumber the serial number of the probe.
     * @return current ProbeState of the probe.
     *
     * @see Gauge
     */
    fun gauge(serialNumber: String): Gauge? {
        return NetworkManager.instance.gaugeState(serialNumber)
    }

    /**
     * Retrieves the Kotlin flow for collecting Engine state updates for the specified
     * probe serial number.  Note, this is a hot flow.
     *
     * @param serialNumber the serial number of the engine.
     * @return Kotlin flow for collecting Engine state updates.
     *
     * @see Engine
     */
    fun engineFlow(serialNumber: String): StateFlow<Engine>? {
        return NetworkManager.instance.engineFlow(serialNumber)
    }

    /**
     * Retrieves the current probe state for the specified probe serial number.
     *
     * @param serialNumber the serial number of the probe.
     * @return current ProbeState of the probe.
     *
     * @see Engine
     */
    fun engine(serialNumber: String): Engine? {
        return NetworkManager.instance.engineState(serialNumber)
    }

    /**
     * Retrieves the Kotlin flow for collecting current smoothed RSSI value updates for the device
     * with serial number [serialNumber]. Note that the value retrieved from this flow disregards
     * MeatNet connections--you may have a MeatNet connection to this device, but if the device
     * itself is nearly out of range, this flow may have a very low value, may not be updating at
     * all, or may emit null to indicate that the device is out of range.
     *
     * The rate that this flow updates is dependent on the frequency with which we receive
     * advertising data, which can come in more or less frequently if the probe is in instant read
     * mode or not.
     *
     * This flow is guaranteed to exist if a [DeviceInProximityEvent.ProbeDiscovered] event is flowed
     * from [deviceInProximityFlow] for [serialNumber].
     */
    fun deviceSmoothedRssiFlow(serialNumber: String): StateFlow<Double?> {
        val initial = NetworkManager.instanceFlow.value?.deviceSmoothedRssiFlow(serialNumber)?.value
        return NetworkManager.instanceFlow
            .flatMapLatest { mgr ->
                mgr?.deviceSmoothedRssiFlow(serialNumber) ?: flowOf<Double?>(null)
            }
            .stateIn(
                scope = appApiScope,
                started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
                initialValue = initial,
            )
    }

    /**
     * Initiates a BLE connection to the probe with the specified serial number.  Upon
     * connection the probe's connection state is update and that state change is
     * produced to the probe's state update flow.
     *
     * @param serialNumber the serial number of the probe.
     * @return true if the connection process was started, false otherwise.
     *
     * @see Probe
     * @see Probe.connectionState
     * @see DeviceConnectionState.CONNECTED
     * @see DeviceConnectionState.CONNECTING
     * @see probeFlow
     */
    fun connect(serialNumber: String) {
        doWhenNetworkManagerInitialized {
            it.connect(serialNumber)
        }
    }

    /**
     * Initiates a BLE disconnection from the probe with the specified serial number.  Upon
     * disconnection the probe's connection state is updated and that state change
     * is produced to the probe's state update flow.
     *
     * MeatNet Nodes held with [connectToNode] stay connected until [disconnectFromNode], including
     * the Node of a gauge or engine disconnected here.
     *
     * @param serialNumber the serial number of the probe.
     * @return true if the connection process was started, false otherwise.
     *
     * @see Probe
     * @see Probe.connectionState
     * @see DeviceConnectionState.DISCONNECTED
     * @see DeviceConnectionState.DISCONNECTING
     * @see probeFlow
     */
    fun disconnect(serialNumber: String) {
        doWhenNetworkManagerInitialized {
            it.disconnect(serialNumber)
        }
    }

    /**
     * Initiates a record transfer from the device to the service for the specified serial
     * number.  The upload state and progress are observed as state changes to the probes state.
     * A record transfer from a probe can only be started when it is connected.
     *
     * @param serialNumber the serial number of the probe.
     *
     * @see Probe
     * @see Probe.uploadState
     * @see ProbeUploadState.ProbeUploadNeeded
     * @see ProbeUploadState.ProbeUploadInProgress
     * @see ProbeUploadState.ProbeUploadComplete
     * @see ProbeUploadState.Unavailable
     * @see probeFlow
     */
    fun startRecordTransfer(serialNumber: String) {
        LogManager.instance.requestLogsFromDevice(serialNumber)
    }

    /**
     * Retrieves the current temperature log as a list of LoggedDataPoint for the specified
     * serial number.
     *
     * @param serialNumber the serial number of the device.
     * @return list of LoggedDataPoint.
     *
     * @see LoggedDataPoint
     */
    fun exportLogsForDevice(serialNumber: String): List<LoggedDataPoint>? {
        return LogManager.instance.exportLogsForDevice(serialNumber)
    }

    /**
     * Retrieves the current temperature log as a list of LoggedProbeDataPoint for the specified
     * serial number.
     *
     * @param serialNumber the serial number of the probe.
     * @return list of LoggedProbeDataPoint.
     *
     * @see LoggedProbeDataPoint
     */
    fun exportLogsForProbe(serialNumber: String): List<LoggedProbeDataPoint>? {
        return LogManager.instance.exportLogsForProbe(serialNumber)
    }

    /**
     * Retrieves the current temperature log as a list of LoggedGaugeDataPoint for the specified
     * serial number.
     *
     * @param serialNumber the serial number of the gauge.
     * @return list of LoggedGaugeDataPoint.
     *
     * @see LoggedGaugeDataPoint
     */
    fun exportLogsForGauge(serialNumber: String): List<LoggedGaugeDataPoint>? {
        return LogManager.instance.exportLogsForGauge(serialNumber)
    }

    /**
     * Retrieves the current temperature log as a list of [LoggedDataPoint]s, organized by
     * session, for the specified serial number.
     *
     * @param serialNumber the serial number of the device.
     * @return list of list of LoggedDataPoint.
     *
     * @see LoggedDataPoint
     */
    fun exportLogsForDeviceBySession(serialNumber: String): List<List<LoggedDataPoint>>? {
        return LogManager.instance.exportLogsForDeviceBySession(serialNumber)
    }

    /**
     * Retrieves the logged data points of session [sessionId] of the specified serial number,
     * with sequence numbers in [ranges]. Unlike [exportLogsForDeviceBySession], this only copies
     * those data points, so its cost doesn't grow with the length of the log.
     *
     * If the log holds more than one session with ID [sessionId], the most recent one is used.
     * That happens if the device goes back to an earlier session ID, e.g. A, B, then A again.
     *
     * @param serialNumber the serial number of the device.
     * @param sessionId the ID of the session.
     * @param ranges the sequence numbers to include. They may be unsorted and overlap.
     * @return the data points, in sequence number order and each once; empty if there are none in
     * [ranges], or null if the device or the session isn't in the log.
     *
     * @see LoggedDataPoint
     */
    fun exportLogsForDeviceSessionInRanges(
        serialNumber: String,
        sessionId: UInt,
        ranges: List<UIntRange>,
    ): List<LoggedDataPoint>? {
        return LogManager.instance.exportLogsForDeviceSessionInRanges(
            serialNumber = serialNumber,
            sessionId = sessionId,
            ranges = ranges,
        )
    }

    /**
     * Retrieves the current temperature log as a comma separate value string with header.
     *
     * @param serialNumber Serial number to export
     * @param appNameAndVersion Name and version to include in the CSV header
     * @param sessionNotes Notes to include in the CSV, keyed by [LoggedDataPoint.sequenceNumber].
     * The caller is responsible for matching notes to sequence numbers (e.g. by timestamp) and
     * for ensuring each value is already CSV-safe: this function does not escape commas, quotes,
     * or newlines, so values must not contain them unless already escaped per RFC 4180.
     * @return Pair: first is suggested name for the exported file, second is the CSV data.
     */
    fun exportLogsForDeviceAsCsv(
        serialNumber: String,
        appNameAndVersion: String,
        sessionNotes: Map<UInt, String> = emptyMap(),
    ): Pair<String, String> {
        val gauge = gauge(serialNumber)
        return if (gauge != null) {
            val logs = exportLogsForGauge(serialNumber)
            gaugeDataToCsv(gauge, logs, appNameAndVersion, sessionNotes)
        } else {
            val probe = probe(serialNumber)
            val logs = exportLogsForProbe(serialNumber)
            probeDataToCsv(probe, logs, appNameAndVersion, sessionNotes)
        }
    }

    /**
     * Retrieves the number of records downloaded  from the probe and available in the
     * log buffer.
     *
     * @param serialNumber the serial number of the probe.
     * @return Count of downloaded records
     */
    fun recordsDownloaded(serialNumber: String): Int {
        return LogManager.instance.recordsDownloaded(serialNumber)
    }

    /**
     * Retrieves the wall clock timestamp for the first record retrieved from the device
     * in the log buffer, or default Date() if no logs have been retrieved.
     *
     * @param serialNumber the serial number of the probe.
     * @return Timestamp or default Date()
     */
    fun logStartTimestampForDevice(serialNumber: String): Date {
        return LogManager.instance.logStartTimestampForDevice(serialNumber)
    }

    /**
     * Retrieves the current temperature log as a Kotlin flow of LoggedProbeDataPoint for
     * the specified serial number.  All logs previously transferred are produced to the flow
     * and new log records are produced to the flow as they are retrieved in real-time from
     * the probe.
     *
     * @param serialNumber the serial number of the probe.
     * @param includeHistory emits out the entire log history before starting updates in real-time.
     * @return Kotlin flow of LoggedProbeDataPoint for the probe.
     *
     * @see LoggedProbeDataPoint
     */
    fun createLogFlowForDevice(
        serialNumber: String,
        includeHistory: Boolean = true
    ): Flow<LoggedDataPoint> {
        return LogManager.instance.createLogFlowForDevice(serialNumber, includeHistory)
    }

    /**
     * Clears all probes, logged data from the DeviceManager.  Closes all active connections
     * and disposes related resources.
     */
    fun clearDevices() {
        doWhenNetworkManagerInitialized {
            it.clearDevices()
            LogManager.instance.clear()
        }
    }

    /**
     * Creates a simulated probe.  The simulated probe will generate events to the
     * discoveredDevicesFlow.  The simulated probe has a state flow that can be collected
     * use the probeFlow method.
     *
     * @see DeviceDiscoveryEvent
     * @see discoveredDevicesFlow
     * @see probeFlow
     */
    fun addSimulatedProbe(serialNumber: String? = null, completionHandler: (String) -> Unit = {}) {
        doWhenNetworkManagerInitialized {
            it.addSimulatedProbe(
                serialNumber = serialNumber,
                completionHandler = completionHandler.deliveredOnMainThread(appApiScope),
            )
        }
    }

    /**
     * Creates a simulated gauge. The simulated gauge will generate events to the
     * discoveredDevicesFlow.  The simulated gauge has a state flow that can be collected
     * use the gaugeFlow method.
     *
     * @see DeviceDiscoveryEvent
     * @see discoveredDevicesFlow
     * @see gaugeFlow
     */
    fun addSimulatedGauge(serialNumber: String? = null, completionHandler: (String) -> Unit = {}) {
        doWhenNetworkManagerInitialized {
            it.addSimulatedGauge(
                serialNumber = serialNumber,
                completionHandler = completionHandler.deliveredOnMainThread(appApiScope),
            )
        }
    }

    /**
     * Creates a simulated engine. The simulated engine will generate events to the
     * discoveredDevicesFlow.  The simulated engine has a state flow that can be collected
     * use the engineFlow method.
     *
     * @see DeviceDiscoveryEvent
     * @see discoveredDevicesFlow
     * @see engineFlow
     */
    fun addSimulatedEngine(
        serialNumber: String? = null,
        appMode: Boolean = true,
        completionHandler: (String) -> Unit = {},
    ) {
        doWhenNetworkManagerInitialized {
            it.addSimulatedEngine(
                serialNumber = serialNumber,
                appMode = appMode,
                completionHandler = completionHandler.deliveredOnMainThread(appApiScope),
            )
        }
    }

    /**
     * Sends a request to the device to the set the probe color. The completion handler will
     * be called when a response is received or after timeout.
     *
     * @param serialNumber the serial number of the probe.
     * @param color the color to set the probe.
     * @param completionHandler completion handler to be called operation is complete
     *
     */
    fun setProbeColor(
        serialNumber: String,
        color: ProbeColor,
        completionHandler: (Boolean) -> Unit
    ) {
        sendCommand(completionHandler) { network, onDone ->
            network.setProbeColor(serialNumber, color, onDone)
        }
    }

    /**
     * Sends a request to the device to the set the probe ID. The completion handler will
     * be called when a response is received or after timeout.
     *
     * @param serialNumber the serial number of the probe.
     * @param id the ID to set the probe.
     * @param completionHandler completion handler to be called operation is complete
     *
     */
    fun setProbeID(serialNumber: String, id: ProbeID, completionHandler: (Boolean) -> Unit) {
        sendCommand(completionHandler) { network, onDone ->
            network.setProbeID(serialNumber, id, onDone)
        }
    }

    /**
     * Sends a request to the device to set/change the set point temperature for the time to
     * removal prediction.  If a prediction is not currently active, it will be started.  If a
     * removal prediction is currently active, then the set point will be modified.  If another
     * type of prediction is active, then the probe will start predicting removal.
     *
     * @param serialNumber the serial number of the probe.
     * @param removalTemperatureC the target removal temperature in Celsius.
     * @param completionHandler completion handler to be called operation is complete
     */
    fun setRemovalPrediction(
        serialNumber: String,
        removalTemperatureC: Double,
        completionHandler: (Boolean) -> Unit
    ) {
        if (removalTemperatureC > MAXIMUM_PREDICTION_SETPOINT_CELSIUS || removalTemperatureC < MINIMUM_PREDICTION_SETPOINT_CELSIUS) {
            completionHandler.deliveredOnMainThread(appApiScope)(false)
            return
        }
        sendCommand(completionHandler) { network, onDone ->
            network.setRemovalPrediction(serialNumber, removalTemperatureC, onDone)
        }
    }

    /**
     * Sends a request to the device to set the prediction mode to none, stopping any active prediction.
     *
     * @param serialNumber the serial number of the probe.
     * @param completionHandler completion handler to be called operation is complete
     */
    fun cancelPrediction(serialNumber: String, completionHandler: (Boolean) -> Unit) {
        sendCommand(completionHandler) { network, onDone ->
            network.cancelPrediction(serialNumber, onDone)
        }
    }

    /**
     * Set the food safety configuration on the probe with the serial number [serialNumber] to
     * [foodSafeData], calling [completionHandler] with the success value on completion.
     */
    fun configureFoodSafe(
        serialNumber: String,
        foodSafeData: FoodSafeData,
        completionHandler: (Boolean) -> Unit
    ) {
        Log.i(LOG_TAG, "Setting food safe configuration: $foodSafeData")
        sendCommand(completionHandler) { network, onDone ->
            network.configureFoodSafe(serialNumber, foodSafeData, onDone)
        }
    }

    /**
     * Reset the food safety configuration on the probe with the serial number [serialNumber],
     * calling [completionHandler] with the success value on completion.
     */
    fun resetFoodSafe(serialNumber: String, completionHandler: (Boolean) -> Unit) {
        Log.i(LOG_TAG, "Resetting food safe configuration")
        sendCommand(completionHandler) { network, onDone ->
            network.resetFoodSafe(serialNumber, onDone)
        }
    }

    /**
     * Set powerMode on probe with the serial number [serialNumber] to
     * [powerMode], calling [completionHandler] with the success value on completion.
     */
    fun setPowerMode(
        serialNumber: String,
        powerMode: ProbePowerMode,
        completionHandler: (Boolean) -> Unit
    ) {
        Log.i(LOG_TAG, "Setting probe $serialNumber's powerMode to $powerMode")
        sendCommand(completionHandler) { network, onDone ->
            network.setPowerMode(serialNumber, powerMode, onDone)
        }
    }

    /**
     * Reset probe with the serial number [serialNumber],
     * calling [completionHandler] with the success value on completion.
     */
    fun resetProbe(serialNumber: String, completionHandler: (Boolean) -> Unit) {
        Log.i(LOG_TAG, "Resetting probe $serialNumber")
        sendCommand(completionHandler) { network, onDone ->
            network.resetProbe(serialNumber, onDone)
        }
    }

    /**
     * Set highLowAlarmStatus on probe with the serial number [serialNumber] to
     * [probeHighLowAlarmStatus], calling [completionHandler] with the success value on completion.
     */
    fun setProbeHighLowAlarmStatuses(
        serialNumber: String,
        probeHighLowAlarmStatus: ProbeHighLowAlarmStatus,
        completionHandler: (Boolean) -> Unit
    ) {
        Log.i(
            LOG_TAG,
            "Setting probe $serialNumber's highLowAlarmStatuses to $probeHighLowAlarmStatus"
        )
        sendCommand(completionHandler) { network, onDone ->
            network.setProbeHighLowAlarmStatus(serialNumber, probeHighLowAlarmStatus, onDone)
        }
    }

    /**
     * Sends a request to the device to the set the gauge ID. The completion handler will
     * be called when a response is received or after timeout.
     *
     * @param serialNumber the serial number of the gauge.
     * @param id the ID to set the gauge.
     * @param completionHandler completion handler to be called operation is complete
     *
     */
    fun setGaugeID(serialNumber: String, id: GaugeID, completionHandler: (Boolean) -> Unit) {
        sendCommand(completionHandler) { network, onDone ->
            network.setGaugeID(serialNumber, id, onDone)
        }
    }

    /**
     * Set highLowAlarmStatus on gauge with the serial number [serialNumber] to
     * [highLowAlarmStatus], calling [completionHandler] with the success value on completion.
     */
    fun setGaugeHighLowAlarmStatus(
        serialNumber: String,
        highLowAlarmStatus: HighLowAlarmStatus,
        completionHandler: (Boolean) -> Unit
    ) {
        Log.i(LOG_TAG, "Setting gauge $serialNumber's highLowAlarmStatus to $highLowAlarmStatus")
        sendCommand(completionHandler) { network, onDone ->
            network.setGaugeHighLowAlarmStatus(serialNumber, highLowAlarmStatus, onDone)
        }
    }

    /**
     * Silence alarms on all devices.
     */
    fun silenceAllAlarms(completionHandler: ((Boolean) -> Unit)?) {
        Log.i(LOG_TAG, "Silence all alarms")
        doWhenNetworkManagerInitialized {
            it.silenceAllAlarms(completionHandler?.deliveredOnMainThread(appApiScope))
        }
    }

    /**
     * Set temperature set point on engine with the serial number [serialNumber] to
     * [temperature], calling [completionHandler] with the success value on completion.
     */
    fun setEngineTemperatureSetPoint(
        serialNumber: String,
        temperature: SensorTemperature,
        completionHandler: (Boolean) -> Unit,
    ) {
        if (temperature.value > MAXIMUM_ENGINE_SETPOINT_CELSIUS ||
            temperature.value < MINIMUM_ENGINE_SETPOINT_CELSIUS
        ) {
            Log.w(
                LOG_TAG,
                "Engine $serialNumber's requested temperature set point $temperature is out of " +
                        "range [$MINIMUM_ENGINE_SETPOINT_CELSIUS, $MAXIMUM_ENGINE_SETPOINT_CELSIUS]C",
            )
            completionHandler.deliveredOnMainThread(appApiScope)(false)
            return
        }
        Log.i(LOG_TAG, "Setting engine $serialNumber's temperature set point to $temperature")
        sendCommand(completionHandler) { network, onDone ->
            network.setEngineTemperatureSetPoint(serialNumber, temperature, onDone)
        }
    }

    /**
     * Set control device of type [controlDeviceType] with serial number [controlSerialNumber] on
     * engine [serialNumber], calling [completionHandler] with the success value on completion.
     */
    fun setEngineControlDevice(
        serialNumber: String,
        controlDeviceType: CombustionProductType,
        controlSerialNumber: String,
        completionHandler: (Boolean) -> Unit,
    ) {
        Log.i(
            LOG_TAG,
            "Setting engine $serialNumber's control device to $controlSerialNumber of type $controlDeviceType",
        )
        sendCommand(completionHandler) { network, onDone ->
            network.setEngineControlDevice(
                serialNumber,
                controlDeviceType,
                controlSerialNumber,
                onDone,
            )
        }
    }

    /**
     * Clear control device set on engine [serialNumber],
     * calling [completionHandler] with the success value on completion.
     */
    fun clearEngineControlDevice(serialNumber: String, completionHandler: (Boolean) -> Unit) {
        setEngineControlDevice(
            serialNumber = serialNumber,
            controlDeviceType = CombustionProductType.PROBE, // can be Gauge too, as long as empty controlSerialNumber
            controlSerialNumber = "",
            completionHandler,
        )
    }

    // One flow per Node and table, however often the functions below are called: a new stateIn
    // per call would leave a sharing coroutine behind in appApiScope every time.
    private val nodeLinkedDevicesFlows = ConcurrentHashMap<String, StateFlow<List<NodeLinkingTableEntry>?>>()
    private val nodeUnlinkedDevicesFlows = ConcurrentHashMap<String, StateFlow<List<NodeLinkingTableEntry>?>>()
    private val nodeProximityLinkingFlows = ConcurrentHashMap<String, StateFlow<Boolean?>>()
    private val nodeFlowScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /**
     * [select]'s flow from the current NetworkManager, following it across re-initialization.
     * Shared eagerly, so its value stays current even while nothing collects it; there is one per
     * Node, so this is bounded by the number of Nodes, not the number of calls. Unconfined, so a
     * new value is passed on in the thread that set it: e.g. a table published before a read's
     * completion handler runs is already this flow's value inside that handler.
     */
    private fun <T> sharedNodeFlow(select: (NetworkManager) -> StateFlow<T?>): StateFlow<T?> =
        NetworkManager.instanceFlow.shareSelected(nodeFlowScope, select)


    /**
     * Every MeatNet Node (Display, Booster, Gauge, Engine) heard advertising, including ones that
     * have since gone out of range, sorted by device ID. Only populated when
     * [Settings.meatNetEnabled]. See [MeatNetNode].
     *
     * A Display or Booster on firmware that doesn't send Device Info advertisements has an empty
     * serial number here until the phone has connected to it.
     *
     * Shared eagerly, so its value is current even while nothing collects it.
     */
    val meatNetNodesFlow: StateFlow<List<MeatNetNode>> = NetworkManager.instanceFlow
        .flatMapLatest { mgr ->
            mgr?.meatNetNodesFlow ?: flowOf(emptyList())
        }
        .stateIn(
            scope = appApiScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList(),
        )

    /**
     * Keeps the phone connected to the MeatNet Node [serialNumber] (see [meatNetNodesFlow]) until
     * [disconnectFromNode] is called: connects now, reconnects whenever it's disconnected and
     * advertising again, and stops other disconnects from dropping it, including [disconnect] for
     * a gauge or engine that is this Node. The linking methods (e.g. [readNodeLinkedDevices]) need
     * the phone connected to the Node. iOS's `MeatNetNode.connect()`.
     *
     * Does nothing if no Node with this serial number has been heard. DFU mode disconnects held
     * Nodes too; they stay held, and reconnect when they advertise again after DFU mode ends.
     *
     * A Display or Booster on firmware before v2.4.0 doesn't advertise its serial number, so it's
     * in [meatNetNodesFlow] with an empty serial number, and can't be held, until the phone has
     * connected to it (for the framework's own use); its serial number is then remembered for as
     * long as the Node is listed. Such firmware also predates the linking commands (v2.6.0), so
     * holding it wouldn't make them work.
     *
     * Each held Node uses one of the phone's Bluetooth connections, which Android limits (often to
     * about 7, depending on the device) and shares with the probes, gauges and engines the
     * framework connects to, so hold only the Nodes needed.
     */
    fun connectToNode(serialNumber: String) {
        doWhenNetworkManagerInitialized {
            it.connectToNode(serialNumber)
        }
    }

    /**
     * Stops keeping the phone connected to the MeatNet Node [serialNumber], and disconnects
     * unless the framework still uses the connection, e.g. to reach an allowed probe, gauge or
     * engine. iOS's `MeatNetNode.disconnect()`.
     */
    fun disconnectFromNode(serialNumber: String) {
        doWhenNetworkManagerInitialized {
            it.disconnectFromNode(serialNumber)
        }
    }

    /**
     * Reads the table of devices linked to the MeatNet Node [serialNumber], which the phone must
     * be connected to directly, and publishes it to [nodeLinkedDevicesFlow] once every page has
     * been received and checked. Then calls [completionHandler] with
     * [NodeLinkingResult.Success] carrying the table. On failure (see [NodeLinkingResult]), the
     * previously published table stays in place; pages that are malformed or inconsistent give
     * [NodeLinkingResult.InvalidResponse].
     *
     * [progressHandler], if given, is called after each valid page with the entries received so
     * far; see [NodeLinkingTableProgress] for why those are provisional until it's complete.
     *
     * Only one read per Node runs at a time: calling this again while a read is running cancels
     * that read, whose [completionHandler] gets [NodeLinkingResult.Cancelled].
     *
     * Both handlers are called on a background thread.
     */
    fun readNodeLinkedDevices(
        serialNumber: String,
        progressHandler: ((NodeLinkingTableProgress) -> Unit)? = null,
        completionHandler: (NodeLinkingResult<List<NodeLinkingTableEntry>>) -> Unit,
    ) {
        doWhenNetworkManagerInitialized {
            it.readNodeLinkingTable(serialNumber, LinkingTableKind.LINKED, progressHandler, completionHandler)
        }
    }

    /**
     * Reads the table of devices explicitly unlinked from the MeatNet Node [serialNumber] and
     * publishes it to [nodeUnlinkedDevicesFlow]. Otherwise the same as [readNodeLinkedDevices].
     */
    fun readNodeUnlinkedDevices(
        serialNumber: String,
        progressHandler: ((NodeLinkingTableProgress) -> Unit)? = null,
        completionHandler: (NodeLinkingResult<List<NodeLinkingTableEntry>>) -> Unit,
    ) {
        doWhenNetworkManagerInitialized {
            it.readNodeLinkingTable(serialNumber, LinkingTableKind.UNLINKED, progressHandler, completionHandler)
        }
    }

    /**
     * Links the device [deviceSerialNumber] of type [deviceType] (a probe, or a Node product such
     * as a Display, Booster, Gauge or Engine) to the MeatNet Node [serialNumber], which the phone
     * must be connected to directly. The Node then tells the other Nodes. [timestamp] is recorded
     * as the time of the link; null records it as unknown.
     *
     * Calls [completionHandler] with [NodeLinkingResult.Success] once the Node confirms the link,
     * or with why it failed (see [NodeLinkingResult]). Gives
     * [NodeLinkingResult.InvalidSerialNumber], without sending anything, if [deviceSerialNumber]
     * isn't valid for [deviceType]: a probe's must be its hex serial number, any other product's
     * exactly 10 characters, and [deviceType] can't be [CombustionProductType.UNKNOWN].
     *
     * Doesn't update [nodeLinkedDevicesFlow]; read the table again to see the change.
     *
     * [completionHandler] is called on a background thread.
     */
    fun linkDeviceToNode(
        serialNumber: String,
        deviceType: CombustionProductType,
        deviceSerialNumber: String,
        timestamp: Date? = null,
        completionHandler: (NodeLinkingResult<Unit>) -> Unit,
    ) {
        doWhenNetworkManagerInitialized {
            it.setDeviceLinkedToNode(serialNumber, true, deviceType, deviceSerialNumber, timestamp, completionHandler)
        }
    }

    /**
     * Unlinks the device [deviceSerialNumber] of type [deviceType] from the MeatNet Node
     * [serialNumber]. Otherwise the same as [linkDeviceToNode].
     *
     * Not the same as removing a device from [setDeviceAllowList], which only affects which
     * devices this phone connects to.
     */
    fun unlinkDeviceFromNode(
        serialNumber: String,
        deviceType: CombustionProductType,
        deviceSerialNumber: String,
        timestamp: Date? = null,
        completionHandler: (NodeLinkingResult<Unit>) -> Unit,
    ) {
        doWhenNetworkManagerInitialized {
            it.setDeviceLinkedToNode(serialNumber, false, deviceType, deviceSerialNumber, timestamp, completionHandler)
        }
    }

    /**
     * Enables or disables proximity-based automatic linking on the MeatNet Node [serialNumber],
     * which the phone must be connected to directly. On success, [nodeProximityLinkingFlow] is
     * updated before [completionHandler] is called with [NodeLinkingResult.Success].
     *
     * Not related to [deviceInProximityFlow], which is this phone's own RSSI-based proximity.
     *
     * [completionHandler] is called on a background thread.
     */
    fun setNodeProximityLinking(
        serialNumber: String,
        enabled: Boolean,
        completionHandler: (NodeLinkingResult<Unit>) -> Unit,
    ) {
        doWhenNetworkManagerInitialized {
            it.setNodeProximityLinking(serialNumber, enabled, completionHandler)
        }
    }

    /**
     * Reads whether proximity-based automatic linking is enabled on the MeatNet Node
     * [serialNumber], which the phone must be connected to directly. On success,
     * [nodeProximityLinkingFlow] is updated before [completionHandler] is called with
     * [NodeLinkingResult.Success] carrying the setting.
     *
     * [completionHandler] is called on a background thread.
     */
    fun readNodeProximityLinking(
        serialNumber: String,
        completionHandler: (NodeLinkingResult<Boolean>) -> Unit,
    ) {
        doWhenNetworkManagerInitialized {
            it.readNodeProximityLinking(serialNumber, completionHandler)
        }
    }

    /**
     * The last complete table of devices linked to the MeatNet Node [serialNumber], or null if
     * it hasn't been read yet. Updated by [readNodeLinkedDevices].
     * Returns the same flow for the same serial number.
     */
    fun nodeLinkedDevicesFlow(serialNumber: String): StateFlow<List<NodeLinkingTableEntry>?> =
        nodeLinkedDevicesFlows.computeIfAbsent(serialNumber.uppercase()) { serial ->
            sharedNodeFlow { it.nodeLinkedDevicesFlow(serial) }
        }

    /**
     * The last complete table of devices explicitly unlinked from the MeatNet Node
     * [serialNumber], or null if it hasn't been read yet. Updated by [readNodeUnlinkedDevices].
     * Returns the same flow for the same serial number.
     */
    fun nodeUnlinkedDevicesFlow(serialNumber: String): StateFlow<List<NodeLinkingTableEntry>?> =
        nodeUnlinkedDevicesFlows.computeIfAbsent(serialNumber.uppercase()) { serial ->
            sharedNodeFlow { it.nodeUnlinkedDevicesFlow(serial) }
        }

    /**
     * Whether proximity-based automatic linking is enabled on the MeatNet Node [serialNumber], or
     * null if it hasn't been read or set yet. Updated by [readNodeProximityLinking] and
     * [setNodeProximityLinking].
     * Returns the same flow for the same serial number.
     */
    fun nodeProximityLinkingFlow(serialNumber: String): StateFlow<Boolean?> =
        nodeProximityLinkingFlows.computeIfAbsent(serialNumber.uppercase()) { serial ->
            sharedNodeFlow { it.nodeProximityLinkingFlow(serial) }
        }

    /**
     * Every heartbeat received from MeatNet Nodes, including relayed ones from Nodes the phone
     * isn't connected to. Each heartbeat is emitted even if it's identical to the previous one from
     * the same Node, so its arrival can be used as a sign that the Node's connections are still
     * current. Key heartbeats by [NodeHeartbeat.serialNumber] and [NodeHeartbeat.inbound]. When
     * the phone is connected to several Nodes, the same heartbeat can arrive through each of them.
     * Doesn't replay; old heartbeats are dropped if a collector falls behind.
     */
    val nodeHeartbeatFlow: SharedFlow<NodeHeartbeat> = NetworkManager.instanceFlow
        .flatMapLatest { mgr ->
            mgr?.nodeHeartbeatFlow ?: emptyFlow()
        }
        .shareIn(
            scope = appApiScope,
            started = SharingStarted.WhileSubscribed(),
        )

    /**
     * State flow containing the firmware details for all nodes on the network.
     */
    fun getNetworkFirmwareState(): StateFlow<FirmwareState> {
        return NetworkManager.firmwareUpdateStateFlow
    }

    /**
     * Transitions the framework into DFU mode.
     */
    fun startDfuMode() {
        pendingDfuMode.set(true)
        doWhenServiceInitialized { service ->
            if (pendingDfuMode.compareAndSet(true, false)) {
                service.startDfuMode()
            }
        }
    }

    /**
     * Transitions the framework out of DFU mode and back into 'normal' mode.
     */
    fun stopDfuMode() {
        pendingDfuMode.set(false)
        serviceFlow.value?.stopDfuMode()
    }

    /**
     * Flow exposing the DFU system's overall state.
     */
    val dfuSystemStateFlow: SharedFlow<DfuSystemState>
        get() {
            return DfuManager.SYSTEM_STATE_FLOW
        }

    /**
     * A set of all devices that are currently available to perform a DFU operation on.
     */
    val dfuDevices: Set<DeviceID>
        get() {
            return serviceFlow.value?.dfuManager?.availableDevices ?: setOf()
        }

    /**
     * A flow exposing DFU status for a specific device.
     */
    fun dfuFlowForDevice(id: DeviceID) = serviceFlow.value?.dfuManager?.dfuFlowForDevice(id)

    /**
     * Starts a DFU operation using the update file [updateFile] on the device associated with [id],
     * returning the state flow to monitor progress.
     *
     * This function will return null if DFU mode is not enabled.
     *
     * This flow can also be obtained by using [dfuFlowForDevice].
     */
    fun performDfuForDevice(id: DeviceID, updateFile: Uri) =
        serviceFlow.value?.dfuManager?.performDfu(id, updateFile)

    @Deprecated(
        message = "sendNodeRequest is deprecated because its name does not indicate that it requires a Wi-Fi-capable node. " +
                "Use sendRequestToWifiCapableNode() instead.",
        replaceWith = ReplaceWith("sendRequestToWifiCapableNode()"),
        level = DeprecationLevel.WARNING,
    )
    fun sendNodeRequest(
        deviceId: String,
        request: GenericNodeRequest,
        completionHandler: (Boolean, GenericNodeResponse?) -> Unit,
    ) {
        sendNodeRequestRequiringWiFi(deviceId, request, completionHandler)
    }

    /**
     * Sends [request] to the WiFi-capable node identified by [deviceId], invoking
     * [completionHandler] with the result.
     *
     * Does not retry a lost or slow response: [request]'s payload is yours, not the framework's,
     * so there's no way for the framework to know whether sending it again is safe. If your
     * specific request is safe to retry (e.g. a pure read), use the overload that takes
     * [retriesEnabled] instead.
     */
    fun sendNodeRequestRequiringWiFi(
        deviceId: String,
        request: GenericNodeRequest,
        completionHandler: (Boolean, GenericNodeResponse?) -> Unit,
    ) {
        sendNodeRequestRequiringWiFi(deviceId, request, retriesEnabled = false, completionHandler = completionHandler)
    }

    /**
     * Sends [request] to the WiFi-capable node identified by [deviceId], invoking
     * [completionHandler] with the result.
     *
     * @param retriesEnabled Whether a lost or slow response should cause [request] to be re-sent
     * before giving up, instead of failing after a single attempt. Only pass `true` if you know
     * your specific request is safe to send more than once (e.g. a pure read) -- the framework
     * can't inspect [request]'s payload to judge that for you.
     */
    fun sendNodeRequestRequiringWiFi(
        deviceId: String,
        request: GenericNodeRequest,
        retriesEnabled: Boolean,
        completionHandler: (Boolean, GenericNodeResponse?) -> Unit,
    ) {
        doWhenNetworkManagerInitialized {
            it.sendNodeRequestRequiringWiFi(
                deviceId,
                request,
                retriesEnabled = retriesEnabled,
                completionHandler = completionHandler,
            )
        }
    }

    /**
     * @param sessionNotes notes keyed by sequence number; values must already be CSV-safe (see
     * [exportLogsForDeviceAsCsv]).
     */
    private fun probeDataToCsv(
        probe: Probe?,
        probeData: List<LoggedProbeDataPoint>?,
        appNameAndVersion: String,
        sessionNotes: Map<UInt, String> = emptyMap(),
    ): Pair<String, String> = deviceDataToCsv(
        deviceLabel = "Probe",
        serialNumber = probe?.serialNumber ?: "UNKNOWN",
        firmwareVersion = probe?.fwVersion?.toString() ?: "UNKNOWN",
        hardwareVersion = probe?.hwRevision ?: "UNKNOWN",
        samplePeriod = probe?.sessionInfo?.samplePeriod ?: DEFAULT_SAMPLE_PERIOD,
        appNameAndVersion = appNameAndVersion,
        data = probeData,
        columnHeaderLine = "Timestamp,SessionID,SequenceNumber,T1,T2,T3,T4,T5,T6,T7,T8,VirtualCoreTemperature,VirtualSurfaceTemperature,VirtualAmbientTemperature,EstimatedCoreTemperature,PredictionSetPoint,VirtualCoreSensor,VirtualSurfaceSensor,VirtualAmbientSensor,PredictionState,PredictionMode,PredictionType,PredictionValueSeconds,Notes",
    ) { dataPoint, elapsed ->
        String.format(
            locale = Locale.US,
            "%.3f,%s,%s,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%s,%s,%s,%s,%s,%s,%d,%s",
            elapsed,
            dataPoint.sessionId.toString(),
            dataPoint.sequenceNumber.toString(),
            dataPoint.temperatures.values[0],
            dataPoint.temperatures.values[1],
            dataPoint.temperatures.values[2],
            dataPoint.temperatures.values[3],
            dataPoint.temperatures.values[4],
            dataPoint.temperatures.values[5],
            dataPoint.temperatures.values[6],
            dataPoint.temperatures.values[7],
            dataPoint.virtualCoreTemperature,
            dataPoint.virtualSurfaceTemperature,
            dataPoint.virtualAmbientTemperature,
            dataPoint.estimatedCoreTemperature,
            dataPoint.predictionSetPointTemperature,
            dataPoint.virtualCoreSensor.toString(),
            dataPoint.virtualSurfaceSensor.toString(),
            dataPoint.virtualAmbientSensor.toString(),
            dataPoint.predictionState.toString(),
            dataPoint.predictionMode.toString(),
            dataPoint.predictionType.toString(),
            dataPoint.predictionValueSeconds.toInt(),
            sessionNotes[dataPoint.sequenceNumber] ?: "",
        )
    }

    /**
     * @param sessionNotes notes keyed by sequence number; values must already be CSV-safe (see
     * [exportLogsForDeviceAsCsv]).
     */
    private fun gaugeDataToCsv(
        gauge: Gauge?,
        gaugeData: List<LoggedGaugeDataPoint>?,
        appNameAndVersion: String,
        sessionNotes: Map<UInt, String> = emptyMap(),
    ): Pair<String, String> = deviceDataToCsv(
        deviceLabel = "Gauge",
        serialNumber = gauge?.serialNumber ?: "UNKNOWN",
        firmwareVersion = gauge?.fwVersion?.toString() ?: "UNKNOWN",
        hardwareVersion = gauge?.hwRevision ?: "UNKNOWN",
        samplePeriod = gauge?.sessionInfo?.samplePeriod ?: DEFAULT_SAMPLE_PERIOD,
        appNameAndVersion = appNameAndVersion,
        data = gaugeData,
        columnHeaderLine = "Timestamp,SessionID,SequenceNumber,Temperature,Notes",
    ) { dataPoint, elapsed ->
        String.format(
            locale = Locale.US,
            "%.3f,%s,%s,%.2f,%s",
            elapsed,
            dataPoint.sessionId.toString(),
            dataPoint.sequenceNumber.toString(),
            dataPoint.temperature.value,
            sessionNotes[dataPoint.sequenceNumber] ?: "",
        )
    }

    /**
     * Shared CSV-building logic for [probeDataToCsv] and [gaugeDataToCsv]: writes the common
     * header block, then the column header and one formatted row per data point produced by
     * [formatRow].
     */
    private fun <T : LoggedDataPoint> deviceDataToCsv(
        deviceLabel: String,
        serialNumber: String,
        firmwareVersion: String,
        hardwareVersion: String,
        samplePeriod: UInt,
        appNameAndVersion: String,
        data: List<T>?,
        columnHeaderLine: String,
        formatRow: (dataPoint: T, elapsedSeconds: Float) -> String,
    ): Pair<String, String> {
        val sb = StringBuilder()
        val frameworkVersion =
            "Android ${Combustion.FRAMEWORK_VERSION_NAME} ${Combustion.FRAMEWORK_BUILD_TYPE}"

        val now = LocalDateTime.now()
        val headerDateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        val createdDateTime = now.format(headerDateTimeFormatter)

        val startTime = (data?.firstOrNull()?.timestamp ?: Date()).time
        val formattedStartTime =
            LocalDateTime.ofInstant(Instant.ofEpochMilli(startTime), ZoneId.systemDefault())
                .format(headerDateTimeFormatter)

        // header
        sb.appendLine("Combustion Inc. $deviceLabel Data")
        sb.appendLine("App: $appNameAndVersion")
        sb.appendLine("CSV version: $CSV_VERSION")
        sb.appendLine("$deviceLabel S/N: $serialNumber")
        sb.appendLine("$deviceLabel FW version: $firmwareVersion")
        sb.appendLine("$deviceLabel HW revision: $hardwareVersion")
        sb.appendLine("Framework: $frameworkVersion")
        sb.appendLine("Sample Period: $samplePeriod")
        sb.appendLine("CSV Creation Date: $createdDateTime")
        sb.appendLine("Session Start Date: $formattedStartTime")
        sb.appendLine()

        // column headers
        sb.appendLine(columnHeaderLine)

        // the data
        data?.forEach { dataPoint ->
            val elapsed = (dataPoint.timestamp.time - startTime) / 1000.0f
            sb.appendLine(formatRow(dataPoint, elapsed))
        }

        // recommended file name
        val fileDateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
        val recommendedFileName =
            "${deviceLabel}Data_${serialNumber}_${now.format(fileDateTimeFormatter)}.csv"

        return recommendedFileName to sb.toString()
    }
}