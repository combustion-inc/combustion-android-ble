/*
 * Project: Combustion Inc. Android Framework
 * File: FirstCompletionTest.kt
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import java.util.Collections

@OptIn(ExperimentalCoroutinesApi::class)
class FirstCompletionTest {
    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `only the first result reaches the handler`() = runTest(mainDispatcher) {
        val results = mutableListOf<Boolean>()
        val completion = FirstCompletion(this, completionHandler = { results.add(it) })

        completion.complete(false)
        completion.complete(true)
        advanceUntilIdle()

        assertEquals(listOf(false), results)
    }

    @Test
    fun `results arriving at the same time on several threads reach the handler once`() =
        runTest(mainDispatcher) {
            repeat(50) {
                val results = Collections.synchronizedList(mutableListOf<Boolean>())
                val completion = FirstCompletion(this, completionHandler = { results.add(it) })

                (1..8).map {
                    async(Dispatchers.Default) { completion.complete(true) }
                }.awaitAll()
                advanceUntilIdle()

                assertEquals(1, results.size)
            }
        }

    @Test
    fun `the handler runs on the main dispatcher, not the caller's thread`() =
        runTest(mainDispatcher) {
            var handlerThread: Thread? = null
            val completion = FirstCompletion(
                this,
                completionHandler = { handlerThread = Thread.currentThread() },
            )

            val callerThread = async(Dispatchers.Default) {
                completion.complete(true)
                Thread.currentThread()
            }.await()
            advanceUntilIdle()

            // runTest runs the main dispatcher's tasks on the test thread
            assertEquals(Thread.currentThread(), handlerThread)
            assertNotEquals(callerThread, handlerThread)
        }

    @Test
    fun `a null handler is allowed`() = runTest(mainDispatcher) {
        FirstCompletion(this, completionHandler = null).complete(true)
        advanceUntilIdle()
    }
}
