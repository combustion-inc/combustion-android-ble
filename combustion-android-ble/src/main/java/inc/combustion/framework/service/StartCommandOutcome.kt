/*
 * Project: Combustion Inc. Android Framework
 * File: StartCommandOutcome.kt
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

import android.app.Service

/** Whether [CombustionService] became a foreground service when it started. */
internal enum class ForegroundResult {
    /** It is a foreground service. */
    STARTED,

    /** Neither the app nor a [ServiceConfig] gave it a notification, so it runs in the background. */
    NO_NOTIFICATION,

    /** Android refused, e.g. a missing Bluetooth permission or the background start limit. */
    REFUSED,
}

/**
 * What [CombustionService.onStartCommand] does: whether it stops the service, and the start mode
 * it returns ([Service.START_STICKY] or [Service.START_NOT_STICKY]).
 */
internal data class StartCommandOutcome(val stopService: Boolean, val startMode: Int)

/**
 * The [StartCommandOutcome] for a start ([isRestart] false) or a restart by Android after it
 * killed the process ([isRestart] true).
 *
 * A start by the app without a notification keeps today's behaviour: the service runs in the
 * background. A restart has no app waiting on it, so it stops when it can't be a foreground
 * service, and returns [Service.START_NOT_STICKY] so Android doesn't keep retrying.
 */
internal fun startCommandOutcome(
    isRestart: Boolean,
    foreground: ForegroundResult,
    restartIfKilled: Boolean,
): StartCommandOutcome {
    val stop = foreground == ForegroundResult.REFUSED ||
        (isRestart && foreground == ForegroundResult.NO_NOTIFICATION)
    return StartCommandOutcome(
        stopService = stop,
        startMode = if (restartIfKilled && !stop) Service.START_STICKY else Service.START_NOT_STICKY,
    )
}
