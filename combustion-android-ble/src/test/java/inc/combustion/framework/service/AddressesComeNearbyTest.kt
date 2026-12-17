/*
 * Project: Combustion Inc. Android Framework
 * File: AddressesComeNearbyTest.kt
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

class AddressesComeNearbyTest {
    private val now = 1_000_000L

    @Test
    fun `a device not seen before came nearby`() {
        assertEquals(setOf("A"), addressesComeNearby(emptyMap(), setOf("A"), now))
    }

    @Test
    fun `a device seen in a recent batch is still nearby`() {
        assertEquals(emptySet(), addressesComeNearby(mapOf("A" to now - 30_000), setOf("A"), now))
    }

    @Test
    fun `a device last seen exactly a minute ago is still nearby`() {
        assertEquals(emptySet(), addressesComeNearby(mapOf("A" to now - 60_000), setOf("A"), now))
    }

    @Test
    fun `a device missing from the batches for over a minute came nearby again`() {
        assertEquals(setOf("A"), addressesComeNearby(mapOf("A" to now - 61_000), setOf("A"), now))
    }

    @Test
    fun `a time after now, from before a reboot, counts as gone`() {
        assertEquals(setOf("A"), addressesComeNearby(mapOf("A" to now + 5_000), setOf("A"), now))
    }

    @Test
    fun `only the devices that came nearby are returned`() {
        assertEquals(
            setOf("B"),
            addressesComeNearby(mapOf("A" to now - 1_000), setOf("A", "B"), now),
        )
    }
}
