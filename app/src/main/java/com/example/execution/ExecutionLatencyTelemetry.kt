package com.example.execution

enum class LatencyStage {
    NLP_PARSE,
    ACCESSIBILITY_SCAN,
    OCR_SCAN,
    TARGET_RESOLUTION,
    ACTION_EXECUTION,
    VERIFICATION,
}

data class StageStats(
    val count: Int,
    val minMs: Double,
    val maxMs: Double,
    val meanMs: Double,
    val medianMs: Double,
    val p90Ms: Double,
    val p95Ms: Double,
)

data class TelemetrySnapshot(
    val cachedHits: Int,
    val uncachedScans: Int,
    val localResolutions: Int,
    val geminiResolutions: Int,
)

class ExecutionLatencyTelemetry(
    private val nanoClock: () -> Long = { System.nanoTime() },
) {
    private val stageDurations = mutableMapOf<LatencyStage, MutableList<Double>>()
    private var cachedHitsCount = 0
    private var uncachedScansCount = 0
    private var localResolutionsCount = 0
    private var geminiResolutionsCount = 0

    @Synchronized
    fun recordDurationMs(stage: LatencyStage, durationMs: Double) {
        val list = stageDurations.getOrPut(stage) { mutableListOf() }
        list.add(durationMs)
    }

    fun nowNanos(): Long = nanoClock()

    fun recordElapsedSince(stage: LatencyStage, startNanos: Long): Double {
        val elapsedMs = (nanoClock() - startNanos) / 1_000_000.0
        recordDurationMs(stage, elapsedMs)
        return elapsedMs
    }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val rank = p * (sorted.size - 1)
        val lowerIdx = rank.toInt().coerceIn(0, sorted.size - 1)
        val upperIdx = (lowerIdx + 1).coerceIn(0, sorted.size - 1)
        val fraction = rank - lowerIdx
        return sorted[lowerIdx] + (sorted[upperIdx] - sorted[lowerIdx]) * fraction
    }

    @Synchronized
    fun getStageStats(stage: LatencyStage): StageStats? {
        val list = stageDurations[stage] ?: return null
        if (list.isEmpty()) return null
        val sorted = list.sorted()
        val count = sorted.size
        val minMs = sorted.first()
        val maxMs = sorted.last()
        val meanMs = sorted.average()
        val medianMs = if (count % 2 == 1) {
            sorted[count / 2]
        } else {
            (sorted[count / 2 - 1] + sorted[count / 2]) / 2.0
        }
        val p90Ms = percentile(sorted, 0.90)
        val p95Ms = percentile(sorted, 0.95)
        return StageStats(count, minMs, maxMs, meanMs, medianMs, p90Ms, p95Ms)
    }

    @Synchronized
    fun recordCacheOutcome(hit: Boolean) {
        if (hit) cachedHitsCount++ else uncachedScansCount++
    }

    @Synchronized
    fun recordResolutionChannel(usedGeminiVision: Boolean) {
        if (usedGeminiVision) geminiResolutionsCount++ else localResolutionsCount++
    }

    @Synchronized
    fun getSnapshot(): TelemetrySnapshot {
        return TelemetrySnapshot(
            cachedHits = cachedHitsCount,
            uncachedScans = uncachedScansCount,
            localResolutions = localResolutionsCount,
            geminiResolutions = geminiResolutionsCount,
        )
    }
}
