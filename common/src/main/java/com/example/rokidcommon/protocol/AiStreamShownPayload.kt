// SPDX-License-Identifier: Apache-2.0
package com.example.rokidcommon.protocol

import org.json.JSONObject

/**
 * Structured JSON payload carried by [MessageType.AI_STREAM_SHOWN], sent once per streamed answer.
 *
 * [seq] is the chunk of [streamId] that made the first text visible. [sinceRecordingMs] is the time
 * from the end of the recording until that text was drawn. Both ends of it are read from the clock
 * of the glasses, so the clocks of the two devices never have to agree.
 */
data class AiStreamShownPayload(
    val streamId: String,
    val seq: Int,
    val sinceRecordingMs: Long
) {
    fun toJson(): String = JSONObject()
        .put("streamId", streamId)
        .put("seq", seq)
        .put("sinceRecordingMs", sinceRecordingMs)
        .toString()

    companion object {
        /** Anything longer is not a wait for an answer; it would only distort the metric. */
        const val MAX_SINCE_RECORDING_MS = 10 * 60 * 1000L

        fun fromJson(raw: String?): AiStreamShownPayload? = runCatching {
            val obj = JSONObject(raw ?: return null)
            val streamId = obj.getString("streamId")
            val seq = obj.getInt("seq")
            val sinceRecordingMs = obj.getLong("sinceRecordingMs")
            if (streamId.isBlank() || seq < 0 || sinceRecordingMs !in 0..MAX_SINCE_RECORDING_MS) return null
            AiStreamShownPayload(streamId, seq, sinceRecordingMs)
        }.getOrNull()
    }
}
