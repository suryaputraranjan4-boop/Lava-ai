package com.example.screen

import com.example.control.UiElementSnapshot
import com.example.data.LearnedUiSelector
import com.example.execution.SemanticUiRole
import com.example.execution.UniversalSemanticClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Perception source participating in parallel multi-modal screen understanding.
 */
enum class PerceptionSource {
    ACCESSIBILITY,
    UI_MEMORY,
    OPENCV,
    OCR,
    GEMINI_VISION,
}

/**
 * Explicit non-fabricated status for each perception source on a given screen frame.
 * Distinguishes between verified detection, genuine absence, runtime failure,
 * unsupported capability, stale frame version, and unknown state.
 */
enum class ObservationStatus {
    VERIFIED,
    NOT_DETECTED,
    DETECTION_FAILED,
    UNSUPPORTED,
    STALE,
    UNKNOWN,
}

/**
 * Compact, normalized element observation emitted by a single perception source
 * aligned to a specific shared [frameVersion].
 */
data class PerceivedElementObservation(
    val source: PerceptionSource,
    val frameVersion: Long,
    val capturedAtMs: Long,
    val bounds: PixelBounds,
    val text: String? = null,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val packageName: String? = null,
    val semanticRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val canNativeClick: Boolean = false,
    val confidence: Float = 0f,
    val matchedSelectorId: String? = null,
    val evidence: String = "",
) {
    val displayLabel: String?
        get() = text?.trim()?.takeIf { it.isNotEmpty() }
            ?: contentDescription?.trim()?.takeIf { it.isNotEmpty() }
            ?: hintText?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Output of one parallel perception worker for a shared frame.
 */
data class SourceObservationBatch(
    val source: PerceptionSource,
    val status: ObservationStatus,
    val frameVersion: Long,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val elements: List<PerceivedElementObservation> = emptyList(),
    val staleSelectorIds: List<String> = emptyList(),
    val elapsedMs: Long = 0L,
    val detail: String = "",
)

/**
 * Preserved disagreement between two or more perception sources for the same screen region.
 * Never silently averaged away — surfaced to downstream verification and Gemini Vision fallback.
 */
data class PerceptionConflict(
    val elementId: String,
    val targetLabel: String?,
    val reason: String,
    val involvedSources: Set<PerceptionSource>,
    val candidateBounds: List<PixelBounds>,
)

/**
 * Unified, deduplicated UI element produced by source-aware fusion of concurrent perception batches.
 */
data class FusedUiElement(
    val id: String,
    val bounds: PixelBounds,
    val pixelX: Int,
    val pixelY: Int,
    val text: String? = null,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val packageName: String? = null,
    val semanticRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val canNativeClick: Boolean = false,
    val sources: Set<PerceptionSource>,
    val primarySource: PerceptionSource,
    val reliabilityScore: Float,
    val matchedSelectorId: String? = null,
    val hasConflict: Boolean = false,
    val conflictNote: String? = null,
    val isValidated: Boolean = true,
) {
    val displayLabel: String?
        get() = text?.trim()?.takeIf { it.isNotEmpty() }
            ?: contentDescription?.trim()?.takeIf { it.isNotEmpty() }
            ?: hintText?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Single authoritative screen state fused from Accessibility, UI Memory, OpenCV, and OCR
 * for a specific [frameVersion].
 */
data class UnifiedScreenState(
    val frameVersion: Long,
    val capturedAtMs: Long,
    val foregroundPackage: String,
    val screenContext: String,
    val screenDigest: Int,
    val elements: List<FusedUiElement>,
    val sourceStatuses: Map<PerceptionSource, ObservationStatus>,
    val conflicts: List<PerceptionConflict>,
    val staleSelectorIds: List<String>,
    val diagnosticsSummary: String,
    val needsGeminiVisionFallback: Boolean = false,
    val fallbackReason: String? = null,
)

/**
 * Result of resolving a target query against [UnifiedScreenState].
 * Clearly indicates whether local parallel fusion resolved the target confidently,
 * detected ambiguity/conflict, or requires Gemini 3.1 Pro Vision fallback.
 */
data class FusionTargetResolution(
    val resolved: Boolean,
    val isAmbiguous: Boolean = false,
    val needsGeminiVisionFallback: Boolean = false,
    val element: FusedUiElement? = null,
    val unifiedState: UnifiedScreenState,
    val reason: String = "",
    val stageLatenciesMs: Map<PerceptionSource, Long> = emptyMap(),
    val lateResultsIgnoredCount: Int = 0,
    val earlyExitedAtSource: PerceptionSource? = null,
)

/**
 * Pure-Kotlin, deterministic, source-aware Perception Fusion merger & target resolver.
 *
 * Key guarantees:
 * - Frame-version alignment: rejects stale batches whose [SourceObservationBatch.frameVersion]
 *   does not match the active frame version (when versioned).
 * - Source-aware reliability weighting (never naive arithmetic averaging across unequal sources):
 *   Accessibility structural metadata > validated UI Memory > corroborated OCR/OpenCV.
 * - Preserves conflicts explicitly in [UnifiedScreenState.conflicts] instead of masking them.
 * - Preserves exact per-source [ObservationStatus] (`VERIFIED`, `NOT_DETECTED`, `DETECTION_FAILED`,
 *   `UNSUPPORTED`, `STALE`, `UNKNOWN`).
 */
object PerceptionFusionMerger {
    const val MIN_AUTOTAP_RELIABILITY = 0.78f
    private const val IOU_MATCH_THRESHOLD = 0.35f
    private const val CENTER_DISTANCE_MATCH_PX = 52f
    private const val AMBIGUITY_SCORE_MARGIN = 12

    fun fuse(
        expectedFrameVersion: Long,
        foregroundPackage: String,
        screenContext: String,
        screenDigest: Int,
        geometry: DisplayGeometry,
        batches: List<SourceObservationBatch>,
        nowMs: Long = System.currentTimeMillis(),
    ): UnifiedScreenState {
        val statuses = linkedMapOf<PerceptionSource, ObservationStatus>()
        val staleSelectors = linkedSetOf<String>()
        val validObservations = mutableListOf<PerceivedElementObservation>()
        val diagParts = mutableListOf<String>()

        for (batch in batches) {
            staleSelectors.addAll(batch.staleSelectorIds)
            val isStaleFrame = expectedFrameVersion > 0L &&
                batch.frameVersion > 0L &&
                batch.frameVersion != expectedFrameVersion

            if (isStaleFrame) {
                statuses[batch.source] = ObservationStatus.STALE
                diagParts.add("${batch.source.name}=STALE(v${batch.frameVersion}!=v$expectedFrameVersion)")
                continue
            }

            statuses[batch.source] = batch.status
            diagParts.add("${batch.source.name}=${batch.status.name}(${batch.elements.size},${batch.elapsedMs}ms)")

            if (batch.status == ObservationStatus.VERIFIED) {
                for (obs in batch.elements) {
                    val obsStale = expectedFrameVersion > 0L &&
                        obs.frameVersion > 0L &&
                        obs.frameVersion != expectedFrameVersion
                    if (obsStale) continue
                    val clamped = clampBounds(obs.bounds, geometry) ?: continue
                    if (isGiantUnlabeledContainer(clamped, obs, geometry)) continue
                    validObservations.add(obs.copy(bounds = clamped))
                }
            }
        }

        // Cluster overlapping observations across sources.
        val clusters = mutableListOf<MutableList<PerceivedElementObservation>>()
        for (obs in validObservations) {
            val matchingCluster = clusters.firstOrNull { cluster ->
                cluster.any { existing -> shouldClusterTogether(existing, obs) }
            }
            if (matchingCluster != null) {
                matchingCluster.add(obs)
            } else {
                clusters.add(mutableListOf(obs))
            }
        }

        val fusedElements = mutableListOf<FusedUiElement>()
        val conflicts = mutableListOf<PerceptionConflict>()

        clusters.forEachIndexed { idx, cluster ->
            val elemId = "fused_${expectedFrameVersion}_$idx"
            val (fused, conflict) = mergeCluster(elemId, cluster)
            fusedElements.add(fused)
            if (conflict != null) {
                conflicts.add(conflict)
            }
        }

        val allLocalFailedOrEmpty = fusedElements.isEmpty()
        val hasBlockingConflict = conflicts.isNotEmpty() && fusedElements.none { !it.hasConflict && it.reliabilityScore >= MIN_AUTOTAP_RELIABILITY }

        return UnifiedScreenState(
            frameVersion = expectedFrameVersion,
            capturedAtMs = nowMs,
            foregroundPackage = foregroundPackage,
            screenContext = screenContext,
            screenDigest = screenDigest,
            elements = fusedElements,
            sourceStatuses = statuses,
            conflicts = conflicts,
            staleSelectorIds = staleSelectors.toList(),
            diagnosticsSummary = diagParts.joinToString(" | "),
            needsGeminiVisionFallback = allLocalFailedOrEmpty || hasBlockingConflict,
            fallbackReason = when {
                allLocalFailedOrEmpty -> "No local perception source verified elements on frame v$expectedFrameVersion."
                hasBlockingConflict -> conflicts.first().reason
                else -> null
            },
        )
    }

    /**
     * Resolves a natural-language [targetQuery] against the fused [unifiedState].
     * Enforces strict ambiguity and conflict guards so Lava NEVER taps blindly and escalates
     * to Gemini 3.1 Pro Vision ONLY when local fusion cannot resolve confidently.
     */
    fun resolveTarget(
        unifiedState: UnifiedScreenState,
        targetQuery: String,
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    ): FusionTargetResolution {
        val normQuery = normalizeText(targetQuery)
        if (normQuery.isEmpty()) {
            return FusionTargetResolution(
                resolved = false,
                needsGeminiVisionFallback = true,
                unifiedState = unifiedState.copy(
                    needsGeminiVisionFallback = true,
                    fallbackReason = "Empty target query requires visual understanding.",
                ),
                reason = "Empty target query.",
            )
        }

        val queryTokens = normQuery.split(' ').filter { it.isNotEmpty() }
        val scored = unifiedState.elements.mapNotNull { elem ->
            if (!elem.isValidated) return@mapNotNull null
            if (!UniversalSemanticClassifier.isCandidateCompatibleWithTarget(
                    expectedRole = expectedRole,
                    candidateRole = elem.semanticRole,
                    candidateLabel = elem.displayLabel,
                    candidateResourceId = elem.resourceId,
                )
            ) {
                return@mapNotNull null
            }

            val matchScore = scoreElementAgainstQuery(elem, normQuery, queryTokens)
            if (matchScore < 65) return@mapNotNull null
            // Combine text/selector relevance with source reliability tier (not blind averaging).
            val reliabilityBonus = (elem.reliabilityScore * 20f).toInt()
            val multiSourceBonus = if (elem.sources.size >= 2 && !elem.hasConflict) 8 else 0
            val clickableBonus = if (elem.clickable || elem.canNativeClick) 6 else 0
            elem to (matchScore + reliabilityBonus + multiSourceBonus + clickableBonus)
        }.sortedWith(
            compareByDescending<Pair<FusedUiElement, Int>> { it.second }
                .thenByDescending { it.first.reliabilityScore }
                .thenBy { it.first.bounds.width.toLong() * it.first.bounds.height.toLong() }
        )

        if (scored.isEmpty()) {
            val reason = "Local parallel fusion found no verified element matching \"$targetQuery\" (${unifiedState.diagnosticsSummary})."
            return FusionTargetResolution(
                resolved = false,
                needsGeminiVisionFallback = true,
                unifiedState = unifiedState.copy(
                    needsGeminiVisionFallback = true,
                    fallbackReason = reason,
                ),
                reason = reason,
            )
        }

        val best = scored.first()
        val bestElem = best.first

        // Conflict guard: if the winning region has an unresolved semantic conflict between sources,
        // escalate to Gemini 3.1 Pro Vision instead of guessing.
        if (bestElem.hasConflict) {
            val reason = bestElem.conflictNote ?: "Unresolved perception conflict for \"$targetQuery\"."
            return FusionTargetResolution(
                resolved = false,
                isAmbiguous = false,
                needsGeminiVisionFallback = true,
                element = bestElem,
                unifiedState = unifiedState.copy(
                    needsGeminiVisionFallback = true,
                    fallbackReason = reason,
                ),
                reason = reason,
            )
        }

        // Ambiguity guard: two spatially distinct elements with nearly tied scores -> escalate / stop safely.
        val distinctSecond = scored.drop(1).firstOrNull { (other, _) ->
            computeIoU(bestElem.bounds, other.bounds) < 0.25f
        }
        if (distinctSecond != null && (best.second - distinctSecond.second) <= AMBIGUITY_SCORE_MARGIN) {
            val reason = "Ambiguous match for \"$targetQuery\": multiple candidates " +
                "(\"${bestElem.displayLabel ?: bestElem.id}\" vs \"${distinctSecond.first.displayLabel ?: distinctSecond.first.id}\")."
            return FusionTargetResolution(
                resolved = false,
                isAmbiguous = true,
                needsGeminiVisionFallback = true,
                unifiedState = unifiedState.copy(
                    needsGeminiVisionFallback = true,
                    fallbackReason = reason,
                ),
                reason = reason,
            )
        }

        if (bestElem.reliabilityScore < MIN_AUTOTAP_RELIABILITY) {
            val reason = "Best local fused match \"${bestElem.displayLabel ?: targetQuery}\" had low reliability " +
                "(${String.format(Locale.US, "%.2f", bestElem.reliabilityScore)} < $MIN_AUTOTAP_RELIABILITY); escalating to Gemini 3.1 Pro."
            return FusionTargetResolution(
                resolved = false,
                needsGeminiVisionFallback = true,
                element = bestElem,
                unifiedState = unifiedState.copy(
                    needsGeminiVisionFallback = true,
                    fallbackReason = reason,
                ),
                reason = reason,
            )
        }

        return FusionTargetResolution(
            resolved = true,
            isAmbiguous = false,
            needsGeminiVisionFallback = false,
            element = bestElem,
            unifiedState = unifiedState.copy(
                needsGeminiVisionFallback = false,
                fallbackReason = null,
            ),
            reason = "Resolved \"${bestElem.displayLabel ?: targetQuery}\" via ${bestElem.sources.joinToString("+")} " +
                "(primary=${bestElem.primarySource}, reliability=${String.format(Locale.US, "%.2f", bestElem.reliabilityScore)}).",
        )
    }

    /**
     * Converts live Accessibility [UiElementSnapshot]s into a [SourceObservationBatch] aligned to [frameVersion].
     */
    fun fromAccessibilitySnapshots(
        snapshots: List<UiElementSnapshot>,
        frameVersion: Long,
        elapsedMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): SourceObservationBatch {
        if (snapshots.isEmpty()) {
            return SourceObservationBatch(
                source = PerceptionSource.ACCESSIBILITY,
                status = ObservationStatus.NOT_DETECTED,
                frameVersion = frameVersion,
                capturedAtMs = nowMs,
                elapsedMs = elapsedMs,
                detail = "No visible Accessibility elements detected.",
            )
        }
        val elements = snapshots.mapNotNull { snap ->
            if (snap.width < 6 || snap.height < 6) return@mapNotNull null
            val role = UniversalSemanticClassifier.classify(snap)
            val hasIdentity = !snap.displayLabel.isNullOrBlank() || !snap.viewIdResourceName.isNullOrBlank()
            val conf = when {
                hasIdentity && (snap.isClickable || snap.isEditable || snap.canNativeClick) -> 0.94f
                hasIdentity -> 0.86f
                snap.isClickable || snap.canNativeClick -> 0.72f
                else -> 0.60f
            }
            PerceivedElementObservation(
                source = PerceptionSource.ACCESSIBILITY,
                frameVersion = frameVersion,
                capturedAtMs = nowMs,
                bounds = PixelBounds(snap.left, snap.top, snap.right, snap.bottom),
                text = snap.text,
                contentDescription = snap.contentDescription,
                hintText = snap.hintText,
                resourceId = snap.viewIdResourceName,
                className = snap.className,
                packageName = snap.packageName,
                semanticRole = role,
                clickable = snap.isClickable || snap.parentClickable,
                editable = snap.isEditable,
                scrollable = snap.isScrollable,
                canNativeClick = snap.canNativeClick,
                confidence = conf,
                evidence = "a11y_node",
            )
        }
        return SourceObservationBatch(
            source = PerceptionSource.ACCESSIBILITY,
            status = if (elements.isNotEmpty()) ObservationStatus.VERIFIED else ObservationStatus.NOT_DETECTED,
            frameVersion = frameVersion,
            capturedAtMs = nowMs,
            elements = elements,
            elapsedMs = elapsedMs,
            detail = "Accessibility extracted ${elements.size} elements.",
        )
    }

    /**
     * Evaluates learned UI Memory selectors against current screen geometry, rotation, screen context,
     * freshness TTL, and live Accessibility nodes. NEVER trusts stale/rotated/resized selectors blindly!
     */
    fun validateLearnedSelectorsAgainstLiveScreen(
        selectors: List<LearnedUiSelector>,
        liveAccessibilityNodes: List<UiElementSnapshot>,
        foregroundPackage: String,
        geometry: DisplayGeometry,
        frameVersion: Long,
        screenContext: String? = null,
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
        maxAgeMs: Long = 7L * 24L * 60L * 60L * 1000L,
        elapsedMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): SourceObservationBatch {
        if (selectors.isEmpty()) {
            return SourceObservationBatch(
                source = PerceptionSource.UI_MEMORY,
                status = ObservationStatus.NOT_DETECTED,
                frameVersion = frameVersion,
                capturedAtMs = nowMs,
                elapsedMs = elapsedMs,
                detail = "No learned UI selectors stored for $foregroundPackage.",
            )
        }

        val validated = mutableListOf<PerceivedElementObservation>()
        val staleIds = mutableListOf<String>()

        for (sel in selectors) {
            if (sel.appPackage != foregroundPackage || sel.isStale) {
                continue
            }
            // Reject rotated or materially resized selectors (never tap stale coords on rotated/resized displays)
            if (sel.displayWidthPx > 0 && sel.displayHeightPx > 0) {
                if (sel.displayRotation != geometry.rotationDegrees) {
                    staleIds.add(sel.id)
                    continue
                }
                val wDiff = abs(sel.displayWidthPx - geometry.widthPx).toFloat() / geometry.widthPx.coerceAtLeast(1)
                val hDiff = abs(sel.displayHeightPx - geometry.heightPx).toFloat() / geometry.heightPx.coerceAtLeast(1)
                if (wDiff > 0.12f || hDiff > 0.12f) {
                    staleIds.add(sel.id)
                    continue
                }
            }
            // Reject mismatched screen context when both are known
            if (!screenContext.isNullOrBlank() &&
                sel.screenContext.isNotBlank() &&
                !sel.screenContext.equals("unknown", ignoreCase = true) &&
                !screenContext.equals("unknown", ignoreCase = true) &&
                !sel.screenContext.equals(screenContext, ignoreCase = true)
            ) {
                continue
            }
            // Enforce selector freshness TTL on real epoch timestamps
            if (sel.lastVerifiedAt > 1_000_000_000_000L && nowMs > sel.lastVerifiedAt && (nowMs - sel.lastVerifiedAt) > maxAgeMs) {
                staleIds.add(sel.id)
                continue
            }

            // Confidence decay from prior failures
            val failurePenalty = sel.failureCount * 0.14f
            if (sel.failureCount >= 2) {
                staleIds.add(sel.id)
                continue
            }

            // Revalidate against live Accessibility hierarchy (resourceId or label + geometry)
            val matchedNode = liveAccessibilityNodes.firstOrNull { node ->
                val idMatches = !sel.viewIdResourceName.isNullOrBlank() &&
                    node.viewIdResourceName.equals(sel.viewIdResourceName, ignoreCase = true)
                val labelMatches = !sel.label.isNullOrBlank() &&
                    node.displayLabel?.equals(sel.label, ignoreCase = true) == true
                val expPx = (sel.normCenterX * geometry.widthPx).toInt()
                val expPy = (sel.normCenterY * geometry.heightPx).toInt()
                val distPx = hypot((node.centerX - expPx).toDouble(), (node.centerY - expPy).toDouble())
                val reasonableShift = distPx <= max(geometry.widthPx, geometry.heightPx) * 0.25
                (idMatches && (node.isClickable || node.parentClickable || node.isEditable)) ||
                    (labelMatches && reasonableShift)
            }

            if (matchedNode != null) {
                val nodeRole = UniversalSemanticClassifier.classify(matchedNode)
                if (!UniversalSemanticClassifier.isCandidateCompatibleWithTarget(
                        expectedRole = expectedRole,
                        candidateRole = nodeRole,
                        candidateLabel = matchedNode.displayLabel ?: sel.label,
                        candidateResourceId = matchedNode.viewIdResourceName ?: sel.viewIdResourceName,
                    )
                ) {
                    continue
                }
                val baseConf = (0.90f + (sel.successCount.coerceAtMost(5) * 0.015f) - failurePenalty).coerceIn(0.45f, 0.96f)
                validated.add(
                    PerceivedElementObservation(
                        source = PerceptionSource.UI_MEMORY,
                        frameVersion = frameVersion,
                        capturedAtMs = nowMs,
                        bounds = PixelBounds(matchedNode.left, matchedNode.top, matchedNode.right, matchedNode.bottom),
                        text = matchedNode.text ?: sel.label,
                        contentDescription = matchedNode.contentDescription,
                        hintText = matchedNode.hintText ?: sel.hintText,
                        resourceId = matchedNode.viewIdResourceName ?: sel.viewIdResourceName,
                        className = matchedNode.className ?: sel.className,
                        packageName = foregroundPackage,
                        semanticRole = nodeRole,
                        clickable = matchedNode.isClickable || matchedNode.parentClickable,
                        editable = matchedNode.isEditable,
                        canNativeClick = matchedNode.canNativeClick,
                        confidence = baseConf,
                        matchedSelectorId = sel.id,
                        evidence = "revalidated_ui_memory(success=${sel.successCount},fail=${sel.failureCount})",
                    )
                )
            } else if (liveAccessibilityNodes.isNotEmpty() && sel.visualRefFileId.isNullOrBlank()) {
                // Layout changed and no visual crop exists -> mark selector stale instead of blindly clicking old coords.
                staleIds.add(sel.id)
            }
        }

        return SourceObservationBatch(
            source = PerceptionSource.UI_MEMORY,
            status = if (validated.isNotEmpty()) ObservationStatus.VERIFIED else ObservationStatus.NOT_DETECTED,
            frameVersion = frameVersion,
            capturedAtMs = nowMs,
            elements = validated,
            staleSelectorIds = staleIds,
            elapsedMs = elapsedMs,
            detail = "UI Memory validated ${validated.size}/${selectors.size} selectors (stale=${staleIds.size}).",
        )
    }

    private fun mergeCluster(
        elementId: String,
        cluster: List<PerceivedElementObservation>,
    ): Pair<FusedUiElement, PerceptionConflict?> {
        val bySource = cluster.groupBy { it.source }
        val a11y = bySource[PerceptionSource.ACCESSIBILITY]?.maxByOrNull { it.confidence }
        val memory = bySource[PerceptionSource.UI_MEMORY]?.maxByOrNull { it.confidence }
        val ocr = bySource[PerceptionSource.OCR]?.maxByOrNull { it.confidence }
        val opencv = bySource[PerceptionSource.OPENCV]?.maxByOrNull { it.confidence }

        // Choose structural authority with source-aware hierarchy (never blind averaging).
        val structural = a11y ?: memory ?: opencv ?: ocr ?: cluster.first()
        val sources = cluster.map { it.source }.toSet()

        // Detect label conflict between Accessibility and OCR on the same region.
        var conflict: PerceptionConflict? = null
        val a11yLabel = a11y?.displayLabel?.let { normalizeText(it) }.orEmpty()
        val ocrLabel = ocr?.displayLabel?.let { normalizeText(it) }.orEmpty()
        val labelsConflict = a11yLabel.isNotEmpty() &&
            ocrLabel.isNotEmpty() &&
            !areLabelsCompatible(a11yLabel, ocrLabel)

        if (labelsConflict) {
            conflict = PerceptionConflict(
                elementId = elementId,
                targetLabel = a11y?.displayLabel ?: ocr?.displayLabel,
                reason = "Conflicting labels at overlapping bounds: ACCESSIBILITY=\"${a11y?.displayLabel}\" vs OCR=\"${ocr?.displayLabel}\".",
                involvedSources = setOf(PerceptionSource.ACCESSIBILITY, PerceptionSource.OCR),
                candidateBounds = listOfNotNull(a11y?.bounds, ocr?.bounds),
            )
        }

        // Source-aware reliability calculation (NOT arithmetic mean!).
        val structuralBase = when (structural.source) {
            PerceptionSource.ACCESSIBILITY -> structural.confidence.coerceIn(0.55f, 0.96f)
            PerceptionSource.UI_MEMORY -> structural.confidence.coerceIn(0.60f, 0.95f)
            PerceptionSource.OPENCV -> structural.confidence.coerceIn(0.65f, 0.93f)
            PerceptionSource.OCR -> structural.confidence.coerceIn(0.60f, 0.92f)
            PerceptionSource.GEMINI_VISION -> structural.confidence.coerceIn(0.55f, 0.95f)
        }
        // If Accessibility provided an unlabeled clickable container while OpenCV/OCR/UI Memory
        // identified the exact label/icon on overlapping bounds with zero conflict, lift the
        // reliability to the identifying source's verified confidence.
        val baseReliability = if (!labelsConflict && a11y != null && a11yLabel.isEmpty()) {
            maxOf(
                structuralBase,
                memory?.confidence?.coerceIn(0.60f, 0.95f) ?: 0f,
                opencv?.confidence?.coerceIn(0.65f, 0.93f) ?: 0f,
                ocr?.confidence?.coerceIn(0.60f, 0.92f) ?: 0f,
            )
        } else {
            structuralBase
        }

        var corroborationBoost = 0f
        if (!labelsConflict) {
            if (a11y != null && ocr != null && (a11yLabel.isEmpty() || areLabelsCompatible(a11yLabel, ocrLabel))) {
                corroborationBoost += 0.06f
            }
            if (a11y != null && memory != null) {
                corroborationBoost += 0.05f
            }
            if (opencv != null && (a11y != null || memory != null || ocr != null)) {
                corroborationBoost += 0.05f
            }
        }

        val finalReliability = if (conflict != null) {
            // Preserve uncertainty on conflict: keep strictly below auto-tap threshold so fallback resolves it.
            min(baseReliability, 0.58f)
        } else {
            (baseReliability + corroborationBoost).coerceIn(0f, 0.98f)
        }

        // Prefer Accessibility text if present, else OCR text for unlabeled controls / WebViews / canvases.
        val fusedText = a11y?.text?.takeIf { it.isNotBlank() }
            ?: ocr?.text?.takeIf { it.isNotBlank() }
            ?: memory?.text?.takeIf { it.isNotBlank() }
            ?: opencv?.text?.takeIf { it.isNotBlank() }
        val fusedDesc = a11y?.contentDescription?.takeIf { it.isNotBlank() }
            ?: memory?.contentDescription?.takeIf { it.isNotBlank() }
            ?: opencv?.contentDescription?.takeIf { it.isNotBlank() }
        val fusedHint = a11y?.hintText?.takeIf { it.isNotBlank() } ?: memory?.hintText

        // Prefer tight visual bounds if Accessibility node is an oversized wrapper around an OCR/OpenCV target.
        val chosenBounds = choosePreciseBounds(a11y, ocr, opencv, memory) ?: structural.bounds

        val fused = FusedUiElement(
            id = elementId,
            bounds = chosenBounds,
            pixelX = chosenBounds.centerX,
            pixelY = chosenBounds.centerY,
            text = fusedText,
            contentDescription = fusedDesc,
            hintText = fusedHint,
            resourceId = a11y?.resourceId ?: memory?.resourceId ?: opencv?.resourceId,
            className = a11y?.className ?: memory?.className,
            packageName = a11y?.packageName ?: memory?.packageName ?: opencv?.packageName,
            semanticRole = listOfNotNull(a11y?.semanticRole, memory?.semanticRole, opencv?.semanticRole)
                .firstOrNull { it != SemanticUiRole.UNKNOWN } ?: SemanticUiRole.UNKNOWN,
            clickable = (a11y?.clickable == true) || (memory?.clickable == true),
            editable = (a11y?.editable == true) || (memory?.editable == true),
            scrollable = a11y?.scrollable == true,
            canNativeClick = (a11y?.canNativeClick == true) || (memory?.canNativeClick == true),
            sources = sources,
            primarySource = structural.source,
            reliabilityScore = finalReliability,
            matchedSelectorId = memory?.matchedSelectorId ?: opencv?.matchedSelectorId,
            hasConflict = conflict != null,
            conflictNote = conflict?.reason,
            isValidated = true,
        )
        return fused to conflict
    }

    private fun choosePreciseBounds(
        a11y: PerceivedElementObservation?,
        ocr: PerceivedElementObservation?,
        opencv: PerceivedElementObservation?,
        memory: PerceivedElementObservation?,
    ): PixelBounds? {
        val a11yBounds = a11y?.bounds
        val tighterVisual = opencv?.bounds ?: ocr?.bounds
        if (a11yBounds != null && tighterVisual != null) {
            val a11yArea = a11yBounds.width.toLong() * a11yBounds.height.toLong()
            val visArea = tighterVisual.width.toLong() * tighterVisual.height.toLong()
            val unlabeledWideRow = a11y.displayLabel.isNullOrBlank() && a11yArea > visArea * 4L
            if (unlabeledWideRow) {
                return tighterVisual
            }
        }
        return a11yBounds ?: memory?.bounds ?: opencv?.bounds ?: ocr?.bounds
    }

    private fun shouldClusterTogether(a: PerceivedElementObservation, b: PerceivedElementObservation): Boolean {
        if (a.source == b.source) return false
        val iou = computeIoU(a.bounds, b.bounds)
        if (iou >= IOU_MATCH_THRESHOLD) return true
        // Containment check (e.g., OCR word inside a slightly padded Accessibility button)
        val intersection = computeIntersectionArea(a.bounds, b.bounds)
        val smallerArea = min(
            a.bounds.width.toLong() * a.bounds.height.toLong(),
            b.bounds.width.toLong() * b.bounds.height.toLong(),
        ).coerceAtLeast(1L)
        if ((intersection.toFloat() / smallerArea.toFloat()) >= 0.70f) {
            val largerArea = max(
                a.bounds.width.toLong() * a.bounds.height.toLong(),
                b.bounds.width.toLong() * b.bounds.height.toLong(),
            )
            if (largerArea <= smallerArea * 6L) return true
        }
        val dist = hypot((a.bounds.centerX - b.bounds.centerX).toDouble(), (a.bounds.centerY - b.bounds.centerY).toDouble())
        if (dist <= CENTER_DISTANCE_MATCH_PX) {
            val la = a.displayLabel?.let { normalizeText(it) }.orEmpty()
            val lb = b.displayLabel?.let { normalizeText(it) }.orEmpty()
            if (la.isEmpty() || lb.isEmpty() || areLabelsCompatible(la, lb)) {
                return true
            }
        }
        return false
    }

    private fun areLabelsCompatible(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.contains(b) || b.contains(a)) return true
        val ta = a.split(' ').filter { it.length >= 2 }.toSet()
        val tb = b.split(' ').filter { it.length >= 2 }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return false
        val overlap = ta.intersect(tb).size
        return overlap.toFloat() / min(ta.size, tb.size).toFloat() >= 0.5f
    }

    private fun scoreElementAgainstQuery(
        elem: FusedUiElement,
        normQuery: String,
        queryTokens: List<String>,
    ): Int {
        val candidates = listOfNotNull(
            elem.text,
            elem.contentDescription,
            elem.hintText,
            elem.resourceId?.substringAfterLast('/')?.replace('_', ' '),
        ).map { normalizeText(it) }.filter { it.isNotEmpty() }

        if (candidates.isEmpty()) return 0

        var best = 0
        for (label in candidates) {
            val score = when {
                label == normQuery -> 125
                Regex("\\b${Regex.escape(normQuery)}\\b").containsMatchIn(label) -> {
                    val extra = (label.length - normQuery.length).coerceAtLeast(0)
                    (110 - (extra / 2).coerceAtMost(32)).coerceAtLeast(75)
                }
                normQuery.length >= 3 && label.startsWith(normQuery) -> 90
                normQuery.length >= 3 && label.contains(normQuery) && label.length <= normQuery.length + 18 -> 78
                queryTokens.size >= 2 -> {
                    val labelTokens = label.split(' ').filter { it.isNotEmpty() }
                    val matched = queryTokens.count { qt -> labelTokens.any { it == qt } }
                    val ratio = matched.toFloat() / queryTokens.size.toFloat()
                    when {
                        ratio >= 0.85f && labelTokens.size <= queryTokens.size + 3 -> 92
                        ratio >= 0.65f && labelTokens.size <= queryTokens.size + 2 -> 72
                        else -> 0
                    }
                }
                else -> 0
            }
            if (score > best) best = score
        }
        return best
    }

    internal fun computeIoU(a: PixelBounds, b: PixelBounds): Float {
        val inter = computeIntersectionArea(a, b)
        if (inter <= 0L) return 0f
        val areaA = a.width.toLong() * a.height.toLong()
        val areaB = b.width.toLong() * b.height.toLong()
        val union = (areaA + areaB - inter).coerceAtLeast(1L)
        return (inter.toFloat() / union.toFloat()).coerceIn(0f, 1f)
    }

    private fun computeIntersectionArea(a: PixelBounds, b: PixelBounds): Long {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        if (right <= left || bottom <= top) return 0L
        return (right - left).toLong() * (bottom - top).toLong()
    }

    private fun clampBounds(bounds: PixelBounds, geometry: DisplayGeometry): PixelBounds? {
        if (geometry.widthPx <= 0 || geometry.heightPx <= 0) return null
        val maxX = (geometry.widthPx - 1).coerceAtLeast(1)
        val maxY = (geometry.heightPx - 1).coerceAtLeast(1)
        val left = bounds.left.coerceIn(0, maxX - 1)
        val top = bounds.top.coerceIn(0, maxY - 1)
        val right = bounds.right.coerceIn(left + 1, maxX)
        val bottom = bounds.bottom.coerceIn(top + 1, maxY)
        if ((right - left) < 6 || (bottom - top) < 6) return null
        return PixelBounds(left, top, right, bottom)
    }

    private fun isGiantUnlabeledContainer(
        bounds: PixelBounds,
        obs: PerceivedElementObservation,
        geometry: DisplayGeometry,
    ): Boolean {
        val huge = bounds.width > geometry.widthPx * 0.88f && bounds.height > geometry.heightPx * 0.75f
        return huge && obs.displayLabel.isNullOrBlank()
    }

    private fun normalizeText(raw: String): String {
        return raw.trim()
            .lowercase(Locale.US)
            .replace(Regex("[^\\p{L}\\p{N}\\s+._-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}

/**
 * Parallel Perception Fusion coordinator.
 *
 * Launches Accessibility, UI Memory validation, Local OpenCV, and On-Device OCR **concurrently**
 * against the exact same shared frame version so:
 * - Multiple local perception sources run in parallel instead of waiting sequentially.
 * - A failure/timeout in one source (e.g. OpenCV or OCR) is isolated and never crashes or blocks siblings.
 * - Stale frames are rejected before fusion.
 * - Gemini 3.1 Pro Vision is escalated ONLY when the fused [UnifiedScreenState] cannot confidently
 *   resolve the requested target or contains an unresolved conflict/ambiguity.
 */
object PerceptionFusionEngine {
    const val DEFAULT_SOURCE_TIMEOUT_MS = 1100L

    suspend fun observeAndFuseParallel(
        frameVersion: Long,
        foregroundPackage: String,
        screenContext: String,
        screenDigest: Int,
        geometry: DisplayGeometry,
        accessibilityProvider: suspend () -> SourceObservationBatch,
        uiMemoryProvider: suspend () -> SourceObservationBatch,
        openCvProvider: suspend () -> SourceObservationBatch,
        ocrProvider: suspend () -> SourceObservationBatch,
        perSourceTimeoutMs: Long = DEFAULT_SOURCE_TIMEOUT_MS,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ): UnifiedScreenState = coroutineScope {
        suspend fun safeRun(
            source: PerceptionSource,
            block: suspend () -> SourceObservationBatch,
        ): SourceObservationBatch {
            val startNs = System.nanoTime()
            return try {
                val batch = withTimeoutOrNull(perSourceTimeoutMs) { block() }
                if (batch != null) {
                    batch
                } else {
                    SourceObservationBatch(
                        source = source,
                        status = ObservationStatus.DETECTION_FAILED,
                        frameVersion = frameVersion,
                        capturedAtMs = nowMs(),
                        elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L),
                        detail = "${source.name} timed out after ${perSourceTimeoutMs}ms.",
                    )
                }
            } catch (t: Throwable) {
                SourceObservationBatch(
                    source = source,
                    status = ObservationStatus.DETECTION_FAILED,
                    frameVersion = frameVersion,
                    capturedAtMs = nowMs(),
                    elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L),
                    detail = "${source.name} error: ${t.message ?: t.javaClass.simpleName}",
                )
            }
        }

        val a11yDeferred = async { safeRun(PerceptionSource.ACCESSIBILITY, accessibilityProvider) }
        val memDeferred = async { safeRun(PerceptionSource.UI_MEMORY, uiMemoryProvider) }
        val cvDeferred = async { safeRun(PerceptionSource.OPENCV, openCvProvider) }
        val ocrDeferred = async { safeRun(PerceptionSource.OCR, ocrProvider) }

        val batches = listOf(
            a11yDeferred.await(),
            memDeferred.await(),
            cvDeferred.await(),
            ocrDeferred.await(),
        )

        PerceptionFusionMerger.fuse(
            expectedFrameVersion = frameVersion,
            foregroundPackage = foregroundPackage,
            screenContext = screenContext,
            screenDigest = screenDigest,
            geometry = geometry,
            batches = batches,
            nowMs = nowMs(),
        )
    }

    /**
     * Convenience entry point: runs all 4 local perception sources in parallel on the shared frame
     * and resolves [targetQuery] with source-aware fusion and strict conflict/ambiguity checks.
     */
    suspend fun resolveTargetParallel(
        targetQuery: String,
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
        frameVersion: Long,
        foregroundPackage: String,
        screenContext: String,
        screenDigest: Int,
        geometry: DisplayGeometry,
        accessibilityProvider: suspend () -> SourceObservationBatch,
        uiMemoryProvider: suspend () -> SourceObservationBatch,
        openCvProvider: suspend () -> SourceObservationBatch,
        ocrProvider: suspend () -> SourceObservationBatch,
        perSourceTimeoutMs: Long = DEFAULT_SOURCE_TIMEOUT_MS,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ): FusionTargetResolution {
        val state = observeAndFuseParallel(
            frameVersion = frameVersion,
            foregroundPackage = foregroundPackage,
            screenContext = screenContext,
            screenDigest = screenDigest,
            geometry = geometry,
            accessibilityProvider = accessibilityProvider,
            uiMemoryProvider = uiMemoryProvider,
            openCvProvider = openCvProvider,
            ocrProvider = ocrProvider,
            perSourceTimeoutMs = perSourceTimeoutMs,
            nowMs = nowMs,
        )
        return PerceptionFusionMerger.resolveTarget(state, targetQuery, expectedRole)
    }

    /**
     * Adaptive Lazy-Capture + Early-Verified Perception Fusion coordinator:
     * 1. Accessibility runs first (<5ms, zero screenshot). High-confidence unique match early-exits immediately.
     * 2. Validated UI Memory runs second (still zero MediaProjection if verified).
     * 3. Only if A11y + UI Memory didn't verify, invokes [acquireFrameVersion] and runs OpenCV + OCR
     *    concurrently on that exact shared frame version. As soon as either finishes with a safe,
     *    unambiguous, verified target, slower branches are cancelled and late results ignored cleanly.
     * 4. Escalates to Gemini Vision only if adaptive local fusion still fails or finds conflict/ambiguity.
     */
    suspend fun resolveTargetAdaptive(
        targetQuery: String,
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
        foregroundPackage: String,
        screenContext: String,
        screenDigest: Int,
        geometry: DisplayGeometry,
        accessibilityProvider: suspend (frameVersion: Long) -> SourceObservationBatch,
        uiMemoryProvider: suspend (frameVersion: Long) -> SourceObservationBatch,
        acquireFrameVersion: suspend () -> Long = { 1L },
        openCvProvider: (suspend (frameVersion: Long) -> SourceObservationBatch)? = null,
        ocrProvider: (suspend (frameVersion: Long) -> SourceObservationBatch)? = null,
        perSourceTimeoutMs: Long = DEFAULT_SOURCE_TIMEOUT_MS,
        earlyExitReliabilityThreshold: Float = 0.84f,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ): FusionTargetResolution {
        val stageLatencies = linkedMapOf<PerceptionSource, Long>()
        val collectedBatches = mutableListOf<SourceObservationBatch>()

        suspend fun runStage(
            source: PerceptionSource,
            frameVersion: Long,
            block: suspend () -> SourceObservationBatch,
        ): SourceObservationBatch {
            val startNs = System.nanoTime()
            return try {
                val b = withTimeoutOrNull(perSourceTimeoutMs) { block() }
                    ?: SourceObservationBatch(
                        source = source,
                        status = ObservationStatus.DETECTION_FAILED,
                        frameVersion = frameVersion,
                        capturedAtMs = nowMs(),
                        elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L),
                        detail = "${source.name} timed out.",
                    )
                val ms = b.elapsedMs.takeIf { it > 0L } ?: ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                stageLatencies[source] = ms
                b.copy(elapsedMs = ms)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                stageLatencies[source] = ms
                SourceObservationBatch(
                    source = source,
                    status = ObservationStatus.DETECTION_FAILED,
                    frameVersion = frameVersion,
                    capturedAtMs = nowMs(),
                    elapsedMs = ms,
                    detail = "${source.name} error: ${t.message ?: t.javaClass.simpleName}",
                )
            }
        }

        // Stage 1: Accessibility fast-path (no MediaProjection capture yet)
        val a11yBatch = runStage(PerceptionSource.ACCESSIBILITY, 0L) { accessibilityProvider(0L) }
        collectedBatches.add(a11yBatch)
        val a11yState = PerceptionFusionMerger.fuse(
            expectedFrameVersion = 0L,
            foregroundPackage = foregroundPackage,
            screenContext = screenContext,
            screenDigest = screenDigest,
            geometry = geometry,
            batches = collectedBatches,
            nowMs = nowMs(),
        )
        val a11yRes = PerceptionFusionMerger.resolveTarget(a11yState, targetQuery, expectedRole)
        if (a11yRes.resolved && !a11yRes.isAmbiguous && !a11yRes.needsGeminiVisionFallback &&
            (a11yRes.element?.reliabilityScore ?: 0f) >= earlyExitReliabilityThreshold
        ) {
            return a11yRes.copy(
                stageLatenciesMs = stageLatencies.toMap(),
                earlyExitedAtSource = PerceptionSource.ACCESSIBILITY,
            )
        }
        if (a11yRes.isAmbiguous) {
            return a11yRes.copy(stageLatenciesMs = stageLatencies.toMap())
        }

        // Stage 2: Validated UI Memory fast-path (still no MediaProjection needed if live A11y validated selector)
        val memBatch = runStage(PerceptionSource.UI_MEMORY, 0L) { uiMemoryProvider(0L) }
        collectedBatches.add(memBatch)
        val memState = PerceptionFusionMerger.fuse(
            expectedFrameVersion = 0L,
            foregroundPackage = foregroundPackage,
            screenContext = screenContext,
            screenDigest = screenDigest,
            geometry = geometry,
            batches = collectedBatches,
            nowMs = nowMs(),
        )
        val memRes = PerceptionFusionMerger.resolveTarget(memState, targetQuery, expectedRole)
        if (memRes.resolved && !memRes.isAmbiguous && !memRes.needsGeminiVisionFallback &&
            (memRes.element?.reliabilityScore ?: 0f) >= 0.82f
        ) {
            return memRes.copy(
                stageLatenciesMs = stageLatencies.toMap(),
                earlyExitedAtSource = PerceptionSource.UI_MEMORY,
            )
        }

        // Stage 3: Lazy shared frame acquisition + parallel OpenCV & OCR with early verified resolution
        val sharedFrameVersion = acquireFrameVersion()
        // Align pre-captured A11y/Memory batches to sharedFrameVersion for unified fusion
        val alignedBase = collectedBatches.map { it.copy(frameVersion = sharedFrameVersion) }.toMutableList()
        val pendingVisualSources = listOfNotNull(
            openCvProvider?.let { PerceptionSource.OPENCV to it },
            ocrProvider?.let { PerceptionSource.OCR to it },
        )
        if (pendingVisualSources.isEmpty()) {
            val baseState = PerceptionFusionMerger.fuse(
                expectedFrameVersion = sharedFrameVersion,
                foregroundPackage = foregroundPackage,
                screenContext = screenContext,
                screenDigest = screenDigest,
                geometry = geometry,
                batches = alignedBase,
                nowMs = nowMs(),
            )
            return PerceptionFusionMerger.resolveTarget(baseState, targetQuery, expectedRole)
                .copy(stageLatenciesMs = stageLatencies.toMap())
        }

        var lateIgnoredCount = 0
        var earlyResolution: FusionTargetResolution? = null
        coroutineScope {
            val channel = Channel<SourceObservationBatch>(capacity = pendingVisualSources.size)
            val jobs = mutableListOf<Job>()
            for ((src, provider) in pendingVisualSources) {
                val job = launch {
                    val b = runStage(src, sharedFrameVersion) { provider(sharedFrameVersion) }
                    channel.trySend(b)
                }
                jobs.add(job)
            }
            var received = 0
            while (received < pendingVisualSources.size) {
                val nextBatch = channel.receive()
                received++
                alignedBase.add(nextBatch)
                val interimState = PerceptionFusionMerger.fuse(
                    expectedFrameVersion = sharedFrameVersion,
                    foregroundPackage = foregroundPackage,
                    screenContext = screenContext,
                    screenDigest = screenDigest,
                    geometry = geometry,
                    batches = alignedBase,
                    nowMs = nowMs(),
                )
                val interimRes = PerceptionFusionMerger.resolveTarget(interimState, targetQuery, expectedRole)
                if (interimRes.resolved &&
                    !interimRes.isAmbiguous &&
                    !interimRes.needsGeminiVisionFallback &&
                    (interimRes.element?.reliabilityScore ?: 0f) >= PerceptionFusionMerger.MIN_AUTOTAP_RELIABILITY
                ) {
                    val remainingActive = jobs.count { it.isActive }
                    if (remainingActive > 0) {
                        lateIgnoredCount += remainingActive
                        jobs.forEach { it.cancel() }
                    }
                    channel.close()
                    earlyResolution = interimRes.copy(
                        stageLatenciesMs = stageLatencies.toMap(),
                        lateResultsIgnoredCount = lateIgnoredCount,
                        earlyExitedAtSource = nextBatch.source,
                    )
                    break
                }
            }
            channel.close()
        }

        earlyResolution?.let { return it }

        val finalState = PerceptionFusionMerger.fuse(
            expectedFrameVersion = sharedFrameVersion,
            foregroundPackage = foregroundPackage,
            screenContext = screenContext,
            screenDigest = screenDigest,
            geometry = geometry,
            batches = alignedBase,
            nowMs = nowMs(),
        )
        return PerceptionFusionMerger.resolveTarget(finalState, targetQuery, expectedRole).copy(
            stageLatenciesMs = stageLatencies.toMap(),
            lateResultsIgnoredCount = lateIgnoredCount,
        )
    }
}
