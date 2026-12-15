package com.example.execution

import com.example.screen.RecognitionLevel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Direct-route execution contract (Phase 4):
 * Attempts supported Android-native direct actions (App Launch Intent, ACTION_VIEW URL/Search URL,
 * Deep Link, Notification RemoteInput, CommunicationWorkflow, Google Connector, Notification Panel).
 */
interface DirectStepExecutor {
    suspend fun executeDirect(
        goal: ExecutionGoal,
        decision: DirectRouteDecision,
    ): Pair<ActionResult, VerificationResult>
}

/**
 * Universal screen recognition contract (Phases 6 & 7):
 * Strictly identifies and validates a [ScreenTarget] using the 4-level hierarchy:
 * L1 Accessibility -> L2 Re-validated UI Memory -> L3 OpenCV -> L4 Gemini vision fallback.
 * NEVER dispatches UI actions.
 */
interface ScreenTargetRecognizer {
    suspend fun recognizeTarget(
        goal: ExecutionGoal,
        attempt: Int,
    ): ScreenTarget?
}

/**
 * Universal UI action execution contract (Phase 9):
 * Strictly dispatches an [ActionRequest] (CLICK, TYPE, SUBMIT, SCROLL, SWIPE, LONG_PRESS, BACK, etc.).
 * NEVER performs recognition and NEVER declares final [VerificationStatus.VERIFIED].
 */
interface UiStepActionExecutor {
    suspend fun executeUiAction(
        request: ActionRequest,
        goal: ExecutionGoal,
    ): ActionResult
}

/**
 * Independent post-action verification contract (Phase 10):
 * Evaluates actual post-action Android / Accessibility / visual state and returns
 * [VerificationStatus.VERIFIED], [VerificationStatus.FAILED], or [VerificationStatus.UNKNOWN].
 */
interface StepVerificationEngine {
    suspend fun verify(
        goal: ExecutionGoal,
        actionResult: ActionResult,
        target: ScreenTarget?,
    ): VerificationResult
}

/**
 * Explicit user confirmation gate for consequential goals (e.g. MESSAGE_SEND).
 */
interface GoalConfirmationHandler {
    suspend fun confirmGoal(goal: ExecutionGoal): Boolean
}

/**
 * Persistent memory hook (Phase 12) for recording verified outcomes, failures, and checkpoints.
 */
interface ExecutionMemoryRecorder {
    suspend fun onGoalVerified(
        goal: ExecutionGoal,
        method: ExecutionMethod,
        target: ScreenTarget?,
        verification: VerificationResult,
    ) = Unit

    suspend fun onGoalFailed(
        goal: ExecutionGoal,
        method: ExecutionMethod,
        target: ScreenTarget?,
        reason: String,
    ) = Unit

    suspend fun onCheckpointUpdated(
        snapshot: ExecutionProgressSnapshot,
        goals: List<ExecutionGoal>,
    ) = Unit
}

data class UniversalExecutionRunResult(
    val completed: Boolean,
    val blockedForUser: Boolean,
    val summary: String,
    val goals: List<ExecutionGoal>,
    val failedGoalId: String? = null,
    val lastVerification: VerificationResult? = null,
    val lastRecognition: RecognitionLevel = RecognitionLevel.NONE,
    val executedGoalIds: List<String> = emptyList(),
)

/**
 * Phases 4, 5, 8, 9, 10, 11, 13 & 14 — Universal Step-by-Step Execution Coordinator.
 *
 * Single universal loop across ALL applications:
 * - Re-evaluates [DirectActionResolver] fresh on EVERY individual goal step.
 * - Skips UI fallback whenever a direct route succeeds and verifies [VerificationStatus.VERIFIED].
 * - Falls back to UI recognition + execution ONLY for the failed/unsupported step.
 * - Strictly enforces role compatibility, ambiguity stops, TYPE vs SUBMIT separation, and confirmation gates.
 * - Never repeats already [ExecutionGoalStatus.VERIFIED] goals during bounded recovery.
 * - Enforces no arbitrary global step cap; bounds only retries per individual goal and respects cancellation.
 */
