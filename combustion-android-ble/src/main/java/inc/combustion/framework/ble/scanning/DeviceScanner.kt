/*
 * Project: Combustion Inc. Android Framework
 * File: DeviceScanner.kt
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

package inc.combustion.framework.ble.scanning

import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.util.Log
import com.juul.kable.ExperimentalApi
import com.juul.kable.Scanner
import inc.combustion.framework.LOG_TAG
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.toKotlinUuid

internal class DeviceScanner private constructor() {
    companion object {
        private const val NORDIC_DFU_SERVICE_UUID_STRING = "0000FE59-0000-1000-8000-00805F9B34FB"
        private val NORDIC_DFU_SERVICE_UUID: ParcelUuid = ParcelUuid.fromString(
            NORDIC_DFU_SERVICE_UUID_STRING
        )
        private const val ADVERTISEMENT_BUFFER_CAPACITY = 15

        private val scanLock = Any()

        // The running scan, or null when not scanning. Guarded by scanLock.
        private var scanJob: Job? = null

        private val allMatchesScanner = Scanner {
            filters {
                match {
                    services = listOf(NORDIC_DFU_SERVICE_UUID.uuid.toKotlinUuid())
                }
            }
            scanSettings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .build()
        }

        // No replay: a new collector, e.g. when the service starts again in the same process, must
        // not get packets from before, which can be minutes old. The buffer lets the scan hand
        // packets on without waiting for a slow collector.
        private val mutableAdvertisements = MutableSharedFlow<DeviceAdvertisingData>(
            extraBufferCapacity = ADVERTISEMENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val advertisements: SharedFlow<DeviceAdvertisingData> = mutableAdvertisements.asSharedFlow()

        // See mutableAdvertisements.
        private val _bootloadingAdvertisements = MutableSharedFlow<BootloadingAdvertisingData>(
            extraBufferCapacity = ADVERTISEMENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val bootloadingAdvertisements: SharedFlow<BootloadingAdvertisingData> =
            _bootloadingAdvertisements.asSharedFlow()

        /**
         * Ensure that scanning is happening. No action if already scanning.
         */
        fun ensureScanning(scope: CoroutineScope) {
            synchronized(scanLock) {
                if (scanJob == null) {
                    scanJob = launchScan(scope, previous = null)
                }
            }
        }

        /**
         * Replaces the running scan with a new one, which starts once the old one has stopped.
         * No action if not scanning.
         */
        fun restart(scope: CoroutineScope) {
            synchronized(scanLock) {
                val previous = scanJob ?: return
                previous.cancel()
                scanJob = launchScan(scope, previous)
            }
        }

        /**
         * Stops scanning.
         */
        fun stop() {
            synchronized(scanLock) {
                scanJob?.cancel()
                scanJob = null
            }
        }

        // Clears scanJob when the scan ends, unless a restart has already replaced it. Registered
        // before the scan starts, so it also runs for a scan that never ran (e.g. on a cancelled
        // scope).
        private fun launchScan(scope: CoroutineScope, previous: Job?): Job =
            scope.launch(start = CoroutineStart.LAZY) {
                previous?.join()
                collectAdvertisements()
            }.also { scan ->
                scan.invokeOnCompletion {
                    synchronized(scanLock) {
                        if (scanJob === scan) {
                            scanJob = null
                        }
                    }
                }
                scan.start()
            }

        private suspend fun collectAdvertisements() {
            try {
                Log.d(LOG_TAG, "Scanning Started ...")
                allMatchesScanner
                    .advertisements
                    .buffer(capacity = 5, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                    .flowOn(Dispatchers.IO)
                    .catch { cause ->
                        Log.e(LOG_TAG, "Scan Error: ${cause.localizedMessage}", cause)
                    }
                    .collect { advertisement ->
                        when (val advertisingData = AdvertisingData.create(advertisement)) {
                            is DeviceAdvertisingData -> mutableAdvertisements.tryEmit(
                                advertisingData
                            )

                            is BootloadingAdvertisingData -> _bootloadingAdvertisements.tryEmit(
                                advertisingData
                            )

                            else -> {} // if just BaseAdvertisingData, then no need to produce to flow.
                        }
                    }
            } finally {
                Log.d(LOG_TAG, "Scanning stopped ...")
            }
        }
    }
}
