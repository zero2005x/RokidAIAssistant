// SPDX-License-Identifier: Apache-2.0
package com.example.rokidcommon.protocol

import org.json.JSONObject

/**
 * Structured JSON payload carried by [MessageType.AI_STREAM_DELTA] and [MessageType.AI_STREAM_END].
 *
 * - On [MessageType.AI_STREAM_DELTA], [text] is an incremental text chunk and [seq] is its 0-based
 *   order within [streamId].
 * - On [MessageType.AI_STREAM_END], [text] is the complete markdown-cleaned answer and [seq] is the
 *   total number of delta chunks sent for [streamId].
 */
data class AiStreamPayload(
    val streamId: String,
    val seq: Int,
    val text: String
) {
    fun toJson(): String = JSONObject()
        .put("streamId", streamId)
        .put("seq", seq)
        .put("text", text)
        .toString()

    companion object {
        fun fromJson(raw: String?): AiStreamPayload? = runCatching {
            val obj = JSONObject(raw ?: return null)
            if (!obj.has("streamId") || !obj.has("seq") || !obj.has("text") ||
                obj.isNull("streamId") || obj.isNull("text")
            ) return null
            val streamId = obj.getString("streamId")
            val seqDouble = obj.getDouble("seq")
            val text = obj.getString("text")
            if (streamId.isBlank() || !seqDouble.isFinite() || seqDouble < 0.0 ||
                seqDouble > Int.MAX_VALUE.toDouble() || seqDouble % 1.0 != 0.0
            ) return null
            AiStreamPayload(streamId = streamId, seq = seqDouble.toInt(), text = text)
        }.getOrNull()
    }
}
