/*
 * Project: Combustion Inc. Android Framework
 * File: AnySuccessCompletionTest.kt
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

package inc.combustion.framework.ble

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Collections

class AnySuccessCompletionTest {
    @Test
    fun `a success after a failure reaches the handler as success`() = runTest {
        val results = mutableListOf<Boolean>()
        val completion = AnySuccessCompletion(linkCount = 2) { results.add(it) }

        completion.complete(false)
        assertEquals(emptyList<Boolean>(), results)

        completion.complete(true)
        assertEquals(listOf(true), results)
    }

    @Test
    fun `the first success reaches the handler and later results are ignored`() =
        runTest {
            val results = mutableListOf<Boolean>()
            val completion = AnySuccessCompletion(linkCount = 3) { results.add(it) }

            completion.complete(true)
            completion.complete(false)
            completion.complete(true)

            assertEquals(listOf(true), results)
        }

    @Test
    fun `failure reaches the handler once, after every link has failed`() =
        runTest {
            val results = mutableListOf<Boolean>()
            val completion = AnySuccessCompletion(linkCount = 3) { results.add(it) }

            completion.complete(false)
            completion.complete(false)
            assertEquals(emptyList<Boolean>(), results)

            completion.complete(false)
            assertEquals(listOf(false), results)
        }

    @Test
    fun `with no links, a success reaches the handler`() = runTest {
        val results = mutableListOf<Boolean>()
        AnySuccessCompletion(linkCount = 0) { results.add(it) }.complete(true)

        assertEquals(listOf(true), results)
    }

    @Test
    fun `results arriving at the same time on several threads reach the handler once`() =
        runTest {
            repeat(50) {
                val results = Collections.synchronizedList(mutableListOf<Boolean>())
                val completion = AnySuccessCompletion(linkCount = 8) { results.add(it) }

                (1..8).map {
                    async(Dispatchers.Default) { completion.complete(true) }
                }.awaitAll()

                assertEquals(listOf(true), results)
            }
        }

    @Test
    fun `failures arriving at the same time on several threads reach the handler once`() =
        runTest {
            repeat(50) {
                val results = Collections.synchronizedList(mutableListOf<Boolean>())
                val completion = AnySuccessCompletion(linkCount = 8) { results.add(it) }

                (1..8).map {
                    async(Dispatchers.Default) { completion.complete(false) }
                }.awaitAll()

                assertEquals(listOf(false), results)
            }
        }

    @Test
    fun `a success and the last failure arriving together reach the handler as success`() =
        runTest {
            repeat(500) {
                val results = Collections.synchronizedList(mutableListOf<Boolean>())
                val completion = AnySuccessCompletion(linkCount = 2) { results.add(it) }

                listOf(true, false).map { success ->
                    async(Dispatchers.Default) { completion.complete(success) }
                }.awaitAll()

                assertEquals(listOf(true), results)
            }
        }

    @Test
    fun `a null handler is allowed`() = runTest {
        AnySuccessCompletion(linkCount = 1, completionHandler = null).complete(true)
    }
}
