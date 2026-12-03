/*
 * Project: Combustion Inc. Android Framework
 * File: BleDevice.kt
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
@file:OptIn(ExperimentalUuidApi::class, ExperimentalApi::class)

package inc.combustion.framework.ble.device

import android.bluetooth.BluetoothAdapter
import android.util.Log
import com.juul.kable.*
import inc.combustion.framework.LOG_TAG
import inc.combustion.framework.analytics.AnalyticsTracker
import inc.combustion.framework.analytics.ExceptionEvent
import inc.combustion.framework.ble.IdleMonitor
import inc.combustion.framework.ble.JobManager
import inc.combustion.framework.ble.scanning.DeviceAdvertisingData
import inc.combustion.framework.ble.scanning.DeviceScanner
import inc.combustion.framework.service.CombustionProductType
import inc.combustion.framework.service.DeviceConnectionState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Base class for Combustion Devices.
 *
 * @property mac Bluetooth MAC address of device.
 * @property scope Coroutine scope.
 * @constructor Creates a new Device with the specified MAC.
 *
 * @param adapter Android BluetoothAdapter.
 */
internal open class BleDevice(
    val mac: String,
    advertisement: DeviceAdvertisingData,
    val scope: CoroutineScope,
    adapter: BluetoothAdapter,
    val productType: CombustionProductType = advertisement.productType,
) {
    companion object {
        private const val IDLE_TIMEOUT_POLL_RATE_MS = 1000L
        const val DISCONNECT_TIMEOUT_MS = 500L

        /** Longest an ended connection waits to be disconnected before unlocking the device. */
        private const val LOCK_RELEASE_TIMEOUT_MS = 5000L

        private const val DEV_INFO_SERVICE_UUID_STRING = "0000180A-0000-1000-8000-00805F9B34FB"
        private val SERIAL_NUMBER_CHARACTERISTIC = characteristicOf(
            service = Uuid.parse(DEV_INFO_SERVICE_UUID_STRING),
            characteristic = Uuid.parse("00002A25-0000-1000-8000-00805F9B34FB"),
        )
        private val FW_VERSION_CHARACTERISTIC = characteristicOf(
            service = Uuid.parse(DEV_INFO_SERVICE_UUID_STRING),
            characteristic = Uuid.parse("00002A26-0000-1000-8000-00805F9B34FB"),
        )
        private val HW_REVISION_CHARACTERISTIC = characteristicOf(
            service = Uuid.parse(DEV_INFO_SERVICE_UUID_STRING),
            characteristic = Uuid.parse("00002A27-0000-1000-8000-00805F9B34FB"),
        )
        private val MODEL_INFO_CHARACTERISTIC = characteristicOf(
            service = Uuid.parse(DEV_INFO_SERVICE_UUID_STRING),
            characteristic = Uuid.parse("00002A24-0000-1000-8000-00805F9B34FB"),
        )
    }

    private val mutex = Mutex()

    /**
     * Abstraction of a unique identifier.
     */
    val id: DeviceID
        get() = mac

    val jobManager = JobManager()
    private val rssiCallbacks = mutableListOf<(suspend (rssi: Int) -> Unit)>()
    val peripheral: Peripheral = Peripheral(adapter.getRemoteDevice(mac)) {
        logging {
            /* The following enables logging in Kable
            // engine = SystemLogEngine
            // level = Logging.Level.Events
            // format = Logging.Format.Multiline
            // data = Hex
             */
        }
    }

    private val remoteRssi = AtomicInteger(0)
    private val connectionMonitor = IdleMonitor()

    /**
     * The coroutine started by [connect], while it runs: it waits for the device lock, connects,
     * then holds the lock until the connection ends. At most one per device; see
     * [cancelPendingConnects].
     */
    private val connectJob = AtomicReference<Job?>(null)

    /**
     * Set once a disconnect was started so the next connection discovers services again (see
     * [readCharacteristic]); cleared by a successful read.
     */
    private val rediscoveryAttempted = AtomicBoolean(false)

    /** What this connection is for, in reports that leave out the MAC address. */
    protected open val connectionKind: String
        get() = "connection"

    /** False while [connect] must not connect; checked again once the device lock is held. */
    protected open val isConnectAllowed: Boolean
        get() = true

    val rssi get() = remoteRssi.get()
    var connectionState = DeviceConnectionState.DISCONNECTED

    val isConnected = AtomicBoolean(false)
    val isDisconnected = AtomicBoolean(true)
    val isInRange = AtomicBoolean(false)
    val isConnectable = AtomicBoolean(false)

    init {
        handleAdvertisement(advertisement)
    }

    /**
     * Attempts to connect to this peripheral. Occasionally we see exceptions during the Kable
     * connect operation. Set [numAttempts] to more than 1 to let this function retry connections
     * on a connect failure. [observeConnectionState] and [connectionState] can be used to monitor
     * connection status if you'd like to manage connection retries yourself.
     */
    open fun connect(numAttempts: Int = 1) {
        assert(numAttempts > 0)

        if (!isConnectAllowed) {
            Log.d(LOG_TAG, "Not connecting to ${peripheralLogId()}: connecting isn't allowed now")
            return
        }
        // Already connected: a new coroutine would only wait for the disconnect.
        if (peripheral.state.value is State.Connected) return
        // Already has a connect coroutine; checked again below, atomically.
        if (connectJob.get().isRunningUncancelled()) return

        val job = scope.launch(start = CoroutineStart.LAZY) {
            connectHoldingDeviceLock(numAttempts)
        }
        // One connect coroutine per device. Otherwise each call while waiting for the device lock
        // (e.g. one per advertisement) would queue another, and the queued ones would connect on
        // their own after later disconnects, skipping their callers' checks. One that's been
        // cancelled (by a disconnect) but is still waiting for its connection to end is replaced,
        // so it doesn't block later connects.
        while (true) {
            val current = connectJob.get()
            if (current.isRunningUncancelled()) {
                job.cancel()
                return
            }
            if (connectJob.compareAndSet(current, job)) break
        }
        job.invokeOnCompletion { connectJob.compareAndSet(job, null) }
        job.start()
    }

    /**
     * Connects once no other Peripheral is connected to this device (see [DeviceConnectionLock]),
     * and keeps the device locked until this connection has ended.
     */
    private suspend fun connectHoldingDeviceLock(numAttempts: Int) {
        val lock = DeviceConnectionLock.instance
        if (lock.isHeldByOther(mac, peripheral)) {
            Log.i(LOG_TAG, "Waiting to connect to ${peripheralLogId()}: another connection to it is open")
        }
        lock.acquire(mac, peripheral)

        try {
            // Checked again: this may have changed while waiting for the lock.
            if (!isConnectAllowed) {
                Log.d(LOG_TAG, "Not connecting to ${peripheralLogId()}: connecting isn't allowed now")
                return
            }

            for (attempt in 1..numAttempts) {
                Log.d(LOG_TAG, "Connecting to ${peripheralLogId()} (attempt $attempt / $numAttempts)")
                try {
                    peripheral.connect()
                    Log.d(LOG_TAG, "Done connecting to ${peripheralLogId()} (attempt $attempt / $numAttempts)")

                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A connect we cancelled ourselves comes back from Kable 0.42.0 as an
                    // IllegalStateException (fixed in Kable 0.43.0); stop quietly instead of
                    // logging it as an error.
                    currentCoroutineContext().ensureActive()
                    Log.e(LOG_TAG, "Connect Error: ${e.localizedMessage}")
                    Log.e(LOG_TAG, Log.getStackTraceString(e))
                }
            }

            // Holds the lock while this connection lasts; returns at once if connecting failed.
            peripheral.state.first { it is State.Disconnected }
        } finally {
            withContext(NonCancellable) {
                // Another Peripheral may only connect once this one has actually disconnected, or
                // was closed: one closed while connecting never reports Disconnected.
                val disconnected = withTimeoutOrNull(LOCK_RELEASE_TIMEOUT_MS) {
                    merge(
                        peripheral.state.filter { it is State.Disconnected }.map { },
                        flow { peripheral.scope.coroutineContext.job.join(); emit(Unit) },
                    ).first()
                }
                if (disconnected == null) {
                    // Another connection to this device may now open while this one is still open.
                    // Reported so Crashlytics shows whether, and for which devices, this happens.
                    val problem = "still not disconnected after ${LOCK_RELEASE_TIMEOUT_MS}ms " +
                        "(state ${stateNameOf(peripheral.state.value)}); unlocking anyway"
                    Log.w(LOG_TAG, "${peripheralLogId()} $problem")
                    // Without the MAC address or connection id: they identify a user's device and
                    // say nothing across users.
                    AnalyticsTracker.instance.trackExceptionEvent(
                        ExceptionEvent.NonFatalException(
                            IllegalStateException("$productType $connectionKind $problem")
                        )
                    )
                }
                lock.release(mac, peripheral)
                Log.d(LOG_TAG, "Connection ended, device unlocked: ${peripheralLogId()}")
            }
        }
    }

    /** True for a coroutine that is still running and hasn't been cancelled. */
    private fun Job?.isRunningUncancelled(): Boolean = this != null && isActive && !isCancelled

    /**
     * Cancels the connect coroutine, including one still waiting for another connection to this
     * device to end, so it can't connect later. One already connected keeps the lock until its
     * connection has ended.
     */
    protected fun cancelPendingConnects() {
        connectJob.get()?.cancel()
    }

    open fun disconnect() {
        Log.d(LOG_TAG, "BleDevice.disconnect(${peripheralLogId()})")
        stopConnectingAndDisconnect()
    }

    /**
     * Disconnects whatever the connection state: also stops a connect that is still in progress or
     * waiting for another connection to this device to end. [disconnect] in subclasses only
     * disconnects a connected device.
     */
    protected fun stopConnectingAndDisconnect() {
        cancelPendingConnects()
        scope.launch {
            withTimeoutOrNull(DISCONNECT_TIMEOUT_MS) {
                peripheral.disconnect()
            }
        }
    }

    /**
     * Cancels all jobs for [jobKey] and unregisters callbacks. Also optionally disconnects the
     * device if [disconnect] is true. If [jobKey] is null, all jobs are cancelled. This should be
     * the same job key that was used when calling [observeAdvertisingPackets].
     */
    open fun finish(jobKey: String? = null, disconnect: Boolean = true) {
        Log.d(LOG_TAG, "BleDevice.finish() for $mac; (jobKey=$jobKey, disconnect=$disconnect)")
        if (disconnect) {
            disconnect()
        }

        jobKey?.let {
            jobManager.cancelJobs(it)
        } ?: jobManager.cancelJobs()
        rssiCallbacks.clear()
    }

    private fun dispatchOnDefault(callback: (suspend () -> Unit)) {
        // run the code on the default coroutine scope
        scope.launch {
            callback()
        }
    }

    fun observeConnectionState(callback: (suspend (newConnectionState: DeviceConnectionState) -> Unit)? = null) {
        jobManager.addJob(scope.launch {
            peripheral.state.onCompletion {
                Log.d(LOG_TAG, "Connection State Monitor Complete")
            }
                .catch {
                    Log.i(LOG_TAG, "Connection State Monitor Catch: $it")
                }
                .collect { state ->
                    connectionMonitor.activity()

                    connectionState = when (state) {
                        is State.Connecting -> DeviceConnectionState.CONNECTING
                        is State.Connected -> DeviceConnectionState.CONNECTED
                        State.Disconnecting -> DeviceConnectionState.DISCONNECTING
                        is State.Disconnected -> DeviceConnectionState.DISCONNECTED
                    }

                    mutex.withLock {
                        isConnected.set(connectionState == DeviceConnectionState.CONNECTED)
                        isDisconnected.set(state is State.Disconnected)
                    }

                    callback?.let {
                        // already being dispatched on default
                        it(connectionState)
                    }
                }
        })
    }

    fun observeOutOfRange(timeout: Long, callback: (suspend () -> Unit)? = null) {
        jobManager.addJob(scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(IDLE_TIMEOUT_POLL_RATE_MS)
                val isIdle = connectionMonitor.isIdle(timeout)

                if (isIdle) {
                    mutex.withLock {
                        connectionState = when (connectionState) {
                            DeviceConnectionState.ADVERTISING_NOT_CONNECTABLE -> DeviceConnectionState.OUT_OF_RANGE
                            DeviceConnectionState.ADVERTISING_CONNECTABLE -> DeviceConnectionState.OUT_OF_RANGE
                            DeviceConnectionState.DISCONNECTED -> DeviceConnectionState.OUT_OF_RANGE
                            else -> connectionState
                        }
                        isInRange.set(false)
                        isConnectable.set(false)
                    }

                    callback?.let {
                        dispatchOnDefault {
                            it()
                        }
                    }
                }
            }
        })
    }

    fun observeRemoteRssi(callback: (suspend (rssi: Int) -> Unit)? = null) {
        // Maintain a list of objects that are observing RSSI updates for this device. They'll be
        // called back when the RSSI is updated in advertising data.
        callback?.let {
            rssiCallbacks.add(it)
        }
    }

    fun observeAdvertisingPackets(
        jobKey: String?,
        filter: (advertisement: DeviceAdvertisingData) -> Boolean,
        callback: (suspend (advertisement: DeviceAdvertisingData) -> Unit)? = null
    ) {
        jobManager.addJob(
            key = jobKey,
            job = scope.launch(
                CoroutineName("${jobKey}.observeAdvertisingPackets") + Dispatchers.IO
            ) {
                DeviceScanner.advertisements.filter {
                    // call the passed in filter condition to determine if the packet should be filtered or passed along.
                    filter(it)
                }.collect {
                    mutex.withLock {
                        handleAdvertisement(it)
                    }

                    connectionMonitor.activity()

                    callback?.let { clientCallback ->
                        dispatchOnDefault {
                            clientCallback(it)
                        }
                    }
                }
            }.also { job ->
                job.invokeOnCompletion {
                    Log.d(LOG_TAG, "observeAdvertisingPackets() for $jobKey complete ($it)")
                }
            }
        )
    }

    protected suspend fun readSerialNumberCharacteristic(): String? =
        readCharacteristic(
            SERIAL_NUMBER_CHARACTERISTIC,
            "remote serial number"
        )?.toString(Charsets.UTF_8)

    protected suspend fun readFirmwareVersionCharacteristic(): String? =
        readCharacteristic(
            FW_VERSION_CHARACTERISTIC,
            "remote firmware version"
        )?.toString(Charsets.UTF_8)

    protected suspend fun readHardwareRevisionCharacteristic(): String? =
        readCharacteristic(HW_REVISION_CHARACTERISTIC, "remote hardware revision")?.toString(
            Charsets.UTF_8
        )

    protected suspend fun readModelNumberCharacteristic(): String? =
        readCharacteristic(MODEL_INFO_CHARACTERISTIC, "remote model info")?.toString(Charsets.UTF_8)

    private suspend fun readCharacteristic(
        characteristic: Characteristic,
        description: String? = null
    ): ByteArray? {
        var bytes: ByteArray? = null
        withContext(Dispatchers.IO) {
            try {
                bytes = peripheral.read(characteristic)
                rediscoveryAttempted.set(false)
                Log.d(
                    LOG_TAG,
                    "Read ${description ?: characteristic} from ${peripheralLogId()}: " +
                        "${bytes?.size} bytes [${bytes?.toSpacedHex()}]"
                )
            } catch (e: NoSuchElementException) {
                // Kable found no Device Information service or characteristic in the services
                // Android discovered; the device has them, so discovery was incomplete. Kable can't
                // discover again on an open connection, so reconnect once to get a new discovery.
                if (rediscoveryAttempted.compareAndSet(false, true)) {
                    Log.w(
                        LOG_TAG,
                        "${description ?: characteristic} not found on ${peripheralLogId()} " +
                            "(${e.message}); disconnecting so the next connection discovers services again"
                    )
                    disconnect()
                } else {
                    Log.w(
                        LOG_TAG,
                        "${description ?: characteristic} not found on ${peripheralLogId()} (${e.message})"
                    )
                }
            } catch (e: Exception) {
                Log.w(
                    LOG_TAG,
                    "Exception while reading ${description ?: characteristic} from ${peripheralLogId()}",
                    e,
                )
            }
        }
        return bytes
    }

    /**
     * "<MAC> <class>@<Peripheral id>", so log lines show which device object and which of its
     * Bluetooth connections (each Peripheral is a separate GATT client) did an operation.
     */
    protected fun peripheralLogId(): String =
        "$mac ${this::class.simpleName}@${Integer.toHexString(System.identityHashCode(peripheral))}"

    /** Kable's [state] by name: its objects print as class names, which R8 obfuscates. */
    private fun stateNameOf(state: State): String =
        when (state) {
            State.Connecting.Bluetooth -> "Connecting.Bluetooth"
            State.Connecting.Services -> "Connecting.Services"
            State.Connecting.Observes -> "Connecting.Observes"
            is State.Connected -> "Connected"
            State.Disconnecting -> "Disconnecting"
            is State.Disconnected -> "Disconnected"
        }

    private fun ByteArray.toSpacedHex(): String = joinToString(" ") { "%02X".format(it) }

    private fun handleAdvertisement(advertisement: DeviceAdvertisingData) {
        remoteRssi.set(advertisement.rssi)
        isInRange.set(true)
        isConnectable.set(advertisement.isConnectable)

        // the probe continues to advertise even while a BLE connection is
        // established.  determine if the device is currently advertising as
        // connectable or not.
        val advertisingState = when (advertisement.isConnectable) {
            true -> DeviceConnectionState.ADVERTISING_CONNECTABLE
            else -> DeviceConnectionState.ADVERTISING_NOT_CONNECTABLE
        }

        rssiCallbacks.toList().forEach {
            dispatchOnDefault {
                it(remoteRssi.get())
            }
        }

        // if the device is advertising as connectable, advertising as non-connectable,
        // currently disconnected, or currently out of range then it's new state is the
        // advertising state determined above. otherwise, (connected, connecting or
        // disconnecting) the state is unchanged by the advertising packet.
        connectionState = when (connectionState) {
            DeviceConnectionState.ADVERTISING_CONNECTABLE -> advertisingState
            DeviceConnectionState.ADVERTISING_NOT_CONNECTABLE -> advertisingState
            DeviceConnectionState.OUT_OF_RANGE -> advertisingState
            DeviceConnectionState.DISCONNECTED -> advertisingState
            else -> connectionState
        }
    }
}