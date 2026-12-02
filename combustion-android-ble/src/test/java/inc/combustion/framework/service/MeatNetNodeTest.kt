/*
 * Project: Combustion Inc. Android Framework
 * File: MeatNetNodeTest.kt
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
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MeatNetNodeTest {

    private fun node(productType: CombustionProductType, version: FirmwareVersion?) = MeatNetNode(
        baseDevice = Device(mac = "AA:BB:CC:01:02:03", fwVersion = version, productType = productType),
        highRadioPower = false,
        isInProximityRange = false,
        isConnectionRequested = false,
    )

    private fun version(text: String) = FirmwareVersion.fromString(text)

    @Test
    fun `linking tables start at each product's first firmware with them`() {
        listOf(
            CombustionProductType.DISPLAY to ("v2.5.9" to "v2.6.0"),
            CombustionProductType.CHARGER to ("v2.5.9" to "v2.6.0"),
            CombustionProductType.GAUGE to ("v1.1.5" to "v1.2.0"),
            CombustionProductType.ENGINE to ("v0.2.1" to "v1.0.0"),
        ).forEach { (type, versions) ->
            val (before, first) = versions
            assertEquals(false, node(type, version(before)).hasLinkingTables, "$type $before")
            assertEquals(true, node(type, version(first)).hasLinkingTables, "$type $first")
        }
    }

    @Test
    fun `a development build after the first version has linking tables`() {
        assertEquals(true, node(CombustionProductType.CHARGER, version("v2.6.0-3-abc1234")).hasLinkingTables)
    }

    @Test
    fun `unknown when the firmware version or product type isn't known`() {
        assertNull(node(CombustionProductType.CHARGER, null).hasLinkingTables)
        assertNull(node(CombustionProductType.CHARGER, FirmwareVersion.INVALID).hasLinkingTables)
        assertNull(node(CombustionProductType.NODE, version("v2.6.0")).hasLinkingTables)
    }
}
