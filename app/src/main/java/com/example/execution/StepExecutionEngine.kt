package com.example.execution

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Privacy-safe per-stage execution latency summary (zero PII, zero screenshots, zero messages).
 */
data class ExecutionLatencyMetrics(
    val commandUnderstandingMs: Long = 0L,
    val localPlannerMs: Long = 0L,
    val geminiPlanningMs: Long = 0L,
    val screenCaptureMs: Long = 0L,
    val accessibilityMs: Long = 0L,
    val uiMemoryMs: Long = 0L,
    val openCvMs: Long = 0L,
    val ocrMs: Long = 0L,
    val fusionMs: Long = 0L,
    val visionFallbackMs: Long = 0L,
    val actionMs: Long = 0L,
    val waitingDurationMs: Long = 0L,
    val verificationMs: Long = 0L,
    val recoveryMs: Long = 0L,
    val lateResultsIgnoredCount: Int = 0,
    val totalEndToEndMs: Long = 0L,
) {
    fun accumulate(delta: ExecutionLatencyMetrics): ExecutionLatencyMetrics = copy(
        commandUnderstandingMs = commandUnderstandingMs + delta.commandUnderstandingMs,
        localPlannerMs = localPlannerMs + delta.localPlannerMs,
        geminiPlanningMs = geminiPlanningMs + delta.geminiPlanningMs,
        screenCaptureMs = screenCaptureMs + delta.screenCaptureMs,
        accessibilityMs = accessibilityMs + delta.accessibilityMs,
        uiMemoryMs = uiMemoryMs + delta.uiMemoryMs,
        openCvMs = openCvMs + delta.openCvMs,
        ocrMs = ocrMs + delta.ocrMs,
        fusionMs = fusionMs + delta.fusionMs,
        visionFallbackMs = visionFallbackMs + delta.visionFallbackMs,
        actionMs = actionMs + delta.actionMs,
        waitingDurationMs = waitingDurationMs + delta.waitingDurationMs,
        verificationMs = verificationMs + delta.verificationMs,
        recoveryMs = recoveryMs + delta.recoveryMs,
        lateResultsIgnoredCount = lateResultsIgnoredCount + delta.lateResultsIgnoredCount,
    )
}

/**
 * Shared long-horizon execution context carried across multi-app steps and persisted in
 * [com.example.data.LavaMemoryStore] checkpoints so interrupted or time-delayed workflows
 * resume cleanly without losing discovered files, links, captions, or installed packages.
 */
data class WorkflowExecutionContext(
    val originalObjective: String = "",
    val artifacts: MutableMap<String, String> = linkedMapOf(),
    val verifiedFiles: MutableMap<String, VerifiedFileArtifact> = linkedMapOf(),
    val verifiedStepIds: MutableSet<String> = linkedSetOf(),
    val observedNormalIntervalsMs: MutableList<Long> = mutableListOf(),
    val observedWaitingIntervalsMs: MutableList<Long> = mutableListOf(),
    var activeAppPackage: String? = null,
    var activeAppLabel: String? = null,
    var latencyMetrics: ExecutionLatencyMetrics = ExecutionLatencyMetrics(),
) {
    fun putArtifact(key: String, value: String) {
        if (key.isNotBlank() && value.isNotBlank()) {
            artifacts[key] = value
        }
    }

    fun getArtifact(key: String?): String? = key?.let { artifacts[it] }
}

/**
 * Pure-Kotlin JSON codec for [PlannedStepTask] + [WorkflowExecutionContext] checkpoints.
 * Zero dependency on Android's `org.json` so checkpoint round-trips behave identically
 * on Android devices and JVM unit tests.
 */
