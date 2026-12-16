package com.example.execution

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class StepOutcome(
    val success: Boolean,
    val detail: String,
    val modeUsed: StepExecutionMode = StepExecutionMode.DIRECT,
    val skipRemainingAutoSend: Boolean = false,
    val fallbackReplacementSteps: List<ExecutionStep> = emptyList(),
    val generatedTextOutput: String? = null,
    val resolvedMediaUriOutput: String? = null,
    val resolvedMediaMimeType: String? = null,
    val needsUserClarification: Boolean = false,
)

fun interface SingleStepExecutor {
    suspend fun executeStep(step: ExecutionStep): StepOutcome
}

fun interface ContextualStepExecutor {
    suspend fun executeStep(step: ExecutionStep, contextSnapshot: Map<String, String>): StepOutcome
}

data class ExecutionLatencyMetrics(
    val transcriptToPlanMs: Long = 0L,
    val totalEndToEndMs: Long = 0L,
    val stepDurationsMs: Map<String, Long> = emptyMap(),
)

data class StepTaskRunResult(
    val completed: Boolean,
    val finalState: StepExecutionOverlayState,
    val summary: String,
    val latencyMetrics: ExecutionLatencyMetrics = ExecutionLatencyMetrics(),
)

/**
 * Thread-safe dynamic DAG mutation controller supporting mid-execution step append, replacement,
 * selective cancellation (e.g. "Message mat bhej, sirf chat open kar"), and pause/resume.
 * Already [StepStatus.COMPLETED] or [StepStatus.SKIPPED] steps are NEVER re-executed.
 */
class DynamicTaskGraphController {
    private sealed interface Mutation {
        data class Append(val newSteps: List<ExecutionStep>, val reason: String) : Mutation
        data class ReplacePending(val replacementSteps: List<ExecutionStep>, val reason: String) : Mutation
        data class CancelMatching(val reason: String, val predicate: (ExecutionStep) -> Boolean) : Mutation
    }

    private val pendingMutations = CopyOnWriteArrayList<Mutation>()

    @Volatile
    private var paused: Boolean = false

    @Volatile
    private var resumeSignal: CompletableDeferred<Unit>? = null

    fun appendSteps(newSteps: List<ExecutionStep>, reason: String = "") {
        if (newSteps.isNotEmpty()) {
            pendingMutations.add(Mutation.Append(newSteps, reason))
        }
    }

    fun replacePendingSteps(replacementSteps: List<ExecutionStep>, reason: String = "") {
        pendingMutations.add(Mutation.ReplacePending(replacementSteps, reason))
    }

    fun cancelPendingMatching(reason: String, predicate: (ExecutionStep) -> Boolean) {
        pendingMutations.add(Mutation.CancelMatching(reason, predicate))
    }

    fun pause() {
        paused = true
        if (resumeSignal == null || resumeSignal?.isCompleted == true) {
            resumeSignal = CompletableDeferred()
        }
    }

    fun resume() {
        paused = false
        resumeSignal?.complete(Unit)
        resumeSignal = null
    }

    fun isPaused(): Boolean = paused

    internal suspend fun awaitIfPaused() {
        val sig = resumeSignal
        if (paused && sig != null && !sig.isCompleted) {
            sig.await()
        }
    }

    internal fun applyPendingMutations(steps: MutableList<ExecutionStep>) {
        if (pendingMutations.isEmpty()) return
        val snapshot = pendingMutations.toList()
        pendingMutations.clear()

        for (mut in snapshot) {
            when (mut) {
                is Mutation.CancelMatching -> {
                    for (i in steps.indices) {
                        val s = steps[i]
                        if ((s.status == StepStatus.PENDING || s.status == StepStatus.READY) && mut.predicate(s)) {
                            steps[i] = s.copy(
                                status = StepStatus.CANCELLED,
                                detail = mut.reason.ifBlank { "Cancelled by user" },
                            )
                        }
                    }
                }
                is Mutation.ReplacePending -> {
                    for (i in steps.indices) {
                        val s = steps[i]
                        if (s.status == StepStatus.PENDING || s.status == StepStatus.READY) {
                            steps[i] = s.copy(
                                status = StepStatus.CANCELLED,
                                detail = mut.reason.ifBlank { "Replaced mid-execution" },
                            )
                        }
                    }
                    steps.addAll(mut.replacementSteps)
                }
                is Mutation.Append -> {
                    steps.addAll(mut.newSteps)
                }
            }
        }
    }
}

