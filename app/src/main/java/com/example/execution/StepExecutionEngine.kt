package com.example.execution

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class StepOutcome(
    val success: Boolean,
    val detail: String,
    val modeUsed: StepExecutionMode = StepExecutionMode.DIRECT,
    val skipRemainingAutoSend: Boolean = false,
    val fallbackReplacementSteps: List<ExecutionStep> = emptyList(),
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
 * - If a direct shortcut needs in-app UI fallback (for example, contact not saved in device
 *   Contacts so WhatsApp must be opened -> searched -> chat opened -> message typed -> Send tapped),
 *   dynamically inserts those fallback steps into the live step list so the user sees every step
 *   progress transparently in real time.
 * - Never blocks on repeated confirmation prompts.
 */
class StepExecutionEngine(
    private val stepExecutor: SingleStepExecutor,
) {
    suspend fun executePlan(
        task: PlannedStepTask,
        onStateChanged: (StepExecutionOverlayState) -> Unit,
    ): StepTaskRunResult {
        val steps = task.steps.toMutableList()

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
                val current = steps[idx]
                if (current.status == StepStatus.SKIPPED || current.status == StepStatus.COMPLETED) {
                    idx++
                    continue
                }

                steps[idx] = current.copy(status = StepStatus.RUNNING)
                emit(
                    running = true,
                    completed = false,
                    hasFailure = false,
                    headline = "Step ${idx + 1}/${steps.size}: ${current.title}",
                )

                val outcome = stepExecutor.executeStep(steps[idx])
                lastDetail = outcome.detail

                if (outcome.success) {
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
                        headline = "Completed: ${current.title}",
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
                        summary = outcome.detail.ifBlank { "Step '${current.title}' failed." },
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
}
