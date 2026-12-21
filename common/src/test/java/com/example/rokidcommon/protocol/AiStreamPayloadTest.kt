// SPDX-License-Identifier: Apache-2.0
package com.example.rokidcommon.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AiStreamPayloadTest {

    @Test
    fun `payload roundtrips through JSON with special characters and CJK`() {
        val original = AiStreamPayload(
            streamId = "stream-42",
            seq = 3,
            text = "你好，世界！\n\"quoted\" 🌍"
        )

        val restored = AiStreamPayload.fromJson(original.toJson())

        assertThat(restored).isEqualTo(original)
    }

    @Test
    fun `message factories wrap delta and end payloads for wire roundtrip`() {
        val deltaMsg = Message.aiStreamDelta("s-1", 0, "First ")
        val endMsg = Message.aiStreamEnd("s-1", 1, "First chunk")

        val restoredDelta = Message.fromJson(deltaMsg.toJson())!!
        val restoredEnd = Message.fromJson(endMsg.toJson())!!

        assertThat(restoredDelta.type).isEqualTo(MessageType.AI_STREAM_DELTA)
        assertThat(AiStreamPayload.fromJson(restoredDelta.payload))
            .isEqualTo(AiStreamPayload("s-1", 0, "First "))

        assertThat(restoredEnd.type).isEqualTo(MessageType.AI_STREAM_END)
        assertThat(AiStreamPayload.fromJson(restoredEnd.payload))
            .isEqualTo(AiStreamPayload("s-1", 1, "First chunk"))
    }

    @Test
    fun `malformed or out of range payloads return null without throwing`() {
        assertThat(AiStreamPayload.fromJson(null)).isNull()
        assertThat(AiStreamPayload.fromJson("")).isNull()
        assertThat(AiStreamPayload.fromJson("{not json")).isNull()
        assertThat(AiStreamPayload.fromJson("{}")).isNull()
        assertThat(AiStreamPayload.fromJson("""{"streamId":"s","seq":0}""")).isNull()
        assertThat(AiStreamPayload.fromJson("""{"streamId":null,"seq":0,"text":"hi"}""")).isNull()
        assertThat(AiStreamPayload.fromJson("""{"streamId":"s","seq":0,"text":null}""")).isNull()
        assertThat(AiStreamPayload.fromJson("""{"streamId":"   ","seq":0,"text":"hi"}""")).isNull()
        assertThat(AiStreamPayload.fromJson("""{"streamId":"s","seq":-1,"text":"hi"}""")).isNull()
        assertThat(AiStreamPayload.fromJson("""{"streamId":"s","seq":1.5,"text":"hi"}""")).isNull()
        assertThat(AiStreamPayload.fromJson("""{"streamId":"s","seq":9999999999999,"text":"hi"}""")).isNull()
        assertThat(AiStreamPayload.fromJson("""{"streamId":"s","seq":"zero","text":"hi"}""")).isNull()
    }
}
