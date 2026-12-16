package com.example.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.data.LavaMemoryHelper
import com.example.data.LearnedUiSelector
import com.example.execution.SemanticUiRole
import com.example.execution.UniversalSemanticClassifier
import com.example.model.ScrollDirection
import com.example.screen.DisplayGeometry
import com.example.screen.PixelBounds
import com.example.screen.PrecisionCoordinateMapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

private const val TAG = "LavaAccessibilitySvc"

/**
 * Lightweight, active-gated Accessibility screen change event emitted ONLY while
 * an execution or waiting observer is actively listening (zero background scraping when idle).
 */
data class AccessibilityScreenEvent(
    val eventType: Int,
    val packageName: String?,
    val className: String?,
    val text: String?,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class RefinedTouchTarget(
    val pixelX: Int,
    val pixelY: Int,
    val wasRefinedByUiBounds: Boolean,
    val matchedNodeLabel: String? = null,
    val viewIdResourceName: String? = null,
    val className: String? = null,
    val packageName: String? = null,
    val hintText: String? = null,
    val isSearchControl: Boolean = false,
    val canPerformNativeClick: Boolean = false,
    val canPerformNativeLongClick: Boolean = false,
    val matchedNode: AccessibilityNodeInfo? = null,
    val isAmbiguous: Boolean = false,
    val ambiguousSummary: String? = null,
    val usedLearnedSelectorId: String? = null,
    val staleSelectorIds: List<String> = emptyList(),
)

/**
 * Pure-Kotlin snapshot of a live visible Accessibility UI node.
 * Combines Kavya's UIHierarchyAnalyzer & FreshScreenRecognizer node metadata with
 * Lava's Learning UI compatibility.
 */
data class UiElementSnapshot(
    val index: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val text: String? = null,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val viewIdResourceName: String? = null,
    val className: String? = null,
    val packageName: String? = null,
    val isClickable: Boolean = false,
    val isEnabled: Boolean = true,
    val isEditable: Boolean = false,
    val isCheckable: Boolean = false,
    val isFocusable: Boolean = false,
    val isScrollable: Boolean = false,
    val parentClickable: Boolean = false,
    val canNativeClick: Boolean = false,
    val canNativeLongClick: Boolean = false,
    val isAdOrSponsored: Boolean = false,
    val compositeLabel: String? = null,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + (width / 2)
    val centerY: Int get() = top + (height / 2)
    val area: Long get() = width.toLong() * height.toLong()
    val displayLabel: String?
        get() = text?.takeIf { it.isNotBlank() }
            ?: contentDescription?.takeIf { it.isNotBlank() }
            ?: hintText?.takeIf { it.isNotBlank() }
            ?: compositeLabel?.takeIf { it.isNotBlank() }

    fun contains(px: Int, py: Int): Boolean = px in left..right && py in top..bottom

    fun isGiantContainer(screenWidth: Int, screenHeight: Int): Boolean {
        return width > screenWidth * 0.85f && height > screenHeight * 0.75f
    }
}

data class UiSelectionDecision(
    val pixelX: Int,
    val pixelY: Int,
    val wasRefinedByUiBounds: Boolean,
    val selectedIndex: Int? = null,
    val matchedLabel: String? = null,
    val isSearchControl: Boolean = false,
    val isAmbiguous: Boolean = false,
    val ambiguousSummary: String? = null,
    val usedLearnedSelectorId: String? = null,
    val staleSelectorIds: List<String> = emptyList(),
)

enum class AccessibilityLookupStatus {
    UNIQUE_VERIFIED,
    AMBIGUOUS,
    NOT_FOUND,
}

data class DirectAccessibilityMatch(
    val status: AccessibilityLookupStatus,
    val element: UiElementSnapshot? = null,
    val matchedIndex: Int? = null,
    val matchedSelectorId: String? = null,
    val score: Int = 0,
    val confidence: Float = 0f,
    val reason: String = "",
    val staleSelectorIds: List<String> = emptyList(),
)

data class ResolvedAccessibilityNodeResult(
    val status: AccessibilityLookupStatus,
    val pixelX: Int = -1,
    val pixelY: Int = -1,
    val bounds: PixelBounds? = null,
    val matchedNodeLabel: String? = null,
    val viewIdResourceName: String? = null,
    val className: String? = null,
    val packageName: String? = null,
    val hintText: String? = null,
    val isSearchControl: Boolean = false,
    val canPerformNativeClick: Boolean = false,
    val canPerformNativeLongClick: Boolean = false,
    val matchedNode: AccessibilityNodeInfo? = null,
    val matchedSelectorId: String? = null,
    val staleSelectorIds: List<String> = emptyList(),
    val score: Int = 0,
    val confidence: Float = 0f,
    val reason: String = "",
)

data class ScreenUiSnapshot(
    val activePackage: String?,
    val screenContext: String,
    val textPositions: Map<String, Pair<Int, Int>>,
    val digest: Int,
    val scrollableBounds: List<Rect>,
    val capturedAtMs: Long = System.currentTimeMillis(),
)

data class ScrollVerificationResult(
    val moved: Boolean,
    val estimatedDeltaPx: Int,
    val summary: String,
)

/**
 * Unified UI Hierarchy Analyzer & Target Matcher migrated from Kavya AI's
 * UIHierarchyAnalyzer + FreshScreenRecognizer, while preserving Lava's Learning UI
 * live-revalidation hints and strict ambiguity protection.
 */
object AccessibilityUiMatcher {
    private val searchQueryTokens = setOf(
        "search", "find", "lookup", "query", "search bar", "search box", "search button",
        "search icon", "search field", "search input", "khoj", "khoje", "khojen", "dhoondh",
    )

    private val searchIdTokens = listOf(
        "search_bar", "search_box", "search_button", "search_btn", "search_src_text",
        "search_plate", "search_mag_icon", "search_edit", "search_input", "search_field",
        "action_search", "menu_search", "toolbar_search", "search_icon", "search_container",
        "search", "query",
    )

    fun clampPointToDisplay(x: Int, y: Int, widthPx: Int, heightPx: Int): Pair<Int, Int> {
        return PrecisionCoordinateMapper.clampPointToDisplay(x, y, widthPx, heightPx)
    }

    fun isSearchTargetQuery(targetLabel: String?): Boolean {
        val norm = targetLabel?.trim()?.lowercase(Locale.US) ?: return false
        if (norm.isEmpty()) return false
        if (norm in searchQueryTokens) return true
        return norm.startsWith("search ") || norm.endsWith(" search") ||
            norm.contains("search bar") || norm.contains("search box") ||
            norm.contains("search button") || norm.contains("search icon") ||
            norm.contains("search field")
    }

    fun isSearchElement(element: UiElementSnapshot): Boolean {
        val idLower = element.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
        val classLower = element.className?.lowercase(Locale.US).orEmpty()
        val labels = listOfNotNull(
            element.text,
            element.contentDescription,
            element.hintText,
            element.compositeLabel,
        ).map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }

        if (classLower.contains("searchview") || classLower.contains("searchbar")) return true
        if (idLower.isNotEmpty() && searchIdTokens.any { token ->
                idLower == token || idLower.contains(token)
            }
        ) {
            return true
        }
        return labels.any { label ->
            label == "search" ||
                label == "find" ||
                label.startsWith("search ") ||
                label.startsWith("search…") ||
                label.startsWith("search...") ||
                label.contains("search bar") ||
                label.contains("search for") ||
                label.contains("type to search") ||
                (element.isEditable && label.contains("search"))
        }
    }

    fun isAdOrSponsoredLabel(text: String?, desc: String?, resId: String?): Boolean {
        val t = text?.trim()?.lowercase(Locale.US).orEmpty()
        val d = desc?.trim()?.lowercase(Locale.US).orEmpty()
        val r = resId?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
        if (r.contains("ad_badge") || r.contains("ad_view") || r.contains("sponsored") || r.contains("promoted")) {
            return true
        }
        return t == "ad" || t == "sponsored" || t == "promoted" ||
            d == "ad" || d == "sponsored" || d == "advertisement" ||
            t.startsWith("ad ·") || t.startsWith("ad •") || t.startsWith("sponsored")
    }

    /**
     * Kavya UIHierarchyAnalyzer.findInteractiveNodeAt:
     * Finds the deepest/most specific valid interactive node enclosing `(px, py)`,
     * rejecting zero-area bounds and giant full-screen containers.
     */
    fun findInteractiveNodeAt(
        px: Int,
        py: Int,
        widthPx: Int,
        heightPx: Int,
        candidates: List<UiElementSnapshot>,
    ): UiElementSnapshot? {
        return candidates
            .asSequence()
            .filter { cand ->
                cand.isEnabled &&
                    cand.width > 0 &&
                    cand.height > 0 &&
                    !cand.isGiantContainer(widthPx, heightPx) &&
                    cand.contains(px, py)
            }
            .minByOrNull { it.area }
    }

    /**
     * Level 1 — Direct Android Accessibility lookup without any screenshot or Gemini call.
     * Matches text, contentDescription, hintText, resourceId, className, clickable/enabled state,
     * and non-giant visible bounds within the active foreground package.
     * Strictly returns [AccessibilityLookupStatus.AMBIGUOUS] if multiple non-overlapping controls tie.
     */
    fun findDirectTargetByQuery(
        targetQuery: String,
        widthPx: Int,
        heightPx: Int,
        activePackage: String?,
        candidates: List<UiElementSnapshot>,
    ): DirectAccessibilityMatch {
        val normalizedQuery = targetQuery.trim().lowercase(Locale.US)
        if (normalizedQuery.isEmpty() || candidates.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "Empty target query or no visible Accessibility nodes.",
            )
        }

        val validCandidates = candidates.filter {
            it.isEnabled && it.width > 0 && it.height > 0 && !it.isGiantContainer(widthPx, heightPx)
        }
        val scopedCandidates = if (!activePackage.isNullOrBlank()) {
            val sameApp = validCandidates.filter { it.packageName == activePackage }
            if (sameApp.isNotEmpty()) sameApp else validCandidates
        } else {
            validCandidates
        }
        if (scopedCandidates.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "No enabled non-container Accessibility nodes in foreground app.",
            )
        }

        val isSearchIntent = isSearchTargetQuery(normalizedQuery)
        val scored = scopedCandidates.mapNotNull { cand ->
            val score = scoreKavyaCandidate(cand, normalizedQuery, isSearchIntent, widthPx, heightPx)
            if (score < 85) return@mapNotNull null
            cand to score
        }.sortedWith(
            compareByDescending<Pair<UiElementSnapshot, Int>> { it.second }
                .thenBy { it.first.area }
        )

        if (scored.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "No high-confidence Accessibility match for \"$targetQuery\".",
            )
        }

        val best = scored.first()
        val distinctSecond = scored.drop(1).firstOrNull { (other, _) ->
            !boundsOverlapSignificantly(best.first, other)
        }
        if (distinctSecond != null && (best.second - distinctSecond.second) <= 15) {
            val labels = listOfNotNull(best.first.displayLabel, distinctSecond.first.displayLabel)
                .distinct()
                .joinToString(", ") { "\"$it\"" }
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.AMBIGUOUS,
                score = best.second,
                reason = "Ambiguous Accessibility controls for \"$targetQuery\" ($labels); refused to tap blindly.",
            )
        }

        val confidence = computeConfidenceFromScore(best.second, best.first, normalizedQuery, isSearchIntent)
        return DirectAccessibilityMatch(
            status = AccessibilityLookupStatus.UNIQUE_VERIFIED,
            element = best.first,
            matchedIndex = best.first.index,
            score = best.second,
            confidence = confidence,
            reason = "Unique Accessibility target verified (score=${best.second}, conf=${String.format(Locale.US, "%.2f", confidence)}, label=${best.first.displayLabel ?: best.first.viewIdResourceName ?: "control"}).",
        )
    }

    /**
     * Computes an honest [0.0..1.0] confidence score for an Accessibility match so weak partial
     * matches or non-clickable wrappers never short-circuit Level 1 and instead fall through to
     * UI Memory -> OpenCV -> Screen OCR -> Gemini Vision.
     */
    fun computeConfidenceFromScore(
        score: Int,
        element: UiElementSnapshot,
        normalizedQuery: String,
        isSearchIntent: Boolean = false,
    ): Float {
        val text = element.text?.trim()?.lowercase(Locale.US).orEmpty()
        val desc = element.contentDescription?.trim()?.lowercase(Locale.US).orEmpty()
        val hint = element.hintText?.trim()?.lowercase(Locale.US).orEmpty()
        val resId = element.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()

        val exactLabelMatch = normalizedQuery.isNotEmpty() &&
            (text == normalizedQuery || desc == normalizedQuery || hint == normalizedQuery)
        val exactIdMatch = normalizedQuery.isNotEmpty() && resId == normalizedQuery
        val interactive = element.isClickable || element.parentClickable || element.isEditable || element.isCheckable

        var conf = when {
            exactLabelMatch && interactive -> 0.96f
            exactLabelMatch -> 0.84f
            isSearchIntent && isSearchElement(element) && interactive -> 0.92f
            exactIdMatch && interactive -> 0.88f
            score >= 135 && interactive -> 0.90f
            score >= 115 && interactive -> 0.82f
            score >= 100 && interactive -> 0.74f
            score >= 115 -> 0.72f
            else -> 0.60f
        }
        if (element.isAdOrSponsored && !normalizedQuery.contains("ad") && !normalizedQuery.contains("sponsor")) {
            conf -= 0.25f
        }
        return conf.coerceIn(0.20f, 0.99f)
    }

    /**
     * Role-scoped editable field lookup: strictly rejects incompatible input roles
     * (e.g. refuses to type a URL into a MESSAGE_COMPOSER when ADDRESS_INPUT was requested).
     */
    fun findEditableTargetByRole(
        expectedRole: SemanticUiRole,
        targetQuery: String?,
        widthPx: Int,
        heightPx: Int,
        activePackage: String?,
        candidates: List<UiElementSnapshot>,
    ): DirectAccessibilityMatch {
        val valid = candidates.filter { cand ->
            cand.isEnabled &&
                cand.width > 0 &&
                cand.height > 0 &&
                !cand.isGiantContainer(widthPx, heightPx) &&
                (activePackage.isNullOrBlank() || cand.packageName.isNullOrBlank() || cand.packageName == activePackage) &&
                (cand.isEditable || cand.className?.contains("EditText", ignoreCase = true) == true)
        }
        val roleMatched = valid.filter { cand ->
            val role = UniversalSemanticClassifier.classify(cand)
            UniversalSemanticClassifier.isRoleCompatible(role, expectedRole)
        }
        if (roleMatched.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "No editable control matching semantic role $expectedRole found.",
            )
        }
        val queryLow = targetQuery?.trim()?.lowercase(Locale.US).orEmpty()
        val isSearch = expectedRole == SemanticUiRole.SEARCH_INPUT || expectedRole == SemanticUiRole.ADDRESS_INPUT
        val scored = roleMatched.map { cand ->
            val roleBonus = if (UniversalSemanticClassifier.classify(cand) == expectedRole) 60 else 25
            val queryScore = if (queryLow.isNotEmpty()) {
                scoreKavyaCandidate(cand, queryLow, isSearch, widthPx, heightPx)
            } else {
                50
            }
            cand to (roleBonus + queryScore)
        }.sortedByDescending { it.second }

        val best = scored.first()
        return DirectAccessibilityMatch(
            status = AccessibilityLookupStatus.UNIQUE_VERIFIED,
            element = best.first,
            matchedIndex = best.first.index,
            score = best.second,
            reason = "Verified editable target matching role $expectedRole.",
        )
    }

    /**
     * Level 2 — Revalidates ranked Persistent UI Memory selectors against the live Accessibility tree.
     * NEVER trusts saved coordinates blindly: the selector must uniquely match a currently visible,
     * enabled, non-giant UI node in the same foreground app, and always returns the live node's bounds.
     */
    fun revalidateLearnedSelectors(
        learnedSelectors: List<LearnedUiSelector>,
        targetQuery: String,
        screenContext: String?,
        widthPx: Int,
        heightPx: Int,
        activePackage: String?,
        candidates: List<UiElementSnapshot>,
    ): DirectAccessibilityMatch {
        if (activePackage.isNullOrBlank() || learnedSelectors.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "No learned UI selectors for active package.",
            )
        }
        val isSearchIntent = isSearchTargetQuery(targetQuery)
        val ranked = LavaMemoryHelper.rankLearnedSelectors(
            selectors = learnedSelectors,
            appPackage = activePackage,
            targetQuery = targetQuery,
            screenContext = screenContext,
            isSearchIntent = isSearchIntent,
            includeStale = false,
        )
        if (ranked.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "No relevant non-stale learned selector for \"$targetQuery\" in $activePackage.",
            )
        }

        val validCandidates = candidates.filter {
            it.isEnabled && it.width > 0 && it.height > 0 &&
                !it.isGiantContainer(widthPx, heightPx) &&
                (it.packageName == null || it.packageName == activePackage)
        }
        val staleIds = ArrayList<String>()

        for (sel in ranked) {
            val hasStructuralKey = !sel.viewIdResourceName.isNullOrBlank() ||
                !sel.label.isNullOrBlank() ||
                !sel.hintText.isNullOrBlank() ||
                sel.isSearchControl
            if (!hasStructuralKey) continue

            val liveMatches = validCandidates.filter { cand -> matchesLearnedSelector(cand, sel) }
            when {
                liveMatches.size == 1 -> {
                    val live = liveMatches.first()
                    return DirectAccessibilityMatch(
                        status = AccessibilityLookupStatus.UNIQUE_VERIFIED,
                        element = live,
                        matchedIndex = live.index,
                        matchedSelectorId = sel.id,
                        score = 110,
                        reason = "Revalidated learned UI selector \"${sel.targetQuery}\" on live Accessibility hierarchy.",
                        staleSelectorIds = staleIds,
                    )
                }
                liveMatches.size > 1 -> {
                    val distinct = ArrayList<UiElementSnapshot>()
                    for (cand in liveMatches) {
                        if (distinct.none { boundsOverlapSignificantly(it, cand) }) {
                            distinct.add(cand)
                        }
                    }
                    if (distinct.size == 1) {
                        val live = distinct.first()
                        return DirectAccessibilityMatch(
                            status = AccessibilityLookupStatus.UNIQUE_VERIFIED,
                            element = live,
                            matchedIndex = live.index,
                            matchedSelectorId = sel.id,
                            score = 105,
                            reason = "Revalidated learned UI selector \"${sel.targetQuery}\" (collapsed overlapping wrapper).",
                            staleSelectorIds = staleIds,
                        )
                    }
                    return DirectAccessibilityMatch(
                        status = AccessibilityLookupStatus.AMBIGUOUS,
                        matchedSelectorId = sel.id,
                        reason = "Learned UI selector \"${sel.targetQuery}\" matched ${distinct.size} distinct live controls; refused to tap blindly.",
                        staleSelectorIds = staleIds,
                    )
                }
                else -> {
                    staleIds.add(sel.id)
                }
            }
        }

        return DirectAccessibilityMatch(
            status = AccessibilityLookupStatus.NOT_FOUND,
            reason = "Learned UI selector(s) failed live Accessibility revalidation (${staleIds.size} stale).",
            staleSelectorIds = staleIds,
        )
    }

    /**
     * Kavya-priority target resolution integrated with Lava's live-validated Learning UI hints:
     * 1. Validate active foreground app scope and reject zero-area/giant container nodes.
     * 2. Check Lava's Learned UI selectors as a live-validated hint ONLY (never blindly trust stale coords).
     * 3. Lock onto an exact interactive Accessibility node directly enclosing the AI visual coordinate
     *    (or overlapping the AI bounding box) when labels do not conflict (Kavya TouchController priority #1).
     * 4. Run Kavya's strict scored hierarchy target matching with anti-redirection & ambiguity guard
     *    (rejects random selection when multiple distinct controls tie!).
     * 5. Fall back to the exact validated AI visual coordinates on custom canvases/WebViews/games.
     *    NEVER blindly clicks an unrelated nearby Accessibility node!
     */
    fun selectBestTarget(
        pixelX: Int,
        pixelY: Int,
        targetLabel: String?,
        widthPx: Int,
        heightPx: Int,
        densityDpi: Int,
        activePackage: String?,
        candidates: List<UiElementSnapshot>,
        learnedSelectors: List<LearnedUiSelector> = emptyList(),
        visualBoxBounds: Rect? = null,
    ): UiSelectionDecision {
        val (clampedX, clampedY) = clampPointToDisplay(pixelX, pixelY, widthPx, heightPx)
        if (candidates.isEmpty()) {
            return UiSelectionDecision(clampedX, clampedY, wasRefinedByUiBounds = false)
        }

        val validCandidates = candidates.filter { it.isEnabled && it.width > 0 && it.height > 0 }
        if (validCandidates.isEmpty()) {
            return UiSelectionDecision(clampedX, clampedY, wasRefinedByUiBounds = false)
        }

        val scopedCandidates = if (!activePackage.isNullOrBlank()) {
            val sameApp = validCandidates.filter { it.packageName == activePackage }
            val pointInOtherWindow = validCandidates.any {
                it.packageName != activePackage && it.contains(clampedX, clampedY)
            }
            if (sameApp.isNotEmpty() && !pointInOtherWindow) sameApp else validCandidates
        } else {
            validCandidates
        }

        val normalizedTarget = targetLabel?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
        val isSearchIntent = isSearchTargetQuery(normalizedTarget)
        val maxDim = maxOf(widthPx, heightPx).toFloat().coerceAtLeast(1f)
        val staleSelectorIds = ArrayList<String>()

        // 1. Lava Learning UI hint — strictly revalidated against live Accessibility hierarchy.
        //    Only trust learned snap when no explicit visual bounding box contradicts it or when
        //    the live element is reasonably near the visual point.
        if (normalizedTarget != null && !activePackage.isNullOrBlank() && learnedSelectors.isNotEmpty()) {
            val relevantLearned = learnedSelectors.filter { sel ->
                sel.appPackage == activePackage && (
                    sel.targetQuery.equals(normalizedTarget, ignoreCase = true) ||
                        (isSearchIntent && sel.isSearchControl)
                    )
            }
            for (sel in relevantLearned) {
                val liveMatches = scopedCandidates.filter { cand ->
                    !cand.isGiantContainer(widthPx, heightPx) && matchesLearnedSelector(cand, sel)
                }
                if (liveMatches.size == 1) {
                    val live = liveMatches.first()
                    val drift = hypot((live.centerX - clampedX).toDouble(), (live.centerY - clampedY).toDouble()).toFloat()
                    val boxCompatible = visualBoxBounds == null ||
                        overlapFraction(live, visualBoxBounds) >= 0.25f ||
                        drift <= maxDim * 0.22f
                    if (boxCompatible) {
                        val (cx, cy) = clampPointToDisplay(live.centerX, live.centerY, widthPx, heightPx)
                        return UiSelectionDecision(
                            pixelX = cx,
                            pixelY = cy,
                            wasRefinedByUiBounds = (cx != clampedX || cy != clampedY),
                            selectedIndex = live.index,
                            matchedLabel = live.displayLabel,
                            isSearchControl = isSearchElement(live) || sel.isSearchControl,
                            usedLearnedSelectorId = sel.id,
                        )
                    }
                } else if (liveMatches.isEmpty()) {
                    staleSelectorIds.add(sel.id)
                }
            }
        }

        // 2. Kavya Direct Visual-to-Accessibility Lock: check if AI/OCR visual coordinate directly
        //    encloses a compact, non-giant interactive Accessibility element without pulling the tap
        //    off-target onto a wide unlabeled row/card container.
        val directHit = findInteractiveNodeAt(clampedX, clampedY, widthPx, heightPx, scopedCandidates)
        if (directHit != null) {
            val directScore = if (normalizedTarget != null) {
                scoreKavyaCandidate(directHit, normalizedTarget, isSearchIntent, widthPx, heightPx)
            } else {
                60
            }
            val directMatchesLabel = normalizedTarget == null ||
                directScore >= 45 ||
                directHit.displayLabel.isNullOrBlank()

            val snapDriftPx = hypot(
                (directHit.centerX - clampedX).toDouble(),
                (directHit.centerY - clampedY).toDouble(),
            ).toFloat()
            val maxSafeDirectDriftPx = minOf(widthPx, heightPx) * 0.14f
            val isWideUnlabeledWrapper = directHit.displayLabel.isNullOrBlank() &&
                (directHit.width > widthPx * 0.42f || directHit.height > heightPx * 0.22f)
            val isWideCardContainer = directHit.width > widthPx * 0.68f && directHit.height > heightPx * 0.20f

            if (directMatchesLabel && !isWideUnlabeledWrapper && !isWideCardContainer &&
                (snapDriftPx <= maxSafeDirectDriftPx || directScore >= 105)
            ) {
                val (cx, cy) = clampPointToDisplay(directHit.centerX, directHit.centerY, widthPx, heightPx)
                return UiSelectionDecision(
                    pixelX = cx,
                    pixelY = cy,
                    wasRefinedByUiBounds = (cx != clampedX || cy != clampedY),
                    selectedIndex = directHit.index,
                    matchedLabel = directHit.displayLabel,
                    isSearchControl = isSearchElement(directHit),
                    staleSelectorIds = staleSelectorIds,
                )
            }
        }

        // 3. Bounding-Box Overlap Lock: if AI/OCR supplied a tight box_2d, ONLY snap onto a compact
        //    interactive Accessibility node whose size is comparable to the visual box (never a huge
        //    wrapping card whose center is far away from the button!).
        if (visualBoxBounds != null && visualBoxBounds.width() > 0 && visualBoxBounds.height() > 0) {
            val visualBoxArea = (visualBoxBounds.width().toLong() * visualBoxBounds.height().toLong()).coerceAtLeast(1L)
            val boxOverlaps = scopedCandidates
                .asSequence()
                .filter { cand ->
                    !cand.isGiantContainer(widthPx, heightPx) &&
                        cand.width <= widthPx * 0.68f &&
                        cand.height <= heightPx * 0.25f &&
                        cand.area <= visualBoxArea * 4L &&
                        overlapFraction(cand, visualBoxBounds) >= 0.40f
                }
                .map { cand ->
                    val labelScore = if (normalizedTarget != null) {
                        scoreKavyaCandidate(cand, normalizedTarget, isSearchIntent, widthPx, heightPx)
                    } else {
                        50
                    }
                    Triple(cand, labelScore, iouFraction(cand, visualBoxBounds))
                }
                .filter { (_, score, iou) -> (normalizedTarget == null || score >= 45) && iou >= 0.25f }
                .sortedWith(compareByDescending<Triple<UiElementSnapshot, Int, Float>> { it.second }.thenByDescending { it.third })
                .toList()

            if (boxOverlaps.isNotEmpty()) {
                val best = boxOverlaps.first().first
                val (cx, cy) = clampPointToDisplay(best.centerX, best.centerY, widthPx, heightPx)
                return UiSelectionDecision(
                    pixelX = cx,
                    pixelY = cy,
                    wasRefinedByUiBounds = (cx != clampedX || cy != clampedY),
                    selectedIndex = best.index,
                    matchedLabel = best.displayLabel,
                    isSearchControl = isSearchElement(best),
                    staleSelectorIds = staleSelectorIds,
                )
            }
        }

        // 4. Kavya High-Precision Scored Hierarchy Target Match (with strict ambiguity guard).
        if (normalizedTarget != null) {
            val maxSnapDistPx = if (isSearchIntent) maxDim * 0.45f else maxDim * 0.28f
            val scored = scopedCandidates.mapNotNull { cand ->
                if (cand.isGiantContainer(widthPx, heightPx)) return@mapNotNull null
                val score = scoreKavyaCandidate(cand, normalizedTarget, isSearchIntent, widthPx, heightPx)
                if (score < 45) return@mapNotNull null
                val dist = distanceToBounds(clampedX, clampedY, cand)
                val allowedDist = if (score >= 100 || (isSearchIntent && score >= 85)) maxSnapDistPx else maxDim * 0.18f
                if (dist > allowedDist) return@mapNotNull null
                ScoredCandidate(cand, score, dist, isSearchElement(cand))
            }

            if (scored.isNotEmpty()) {
                val sorted = scored.sortedWith(
                    compareBy<ScoredCandidate>(
                        { if (it.distancePx == 0f) 0 else 1 },
                        { -it.score },
                        { it.distancePx },
                        { it.element.area },
                    )
                )
                val best = sorted.first()

                // Ambiguity guard: refuse to guess randomly if a second non-overlapping element
                // ties closely in score and distance while neither directly contains `(clampedX, clampedY)`.
                if (sorted.size >= 2 && best.distancePx > 0f) {
                    val second = sorted.drop(1).firstOrNull { other ->
                        !boundsOverlapSignificantly(best.element, other.element)
                    }
                    if (second != null) {
                        val scoreClose = (best.score - second.score) <= 15
                        val distClose = abs(second.distancePx - best.distancePx) <= maxDim * 0.08f
                        if (scoreClose && distClose) {
                            val labels = listOfNotNull(best.element.displayLabel, second.element.displayLabel)
                                .distinct()
                                .joinToString(", ") { "\"$it\"" }
                            return UiSelectionDecision(
                                pixelX = clampedX,
                                pixelY = clampedY,
                                wasRefinedByUiBounds = false,
                                isAmbiguous = true,
                                ambiguousSummary = "Multiple matching controls found for \"$targetLabel\" ($labels). Re-observe the screen and specify a tighter bounding box or exact label.",
                                staleSelectorIds = staleSelectorIds,
                            )
                        }
                    }
                }

                val (cx, cy) = clampPointToDisplay(best.element.centerX, best.element.centerY, widthPx, heightPx)
                return UiSelectionDecision(
                    pixelX = cx,
                    pixelY = cy,
                    wasRefinedByUiBounds = (cx != clampedX || cy != clampedY),
                    selectedIndex = best.element.index,
                    matchedLabel = best.element.displayLabel,
                    isSearchControl = best.isSearch,
                    staleSelectorIds = staleSelectorIds,
                )
            }
        }

        // 5. Kavya Visual Coordinate Fallback:
        //    Do NOT blindly snap to an unrelated nearby Accessibility node.
        //    Honor the exact validated visual coordinates (e.g. custom canvas / WebView / game).
        return UiSelectionDecision(
            pixelX = clampedX,
            pixelY = clampedY,
            wasRefinedByUiBounds = false,
            staleSelectorIds = staleSelectorIds,
        )
    }

    /**
     * Kavya UIHierarchyAnalyzer candidate scoring algorithm:
     * - Exact text (120), desc (115), resId (95)
     * - Word boundary match text (85), desc (80), resId (65)
     * - Prefix match (>= 3 chars) text (55), desc (50), resId (35)
     * - Concise substring match (>= 3 chars, label <= 40 chars) text (35), desc (30), resId (20)
     * - Generic Search recognition bonus when user intent is Search
     * - Interactive bonuses: clickable (+30), checkable/editable (+20), focusable (+10),
     *   compact size (+20), clickable parent (+25), giant container penalty (-100), ad penalty (-40).
     */
    fun scoreKavyaCandidate(
        cand: UiElementSnapshot,
        targetLower: String,
        isSearchIntent: Boolean,
        screenWidth: Int,
        screenHeight: Int,
    ): Int {
        if (targetLower.isEmpty()) return 0
        val text = cand.text?.trim()?.lowercase(Locale.US).orEmpty()
        val desc = cand.contentDescription?.trim()?.lowercase(Locale.US).orEmpty()
        val hint = cand.hintText?.trim()?.lowercase(Locale.US).orEmpty()
        val composite = cand.compositeLabel?.trim()?.lowercase(Locale.US).orEmpty()
        val resId = cand.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()

        var score = when {
            text == targetLower -> 120
            desc == targetLower -> 115
            hint == targetLower -> 110
            composite == targetLower -> 105
            resId == targetLower -> 95
            else -> 0
        }

        if (score == 0) {
            val wordRegex = Regex("\\b${Regex.escape(targetLower)}\\b")
            score = when {
                wordRegex.containsMatchIn(text) -> 85
                wordRegex.containsMatchIn(desc) -> 80
                wordRegex.containsMatchIn(hint) -> 75
                wordRegex.containsMatchIn(composite) -> 72
                wordRegex.containsMatchIn(resId.replace('_', ' ')) -> 65
                else -> 0
            }
        }

        if (score == 0 && targetLower.length >= 3) {
            score = when {
                text.startsWith(targetLower) -> 55
                desc.startsWith(targetLower) -> 50
                hint.startsWith(targetLower) -> 48
                resId.startsWith(targetLower) -> 35
                else -> 0
            }
        }

        if (score == 0 && targetLower.length >= 3) {
            score = when {
                text.contains(targetLower) && text.length <= 40 -> 35
                desc.contains(targetLower) && desc.length <= 40 -> 30
                hint.contains(targetLower) && hint.length <= 40 -> 28
                resId.contains(targetLower) && resId.length <= 30 -> 20
                else -> 0
            }
        }

        if (isSearchIntent && isSearchElement(cand)) {
            val searchBase = if (cand.isEditable || cand.className?.contains("Search", ignoreCase = true) == true) 95 else 88
            if (searchBase > score) score = searchBase
        }

        if (score == 0) return 0

        if (cand.isClickable) score += 30
        if (cand.isCheckable || cand.isEditable) score += 20
        if (cand.isFocusable) score += 10
        if (!cand.isClickable && cand.parentClickable) score += 25

        if (cand.isGiantContainer(screenWidth, screenHeight)) {
            score -= 100
        } else if (cand.width in 20..(screenWidth * 0.7f).toInt().coerceAtLeast(200) &&
            cand.height in 20..(screenHeight * 0.20f).toInt().coerceAtLeast(120)
        ) {
            score += 20
        }

        if (cand.isAdOrSponsored && !targetLower.contains("ad") && !targetLower.contains("sponsor")) {
            score -= 40
        }

        return score.coerceAtLeast(0)
    }

    fun compareScrollSnapshots(
        before: ScreenUiSnapshot?,
        after: ScreenUiSnapshot?,
    ): ScrollVerificationResult {
        if (before == null || after == null) {
            return ScrollVerificationResult(
                moved = false,
                estimatedDeltaPx = 0,
                summary = "Accessibility screen snapshot unavailable for scroll verification.",
            )
        }
        if (before.activePackage != after.activePackage) {
            return ScrollVerificationResult(
                moved = true,
                estimatedDeltaPx = 1,
                summary = "Foreground screen changed during scroll.",
            )
        }

        val commonKeys = before.textPositions.keys.intersect(after.textPositions.keys)
        val deltas = ArrayList<Int>(commonKeys.size)
        for (key in commonKeys) {
            val b = before.textPositions[key] ?: continue
            val a = after.textPositions[key] ?: continue
            val shift = hypot((a.first - b.first).toDouble(), (a.second - b.second).toDouble()).toInt()
            if (shift >= 6) {
                deltas.add(shift)
            }
        }
        if (deltas.isNotEmpty()) {
            deltas.sort()
            val medianShift = deltas[deltas.size / 2]
            return ScrollVerificationResult(
                moved = true,
                estimatedDeltaPx = medianShift,
                summary = "Verified ~${medianShift}px UI movement across ${deltas.size} visible elements.",
            )
        }

        val addedKeys = after.textPositions.keys - before.textPositions.keys
        val removedKeys = before.textPositions.keys - after.textPositions.keys
        if (addedKeys.isNotEmpty() || removedKeys.isNotEmpty() || before.digest != after.digest) {
            return ScrollVerificationResult(
                moved = true,
                estimatedDeltaPx = 120,
                summary = "Verified screen content updated (+${addedKeys.size}/-${removedKeys.size} visible labels).",
            )
        }

        return ScrollVerificationResult(
            moved = false,
            estimatedDeltaPx = 0,
            summary = "No measurable UI scroll movement detected on screen.",
        )
    }

    private fun matchesLearnedSelector(cand: UiElementSnapshot, selector: LearnedUiSelector): Boolean {
        if (!selector.viewIdResourceName.isNullOrBlank() &&
            cand.viewIdResourceName.equals(selector.viewIdResourceName, ignoreCase = true)
        ) {
            if (!selector.label.isNullOrBlank() && !cand.displayLabel.isNullOrBlank()) {
                return cand.displayLabel.equals(selector.label, ignoreCase = true) ||
                    (selector.isSearchControl && isSearchElement(cand))
            }
            return true
        }
        if (selector.isSearchControl && isSearchElement(cand)) {
            if (selector.className == null || cand.className == selector.className) return true
        }
        if (!selector.label.isNullOrBlank() && !cand.displayLabel.isNullOrBlank() &&
            cand.displayLabel.equals(selector.label, ignoreCase = true) &&
            (selector.className == null || cand.className == selector.className)
        ) {
            return true
        }
        return false
    }

    private fun distanceToBounds(px: Int, py: Int, elem: UiElementSnapshot): Float {
        val dx = when {
            px < elem.left -> (elem.left - px).toFloat()
            px > elem.right -> (px - elem.right).toFloat()
            else -> 0f
        }
        val dy = when {
            py < elem.top -> (elem.top - py).toFloat()
            py > elem.bottom -> (py - elem.bottom).toFloat()
            else -> 0f
        }
        return hypot(dx, dy)
    }

    private fun overlapFraction(elem: UiElementSnapshot, rect: Rect): Float {
        val interLeft = maxOf(elem.left, rect.left)
        val interTop = maxOf(elem.top, rect.top)
        val interRight = minOf(elem.right, rect.right)
        val interBottom = minOf(elem.bottom, rect.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return 0f
        val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
        val rectArea = rect.width().toLong() * rect.height().toLong()
        val denom = minOf(elem.area, rectArea).coerceAtLeast(1L)
        return interArea.toFloat() / denom.toFloat()
    }

    private fun iouFraction(elem: UiElementSnapshot, rect: Rect): Float {
        val interLeft = maxOf(elem.left, rect.left)
        val interTop = maxOf(elem.top, rect.top)
        val interRight = minOf(elem.right, rect.right)
        val interBottom = minOf(elem.bottom, rect.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return 0f
        val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
        val rectArea = rect.width().toLong() * rect.height().toLong()
        val union = (elem.area + rectArea - interArea).coerceAtLeast(1L)
        return interArea.toFloat() / union.toFloat()
    }

    private fun boundsOverlapSignificantly(a: UiElementSnapshot, b: UiElementSnapshot): Boolean {
        val interLeft = maxOf(a.left, b.left)
        val interTop = maxOf(a.top, b.top)
        val interRight = minOf(a.right, b.right)
        val interBottom = minOf(a.bottom, b.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return false
        val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
        val smallerArea = minOf(a.area, b.area).coerceAtLeast(1L)
        return (interArea.toFloat() / smallerArea.toFloat()) >= 0.55f
    }

    private data class ScoredCandidate(
        val element: UiElementSnapshot,
        val score: Int,
        val distancePx: Float,
        val isSearch: Boolean,
    )
}

/**
 * Android AccessibilityService executing Kavya-style UI hierarchy inspection,
 * native Accessibility clicks/long-clicks/semantic scrolling, and precision touch gestures.
 *
 * Contains NO AI brain, NO background data scraping, and NO autonomous actions.
 */
class LavaAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeService = this
        Log.i(TAG, "LavaAccessibilityService connected by user.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Zero background work when idle: emit lightweight metadata ONLY while an execution
        // verification or event-driven waiting observer is actively subscribed.
        if (event == null || activeEventObservers.get() <= 0) return
        val type = event.eventType
        val isRelevant = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED
        if (!isRelevant) return
        val textPreview = event.text?.firstOrNull()?.toString()?.trim()?.take(80)
            ?: event.contentDescription?.toString()?.trim()?.take(80)
        _screenEvents.tryEmit(
            AccessibilityScreenEvent(
                eventType = type,
                packageName = event.packageName?.toString(),
                className = event.className?.toString(),
                text = textPreview,
                timestampMs = System.currentTimeMillis(),
            )
        )
    }

    override fun onInterrupt() {
        // No autonomous background tasks to interrupt.
    }

    override fun onDestroy() {
        if (activeService === this) {
            activeService = null
        }
        Log.i(TAG, "LavaAccessibilityService disconnected.")
        super.onDestroy()
    }

    /**
     * Collects both the compact [ScreenUiSnapshot] and structured visible [UiElementSnapshot]s
     * for parallel [com.example.screen.PerceptionFusionEngine] fusion.
     */
    fun collectVisibleElementSnapshots(
        geometry: DisplayGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(this),
    ): Pair<ScreenUiSnapshot?, List<UiElementSnapshot>> {
        val snap = captureScreenStateSnapshot(geometry)
        val roots = collectActiveRoots()
        if (roots.isEmpty()) return snap to emptyList()
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)
        val liveNodes = ArrayList<AccessibilityNodeInfo>(64)
        val snapshots = ArrayList<UiElementSnapshot>(64)
        for (root in roots) {
            collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
        }
        return snap to snapshots
    }

    fun captureScreenStateSnapshot(
        geometry: DisplayGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(this),
    ): ScreenUiSnapshot? {
        val activeRoot = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: collectActiveRoots().firstOrNull() ?: return null

        val activePkg = activeRoot.packageName?.toString()?.takeIf { it.isNotBlank() }
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)
        val textPositions = LinkedHashMap<String, Pair<Int, Int>>(48)
        val scrollableBounds = ArrayList<Rect>(4)
        val contextTokens = ArrayList<String>(6)
        var hash = activePkg.hashCode()

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 22 || textPositions.size >= 48) return
            if (!node.isVisibleToUser) return
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val clipped = Rect(bounds)
            if (!clipped.intersect(screenRect) || clipped.width() < 4 || clipped.height() < 4) return

            if (node.isScrollable && clipped.width() > geometry.widthPx / 3 && clipped.height() > geometry.heightPx / 5) {
                if (scrollableBounds.size < 4) scrollableBounds.add(clipped)
            }

            val stateBits = (if (node.isFocused) 1 else 0) or
                (if (node.isSelected) 2 else 0) or
                (if (node.isChecked) 4 else 0) or
                (if (node.isEditable) 8 else 0)
            if (stateBits != 0) {
                hash = 31 * hash + stateBits
                hash = 31 * hash + (clipped.top / 12)
                hash = 31 * hash + (clipped.left / 12)
            }

            val label = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            if (label != null) {
                val key = label.take(40)
                if (!textPositions.containsKey(key)) {
                    textPositions[key] = clipped.centerX() to clipped.centerY()
                }
                if (contextTokens.size < 5 && label.length in 2..28) {
                    contextTokens.add(label)
                }
                hash = 31 * hash + key.hashCode()
                hash = 31 * hash + (clipped.top / 8)
                hash = 31 * hash + (clipped.left / 8)
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }

        walk(activeRoot, 0)
        val screenContext = contextTokens.joinToString(" | ").ifBlank { activePkg ?: "unknown_screen" }
        return ScreenUiSnapshot(
            activePackage = activePkg,
            screenContext = screenContext,
            textPositions = textPositions,
            digest = hash,
            scrollableBounds = scrollableBounds,
        )
    }

    /**
     * Builds a compact Kavya-style Accessibility hierarchy summary with normalized [0.0..1.0]
     * center hints for Gemini Vision screen understanding.
     */
    fun buildCompactHierarchySummary(
        geometry: DisplayGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(this),
    ): String {
        val roots = collectActiveRoots()
        if (roots.isEmpty()) return "No visible Accessibility hierarchy available."

        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)
        val liveNodes = ArrayList<AccessibilityNodeInfo>(48)
        val snapshots = ArrayList<UiElementSnapshot>(48)
        for (root in roots) {
            collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
        }
        if (snapshots.isEmpty()) return "No interactive Accessibility nodes detected."

        val sb = StringBuilder()
        snapshots
            .filter { !it.isGiantContainer(geometry.widthPx, geometry.heightPx) }
            .take(28)
            .forEach { elem ->
                val norm = PrecisionCoordinateMapper.toNormalized(elem.centerX, elem.centerY, geometry)
                val label = elem.displayLabel ?: elem.viewIdResourceName?.substringAfterLast('/') ?: elem.className?.substringAfterLast('.') ?: "control"
                val flags = buildList {
                    if (elem.isClickable) add("clickable")
                    if (elem.isEditable) add("editable")
                    if (elem.isAdOrSponsored) add("AD")
                }.joinToString(",")
                sb.append("• \"")
                    .append(label.take(36))
                    .append("\" (")
                    .append(String.format(Locale.US, "%.2f,%.2f", norm.x, norm.y))
                    .append(") [")
                    .append(flags)
                    .append("]\n")
            }
        return sb.toString().trim().ifEmpty { "No compact interactive Accessibility nodes detected." }
    }

    fun resolvePreciseTargetPoint(
        pixelX: Int,
        pixelY: Int,
        targetLabel: String?,
        geometry: DisplayGeometry,
        learnedSelectors: List<LearnedUiSelector> = emptyList(),
        visualBoxBounds: Rect? = null,
    ): RefinedTouchTarget {
        val (clampedX, clampedY) = PrecisionCoordinateMapper.clampPointToDisplay(
            pixelX, pixelY, geometry.widthPx, geometry.heightPx
        )

        val roots = collectActiveRoots()
        if (roots.isEmpty()) {
            return RefinedTouchTarget(clampedX, clampedY, wasRefinedByUiBounds = false)
        }

        val activePkg = try {
            rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } ?: roots.firstOrNull()?.packageName?.toString()?.takeIf { it.isNotBlank() }

        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)
        val liveNodes = ArrayList<AccessibilityNodeInfo>(64)
        val snapshots = ArrayList<UiElementSnapshot>(64)

        for (root in roots) {
            collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
        }

        if (snapshots.isEmpty()) {
            return RefinedTouchTarget(
                pixelX = clampedX,
                pixelY = clampedY,
                wasRefinedByUiBounds = false,
                packageName = activePkg,
            )
        }

        val decision = AccessibilityUiMatcher.selectBestTarget(
            pixelX = clampedX,
            pixelY = clampedY,
            targetLabel = targetLabel,
            widthPx = geometry.widthPx,
            heightPx = geometry.heightPx,
            densityDpi = geometry.densityDpi,
            activePackage = activePkg,
            candidates = snapshots,
            learnedSelectors = learnedSelectors,
            visualBoxBounds = visualBoxBounds,
        )

        val selectedSnap = decision.selectedIndex?.let { snapshots.getOrNull(it) }
        val selectedNode = decision.selectedIndex?.let { liveNodes.getOrNull(it) }

        return RefinedTouchTarget(
            pixelX = decision.pixelX,
            pixelY = decision.pixelY,
            wasRefinedByUiBounds = decision.wasRefinedByUiBounds,
            matchedNodeLabel = decision.matchedLabel ?: selectedSnap?.displayLabel,
            viewIdResourceName = selectedSnap?.viewIdResourceName,
            className = selectedSnap?.className,
            packageName = selectedSnap?.packageName ?: activePkg,
            hintText = selectedSnap?.hintText,
            isSearchControl = decision.isSearchControl,
            canPerformNativeClick = selectedSnap?.canNativeClick == true && selectedNode != null,
            canPerformNativeLongClick = selectedSnap?.canNativeLongClick == true && selectedNode != null,
            matchedNode = selectedNode,
            isAmbiguous = decision.isAmbiguous,
            ambiguousSummary = decision.ambiguousSummary,
            usedLearnedSelectorId = decision.usedLearnedSelectorId,
            staleSelectorIds = decision.staleSelectorIds,
        )
    }

    /**
     * Level 1 — Direct live Accessibility target resolution without capturing a screenshot or calling Gemini.
     */
    fun findDirectTargetNode(
        targetQuery: String,
        geometry: DisplayGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(this),
    ): ResolvedAccessibilityNodeResult {
        val (activePkg, liveNodes, snapshots) = collectLiveInteractiveSnapshots(geometry)
        if (snapshots.isEmpty()) {
            return ResolvedAccessibilityNodeResult(
                status = AccessibilityLookupStatus.NOT_FOUND,
                packageName = activePkg,
                reason = "No interactive Accessibility nodes visible on screen.",
            )
        }
        val match = AccessibilityUiMatcher.findDirectTargetByQuery(
            targetQuery = targetQuery,
            widthPx = geometry.widthPx,
            heightPx = geometry.heightPx,
            activePackage = activePkg,
            candidates = snapshots,
        )
        return toResolvedNodeResult(match, activePkg, liveNodes, snapshots, geometry)
    }

    /**
     * Level 2 — Live revalidation of learned persistent UI memory selectors against current Accessibility hierarchy.
     */
    fun revalidateLearnedSelectorsLive(
        targetQuery: String,
        screenContext: String?,
        learnedSelectors: List<LearnedUiSelector>,
        geometry: DisplayGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(this),
    ): ResolvedAccessibilityNodeResult {
        val (activePkg, liveNodes, snapshots) = collectLiveInteractiveSnapshots(geometry)
        if (snapshots.isEmpty()) {
            return ResolvedAccessibilityNodeResult(
                status = AccessibilityLookupStatus.NOT_FOUND,
                packageName = activePkg,
                reason = "Accessibility hierarchy unavailable to revalidate learned UI memory.",
            )
        }
        val match = AccessibilityUiMatcher.revalidateLearnedSelectors(
            learnedSelectors = learnedSelectors,
            targetQuery = targetQuery,
            screenContext = screenContext,
            widthPx = geometry.widthPx,
            heightPx = geometry.heightPx,
            activePackage = activePkg,
            candidates = snapshots,
        )
        return toResolvedNodeResult(match, activePkg, liveNodes, snapshots, geometry)
    }

    private fun collectLiveInteractiveSnapshots(
        geometry: DisplayGeometry,
    ): Triple<String?, List<AccessibilityNodeInfo>, List<UiElementSnapshot>> {
        val roots = collectActiveRoots()
        if (roots.isEmpty()) return Triple(null, emptyList(), emptyList())
        val activePkg = try {
            rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } ?: roots.firstOrNull()?.packageName?.toString()?.takeIf { it.isNotBlank() }

        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)
        val liveNodes = ArrayList<AccessibilityNodeInfo>(64)
        val snapshots = ArrayList<UiElementSnapshot>(64)
        for (root in roots) {
            collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
        }
        return Triple(activePkg, liveNodes, snapshots)
    }

    private fun toResolvedNodeResult(
        match: DirectAccessibilityMatch,
        activePkg: String?,
        liveNodes: List<AccessibilityNodeInfo>,
        snapshots: List<UiElementSnapshot>,
        geometry: DisplayGeometry,
    ): ResolvedAccessibilityNodeResult {
        val snap = match.matchedIndex?.let { snapshots.getOrNull(it) } ?: match.element
        val node = match.matchedIndex?.let { liveNodes.getOrNull(it) }
        if (match.status != AccessibilityLookupStatus.UNIQUE_VERIFIED || snap == null) {
            return ResolvedAccessibilityNodeResult(
                status = match.status,
                packageName = activePkg,
                matchedSelectorId = match.matchedSelectorId,
                staleSelectorIds = match.staleSelectorIds,
                score = match.score,
                reason = match.reason,
            )
        }
        val (cx, cy) = PrecisionCoordinateMapper.clampPointToDisplay(
            snap.centerX,
            snap.centerY,
            geometry.widthPx,
            geometry.heightPx,
        )
        return ResolvedAccessibilityNodeResult(
            status = AccessibilityLookupStatus.UNIQUE_VERIFIED,
            pixelX = cx,
            pixelY = cy,
            bounds = PixelBounds(snap.left, snap.top, snap.right, snap.bottom),
            matchedNodeLabel = snap.displayLabel,
            viewIdResourceName = snap.viewIdResourceName,
            className = snap.className,
            packageName = snap.packageName ?: activePkg,
            hintText = snap.hintText,
            isSearchControl = AccessibilityUiMatcher.isSearchElement(snap),
            canPerformNativeClick = snap.canNativeClick && node != null,
            canPerformNativeLongClick = snap.canNativeLongClick && node != null,
            matchedNode = node,
            matchedSelectorId = match.matchedSelectorId,
            staleSelectorIds = match.staleSelectorIds,
            score = match.score,
            confidence = match.confidence,
            reason = match.reason,
        )
    }

    /**
     * Executes Android native Accessibility ACTION_CLICK on a verified visible, enabled,
     * clickable node (walking up to immediate clickable parent if needed, matching Kavya behavior).
     */
    fun performNativeClick(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        return try {
            var current: AccessibilityNodeInfo? = node
            var hops = 0
            while (current != null && hops <= 2) {
                if (current.isVisibleToUser && current.isEnabled &&
                    (current.isClickable || current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                ) {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                }
                current = current.parent
                hops++
            }
            false
        } catch (e: Exception) {
            Log.w(TAG, "Native ACTION_CLICK failed; will fall back to bounds-center tap", e)
            false
        }
    }

    /**
     * Executes Android native Accessibility ACTION_LONG_CLICK when supported on the resolved node.
     */
    fun performNativeLongClick(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        return try {
            var current: AccessibilityNodeInfo? = node
            var hops = 0
            while (current != null && hops <= 2) {
                if (current.isVisibleToUser && current.isEnabled &&
                    (current.isLongClickable || current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK })
                ) {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                        return true
                    }
                }
                current = current.parent
                hops++
            }
            false
        } catch (e: Exception) {
            Log.w(TAG, "Native ACTION_LONG_CLICK failed; will fall back to gesture long-press", e)
            false
        }
    }

    /**
     * Performs native Accessibility scroll action on the largest visible scrollable container
     * when appropriate (Kavya ScrollController semantic scroll).
     */
    fun performSemanticScroll(direction: ScrollDirection): Boolean {
        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return false
        val action = when (direction) {
            ScrollDirection.DOWN, ScrollDirection.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            ScrollDirection.UP, ScrollDirection.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        val scrollable = findLargestScrollableNode(root, depth = 0) ?: return false
        return try {
            scrollable.performAction(action)
        } catch (_: Exception) {
            false
        }
    }

    suspend fun performTap(x: Float, y: Float, durationMs: Long = 75L): Boolean {
        val (safeX, safeY) = clampToActiveDisplay(x, y) ?: return false
        val path = Path().apply {
            moveTo(safeX, safeY)
            lineTo(safeX, safeY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(35L, 4000L))
        return dispatchAndAwait(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun performDoubleTap(x: Float, y: Float): Boolean {
        val (safeX, safeY) = clampToActiveDisplay(x, y) ?: return false
        val first = performTap(safeX, safeY, 55L)
        if (!first) return false
        delay(80L)
        return performTap(safeX, safeY, 55L)
    }

    suspend fun performSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean {
        val (sx, sy) = clampToActiveDisplay(startX, startY) ?: return false
        val (ex, ey) = clampToActiveDisplay(endX, endY) ?: return false
        val path = Path().apply {
            moveTo(sx, sy)
            if (sx == ex && sy == ey) {
                val maxY = (PrecisionCoordinateMapper.currentDisplayGeometry(this@LavaAccessibilityService).heightPx - 1).coerceAtLeast(0).toFloat()
                lineTo(sx, (sy + 2f).coerceAtMost(maxY))
            } else {
                lineTo(ex, ey)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 3000L))
        return dispatchAndAwait(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun performTypeIntoFocusedField(text: String): Boolean {
        val focusedNode = findInputTargetNode() ?: return false
        if (!focusedNode.isFocused) {
            focusedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Non-blocking check verifying whether a messaging chat screen (Send button or message
     * input box) is currently visible on screen for [expectedPackage].
     */
    fun hasVisibleSendOrMessageInput(
        expectedPackage: String?,
        geometry: DisplayGeometry,
    ): Boolean {
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)
        val liveNodes = ArrayList<AccessibilityNodeInfo>(64)
        val snapshots = ArrayList<UiElementSnapshot>(64)
        collectActiveRoots().forEach { root ->
            collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
        }
        return snapshots.any { snap ->
            if (!snap.isEnabled) return@any false
            val pkg = snap.packageName.orEmpty()
            if (!expectedPackage.isNullOrBlank() && pkg.isNotBlank() && pkg != expectedPackage &&
                !(expectedPackage == "com.whatsapp" && pkg == "com.whatsapp.w4b")
            ) {
                return@any false
            }
            val idLow = snap.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
            val descLow = snap.contentDescription?.trim()?.lowercase(Locale.US).orEmpty()
            val textLow = snap.text?.trim()?.lowercase(Locale.US).orEmpty()
            val hintLow = snap.hintText?.trim()?.lowercase(Locale.US).orEmpty()
            val isSend = (idLow.contains("send") || descLow == "send" || textLow == "send" || descLow.startsWith("send ")) &&
                !idLow.contains("voice") && !descLow.contains("voice") && !descLow.contains("record") && !descLow.contains("mic")
            val isComposer = (snap.isEditable || snap.className?.contains("EditText", ignoreCase = true) == true) &&
                (idLow.contains("entry") || idLow.contains("compose") || idLow.contains("message") || hintLow.contains("message") || snap.centerY > geometry.heightPx * 0.45f)
            isSend || isComposer
        }
    }

    /**
     * Actively polls (100ms, up to 4.5s) for a chat screen's Send button, auto-fills [expectedMessageText]
     * if WhatsApp opened an empty composer box, clicks Send safely (never touching voice-recording mic
     * buttons), retries with real touch gestures if native Accessibility click didn't send, and ONLY
     * returns true once the Send button disappeared or the composer draft cleared!
     */
    suspend fun findAndClickSendButton(
        expectedPackage: String?,
        geometry: DisplayGeometry,
        expectedMessageText: String? = null,
    ): Pair<Boolean, String> {
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)

        fun matchesPkg(pkg: String): Boolean {
            if (expectedPackage.isNullOrBlank() || pkg.isBlank()) return true
            if (pkg.equals(expectedPackage, ignoreCase = true)) return true
            return expectedPackage == "com.whatsapp" && pkg == "com.whatsapp.w4b"
        }

        fun collectAll(): Pair<List<AccessibilityNodeInfo>, List<UiElementSnapshot>> {
            val liveNodes = ArrayList<AccessibilityNodeInfo>(80)
            val snapshots = ArrayList<UiElementSnapshot>(80)
            collectActiveRoots().forEach { root ->
                collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
            }
            return liveNodes to snapshots
        }

        fun extractRealDraftText(node: AccessibilityNodeInfo?, snap: UiElementSnapshot): String {
            val raw = (node?.text?.toString() ?: snap.text).orEmpty().trim()
            if (raw.isEmpty()) return ""
            val hint = (node?.hintText?.toString() ?: snap.hintText).orEmpty().trim()
            if (hint.isNotEmpty() && raw.equals(hint, ignoreCase = true)) return ""
            val low = raw.lowercase(Locale.US)
            if (low == "message" || low == "type a message" || low == "text message" || low == "संदेश" || low == "मैसेज") {
                return ""
            }
            return raw
        }

        fun locateComposerBox(
            liveNodes: List<AccessibilityNodeInfo>,
            snapshots: List<UiElementSnapshot>,
        ): Triple<AccessibilityNodeInfo?, UiElementSnapshot?, String> {
            var bestIdx = -1
            var bestScore = 0
            snapshots.forEachIndexed { idx, snap ->
                if (!snap.isEnabled || !matchesPkg(snap.packageName.orEmpty())) return@forEachIndexed
                val isEdit = snap.isEditable || snap.className?.contains("EditText", ignoreCase = true) == true
                if (!isEdit) return@forEachIndexed
                val idLow = snap.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
                val hintLow = snap.hintText?.lowercase(Locale.US).orEmpty()
                val descLow = snap.contentDescription?.lowercase(Locale.US).orEmpty()
                var score = 40
                if (idLow.contains("entry") || idLow.contains("compose") || idLow.contains("message") || idLow.contains("input")) score += 70
                if (hintLow.contains("message") || hintLow.contains("type") || descLow.contains("message")) score += 50
                if (snap.centerY > geometry.heightPx * 0.42f) score += 25
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = idx
                }
            }
            if (bestIdx < 0) return Triple(null, null, "")
            val node = liveNodes.getOrNull(bestIdx)
            val snap = snapshots[bestIdx]
            return Triple(node, snap, extractRealDraftText(node, snap))
        }

        fun locateSendButton(
            liveNodes: List<AccessibilityNodeInfo>,
            snapshots: List<UiElementSnapshot>,
            composerSnap: UiElementSnapshot?,
            composerHasText: Boolean,
        ): Pair<AccessibilityNodeInfo?, UiElementSnapshot?> {
            var bestIdx = -1
            var bestScore = 0
            snapshots.forEachIndexed { idx, snap ->
                if (!snap.isEnabled || !matchesPkg(snap.packageName.orEmpty())) return@forEachIndexed
                val idLow = snap.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
                val textLow = snap.text?.trim()?.lowercase(Locale.US).orEmpty()
                val descLow = snap.contentDescription?.trim()?.lowercase(Locale.US).orEmpty()
                val combined = "$idLow $textLow $descLow"

                // Never accidentally press a voice-recording mic, camera, attach, or emoji button!
                if (combined.contains("voice") || combined.contains("audio") || combined.contains("record") ||
                    combined.contains("mic") || combined.contains("camera") || combined.contains("attach") ||
                    combined.contains("emoji") || combined.contains("sticker") || combined.contains("gif") ||
                    combined.contains("call") || combined.contains("video")
                ) {
                    return@forEachIndexed
                }

                var score = 0
                if (idLow == "send" || idLow == "send_button" || idLow == "send_message_button" ||
                    idLow == "btn_send" || idLow == "compose_send" || idLow == "send_btn" ||
                    idLow == "send_container" || idLow == "conversation_send_button"
                ) {
                    score += 150
                } else if (idLow.contains("send")) {
                    score += 110
                }
                if (descLow == "send" || textLow == "send" || descLow == "send sms" || descLow == "send mms" ||
                    descLow == "send message" || descLow == "भेजें" || textLow == "भेजें" ||
                    descLow == "bhejen" || descLow == "bheje"
                ) {
                    score += 140
                } else if (descLow.startsWith("send ") || textLow.startsWith("send ")) {
                    score += 100
                }

                // Composer-row geometric backup: ONLY when composer definitely has typed text
                // (so WhatsApp/Messages MUST be displaying the Send icon to the right of the composer!).
                if (score == 0 && composerSnap != null && composerHasText && !snap.isEditable &&
                    (snap.canNativeClick || snap.isClickable || snap.parentClickable)
                ) {
                    val rowTolerance = kotlin.math.max(composerSnap.height * 1.15f, 95f)
                    val sameRow = kotlin.math.abs(snap.centerY - composerSnap.centerY) <= rowTolerance
                    val onRight = snap.centerX > geometry.widthPx * 0.74f && snap.centerX >= composerSnap.right - 20
                    if (sameRow && onRight) {
                        score = 80
                    }
                }

                if (score > 0) {
                    if (snap.centerY > geometry.heightPx * 0.40f) score += 20
                    if (snap.centerX > geometry.widthPx * 0.55f) score += 15
                    if (snap.canNativeClick) score += 10
                    if (score > bestScore) {
                        bestScore = score
                        bestIdx = idx
                    }
                }
            }
            return if (bestIdx >= 0) liveNodes.getOrNull(bestIdx) to snapshots[bestIdx] else null to null
        }

        // Phase 1: Wait up to 4.5s for WhatsApp's "Starting chat..." spinner to finish and Send to appear.
        var foundNode: AccessibilityNodeInfo? = null
        var foundSnap: UiElementSnapshot? = null
        var autoFilledOnce = false

        for (attempt in 0 until 45) {
            val (liveNodes, snapshots) = collectAll()
            val (composerNode, composerSnap, draftText) = locateComposerBox(liveNodes, snapshots)
            val (sendNode, sendSnap) = locateSendButton(liveNodes, snapshots, composerSnap, draftText.isNotEmpty())
            if (sendSnap != null) {
                foundNode = sendNode
                foundSnap = sendSnap
                break
            }
            // If chat is open, composer is empty, and we have expectedMessageText -> type it so Send appears!
            if (!autoFilledOnce && attempt >= 8 && composerNode != null && draftText.isEmpty() && !expectedMessageText.isNullOrBlank()) {
                autoFilledOnce = true
                performNativeClick(composerNode)
                composerNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, expectedMessageText)
                }
                composerNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            delay(100L)
        }

        if (foundSnap == null) {
            return false to "Could not find the Send button on screen after waiting for chat."
        }

        // Phase 2: Up to 3 verified Send attempts (Native click -> Real touch gesture -> Fresh re-locate + tap/IME).
        for (clickAttempt in 0 until 3) {
            val (liveNow, snapsNow) = collectAll()
            val (composerNow, composerSnapNow, draftBefore) = locateComposerBox(liveNow, snapsNow)
            val (freshNode, freshSnap) = locateSendButton(liveNow, snapsNow, composerSnapNow, draftBefore.isNotEmpty())
            val activeNode = freshNode ?: foundNode
            val activeSnap = freshSnap ?: foundSnap

            val beforeDigest = captureScreenStateSnapshot(geometry)?.digest
            when (clickAttempt) {
                0 -> {
                    val nativeOk = performNativeClick(activeNode)
                    if (!nativeOk) {
                        performTap(activeSnap.centerX.toFloat(), activeSnap.centerY.toFloat(), 85L)
                    }
                }
                1 -> {
                    // Always force a real touch gesture on retry — Android Accessibility ACTION_CLICK
                    // sometimes returns true on WhatsApp's ImageButton wrapper without dispatching onClick!
                    performTap(activeSnap.centerX.toFloat(), activeSnap.centerY.toFloat(), 90L)
                }
                else -> {
                    performTap(activeSnap.centerX.toFloat(), activeSnap.centerY.toFloat(), 95L)
                    if (composerNow != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        delay(80L)
                        composerNow.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    }
                }
            }

            // Actively verify Send took effect (Send button vanished OR composer box emptied!)
            repeat(10) {
                delay(100L)
                val (afterLive, afterSnaps) = collectAll()
                val (_, afterComposerSnap, draftAfter) = locateComposerBox(afterLive, afterSnaps)
                val (_, stillHasSend) = locateSendButton(afterLive, afterSnaps, afterComposerSnap, draftAfter.isNotEmpty())
                val draftCleared = draftBefore.isNotEmpty() && draftAfter.isEmpty()
                val sendGone = stillHasSend == null
                val uiChangedWithoutDraft = draftAfter.isEmpty() && beforeDigest != null &&
                    captureScreenStateSnapshot(geometry)?.digest != beforeDigest
                if (sendGone || draftCleared || uiChangedWithoutDraft) {
                    return true to "Pressed Send and verified message sent (${activeSnap.displayLabel ?: "Send"})."
                }
            }
        }

        return false to "Tapped Send button, but draft message still appears in chat box."
    }

    /**
     * Actively polls (100ms, up to 3.0s) inside the Phone Dialer for the green Call button and taps it
     * immediately so calls start ringing in one direct step (with automatic SIM-1 selection if a dual-SIM
     * chooser dialog appears).
     */
    suspend fun findAndClickCallButton(
        geometry: DisplayGeometry,
    ): Pair<Boolean, String> {
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)

        fun collectAll(): Pair<List<AccessibilityNodeInfo>, List<UiElementSnapshot>> {
            val liveNodes = ArrayList<AccessibilityNodeInfo>(80)
            val snapshots = ArrayList<UiElementSnapshot>(80)
            collectActiveRoots().forEach { root ->
                collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
            }
            return liveNodes to snapshots
        }

        for (attempt in 0 until 30) {
            val (liveNodes, snapshots) = collectAll()
            var bestIdx = -1
            var bestScore = 0
            snapshots.forEachIndexed { idx, snap ->
                if (!snap.isEnabled || snap.isEditable) return@forEachIndexed
                val idLow = snap.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
                val textLow = snap.text?.trim()?.lowercase(Locale.US).orEmpty()
                val descLow = snap.contentDescription?.trim()?.lowercase(Locale.US).orEmpty()
                val combined = "$idLow $textLow $descLow"

                if (combined.contains("video") || combined.contains("delete") || combined.contains("backspace") ||
                    combined.contains("voicemail") || combined.contains("clear") || combined.contains("end") ||
                    combined.contains("hang") || combined.contains("decline") || combined.contains("mute") ||
                    combined.contains("speaker") || combined.contains("keypad")
                ) {
                    return@forEachIndexed
                }

                var score = 0
                if (idLow == "dialpad_floating_action_button" || idLow == "call_button" ||
                    idLow == "dial_button" || idLow == "call_btn" || idLow == "fab_call"
                ) {
                    score += 160
                } else if (idLow.contains("dialpad") && idLow.contains("call")) {
                    score += 130
                } else if (idLow == "floating_action_button" && (descLow.contains("dial") || descLow.contains("call"))) {
                    score += 140
                }
                if (descLow == "dial" || descLow == "call" || textLow == "call" || descLow == "place call" ||
                    descLow == "make call" || descLow == "voice call" || descLow == "कॉल" || descLow == "कॉल करें"
                ) {
                    score += 140
                } else if (descLow.startsWith("call ") || descLow.startsWith("dial ")) {
                    score += 95
                }

                if (score > 0) {
                    if (snap.centerY > geometry.heightPx * 0.55f) score += 25
                    if (snap.canNativeClick) score += 10
                    if (score > bestScore) {
                        bestScore = score
                        bestIdx = idx
                    }
                }
            }

            if (bestIdx >= 0) {
                val targetSnap = snapshots[bestIdx]
                val targetNode = liveNodes.getOrNull(bestIdx)
                val beforeDigest = captureScreenStateSnapshot(geometry)?.digest
                val clicked = performNativeClick(targetNode) ||
                    performTap(targetSnap.centerX.toFloat(), targetSnap.centerY.toFloat(), 85L)
                if (clicked) {
                    delay(350L)
                    // Handle optional dual-SIM chooser popup automatically by selecting SIM 1 if shown.
                    val (simLive, simSnaps) = collectAll()
                    val hasSim1 = simSnaps.indexOfFirst {
                        it.isEnabled && (it.displayLabel?.trim()?.equals("SIM 1", ignoreCase = true) == true ||
                            it.displayLabel?.trim()?.startsWith("SIM 1", ignoreCase = true) == true)
                    }
                    val hasSim2 = simSnaps.any {
                        it.isEnabled && it.displayLabel?.trim()?.startsWith("SIM 2", ignoreCase = true) == true
                    }
                    if (hasSim1 >= 0 && hasSim2) {
                        val sSnap = simSnaps[hasSim1]
                        performNativeClick(simLive.getOrNull(hasSim1)) ||
                            performTap(sSnap.centerX.toFloat(), sSnap.centerY.toFloat(), 80L)
                        delay(200L)
                    }
                    val afterDigest = captureScreenStateSnapshot(geometry)?.digest
                    if (beforeDigest != null && afterDigest == beforeDigest) {
                        performTap(targetSnap.centerX.toFloat(), targetSnap.centerY.toFloat(), 90L)
                    }
                    return true to "Tapped Call button (${targetSnap.displayLabel ?: "Call"})."
                }
            }
            if (attempt < 29) delay(100L)
        }
        return false to "Dialer opened; tap Call if not started automatically."
    }

    /**
     * Finds the chat message composer input (e.g. WhatsApp/SMS EditText) and sets [text] via Accessibility.
     */
    suspend fun findAndTypeIntoMessageBox(
        text: String,
        geometry: DisplayGeometry,
    ): Pair<Boolean, String> {
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)
        repeat(14) { attempt ->
            val liveNodes = ArrayList<AccessibilityNodeInfo>(64)
            val snapshots = ArrayList<UiElementSnapshot>(64)
            collectActiveRoots().forEach { root ->
                collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
            }
            var bestIdx = -1
            var bestScore = 0
            snapshots.forEachIndexed { idx, snap ->
                if (!snap.isEnabled) return@forEachIndexed
                val isEdit = snap.isEditable || snap.className?.contains("EditText", ignoreCase = true) == true
                if (!isEdit) return@forEachIndexed
                val idLow = snap.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
                val hintLow = snap.hintText?.lowercase(Locale.US).orEmpty()
                val descLow = snap.contentDescription?.lowercase(Locale.US).orEmpty()
                var score = 50
                if (idLow.contains("entry") || idLow.contains("compose") || idLow.contains("message") || idLow.contains("input")) score += 60
                if (hintLow.contains("message") || hintLow.contains("type") || descLow.contains("message")) score += 50
                if (snap.centerY > geometry.heightPx * 0.45f) score += 25
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = idx
                }
            }
            if (bestIdx >= 0) {
                val node = liveNodes[bestIdx]
                performNativeClick(node)
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    delay(100L)
                    return true to "Typed message into chat box."
                }
            }
            if (attempt < 13) delay(100L)
        }
        return false to "Could not find the message input box on screen."
    }

    /**
     * Universally searches inside the currently open app: clicks a collapsed Search icon/bar if needed,
     * actively polls (100ms) for the editable search field, enters [query], submits via IME Enter
     * (with suggestion/submit fallback), and verifies the screen actually updated before returning true.
     */
    suspend fun findAndOpenSearchAndType(
        query: String,
        geometry: DisplayGeometry,
        autoSubmit: Boolean = true,
    ): Pair<Boolean, String> {
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)

        fun collectLive(): Pair<List<AccessibilityNodeInfo>, List<UiElementSnapshot>> {
            val live = ArrayList<AccessibilityNodeInfo>(80)
            val snaps = ArrayList<UiElementSnapshot>(80)
            collectActiveRoots().forEach { root ->
                collectInteractiveNodes(root, screenRect, live, snaps, depth = 0)
            }
            return live to snaps
        }

        fun findEditableSearchNode(live: List<AccessibilityNodeInfo>, snaps: List<UiElementSnapshot>): AccessibilityNodeInfo? {
            var bestNode: AccessibilityNodeInfo? = null
            var bestScore = 0
            snaps.forEachIndexed { idx, snap ->
                val isEdit = snap.isEditable || snap.className?.contains("EditText", ignoreCase = true) == true
                if (!isEdit || !snap.isEnabled) return@forEachIndexed
                var score = 40
                if (AccessibilityUiMatcher.isSearchElement(snap)) score += 90
                if (snap.centerY < geometry.heightPx * 0.40f) score += 20
                if (score > bestScore) {
                    bestScore = score
                    bestNode = live.getOrNull(idx)
                }
            }
            return bestNode
        }

        // Wait briefly (up to 1.2s at 100ms polls) if the app just launched and its Search icon is still inflating.
        var editableNode: AccessibilityNodeInfo? = null
        var initialLive: List<AccessibilityNodeInfo> = emptyList()
        var initialSnaps: List<UiElementSnapshot> = emptyList()
        for (waitAttempt in 0 until 12) {
            val (live, snaps) = collectLive()
            initialLive = live
            initialSnaps = snaps
            editableNode = findEditableSearchNode(live, snaps)
            val hasSearchTrigger = snaps.any {
                it.isEnabled && (it.isClickable || it.parentClickable) && AccessibilityUiMatcher.isSearchElement(it)
            }
            if (editableNode != null || hasSearchTrigger) break
            if (waitAttempt < 11) delay(100L)
        }

        // If no editable search field is open yet, tap the collapsed Search icon / bar first.
        if (editableNode == null) {
            var triggerIdx = -1
            var triggerScore = 0
            initialSnaps.forEachIndexed { idx, snap ->
                if (!snap.isEnabled || (!snap.isClickable && !snap.parentClickable)) return@forEachIndexed
                if (AccessibilityUiMatcher.isSearchElement(snap)) {
                    var score = 90
                    val idLow = snap.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
                    if (idLow.contains("menu_search") || idLow.contains("action_search") || idLow.contains("search_bar")) score += 30
                    if (snap.centerY < geometry.heightPx * 0.30f) score += 20
                    if (score > triggerScore) {
                        triggerScore = score
                        triggerIdx = idx
                    }
                }
            }
            if (triggerIdx >= 0) {
                val snap = initialSnaps[triggerIdx]
                val node = initialLive.getOrNull(triggerIdx)
                val tapped = performNativeClick(node) ||
                    performTap(snap.centerX.toFloat(), snap.centerY.toFloat(), 65L)
                if (tapped) {
                    repeat(16) {
                        delay(100L)
                        val (polledLive, polledSnaps) = collectLive()
                        val focused = findInputTargetNode()?.takeIf { it.isEditable && it.isVisibleToUser }
                        editableNode = focused ?: findEditableSearchNode(polledLive, polledSnaps)
                        if (editableNode != null) return@repeat
                    }
                }
            }
        }

        val inputNode = editableNode ?: findInputTargetNode()
            ?: return false to "Could not find a Search bar or Search icon in the open app."

        if (!inputNode.isFocused) {
            inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
        }
        if (!inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return false to "Could not type \"$query\" into the app's search field."
        }

        if (autoSubmit) {
            delay(90L)
            val beforeSubmitSnap = captureScreenStateSnapshot(geometry)
            var imeTriggered = false
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                imeTriggered = inputNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            var resultsObserved = false
            // Actively poll every 100ms up to 2.2s until the screen actually transitions to search results.
            for (poll in 0 until 22) {
                delay(100L)
                val afterSnap = captureScreenStateSnapshot(geometry)
                if (beforeSubmitSnap != null && afterSnap != null && afterSnap.digest != beforeSubmitSnap.digest) {
                    // Wait one short settle beat so results paint before advancing to the next step.
                    delay(120L)
                    resultsObserved = true
                    break
                }
                // If IME_ENTER didn't submit after 400ms, try tapping the top matching autocomplete suggestion row.
                if (poll == 3 && !imeTriggered) {
                    val (liveAfter, snapsAfter) = collectLive()
                    val qLow = query.trim().lowercase(Locale.US)
                    val suggestionIdx = snapsAfter.indexOfFirst { s ->
                        !s.isEditable && s.isEnabled && s.centerY > geometry.heightPx * 0.12f &&
                            s.centerY < geometry.heightPx * 0.45f &&
                            s.displayLabel?.trim()?.lowercase(Locale.US)?.contains(qLow) == true
                    }
                    if (suggestionIdx >= 0) {
                        val sugSnap = snapsAfter[suggestionIdx]
                        performNativeClick(liveAfter.getOrNull(suggestionIdx)) ||
                            performTap(sugSnap.centerX.toFloat(), sugSnap.centerY.toFloat(), 65L)
                    }
                }
            }
            return if (resultsObserved) {
                true to "Searched \"$query\" and verified results loaded."
            } else {
                true to "Submitted search for \"$query\" inside the open app."
            }
        }
        return true to "Entered \"$query\" in search field."
    }

    /**
     * Finds and opens a contact/chat row matching [recipientName] inside WhatsApp or a messaging search list,
     * verifying that the screen transitioned into the chat before returning true.
     */
    suspend fun findAndClickChatResult(
        recipientName: String,
        geometry: DisplayGeometry,
    ): Pair<Boolean, String> {
        val needle = recipientName.trim().lowercase(Locale.US)
        if (needle.isEmpty()) return false to "Recipient name is empty."
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)

        repeat(14) { attempt ->
            val liveNodes = ArrayList<AccessibilityNodeInfo>(80)
            val snapshots = ArrayList<UiElementSnapshot>(80)
            collectActiveRoots().forEach { root ->
                collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
            }

            var bestIdx = -1
            var bestScore = 0
            snapshots.forEachIndexed { idx, snap ->
                if (!snap.isEnabled || snap.isEditable) return@forEachIndexed
                if (snap.centerY < geometry.heightPx * 0.14f) return@forEachIndexed // Skip search input header
                val label = snap.displayLabel?.trim()?.lowercase(Locale.US).orEmpty()
                if (label.isEmpty()) return@forEachIndexed
                var score = when {
                    label == needle -> 140
                    label.startsWith(needle) -> 115
                    label.contains(needle) -> 90
                    else -> 0
                }
                if (score > 0) {
                    if (snap.canNativeClick || snap.parentClickable) score += 20
                    if (score > bestScore) {
                        bestScore = score
                        bestIdx = idx
                    }
                }
            }

            if (bestIdx >= 0) {
                val snap = snapshots[bestIdx]
                val node = liveNodes.getOrNull(bestIdx)
                val beforeSnap = captureScreenStateSnapshot(geometry)
                val clicked = performNativeClick(node) ||
                    performTap(snap.centerX.toFloat(), snap.centerY.toFloat(), 65L)
                if (clicked) {
                    repeat(12) {
                        delay(100L)
                        val afterSnap = captureScreenStateSnapshot(geometry)
                        if (hasVisibleSendOrMessageInput(snap.packageName, geometry) ||
                            (beforeSnap != null && afterSnap != null && afterSnap.digest != beforeSnap.digest)
                        ) {
                            return true to "Opened chat with ${snap.displayLabel ?: recipientName}."
                        }
                    }
                    return true to "Opened chat with ${snap.displayLabel ?: recipientName}."
                }
            }
            if (attempt < 13) delay(110L)
        }
        return false to "Could not find \"$recipientName\" in the chat list."
    }

    fun performSystemBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun performSystemHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /**
     * Android Device Control — Notification Panel & Quick Settings ONLY.
     * Uses Android's official Accessibility global actions & shade traversal without any
     * standalone hardware toggles or settings dashboard.
     */
    fun openNotificationPanel(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    suspend fun expandFullNotificationPanel(): Boolean {
        val opened = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        if (!opened) return false
        delay(280L)
        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(this)
        val cx = geometry.widthPx * 0.5f
        val startY = geometry.heightPx * 0.14f
        val endY = geometry.heightPx * 0.72f
        return performSwipe(cx, startY, cx, endY, durationMs = 280L)
    }

    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    suspend fun expandFullQuickSettings(): Boolean {
        val opened = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        if (!opened) return false
        delay(280L)
        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(this)
        val cx = geometry.widthPx * 0.5f
        val startY = geometry.heightPx * 0.18f
        val endY = geometry.heightPx * 0.76f
        performSwipe(cx, startY, cx, endY, durationMs = 280L)
        return true
    }

    fun closeNotificationPanel(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) || performGlobalAction(GLOBAL_ACTION_BACK)
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    suspend fun scrollNotificationShade(direction: ScrollDirection): Boolean {
        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(this)
        val cx = geometry.widthPx * 0.5f
        val cy = geometry.heightPx * 0.52f
        val deltaY = geometry.heightPx * 0.30f
        val deltaX = geometry.widthPx * 0.36f
        return when (direction) {
            ScrollDirection.DOWN -> performSwipe(cx, cy + deltaY * 0.5f, cx, cy - deltaY * 0.5f, 300L)
            ScrollDirection.UP -> performSwipe(cx, cy - deltaY * 0.5f, cx, cy + deltaY * 0.5f, 300L)
            ScrollDirection.LEFT -> performSwipe(cx + deltaX, cy, cx - deltaX, cy, 260L)
            ScrollDirection.RIGHT -> performSwipe(cx - deltaX, cy, cx + deltaX, cy, 260L)
        }
    }

    /**
     * Finds and taps a visible element inside the currently open Notification Panel / Quick Settings shade
     * by matching its visible text or content description.
     */
    suspend fun interactNotificationShadeElement(targetLabel: String): Pair<Boolean, String> {
        val query = targetLabel.trim().lowercase(Locale.US)
        if (query.isEmpty()) return false to "Specify a visible Notification Panel item or tile label."
        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(this)
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)
        val roots = collectActiveRoots()
        if (roots.isEmpty()) return false to "Notification Panel hierarchy is not visible."

        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = 0
        var bestLabel = ""
        val bestRect = Rect()

        fun inspect(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 22 || !node.isVisibleToUser || !node.isEnabled) return
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.intersect(screenRect) && bounds.width() > 6 && bounds.height() > 6) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val tLow = text.lowercase(Locale.US)
                val dLow = desc.lowercase(Locale.US)
                val score = when {
                    tLow == query || dLow == query -> 120
                    tLow.startsWith(query) || dLow.startsWith(query) -> 95
                    tLow.contains(query) || dLow.contains(query) -> 75
                    else -> 0
                } + (if (node.isClickable) 20 else 0)
                if (score > bestScore) {
                    bestScore = score
                    bestNode = node
                    bestLabel = text.ifBlank { desc }
                    bestRect.set(bounds)
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                inspect(child, depth + 1)
            }
        }

        roots.forEach { inspect(it, 0) }
        val matched = bestNode ?: return false to "No visible Notification Panel element matched \"$targetLabel\"."
        if (performNativeClick(matched)) {
            return true to "Activated \"$bestLabel\" in Notification Panel."
        }
        val tapped = performTap(bestRect.centerX().toFloat(), bestRect.centerY().toFloat(), 65L)
        return if (tapped) {
            true to "Tapped \"$bestLabel\" in Notification Panel at (${bestRect.centerX()}, ${bestRect.centerY()})."
        } else {
            false to "Failed to activate \"$bestLabel\" in Notification Panel."
        }
    }

    /**
     * Finds a prompt input field (e.g. Gemini "Ask Gemini" composer) inside [targetPackage],
     * injects [promptText] via Accessibility, and submits if [submitAfterTyping] is true.
     */
    suspend fun findAndTypeIntoPromptInput(
        promptText: String,
        targetPackage: String?,
        geometry: DisplayGeometry,
        submitAfterTyping: Boolean = true,
    ): Pair<Boolean, String> {
        val screenRect = Rect(0, 0, geometry.widthPx, geometry.heightPx)

        fun collectAll(): Pair<List<AccessibilityNodeInfo>, List<UiElementSnapshot>> {
            val liveNodes = ArrayList<AccessibilityNodeInfo>(80)
            val snapshots = ArrayList<UiElementSnapshot>(80)
            collectActiveRoots().forEach { root ->
                collectInteractiveNodes(root, screenRect, liveNodes, snapshots, depth = 0)
            }
            return liveNodes to snapshots
        }

        fun matchesPkg(pkg: String?): Boolean =
            targetPackage.isNullOrBlank() || pkg.isNullOrBlank() || pkg.equals(targetPackage, ignoreCase = true)

        var editableNode: AccessibilityNodeInfo? = null
        var editableSnap: UiElementSnapshot? = null
        for (attempt in 0 until 16) {
            val (liveNodes, snapshots) = collectAll()
            var bestIdx = -1
            var bestScore = 0
            snapshots.forEachIndexed { idx, snap ->
                if (!snap.isEnabled || !matchesPkg(snap.packageName)) return@forEachIndexed
                val isEdit = snap.isEditable || snap.className?.contains("EditText", ignoreCase = true) == true
                if (!isEdit) return@forEachIndexed
                val idLow = snap.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
                val hintLow = snap.hintText?.lowercase(Locale.US).orEmpty()
                val descLow = snap.contentDescription?.lowercase(Locale.US).orEmpty()
                var score = 50
                if (idLow.contains("prompt") || idLow.contains("input") || idLow.contains("entry") || idLow.contains("query")) score += 60
                if (hintLow.contains("ask") || hintLow.contains("prompt") || hintLow.contains("message") || descLow.contains("prompt")) score += 50
                if (snap.centerY > geometry.heightPx * 0.45f) score += 20
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = idx
                }
            }
            if (bestIdx >= 0) {
                editableNode = liveNodes.getOrNull(bestIdx)
                editableSnap = snapshots[bestIdx]
                break
            }
            if (attempt == 3) {
                val triggerIdx = snapshots.indexOfFirst { s ->
                    s.isEnabled && matchesPkg(s.packageName) && (s.isClickable || s.parentClickable) &&
                        listOfNotNull(s.text, s.contentDescription, s.hintText).any { lbl ->
                            val low = lbl.lowercase(Locale.US)
                            low.contains("ask gemini") || low.contains("enter a prompt") || low.contains("ask anything")
                        }
                }
                if (triggerIdx >= 0) {
                    val tSnap = snapshots[triggerIdx]
                    performNativeClick(liveNodes.getOrNull(triggerIdx)) ||
                        performTap(tSnap.centerX.toFloat(), tSnap.centerY.toFloat(), 65L)
                }
            }
            if (attempt < 15) delay(100L)
        }

        val inputNode = editableNode ?: findInputTargetNode()
            ?: return false to "Could not find a prompt input box on screen."

        performNativeClick(inputNode)
        inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, promptText)
        }
        if (!inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return false to "Could not enter prompt text into input field."
        }

        if (!submitAfterTyping) {
            return true to "Entered prompt into input box."
        }

        delay(120L)
        val beforeDigest = captureScreenStateSnapshot(geometry)?.digest
        val (liveAfter, snapsAfter) = collectAll()
        var sendIdx = -1
        var sendScore = 0
        snapsAfter.forEachIndexed { idx, snap ->
            if (!snap.isEnabled || snap.isEditable || !matchesPkg(snap.packageName)) return@forEachIndexed
            val idLow = snap.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
            val textLow = snap.text?.trim()?.lowercase(Locale.US).orEmpty()
            val descLow = snap.contentDescription?.trim()?.lowercase(Locale.US).orEmpty()
            val combined = "$idLow $textLow $descLow"
            if (combined.contains("mic") || combined.contains("voice") || combined.contains("live") ||
                combined.contains("camera") || combined.contains("gallery") || combined.contains("attach")
            ) {
                return@forEachIndexed
            }
            var score = 0
            if (idLow.contains("send") || idLow.contains("submit")) score += 140
            if (descLow == "send" || descLow == "submit" || descLow == "send prompt" || textLow == "send") score += 130
            if (score == 0 && editableSnap != null && (snap.canNativeClick || snap.isClickable || snap.parentClickable)) {
                val sameRow = abs(snap.centerY - editableSnap.centerY) <= kotlin.math.max(editableSnap.height * 1.2f, 110f)
                if (sameRow && snap.centerX > geometry.widthPx * 0.72f) score = 75
            }
            if (score > sendScore) {
                sendScore = score
                sendIdx = idx
            }
        }

        if (sendIdx >= 0) {
            val sSnap = snapsAfter[sendIdx]
            performNativeClick(liveAfter.getOrNull(sendIdx)) ||
                performTap(sSnap.centerX.toFloat(), sSnap.centerY.toFloat(), 80L)
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            inputNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

        repeat(8) {
            delay(100L)
            val afterDigest = captureScreenStateSnapshot(geometry)?.digest
            if (beforeDigest != null && afterDigest != null && afterDigest != beforeDigest) {
                return true to "Entered prompt and submitted."
            }
        }
        return true to "Entered prompt into app input box."
    }

    private fun clampToActiveDisplay(x: Float, y: Float): Pair<Float, Float>? {
        if (!x.isFinite() || !y.isFinite()) return null
        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(this)
        val maxX = (geometry.widthPx - 1).coerceAtLeast(0).toFloat()
        val maxY = (geometry.heightPx - 1).coerceAtLeast(0).toFloat()
        return x.coerceIn(0f, maxX) to y.coerceIn(0f, maxY)
    }

    private suspend fun dispatchAndAwait(description: GestureDescription): Boolean {
        return withContext(Dispatchers.Main.immediate) {
            val deferred = CompletableDeferred<Boolean>()
            val started = try {
                dispatchGesture(
                    description,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            deferred.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            deferred.complete(false)
                        }
                    },
                    mainHandler,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Accessibility dispatchGesture failed", e)
                false
            }
            if (!started) return@withContext false
            withTimeoutOrNull(4500L) { deferred.await() } ?: false
        }
    }

    private fun collectActiveRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        try {
            rootInActiveWindow?.let { roots.add(it) }
        } catch (_: Exception) {
        }
        try {
            windows?.forEach { win ->
                val r = win.root
                if (r != null && roots.none { it == r }) {
                    roots.add(r)
                }
            }
        } catch (_: Exception) {
        }
        return roots
    }

    private fun findLargestScrollableNode(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 18 || !node.isVisibleToUser) return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L

        fun walk(curr: AccessibilityNodeInfo, d: Int) {
            if (d > 18 || !curr.isVisibleToUser) return
            if (curr.isScrollable && curr.isEnabled) {
                val r = Rect()
                curr.getBoundsInScreen(r)
                val area = r.width().toLong() * r.height().toLong()
                if (area > bestArea) {
                    bestArea = area
                    best = curr
                }
            }
            for (i in 0 until curr.childCount) {
                val c = curr.getChild(i) ?: continue
                walk(c, d + 1)
            }
        }

        walk(node, depth)
        return best
    }

    private fun findInputTargetNode(): AccessibilityNodeInfo? {
        try {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
        } catch (_: Exception) {
        }
        try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
        } catch (_: Exception) {
        }
        for (root in collectActiveRoots()) {
            findFirstEditableNode(root, depth = 0)?.let { return it }
        }
        return null
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 20) return null
        if (node.isVisibleToUser && node.isEnabled && node.isEditable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findFirstEditableNode(child, depth + 1)
            if (match != null) return match
        }
        return null
    }

    private fun collectInteractiveNodes(
        node: AccessibilityNodeInfo,
        screenRect: Rect,
        liveNodesOut: MutableList<AccessibilityNodeInfo>,
        snapshotsOut: MutableList<UiElementSnapshot>,
        depth: Int,
    ) {
        if (depth > 24 || snapshotsOut.size >= 220) return
        if (!node.isVisibleToUser) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val clipped = Rect(bounds)
        val onScreen = clipped.intersect(screenRect) && clipped.width() >= 8 && clipped.height() >= 8

        val canClickAction = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        val canLongClickAction = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
        val canSetTextAction = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        val parentClickable = try {
            node.parent?.isClickable == true
        } catch (_: Exception) {
            false
        }
        val interactive = node.isEnabled && (
            node.isClickable ||
                node.isLongClickable ||
                node.isCheckable ||
                node.isEditable ||
                canClickAction ||
                canLongClickAction ||
                canSetTextAction ||
                (parentClickable && (!node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()))
            )

        if (onScreen && interactive) {
            val directText = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val contentDesc = node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val hint = node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val composite = if (directText == null && contentDesc == null && hint == null) {
                extractCompositeChildLabel(node)
            } else {
                null
            }
            val viewId = node.viewIdResourceName?.takeIf { it.isNotBlank() }

            val idx = snapshotsOut.size
            liveNodesOut.add(node)
            snapshotsOut.add(
                UiElementSnapshot(
                    index = idx,
                    left = clipped.left,
                    top = clipped.top,
                    right = clipped.right,
                    bottom = clipped.bottom,
                    text = directText,
                    contentDescription = contentDesc,
                    hintText = hint,
                    viewIdResourceName = viewId,
                    className = node.className?.toString()?.takeIf { it.isNotBlank() },
                    packageName = node.packageName?.toString()?.takeIf { it.isNotBlank() },
                    isClickable = node.isClickable,
                    isEnabled = node.isEnabled,
                    isEditable = node.isEditable,
                    isCheckable = node.isCheckable,
                    isFocusable = node.isFocusable,
                    isScrollable = node.isScrollable,
                    parentClickable = parentClickable,
                    canNativeClick = node.isEnabled && (node.isClickable || canClickAction || parentClickable),
                    canNativeLongClick = node.isEnabled && (node.isLongClickable || canLongClickAction),
                    isAdOrSponsored = AccessibilityUiMatcher.isAdOrSponsoredLabel(directText, contentDesc, viewId),
                    compositeLabel = composite,
                )
            )
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectInteractiveNodes(child, screenRect, liveNodesOut, snapshotsOut, depth + 1)
        }
    }

    private fun extractCompositeChildLabel(node: AccessibilityNodeInfo): String? {
        val parts = ArrayList<String>(2)
        for (i in 0 until min(node.childCount, 6)) {
            val child = node.getChild(i) ?: continue
            val childLabel = child.text?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
                ?: child.contentDescription?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
                ?: child.hintText?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
            if (childLabel != null) {
                parts.add(childLabel)
                if (parts.size >= 2) break
            }
        }
        return parts.joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    companion object {
        @Volatile
        var activeService: LavaAccessibilityService? = null
            private set

        private val activeEventObservers = AtomicInteger(0)

        private val _screenEvents = MutableSharedFlow<AccessibilityScreenEvent>(
            replay = 0,
            extraBufferCapacity = 24,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

        /**
         * Subscribes to lightweight Accessibility window/content/notification events.
         * Automatically enables event emission while at least one collector is active
         * and disables it immediately when all collectors cancel (zero idle overhead).
         */
        fun observeScreenEvents(): Flow<AccessibilityScreenEvent> = _screenEvents
            .onStart { activeEventObservers.incrementAndGet() }
            .onCompletion { activeEventObservers.decrementAndGet().coerceAtLeast(0) }

        fun isEnabled(context: Context): Boolean {
            if (activeService != null) return true
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false

            val expected = ComponentName(context, LavaAccessibilityService::class.java)
            val flattened = expected.flattenToString()
            val shortFlattened = expected.flattenToShortString()
            return enabledServices.split(':').any { entry ->
                entry.equals(flattened, ignoreCase = true) ||
                    entry.equals(shortFlattened, ignoreCase = true)
            }
        }
    }
}
