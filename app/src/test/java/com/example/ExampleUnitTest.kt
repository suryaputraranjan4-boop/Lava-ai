package com.example

import com.example.control.AccessibilityUiMatcher
import com.example.control.AdaptiveScrollPlanner
import com.example.control.ScreenUiSnapshot
import com.example.control.UiElementSnapshot
import com.example.data.LavaMemoryHelper
import com.example.data.LavaMemoryRecord
import com.example.data.LavaMemoryTypes
import com.example.data.LearnedUiSelector
import com.example.model.ScrollDirection
import com.example.screen.DisplayGeometry
import com.example.screen.KavyaVisionParser
import com.example.screen.KavyaVisualActionType
import com.example.screen.NormalizedBoundingBox
import com.example.screen.PrecisionCoordinateMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun precisionCoordinateMapper_mapsKavyaZeroToOneAcrossDiverseDisplaysAndOrientations() {
        val compactPhone = DisplayGeometry(widthPx = 720, heightPx = 1600, densityDpi = 320, rotationDegrees = 0)
        val centerCompact = PrecisionCoordinateMapper.mapNormalizedPoint(0.5f, 0.5f, compactPhone)
        assertNotNull(centerCompact)
        assertEquals(360, centerCompact!!.pixelX)
        assertEquals(800, centerCompact.pixelY)

        val qhdPhone = DisplayGeometry(widthPx = 1440, heightPx = 3120, densityDpi = 560, rotationDegrees = 0)
        val bottomRight = PrecisionCoordinateMapper.mapNormalizedPoint(1.0f, 1.0f, qhdPhone)
        assertNotNull(bottomRight)
        assertEquals(1439, bottomRight!!.pixelX)
        assertEquals(3119, bottomRight.pixelY)

        val landscape = DisplayGeometry(widthPx = 2400, heightPx = 1080, densityDpi = 420, rotationDegrees = 90)
        val topRightLandscape = PrecisionCoordinateMapper.mapNormalizedPoint(1.0f, 0.0f, landscape)
        assertNotNull(topRightLandscape)
        assertEquals(2399, topRightLandscape!!.pixelX)
        assertEquals(0, topRightLandscape.pixelY)
    }

    @Test
    fun precisionCoordinateMapper_rejectsInvalidOutOfRangeAndNanCoordinates() {
        val phone = DisplayGeometry(widthPx = 1080, heightPx = 2400, densityDpi = 420, rotationDegrees = 0)
        assertNull(PrecisionCoordinateMapper.mapNormalizedPoint(Float.NaN, 0.5f, phone))
        assertNull(PrecisionCoordinateMapper.mapNormalizedPoint(0.5f, Float.POSITIVE_INFINITY, phone))
        assertNull(PrecisionCoordinateMapper.mapNormalizedPoint(-0.1f, 0.5f, phone))
        assertNull(PrecisionCoordinateMapper.mapNormalizedPoint(1.2f, 0.5f, phone))
        // Legacy 0..1000 coordinates must be rejected so coordinate formats are never mixed
        assertNull(PrecisionCoordinateMapper.mapNormalizedPoint(500f, 500f, phone))
    }

    @Test
    fun precisionCoordinateMapper_validatesBoundingBoxesAndScreenshotScaling() {
        val phone = DisplayGeometry(widthPx = 1440, heightPx = 3200, densityDpi = 560, rotationDegrees = 0)

        // Valid Kavya [ymin, xmin, ymax, xmax] box in 0.0..1.0 space
        val validBox = NormalizedBoundingBox(yMin = 0.80f, xMin = 0.20f, yMax = 0.90f, xMax = 0.40f)
        assertTrue(validBox.isValid())
        val center = validBox.center()
        assertNotNull(center)
        assertEquals(0.30f, center!!.x, 0.0001f)
        assertEquals(0.85f, center.y, 0.0001f)

        val resolved = PrecisionCoordinateMapper.resolveTargetPoint(
            rawX = -1f,
            rawY = -1f,
            normalized = true,
            box2d = listOf(0.80f, 0.20f, 0.90f, 0.40f),
            geometry = phone,
        )
        assertNotNull(resolved)
        assertEquals(432, resolved!!.first.pixelX)
        assertEquals(2719, resolved.first.pixelY)

        // Reject inverted, zero-sized, and off-screen boxes
        assertFalse(NormalizedBoundingBox(0.5f, 0.5f, 0.5f, 0.8f).isValid())
        assertFalse(NormalizedBoundingBox(0.9f, 0.2f, 0.4f, 0.8f).isValid())
        assertFalse(NormalizedBoundingBox(-0.1f, 0.2f, 0.4f, 0.8f).isValid())
        assertFalse(NormalizedBoundingBox(0.1f, 0.2f, 1.2f, 0.8f).isValid())

        // Independent X/Y scaling from resized MediaProjection frame (486x1080) to physical (1440x3200)
        val mapped = PrecisionCoordinateMapper.mapScreenshotPoint(
            screenshotX = 243f,
            screenshotY = 540f,
            screenshotWidth = 486,
            screenshotHeight = 1080,
            geometry = phone,
        )
        assertNotNull(mapped)
        assertEquals(721, mapped!!.pixelX)
        assertEquals(1601, mapped.pixelY)
    }

    @Test
    fun kavyaVisionParser_parsesStructuredActionJsonAndRefusesToGuessWhenNotFound() {
        val validJson = """
            {
              "screen_understanding": {
                "description": "YouTube home feed with top search icon",
                "target_found": true
              },
              "action": {
                "type": "tap",
                "target": "Search",
                "confidence": 0.96,
                "normalized_x": 0.87,
                "normalized_y": 0.07,
                "box_2d": [0.04, 0.82, 0.10, 0.92],
                "expected_result": "Search input opens",
                "spoken_announcement": "Opening Search"
              }
            }
        """.trimIndent()
        val (understanding, action) = KavyaVisionParser.parseStructuredActionResponse(validJson, "Tap Search")
        assertTrue(understanding.targetFound)
        assertNotNull(action)
        assertEquals(KavyaVisualActionType.TAP, action!!.type)
        assertEquals("Search", action.target)
        assertNotNull(action.boundingBox)
        val pt = action.resolveNormalizedPoint()
        assertNotNull(pt)
        assertEquals(0.87f, pt!!.x, 0.001f)
        assertEquals(0.07f, pt.y, 0.001f)

        val missingTargetJson = """
            {
              "screen_understanding": {
                "description": "Settings screen does not show Checkout button",
                "target_found": false
              },
              "action": {
                "type": "tap",
                "target": "Checkout",
                "confidence": 0.2,
                "normalized_x": 0.5,
                "normalized_y": 0.5
              }
            }
        """.trimIndent()
        val (missingUnderstanding, missingAction) = KavyaVisionParser.parseStructuredActionResponse(missingTargetJson, "Tap Checkout")
        assertFalse(missingUnderstanding.targetFound)
        assertNull(missingAction)
    }

    @Test
    fun memoryHelper_blocksApiKeysAndSecretsFromPersistence() {
        val leaked = "My Gemini key is AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz123456 please remember this"
        assertTrue(LavaMemoryHelper.containsSecret(leaked))
        assertNull(LavaMemoryHelper.extractExplicitUserMemory(leaked))

        val sanitized = LavaMemoryHelper.sanitizeForStorage(leaked)
        assertFalse(sanitized.contains("AIzaSy"))
        assertTrue(sanitized.contains("[REDACTED_SECRET]"))
    }

    @Test
    fun memoryHelper_extractsUserApprovedMemoriesAndBuildsCompactPrompt() {
        val explicit = LavaMemoryHelper.extractExplicitUserMemory("Remember that I prefer Hinglish responses")
        assertNotNull(explicit)
        assertEquals(LavaMemoryTypes.USER_MEMORY, explicit!!.first)

        val project = LavaMemoryHelper.extractExplicitUserMemory("I am working on an Android AI assistant project")
        assertNotNull(project)
        assertEquals(LavaMemoryTypes.PROJECT_TASK, project!!.first)

        val prompt = LavaMemoryHelper.buildCompactMemoryPrompt(
            userMemories = listOf(
                LavaMemoryRecord(
                    id = "mem_1",
                    memoryType = LavaMemoryTypes.USER_MEMORY,
                    sessionId = "s1",
                    role = "USER",
                    content = "User prefers Hinglish",
                )
            ),
            projectTasks = emptyList(),
            previousSessionMessages = listOf(
                LavaMemoryRecord(
                    id = "prev_1",
                    memoryType = LavaMemoryTypes.CONVERSATION,
                    sessionId = "s0",
                    role = "USER",
                    content = "Yesterday we planned the app architecture",
                )
            ),
            recentMessages = emptyList(),
            relevantMatches = emptyList(),
            appSkills = emptyList(),
        )
        assertNotNull(prompt)
        assertTrue(prompt!!.contains("User prefers Hinglish"))
        assertTrue(prompt.contains("Yesterday we planned the app architecture"))
    }

    @Test
    fun accessibilityMatcher_clampsYUsingHeightPxAndRejectsGiantContainers() {
        val giantRoot = UiElementSnapshot(
            index = 0,
            left = 0,
            top = 0,
            right = 1080,
            bottom = 2400,
            text = "Send",
            packageName = "com.example.chat",
            isClickable = true,
            isEnabled = true,
            canNativeClick = true,
        )
        val bottomButton = UiElementSnapshot(
            index = 1,
            left = 400,
            top = 2050,
            right = 680,
            bottom = 2250,
            text = "Send",
            packageName = "com.example.chat",
            isClickable = true,
            isEnabled = true,
            canNativeClick = true,
        )
        val decision = AccessibilityUiMatcher.selectBestTarget(
            pixelX = 530,
            pixelY = 2120,
            targetLabel = "Send",
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 420,
            activePackage = "com.example.chat",
            candidates = listOf(giantRoot, bottomButton),
        )
        assertFalse(decision.isAmbiguous)
        assertEquals(540, decision.pixelX)
        assertEquals(2150, decision.pixelY)
        assertEquals(1, decision.selectedIndex)
    }

    @Test
    fun accessibilityMatcher_recognizesGenericSearchAcrossAppsAndRevalidatesLearnedSelectors() {
        val youtubeSearchIcon = UiElementSnapshot(
            index = 0,
            left = 880,
            top = 110,
            right = 1000,
            bottom = 230,
            contentDescription = "Search",
            viewIdResourceName = "com.google.android.youtube:id/menu_item_1",
            className = "android.widget.ImageView",
            packageName = "com.google.android.youtube",
            isClickable = true,
            canNativeClick = true,
        )
        val decision = AccessibilityUiMatcher.selectBestTarget(
            pixelX = 860,
            pixelY = 190,
            targetLabel = "Search button",
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 420,
            activePackage = "com.google.android.youtube",
            candidates = listOf(youtubeSearchIcon),
        )
        assertEquals(0, decision.selectedIndex)
        assertTrue(decision.isSearchControl)
        assertEquals(940, decision.pixelX)
        assertEquals(170, decision.pixelY)

        // Stale learned selector must be invalidated and never trusted blindly
        val staleSelector = LearnedUiSelector(
            id = "sel_old_search",
            appPackage = "com.google.android.youtube",
            screenContext = "old_screen",
            targetQuery = "Search button",
            viewIdResourceName = "com.google.android.youtube:id/nonexistent_old_id",
            className = "android.widget.EditText",
            label = "Old Search",
            hintText = null,
            isSearchControl = false,
            normCenterX = 0.1f,
            normCenterY = 0.9f,
            successCount = 3,
            updatedAt = 1000L,
        )
        val revalidated = AccessibilityUiMatcher.selectBestTarget(
            pixelX = 900,
            pixelY = 180,
            targetLabel = "Search button",
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 420,
            activePackage = "com.google.android.youtube",
            candidates = listOf(youtubeSearchIcon),
            learnedSelectors = listOf(staleSelector),
        )
        assertEquals(940, revalidated.pixelX)
        assertEquals(170, revalidated.pixelY)
        assertTrue(revalidated.staleSelectorIds.contains("sel_old_search"))
    }

    @Test
    fun accessibilityMatcher_flagsAmbiguousDuplicateControlsAndNeverSnapsToUnrelatedNearbyNode() {
        val followTop = UiElementSnapshot(
            index = 0,
            left = 760,
            top = 400,
            right = 1000,
            bottom = 500,
            text = "Follow",
            packageName = "com.example.social",
            isClickable = true,
            canNativeClick = true,
        )
        val followSecond = UiElementSnapshot(
            index = 1,
            left = 760,
            top = 600,
            right = 1000,
            bottom = 700,
            text = "Follow",
            packageName = "com.example.social",
            isClickable = true,
            canNativeClick = true,
        )
        val decision = AccessibilityUiMatcher.selectBestTarget(
            pixelX = 880,
            pixelY = 550,
            targetLabel = "Follow",
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 420,
            activePackage = "com.example.social",
            candidates = listOf(followTop, followSecond),
        )
        assertTrue(decision.isAmbiguous)
        assertNotNull(decision.ambiguousSummary)
        assertNull(decision.selectedIndex)

        // Unrelated nearby button must NOT hijack an unlabeled visual coordinate tap
        val unrelatedNearby = UiElementSnapshot(
            index = 0,
            left = 100,
            top = 200,
            right = 240,
            bottom = 280,
            text = "Delete",
            packageName = "com.example.social",
            isClickable = true,
            canNativeClick = true,
        )
        val visualOnly = AccessibilityUiMatcher.selectBestTarget(
            pixelX = 270,
            pixelY = 240,
            targetLabel = null,
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 420,
            activePackage = "com.example.social",
            candidates = listOf(unrelatedNearby),
        )
        assertNull(visualOnly.selectedIndex)
        assertEquals(270, visualOnly.pixelX)
        assertEquals(240, visualOnly.pixelY)
    }

    @Test
    fun adaptiveScrollPlanner_respectsSmallAndLargeRequestsAndDetectsNoMovement() {
        val smallPlan = AdaptiveScrollPlanner.planScrollGesture(
            direction = ScrollDirection.DOWN,
            requestedDistancePx = 140,
            widthPx = 1080,
            heightPx = 2400,
            calibrationFactor = 1.0f,
        )
        val largePlan = AdaptiveScrollPlanner.planScrollGesture(
            direction = ScrollDirection.DOWN,
            requestedDistancePx = 1400,
            widthPx = 1080,
            heightPx = 2400,
            calibrationFactor = 1.0f,
        )
        assertTrue("Expected small stroke < 200px but got ${smallPlan.strokeDistancePx}", smallPlan.strokeDistancePx in 90..190)
        assertTrue(largePlan.strokeDistancePx > smallPlan.strokeDistancePx * 4)
        assertTrue(smallPlan.endPxY < smallPlan.startPxY)
        assertTrue(largePlan.endPxY < largePlan.startPxY)

        val unchangedBefore = ScreenUiSnapshot(
            activePackage = "com.example.feed",
            screenContext = "Feed",
            textPositions = mapOf("Item 1" to (500 to 400), "Item 2" to (500 to 800)),
            digest = 12345,
            scrollableBounds = emptyList(),
        )
        val failedCheck = AccessibilityUiMatcher.compareScrollSnapshots(unchangedBefore, unchangedBefore.copy())
        assertFalse(failedCheck.moved)

        val movedAfter = unchangedBefore.copy(
            textPositions = mapOf("Item 1" to (500 to 250), "Item 2" to (500 to 650)),
            digest = 67890,
        )
        val movedCheck = AccessibilityUiMatcher.compareScrollSnapshots(unchangedBefore, movedAfter)
        assertTrue(movedCheck.moved)
        assertEquals(150, movedCheck.estimatedDeltaPx)
    }
}
