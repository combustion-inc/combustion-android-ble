/*
 * Project: Combustion Inc. Android Framework
 * File: DeviceConnectionLock.kt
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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Allows one Bluetooth connection per device (MAC address) at a time.
 *
 * Each [BleDevice] has its own Kable Peripheral, which is a separate GATT client. Two of them
 * connected to the same device at once (for example a Node's own connection and its
 * [DfuBleDevice] connection) share one Bluetooth link, and their reads can get each other's
 * replies or fail.
 *
 * The owner is the Peripheral. It can take the lock several times (one per connect call), and the
 * lock is free once each of those has [release]d it.
 */
internal class DeviceConnectionLock {
    private data class Holder(val owner: Any, val count: Int)

    private val holders = MutableStateFlow<Map<String, Holder>>(emptyMap())

    /** Suspends until no other owner holds [mac], then holds it for [owner]. */
    suspend fun acquire(mac: String, owner: Any) {
        while (true) {
            var acquired = false
            holders.update { current ->
                val holder = current[mac]
                when {
                    holder == null -> {
                        acquired = true
                        current + (mac to Holder(owner, 1))
                    }

                    holder.owner === owner -> {
                        acquired = true
                        current + (mac to holder.copy(count = holder.count + 1))
                    }

                    else -> {
                        acquired = false
                        current
                    }
                }
            }
            if (acquired) return

            // Also wakes when this owner already holds it: StateFlow delivers only the latest value,
            // so a free moment can be missed if another call by the same owner takes it first.
            holders.first { it[mac].let { holder -> holder == null || holder.owner === owner } }
        }
    }

    /** Releases one [acquire] of [mac] by [owner]. Does nothing if [owner] doesn't hold it. */
    fun release(mac: String, owner: Any) {
        holders.update { current ->
            val holder = current[mac]
            when {
                holder == null || holder.owner !== owner -> current
                holder.count > 1 -> current + (mac to holder.copy(count = holder.count - 1))
                else -> current - mac
            }
        }
    }

    /** True if an owner other than [owner] holds [mac]. */
    fun isHeldByOther(mac: String, owner: Any): Boolean =
        holders.value[mac]?.let { it.owner !== owner } ?: false

    companion object {
        /** The lock shared by all devices. */
        val instance = DeviceConnectionLock()
    }
}
