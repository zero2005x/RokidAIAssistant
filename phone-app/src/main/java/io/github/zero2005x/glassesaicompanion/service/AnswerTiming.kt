// SPDX-License-Identifier: Apache-2.0
package io.github.zero2005x.glassesaicompanion.service

import android.os.SystemClock
import com.example.rokidcommon.protocol.AiStreamShownPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Times one answer that is streamed to the glasses until its first text is on their display.
 *
 * The glasses measure the whole wait, from the end of the recording to the first drawn text. The
 * phone knows how much of it passed here, between receiving the recording and sending the chunk that
 * was drawn. The rest is Bluetooth in both directions plus drawing. Each device only subtracts times
 * of its own clock.
 */
internal class AnswerTiming(
    private val streamId: String,
    private val receivedAt: Long = SystemClock.elapsedRealtime()
) {
    /** @property bluetoothMs null when the two measurements contradict each other */
    data class FirstText(val sinceRecordingMs: Long, val bluetoothMs: Long?)

    private val sentAt = ConcurrentHashMap<Int, Long>()
    private val firstText = CompletableDeferred<FirstText>()

    fun onSent(seq: Int) {
        if (!firstText.isCompleted) sentAt[seq] = SystemClock.elapsedRealtime()
    }

    fun onShown(report: AiStreamShownPayload) {
        val sent = sentAt[report.seq]
        if (report.streamId != streamId || sent == null) return
        val outsidePhone = report.sinceRecordingMs - (sent - receivedAt)
        firstText.complete(FirstText(report.sinceRecordingMs, outsidePhone.takeIf { it >= 0 }))
    }

    /** The report, or null when nothing was sent or the glasses stay silent for [timeoutMs]. */
    suspend fun awaitFirstText(timeoutMs: Long = REPORT_TIMEOUT_MS): FirstText? =
        if (sentAt.isEmpty()) null else withTimeoutOrNull(timeoutMs) { firstText.await() }

    private companion object {
        const val REPORT_TIMEOUT_MS = 30_000L
    }
}
