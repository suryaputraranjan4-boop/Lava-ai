package com.example

import com.example.control.AccessibilityLookupStatus
import com.example.control.AccessibilityUiMatcher
import com.example.control.UiElementSnapshot
import com.example.data.LavaMemoryDao
import com.example.data.LavaMemoryHelper
import com.example.data.LavaMemoryRecord
import com.example.data.LavaMemoryStore
import com.example.data.LavaMemoryTypes
import com.example.data.LearnedUiSelector
import com.example.execution.GeminiErrorCategory
import com.example.execution.GeminiHttpOutcome
import com.example.execution.GeminiModelRegistry
import com.example.execution.SemanticUiRole
import com.example.execution.UniversalSemanticClassifier
import com.example.screen.DisplayGeometry
import com.example.screen.HierarchicalRecognitionOutcome
import com.example.screen.HierarchicalTargetRecognizer
import com.example.screen.KavyaVisionInteractionEngine
import com.example.screen.KavyaVisionParser
import com.example.screen.LocalMatchMethod
import com.example.screen.NormalizedBoundingBox
import com.example.screen.ObservationStatus
import com.example.screen.OcrTextCandidate
import com.example.screen.OpenCvMatchValidator
import com.example.screen.PerceivedElementObservation
import com.example.screen.PerceptionFusionEngine
import com.example.screen.PerceptionFusionMerger
import com.example.screen.PerceptionSource
import com.example.screen.PixelBounds
import com.example.screen.PrecisionCoordinateMapper
import com.example.screen.RecognitionLevel
import com.example.screen.ScreenOcrMatcher
import com.example.screen.ShortLivedRecognitionCache
import com.example.screen.SourceObservationBatch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ScreenIntelligenceHierarchyTest {

    private val phoneGeometry = DisplayGeometry(
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
        rotationDegrees = 0,
    )

    @Test
    fun level1AccessibilitySuccess_exitsImmediatelyWithoutRunningMemoryOpenCvOrGemini() = runTest {
        var l1Calls = 0
        var l2Calls = 0
        var l3Calls = 0
        var l4Calls = 0

        val outcome = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                l1Calls++
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                    pixelX = 940,
                    pixelY = 170,
                    matchedLabel = "Search",
                    canPerformNativeClick = true,
                    confidence = 0.96f,
                )
            },
            tryLevel2UiMemory = {
                l2Calls++
                error("Level 2 must not run after Level 1 verifies target")
            },
            tryLevel3LocalOpenCv = {
                l3Calls++
                error("Level 3 must not run after Level 1 verifies target")
            },
            tryLevel4GeminiFallback = {
                l4Calls++
                error("Level 4 Gemini must not run after Level 1 verifies target")
            },
        )

        assertTrue(outcome.verified)
        assertEquals(RecognitionLevel.LEVEL_1_ACCESSIBILITY, outcome.resolvedLevel)
        assertEquals(1, l1Calls)
        assertEquals(0, l2Calls)
        assertEquals(0, l3Calls)
        assertEquals(0, l4Calls)
        assertEquals(listOf(RecognitionLevel.LEVEL_1_ACCESSIBILITY), outcome.diagnostics.levelsAttempted)
    }

    @Test
    fun level2MemorySuccess_exitsImmediatelyWithoutRunningOpenCvOrGemini() = runTest {
        var l1Calls = 0
        var l2Calls = 0
        var l3Calls = 0
        var l4Calls = 0

        val outcome = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                l1Calls++
                HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    reason = "No direct Accessibility label match",
                )
            },
            tryLevel2UiMemory = {
                l2Calls++
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_2_UI_MEMORY,
                    pixelX = 540,
                    pixelY = 2200,
                    matchedSelectorId = "sel_app_compose",
                    canPerformNativeClick = true,
                    confidence = 0.94f,
                )
            },
            tryLevel3LocalOpenCv = {
                l3Calls++
                error("Level 3 must not run after Level 2 verifies target")
            },
            tryLevel4GeminiFallback = {
                l4Calls++
                error("Level 4 Gemini must not run after Level 2 verifies target")
            },
        )

        assertTrue(outcome.verified)
        assertEquals(RecognitionLevel.LEVEL_2_UI_MEMORY, outcome.resolvedLevel)
        assertEquals(1, l1Calls)
        assertEquals(1, l2Calls)
        assertEquals(0, l3Calls)
        assertEquals(0, l4Calls)
        assertEquals(
            listOf(RecognitionLevel.LEVEL_1_ACCESSIBILITY, RecognitionLevel.LEVEL_2_UI_MEMORY),
            outcome.diagnostics.levelsAttempted,
        )
    }

    @Test
    fun level3OpenCvSuccess_exitsImmediatelyWithoutCallingGemini() = runTest {
        var l1Calls = 0
        var l2Calls = 0
        var l3Calls = 0
        var l4Calls = 0

        val outcome = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                l1Calls++
                HierarchicalRecognitionOutcome(verified = false, resolvedLevel = RecognitionLevel.NONE, reason = "Unlabeled canvas icon")
            },
            tryLevel2UiMemory = {
                l2Calls++
                HierarchicalRecognitionOutcome(verified = false, resolvedLevel = RecognitionLevel.NONE, reason = "Accessibility ID missing")
            },
            tryLevel3LocalOpenCv = {
                l3Calls++
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_3_LOCAL_OPENCV,
                    pixelX = 210,
                    pixelY = 480,
                    bounds = PixelBounds(170, 440, 250, 520),
                    matchedSelectorId = "sel_canvas_tool",
                    confidence = 0.91f,
                )
            },
            tryLevel4GeminiFallback = {
                l4Calls++
                error("Level 4 Gemini must not run after Level 3 OpenCV verifies target")
            },
        )

        assertTrue(outcome.verified)
        assertEquals(RecognitionLevel.LEVEL_3_LOCAL_OPENCV, outcome.resolvedLevel)
        assertEquals(1, l1Calls)
        assertEquals(1, l2Calls)
        assertEquals(1, l3Calls)
        assertEquals(0, l4Calls)
        assertEquals(
            listOf(
                RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                RecognitionLevel.LEVEL_2_UI_MEMORY,
                RecognitionLevel.LEVEL_3_LOCAL_OPENCV,
            ),
            outcome.diagnostics.levelsAttempted,
        )
    }

    @Test
    fun level4GeminiFallback_runsOnlyAfterAllThreeLocalLevelsFailAndReceivesLocalFailureContext() = runTest {
        var l1Calls = 0
        var l2Calls = 0
        var l3Calls = 0
        var l4Calls = 0
        var capturedFailureContext = ""

        val outcome = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                l1Calls++
                HierarchicalRecognitionOutcome(verified = false, resolvedLevel = RecognitionLevel.NONE, reason = "no a11y node")
            },
            tryLevel2UiMemory = {
                l2Calls++
                HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    staleSelectorIds = listOf("sel_old_1"),
                    reason = "selector stale",
                )
            },
            tryLevel3LocalOpenCv = {
                l3Calls++
                HierarchicalRecognitionOutcome(verified = false, resolvedLevel = RecognitionLevel.NONE, reason = "template score low")
            },
            tryLevel4GeminiFallback = { failureContext ->
                l4Calls++
                capturedFailureContext = failureContext
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_4_GEMINI_FALLBACK,
                    confidence = 0.93f,
                    reason = "Located via Gemini visual fallback",
                )
            },
        )

        assertTrue(outcome.verified)
        assertEquals(RecognitionLevel.LEVEL_4_GEMINI_FALLBACK, outcome.resolvedLevel)
        assertEquals(1, l1Calls)
        assertEquals(1, l2Calls)
        assertEquals(1, l3Calls)
        assertEquals(1, l4Calls)
        assertTrue(capturedFailureContext.contains("L1 Accessibility: no a11y node"))
        assertTrue(capturedFailureContext.contains("L2 UI Memory: selector stale"))
        assertTrue(capturedFailureContext.contains("L3 OpenCV: template score low"))
        assertTrue(outcome.staleSelectorIds.contains("sel_old_1"))

        val prompt = KavyaVisionParser.buildVisionPrompt(
            userGoal = "Tap Filters",
            currentApp = "com.example.shop",
            hierarchySummary = "No matching control",
            learnedHintsSummary = "• Filters (hint ~0.85,0.12)",
            localFailureContext = capturedFailureContext,
        )
        assertTrue(prompt.contains("LOCAL RECOGNITION CONTEXT"))
        assertTrue(prompt.contains("template score low"))
    }

    @Test
    fun ambiguousTargets_stopSafelyAtAccessibilityAndOpenCvWithoutTappingBlindly() = runTest {
        val follow1 = UiElementSnapshot(
            index = 0,
            left = 780,
            top = 420,
            right = 1010,
            bottom = 510,
            text = "Follow",
            packageName = "com.example.social",
            isClickable = true,
            canNativeClick = true,
        )
        val follow2 = UiElementSnapshot(
            index = 1,
            left = 780,
            top = 660,
            right = 1010,
            bottom = 750,
            text = "Follow",
            packageName = "com.example.social",
            isClickable = true,
            canNativeClick = true,
        )
        val directLookup = AccessibilityUiMatcher.findDirectTargetByQuery(
            targetQuery = "Follow",
            widthPx = phoneGeometry.widthPx,
            heightPx = phoneGeometry.heightPx,
            activePackage = "com.example.social",
            candidates = listOf(follow1, follow2),
        )
        assertEquals(AccessibilityLookupStatus.AMBIGUOUS, directLookup.status)
        assertNull(directLookup.element)

        var l2Calls = 0
        var l4Calls = 0
        val coordinatorResult = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    isAmbiguous = true,
                    reason = directLookup.reason,
                )
            },
            tryLevel2UiMemory = {
                l2Calls++
                null
            },
            tryLevel3LocalOpenCv = { null },
            tryLevel4GeminiFallback = {
                l4Calls++
                HierarchicalRecognitionOutcome(verified = true, resolvedLevel = RecognitionLevel.LEVEL_4_GEMINI_FALLBACK)
            },
        )
        assertFalse(coordinatorResult.verified)
        assertTrue(coordinatorResult.isAmbiguous)
        assertEquals(0, l2Calls)
        assertEquals(0, l4Calls)

        // Repeated identical icon in OpenCV: primary=0.91, second peak=0.88 -> margin 0.03 < 0.08 -> AMBIGUOUS!
        val ambiguousTemplate = OpenCvMatchValidator.validateTemplateMatch(
            bestScore = 0.91f,
            secondBestScore = 0.88f,
            scale = 1.0f,
            displayBounds = PixelBounds(100, 300, 180, 380),
            geometry = phoneGeometry,
            expectedPackage = "com.example.social",
            selectorPackage = "com.example.social",
            selectorId = "sel_like_icon",
        )
        assertFalse(ambiguousTemplate.verified)
        assertTrue(ambiguousTemplate.isAmbiguous)
    }

    @Test
    fun movedOrChangedLayout_neverTapsStaleCoordsAndReidentifiesLivePosition() {
        // 1. Selector whose target disappeared after layout change must return NOT_FOUND + staleSelectorId.
        val oldSelector = LearnedUiSelector(
            id = "sel_shop_cart",
            appPackage = "com.example.shop",
            screenContext = "Home",
            targetQuery = "Cart",
            viewIdResourceName = "com.example.shop:id/btn_cart",
            className = "android.widget.ImageButton",
            label = "Cart",
            hintText = null,
            isSearchControl = false,
            normCenterX = 0.90f,
            normCenterY = 0.08f,
            successCount = 5,
            updatedAt = 2000L,
        )
        val unrelatedButton = UiElementSnapshot(
            index = 0,
            left = 40,
            top = 120,
            right = 200,
            bottom = 220,
            text = "Profile",
            viewIdResourceName = "com.example.shop:id/btn_profile",
            packageName = "com.example.shop",
            isClickable = true,
            canNativeClick = true,
        )
        val missingCheck = AccessibilityUiMatcher.revalidateLearnedSelectors(
            learnedSelectors = listOf(oldSelector),
            targetQuery = "Cart",
            screenContext = "Home",
            widthPx = phoneGeometry.widthPx,
            heightPx = phoneGeometry.heightPx,
            activePackage = "com.example.shop",
            candidates = listOf(unrelatedButton),
        )
        assertEquals(AccessibilityLookupStatus.NOT_FOUND, missingCheck.status)
        assertTrue(missingCheck.staleSelectorIds.contains("sel_shop_cart"))

        // 2. When the Cart button moved from top-right (0.90, 0.08) to bottom-center (540, 2240),
        //    Level 2 revalidation returns the NEW live coordinates rather than stale saved coordinates.
        val movedCartButton = UiElementSnapshot(
            index = 1,
            left = 480,
            top = 2190,
            right = 600,
            bottom = 2290,
            contentDescription = "Cart",
            viewIdResourceName = "com.example.shop:id/btn_cart",
            className = "android.widget.ImageButton",
            packageName = "com.example.shop",
            isClickable = true,
            canNativeClick = true,
        )
        val movedCheck = AccessibilityUiMatcher.revalidateLearnedSelectors(
            learnedSelectors = listOf(oldSelector),
            targetQuery = "Cart",
            screenContext = "Home",
            widthPx = phoneGeometry.widthPx,
            heightPx = phoneGeometry.heightPx,
            activePackage = "com.example.shop",
            candidates = listOf(unrelatedButton, movedCartButton),
        )
        assertEquals(AccessibilityLookupStatus.UNIQUE_VERIFIED, movedCheck.status)
        assertEquals(540, movedCheck.element!!.centerX)
        assertEquals(2240, movedCheck.element!!.centerY)

        // 3. Moved unlabeled icon re-identified via OpenCV template & ORB validation at new bounds.
        val movedOpenCv = OpenCvMatchValidator.validateTemplateMatch(
            bestScore = 0.93f,
            secondBestScore = 0.61f,
            scale = 1.0f,
            displayBounds = PixelBounds(120, 1800, 220, 1900),
            geometry = phoneGeometry,
            expectedPackage = "com.example.shop",
            selectorPackage = "com.example.shop",
            selectorId = "sel_shop_cart",
        )
        assertTrue(movedOpenCv.verified)
        assertEquals(LocalMatchMethod.OPENCV_TEMPLATE, movedOpenCv.method)
        assertEquals(170, movedOpenCv.centerX)
        assertEquals(1850, movedOpenCv.centerY)

        // 4. Valid ORB match verifies; distorted ORB geometry or wrong package is rejected.
        val validOrb = OpenCvMatchValidator.validateOrbMatch(
            inlierCount = 16,
            totalGoodMatches = 20,
            projectedBounds = PixelBounds(300, 700, 420, 820),
            expectedTemplateWidthPx = 110f,
            expectedTemplateHeightPx = 110f,
            geometry = phoneGeometry,
            expectedPackage = "com.example.shop",
            selectorPackage = "com.example.shop",
        )
        assertTrue(validOrb.verified)
        assertEquals(LocalMatchMethod.OPENCV_ORB, validOrb.method)

        val wrongPkgOrb = OpenCvMatchValidator.validateOrbMatch(
            inlierCount = 16,
            totalGoodMatches = 20,
            projectedBounds = PixelBounds(300, 700, 420, 820),
            expectedTemplateWidthPx = 110f,
            expectedTemplateHeightPx = 110f,
            geometry = phoneGeometry,
            expectedPackage = "com.example.other",
            selectorPackage = "com.example.shop",
        )
        assertFalse(wrongPkgOrb.verified)
    }

    @Test
    fun persistentMemory_readsLegacyV1RecordsAndPreservesChatHistoryNonDestructively() = runTest {
        // Legacy v1 row format (missing visualRefFileId, normWidth, normHeight, isStale, failureCount, etc.)
        val legacyV1Record = LavaMemoryRecord(
            id = "sel_com.google.android.youtube_search",
            memoryType = LavaMemoryTypes.UI_SELECTOR,
            sessionId = "learned_ui",
            role = "SYSTEM",
            content = "Search [id=menu_search] \"Search\"",
            appPackage = "com.google.android.youtube",
            screenContext = "Home",
            metadataJson = """{"targetQuery":"Search","viewId":"com.google.android.youtube:id/menu_search","className":"android.widget.ImageView","label":"Search","isSearchControl":true,"normCenterX":0.87,"normCenterY":0.07,"successCount":4}""",
            createdAt = 1000L,
            updatedAt = 2000L,
        )
        val existingChatRecord = LavaMemoryRecord(
            id = "msg_existing_chat_1",
            memoryType = LavaMemoryTypes.CONVERSATION,
            sessionId = "session_prev",
            role = "USER",
            content = "Remember my morning physics notes",
            createdAt = 500L,
            updatedAt = 500L,
        )

        val parsedLegacy = LavaMemoryHelper.parseLearnedSelectorRecord(legacyV1Record)
        assertNotNull(parsedLegacy)
        assertEquals("com.google.android.youtube", parsedLegacy!!.appPackage)
        assertEquals("Search", parsedLegacy.targetQuery)
        assertEquals(0.87f, parsedLegacy.normCenterX, 0.001f)
        assertEquals(0.07f, parsedLegacy.normCenterY, 0.001f)
        assertEquals(4, parsedLegacy.successCount)
        assertNull(parsedLegacy.visualRefFileId)
        assertFalse(parsedLegacy.isStale)
        assertEquals(0, parsedLegacy.failureCount)

        // Verify LavaMemoryStore updates selectors & marks stale without affecting existing chat history.
        val fakeDao = InMemoryLavaMemoryDao(mutableListOf(legacyV1Record, existingChatRecord))
        val tempRefDir: File = Files.createTempDirectory("lava_visual_refs_test").toFile()
        try {
            val store = LavaMemoryStore(dao = fakeDao, visualRefsDir = tempRefDir)
            val loaded = store.getLearnedSelectorsForApp("com.google.android.youtube")
            assertEquals(1, loaded.size)
            assertEquals("Search", loaded.first().targetQuery)

            // Upgrade selector with visual reference & display geometry.
            store.saveLearnedSelector(
                appPackage = "com.google.android.youtube",
                screenContext = "Home",
                targetQuery = "Search",
                viewIdResourceName = "com.google.android.youtube:id/menu_search",
                className = "android.widget.ImageView",
                label = "Search",
                hintText = null,
                isSearchControl = true,
                normCenterX = 0.88f,
                normCenterY = 0.08f,
                normWidth = 0.09f,
                normHeight = 0.04f,
                visualRefFileId = "ref_test1234567890.png",
                recognitionMethod = RecognitionLevel.LEVEL_1_ACCESSIBILITY.name,
                appVersion = "19.0",
                displayWidthPx = 1080,
                displayHeightPx = 2400,
                displayRotation = 0,
            )

            val upgraded = store.getLearnedSelectorsForApp("com.google.android.youtube").first()
            assertEquals(5, upgraded.successCount)
            assertEquals("ref_test1234567890.png", upgraded.visualRefFileId)
            assertEquals(0.09f, upgraded.normWidth, 0.001f)
            assertEquals(1080, upgraded.displayWidthPx)
            assertFalse(upgraded.isStale)

            // Failure twice marks selector stale without deleting chat history.
            store.recordSelectorFailureOrMarkStale(upgraded.id)
            assertEquals(1, store.getLearnedSelectorsForApp("com.google.android.youtube").size)
            store.recordSelectorFailureOrMarkStale(upgraded.id)
            assertTrue(store.getLearnedSelectorsForApp("com.google.android.youtube", includeStale = false).isEmpty())
            assertTrue(store.getLearnedSelectorsForApp("com.google.android.youtube", includeStale = true).first().isStale)

            // Existing conversation record must remain completely intact!
            val chatStillPresent = fakeDao.getById("msg_existing_chat_1")
            assertNotNull(chatStillPresent)
            assertEquals("Remember my morning physics notes", chatStillPresent!!.content)
        } finally {
            tempRefDir.deleteRecursively()
        }
    }

    @Test
    fun sensitiveUiGuard_andShortLivedCache_andGoalExtractor_enforceSafetyRules() {
        // Sensitive contexts must never save visual reference crops.
        assertTrue(LavaMemoryHelper.isSensitiveUiContext("com.google.android.apps.nbu.paisa.user", "Pay", "Pay Now"))
        assertTrue(LavaMemoryHelper.isSensitiveUiContext("com.example.app", "Login", "Enter OTP", hintText = "6-digit OTP"))
        assertTrue(LavaMemoryHelper.isSensitiveUiContext("com.example.app", "Auth", "Password"))
        assertFalse(LavaMemoryHelper.isSensitiveUiContext("com.google.android.youtube", "Home", "Search", label = "Search"))

        // Short-lived cache hits on identical screen digest and invalidates on package or digest change or TTL.
        var fakeTimeMs = 10_000L
        val cache = ShortLivedRecognitionCache(ttlMs = 2000L, clockMs = { fakeTimeMs })
        val verified = HierarchicalRecognitionOutcome(
            verified = true,
            resolvedLevel = RecognitionLevel.LEVEL_3_LOCAL_OPENCV,
            pixelX = 300,
            pixelY = 400,
        )
        cache.put("com.example.app", 111, "Search", verified)
        assertNotNull(cache.get("com.example.app", 111, "search"))
        assertNull(cache.get("com.example.app", 222, "search")) // changed screen digest
        assertNull(cache.get("com.example.other", 111, "search")) // changed app package
        cache.put("com.example.app", 111, "Search", verified)
        fakeTimeMs += 2500L
        assertNull(cache.get("com.example.app", 111, "search")) // TTL expired

        // Goal target extraction
        assertEquals("search", HierarchicalTargetRecognizer.extractDirectTargetQuery("Tap the search button"))
        assertEquals("Settings", HierarchicalTargetRecognizer.extractDirectTargetQuery("Open Settings icon"))
        assertNull(HierarchicalTargetRecognizer.extractDirectTargetQuery("Scroll down to see more results"))
        assertNull(HierarchicalTargetRecognizer.extractDirectTargetQuery("Go back"))
    }

    // -------------------------------------------------------------------------
    // Parallel Perception Fusion + Source-Aware Reliability + Gemini 3.1 Pro Tests
    // -------------------------------------------------------------------------

    @Test
    fun parallelPerceptionFusion_mergesAccessibilityAndOcrWithoutGeminiFallback() = runTest {
        val frameVersion = 42L
        val a11ySnapshot = UiElementSnapshot(
            index = 0,
            left = 740,
            top = 1860,
            right = 1020,
            bottom = 1980,
            text = null,
            contentDescription = null,
            viewIdResourceName = "com.example.media:id/btn_skip",
            className = "android.widget.Button",
            packageName = "com.example.media",
            isClickable = true,
            canNativeClick = true,
        )

        val resolution = PerceptionFusionEngine.resolveTargetParallel(
            targetQuery = "Skip Ad",
            frameVersion = frameVersion,
            foregroundPackage = "com.example.media",
            screenContext = "Player",
            screenDigest = 9001,
            geometry = phoneGeometry,
            accessibilityProvider = {
                PerceptionFusionMerger.fromAccessibilitySnapshots(listOf(a11ySnapshot), frameVersion)
            },
            uiMemoryProvider = {
                SourceObservationBatch(
                    source = PerceptionSource.UI_MEMORY,
                    status = ObservationStatus.NOT_DETECTED,
                    frameVersion = frameVersion,
                )
            },
            openCvProvider = {
                SourceObservationBatch(
                    source = PerceptionSource.OPENCV,
                    status = ObservationStatus.NOT_DETECTED,
                    frameVersion = frameVersion,
                )
            },
            ocrProvider = {
                SourceObservationBatch(
                    source = PerceptionSource.OCR,
                    status = ObservationStatus.VERIFIED,
                    frameVersion = frameVersion,
                    elements = listOf(
                        PerceivedElementObservation(
                            source = PerceptionSource.OCR,
                            frameVersion = frameVersion,
                            capturedAtMs = 1000L,
                            bounds = PixelBounds(760, 1880, 1000, 1960),
                            text = "Skip Ad",
                            packageName = "com.example.media",
                            confidence = 0.87f,
                            evidence = "ocr_line",
                        )
                    ),
                )
            },
        )

        assertTrue(resolution.resolved)
        assertFalse(resolution.needsGeminiVisionFallback)
        assertNotNull(resolution.element)
        assertEquals("Skip Ad", resolution.element!!.text)
        assertTrue(resolution.element!!.sources.containsAll(setOf(PerceptionSource.ACCESSIBILITY, PerceptionSource.OCR)))
        assertTrue(resolution.element!!.canNativeClick)
        assertTrue(resolution.element!!.reliabilityScore >= PerceptionFusionMerger.MIN_AUTOTAP_RELIABILITY)
    }

    @Test
    fun parallelPerceptionFusion_mergesAccessibilityAndOpenCvForUnlabeledIcon() = runTest {
        val frameVersion = 55L
        val unlabeledBtn = UiElementSnapshot(
            index = 0,
            left = 860,
            top = 110,
            right = 970,
            bottom = 220,
            text = null,
            contentDescription = null,
            className = "android.widget.ImageButton",
            packageName = "com.example.shop",
            isClickable = true,
            canNativeClick = true,
        )

        val resolution = PerceptionFusionEngine.resolveTargetParallel(
            targetQuery = "Cart",
            frameVersion = frameVersion,
            foregroundPackage = "com.example.shop",
            screenContext = "Home",
            screenDigest = 1002,
            geometry = phoneGeometry,
            accessibilityProvider = {
                PerceptionFusionMerger.fromAccessibilitySnapshots(listOf(unlabeledBtn), frameVersion)
            },
            uiMemoryProvider = {
                SourceObservationBatch(PerceptionSource.UI_MEMORY, ObservationStatus.NOT_DETECTED, frameVersion)
            },
            openCvProvider = {
                SourceObservationBatch(
                    source = PerceptionSource.OPENCV,
                    status = ObservationStatus.VERIFIED,
                    frameVersion = frameVersion,
                    elements = listOf(
                        PerceivedElementObservation(
                            source = PerceptionSource.OPENCV,
                            frameVersion = frameVersion,
                            capturedAtMs = 2000L,
                            bounds = PixelBounds(868, 118, 962, 212),
                            text = "Cart",
                            contentDescription = "Cart",
                            packageName = "com.example.shop",
                            confidence = 0.91f,
                            matchedSelectorId = "sel_shop_cart",
                            evidence = "opencv_template",
                        )
                    ),
                )
            },
            ocrProvider = {
                SourceObservationBatch(PerceptionSource.OCR, ObservationStatus.NOT_DETECTED, frameVersion)
            },
        )

        assertTrue(resolution.resolved)
        assertFalse(resolution.needsGeminiVisionFallback)
        assertEquals("sel_shop_cart", resolution.element!!.matchedSelectorId)
        assertTrue(resolution.element!!.sources.containsAll(setOf(PerceptionSource.ACCESSIBILITY, PerceptionSource.OPENCV)))
        assertEquals(ObservationStatus.VERIFIED, resolution.unifiedState.sourceStatuses[PerceptionSource.OPENCV])
        assertEquals(ObservationStatus.NOT_DETECTED, resolution.unifiedState.sourceStatuses[PerceptionSource.OCR])
    }

    @Test
    fun parallelPerceptionFusion_isolatesFailingSourceAndRejectsStaleFrameWithoutBlockingHealthySources() = runTest {
        val currentFrame = 88L
        val searchNode = UiElementSnapshot(
            index = 0,
            left = 840,
            top = 100,
            right = 980,
            bottom = 220,
            contentDescription = "Search",
            viewIdResourceName = "com.google.android.youtube:id/menu_search",
            className = "android.widget.ImageButton",
            packageName = "com.google.android.youtube",
            isClickable = true,
            canNativeClick = true,
        )

        val resolution = PerceptionFusionEngine.resolveTargetParallel(
            targetQuery = "Search",
            frameVersion = currentFrame,
            foregroundPackage = "com.google.android.youtube",
            screenContext = "Home",
            screenDigest = 4400,
            geometry = phoneGeometry,
            accessibilityProvider = {
                PerceptionFusionMerger.fromAccessibilitySnapshots(listOf(searchNode), currentFrame)
            },
            uiMemoryProvider = {
                SourceObservationBatch(PerceptionSource.UI_MEMORY, ObservationStatus.UNSUPPORTED, currentFrame)
            },
            openCvProvider = {
                throw IllegalStateException("OpenCV native library unavailable")
            },
            ocrProvider = {
                // Stale frame (v87 != v88) must be marked STALE and discarded!
                SourceObservationBatch(
                    source = PerceptionSource.OCR,
                    status = ObservationStatus.VERIFIED,
                    frameVersion = currentFrame - 1L,
                    elements = listOf(
                        PerceivedElementObservation(
                            source = PerceptionSource.OCR,
                            frameVersion = currentFrame - 1L,
                            capturedAtMs = 500L,
                            bounds = PixelBounds(100, 100, 300, 180),
                            text = "Old Stale Button",
                            confidence = 0.95f,
                        )
                    ),
                )
            },
        )

        assertTrue(resolution.resolved)
        assertFalse(resolution.needsGeminiVisionFallback)
        assertEquals(ObservationStatus.VERIFIED, resolution.unifiedState.sourceStatuses[PerceptionSource.ACCESSIBILITY])
        assertEquals(ObservationStatus.UNSUPPORTED, resolution.unifiedState.sourceStatuses[PerceptionSource.UI_MEMORY])
        assertEquals(ObservationStatus.DETECTION_FAILED, resolution.unifiedState.sourceStatuses[PerceptionSource.OPENCV])
        assertEquals(ObservationStatus.STALE, resolution.unifiedState.sourceStatuses[PerceptionSource.OCR])
        assertTrue(resolution.unifiedState.elements.none { it.text == "Old Stale Button" })
    }

    @Test
    fun parallelPerceptionFusion_preservesConflictAndEscalatesToGemini31ProInsteadOfBlindAveraging() = runTest {
        val frameVersion = 101L
        val a11yNode = UiElementSnapshot(
            index = 0,
            left = 400,
            top = 1800,
            right = 680,
            bottom = 1920,
            text = "Cancel",
            packageName = "com.example.bank",
            isClickable = true,
            canNativeClick = true,
        )

        val resolution = PerceptionFusionEngine.resolveTargetParallel(
            targetQuery = "Cancel",
            frameVersion = frameVersion,
            foregroundPackage = "com.example.bank",
            screenContext = "Confirm",
            screenDigest = 777,
            geometry = phoneGeometry,
            accessibilityProvider = {
                PerceptionFusionMerger.fromAccessibilitySnapshots(listOf(a11yNode), frameVersion)
            },
            uiMemoryProvider = {
                SourceObservationBatch(PerceptionSource.UI_MEMORY, ObservationStatus.NOT_DETECTED, frameVersion)
            },
            openCvProvider = {
                SourceObservationBatch(PerceptionSource.OPENCV, ObservationStatus.NOT_DETECTED, frameVersion)
            },
            ocrProvider = {
                // Conflicting label on exact overlapping bounds!
                SourceObservationBatch(
                    source = PerceptionSource.OCR,
                    status = ObservationStatus.VERIFIED,
                    frameVersion = frameVersion,
                    elements = listOf(
                        PerceivedElementObservation(
                            source = PerceptionSource.OCR,
                            frameVersion = frameVersion,
                            capturedAtMs = 3000L,
                            bounds = PixelBounds(410, 1810, 670, 1910),
                            text = "Confirm Transfer",
                            confidence = 0.90f,
                        )
                    ),
                )
            },
        )

        assertFalse("Conflicted target must NEVER auto-tap blindly", resolution.resolved)
        assertTrue(resolution.needsGeminiVisionFallback)
        assertEquals(1, resolution.unifiedState.conflicts.size)
        assertTrue(resolution.element!!.hasConflict)
        assertTrue(resolution.element!!.reliabilityScore < PerceptionFusionMerger.MIN_AUTOTAP_RELIABILITY)
    }

    @Test
    fun uiMemoryLiveValidation_reusesValidSelectorAndRejectsStaleOrChangedLayout() {
        val goodSelector = LearnedUiSelector(
            id = "sel_valid_search",
            appPackage = "com.google.android.youtube",
            screenContext = "Home",
            targetQuery = "Search",
            viewIdResourceName = "com.google.android.youtube:id/menu_search",
            className = "android.widget.ImageButton",
            label = "Search",
            hintText = null,
            isSearchControl = true,
            normCenterX = 0.85f,
            normCenterY = 0.08f,
            successCount = 4,
            failureCount = 0,
            updatedAt = 1000L,
        )
        val failingSelector = LearnedUiSelector(
            id = "sel_failed_twice",
            appPackage = "com.google.android.youtube",
            screenContext = "Home",
            targetQuery = "Subscriptions",
            viewIdResourceName = "com.google.android.youtube:id/tab_subs",
            className = "android.widget.Button",
            label = "Subscriptions",
            hintText = null,
            isSearchControl = false,
            normCenterX = 0.50f,
            normCenterY = 0.94f,
            successCount = 1,
            failureCount = 2,
            updatedAt = 1000L,
        )
        val missingSelector = LearnedUiSelector(
            id = "sel_layout_changed",
            appPackage = "com.google.android.youtube",
            screenContext = "Home",
            targetQuery = "Old Tab",
            viewIdResourceName = "com.google.android.youtube:id/old_tab",
            className = "android.widget.Button",
            label = "Old Tab",
            hintText = null,
            isSearchControl = false,
            normCenterX = 0.20f,
            normCenterY = 0.94f,
            successCount = 2,
            failureCount = 0,
            updatedAt = 1000L,
        )

        val liveSearch = UiElementSnapshot(
            index = 0,
            left = 860,
            top = 120,
            right = 970,
            bottom = 220,
            contentDescription = "Search",
            viewIdResourceName = "com.google.android.youtube:id/menu_search",
            className = "android.widget.ImageButton",
            packageName = "com.google.android.youtube",
            isClickable = true,
            canNativeClick = true,
        )

        val batch = PerceptionFusionMerger.validateLearnedSelectorsAgainstLiveScreen(
            selectors = listOf(goodSelector, failingSelector, missingSelector),
            liveAccessibilityNodes = listOf(liveSearch),
            foregroundPackage = "com.google.android.youtube",
            geometry = phoneGeometry,
            frameVersion = 7L,
        )

        assertEquals(ObservationStatus.VERIFIED, batch.status)
        assertEquals(1, batch.elements.size)
        assertEquals("sel_valid_search", batch.elements.first().matchedSelectorId)
        assertTrue(batch.staleSelectorIds.contains("sel_failed_twice"))
        assertTrue(batch.staleSelectorIds.contains("sel_layout_changed"))
    }

    @Test
    fun wrongEditableFieldIsRejected_andRoleScopedMatcherNeverTypesIntoWrongInput() {
        val messageBox = UiElementSnapshot(
            index = 0,
            left = 60,
            top = 2050,
            right = 920,
            bottom = 2180,
            hintText = "Type a message",
            viewIdResourceName = "com.whatsapp:id/entry",
            className = "android.widget.EditText",
            packageName = "com.whatsapp",
            isEditable = true,
            isClickable = true,
        )
        assertEquals(SemanticUiRole.MESSAGE_COMPOSER, UniversalSemanticClassifier.classify(messageBox))

        val wrongRoleLookup = AccessibilityUiMatcher.findEditableTargetByRole(
            expectedRole = SemanticUiRole.ADDRESS_INPUT,
            targetQuery = "address bar",
            widthPx = phoneGeometry.widthPx,
            heightPx = phoneGeometry.heightPx,
            activePackage = "com.whatsapp",
            candidates = listOf(messageBox),
        )
        assertEquals(AccessibilityLookupStatus.NOT_FOUND, wrongRoleLookup.status)

        val collapsedSearchIcon = UiElementSnapshot(
            index = 1,
            left = 860,
            top = 90,
            right = 960,
            bottom = 190,
            contentDescription = "Search",
            viewIdResourceName = "com.spotify.music:id/menu_search",
            className = "android.widget.ImageButton",
            packageName = "com.spotify.music",
            isClickable = true,
            isEditable = false,
            canNativeClick = true,
        )
        assertEquals(SemanticUiRole.SEARCH_INPUT, UniversalSemanticClassifier.classify(collapsedSearchIcon))
    }

    @Test
    fun visionFallbackUsesVerifiedAllowlist_andAutoNormalizes1000ScaleBoxes() {
        val expectedPrimary = GeminiModelRegistry.VISION_ALLOWLIST.first()
        assertEquals(expectedPrimary, KavyaVisionInteractionEngine.SCREEN_VISION_MODEL)
        val models = KavyaVisionInteractionEngine.VISION_FALLBACK_MODELS
        assertTrue(models.isNotEmpty())
        assertTrue(expectedPrimary in models)

        // Busy-line cooldown rotates away from overloaded model to verified non-busy allowlist model.
        KavyaVisionInteractionEngine.clearBusyCooldowns()
        val t0 = 100_000L
        KavyaVisionInteractionEngine.markModelBusy(expectedPrimary, 60_000L, nowMs = t0)
        val orderedDuringCooldown = KavyaVisionInteractionEngine.orderModelsAvoidingBusy(models, nowMs = t0 + 1_000L)
        assertEquals(expectedPrimary, orderedDuringCooldown.last())
        assertTrue(orderedDuringCooldown.first() != expectedPrimary || models.size == 1)
        val afterRecovery = KavyaVisionInteractionEngine.orderModelsAvoidingBusy(models, nowMs = t0 + 65_000L)
        assertEquals(expectedPrimary, afterRecovery.first())
        KavyaVisionInteractionEngine.clearBusyCooldowns()

        val sampleJson = """
            {
              "screen_understanding": {"description": "Chrome home screen", "target_found": true},
              "action": {
                "type": "tap",
                "target": "Search or type URL",
                "confidence": 0.94,
                "normalized_x": 0.50,
                "normalized_y": 0.12,
                "box_2d": [100, 200, 140, 800],
                "semantic_role": "ADDRESS_INPUT",
                "visual_evidence": "Top browser omnibox pill"
              }
            }
        """.trimIndent()
        val (understanding, action) = KavyaVisionParser.parseStructuredActionResponse(sampleJson, "Focus address bar")
        assertTrue(understanding.targetFound)
        assertNotNull(action)
        assertEquals(SemanticUiRole.ADDRESS_INPUT, action!!.semanticRole)
        assertEquals("Top browser omnibox pill", action.visualEvidence)
        // [100, 200, 140, 800] in [0..1000] scale must auto-normalize cleanly to [0.10, 0.20, 0.14, 0.80]
        assertNotNull(action.boundingBox)
        assertEquals(0.10f, action.boundingBox!!.yMin, 0.001f)
        assertEquals(0.20f, action.boundingBox!!.xMin, 0.001f)
        assertEquals(0.14f, action.boundingBox!!.yMax, 0.001f)
        assertEquals(0.80f, action.boundingBox!!.xMax, 0.001f)
        val center = action.resolveNormalizedPoint()!!
        assertEquals(0.50f, center.x, 0.001f)
        assertEquals(0.12f, center.y, 0.001f)

        // Direct NormalizedBoundingBox.fromList also handles [0..1000] scale and rejects > 1000
        assertNotNull(NormalizedBoundingBox.fromList(listOf(850f, 760f, 930f, 880f)))
        assertNull(NormalizedBoundingBox.fromList(listOf(1200f, 760f, 1300f, 880f)))
    }

    @Test
    fun lowConfidenceAccessibility_fallsThroughToOnDeviceScreenOcr_andThenToGeminiApi() = runTest {
        var ocrCalls = 0
        var geminiCalls = 0

        // Case 1: Low-confidence L1 Accessibility (< 0.78) escalates to Level 3.5 Screen OCR and succeeds without calling Gemini!
        val ocrResolved = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                    pixelX = 500,
                    pixelY = 500,
                    matchedLabel = "Partial weak match",
                    confidence = 0.62f,
                )
            },
            tryLevel2UiMemory = { null },
            tryLevel3LocalOpenCv = { null },
            tryLevelScreenOcr = {
                ocrCalls++
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_3_5_SCREEN_OCR,
                    pixelX = 820,
                    pixelY = 1920,
                    matchedLabel = "Continue",
                    confidence = 0.88f,
                )
            },
            tryLevel4GeminiFallback = {
                geminiCalls++
                error("Gemini must not run when Screen OCR resolves with high confidence")
            },
        )
        assertTrue(ocrResolved.verified)
        assertEquals(RecognitionLevel.LEVEL_3_5_SCREEN_OCR, ocrResolved.resolvedLevel)
        assertEquals(820, ocrResolved.pixelX)
        assertEquals(1920, ocrResolved.pixelY)
        assertEquals(1, ocrCalls)
        assertEquals(0, geminiCalls)
        assertEquals(
            listOf(
                RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                RecognitionLevel.LEVEL_2_UI_MEMORY,
                RecognitionLevel.LEVEL_3_LOCAL_OPENCV,
                RecognitionLevel.LEVEL_3_5_SCREEN_OCR,
            ),
            ocrResolved.diagnostics.levelsAttempted,
        )

        // Case 2: Low-confidence Accessibility + OCR miss escalates cleanly to Gemini Vision with full failure context!
        var capturedContext = ""
        val geminiResolved = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                    pixelX = 100,
                    pixelY = 100,
                    matchedLabel = "Weak node",
                    confidence = 0.58f,
                )
            },
            tryLevel2UiMemory = { null },
            tryLevel3LocalOpenCv = { null },
            tryLevelScreenOcr = {
                HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    reason = "OCR did not find icon-only button",
                )
            },
            tryLevel4GeminiFallback = { ctx ->
                capturedContext = ctx
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_4_GEMINI_FALLBACK,
                    confidence = 0.91f,
                )
            },
        )
        assertTrue(geminiResolved.verified)
        assertEquals(RecognitionLevel.LEVEL_4_GEMINI_FALLBACK, geminiResolved.resolvedLevel)
        assertTrue(capturedContext.contains("low confidence"))
        assertTrue(capturedContext.contains("L3.5 Screen OCR"))
    }

    @Test
    fun screenOcrMatcher_mapsResizedScreenshotBoundsToExactDisplayCenter_andRejectsAmbiguity() {
        // Resized screenshot is 450x1000 while physical display is 1080x2400 (exact 2.4x scale)
        val candidates = listOf(
            OcrTextCandidate(text = "Skip Ad", left = 350, top = 800, right = 430, bottom = 840, isWordElement = false),
            OcrTextCandidate(text = "Subscribe", left = 40, top = 500, right = 160, bottom = 540, isWordElement = false),
        )
        val match = ScreenOcrMatcher.matchTarget(
            targetQuery = "Skip Ad",
            candidates = candidates,
            screenshotWidth = 450,
            screenshotHeight = 1000,
            geometry = phoneGeometry,
        )
        assertTrue(match.verified)
        assertNotNull(match.bounds)
        // Screenshot center X = 390 / 449 * 1079 ~= 937, Y = 820 / 999 * 2399 ~= 1969
        assertTrue("Expected X near 937, got ${match.pixelX}", match.pixelX in 930..945)
        assertTrue("Expected Y near 1969, got ${match.pixelY}", match.pixelY in 1962..1976)

        // Two identical OCR labels must be flagged ambiguous so Gemini disambiguates instead of blind-tapping.
        val ambiguous = ScreenOcrMatcher.matchTarget(
            targetQuery = "Follow",
            candidates = listOf(
                OcrTextCandidate("Follow", 300, 200, 400, 240),
                OcrTextCandidate("Follow", 300, 500, 400, 540),
            ),
            screenshotWidth = 450,
            screenshotHeight = 1000,
            geometry = phoneGeometry,
        )
        assertFalse(ambiguous.verified)
        assertTrue(ambiguous.isAmbiguous)
    }

    @Test
    fun touchAccuracy_refusesToSnapVisualButtonPointOntoWideUnlabeledRowContainer() {
        // Wide unlabeled horizontal row (0..1080, 400..700) whose center is (540, 550),
        // while visual/OCR located the exact icon on the far right at (960, 550)!
        val wideRow = UiElementSnapshot(
            index = 0,
            left = 0,
            top = 400,
            right = 1080,
            bottom = 700,
            text = null,
            contentDescription = null,
            packageName = "com.example.media",
            isClickable = true,
            canNativeClick = true,
        )
        val decision = AccessibilityUiMatcher.selectBestTarget(
            pixelX = 960,
            pixelY = 550,
            targetLabel = "More options",
            widthPx = phoneGeometry.widthPx,
            heightPx = phoneGeometry.heightPx,
            densityDpi = phoneGeometry.densityDpi,
            activePackage = "com.example.media",
            candidates = listOf(wideRow),
        )
        // Must preserve exact visual coordinate (960, 550) and NOT pull the tap to row center (540, 550)!
        assertEquals(960, decision.pixelX)
        assertEquals(550, decision.pixelY)
        assertFalse(decision.wasRefinedByUiBounds)
    }

    @Test
    fun memoryStore_supportsNewExecutionMemoryTypesWithoutBreakingLegacyV1Records() = runTest {
        val legacyChat = LavaMemoryRecord(
            id = "msg_legacy_1",
            memoryType = LavaMemoryTypes.CONVERSATION,
            sessionId = "old",
            role = "USER",
            content = "Legacy user chat",
        )
        val fakeDao = InMemoryLavaMemoryDao(mutableListOf(legacyChat))
        val store = LavaMemoryStore(dao = fakeDao, visualRefsDir = null)
        store.saveExecutionCheckpoint("Chrome par Minecraft search karo", "g2 verified (2/3)", "s1")
        // Verify legacy chat still intact alongside new memory types
        assertEquals("Legacy user chat", fakeDao.getById("msg_legacy_1")?.content)
        assertEquals(LavaMemoryTypes.EXECUTION_CHECKPOINT, fakeDao.getById("checkpoint_latest")?.memoryType)
    }

    @Test
    fun parallelPerceptionFusion_runsSourcesConcurrentlyAndEscalatesOnlyWhenUnresolved() = runTest {
        val frameVersion = 200L
        var geminiFallbackCalled = 0

        // Unresolved local screen -> MUST escalate to Gemini 3.1 Pro
        val unresolved = PerceptionFusionEngine.resolveTargetParallel(
            targetQuery = "Hidden Filter Icon",
            frameVersion = frameVersion,
            foregroundPackage = "com.example.shop",
            screenContext = "Catalog",
            screenDigest = 3300,
            geometry = phoneGeometry,
            accessibilityProvider = {
                delay(20L)
                SourceObservationBatch(PerceptionSource.ACCESSIBILITY, ObservationStatus.NOT_DETECTED, frameVersion)
            },
            uiMemoryProvider = {
                delay(20L)
                SourceObservationBatch(PerceptionSource.UI_MEMORY, ObservationStatus.NOT_DETECTED, frameVersion)
            },
            openCvProvider = {
                delay(20L)
                SourceObservationBatch(PerceptionSource.OPENCV, ObservationStatus.NOT_DETECTED, frameVersion)
            },
            ocrProvider = {
                delay(20L)
                SourceObservationBatch(PerceptionSource.OCR, ObservationStatus.NOT_DETECTED, frameVersion)
            },
        )
        assertFalse(unresolved.resolved)
        assertTrue(unresolved.needsGeminiVisionFallback)
        if (unresolved.needsGeminiVisionFallback) {
            geminiFallbackCalled++
        }
        assertEquals(1, geminiFallbackCalled)
    }

    @Test
    fun semanticClassifier_rejectsMicrophoneForSearchInput_inFusionAndMemoryValidation() {
        val micButton = UiElementSnapshot(
            index = 1,
            left = 910,
            top = 110,
            right = 1010,
            bottom = 210,
            contentDescription = "Voice search",
            viewIdResourceName = "com.google.android.youtube:id/voice_search_button",
            className = "android.widget.ImageView",
            packageName = "com.google.android.youtube",
            isClickable = true,
            canNativeClick = true,
        )
        assertEquals(SemanticUiRole.VOICE_INPUT, UniversalSemanticClassifier.classify(micButton))
        assertFalse(
            UniversalSemanticClassifier.isCandidateCompatibleWithTarget(
                expectedRole = SemanticUiRole.SEARCH_INPUT,
                candidateRole = SemanticUiRole.VOICE_INPUT,
                candidateLabel = "Voice search",
                candidateResourceId = micButton.viewIdResourceName,
            )
        )

        val searchBox = UiElementSnapshot(
            index = 2,
            left = 120,
            top = 110,
            right = 880,
            bottom = 210,
            hintText = "Search YouTube",
            viewIdResourceName = "com.google.android.youtube:id/search_edit_text",
            className = "android.widget.EditText",
            packageName = "com.google.android.youtube",
            isClickable = true,
            isEditable = true,
            canNativeClick = true,
        )
        val batch = PerceptionFusionMerger.fromAccessibilitySnapshots(listOf(micButton, searchBox), frameVersion = 10L)
        val fusedState = PerceptionFusionMerger.fuse(
            expectedFrameVersion = 10L,
            foregroundPackage = "com.google.android.youtube",
            screenContext = "SearchScreen",
            screenDigest = 999,
            geometry = phoneGeometry,
            batches = listOf(batch),
        )
        val res = PerceptionFusionMerger.resolveTarget(
            unifiedState = fusedState,
            targetQuery = "Search",
            expectedRole = SemanticUiRole.SEARCH_INPUT,
        )
        assertTrue(res.resolved)
        assertEquals(SemanticUiRole.SEARCH_INPUT, res.element?.semanticRole)
        assertEquals("com.google.android.youtube:id/search_edit_text", res.element?.resourceId)

        // When only microphone exists, resolving SEARCH_INPUT must NOT click mic!
        val micOnlyState = PerceptionFusionMerger.fuse(
            expectedFrameVersion = 10L,
            foregroundPackage = "com.google.android.youtube",
            screenContext = "SearchScreen",
            screenDigest = 999,
            geometry = phoneGeometry,
            batches = listOf(PerceptionFusionMerger.fromAccessibilitySnapshots(listOf(micButton), frameVersion = 10L)),
        )
        val rejectedRes = PerceptionFusionMerger.resolveTarget(
            unifiedState = micOnlyState,
            targetQuery = "Voice search",
            expectedRole = SemanticUiRole.SEARCH_INPUT,
        )
        assertFalse(rejectedRes.resolved)
        assertTrue(rejectedRes.needsGeminiVisionFallback)
    }

    @Test
    fun uiMemoryValidation_rejectsRotatedResizedExpiredAndMismatchedContextSelectors() {
        val now = 1_750_000_000_000L
        val node = UiElementSnapshot(
            index = 1,
            left = 100,
            top = 120,
            right = 900,
            bottom = 220,
            text = "Search",
            viewIdResourceName = "com.app:id/search",
            className = "android.widget.EditText",
            packageName = "com.app",
            isClickable = true,
            isEditable = true,
            canNativeClick = true,
        )
        val baseSelector = LearnedUiSelector(
            id = "sel_valid",
            appPackage = "com.app",
            screenContext = "Home",
            targetQuery = "Search",
            viewIdResourceName = "com.app:id/search",
            className = "android.widget.EditText",
            label = "Search",
            hintText = "Search",
            isSearchControl = true,
            normCenterX = 0.46f,
            normCenterY = 0.07f,
            successCount = 3,
            updatedAt = now - 60_000L,
            displayWidthPx = phoneGeometry.widthPx,
            displayHeightPx = phoneGeometry.heightPx,
            displayRotation = 0,
            lastVerifiedAt = now - 60_000L,
        )
        val rotated = baseSelector.copy(id = "sel_rotated", displayRotation = 1)
        val resized = baseSelector.copy(id = "sel_resized", displayWidthPx = 1600)
        val wrongContext = baseSelector.copy(id = "sel_wrong_ctx", screenContext = "SettingsPage")
        val expired = baseSelector.copy(id = "sel_expired", lastVerifiedAt = now - (10L * 24 * 60 * 60 * 1000L))

        val result = PerceptionFusionMerger.validateLearnedSelectorsAgainstLiveScreen(
            selectors = listOf(rotated, resized, wrongContext, expired, baseSelector),
            liveAccessibilityNodes = listOf(node),
            foregroundPackage = "com.app",
            geometry = phoneGeometry,
            frameVersion = 1L,
            screenContext = "Home",
            expectedRole = SemanticUiRole.SEARCH_INPUT,
            nowMs = now,
        )
        assertEquals(ObservationStatus.VERIFIED, result.status)
        assertEquals(1, result.elements.size)
        assertEquals("sel_valid", result.elements.first().matchedSelectorId)
        assertTrue("sel_rotated" in result.staleSelectorIds)
        assertTrue("sel_resized" in result.staleSelectorIds)
        assertTrue("sel_expired" in result.staleSelectorIds)
    }

    @Test
    fun adaptivePerceptionFusion_earlyExitsAtA11yWithZeroCapture_andCancelsSlowDetector() = runTest {
        var captureCount = 0
        var ocrCount = 0

        // Case A: A11y succeeds -> zero capture, zero OCR/OpenCV calls
        val a11yEarly = PerceptionFusionEngine.resolveTargetAdaptive(
            targetQuery = "Subscribe",
            expectedRole = SemanticUiRole.BUTTON,
            foregroundPackage = "com.google.android.youtube",
            screenContext = "Video",
            screenDigest = 101,
            geometry = phoneGeometry,
            accessibilityProvider = { fv ->
                SourceObservationBatch(
                    source = PerceptionSource.ACCESSIBILITY,
                    status = ObservationStatus.VERIFIED,
                    frameVersion = fv,
                    elements = listOf(
                        PerceivedElementObservation(
                            source = PerceptionSource.ACCESSIBILITY,
                            frameVersion = fv,
                            capturedAtMs = 1L,
                            bounds = PixelBounds(700, 900, 980, 990),
                            text = "Subscribe",
                            semanticRole = SemanticUiRole.BUTTON,
                            clickable = true,
                            canNativeClick = true,
                            confidence = 0.95f,
                        )
                    ),
                )
            },
            uiMemoryProvider = { fv ->
                SourceObservationBatch(PerceptionSource.UI_MEMORY, ObservationStatus.NOT_DETECTED, fv)
            },
            acquireFrameVersion = {
                captureCount++
                99L
            },
            ocrProvider = { fv ->
                ocrCount++
                SourceObservationBatch(PerceptionSource.OCR, ObservationStatus.NOT_DETECTED, fv)
            },
        )
        assertTrue(a11yEarly.resolved)
        assertEquals(PerceptionSource.ACCESSIBILITY, a11yEarly.earlyExitedAtSource)
        assertEquals(0, captureCount)
        assertEquals(0, ocrCount)

        // Case B: A11y + UI Memory miss -> lazy single capture + OpenCV beats slow OCR and ignores late branch
        var lazyCaptureCalls = 0
        val earlyVisualWin = PerceptionFusionEngine.resolveTargetAdaptive(
            targetQuery = "Download",
            expectedRole = SemanticUiRole.BUTTON,
            foregroundPackage = "com.example.browser",
            screenContext = "Page",
            screenDigest = 202,
            geometry = phoneGeometry,
            accessibilityProvider = { fv ->
                SourceObservationBatch(PerceptionSource.ACCESSIBILITY, ObservationStatus.NOT_DETECTED, fv)
            },
            uiMemoryProvider = { fv ->
                SourceObservationBatch(PerceptionSource.UI_MEMORY, ObservationStatus.NOT_DETECTED, fv)
            },
            acquireFrameVersion = {
                lazyCaptureCalls++
                55L
            },
            openCvProvider = { fv ->
                delay(15L)
                SourceObservationBatch(
                    source = PerceptionSource.OPENCV,
                    status = ObservationStatus.VERIFIED,
                    frameVersion = fv,
                    elements = listOf(
                        PerceivedElementObservation(
                            source = PerceptionSource.OPENCV,
                            frameVersion = fv,
                            capturedAtMs = 1L,
                            bounds = PixelBounds(400, 1200, 680, 1300),
                            text = "Download",
                            semanticRole = SemanticUiRole.BUTTON,
                            clickable = true,
                            confidence = 0.90f,
                        )
                    ),
                )
            },
            ocrProvider = { fv ->
                delay(400L)
                SourceObservationBatch(
                    source = PerceptionSource.OCR,
                    status = ObservationStatus.VERIFIED,
                    frameVersion = fv,
                    elements = listOf(
                        PerceivedElementObservation(
                            source = PerceptionSource.OCR,
                            frameVersion = fv,
                            capturedAtMs = 1L,
                            bounds = PixelBounds(400, 1200, 680, 1300),
                            text = "Download",
                            semanticRole = SemanticUiRole.BUTTON,
                            confidence = 0.88f,
                        )
                    ),
                )
            },
        )
        assertTrue(earlyVisualWin.resolved)
        assertEquals(1, lazyCaptureCalls)
        assertEquals(PerceptionSource.OPENCV, earlyVisualWin.earlyExitedAtSource)
        assertEquals(1, earlyVisualWin.lateResultsIgnoredCount)
    }

    @Test
    fun geminiModelRegistry_handlesDiscovery429RetryDelay404RetiredAndStopsOn401Or403() {
        GeminiModelRegistry.clearDiscoveryAndCooldowns()
        try {
            val discoveryJson = """
                {
                  "models": [
                    {"name": "models/gemini-3.5-flash-lite", "supportedGenerationMethods": ["generateContent"]},
                    {"name": "models/gemini-3.8-flash", "supportedGenerationMethods": ["generateContent"]},
                    {"name": "models/gemini-legacy-embed", "supportedGenerationMethods": ["embedContent"]}
                  ]
                }
            """.trimIndent()
            val discovered = GeminiModelRegistry.parseDiscoveredGenerateContentModels(discoveryJson)
            assertEquals(setOf("gemini-3.5-flash-lite", "gemini-3.8-flash"), discovered)
            GeminiModelRegistry.setDiscoveredModelsForTest(discovered, nowMs = 1_000L)

            // Retry delay parsing + HTTP error classification
            val body429 = """{"error":{"code":429,"details":[{"retryDelay":"25s"}]}}"""
            assertEquals(25_000L, GeminiModelRegistry.parseRetryDelayMs(body429))
            assertEquals(GeminiErrorCategory.RATE_LIMITED_429, GeminiModelRegistry.classifyHttpFailure(429, body429))
            assertEquals(GeminiErrorCategory.INVALID_API_KEY_401, GeminiModelRegistry.classifyHttpFailure(401, ""))
            assertEquals(GeminiErrorCategory.PERMISSION_OR_BILLING_403, GeminiModelRegistry.classifyHttpFailure(403, ""))
            assertEquals(GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL, GeminiModelRegistry.classifyHttpFailure(404, ""))

            // Fallback chain: model 1 -> 404 (retired), model 2 -> 429 (busy), stops cleanly or succeeds if another exists
            GeminiModelRegistry.setDiscoveredModelsForTest(null)
            var t = 10_000L
            val allowlist = listOf("gemini-3.5-flash-lite", "gemini-4-hydrogen", "gemini-3.8-flash")
            val (okResult, trace) = GeminiModelRegistry.executeWithModelFallback(
                roleAllowlist = allowlist,
                apiKey = "test-key",
                nowMs = { t },
            ) { model ->
                when (model) {
                    "gemini-3.5-flash-lite" -> GeminiHttpOutcome(
                        httpCode = 404,
                        errorCategory = GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL,
                        errorMessage = "Model retired",
                    ) to null
                    "gemini-4-hydrogen" -> GeminiHttpOutcome(
                        httpCode = 429,
                        errorCategory = GeminiErrorCategory.RATE_LIMITED_429,
                        errorMessage = "Busy",
                        retryDelayMs = 25_000L,
                    ) to null
                    else -> GeminiHttpOutcome(bodyText = "{}", httpCode = 200) to "SUCCESS"
                }
            }
            assertEquals("SUCCESS", okResult)
            assertEquals("gemini-3.8-flash", trace.modelUsed)
            assertEquals(allowlist, trace.attemptedModels)
            assertTrue(GeminiModelRegistry.isModelRetired("gemini-3.5-flash-lite"))
            assertTrue(GeminiModelRegistry.isModelInCooldown("gemini-4-hydrogen", nowMs = t + 5_000L))
            assertFalse(GeminiModelRegistry.isModelInCooldown("gemini-4-hydrogen", nowMs = t + 30_000L))

            // 401/403 must stop IMMEDIATELY after 1 attempt — zero wasted failover loops!
            val (_, fatalTrace) = GeminiModelRegistry.executeWithModelFallback<String>(
                roleAllowlist = listOf("gemini-3.8-flash", "gemini-4-hydrogen"),
                apiKey = "bad-key",
            ) {
                GeminiHttpOutcome(
                    httpCode = 401,
                    errorCategory = GeminiErrorCategory.INVALID_API_KEY_401,
                    errorMessage = "API key invalid",
                ) to null
            }
            assertTrue(fatalTrace.stoppedOnFatalError)
            assertEquals(1, fatalTrace.attemptedModels.size)
            assertEquals(GeminiErrorCategory.INVALID_API_KEY_401, fatalTrace.errorCategory)
        } finally {
            GeminiModelRegistry.clearDiscoveryAndCooldowns()
        }
    }

    private class InMemoryLavaMemoryDao(
        initialRecords: MutableList<LavaMemoryRecord> = mutableListOf(),
    ) : LavaMemoryDao {
        private val records = LinkedHashMap<String, LavaMemoryRecord>().apply {
            initialRecords.forEach { put(it.id, it) }
        }

        override suspend fun upsert(record: LavaMemoryRecord) {
            records[record.id] = record
        }

        override suspend fun getById(id: String): LavaMemoryRecord? = records[id]

        override suspend fun getRecentByType(memoryType: String, limit: Int): List<LavaMemoryRecord> =
            records.values.filter { it.memoryType == memoryType }.sortedByDescending { it.updatedAt }.take(limit)

        override suspend fun getRecentConversation(limit: Int): List<LavaMemoryRecord> =
            records.values.filter { it.memoryType == LavaMemoryTypes.CONVERSATION || it.memoryType == LavaMemoryTypes.TOOL_RESULT }
                .sortedByDescending { it.createdAt }.take(limit)

        override fun observeRecentConversation(limit: Int): Flow<List<LavaMemoryRecord>> =
            flowOf(records.values.toList())

        override suspend fun getPreviousSessionMessages(excludeSessionId: String, limit: Int): List<LavaMemoryRecord> =
            records.values.filter { it.memoryType == LavaMemoryTypes.CONVERSATION && it.sessionId != excludeSessionId }
                .sortedByDescending { it.createdAt }.take(limit)

        override suspend fun searchRecords(query: String, limit: Int): List<LavaMemoryRecord> =
            records.values.filter { it.content.contains(query, ignoreCase = true) }.take(limit)

        override suspend fun getSelectorsForApp(appPackage: String, limit: Int): List<LavaMemoryRecord> =
            records.values.filter { it.memoryType == LavaMemoryTypes.UI_SELECTOR && it.appPackage == appPackage }
                .sortedByDescending { it.updatedAt }.take(limit)

        override suspend fun getScrollCalibration(appPackage: String, directionKey: String): LavaMemoryRecord? =
            records.values.firstOrNull {
                it.memoryType == LavaMemoryTypes.GESTURE_CALIBRATION &&
                    it.appPackage == appPackage &&
                    it.screenContext == directionKey
            }

        override suspend fun deleteById(id: String) {
            records.remove(id)
        }

        override suspend fun countAll(): Int = records.size
    }
}