class UniversalExecutionCoordinator(
    private val contextProvider: suspend () -> DirectRouteContext,
    private val directExecutor: DirectStepExecutor,
    private val recognizer: ScreenTargetRecognizer,
    private val uiExecutor: UiStepActionExecutor,
    private val verifier: StepVerificationEngine,
    private val confirmationHandler: GoalConfirmationHandler,
    private val memoryRecorder: ExecutionMemoryRecorder = object : ExecutionMemoryRecorder {},
    private val maxRetriesPerGoal: Int = 2,
) {
    suspend fun executeCommand(
        rawCommand: String,
        onProgress: (ExecutionProgressSnapshot) -> Unit = {},
    ): UniversalExecutionRunResult {
        val intent = UniversalCommandRouter.parseCommand(rawCommand)
        if (!intent.isDeterministicRoutable) {
            return UniversalExecutionRunResult(
                completed = false,
                blockedForUser = false,
                summary = "Command routed to conversational AI.",
                goals = emptyList(),
            )
        }
        return executeIntent(intent = intent, onProgress = onProgress)
    }

    suspend fun executeIntent(
        intent: StructuredCommandIntent,
        initialGoals: List<ExecutionGoal> = DynamicGoalPlanner.buildInitialPlan(intent),
        onProgress: (ExecutionProgressSnapshot) -> Unit = {},
    ): UniversalExecutionRunResult {
        val goals = initialGoals.toMutableList()
        if (goals.isEmpty()) {
            return UniversalExecutionRunResult(
                completed = false,
                blockedForUser = false,
                summary = "No executable goals generated for \"${intent.originalCommand}\".",
                goals = emptyList(),
            )
        }

        val failedDirectRoutesByGoal = mutableMapOf<String, MutableSet<DirectRouteKind>>()
        val executedGoalIds = mutableListOf<String>()
        var lastVerification: VerificationResult? = null
        var lastRecognition = RecognitionLevel.NONE

        while (true) {
            currentCoroutineContext().ensureActive()

            val nextIndex = findNextReadyGoalIndex(goals)
            if (nextIndex < 0) {
                val allDone = goals.all {
                    it.status == ExecutionGoalStatus.VERIFIED || it.status == ExecutionGoalStatus.SKIPPED
                }
                val finalSnapshot = buildSnapshot(
                    taskCommand = intent.originalCommand,
                    goals = goals,
                    currentGoalTitle = if (allDone) "Completed" else "Stopped",
                    currentAction = if (allDone) "All goals verified" else "Execution stopped",
                    executionMethod = ExecutionMethod.NONE,
                    recognitionMethod = lastRecognition,
                    verificationStatus = lastVerification?.status ?: VerificationStatus.UNKNOWN,
                    recoveryStatus = null,
                    isActive = false,
                )
                onProgress(finalSnapshot)
                memoryRecorder.onCheckpointUpdated(finalSnapshot, goals.toList())
                return UniversalExecutionRunResult(
                    completed = allDone,
                    blockedForUser = !allDone,
                    summary = if (allDone) {
                        lastVerification?.summary ?: "Completed: ${intent.desiredOutcome}"
                    } else {
                        "Execution could not advance further."
                    },
                    goals = goals.toList(),
                    lastVerification = lastVerification,
                    lastRecognition = lastRecognition,
                    executedGoalIds = executedGoalIds.toList(),
                )
            }

            var currentGoal = goals[nextIndex]
            // Invariant: NEVER re-execute an already VERIFIED or SKIPPED goal.
            if (currentGoal.status == ExecutionGoalStatus.VERIFIED || currentGoal.status == ExecutionGoalStatus.SKIPPED) {
                continue
            }

            // Explicit confirmation gate for consequential actions (e.g., MESSAGE_SEND).
            if (currentGoal.requiresConfirmation) {
                val prompt = "Confirm: ${currentGoal.description}"
                val blockedSnapshot = buildSnapshot(
                    taskCommand = intent.originalCommand,
                    goals = goals,
                    currentGoalTitle = currentGoal.description,
                    currentAction = "Waiting for user confirmation",
                    executionMethod = ExecutionMethod.NONE,
                    recognitionMethod = lastRecognition,
                    verificationStatus = VerificationStatus.UNKNOWN,
                    recoveryStatus = null,
                    isActive = true,
                    isBlockedWaitingUser = true,
                    blockerPrompt = prompt,
                )
                onProgress(blockedSnapshot)
                val approved = confirmationHandler.confirmGoal(currentGoal)
                if (!approved) {
                    goals[nextIndex] = currentGoal.copy(status = ExecutionGoalStatus.BLOCKED_CONFIRMATION)
                    val cancelledSnapshot = blockedSnapshot.copy(
                        isActive = false,
                        isBlockedWaitingUser = true,
                        currentAction = "Cancelled by user",
                    )
                    onProgress(cancelledSnapshot)
                    memoryRecorder.onCheckpointUpdated(cancelledSnapshot, goals.toList())
                    return UniversalExecutionRunResult(
                        completed = false,
                        blockedForUser = true,
                        summary = "Cancelled before consequential step: ${currentGoal.description}",
                        goals = goals.toList(),
                        failedGoalId = currentGoal.id,
                        lastVerification = lastVerification,
                        lastRecognition = lastRecognition,
                        executedGoalIds = executedGoalIds.toList(),
                    )
                }
            }

            goals[nextIndex] = currentGoal.copy(status = ExecutionGoalStatus.IN_PROGRESS)
            executedGoalIds.add(currentGoal.id)

            var goalVerified = false
            var attempt = 0
            var recoveryNotice: String? = null

            while (!goalVerified && attempt <= maxRetriesPerGoal) {
                currentCoroutineContext().ensureActive()

                // STEP A — Re-evaluate Direct Action Resolver FRESH on every single goal!
                val baseCtx = contextProvider()
                val failedForGoal = failedDirectRoutesByGoal.getOrPut(currentGoal.id) { mutableSetOf() }
                val routeDecision = DirectActionResolver.evaluateForGoal(
                    goal = currentGoal,
                    context = baseCtx.copy(
                        failedRoutesForGoal = failedForGoal.toSet(),
                        explicitDestinationRequested = intent.explicitDestinationRequested,
                    ),
                )

                if (routeDecision.supported) {
                    onProgress(
                        buildSnapshot(
                            taskCommand = intent.originalCommand,
                            goals = goals,
                            currentGoalTitle = currentGoal.description,
                            currentAction = "Direct route: ${routeDecision.routeKind.name}",
                            executionMethod = ExecutionMethod.DIRECT,
                            recognitionMethod = RecognitionLevel.NONE,
                            verificationStatus = VerificationStatus.UNKNOWN,
                            recoveryStatus = recoveryNotice,
                            isActive = true,
                        )
                    )

                    val (directActionResult, directVerification) = directExecutor.executeDirect(currentGoal, routeDecision)
                    lastVerification = directVerification

                    if (directVerification.status == VerificationStatus.VERIFIED) {
                        goals[nextIndex] = currentGoal.copy(
                            status = ExecutionGoalStatus.VERIFIED,
                            targetAppPackage = directActionResult.targetPackage ?: currentGoal.targetAppPackage,
                            retryCount = attempt,
                        )
                        goalVerified = true
                        memoryRecorder.onGoalVerified(
                            goal = goals[nextIndex],
                            method = ExecutionMethod.DIRECT,
                            target = null,
                            verification = directVerification,
                        )

                        // If a direct search route (browser search URL or native in-app ACTION_SEARCH) already loaded verified results,
                        // skip the redundant dependent SUBMIT step.
                        if ((routeDecision.routeKind == DirectRouteKind.ACTION_VIEW_SEARCH_URL ||
                                routeDecision.routeKind == DirectRouteKind.ANDROID_IN_APP_SEARCH_INTENT) &&
                            currentGoal.actionType == UniversalActionType.TYPE
                        ) {
                            markDependentSubmitSkipped(goals, currentGoal.id)
                        }

                        val verifiedSnap = buildSnapshot(
                            taskCommand = intent.originalCommand,
                            goals = goals,
                            currentGoalTitle = currentGoal.description,
                            currentAction = directActionResult.detail,
                            executionMethod = ExecutionMethod.DIRECT,
                            recognitionMethod = RecognitionLevel.NONE,
                            verificationStatus = VerificationStatus.VERIFIED,
                            recoveryStatus = null,
                            isActive = true,
                        )
                        onProgress(verifiedSnap)
                        memoryRecorder.onCheckpointUpdated(verifiedSnap, goals.toList())
                        break
                    } else {
                        // Direct route failed or unverified -> remember failure for THIS goal and fall back to UI ONLY for this goal.
                        failedForGoal.add(routeDecision.routeKind)
                        val failReason = directActionResult.errorReason ?: directVerification.summary
                        memoryRecorder.onGoalFailed(
                            goal = currentGoal,
                            method = ExecutionMethod.DIRECT,
                            target = null,
                            reason = "Direct ${routeDecision.routeKind.name} unverified: $failReason",
                        )
                        recoveryNotice = "Direct route failed; switching to UI recognition for this step."
                        // Proceed immediately to UI fallback within this same attempt (do not waste a retry).
                    }
                }

                // STEP B — Universal Screen Recognition (only when action requires a target element)
                val target: ScreenTarget? = if (requiresScreenTarget(currentGoal.actionType)) {
                    val recognized = recognizer.recognizeTarget(currentGoal, attempt)
                    lastRecognition = recognized?.recognitionMethod ?: RecognitionLevel.NONE

                    if (recognized != null && recognized.isAmbiguous) {
                        val ambiguityPrompt = "Ambiguous match for \"${currentGoal.description}\" (${recognized.reason}). Please clarify or tap manually."
                        goals[nextIndex] = currentGoal.copy(status = ExecutionGoalStatus.BLOCKED_CONFIRMATION, retryCount = attempt)
                        val ambSnap = buildSnapshot(
                            taskCommand = intent.originalCommand,
                            goals = goals,
                            currentGoalTitle = currentGoal.description,
                            currentAction = "Stopped: ambiguous UI target",
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            recognitionMethod = recognized.recognitionMethod,
                            verificationStatus = VerificationStatus.UNKNOWN,
                            recoveryStatus = ambiguityPrompt,
                            isActive = false,
                            isBlockedWaitingUser = true,
                            blockerPrompt = ambiguityPrompt,
                        )
                        onProgress(ambSnap)
                        memoryRecorder.onGoalFailed(currentGoal, ExecutionMethod.UI_AUTOMATION, recognized, ambiguityPrompt)
                        return UniversalExecutionRunResult(
                            completed = false,
                            blockedForUser = true,
                            summary = ambiguityPrompt,
                            goals = goals.toList(),
                            failedGoalId = currentGoal.id,
                            lastVerification = lastVerification,
                            lastRecognition = lastRecognition,
                            executedGoalIds = executedGoalIds.toList(),
                        )
                    }

                    // Strict validation & semantic role guard before any UI dispatch!
                    val isRoleSafe = recognized != null && (
                        currentGoal.actionType != UniversalActionType.TYPE ||
                            UniversalSemanticClassifier.isRoleCompatible(recognized.semanticRole, currentGoal.targetRole)
                        )
                    if (recognized == null || !recognized.isValidated || !isRoleSafe) {
                        val reason = when {
                            recognized == null -> "No validated target found for ${currentGoal.description}."
                            !recognized.isValidated -> "Rejected unvalidated/stale target (${recognized.reason})."
                            else -> "Refused typing into incompatible role ${recognized.semanticRole} (expected ${currentGoal.targetRole})."
                        }
                        lastVerification = VerificationResult(
                            status = VerificationStatus.FAILED,
                            summary = reason,
                        )
                        memoryRecorder.onGoalFailed(currentGoal, ExecutionMethod.UI_AUTOMATION, recognized, reason)
                        attempt += 1
                        recoveryNotice = if (attempt <= maxRetriesPerGoal) {
                            "Recovery retry $attempt/$maxRetriesPerGoal: $reason"
                        } else {
                            reason
                        }
                        onProgress(
                            buildSnapshot(
                                taskCommand = intent.originalCommand,
                                goals = goals,
                                currentGoalTitle = currentGoal.description,
                                currentAction = "Target validation failed",
                                executionMethod = ExecutionMethod.UI_AUTOMATION,
                                recognitionMethod = lastRecognition,
                                verificationStatus = VerificationStatus.FAILED,
                                recoveryStatus = recoveryNotice,
                                isActive = attempt <= maxRetriesPerGoal,
                            )
                        )
                        continue
                    }
                    recognized
                } else {
                    null
                }

                // STEP C — Universal Action Execution (strictly separated from recognition & verification)
                val actionRequest = ActionRequest(
                    actionType = currentGoal.actionType,
                    target = target,
                    targetQuery = currentGoal.targetElementQuery ?: currentGoal.targetAppQuery,
                    targetRole = currentGoal.targetRole,
                    inputText = currentGoal.inputText,
                    parameters = buildMap {
                        currentGoal.scrollDirection?.let { put("direction", it.apiValue) }
                        currentGoal.destinationUrlOrDeepLink?.let { put("url", it) }
                        currentGoal.recipient?.let { put("recipient", it) }
                        currentGoal.targetAppPackage?.let { put("package", it) }
                    },
                    expectedResult = currentGoal.expectedResult,
                    preconditions = currentGoal.preconditions,
                )

                onProgress(
                    buildSnapshot(
                        taskCommand = intent.originalCommand,
                        goals = goals,
                        currentGoalTitle = currentGoal.description,
                        currentAction = "${currentGoal.actionType.name}${target?.textOrLabel?.let { " -> $it" }.orEmpty()}",
                        executionMethod = ExecutionMethod.UI_AUTOMATION,
                        recognitionMethod = target?.recognitionMethod ?: RecognitionLevel.NONE,
                        verificationStatus = VerificationStatus.UNKNOWN,
                        recoveryStatus = recoveryNotice,
                        isActive = true,
                    )
                )

                val uiActionResult = uiExecutor.executeUiAction(actionRequest, currentGoal)

                // STEP D — Independent Per-Action Verification (NEVER assume dispatch == success!)
                val verification = verifier.verify(currentGoal, uiActionResult, target)
                lastVerification = verification

                if (verification.status == VerificationStatus.VERIFIED) {
                    goals[nextIndex] = currentGoal.copy(
                        status = ExecutionGoalStatus.VERIFIED,
                        targetAppPackage = verification.observedPackage ?: currentGoal.targetAppPackage,
                        retryCount = attempt,
                    )
                    goalVerified = true
                    memoryRecorder.onGoalVerified(
                        goal = goals[nextIndex],
                        method = ExecutionMethod.UI_AUTOMATION,
                        target = target,
                        verification = verification,
                    )
                    val verifiedSnap = buildSnapshot(
                        taskCommand = intent.originalCommand,
                        goals = goals,
                        currentGoalTitle = currentGoal.description,
                        currentAction = uiActionResult.detail,
                        executionMethod = ExecutionMethod.UI_AUTOMATION,
                        recognitionMethod = target?.recognitionMethod ?: RecognitionLevel.NONE,
                        verificationStatus = VerificationStatus.VERIFIED,
                        recoveryStatus = null,
                        isActive = true,
                    )
                    onProgress(verifiedSnap)
                    memoryRecorder.onCheckpointUpdated(verifiedSnap, goals.toList())
                } else {
                    val reason = verification.summary.ifBlank { uiActionResult.errorReason ?: "Action could not be verified." }
                    memoryRecorder.onGoalFailed(currentGoal, ExecutionMethod.UI_AUTOMATION, target, reason)
                    attempt += 1
                    recoveryNotice = if (attempt <= maxRetriesPerGoal) {
                        "Verification ${verification.status.name}; recovering step ($attempt/$maxRetriesPerGoal): $reason"
                    } else {
                        "Stopped after $maxRetriesPerGoal recovery attempts: $reason"
                    }
                    onProgress(
                        buildSnapshot(
                            taskCommand = intent.originalCommand,
                            goals = goals,
                            currentGoalTitle = currentGoal.description,
                            currentAction = "Verification ${verification.status.name}",
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            recognitionMethod = target?.recognitionMethod ?: RecognitionLevel.NONE,
                            verificationStatus = verification.status,
                            recoveryStatus = recoveryNotice,
                            isActive = attempt <= maxRetriesPerGoal,
                        )
                    )
                }
            }

            if (!goalVerified) {
                goals[nextIndex] = currentGoal.copy(
                    status = ExecutionGoalStatus.FAILED,
                    retryCount = attempt,
                )
                val failSummary = lastVerification?.summary
                    ?: "Failed to verify step: ${currentGoal.description}"
                val failSnap = buildSnapshot(
                    taskCommand = intent.originalCommand,
                    goals = goals,
                    currentGoalTitle = currentGoal.description,
                    currentAction = "Stopped safely",
                    executionMethod = ExecutionMethod.NONE,
                    recognitionMethod = lastRecognition,
                    verificationStatus = lastVerification?.status ?: VerificationStatus.FAILED,
                    recoveryStatus = failSummary,
                    isActive = false,
                    isBlockedWaitingUser = true,
                    blockerPrompt = failSummary,
                )
                onProgress(failSnap)
                memoryRecorder.onCheckpointUpdated(failSnap, goals.toList())
                return UniversalExecutionRunResult(
                    completed = false,
                    blockedForUser = true,
                    summary = failSummary,
                    goals = goals.toList(),
                    failedGoalId = currentGoal.id,
                    lastVerification = lastVerification,
                    lastRecognition = lastRecognition,
                    executedGoalIds = executedGoalIds.toList(),
                )
            }
        }
    }

    private fun findNextReadyGoalIndex(goals: List<ExecutionGoal>): Int {
        val satisfiedIds = goals
            .filter { it.status == ExecutionGoalStatus.VERIFIED || it.status == ExecutionGoalStatus.SKIPPED }
            .map { it.id }
            .toSet()
        return goals.indexOfFirst { goal ->
            goal.status == ExecutionGoalStatus.PENDING &&
                goal.dependencies.all { dep -> dep in satisfiedIds }
        }
    }

    private fun markDependentSubmitSkipped(goals: MutableList<ExecutionGoal>, satisfiedTypeGoalId: String) {
        for (idx in goals.indices) {
            val g = goals[idx]
            if (g.status == ExecutionGoalStatus.PENDING &&
                g.actionType == UniversalActionType.SUBMIT &&
                satisfiedTypeGoalId in g.dependencies
            ) {
                goals[idx] = g.copy(status = ExecutionGoalStatus.SKIPPED)
            }
        }
    }

    private fun requiresScreenTarget(actionType: UniversalActionType): Boolean {
        return actionType == UniversalActionType.CLICK ||
            actionType == UniversalActionType.TYPE ||
            actionType == UniversalActionType.FIND_ELEMENT ||
            actionType == UniversalActionType.SELECT_ITEM ||
            actionType == UniversalActionType.LONG_PRESS
    }

    private fun buildSnapshot(
        taskCommand: String,
        goals: List<ExecutionGoal>,
        currentGoalTitle: String,
        currentAction: String,
        executionMethod: ExecutionMethod,
        recognitionMethod: RecognitionLevel,
        verificationStatus: VerificationStatus,
        recoveryStatus: String?,
        isActive: Boolean,
        isBlockedWaitingUser: Boolean = false,
        blockerPrompt: String? = null,
    ): ExecutionProgressSnapshot {
        val completed = goals
            .filter { it.status == ExecutionGoalStatus.VERIFIED || it.status == ExecutionGoalStatus.SKIPPED }
            .map { it.description }
        val pending = goals
            .filter { it.status == ExecutionGoalStatus.PENDING || it.status == ExecutionGoalStatus.IN_PROGRESS }
            .map { it.description }
        return ExecutionProgressSnapshot(
            taskCommand = taskCommand,
            currentGoalTitle = currentGoalTitle,
            completedGoals = completed,
            pendingGoals = pending,
            currentAction = currentAction,
            executionMethod = executionMethod,
            recognitionMethod = recognitionMethod,
            verificationStatus = verificationStatus,
            recoveryStatus = recoveryStatus,
            isActive = isActive,
            isBlockedWaitingUser = isBlockedWaitingUser,
            blockerPrompt = blockerPrompt,
        )
    }
}