/**
 * Unified Unlimited-Step DAG Execution Engine:
 * - No hardcoded step limit — executes as many steps as the workflow requires.
 * - Dependency-aware scheduling: marks unmet-prerequisite steps [StepStatus.BLOCKED] rather than
 *   executing blindly, and runs independent read-only prep steps (`canBatchNonUiPrep`) concurrently
 *   while serializing all UI mutation steps sequentially.
 * - Emits full lifecycle states (`READY`, `WAITING`, `RUNNING`, `VERIFYING`, `COMPLETED`, `FAILED`, `BLOCKED`, `CANCELLED`).
 * - Supports pause/resume, dynamic mid-run graph edits, and user-configured [waitingOperationIntervalMs].
 */
class StepExecutionEngine(
    private val contextualExecutor: ContextualStepExecutor,
    private val maxUiRecoveryRetries: Int = 1,
    private val waitingOperationIntervalMs: Long = 5000L,
) {
    constructor(
        stepExecutor: SingleStepExecutor,
        maxUiRecoveryRetries: Int = 1,
        waitingOperationIntervalMs: Long = 5000L,
    ) : this(
        contextualExecutor = ContextualStepExecutor { step, _ -> stepExecutor.executeStep(step) },
        maxUiRecoveryRetries = maxUiRecoveryRetries,
        waitingOperationIntervalMs = waitingOperationIntervalMs,
    )

    private data class StepExecutionContext(
        var generatedImagePrompt: String? = null,
        var resolvedMediaUri: String? = null,
        var resolvedMediaMimeType: String? = null,
        val kv: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
    )

    suspend fun executePlan(
        task: PlannedStepTask,
        dynamicController: DynamicTaskGraphController? = null,
        onStateChanged: (StepExecutionOverlayState) -> Unit,
    ): StepTaskRunResult {
        val planStartMs = System.currentTimeMillis()
        val steps = task.steps.toMutableList()
        val execContext = StepExecutionContext()
        val stepDurations = LinkedHashMap<String, Long>()
        var lastDetail = ""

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

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                dynamicController?.awaitIfPaused()
                dynamicController?.applyPendingMutations(steps)

                // Check write-only guard on CLICK_SEND_BUTTON before scheduling
                for (i in steps.indices) {
                    val s = steps[i]
                    if ((s.status == StepStatus.PENDING || s.status == StepStatus.READY) &&
                        s.actionKind == StepActionKind.CLICK_SEND_BUTTON
                    ) {
                        val precedingWriteOnly = (0 until i).any { prevIdx ->
                            val prev = steps[prevIdx]
                            (prev.actionKind == StepActionKind.DIRECT_WHATSAPP_CHAT ||
                                prev.actionKind == StepActionKind.DIRECT_SMS_CHAT ||
                                prev.actionKind == StepActionKind.SHARE_WHATSAPP_MEDIA) &&
                                !prev.autoSend
                        }
                        if (!s.autoSend || precedingWriteOnly) {
                            steps[i] = s.copy(
                                status = StepStatus.SKIPPED,
                                detail = "Draft preserved without sending (write-only command).",
                            )
                        }
                    }
                }

                val satisfiedIds = steps
                    .filter { it.status == StepStatus.COMPLETED || it.status == StepStatus.SKIPPED }
                    .map { it.id }
                    .toSet()

                val terminalUnmetIds = steps
                    .filter { it.status == StepStatus.FAILED || it.status == StepStatus.CANCELLED || it.status == StepStatus.BLOCKED }
                    .map { it.id }
                    .toSet()

                val allIds = steps.map { it.id }.toSet()

                // Mark steps with missing/impossible dependencies as BLOCKED instead of executing blindly.
                for (i in steps.indices) {
                    val s = steps[i]
                    if (s.status == StepStatus.PENDING || s.status == StepStatus.READY) {
                        val impossible = s.dependencies.any { dep -> dep !in allIds || dep in terminalUnmetIds }
                        if (impossible) {
                            steps[i] = s.copy(
                                status = StepStatus.BLOCKED,
                                detail = "Blocked by unmet prerequisite dependency.",
                            )
                        }
                    }
                }

                // Collect ready steps whose dependencies are all satisfied.
                val readyIndices = steps.indices.filter { idx ->
                    val s = steps[idx]
                    (s.status == StepStatus.PENDING || s.status == StepStatus.READY) &&
                        s.dependencies.all { it in satisfiedIds }
                }

                if (readyIndices.isEmpty()) {
                    val hasBlocked = steps.any { it.status == StepStatus.BLOCKED }
                    val hasFailed = steps.any { it.status == StepStatus.FAILED }
                    val allSucceeded = !hasBlocked && !hasFailed && steps.none {
                        it.status == StepStatus.PENDING || it.status == StepStatus.READY || it.status == StepStatus.RUNNING
                    }
                    val headline = when {
                        allSucceeded -> "All ${steps.size} step${if (steps.size == 1) "" else "s"} completed"
                        hasBlocked -> "Stopped: step blocked by missing dependency"
                        else -> "Execution ended"
                    }
                    val finalState = emit(
                        running = false,
                        completed = allSucceeded,
                        hasFailure = !allSucceeded,
                        headline = headline,
                    )
                    return StepTaskRunResult(
                        completed = allSucceeded,
                        finalState = finalState,
                        summary = if (allSucceeded) {
                            lastDetail.ifBlank { "Completed ${task.summaryTitle} in ${steps.size} steps." }
                        } else {
                            headline
                        },
                        latencyMetrics = ExecutionLatencyMetrics(
                            totalEndToEndMs = System.currentTimeMillis() - planStartMs,
                            stepDurationsMs = stepDurations.toMap(),
                        ),
                    )
                }

                // Run concurrent non-UI prep batch if multiple batchable DIRECT steps are ready simultaneously
                val batchablePrepIndices = readyIndices.filter { idx ->
                    steps[idx].canBatchNonUiPrep && steps[idx].mode == StepExecutionMode.DIRECT
                }

                if (batchablePrepIndices.size >= 2) {
                    for (idx in batchablePrepIndices) {
                        if (steps[idx].status == StepStatus.PENDING) {
                            steps[idx] = steps[idx].copy(status = StepStatus.READY)
                        }
                    }
                    for (idx in batchablePrepIndices) {
                        steps[idx] = applyExecutionContext(steps[idx], execContext).copy(status = StepStatus.RUNNING)
                    }
                    emit(true, false, false, "Running ${batchablePrepIndices.size} parallel prep steps…")
                    val outcomes = coroutineScope {
                        batchablePrepIndices.map { idx ->
                            async {
                                val stMs = System.currentTimeMillis()
                                val out = contextualExecutor.executeStep(steps[idx], execContext.kv.toMap())
                                Triple(idx, out, System.currentTimeMillis() - stMs)
                            }
                        }.awaitAll()
                    }
                    for ((idx, out, dur) in outcomes) {
                        stepDurations[steps[idx].id] = dur
                        lastDetail = out.detail
                        if (out.success) {
                            captureOutputs(out, execContext)
                            steps[idx] = steps[idx].copy(status = StepStatus.COMPLETED, mode = out.modeUsed, detail = out.detail)
                        } else {
                            steps[idx] = steps[idx].copy(status = StepStatus.FAILED, mode = out.modeUsed, detail = out.detail)
                            val failState = emit(false, false, true, "Prep step failed: ${out.detail.take(64)}")
                            return StepTaskRunResult(
                                completed = false,
                                finalState = failState,
                                summary = out.detail,
                                latencyMetrics = ExecutionLatencyMetrics(
                                    totalEndToEndMs = System.currentTimeMillis() - planStartMs,
                                    stepDurationsMs = stepDurations.toMap(),
                                ),
                            )
                        }
                    }
                    continue
                }

                // Execute next sequential foreground/UI/single step; keep future UI steps PENDING
                val idx = readyIndices.first()
                val hydratedStep = applyExecutionContext(steps[idx], execContext)
                val stepStartMs = System.currentTimeMillis()

                if (steps[idx].status == StepStatus.PENDING) {
                    steps[idx] = hydratedStep.copy(status = StepStatus.READY)
                }

                if (hydratedStep.actionKind == StepActionKind.WAIT_FOR_CONDITION || !hydratedStep.waitConditionText.isNullOrBlank()) {
                    steps[idx] = hydratedStep.copy(status = StepStatus.WAITING)
                    emit(true, false, false, "Waiting: ${hydratedStep.waitConditionText ?: hydratedStep.title}")
                    if (hydratedStep.waitMs > 0L) {
                        val pollSlice = waitingOperationIntervalMs.coerceIn(250L, hydratedStep.waitMs)
                        delay(pollSlice)
                    }
                }

                steps[idx] = hydratedStep.copy(status = StepStatus.RUNNING)
                emit(true, false, false, "Step ${idx + 1}/${steps.size}: ${hydratedStep.title}")

                var outcome = contextualExecutor.executeStep(steps[idx], execContext.kv.toMap())
                var recoveryAttempt = 0
                while (!outcome.success &&
                    !outcome.needsUserClarification &&
                    outcome.fallbackReplacementSteps.isEmpty() &&
                    outcome.modeUsed == StepExecutionMode.ACCESSIBILITY_UI &&
                    recoveryAttempt < maxUiRecoveryRetries
                ) {
                    recoveryAttempt++
                    emit(true, false, false, "Recovering step ${idx + 1}/${steps.size}: ${hydratedStep.title}…")
                    delay(120L)
                    currentCoroutineContext().ensureActive()
                    outcome = contextualExecutor.executeStep(steps[idx], execContext.kv.toMap())
                }

                if (!hydratedStep.verificationRequirement.isNullOrBlank() || hydratedStep.mode == StepExecutionMode.ACCESSIBILITY_UI) {
                    steps[idx] = steps[idx].copy(status = StepStatus.VERIFYING)
                    emit(true, false, false, "Verifying: ${hydratedStep.title}")
                }

                stepDurations[hydratedStep.id] = System.currentTimeMillis() - stepStartMs
                lastDetail = outcome.detail

                if (outcome.success) {
                    captureOutputs(outcome, execContext)
                    steps[idx] = steps[idx].copy(
                        status = StepStatus.COMPLETED,
                        mode = outcome.modeUsed,
                        detail = outcome.detail,
                    )
                    if (outcome.skipRemainingAutoSend) {
                        for (j in steps.indices) {
                            if (steps[j].actionKind == StepActionKind.CLICK_SEND_BUTTON && steps[j].status == StepStatus.PENDING) {
                                steps[j] = steps[j].copy(status = StepStatus.SKIPPED, detail = "Already sent directly")
                            }
                        }
                    }
                    emit(true, false, false, "Completed: ${hydratedStep.title}")
                } else if (outcome.fallbackReplacementSteps.isNotEmpty()) {
                    steps[idx] = steps[idx].copy(
                        status = StepStatus.SKIPPED,
                        detail = outcome.detail.ifBlank { "Switching to in-app steps" },
                    )
                    steps.addAll(idx + 1, outcome.fallbackReplacementSteps)
                    emit(true, false, false, "Expanding in-app steps…")
                } else {
                    steps[idx] = steps[idx].copy(
                        status = StepStatus.FAILED,
                        mode = outcome.modeUsed,
                        detail = outcome.detail,
                    )
                    val failedState = emit(false, false, true, "Stopped at step ${idx + 1}: ${outcome.detail.take(64)}")
                    return StepTaskRunResult(
                        completed = false,
                        finalState = failedState,
                        summary = outcome.detail.ifBlank { "Step '${hydratedStep.title}' failed." },
                        latencyMetrics = ExecutionLatencyMetrics(
                            totalEndToEndMs = System.currentTimeMillis() - planStartMs,
                            stepDurationsMs = stepDurations.toMap(),
                        ),
                    )
                }
            }
        } catch (ce: CancellationException) {
            val runningIdx = steps.indexOfFirst {
                it.status == StepStatus.RUNNING || it.status == StepStatus.VERIFYING || it.status == StepStatus.WAITING
            }
            if (runningIdx >= 0) {
                steps[runningIdx] = steps[runningIdx].copy(
                    status = StepStatus.CANCELLED,
                    detail = "Cancelled by user",
                )
            }
            emit(false, false, true, "Stopped by user")
            throw ce
        }
    }

    private fun captureOutputs(outcome: StepOutcome, execContext: StepExecutionContext) {
        if (!outcome.generatedTextOutput.isNullOrBlank()) {
            execContext.generatedImagePrompt = outcome.generatedTextOutput
            execContext.kv["generatedImagePrompt"] = outcome.generatedTextOutput
        }
        if (!outcome.resolvedMediaUriOutput.isNullOrBlank()) {
            execContext.resolvedMediaUri = outcome.resolvedMediaUriOutput
            execContext.resolvedMediaMimeType = outcome.resolvedMediaMimeType ?: "image/*"
            execContext.kv["resolvedMediaUri"] = outcome.resolvedMediaUriOutput
        }
    }

    private fun applyExecutionContext(
        step: ExecutionStep,
        ctx: StepExecutionContext,
    ): ExecutionStep {
        var updated = step
        if (updated.textPayload == StepExecutionPlanner.PROMPT_TEMPLATE_TOKEN && !ctx.generatedImagePrompt.isNullOrBlank()) {
            updated = updated.copy(textPayload = ctx.generatedImagePrompt)
        }
        if (updated.mediaUri == StepExecutionPlanner.LATEST_MEDIA_URI_TOKEN && !ctx.resolvedMediaUri.isNullOrBlank()) {
            updated = updated.copy(
                mediaUri = ctx.resolvedMediaUri,
                mimeType = ctx.resolvedMediaMimeType ?: updated.mimeType ?: "image/*",
            )
        }
        return updated
    }
}
