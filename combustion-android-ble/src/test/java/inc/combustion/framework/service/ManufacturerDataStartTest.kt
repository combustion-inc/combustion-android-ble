/*
 * Project: Combustion Inc. Android Framework
 * File: ManufacturerDataStartTest.kt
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

import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class ManufacturerDataStartTest {

    @Test
    fun `a probe matches its type and its serial number least significant byte first`() {
        assertContentEquals(
            byteArrayOf(0x01, 0x64, 0xD5.toByte(), 0x00, 0x10),
            manufacturerDataStart("1000D564", CombustionProductType.PROBE),
        )
    }

    @Test
    fun `a gauge or engine matches its type and its serial number as text`() {
        assertContentEquals(
            byteArrayOf(0x03) + "GA12345678".toByteArray(),
            manufacturerDataStart("GA12345678", CombustionProductType.GAUGE),
        )
        assertContentEquals(
            byteArrayOf(0x06) + "EN12345678".toByteArray(),
            manufacturerDataStart("EN12345678", CombustionProductType.ENGINE),
        )
    }

    @Test
    fun `a shorter gauge serial number is padded with zeros, as advertised`() {
        assertContentEquals(
            byteArrayOf(0x03) + "G1".toByteArray() + ByteArray(8),
            manufacturerDataStart("G1", CombustionProductType.GAUGE),
        )
    }

    @Test
    fun `nodes, displays and boosters never start the service`() {
        listOf(
            CombustionProductType.NODE,
            CombustionProductType.DISPLAY,
            CombustionProductType.CHARGER,
        )
            .forEach { assertNull(manufacturerDataStart("1000D564", it)) }
    }

    @Test
    fun `a serial number that doesn't fit the type is left out`() {
        assertNull(manufacturerDataStart("not hex", CombustionProductType.PROBE))
        assertNull(manufacturerDataStart("1FFFFFFFF", CombustionProductType.PROBE))
        assertNull(manufacturerDataStart("ELEVENCHARS", CombustionProductType.GAUGE))
    }
}
