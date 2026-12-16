package com.example.execution

import com.example.model.InstalledAppInfo
import java.util.Locale

data class StreamingCommandDispatch(
    val slotIndex: Int,
    val clauseText: String,
    val classification: CommandClassification,
    val intentFingerprint: String = "",
    val isEarlySafeExecution: Boolean = false,
)

/**
 * Lightweight, zero-network-cost streaming parser over incremental or revised ASR transcript deltas.
 *
 * Guarantees:
 * - Zero Gemini API calls per partial transcript chunk.
 * - Executes ONLY safe, reversible completed actions early (e.g., `OPEN_APP`, `OPEN_BROWSER_SEARCH_URL`,
 *   `IN_APP_SEARCH_INTENT`, `SCROLL_SCREEN`, `NAVIGATE_BACK`, `NOTIFICATION_PANEL`) while strictly
 *   holding irreversible/unsafe actions (`DIRECT_WHATSAPP_CHAT`, `DIRECT_SMS_CHAT`, `DIRECT_PHONE_CALL`,
 *   `CLICK_SEND_BUTTON`, `SHARE_WHATSAPP_MEDIA`, `FILE_OPERATION`) until turn completion or unambiguous punctuation.
 * - Generates deterministic `intentFingerprint` values so finalized transcripts or duplicate voice tool calls
 *   NEVER re-execute an already dispatched slot.
 * - Preserves intentional repeated actions across distinct clauses ("Google खोलो, YouTube खोलो, Google खोलो")
 *   and handles mid-speech corrections ("Google खोलो नहीं YouTube खोलो").
 */
