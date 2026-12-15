package com.example.execution

import com.example.model.InstalledAppInfo
import java.util.Locale

/**
 * Result emitted by [StreamingTranscriptCommandParser] when a clause or turn resolves into
 * a deterministic [CommandClassification].
 */
data class StreamingCommandDispatch(
    val slotIndex: Int,
    val clauseText: String,
    val classification: CommandClassification,
)

/**
 * Lightweight, zero-network-cost streaming parser over incremental or revised ASR transcript deltas.
 *
 * Guarantees:
 * - Zero Gemini API calls per partial transcript chunk.
 * - Holds back incomplete trailing fragments ("Google khol", "Rahul ko", trailing connectors) until
 *   finished or the voice turn completes.
 * - Deduplicates ASR revisions/re-emissions of the same positional slot without suppressing
 *   intentional user repetitions across separate clauses ("Google खोलो, YouTube खोलो, Google खोलो").
 * - Handles mid-speech corrections ("Google खोलो नहीं YouTube खोलो", "sorry ...", "actually ...")
 *   by replacing the immediately preceding unconfirmed clause before execution.
 * - Preserves conversational context across clauses in a turn (e.g., active app package and whether
 *   a preceding step generated/downloaded media).
 */
class StreamingTranscriptCommandParser(
    private val installedAppsProvider: () -> List<InstalledAppInfo> = { emptyList() },
) {
    private val rawTurnBuffer = StringBuilder()
    private val dispatchedClauses = mutableListOf<String>()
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

    fun reset() {
        rawTurnBuffer.clear()
        dispatchedClauses.clear()
        activeAppPkg = null
        hasPrecedingMediaGeneration = false
        turnSeq++
    }

    fun currentTranscript(): String = rawTurnBuffer.toString()

    private fun evaluateBuffer(turnCompleted: Boolean): List<StreamingCommandDispatch> {
        val raw = rawTurnBuffer.toString().trim()
        if (raw.isEmpty()) return emptyList()

        val endedWithTerminalPunctuation = raw.endsWith(".") || raw.endsWith("।") || raw.endsWith("!")
        val endsWithBoundarySeparator = endedWithTerminalPunctuation || raw.endsWith(",") || raw.endsWith(";")
        val normalized = StepExecutionPlanner.normalizeDevanagariKeywords(raw)
        if (normalized.isEmpty()) return emptyList()

        val correctedClauses = parseAndResolveCorrections(normalized)
        if (correctedClauses.isEmpty()) return emptyList()

        val readyLimit = when {
            turnCompleted -> correctedClauses.size
            endedWithTerminalPunctuation -> correctedClauses.size
            correctedClauses.size >= 2 -> {
                val tail = correctedClauses.last()
                // Hold the active trailing clause unless the user finished it with punctuation,
                // because ASR may still be streaming its tail or about to issue a correction ("nahi ...").
                // Previous clauses are safe to dispatch once the next clause has real content (and is not a bare correction cue).
                if (isPendingCorrectionTokenOnly(tail) || looksIncompleteFragment(tail)) {
                    (correctedClauses.size - 2).coerceAtLeast(0)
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
            // If this looks like a pure trailing incomplete/undesired token on a non-final slot skip cleanly
            val classification = StepExecutionPlanner.classify(
                rawInput = clause,
                installedApps = apps,
                taskId = "stream_${turnSeq}_slot_${slotIdx + 1}",
            )

            if (classification is CommandClassification.NormalChat &&
                (hasPrecedingMediaGeneration || !activeAppPkg.isNullOrBlank())
            ) {
                val enriched = classifyWithStreamContext(
                    clause = clause,
                    apps = apps,
                    taskId = "stream_${turnSeq}_slot_${slotIdx + 1}",
                )
                recordSlotState(enriched)
                dispatchedClauses.add(clause)
                if (enriched !is CommandClassification.NormalChat) {
                    dispatches.add(StreamingCommandDispatch(slotIdx, clause, enriched))
                }
            } else {
                recordSlotState(classification)
                dispatchedClauses.add(clause)
                if (classification !is CommandClassification.NormalChat) {
                    dispatches.add(StreamingCommandDispatch(slotIdx, clause, classification))
                }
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

    private fun buildContextualClause(clause: String): String = clause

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

        /**
         * Splits normalized transcript into action clauses and resolves mid-speech corrections
         * (e.g. "Google खोलो नहीं YouTube खोलो" -> ["YouTube kholo"];
         * "Google खोलो, Chrome खोलो, nahi YouTube खोलो" -> ["Google kholo", "YouTube kholo"]).
         */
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
                    inlineParts.size >= 2 -> {
                        // Mid-clause correction ("Google kholo nahi YouTube kholo") keeps the final correction.
                        inlineParts.last()
                    }
                    correctionLeadRegex.containsMatchIn(rawClause) -> {
                        // Clause starts with a correction cue ("nahi YouTube kholo"): drop previous unconfirmed clause!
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

        /**
         * Returns true when a trailing fragment is clearly unfinished mid-speech so we hold it
         * back instead of guessing or burning partial parses.
         */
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
