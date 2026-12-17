/*
 * Project: Combustion Inc. Android Framework
 * File: ServiceStartWhenDevicesNearbyScan.kt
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
package inc.combustion.framework.service

import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import inc.combustion.framework.LOG_TAG

private const val COMBUSTION_COMPANY_ID = 0x09C7
private const val PREFERENCES = "inc.combustion.framework.service_start_when_devices_nearby"
private const val DEVICES_KEY = "devices"
private const val PENDING_INTENT_REQUEST_CODE = 1
private const val TEXT_SERIAL_SIZE = 10
private const val BATCHED_REPORT_DELAY_MS = 30_000L
private const val LAST_SEEN_KEY_PREFIX = "last_seen:"
private const val BATCHED_KEY = "batched"

private const val GONE_AFTER_MS = 2 * BATCHED_REPORT_DELAY_MS

/**
 * A Bluetooth scan that Android runs for the framework, also while the app isn't running, and
 * that wakes the app (see [ServiceStartWhenDevicesNearbyReceiver]) when one of the devices set
 * with [setDevices] comes nearby. The devices are kept, so the scan can be registered again after
 * a reboot or an app update.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal object ServiceStartWhenDevicesNearbyScan {

    /** Scans for [devices] (serial number to type) from now on; none stops the scan. */
    @Synchronized
    fun setDevices(context: Context, devices: Map<String, CombustionProductType>) {
        preferences(context).edit {
            putStringSet(
                DEVICES_KEY,
                devices.map { (serial, type) -> "$serial:${type.name}" }.toSet(),
            )
        }
        register(context, devices)
        // Only an app that uses this needs waking at a reboot or an update.
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, ServiceStartWhenDevicesNearbyRegisterAgainReceiver::class.java),
            if (devices.none { (serial, type) -> manufacturerDataStart(serial, type) != null }) {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            },
            PackageManager.DONT_KILL_APP,
        )
    }

    /** Registers the scan again for the kept devices, e.g. after a reboot. */
    @Synchronized
    fun registerAgain(context: Context) {
        register(context, keptDevices(context))
    }

    /**
     * Registers the scan again in batched mode when Android reports [errorCode] for a first-match
     * scan after starting it, which happens when the Bluetooth chip has no room left for its
     * filters.
     */
    @Synchronized
    fun onScanFailed(context: Context, errorCode: Int) {
        if (preferences(context).getBoolean(BATCHED_KEY, false)) {
            Log.w(LOG_TAG, "Nearby scan: error $errorCode in batched mode")
            return
        }
        Log.w(LOG_TAG, "Nearby scan: error $errorCode in first match mode, trying batched")
        register(context, keptDevices(context), onlyBatched = true)
    }

    /** Forgets when devices were last seen, after a reboot, which restarts that clock. */
    @Synchronized
    fun forgetLastSeen(context: Context) {
        val preferences = preferences(context)
        preferences.edit {
            preferences.all.keys
                .filter { it.startsWith(LAST_SEEN_KEY_PREFIX) }
                .forEach { remove(it) }
        }
    }

    /**
     * The devices ([addresses] in a batch of matches) that came nearby, by the top-level
     * addressesComeNearby. Remembers them for the next batch. Batches repeat every match while
     * a device stays nearby, so only these should start the service (see [register]).
     */
    @Synchronized
    fun addressesComeNearby(context: Context, addresses: Set<String>): Set<String> {
        val now = SystemClock.elapsedRealtime()
        val preferences = preferences(context)
        val lastSeen = preferences.all
            .filterKeys { it.startsWith(LAST_SEEN_KEY_PREFIX) }
            .mapNotNull { (key, value) ->
                (value as? Long)?.let { key.removePrefix(LAST_SEEN_KEY_PREFIX) to it }
            }
            .toMap()
        preferences.edit {
            lastSeen.filterValues { isGone(lastSeenMs = it, nowMs = now) }.keys
                .forEach { remove(LAST_SEEN_KEY_PREFIX + it) }
            addresses.forEach { putLong(LAST_SEEN_KEY_PREFIX + it, now) }
        }
        return addressesComeNearby(lastSeen, addresses, now)
    }

    private fun register(
        context: Context,
        devices: Map<String, CombustionProductType>,
        onlyBatched: Boolean = false,
    ) {
        val scanner =
            context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            Log.w(LOG_TAG, "Nearby scan: Bluetooth unavailable, not registered")
            return
        }
        val pendingIntent = matchIntent(context)
        val filters = devices.mapNotNull { (serial, type) ->
            manufacturerDataStart(serial, type)?.let {
                ScanFilter.Builder().setManufacturerData(COMBUSTION_COMPANY_ID, it).build()
            }
        }
        try {
            scanner.stopScan(pendingIntent)
            if (filters.isEmpty()) {
                Log.i(LOG_TAG, "Nearby scan: stopped")
                return
            }
            // First match (and lost, so a device that comes back matches again) needs room in the
            // Bluetooth chip to track the devices; without it, Android delivers batches of all
            // matches instead, from which addressesComeNearby picks the devices that came nearby.
            // Phones that can't filter in the chip at all support neither, and get no scan.
            if (!onlyBatched) {
                val firstMatchResult =
                    scanner.startScan(filters, settings(onlyMatchChanges = true), pendingIntent)
                if (firstMatchResult == 0) {
                    preferences(context).edit { putBoolean(BATCHED_KEY, false) }
                    Log.i(LOG_TAG, "Nearby scan: ${filters.size} devices, first match")
                    return
                }
                Log.i(LOG_TAG, "Nearby scan: first match failed: $firstMatchResult")
            }
            val batchedResult =
                scanner.startScan(filters, settings(onlyMatchChanges = false), pendingIntent)
            preferences(context).edit { putBoolean(BATCHED_KEY, batchedResult == 0) }
            Log.i(LOG_TAG, "Nearby scan: ${filters.size} devices, batched, result $batchedResult")
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Nearby scan: no Bluetooth scan permission, not registered", e)
        } catch (e: IllegalStateException) {
            // Bluetooth turned off after the check above.
            Log.w(LOG_TAG, "Nearby scan: Bluetooth off, not registered", e)
        }
    }

    private fun settings(onlyMatchChanges: Boolean): ScanSettings =
        ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .apply {
                if (onlyMatchChanges) {
                    setCallbackType(
                        ScanSettings.CALLBACK_TYPE_FIRST_MATCH or
                            ScanSettings.CALLBACK_TYPE_MATCH_LOST
                    )
                } else {
                    setReportDelay(BATCHED_REPORT_DELAY_MS)
                }
            }
            .build()

    private fun matchIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        PENDING_INTENT_REQUEST_CODE,
        Intent(context, ServiceStartWhenDevicesNearbyReceiver::class.java)
            .setAction(ServiceStartWhenDevicesNearbyReceiver.ACTION_NEARBY_SCAN_RESULT),
        // Mutable so Android can add the scan results.
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

    private fun keptDevices(context: Context): Map<String, CombustionProductType> =
        preferences(context).getStringSet(DEVICES_KEY, emptySet()).orEmpty()
            .mapNotNull { entry ->
                val serial = entry.substringBefore(':')
                val typeName = entry.substringAfter(':')
                val type = CombustionProductType.entries.firstOrNull { it.name == typeName }
                type?.let { serial to it }
            }
            .toMap()

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}