object WorkflowCheckpointCodec {
    private fun esc(s: String?): String {
        val raw = s.orEmpty()
        val sb = StringBuilder(raw.length + 2)
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun encode(task: PlannedStepTask, context: WorkflowExecutionContext): String {
        val stepsJson = task.steps.joinToString(",") { s ->
            buildString {
                append('{')
                append("\"id\":").append(esc(s.id)).append(',')
                append("\"index\":").append(s.index).append(',')
                append("\"title\":").append(esc(s.title)).append(',')
                append("\"actionKind\":").append(esc(s.actionKind.name)).append(',')
                append("\"mode\":").append(esc(s.mode.name)).append(',')
                append("\"status\":").append(esc(s.status.name)).append(',')
                append("\"detail\":").append(esc(s.detail)).append(',')
                append("\"targetAppQuery\":").append(esc(s.targetAppQuery)).append(',')
                append("\"targetPackage\":").append(esc(s.targetPackage)).append(',')
                append("\"recipient\":").append(esc(s.recipient)).append(',')
                append("\"textPayload\":").append(esc(s.textPayload)).append(',')
                append("\"targetElementQuery\":").append(esc(s.targetElementQuery)).append(',')
                append("\"url\":").append(esc(s.url)).append(',')
                append("\"panelAction\":").append(esc(s.panelAction)).append(',')
                append("\"waitMs\":").append(s.waitMs).append(',')
                append("\"waitOperationKind\":").append(esc(s.waitOperationKind?.name)).append(',')
                append("\"waitConditionText\":").append(esc(s.waitConditionText)).append(',')
                append("\"waitDisappearText\":").append(esc(s.waitDisappearText)).append(',')
                append("\"waitTargetPercentage\":").append(s.waitTargetPercentage ?: -1).append(',')
                append("\"timeWaitMode\":").append(esc(s.timeWaitMode?.name)).append(',')
                append("\"targetEpochMs\":").append(s.targetEpochMs).append(',')
                append("\"fileAction\":").append(esc(s.fileAction)).append(',')
                append("\"fileSourcePath\":").append(esc(s.fileSourcePath)).append(',')
                append("\"fileTargetPath\":").append(esc(s.fileTargetPath)).append(',')
                append("\"requiresConfirmation\":").append(s.requiresConfirmation).append(',')
                append("\"contextOutputKey\":").append(esc(s.contextOutputKey)).append(',')
                append("\"contextInputKey\":").append(esc(s.contextInputKey)).append(',')
                append("\"dependencies\":[").append(s.dependencies.joinToString(",") { esc(it) }).append("],")
                append("\"verificationRequirement\":").append(esc(s.verificationRequirement)).append(',')
                append("\"maxRetries\":").append(s.maxRetries).append(',')
                append("\"canBatchNonUiPrep\":").append(s.canBatchNonUiPrep)
                append('}')
            }
        }
        val artifactsJson = context.artifacts.entries.joinToString(",") { (k, v) -> "${esc(k)}:${esc(v)}" }
        val verifiedIdsJson = context.verifiedStepIds.joinToString(",") { esc(it) }
        return buildString {
            append('{')
            append("\"id\":").append(esc(task.id)).append(',')
            append("\"originalCommand\":").append(esc(task.originalCommand)).append(',')
            append("\"summaryTitle\":").append(esc(task.summaryTitle)).append(',')
            append("\"targetAppPackage\":").append(esc(task.targetAppPackage)).append(',')
            append("\"targetAppLabel\":").append(esc(task.targetAppLabel)).append(',')
            append("\"steps\":[").append(stepsJson).append("],")
            append("\"context\":{")
            append("\"originalObjective\":").append(esc(context.originalObjective)).append(',')
            append("\"activeAppPackage\":").append(esc(context.activeAppPackage)).append(',')
            append("\"activeAppLabel\":").append(esc(context.activeAppLabel)).append(',')
            append("\"artifacts\":{").append(artifactsJson).append("},")
            append("\"verifiedStepIds\":[").append(verifiedIdsJson).append("]")
            append("}}")
        }
    }

    fun decode(rawJson: String): Pair<PlannedStepTask, WorkflowExecutionContext>? {
        return runCatching {
            val root = SimpleJsonParser(rawJson).parseValue() as? Map<*, *> ?: return null
            val stepsArr = root["steps"] as? List<*> ?: return null
            val steps = mutableListOf<ExecutionStep>()
            stepsArr.forEachIndexed { i, item ->
                val o = item as? Map<*, *> ?: return@forEachIndexed
                val kind = runCatching { StepActionKind.valueOf(o.s("actionKind")) }.getOrNull() ?: return@forEachIndexed
                val pct = o.num("waitTargetPercentage")?.toInt()?.takeIf { it >= 0 }
                steps.add(
                    ExecutionStep(
                        id = o.s("id").ifBlank { "step_${i + 1}" },
                        index = o.num("index")?.toInt() ?: (i + 1),
                        title = o.s("title"),
                        actionKind = kind,
                        mode = runCatching { StepExecutionMode.valueOf(o.s("mode")) }.getOrDefault(StepExecutionMode.DIRECT),
                        status = runCatching { StepStatus.valueOf(o.s("status")) }.getOrDefault(StepStatus.PENDING),
                        detail = o.s("detail"),
                        targetAppQuery = o.s("targetAppQuery").ifBlank { null },
                        targetPackage = o.s("targetPackage").ifBlank { null },
                        recipient = o.s("recipient").ifBlank { null },
                        textPayload = o.s("textPayload").ifBlank { null },
                        targetElementQuery = o.s("targetElementQuery").ifBlank { null },
                        url = o.s("url").ifBlank { null },
                        panelAction = o.s("panelAction").ifBlank { null },
                        waitMs = o.num("waitMs")?.toLong() ?: 0L,
                        waitOperationKind = o.s("waitOperationKind").ifBlank { null }
                            ?.let { runCatching { WaitOperationKind.valueOf(it) }.getOrNull() },
                        waitConditionText = o.s("waitConditionText").ifBlank { null },
                        waitDisappearText = o.s("waitDisappearText").ifBlank { null },
                        waitTargetPercentage = pct,
                        timeWaitMode = o.s("timeWaitMode").ifBlank { null }
                            ?.let { runCatching { TimeWaitMode.valueOf(it) }.getOrNull() },
                        targetEpochMs = o.num("targetEpochMs")?.toLong() ?: 0L,
                        fileAction = o.s("fileAction").ifBlank { null },
                        fileSourcePath = o.s("fileSourcePath").ifBlank { null },
                        fileTargetPath = o.s("fileTargetPath").ifBlank { null },
                        requiresConfirmation = (o["requiresConfirmation"] as? Boolean) ?: false,
                        contextOutputKey = o.s("contextOutputKey").ifBlank { null },
                        contextInputKey = o.s("contextInputKey").ifBlank { null },
                        dependencies = (o["dependencies"] as? List<*>)
                            ?.mapNotNull { it?.toString()?.takeIf { dep -> dep.isNotBlank() } }
                            .orEmpty(),
                        verificationRequirement = o.s("verificationRequirement"),
                        maxRetries = o.num("maxRetries")?.toInt() ?: 2,
                        canBatchNonUiPrep = (o["canBatchNonUiPrep"] as? Boolean) ?: false,
                    )
                )
            }
            val task = PlannedStepTask(
                id = root.s("id").ifBlank { "resumed_task" },
                originalCommand = root.s("originalCommand"),
                summaryTitle = root.s("summaryTitle").ifBlank { "Resumed Workflow" },
                steps = steps,
                targetAppPackage = root.s("targetAppPackage").ifBlank { null },
                targetAppLabel = root.s("targetAppLabel").ifBlank { null },
            )
            val ctxMap = root["context"] as? Map<*, *>
            val ctx = WorkflowExecutionContext(
                originalObjective = ctxMap?.s("originalObjective").orEmpty(),
                activeAppPackage = ctxMap?.s("activeAppPackage")?.ifBlank { null },
                activeAppLabel = ctxMap?.s("activeAppLabel")?.ifBlank { null },
            )
            (ctxMap?.get("artifacts") as? Map<*, *>)?.forEach { (k, v) ->
                val ks = k?.toString().orEmpty()
                val vs = v?.toString().orEmpty()
                if (ks.isNotBlank() && vs.isNotBlank()) ctx.artifacts[ks] = vs
            }
            (ctxMap?.get("verifiedStepIds") as? List<*>)?.forEach { id ->
                id?.toString()?.takeIf { it.isNotBlank() }?.let { ctx.verifiedStepIds.add(it) }
            }
            task to ctx
        }.getOrNull()
    }

    private fun Map<*, *>.s(key: String): String = (this[key] as? String).orEmpty()
    private fun Map<*, *>.num(key: String): Number? = this[key] as? Number

    private class SimpleJsonParser(private val src: String) {
        private var pos = 0
        private fun skipWs() { while (pos < src.length && src[pos].isWhitespace()) pos++ }
        fun parseValue(): Any? {
            skipWs()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> { pos += 4; true }
                'f' -> { pos += 5; false }
                'n' -> { pos += 4; null }
                else -> parseNum()
            }
        }
        private fun parseObj(): Map<String, Any?> {
            val out = linkedMapOf<String, Any?>()
            pos++ // '{'
            skipWs()
            if (pos < src.length && src[pos] == '}') { pos++; return out }
            while (pos < src.length) {
                skipWs()
                val key = parseStr()
                skipWs()
                if (pos < src.length && src[pos] == ':') pos++
                out[key] = parseValue()
                skipWs()
                if (pos < src.length && src[pos] == ',') { pos++; continue }
                if (pos < src.length && src[pos] == '}') { pos++; break }
                break
            }
            return out
        }
        private fun parseArr(): List<Any?> {
            val out = mutableListOf<Any?>()
            pos++ // '['
            skipWs()
            if (pos < src.length && src[pos] == ']') { pos++; return out }
            while (pos < src.length) {
                out.add(parseValue())
                skipWs()
                if (pos < src.length && src[pos] == ',') { pos++; continue }
                if (pos < src.length && src[pos] == ']') { pos++; break }
                break
            }
            return out
        }
        private fun parseStr(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                if (c == '"') break
                if (c == '\\' && pos < src.length) {
                    when (val n = src[pos++]) {
                        '"', '\\', '/' -> sb.append(n)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (pos + 4 <= src.length) {
                            sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(n)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }
        private fun parseNum(): Number {
            val start = pos
            if (pos < src.length && src[pos] == '-') pos++
            while (pos < src.length && (src[pos].isDigit() || src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E' || src[pos] == '+' || src[pos] == '-')) {
                if ((src[pos] == '+' || src[pos] == '-') && pos > start && src[pos - 1] != 'e' && src[pos - 1] != 'E') break
                pos++
            }
            val token = src.substring(start, pos)
            return token.toLongOrNull() ?: token.toDoubleOrNull() ?: 0L
        }
    }
}

data class StepOutcome(
    val success: Boolean,
    val detail: String,
    val modeUsed: StepExecutionMode = StepExecutionMode.DIRECT,
    val skipRemainingAutoSend: Boolean = false,
    val fallbackReplacementSteps: List<ExecutionStep> = emptyList(),
    val contextUpdates: Map<String, String> = emptyMap(),
    val discoveredFile: VerifiedFileArtifact? = null,
    val observedWaitIntervalsMs: List<Long> = emptyList(),
    val isRecoverableFailure: Boolean = false,
    val stageLatencies: ExecutionLatencyMetrics? = null,
)

fun interface SingleStepExecutor {
    suspend fun executeStep(step: ExecutionStep): StepOutcome
}

fun interface ContextualStepExecutor {
    suspend fun executeStep(step: ExecutionStep, context: WorkflowExecutionContext): StepOutcome
}

data class StepTaskRunResult(
    val completed: Boolean,
    val finalState: StepExecutionOverlayState,
    val summary: String,
    val context: WorkflowExecutionContext = WorkflowExecutionContext(),
    val cancelledByConfirmation: Boolean = false,
    val latencyMetrics: ExecutionLatencyMetrics = context.latencyMetrics,
)

/**
 * Thread-safe controller allowing in-flight dynamic task graph mutations while
 * [StepExecutionEngine.executePlan] is actively running:
 * - Append follow-up steps dynamically without restarting.
 * - Replace incompatible pending steps when the user changes their mind mid-run.
 * - Cancel specific pending steps (e.g. "Message mat bhej, sirf chat open kar").
 * Completed and skipped steps are strictly preserved and NEVER repeated.
 */
class DynamicTaskGraphController {
    internal sealed interface Mutation {
        data class Append(val steps: List<ExecutionStep>, val reason: String) : Mutation
        data class ReplacePending(val steps: List<ExecutionStep>, val reason: String) : Mutation
        data class CancelPending(val reason: String, val predicate: (ExecutionStep) -> Boolean) : Mutation
    }

    private val queue = ConcurrentLinkedQueue<Mutation>()

    @Volatile
    var lastAppliedMutationReason: String? = null
        internal set

    fun appendSteps(steps: List<ExecutionStep>, reason: String = "Dynamic step append") {
        if (steps.isNotEmpty()) queue.add(Mutation.Append(steps, reason))
    }

    fun replacePendingSteps(newPendingSteps: List<ExecutionStep>, reason: String = "Dynamic plan update") {
        queue.add(Mutation.ReplacePending(newPendingSteps, reason))
    }

    fun cancelPendingMatching(reason: String, predicate: (ExecutionStep) -> Boolean) {
        queue.add(Mutation.CancelPending(reason, predicate))
    }

    internal fun drainMutations(): List<Mutation> {
        val drained = mutableListOf<Mutation>()
        while (true) {
            val next = queue.poll() ?: break
            drained.add(next)
        }
        return drained
    }
}

/**
 * Long-horizon, unlimited-step dynamic execution engine for [PlannedStepTask].
 *
 * Capabilities:
 * - Zero artificial step limit — executes arbitrarily long multi-app workflows end to end.
 * - Dynamic in-flight task graph updates via [DynamicTaskGraphController] (append, replace pending,
 *   cancel incompatible pending steps mid-run without restarting or repeating completed steps).
 * - Explicit step dependency verification before step execution.
 * - Concurrent batching for compatible independent non-UI preparation steps (`canBatchNonUiPrep`),
 *   while strictly serializing all UI interactions.
 * - Carries [WorkflowExecutionContext] across every app transition (files, links, captions, packages).
 * - Preserves independent Normal Execution Interval (dynamic via [normalIntervalMsProvider])
 *   separate from Waiting Operation Interval (used inside wait steps).
 * - Persists durable checkpoints via [onCheckpoint] so interrupted workflows resume from the
 *   exact next incomplete action.
 * - Supports explicit user confirmation gates ONLY when genuinely required for consequential actions.
 */
class StepExecutionEngine(
    private val contextualExecutor: ContextualStepExecutor,
    private val maxUiRecoveryRetries: Int = 2,
    private val normalIntervalMsProvider: () -> Long = { 2000L },
    private val confirmationHandler: (suspend (ExecutionStep) -> Boolean)? = null,
    private val onCheckpoint: (suspend (PlannedStepTask, WorkflowExecutionContext, String) -> Unit)? = null,
) {
    constructor(
        stepExecutor: SingleStepExecutor,
        maxUiRecoveryRetries: Int = 1,
    ) : this(
        contextualExecutor = ContextualStepExecutor { step, _ -> stepExecutor.executeStep(step) },
        maxUiRecoveryRetries = maxUiRecoveryRetries,
    )

    suspend fun executePlan(
        task: PlannedStepTask,
        initialContext: WorkflowExecutionContext = WorkflowExecutionContext(originalObjective = task.originalCommand),
        dynamicController: DynamicTaskGraphController? = null,
        onStateChanged: (StepExecutionOverlayState) -> Unit,
    ): StepTaskRunResult {
        val steps = task.steps.toMutableList()
        val context = initialContext

        fun currentTaskSnapshot(): PlannedStepTask = task.copy(
            steps = steps.mapIndexed { idx, s -> s.copy(index = idx + 1) },
        )

        fun emit(running: Boolean, completed: Boolean, hasFailure: Boolean, headline: String): StepExecutionOverlayState {
            val reindexed = steps.mapIndexed { idx, s -> s.copy(index = idx + 1) }
            val state = StepExecutionOverlayState(
                taskId = task.id,
                commandText = task.originalCommand,
                title = task.summaryTitle,
                steps = reindexed,
                isRunning = running,
                isCompleted = completed,
                hasFailure = hasFailure,
                statusHeadline = headline,
                updatedAtMs = System.currentTimeMillis(),
            )
            onStateChanged(state)
            return state
        }

        emit(
            running = true,
            completed = false,
            hasFailure = false,
            headline = "Starting ${steps.size} step${if (steps.size == 1) "" else "s"}…",
        )

        fun applyDynamicMutations(currentIndex: Int) {
            val mutations = dynamicController?.drainMutations().orEmpty()
            if (mutations.isEmpty()) return
            for (mutation in mutations) {
                when (mutation) {
                    is DynamicTaskGraphController.Mutation.Append -> {
                        val existingIds = steps.map { it.id }.toMutableSet()
                        val normalized = mutation.steps.mapIndexed { offset, s ->
                            val uniqueId = if (s.id in existingIds) "dyn_add_${steps.size + offset + 1}_${s.id}" else s.id
                            existingIds.add(uniqueId)
                            s.copy(id = uniqueId, status = StepStatus.PENDING)
                        }
                        steps.addAll(normalized)
                        dynamicController?.lastAppliedMutationReason = mutation.reason
                    }
                    is DynamicTaskGraphController.Mutation.ReplacePending -> {
                        // Strictly preserve all completed/skipped steps before currentIndex; replace only pending tail.
                        val preserved = steps.take(currentIndex).toMutableList()
                        val existingIds = preserved.map { it.id }.toMutableSet()
                        val replacement = mutation.steps.mapIndexed { offset, s ->
                            val uniqueId = if (s.id in existingIds) "dyn_rep_${preserved.size + offset + 1}_${s.id}" else s.id
                            existingIds.add(uniqueId)
                            s.copy(id = uniqueId, status = StepStatus.PENDING)
                        }
                        steps.clear()
                        steps.addAll(preserved)
                        steps.addAll(replacement)
                        dynamicController?.lastAppliedMutationReason = mutation.reason
                    }
                    is DynamicTaskGraphController.Mutation.CancelPending -> {
                        for (j in currentIndex until steps.size) {
                            val candidate = steps[j]
                            if ((candidate.status == StepStatus.PENDING || candidate.status == StepStatus.READY) &&
                                mutation.predicate(candidate)
                            ) {
                                steps[j] = candidate.copy(
                                    status = StepStatus.CANCELLED,
                                    detail = mutation.reason,
                                )
                            }
                        }
                        dynamicController?.lastAppliedMutationReason = mutation.reason
                    }
                }
            }
            emit(
                running = true,
                completed = false,
                hasFailure = false,
                headline = dynamicController?.lastAppliedMutationReason ?: "Updated execution plan",
            )
        }

        fun areDependenciesSatisfied(step: ExecutionStep): Boolean {
            if (step.dependencies.isEmpty()) return true
            return step.dependencies.all { depId ->
                depId in context.verifiedStepIds ||
                    steps.any { it.id == depId && (it.status == StepStatus.COMPLETED || it.status == StepStatus.SKIPPED) }
            }
        }

        var idx = 0
        var lastDetail = ""
        val runStartNs = System.nanoTime()
        try {
            while (true) {
                applyDynamicMutations(idx)
                if (idx >= steps.size) break
                currentCoroutineContext().ensureActive()
                val current = steps[idx]

                // Invariant: NEVER repeat already verified/completed, skipped, or cancelled steps.
                if (current.status == StepStatus.SKIPPED ||
                    current.status == StepStatus.CANCELLED ||
                    current.status == StepStatus.COMPLETED ||
                    current.id in context.verifiedStepIds
                ) {
                    if (current.status != StepStatus.COMPLETED &&
                        current.status != StepStatus.SKIPPED &&
                        current.status != StepStatus.CANCELLED
                    ) {
                        steps[idx] = current.copy(status = StepStatus.COMPLETED)
                    }
                    idx++
                    continue
                }

                // Step dependency guard -> BLOCKED if unmet dependencies remain.
                if (!areDependenciesSatisfied(current)) {
                    val missing = current.dependencies.filterNot { depId ->
                        depId in context.verifiedStepIds ||
                            steps.any { it.id == depId && (it.status == StepStatus.COMPLETED || it.status == StepStatus.SKIPPED) }
                    }
                    steps[idx] = current.copy(
                        status = StepStatus.BLOCKED,
                        detail = "Blocked by unmet dependencies: ${missing.joinToString()}",
                    )
                    context.latencyMetrics = context.latencyMetrics.copy(
                        totalEndToEndMs = ((System.nanoTime() - runStartNs) / 1_000_000L).coerceAtLeast(0L),
                    )
                    onCheckpoint?.invoke(currentTaskSnapshot(), context, "FAILED")
                    val failedState = emit(
                        running = false,
                        completed = false,
                        hasFailure = true,
                        headline = "Dependency blocked for ${current.title}",
                    )
                    return StepTaskRunResult(
                        completed = false,
                        finalState = failedState,
                        summary = "Step '${current.title}' blocked by unmet dependencies: ${missing.joinToString()}",
                        context = context,
                        latencyMetrics = context.latencyMetrics,
                    )
                }

                // Dependencies satisfied -> transition PENDING -> READY
                if (current.status == StepStatus.PENDING) {
                    steps[idx] = current.copy(status = StepStatus.READY)
                }

                // Action batching: execute contiguous independent non-UI preparation steps concurrently
                // while keeping ALL UI interactions strictly serialized!
                if (current.canBatchNonUiPrep &&
                    current.mode == StepExecutionMode.DIRECT &&
                    !current.requiresConfirmation &&
                    current.actionKind != StepActionKind.USER_CONFIRMATION_GATE
                ) {
                    val batchIndices = mutableListOf(idx)
                    val batchIds = mutableSetOf(current.id)
                    var lookAhead = idx + 1
                    while (lookAhead < steps.size) {
                        val nextStep = steps[lookAhead]
                        val isCompatiblePrep = nextStep.status == StepStatus.PENDING &&
                            nextStep.canBatchNonUiPrep &&
                            nextStep.mode == StepExecutionMode.DIRECT &&
                            !nextStep.requiresConfirmation &&
                            nextStep.actionKind != StepActionKind.USER_CONFIRMATION_GATE &&
                            nextStep.dependencies.none { it in batchIds } &&
                            areDependenciesSatisfied(nextStep)
                        if (!isCompatiblePrep) break
                        batchIndices.add(lookAhead)
                        batchIds.add(nextStep.id)
                        lookAhead++
                    }
                    if (batchIndices.size >= 2) {
                        batchIndices.forEach { bIdx ->
                            steps[bIdx] = steps[bIdx].copy(status = StepStatus.RUNNING)
                        }
                        emit(
                            running = true,
                            completed = false,
                            hasFailure = false,
                            headline = "Batching ${batchIndices.size} independent prep steps…",
                        )
                        val batchResults = coroutineScope {
                            batchIndices.map { bIdx ->
                                async {
                                    bIdx to contextualExecutor.executeStep(steps[bIdx], context)
                                }
                            }.awaitAll()
                        }
                        var batchFailureDetail: String? = null
                        for ((bIdx, outcome) in batchResults) {
                            val step = steps[bIdx]
                            if (outcome.success) {
                                outcome.contextUpdates.forEach { (k, v) -> context.putArtifact(k, v) }
                                outcome.discoveredFile?.let { file ->
                                    val outKey = step.contextOutputKey ?: "latest_download"
                                    context.verifiedFiles[outKey] = file
                                    context.putArtifact(outKey, file.uriOrPath)
                                }
                                steps[bIdx] = step.copy(
                                    status = StepStatus.COMPLETED,
                                    mode = outcome.modeUsed,
                                    detail = outcome.detail,
                                )
                                context.verifiedStepIds.add(step.id)
                                lastDetail = outcome.detail
                            } else {
                                steps[bIdx] = step.copy(
                                    status = StepStatus.FAILED,
                                    mode = outcome.modeUsed,
                                    detail = outcome.detail,
                                )
                                if (batchFailureDetail == null) batchFailureDetail = outcome.detail
                            }
                        }
                        if (batchFailureDetail != null) {
                            onCheckpoint?.invoke(currentTaskSnapshot(), context, "FAILED")
                            val failedState = emit(
                                running = false,
                                completed = false,
                                hasFailure = true,
                                headline = "Prep batch failed: ${batchFailureDetail.take(56)}",
                            )
                            return StepTaskRunResult(
                                completed = false,
                                finalState = failedState,
                                summary = batchFailureDetail,
                                context = context,
                            )
                        }
                        onCheckpoint?.invoke(currentTaskSnapshot(), context, "RUNNING")
                        idx += batchIndices.size
                        continue
                    }
                }

                // Explicit confirmation gate ONLY when genuinely required (consequential submissions/publishes/deletes).
                if (current.actionKind == StepActionKind.USER_CONFIRMATION_GATE || current.requiresConfirmation) {
                    steps[idx] = current.copy(status = StepStatus.RUNNING)
                    emit(
                        running = true,
                        completed = false,
                        hasFailure = false,
                        headline = "Awaiting confirmation: ${current.title}",
                    )
                    onCheckpoint?.invoke(currentTaskSnapshot(), context, "PAUSED")
                    val approved = confirmationHandler?.invoke(current) ?: false
                    if (!approved) {
                        steps[idx] = current.copy(
                            status = StepStatus.FAILED,
                            detail = "Cancelled by user before consequential action",
                        )
                        val declinedState = emit(
                            running = false,
                            completed = false,
                            hasFailure = true,
                            headline = "Confirmation declined: ${current.title}",
                        )
                        onCheckpoint?.invoke(currentTaskSnapshot(), context, "CANCELLED")
                        return StepTaskRunResult(
                            completed = false,
                            finalState = declinedState,
                            summary = "Cancelled before consequential step: ${current.title}",
                            context = context,
                            cancelledByConfirmation = true,
                        )
                    }
                    if (current.actionKind == StepActionKind.USER_CONFIRMATION_GATE) {
                        steps[idx] = current.copy(
                            status = StepStatus.COMPLETED,
                            detail = "Confirmed by user",
                        )
                        context.verifiedStepIds.add(current.id)
                        onCheckpoint?.invoke(currentTaskSnapshot(), context, "RUNNING")
                        idx++
                        continue
                    }
                }

                // Track the dynamically configured Normal Execution Interval for non-waiting steps
                val isWaitStep = current.actionKind == StepActionKind.WAIT_FOR_OPERATION ||
                    current.actionKind == StepActionKind.WAIT_FOR_CONDITION ||
                    current.actionKind == StepActionKind.WAIT_FOR_TIME
                if (!isWaitStep) {
                    context.observedNormalIntervalsMs.add(normalIntervalMsProvider().coerceIn(500L, 10_000L))
                } else {
                    onCheckpoint?.invoke(currentTaskSnapshot(), context, "WAITING")
                }

                steps[idx] = current.copy(status = if (isWaitStep) StepStatus.WAITING else StepStatus.RUNNING)
                emit(
                    running = true,
                    completed = false,
                    hasFailure = false,
                    headline = "Step ${idx + 1}/${steps.size}: ${current.title}",
                )

                val stepStartNs = System.nanoTime()
                val effectiveMaxRetries = current.maxRetries.coerceIn(0, maxUiRecoveryRetries.coerceAtLeast(current.maxRetries))
                var outcome = contextualExecutor.executeStep(steps[idx], context)
                var recoveryAttempt = 0
                val recStartNs = System.nanoTime()
                while (!outcome.success &&
                    outcome.fallbackReplacementSteps.isEmpty() &&
                    (outcome.modeUsed == StepExecutionMode.ACCESSIBILITY_UI || outcome.isRecoverableFailure) &&
                    recoveryAttempt < effectiveMaxRetries
                ) {
                    recoveryAttempt++
                    emit(
                        running = true,
                        completed = false,
                        hasFailure = false,
                        headline = "Recovering step ${idx + 1}/${steps.size}: ${current.title} (try $recoveryAttempt/$effectiveMaxRetries)…",
                    )
                    delay(140L)
                    currentCoroutineContext().ensureActive()
                    outcome = contextualExecutor.executeStep(steps[idx], context)
                }
                val stepElapsedMs = ((System.nanoTime() - stepStartNs) / 1_000_000L).coerceAtLeast(0L)
                val recElapsedMs = if (recoveryAttempt > 0) ((System.nanoTime() - recStartNs) / 1_000_000L).coerceAtLeast(0L) else 0L

                outcome.stageLatencies?.let { stageDelta ->
                    context.latencyMetrics = context.latencyMetrics.accumulate(stageDelta)
                }
                if (isWaitStep) {
                    context.latencyMetrics = context.latencyMetrics.copy(
                        waitingDurationMs = context.latencyMetrics.waitingDurationMs + stepElapsedMs,
                    )
                } else if (outcome.stageLatencies == null) {
                    context.latencyMetrics = context.latencyMetrics.copy(
                        actionMs = context.latencyMetrics.actionMs + stepElapsedMs,
                    )
                }
                if (recElapsedMs > 0L && (outcome.stageLatencies?.recoveryMs ?: 0L) == 0L) {
                    context.latencyMetrics = context.latencyMetrics.copy(
                        recoveryMs = context.latencyMetrics.recoveryMs + recElapsedMs,
                    )
                }

                lastDetail = outcome.detail

                if (outcome.observedWaitIntervalsMs.isNotEmpty()) {
                    context.observedWaitingIntervalsMs.addAll(outcome.observedWaitIntervalsMs)
                }

                if (outcome.success) {
                    if (current.verificationRequirement.isNotBlank() && !isWaitStep) {
                        steps[idx] = steps[idx].copy(status = StepStatus.VERIFYING)
                        emit(
                            running = true,
                            completed = false,
                            hasFailure = false,
                            headline = "Verifying: ${current.title}",
                        )
                    }
                    outcome.contextUpdates.forEach { (k, v) -> context.putArtifact(k, v) }
                    outcome.discoveredFile?.let { file ->
                        val outKey = current.contextOutputKey ?: "latest_download"
                        context.verifiedFiles[outKey] = file
                        context.putArtifact(outKey, file.uriOrPath)
                    }
                    if (!current.contextOutputKey.isNullOrBlank() &&
                        current.contextOutputKey !in context.artifacts &&
                        outcome.detail.isNotBlank()
                    ) {
                        context.putArtifact(current.contextOutputKey, outcome.detail)
                    }
                    if (!current.targetPackage.isNullOrBlank()) {
                        context.activeAppPackage = current.targetPackage
                        context.activeAppLabel = current.targetAppQuery ?: context.activeAppLabel
                    }

                    steps[idx] = steps[idx].copy(
                        status = StepStatus.COMPLETED,
                        mode = outcome.modeUsed,
                        detail = outcome.detail,
                    )
                    context.verifiedStepIds.add(steps[idx].id)

                    if (outcome.skipRemainingAutoSend) {
                        for (j in (idx + 1) until steps.size) {
                            if (steps[j].actionKind == StepActionKind.CLICK_SEND_BUTTON) {
                                steps[j] = steps[j].copy(
                                    status = StepStatus.SKIPPED,
                                    detail = "Already sent directly",
                                )
                            }
                        }
                    }
                    onCheckpoint?.invoke(currentTaskSnapshot(), context, "RUNNING")
                    emit(
                        running = idx + 1 < steps.size,
                        completed = false,
                        hasFailure = false,
                        headline = "Completed: ${current.title}",
                    )
                    idx++
                } else if (outcome.fallbackReplacementSteps.isNotEmpty()) {
                    steps[idx] = steps[idx].copy(
                        status = StepStatus.SKIPPED,
                        detail = outcome.detail.ifBlank { "Switching to in-app steps" },
                    )
                    steps.addAll(idx + 1, outcome.fallbackReplacementSteps)
                    onCheckpoint?.invoke(currentTaskSnapshot(), context, "RUNNING")
                    emit(
                        running = true,
                        completed = false,
                        hasFailure = false,
                        headline = "Expanding in-app steps…",
                    )
                    idx++
                } else {
                    steps[idx] = steps[idx].copy(
                        status = StepStatus.FAILED,
                        mode = outcome.modeUsed,
                        detail = outcome.detail,
                    )
                    context.latencyMetrics = context.latencyMetrics.copy(
                        totalEndToEndMs = ((System.nanoTime() - runStartNs) / 1_000_000L).coerceAtLeast(0L),
                    )
                    onCheckpoint?.invoke(currentTaskSnapshot(), context, "FAILED")
                    val failedState = emit(
                        running = false,
                        completed = false,
                        hasFailure = true,
                        headline = "Stopped at step ${idx + 1}: ${outcome.detail.take(64)}",
                    )
                    return StepTaskRunResult(
                        completed = false,
                        finalState = failedState,
                        summary = outcome.detail.ifBlank { "Step '${current.title}' failed." },
                        context = context,
                        latencyMetrics = context.latencyMetrics,
                    )
                }
            }

            context.latencyMetrics = context.latencyMetrics.copy(
                totalEndToEndMs = ((System.nanoTime() - runStartNs) / 1_000_000L).coerceAtLeast(0L),
            )
            onCheckpoint?.invoke(currentTaskSnapshot(), context, "COMPLETED")
            val doneState = emit(
                running = false,
                completed = true,
                hasFailure = false,
                headline = "All ${steps.size} step${if (steps.size == 1) "" else "s"} completed",
            )
            return StepTaskRunResult(
                completed = true,
                finalState = doneState,
                summary = lastDetail.ifBlank { "Completed ${task.summaryTitle} in ${steps.size} steps." },
                context = context,
                latencyMetrics = context.latencyMetrics,
            )
        } catch (ce: CancellationException) {
            val runningIdx = steps.indexOfFirst {
                it.status == StepStatus.RUNNING || it.status == StepStatus.VERIFYING || it.status == StepStatus.WAITING
            }
            if (runningIdx >= 0) {
                steps[runningIdx] = steps[runningIdx].copy(
                    status = StepStatus.PENDING,
                    detail = "Interrupted — ready to resume from this step",
                )
            }
            // Persist resumable checkpoint on interruption so completed steps are NEVER repeated.
            runCatching { onCheckpoint?.invoke(currentTaskSnapshot(), context, "PAUSED") }
            emit(
                running = false,
                completed = false,
                hasFailure = true,
                headline = "Paused / stopped by user",
            )
            throw ce
        }
    }
}
