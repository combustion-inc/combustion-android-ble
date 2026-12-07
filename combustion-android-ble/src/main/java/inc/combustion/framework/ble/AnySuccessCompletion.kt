/*
 * Project: Combustion Inc. Android Framework
 * File: AnySuccessCompletion.kt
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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tells an app's completion handler, on the main thread, whether any of several links succeeded:
 * true as soon as one succeeds, false once all of them have failed or timed out. For a command
 * sent over several links at once, whose responses can arrive at the same time on the links' own
 * UART coroutines. Each link must call [complete] exactly once. With no links, call it once with
 * true.
 */
internal class AnySuccessCompletion(
    private val scope: CoroutineScope,
    linkCount: Int,
    private val completionHandler: ((Boolean) -> Unit)?,
) {
    private val completed = AtomicBoolean(false)
    private val linksLeft = AtomicInteger(linkCount)

    fun complete(success: Boolean) {
        // Only failures count down, so reaching zero means no link succeeded. Counting successes
        // too would let the last failure report false before a concurrent success reports true.
        if (success || linksLeft.decrementAndGet() == 0) {
            report(success)
        }
    }

    private fun report(success: Boolean) {
        if (!completed.compareAndSet(false, true)) return
        completionHandler?.let { handler ->
            scope.launch(Dispatchers.Main.immediate) { handler(success) }
        }
    }
}