/**
 * The [addresses] in a batch of matches, at [nowMs], that came nearby: those not seen in
 * [lastSeen] (address to time), or seen there too long ago (see [isGone]).
 */
internal fun addressesComeNearby(
    lastSeen: Map<String, Long>,
    addresses: Set<String>,
    nowMs: Long,
): Set<String> =
    addresses.filterTo(mutableSetOf()) { address ->
        lastSeen[address]?.let { isGone(lastSeenMs = it, nowMs = nowMs) } ?: true
    }

// A device missing from the batches for longer than GONE_AFTER_MS went away, so its next match is
// it coming nearby again. A time after now is from before a reboot that forgetLastSeen missed,
// e.g. while the app was force-stopped.
private fun isGone(lastSeenMs: Long, nowMs: Long): Boolean =
    nowMs - lastSeenMs !in 0..GONE_AFTER_MS

/**
 * The start of the Combustion manufacturer data that the device with [serialNumber] advertises:
 * its type byte, then its serial number (a probe's as 4 bytes, least significant first; a
 * gauge's or engine's as 10 bytes of text, padded with zeros). Null for other types, which never
 * start the service.
 */
internal fun manufacturerDataStart(
    serialNumber: String,
    type: CombustionProductType,
): ByteArray? =
    when (type) {
        CombustionProductType.PROBE -> serialNumber.toLongOrNull(16)
            ?.takeIf { it in 0..0xFFFF_FFFFL }
            ?.let { serial ->
                byteArrayOf(type.type.toByte()) + ByteArray(4) { (serial shr (8 * it)).toByte() }
            }

        CombustionProductType.GAUGE, CombustionProductType.ENGINE ->
            serialNumber.toByteArray(Charsets.US_ASCII).takeIf { it.size <= TEXT_SERIAL_SIZE }
                // Padded like the advertised one, so "G1" doesn't also match "G12".
                ?.let { byteArrayOf(type.type.toByte()) + it.copyOf(TEXT_SERIAL_SIZE) }

        else -> null
    }
