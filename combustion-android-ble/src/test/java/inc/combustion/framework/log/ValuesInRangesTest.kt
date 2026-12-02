/*
 * Project: Combustion Inc. Android Framework
 * File: ValuesInRangesTest.kt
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

package inc.combustion.framework.log

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentSkipListMap

class ValuesInRangesTest {
    /** Sequence numbers 0..20 without 5..9, i.e. with a hole. */
    private val log = ConcurrentSkipListMap<UInt, String>().apply {
        ((0u..4u) + (10u..20u)).forEach { put(it, "v$it") }
    }

    private fun values(vararg sequenceNumbers: UInt) = sequenceNumbers.map { "v$it" }

    @Test
    fun `returns the values in a range`() {
        assertEquals(values(2u, 3u, 4u), log.valuesInRanges(listOf(2u..4u)))
    }

    @Test
    fun `returns the values in several ranges in order`() {
        assertEquals(values(0u, 1u, 19u, 20u), log.valuesInRanges(listOf(0u..1u, 19u..20u)))
    }

    @Test
    fun `skips sequence numbers without values`() {
        assertEquals(values(3u, 4u, 10u, 11u), log.valuesInRanges(listOf(3u..11u)))
        assertEquals(emptyList<String>(), log.valuesInRanges(listOf(5u..9u)))
        assertEquals(emptyList<String>(), log.valuesInRanges(listOf(21u..100u)))
    }

    @Test
    fun `ignores empty ranges`() {
        assertEquals(emptyList<String>(), log.valuesInRanges(emptyList()))
        assertEquals(values(1u), log.valuesInRanges(listOf(4u..2u, 1u..1u)))
    }

    @Test
    fun `returns each value once in order for unsorted and overlapping ranges`() {
        assertEquals(
            values(0u, 1u, 2u, 3u, 4u, 10u, 11u, 12u),
            log.valuesInRanges(listOf(10u..12u, 0u..3u, 2u..4u, 11u..11u)),
        )
    }

    @Test
    fun `merges unsorted, overlapping and touching ranges and drops empty ones`() {
        assertEquals(
            listOf(0u..9u, 20u..25u),
            listOf(5u..9u, 20u..25u, 0u..3u, 8u..6u, 2u..4u, 21u..22u).sortedAndMerged(),
        )
        assertEquals(listOf(0u..1u, 3u..4u), listOf(3u..4u, 0u..1u).sortedAndMerged())
        assertEquals(emptyList<UIntRange>(), listOf(4u..2u).sortedAndMerged())
    }

    @Test
    fun `merges ranges at the ends of the UInt range`() {
        assertEquals(listOf(0u..5u), listOf(0u..2u, 0u..5u).sortedAndMerged())
        assertEquals(
            listOf(10u..UInt.MAX_VALUE),
            listOf(UInt.MAX_VALUE..UInt.MAX_VALUE, 10u..(UInt.MAX_VALUE - 1u)).sortedAndMerged(),
        )
        assertEquals(
            listOf(UInt.MIN_VALUE..UInt.MAX_VALUE),
            listOf(UInt.MIN_VALUE..UInt.MAX_VALUE, 5u..UInt.MAX_VALUE).sortedAndMerged(),
        )
    }

    @Test
    fun `handles the ends of the UInt range`() {
        log[UInt.MAX_VALUE] = "max"

        assertEquals(values(20u) + "max", log.valuesInRanges(listOf(20u..UInt.MAX_VALUE)))
        assertEquals(values(0u, 1u), log.valuesInRanges(listOf(UInt.MIN_VALUE..1u)))
    }
}
