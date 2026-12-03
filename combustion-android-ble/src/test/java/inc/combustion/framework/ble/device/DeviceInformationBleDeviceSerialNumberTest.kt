/*
 * Project: Combustion Inc. Android Framework
 * File: DeviceInformationBleDeviceSerialNumberTest.kt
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

import inc.combustion.framework.ble.device.DeviceInformationBleDevice.Companion.serialNumberFormatOf
import inc.combustion.framework.service.CombustionProductType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceInformationBleDeviceSerialNumberTest {

    @Test
    fun `a Node serial number is 10 uppercase letters or digits`() {
        listOf(
            CombustionProductType.NODE,
            CombustionProductType.GAUGE,
            CombustionProductType.DISPLAY,
            CombustionProductType.CHARGER,
            CombustionProductType.ENGINE,
        ).forEach { productType ->
            val format = serialNumberFormatOf(productType)!!
            assertTrue(format.matches("T100000IP9"))
            assertTrue(format.matches("CR1000411C"))
            // The 7-byte value behind the crash: a hardware revision, not a serial number.
            assertFalse(format.matches("V1.0-A1"))
            assertFalse(format.matches("T100000IP"))
            assertFalse(format.matches("T100000IP90"))
            assertFalse(format.matches("1000D564"))
        }
    }

    @Test
    fun `a probe serial number is 8 hex digits`() {
        val format = serialNumberFormatOf(CombustionProductType.PROBE)!!
        assertTrue(format.matches("1000D564"))
        assertFalse(format.matches("V2.11-A1"))
        assertFalse(format.matches("1000D56"))
        assertFalse(format.matches("T100000IP9"))
    }

    @Test
    fun `an unknown product has no serial number format`() {
        assertNull(serialNumberFormatOf(CombustionProductType.UNKNOWN))
    }
}
