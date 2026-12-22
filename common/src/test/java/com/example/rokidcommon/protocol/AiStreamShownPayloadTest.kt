// SPDX-License-Identifier: Apache-2.0
package com.example.rokidcommon.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AiStreamShownPayloadTest {

    @Test
    fun `the report survives the trip to the phone`() {
        val message = Message.fromJson(Message.aiStreamShown("s-1", 2, 2_450).toJson())!!

        assertThat(message.type).isEqualTo(MessageType.AI_STREAM_SHOWN)
        assertThat(AiStreamShownPayload.fromJson(message.payload)).isEqualTo(AiStreamShownPayload("s-1", 2, 2_450))
    }

    @Test
    fun `the limits themselves are accepted`() {
        for (ms in listOf(0L, AiStreamShownPayload.MAX_SINCE_RECORDING_MS)) {
            val payload = AiStreamShownPayload("s", 0, ms)
            assertThat(AiStreamShownPayload.fromJson(payload.toJson())).isEqualTo(payload)
        }
    }

    @Test
    fun `an unreadable or impossible report is ignored`() {
        val bad = listOf(
            null, "", "{not json", "{}",
            """{"seq":0,"sinceRecordingMs":5}""",
            """{"streamId":" ","seq":0,"sinceRecordingMs":5}""",
            """{"streamId":"s","sinceRecordingMs":5}""",
            """{"streamId":"s","seq":-1,"sinceRecordingMs":5}""",
            """{"streamId":"s","seq":0}""",
            """{"streamId":"s","seq":0,"sinceRecordingMs":"soon"}""",
            """{"streamId":"s","seq":0,"sinceRecordingMs":-1}""",
            """{"streamId":"s","seq":0,"sinceRecordingMs":600001}"""
        )
        for (raw in bad) assertThat(AiStreamShownPayload.fromJson(raw)).isNull()
    }
}
