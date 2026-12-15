package com.example.execution

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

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

data class StepTaskRunResult(
    val completed: Boolean,
    val finalState: StepExecutionOverlayState,
    val summary: String,
)

/**
 * Executes an arbitrary-length [PlannedStepTask] step by step (no step limit).
 *
 * - Attempts direct routes first (direct app launch, direct WhatsApp/SMS contact chat,
 *   package-scoped native ACTION_SEARCH, etc.).
 * - Carries runtime [StepExecutionContext] values across dependent steps (e.g., generated image
 *   prompt -> Gemini app prompt composer -> MediaStore latest content:// URI -> WhatsApp share).
 * - Enforces write-only safety by skipping CLICK_SEND_BUTTON whenever autoSend is false.
 * - Dynamically expands in-app fallback steps when a direct shortcut is unavailable.
 */
class StepExecutionEngine(
    private val stepExecutor: SingleStepExecutor,
    private val maxUiRecoveryRetries: Int = 1,
) {
    private data class StepExecutionContext(
        var generatedImagePrompt: String? = null,
        var resolvedMediaUri: String? = null,
        var resolvedMediaMimeType: String? = null,
    )

    suspend fun executePlan(
        task: PlannedStepTask,
        onStateChanged: (StepExecutionOverlayState) -> Unit,
    ): StepTaskRunResult {
        val steps = task.steps.toMutableList()
        val execContext = StepExecutionContext()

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

        var idx = 0
        var lastDetail = ""
        try {
            while (idx < steps.size) {
                currentCoroutineContext().ensureActive()
                val rawStep = steps[idx]
                if (rawStep.status == StepStatus.SKIPPED || rawStep.status == StepStatus.COMPLETED) {
                    idx++
                    continue
                }

                // Hard safety guard: never tap Send if this step or its preceding messaging step was write-only.
                if (rawStep.actionKind == StepActionKind.CLICK_SEND_BUTTON) {
                    val precedingWriteOnly = (0 until idx).any { prevIdx ->
                        val prev = steps[prevIdx]
                        (prev.actionKind == StepActionKind.DIRECT_WHATSAPP_CHAT ||
                            prev.actionKind == StepActionKind.DIRECT_SMS_CHAT ||
                            prev.actionKind == StepActionKind.SHARE_WHATSAPP_MEDIA) &&
                            !prev.autoSend
                    }
                    if (!rawStep.autoSend || precedingWriteOnly) {
                        steps[idx] = rawStep.copy(
                            status = StepStatus.SKIPPED,
                            detail = "Draft preserved without sending (write-only command).",
                        )
                        emit(
                            running = idx + 1 < steps.size,
                            completed = false,
                            hasFailure = false,
                            headline = "Preserved draft without sending",
                        )
                        idx++
                        continue
                    }
                }

                val hydratedStep = applyExecutionContext(rawStep, execContext)
                steps[idx] = hydratedStep.copy(status = StepStatus.RUNNING)
                emit(
                    running = true,
                    completed = false,
                    hasFailure = false,
                    headline = "Step ${idx + 1}/${steps.size}: ${hydratedStep.title}",
                )

                var outcome = stepExecutor.executeStep(steps[idx])
                var recoveryAttempt = 0
                while (!outcome.success &&
                    !outcome.needsUserClarification &&
                    outcome.fallbackReplacementSteps.isEmpty() &&
                    outcome.modeUsed == StepExecutionMode.ACCESSIBILITY_UI &&
                    recoveryAttempt < maxUiRecoveryRetries
                ) {
                    recoveryAttempt++
                    emit(
                        running = true,
                        completed = false,
                        hasFailure = false,
                        headline = "Recovering step ${idx + 1}/${steps.size}: ${hydratedStep.title}…",
                    )
                    delay(140L)
                    currentCoroutineContext().ensureActive()
                    outcome = stepExecutor.executeStep(steps[idx])
                }
                lastDetail = outcome.detail

                if (outcome.success) {
                    if (!outcome.generatedTextOutput.isNullOrBlank()) {
                        execContext.generatedImagePrompt = outcome.generatedTextOutput
                    }
                    if (!outcome.resolvedMediaUriOutput.isNullOrBlank()) {
                        execContext.resolvedMediaUri = outcome.resolvedMediaUriOutput
                        execContext.resolvedMediaMimeType = outcome.resolvedMediaMimeType ?: "image/*"
                    }
                    steps[idx] = steps[idx].copy(
                        status = StepStatus.COMPLETED,
                        mode = outcome.modeUsed,
                        detail = outcome.detail,
                    )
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
                    emit(
                        running = idx + 1 < steps.size,
                        completed = false,
                        hasFailure = false,
                        headline = "Completed: ${hydratedStep.title}",
                    )
                    idx++
                } else if (outcome.fallbackReplacementSteps.isNotEmpty()) {
                    // Direct shortcut unavailable -> mark direct step skipped and seamlessly expand
                    // the real in-app steps immediately after it (unlimited dynamic expansion).
                    steps[idx] = steps[idx].copy(
                        status = StepStatus.SKIPPED,
                        detail = outcome.detail.ifBlank { "Switching to in-app steps" },
                    )
                    steps.addAll(idx + 1, outcome.fallbackReplacementSteps)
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
                    val failedState = emit(
                        running = false,
                        completed = false,
                        hasFailure = true,
                        headline = "Stopped at step ${idx + 1}: ${outcome.detail.take(64)}",
                    )
                    return StepTaskRunResult(
                        completed = false,
                        finalState = failedState,
                        summary = outcome.detail.ifBlank { "Step '${hydratedStep.title}' failed." },
                    )
                }
            }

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
            )
        } catch (ce: CancellationException) {
            val runningIdx = steps.indexOfFirst { it.status == StepStatus.RUNNING }
            if (runningIdx >= 0) {
                steps[runningIdx] = steps[runningIdx].copy(
                    status = StepStatus.FAILED,
                    detail = "Cancelled by user",
                )
            }
            emit(
                running = false,
                completed = false,
                hasFailure = true,
                headline = "Stopped by user",
            )
            throw ce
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
