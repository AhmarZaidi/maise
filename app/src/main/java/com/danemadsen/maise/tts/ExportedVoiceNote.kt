package com.danemadsen.maise.tts

import org.json.JSONArray
import org.json.JSONObject

data class ChunkTiming(
    val startChar: Int,
    val endChar: Int,
    val startMs: Long,
    val endMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("startChar", startChar)
        put("endChar", endChar)
        put("startMs", startMs)
        put("endMs", endMs)
    }

    companion object {
        fun fromJson(json: JSONObject): ChunkTiming = ChunkTiming(
            startChar = json.getInt("startChar"),
            endChar = json.getInt("endChar"),
            startMs = json.getLong("startMs"),
            endMs = json.getLong("endMs")
        )
    }
}

data class ExportedVoiceNote(
    val id: String,
    var title: String,
    val text: String,
    val voiceId: String,
    val voiceName: String,
    var durationMs: Long,
    val createdAt: Long,
    val audioFileName: String,
    var timings: List<ChunkTiming>,
    var lastPositionMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("text", text)
        put("voiceId", voiceId)
        put("voiceName", voiceName)
        put("durationMs", durationMs)
        put("createdAt", createdAt)
        put("audioFileName", audioFileName)
        put("lastPositionMs", lastPositionMs)
        val timingsArray = JSONArray()
        timings.forEach { timingsArray.put(it.toJson()) }
        put("timings", timingsArray)
    }

    companion object {
        fun fromJson(json: JSONObject): ExportedVoiceNote {
            val timingsList = mutableListOf<ChunkTiming>()
            val timingsArray = json.optJSONArray("timings")
            if (timingsArray != null) {
                for (i in 0 until timingsArray.length()) {
                    timingsList.add(ChunkTiming.fromJson(timingsArray.getJSONObject(i)))
                }
            }
            return ExportedVoiceNote(
                id = json.getString("id"),
                title = json.getString("title"),
                text = json.getString("text"),
                voiceId = json.getString("voiceId"),
                voiceName = json.getString("voiceName"),
                durationMs = json.getLong("durationMs"),
                createdAt = json.getLong("createdAt"),
                audioFileName = json.getString("audioFileName"),
                timings = timingsList,
                lastPositionMs = json.optLong("lastPositionMs", 0L)
            )
        }
    }
}
