// SPDX-License-Identifier: Apache-2.0
package io.github.zero2005x.glassesaicompanion.service

import com.example.rokidcommon.protocol.AiStreamShownPayload
import com.google.common.truth.Truth.assertThat
import io.github.zero2005x.glassesaicompanion.service.AnswerTiming.FirstText
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class AnswerTimingTest {

    private val timing = AnswerTiming("s")

    private fun pass(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
    private suspend fun result() = timing.awaitFirstText(timeoutMs = 50)

    @Test
    fun `what the phone did not spend itself is bluetooth`() = runBlocking<Unit> {
        pass(1_300)
        timing.onSent(0)
        pass(200)
        timing.onSent(1)

        // Chunk 0 was blank on the glasses, so the wait ends with chunk 1.
        timing.onShown(AiStreamShownPayload("s", 1, 2_100))

        assertThat(result()).isEqualTo(FirstText(2_100, 600))
    }

    @Test
    fun `only the first report counts`() = runBlocking<Unit> {
        timing.onSent(0)
        timing.onShown(AiStreamShownPayload("s", 0, 500))
        timing.onSent(1)
        timing.onShown(AiStreamShownPayload("s", 1, 900))
        timing.onShown(AiStreamShownPayload("s", 0, 900))

        assertThat(result()).isEqualTo(FirstText(500, 500))
    }

    @Test
    fun `a report for another answer or an unsent chunk is ignored`() = runBlocking<Unit> {
        timing.onSent(0)
        timing.onShown(AiStreamShownPayload("other", 0, 500))
        timing.onShown(AiStreamShownPayload("s", 7, 500))

        assertThat(result()).isNull()
    }

    @Test
    fun `a wait shorter than the phone's own part leaves bluetooth unknown`() = runBlocking<Unit> {
        pass(1_000)
        timing.onSent(0)
        timing.onShown(AiStreamShownPayload("s", 0, 400))

        assertThat(result()).isEqualTo(FirstText(400, null))
    }

    @Test
    fun `nothing is awaited when nothing was streamed`() = runBlocking<Unit> {
        assertThat(timing.awaitFirstText(timeoutMs = Long.MAX_VALUE)).isNull()
    }
}
