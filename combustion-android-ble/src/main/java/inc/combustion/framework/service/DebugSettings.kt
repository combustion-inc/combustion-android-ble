/*
 * Project: Combustion Inc. Android Framework
 * File: DebugSettings.kt
 * Author: https://github.com/miwright2
 *
 * MIT License
 *
 * Copyright (c) 2022. Combustion Inc.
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

class DebugSettings {
    companion object {
        var DEBUG_LOG_TRANSFER = false
        var DEBUG_LOG_SESSION_STATUS = false
        var DEBUG_LOG_LOG_MANAGER_IO = false
        var DEBUG_LOG_BLE_UART_IO = false
        var DEBUG_LOG_CONNECTION_STATE = false
        var DEBUG_LOG_BLE_OPERATIONS = false
        var DEBUG_LOG_SERVICE_LIFECYCLE = false
        var DEBUG_LOG_MESSAGE_REQUESTS = false
        var DEBUG_LOG_MESSAGE_RESPONSES = false

        // Logs every probe, gauge and engine status the managers receive, built with toString()
        // per status, so off by default.
        var DEBUG_LOG_DEVICE_STATUS = false
    }
}