class StreamingTranscriptCommandParser(
    private val installedAppsProvider: () -> List<InstalledAppInfo> = { emptyList() },
) {
    private val rawTurnBuffer = StringBuilder()
    private val dispatchedClauses = mutableListOf<String>()
    private val dispatchedTurnFingerprints = linkedSetOf<String>()
    private var activeAppPkg: String? = null
    private var hasPrecedingMediaGeneration: Boolean = false
    private var turnSeq: Long = 0L

    fun onDelta(
        textDeltaOrRevision: String,
        isCumulative: Boolean = false,
    ): List<StreamingCommandDispatch> {
        if (textDeltaOrRevision.isEmpty()) return emptyList()
        if (isCumulative) {
            rawTurnBuffer.clear()
            rawTurnBuffer.append(textDeltaOrRevision)
        } else {
            rawTurnBuffer.append(textDeltaOrRevision)
        }
        return evaluateBuffer(turnCompleted = false)
    }

    fun onTurnCompleted(): List<StreamingCommandDispatch> {
        val dispatches = evaluateBuffer(turnCompleted = true)
        reset()
        return dispatches
    }

    fun hasDispatchedFingerprint(fingerprint: String): Boolean {
        return fingerprint.isNotEmpty() && fingerprint in dispatchedTurnFingerprints
    }

    fun recentDispatchedFingerprints(): Set<String> = dispatchedTurnFingerprints.toSet()

    fun reset() {
        rawTurnBuffer.clear()
        dispatchedClauses.clear()
        dispatchedTurnFingerprints.clear()
        activeAppPkg = null
        hasPrecedingMediaGeneration = false
        turnSeq++
    }

    fun currentTranscript(): String = rawTurnBuffer.toString()

    private fun evaluateBuffer(turnCompleted: Boolean): List<StreamingCommandDispatch> {
        val raw = rawTurnBuffer.toString().trim()
        if (raw.isEmpty()) return emptyList()

        val normalized = StepExecutionPlanner.normalizeDevanagariKeywords(raw)
        if (normalized.isEmpty()) return emptyList()

        val endedWithTerminalPunctuation = raw.endsWith(".") || raw.endsWith("।") || raw.endsWith("!")
        val endsWithTrailingConnector = trailingClauseConnectorRegex.containsMatchIn(normalized)
        val endsWithBoundarySeparator = endedWithTerminalPunctuation || raw.endsWith(",") || raw.endsWith(";") || endsWithTrailingConnector

        val correctedClauses = parseAndResolveCorrections(normalized)
        if (correctedClauses.isEmpty()) return emptyList()

        val readyLimit = when {
            turnCompleted -> correctedClauses.size
            endedWithTerminalPunctuation -> correctedClauses.size
            correctedClauses.size >= 2 -> {
                val tail = correctedClauses.last()
                if (isPendingCorrectionTokenOnly(tail) || looksIncompleteFragment(tail)) {
                    (correctedClauses.size - 2).coerceAtLeast(0)
                } else if (endsWithBoundarySeparator) {
                    correctedClauses.size
                } else {
                    correctedClauses.size - 1
                }
            }
            endsWithBoundarySeparator && !looksIncompleteFragment(correctedClauses.first()) -> 1
            else -> 0
        }

        if (readyLimit <= dispatchedClauses.size) {
            return emptyList()
        }

        val apps = installedAppsProvider()
        val dispatches = mutableListOf<StreamingCommandDispatch>()

        for (slotIdx in dispatchedClauses.size until readyLimit) {
            val clause = correctedClauses[slotIdx].trim()
            if (clause.isEmpty()) {
                dispatchedClauses.add("")
                continue
            }
            if (!turnCompleted && looksIncompleteFragment(clause)) {
                break
            }

            val rawCls = StepExecutionPlanner.classify(
                rawInput = clause,
                installedApps = apps,
                taskId = "stream_${turnSeq}_slot_${slotIdx + 1}",
            )

            val resolvedCls = if (rawCls is CommandClassification.NormalChat &&
                (hasPrecedingMediaGeneration || !activeAppPkg.isNullOrBlank())
            ) {
                classifyWithStreamContext(
                    clause = clause,
                    apps = apps,
                    taskId = "stream_${turnSeq}_slot_${slotIdx + 1}",
                )
            } else {
                rawCls
            }

            // Safety gate: never dispatch unsafe/irreversible steps mid-turn before turn completion
            // or explicit terminal punctuation finishes!
            if (!turnCompleted && !endedWithTerminalPunctuation && !isSafeForEarlyExecution(resolvedCls)) {
                break
            }

            val fingerprint = computeIntentFingerprint(slotIdx, clause, resolvedCls)
            recordSlotState(resolvedCls)
            dispatchedClauses.add(clause)
            if (fingerprint.isNotEmpty()) {
                dispatchedTurnFingerprints.add(fingerprint)
            }
            if (resolvedCls !is CommandClassification.NormalChat) {
                dispatches.add(
                    StreamingCommandDispatch(
                        slotIndex = slotIdx,
                        clauseText = clause,
                        classification = resolvedCls,
                        intentFingerprint = fingerprint,
                        isEarlySafeExecution = !turnCompleted,
                    )
                )
            }
        }
        return dispatches
    }

    private fun classifyWithStreamContext(
        clause: String,
        apps: List<InstalledAppInfo>,
        taskId: String,
    ): CommandClassification {
        val activeLabel = activeAppPkg?.let { pkg ->
            apps.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }?.label
        }
        val syntheticPrefix = when {
            hasPrecedingMediaGeneration -> "Gemini mein ek image generate karo aur $clause"
            !activeLabel.isNullOrBlank() -> "$activeLabel kholo aur $clause"
            else -> return StepExecutionPlanner.classify(clause, apps, taskId)
        }
        val full = StepExecutionPlanner.classify(syntheticPrefix, apps, taskId)
        if (full !is CommandClassification.ActionPlan) {
            return StepExecutionPlanner.classify(clause, apps, taskId)
        }
        val filtered = if (hasPrecedingMediaGeneration) {
            full.task.steps.dropWhile {
                it.actionKind == StepActionKind.GENERATE_IMAGE_PROMPT ||
                    it.actionKind == StepActionKind.OPEN_APP ||
                    it.actionKind == StepActionKind.TYPE_TEXT ||
                    it.actionKind == StepActionKind.TAP_ELEMENT ||
                    it.actionKind == StepActionKind.RESOLVE_LATEST_MEDIA_URI
            }
        } else {
            full.task.steps.filterNot {
                it.actionKind == StepActionKind.OPEN_APP && it.targetPackage == activeAppPkg
            }
        }
        if (filtered.isEmpty()) return StepExecutionPlanner.classify(clause, apps, taskId)
        val reindexed = filtered.mapIndexed { idx, step ->
            step.copy(id = "${taskId}_step_${idx + 1}", index = idx + 1)
        }
        return CommandClassification.ActionPlan(
            full.task.copy(
                id = taskId,
                originalCommand = clause,
                summaryTitle = reindexed.first().title,
                steps = reindexed,
            )
        )
    }

    private fun recordSlotState(classification: CommandClassification) {
        if (classification is CommandClassification.ActionPlan) {
            if (classification.task.steps.any {
                    it.actionKind == StepActionKind.GENERATE_IMAGE_PROMPT ||
                        it.actionKind == StepActionKind.RESOLVE_LATEST_MEDIA_URI
                }
            ) {
                hasPrecedingMediaGeneration = true
            }
            classification.task.steps.lastOrNull { !it.targetPackage.isNullOrBlank() }?.let {
                activeAppPkg = it.targetPackage
            }
        }
    }

    companion object {
        private val inlineCorrectionSplitRegex = Regex(
            """\s*(?:,?\s*\b(?:nahi+|sorry|actually|matlab|galat|i\s+mean|cancel\s+that|no\s+wait|instead)\b\s*,?\s*)""",
            RegexOption.IGNORE_CASE,
        )

        private val correctionLeadRegex = Regex(
            """^(?:nahi+|sorry|actually|wait|matlab|galat|i\s+mean|cancel\s+that|no\s+wait|instead|no)\b[\s,:-]*""",
            RegexOption.IGNORE_CASE,
        )

        private val bareCorrectionCueRegex = Regex(
            """^(?:nahi+|sorry|actually|wait|matlab|galat|i\s+mean|no)$""",
            RegexOption.IGNORE_CASE,
        )

        private val trailingClauseConnectorRegex = Regex(
            """(?:^|[\s,])(?:and\s+then|and\s+than|and|then|than|afterwards|aur\s+phir|uske\s+baad|aur|phir|fir)\s*$""",
            RegexOption.IGNORE_CASE,
        )

        private val earlyReversibleActions = setOf(
            StepActionKind.OPEN_APP,
            StepActionKind.IN_APP_SEARCH_INTENT,
            StepActionKind.OPEN_BROWSER_SEARCH_URL,
            StepActionKind.OPEN_URL,
            StepActionKind.SCROLL_SCREEN,
            StepActionKind.NAVIGATE_BACK,
            StepActionKind.NAVIGATE_HOME,
            StepActionKind.NOTIFICATION_PANEL,
        )

        private val unsafeMidSentenceActions = setOf(
            StepActionKind.DIRECT_WHATSAPP_CHAT,
            StepActionKind.DIRECT_SMS_CHAT,
            StepActionKind.DIRECT_PHONE_CALL,
            StepActionKind.CLICK_SEND_BUTTON,
            StepActionKind.SHARE_WHATSAPP_MEDIA,
            StepActionKind.FILE_OPERATION,
            StepActionKind.DOWNLOAD_FILE,
        )

        fun isSafeForEarlyExecution(classification: CommandClassification): Boolean {
            if (classification !is CommandClassification.ActionPlan) return false
            val steps = classification.task.steps
            if (steps.isEmpty()) return false
            if (steps.any { it.requiresConfirmation || it.actionKind in unsafeMidSentenceActions }) {
                return false
            }
            return steps.all { it.actionKind in earlyReversibleActions }
        }

        fun computeIntentFingerprint(
            slotIdx: Int,
            clause: String,
            classification: CommandClassification,
        ): String {
            return when (classification) {
                is CommandClassification.ActionPlan -> {
                    val stepSig = classification.task.steps.joinToString("|") { s ->
                        "${s.actionKind.name}:${s.targetPackage.orEmpty()}:${s.textPayload.orEmpty()}:${s.recipient.orEmpty()}"
                    }
                    "$slotIdx::$stepSig"
                }
                is CommandClassification.NeedsClarification -> "$slotIdx::clarify:${classification.prompt.take(32)}"
                CommandClassification.NormalChat -> "$slotIdx::chat:${clause.lowercase(Locale.US).take(24)}"
            }
        }

        fun parseAndResolveCorrections(normalizedText: String): List<String> {
            val roughClauses = StepExecutionPlanner.splitIntoActionClauses(
                StepExecutionPlanner.stripWakeAndPoliteness(normalizedText)
            )
            if (roughClauses.isEmpty()) return emptyList()

            val resolved = mutableListOf<String>()
            for (rawClause in roughClauses) {
                val inlineParts = rawClause.split(inlineCorrectionSplitRegex)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }

                val effectivePart = when {
                    inlineParts.size >= 2 -> inlineParts.last()
                    correctionLeadRegex.containsMatchIn(rawClause) -> {
                        if (resolved.isNotEmpty()) {
                            resolved.removeAt(resolved.lastIndex)
                        }
                        rawClause.replace(correctionLeadRegex, "").trim()
                    }
                    else -> rawClause.trim()
                }
                if (effectivePart.isNotEmpty()) {
                    resolved.add(effectivePart)
                }
            }
            return resolved
        }

        private fun isPendingCorrectionTokenOnly(clause: String): Boolean {
            return bareCorrectionCueRegex.matches(clause.trim())
        }

        fun looksIncompleteFragment(clause: String): Boolean {
            val clean = clause.trim().trimEnd('.', '।', ',', '!')
            if (clean.isEmpty()) return true
            val low = clean.lowercase(Locale.US)
            if (low in setOf("open", "launch", "search", "send", "call", "tap", "circle", "type", "write")) {
                return true
            }
            if (Regex("""^(?:[a-z0-9\s._-]+\s+(?:khol|kh|ko|par|pe|mein|aur|and|then|phir))$""", RegexOption.IGNORE_CASE)
                    .matches(low)
            ) {
                return true
            }
            if (Regex("""^(?:open|launch|search|send|write|type|circle|call)\s+$""", RegexOption.IGNORE_CASE).matches(low)) {
                return true
            }
            return false
        }
    }
}
