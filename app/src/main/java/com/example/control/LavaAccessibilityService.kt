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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

private const val TAG = "LavaAccessibilitySvc"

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
    val semanticRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val score: Int = 0,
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
    val semanticRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val isSearchControl: Boolean = false,
    val canPerformNativeClick: Boolean = false,
    val canPerformNativeLongClick: Boolean = false,
    val matchedNode: AccessibilityNodeInfo? = null,
    val matchedSelectorId: String? = null,
    val staleSelectorIds: List<String> = emptyList(),
    val score: Int = 0,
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
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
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

        val roleFiltered = if (expectedRole != SemanticUiRole.UNKNOWN) {
            scopedCandidates.filter { cand ->
                val role = UniversalSemanticClassifier.classify(cand)
                UniversalSemanticClassifier.isRoleCompatible(role, expectedRole)
            }
        } else {
            scopedCandidates
        }
        if (roleFiltered.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "No Accessibility node compatible with semantic role $expectedRole for \"$targetQuery\".",
            )
        }

        val isSearchIntent = isSearchTargetQuery(normalizedQuery) ||
            expectedRole == SemanticUiRole.SEARCH_INPUT ||
            expectedRole == SemanticUiRole.ADDRESS_INPUT
        val scored = roleFiltered.mapNotNull { cand ->
            val role = UniversalSemanticClassifier.classify(cand)
            var score = scoreKavyaCandidate(cand, normalizedQuery, isSearchIntent, widthPx, heightPx)
            if (expectedRole != SemanticUiRole.UNKNOWN && role == expectedRole) {
                score += if (score == 0 && expectedRole.isEditableInputRole) 100 else 25
            }
            if (score < 85) return@mapNotNull null
            Triple(cand, score, role)
        }.sortedWith(
            compareByDescending<Triple<UiElementSnapshot, Int, SemanticUiRole>> { it.second }
                .thenBy { it.first.area }
        )

        if (scored.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "No high-confidence Accessibility match for \"$targetQuery\".",
            )
        }

        val best = scored.first()
        val distinctSecond = scored.drop(1).firstOrNull { (other, _, _) ->
            !boundsOverlapSignificantly(best.first, other)
        }
        if (distinctSecond != null && (best.second - distinctSecond.second) <= 15) {
            val labels = listOfNotNull(best.first.displayLabel, distinctSecond.first.displayLabel)
                .distinct()
                .joinToString(", ") { "\"$it\"" }
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.AMBIGUOUS,
                semanticRole = best.third,
                score = best.second,
                reason = "Ambiguous Accessibility controls for \"$targetQuery\" ($labels); refused to tap blindly.",
            )
        }

        return DirectAccessibilityMatch(
            status = AccessibilityLookupStatus.UNIQUE_VERIFIED,
            element = best.first,
            matchedIndex = best.first.index,
            semanticRole = best.third,
            score = best.second,
            reason = "Unique Accessibility target verified (role=${best.third}, score=${best.second}, label=${best.first.displayLabel ?: best.first.viewIdResourceName ?: "control"}).",
        )
    }

    /**
     * Pure-Kotlin role-scoped editable field selector.
     * Strictly refuses to pick an unrelated editable field (e.g., rejects MESSAGE_COMPOSER when SEARCH_INPUT/ADDRESS_INPUT is required).
     */
    fun findEditableTargetByRole(
        expectedRole: SemanticUiRole,
        targetQuery: String?,
        widthPx: Int,
        heightPx: Int,
        activePackage: String?,
        candidates: List<UiElementSnapshot>,
    ): DirectAccessibilityMatch {
        val valid = candidates.filter {
            it.isEnabled && it.width > 0 && it.height > 0 &&
                !it.isGiantContainer(widthPx, heightPx) &&
                (activePackage.isNullOrBlank() || it.packageName == null || it.packageName == activePackage)
        }
        val compatible = valid.mapNotNull { cand ->
            val role = UniversalSemanticClassifier.classify(cand)
            val eligible = if (expectedRole != SemanticUiRole.UNKNOWN) {
                UniversalSemanticClassifier.isRoleCompatible(role, expectedRole) &&
                    (cand.isEditable || role == SemanticUiRole.ADDRESS_INPUT || role == SemanticUiRole.SEARCH_INPUT)
            } else {
                cand.isEditable
            }
            if (!eligible) return@mapNotNull null
            var score = if (role == expectedRole) 115 else 85
            if (cand.isEditable) score += 20
            if (!targetQuery.isNullOrBlank()) {
                score += scoreKavyaCandidate(cand, targetQuery.trim().lowercase(Locale.US), expectedRole == SemanticUiRole.SEARCH_INPUT, widthPx, heightPx) / 2
            }
            Triple(cand, score, role)
        }.sortedWith(
            compareByDescending<Triple<UiElementSnapshot, Int, SemanticUiRole>> { it.second }
                .thenBy { it.first.area }
        )

        if (compatible.isEmpty()) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.NOT_FOUND,
                reason = "No compatible editable input field found for role $expectedRole.",
            )
        }
        val best = compatible.first()
        val distinctSecond = compatible.drop(1).firstOrNull { (other, _, _) ->
            !boundsOverlapSignificantly(best.first, other)
        }
        if (distinctSecond != null && (best.second - distinctSecond.second) <= 10) {
            return DirectAccessibilityMatch(
                status = AccessibilityLookupStatus.AMBIGUOUS,
                semanticRole = best.third,
                score = best.second,
                reason = "Multiple compatible editable fields matched role $expectedRole; refused to guess.",
            )
        }
        return DirectAccessibilityMatch(
            status = AccessibilityLookupStatus.UNIQUE_VERIFIED,
            element = best.first,
            matchedIndex = best.first.index,
            semanticRole = best.third,
            score = best.second,
            reason = "Verified editable target for role ${best.third}.",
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
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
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
                (it.packageName == null || it.packageName == activePackage) &&
                UniversalSemanticClassifier.isRoleCompatible(UniversalSemanticClassifier.classify(it), expectedRole)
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
                        semanticRole = UniversalSemanticClassifier.classify(live),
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
                            semanticRole = UniversalSemanticClassifier.classify(live),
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
                } else if (liveMatches.isEmpty()) {
                    staleSelectorIds.add(sel.id)
                }
            }
        }

        // 2. Kavya Direct Visual-to-Accessibility Lock: check if AI's visual coordinate (or box center)
        //    directly encloses a non-giant interactive Accessibility element.
        val directHit = findInteractiveNodeAt(clampedX, clampedY, widthPx, heightPx, scopedCandidates)
        if (directHit != null) {
            val directMatchesLabel = normalizedTarget == null ||
                scoreKavyaCandidate(directHit, normalizedTarget, isSearchIntent, widthPx, heightPx) >= 45 ||
                directHit.displayLabel.isNullOrBlank()

            if (directMatchesLabel) {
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

        // 3. Bounding-Box Overlap Lock: if AI supplied a validated box_2d, prefer the best non-giant
        //    interactive node overlapping the box when label matches.
        if (visualBoxBounds != null && visualBoxBounds.width() > 0 && visualBoxBounds.height() > 0) {
            val boxOverlaps = scopedCandidates
                .asSequence()
                .filter { !it.isGiantContainer(widthPx, heightPx) && overlapFraction(it, visualBoxBounds) >= 0.35f }
                .map { cand ->
                    val labelScore = if (normalizedTarget != null) {
                        scoreKavyaCandidate(cand, normalizedTarget, isSearchIntent, widthPx, heightPx)
                    } else {
                        50
                    }
                    Triple(cand, labelScore, overlapFraction(cand, visualBoxBounds))
                }
                .filter { (_, score, _) -> normalizedTarget == null || score >= 45 }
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
        // On-demand inspection during active commands; zero continuous background scraping.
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
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    ): ResolvedAccessibilityNodeResult {
        val (activePkg, liveNodes, snapshots) = collectLiveInteractiveSnapshots(geometry)
        if (snapshots.isEmpty()) {
            return ResolvedAccessibilityNodeResult(
                status = AccessibilityLookupStatus.NOT_FOUND,
                packageName = activePkg,
                reason = "No interactive Accessibility nodes visible on screen.",
            )
        }
        val match = if (expectedRole.isEditableInputRole) {
            AccessibilityUiMatcher.findEditableTargetByRole(
                expectedRole = expectedRole,
                targetQuery = targetQuery,
                widthPx = geometry.widthPx,
                heightPx = geometry.heightPx,
                activePackage = activePkg,
                candidates = snapshots,
            )
        } else {
            AccessibilityUiMatcher.findDirectTargetByQuery(
                targetQuery = targetQuery,
                widthPx = geometry.widthPx,
                heightPx = geometry.heightPx,
                activePackage = activePkg,
                candidates = snapshots,
                expectedRole = expectedRole,
            )
        }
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
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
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
            expectedRole = expectedRole,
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
                semanticRole = match.semanticRole,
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
        val computedRole = if (match.semanticRole != SemanticUiRole.UNKNOWN) {
            match.semanticRole
        } else {
            UniversalSemanticClassifier.classify(snap)
        }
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
            semanticRole = computedRole,
            isSearchControl = AccessibilityUiMatcher.isSearchElement(snap),
            canPerformNativeClick = snap.canNativeClick && node != null,
            canPerformNativeLongClick = snap.canNativeLongClick && node != null,
            matchedNode = node,
            matchedSelectorId = match.matchedSelectorId,
            staleSelectorIds = match.staleSelectorIds,
            score = match.score,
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

    fun performTypeIntoFocusedField(
        text: String,
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    ): Boolean {
        val focusedNode = findInputTargetNode(expectedRole) ?: return false
        if (!focusedNode.isFocused) {
            focusedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Phase 9 — Safe role-scoped typing strictly separated from SUBMIT.
     * Focuses the validated target node (or clicks its coordinates if it is a collapsed search/address bar),
     * re-validates that the focused node is editable and role-compatible, and sets text without submitting.
     */
    suspend fun performSafeTypeIntoTarget(
        text: String,
        expectedRole: SemanticUiRole,
        targetNode: AccessibilityNodeInfo?,
        targetX: Int,
        targetY: Int,
    ): Boolean {
        if (targetNode != null && targetNode.isVisibleToUser && targetNode.isEnabled) {
            if (!targetNode.isFocused || !targetNode.isEditable) {
                if (!performNativeClick(targetNode) && targetX >= 0 && targetY >= 0) {
                    performTap(targetX.toFloat(), targetY.toFloat(), 65L)
                }
                if (targetNode.isEditable) {
                    targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                }
                delay(220L)
            }
            if (targetNode.isEditable && isNodeRoleCompatible(targetNode, expectedRole)) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                if (targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    return true
                }
            }
        } else if (targetX >= 0 && targetY >= 0) {
            performTap(targetX.toFloat(), targetY.toFloat(), 65L)
            delay(260L)
        }

        // After tapping a collapsed search icon/bar in a native app (e.g., YouTube, Settings, Spotify),
        // poll briefly for the newly opened role-compatible editable field to receive input focus.
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        repeat(4) { attempt ->
            val focused = findInputTargetNode(expectedRole)
            if (focused != null && focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true
            }
            if (attempt < 3) delay(150L)
        }
        return false
    }

    /**
     * Phase 9 — Strictly separate SUBMIT action (IME enter or validated submit button).
     */
    suspend fun performSubmitAction(
        targetNode: AccessibilityNodeInfo? = null,
        geometry: DisplayGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(this),
    ): Boolean {
        val candidate = targetNode ?: findInputTargetNode(SemanticUiRole.UNKNOWN)
        if (candidate != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                if (candidate.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                    return true
                }
            } catch (_: Exception) {
            }
        }
        // Fallback: click a visible Search / Go / Submit button if present in current window.
        val submitMatch = findDirectTargetNode("search", geometry, expectedRole = SemanticUiRole.BUTTON)
        if (submitMatch.status == AccessibilityLookupStatus.UNIQUE_VERIFIED) {
            if (performNativeClick(submitMatch.matchedNode)) return true
            if (submitMatch.pixelX >= 0 && submitMatch.pixelY >= 0) {
                return performTap(submitMatch.pixelX.toFloat(), submitMatch.pixelY.toFloat(), 65L)
            }
        }
        return false
    }

    /**
     * Phase 10 — Reads the current visible text of the focused input field for post-action verification.
     */
    fun readFocusedInputText(): String? {
        val focused = findInputTargetNode(SemanticUiRole.UNKNOWN) ?: return null
        return focused.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Phase 10 — Verifies whether [expectedText] is visibly present in the focused input or live screen hierarchy.
     */
    fun verifyTextVisibleOnScreen(
        expectedText: String,
        geometry: DisplayGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(this),
    ): Boolean {
        val needle = expectedText.trim().lowercase(Locale.US)
        if (needle.isEmpty()) return false
        val focusedText = readFocusedInputText()?.lowercase(Locale.US)
        if (focusedText != null && focusedText.contains(needle)) return true
        val snap = captureScreenStateSnapshot(geometry) ?: return false
        return snap.textPositions.keys.any { it.lowercase(Locale.US).contains(needle) }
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

    private fun findInputTargetNode(expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN): AccessibilityNodeInfo? {
        val focusedCandidates = buildList {
            try {
                rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { add(it) }
            } catch (_: Exception) {
            }
            try {
                findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it !in this) add(it) }
            } catch (_: Exception) {
            }
        }
        // Strictly require a genuinely focused, visible, enabled, editable node matching expectedRole.
        // NEVER fall back blindly to an arbitrary first EditText on screen.
        return focusedCandidates.firstOrNull { node ->
            node.isVisibleToUser &&
                node.isEnabled &&
                node.isEditable &&
                isNodeRoleCompatible(node, expectedRole)
        }
    }

    private fun isNodeRoleCompatible(node: AccessibilityNodeInfo, expectedRole: SemanticUiRole): Boolean {
        if (expectedRole == SemanticUiRole.UNKNOWN) return true
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val snap = UiElementSnapshot(
            index = 0,
            left = bounds.left,
            top = bounds.top,
            right = bounds.right,
            bottom = bounds.bottom,
            text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            hintText = node.hintText?.toString(),
            viewIdResourceName = node.viewIdResourceName,
            className = node.className?.toString(),
            packageName = node.packageName?.toString(),
            isClickable = node.isClickable,
            isEnabled = node.isEnabled,
            isEditable = node.isEditable,
            isCheckable = node.isCheckable,
            isFocusable = node.isFocusable,
            isScrollable = node.isScrollable,
        )
        val actualRole = UniversalSemanticClassifier.classify(snap)
        return UniversalSemanticClassifier.isRoleCompatible(actualRole, expectedRole)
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
