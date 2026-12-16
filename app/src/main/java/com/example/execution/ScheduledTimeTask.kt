package com.example.execution

import org.json.JSONObject

enum class ScheduledTaskStatus {
    PENDING,
    TRIGGERED,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class ScheduledTimeTask(
    val id: String,
    val label: String,
    val commandText: String,
    val targetEpochMs: Long,
    val status: ScheduledTaskStatus = ScheduledTaskStatus.PENDING,
    val createdAtMs: Long = System.currentTimeMillis(),
    val lastResultSummary: String? = null,
) {
    fun toJson(): String {
        return JSONObject()
            .put("id", id)
            .put("label", label)
            .put("commandText", commandText)
            .put("targetEpochMs", targetEpochMs)
            .put("status", status.name)
            .put("createdAtMs", createdAtMs)
            .put("lastResultSummary", lastResultSummary ?: "")
            .toString()
    }

    companion object {
        fun fromJson(raw: String?): ScheduledTimeTask? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                val id = obj.optString("id").trim()
                val cmd = obj.optString("commandText").trim()
                val target = obj.optLong("targetEpochMs", 0L)
                if (id.isEmpty() || cmd.isEmpty() || target <= 0L) return null
                val statusName = obj.optString("status", ScheduledTaskStatus.PENDING.name)
                val status = ScheduledTaskStatus.entries.firstOrNull { it.name == statusName }
                    ?: ScheduledTaskStatus.PENDING
                ScheduledTimeTask(
                    id = id,
                    label = obj.optString("label").ifBlank { cmd.take(48) },
                    commandText = cmd,
                    targetEpochMs = target,
                    status = status,
                    createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                    lastResultSummary = obj.optString("lastResultSummary").takeIf { it.isNotBlank() },
                )
            }.getOrNull()
        }
    }
}
