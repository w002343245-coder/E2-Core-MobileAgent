package com.agent.lite

import org.json.JSONArray
import org.json.JSONObject

enum class E2BotTaskStatus {
    QUEUED,
    RUNNING,
    WAITING_USER,
    INTERRUPTED,
    COMPLETED,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    companion object {
        fun fromWire(raw: String): E2BotTaskStatus =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: FAILED
    }
}

enum class E2BotWaitKind {
    NONE,
    SCREEN_PERMISSION,
    SCREEN_UNAVAILABLE,
    READ_CHECKPOINT,
    SIDE_EFFECT_UNCERTAIN,
    TAINT_CONFIRMATION;

    companion object {
        fun fromWire(raw: String): E2BotWaitKind =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: NONE
    }
}

data class E2BotStepEntry(
    val timestamp: Long,
    val stage: String,
    val detail: String
)

data class E2BotTask(
    val id: Long = 0L,
    val sessionId: Long,
    val title: String,
    val prompt: String,
    val status: E2BotTaskStatus = E2BotTaskStatus.QUEUED,
    val waitKind: E2BotWaitKind = E2BotWaitKind.NONE,
    val screenAuthorized: Boolean = false,
    val targetPackage: String = "",
    val stepCount: Int = 0,
    val lastStep: String = "",
    val pendingToolCallId: String = "",
    val pendingToolName: String = "",
    val pendingToolArgs: String = "",
    val pendingToolSideEffect: Boolean = false,
    val waitingReason: String = "",
    val resultText: String = "",
    val stepsLogJson: String = "[]",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    // Codex: task lifetime totals, including follow-ups.
    val tokenUsage: TokenUsage = TokenUsage(0, 0),
    val countedRequests: Int = 0,
    val partialUsage: Boolean = false
) {
    fun parseStepsLog(): List<E2BotStepEntry> {
        if (stepsLogJson.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(stepsLogJson)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                E2BotStepEntry(
                    timestamp = o.optLong("ts"),
                    stage = o.optString("stage"),
                    detail = o.optString("detail")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        fun appendStepJson(existingJson: String, stage: String, detail: String, now: Long = System.currentTimeMillis()): String {
            val arr = try {
                if (existingJson.isBlank()) JSONArray() else JSONArray(existingJson)
            } catch (_: Exception) {
                JSONArray()
            }
            // Keep latest 60 entries so row stays compact
            val trimmed = JSONArray()
            val startIdx = (arr.length() - 59).coerceAtLeast(0)
            for (i in startIdx until arr.length()) {
                trimmed.put(arr.getJSONObject(i))
            }
            trimmed.put(
                JSONObject()
                    .put("ts", now)
                    .put("stage", stage)
                    .put("detail", detail.take(240))
            )
            return trimmed.toString()
        }
    }
}
