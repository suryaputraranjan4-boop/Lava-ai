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
import com.example.execution.ActionRequest
import com.example.execution.ActionResult
import com.example.execution.DirectActionResolver
import com.example.execution.DirectRouteContext
import com.example.execution.DirectRouteDecision
import com.example.execution.DirectRouteKind
import com.example.execution.DirectStepExecutor
import com.example.execution.DynamicGoalPlanner
import com.example.execution.ExecutionGoal
import com.example.execution.ExecutionGoalStatus
import com.example.execution.ExecutionMethod
import com.example.execution.GoalConfirmationHandler
import com.example.execution.ScreenTarget
import com.example.execution.ScreenTargetRecognizer
import com.example.execution.SemanticUiRole
import com.example.execution.StepVerificationEngine
import com.example.execution.UiStepActionExecutor
import com.example.execution.UniversalActionType
import com.example.execution.UniversalCommandRouter
import com.example.execution.UniversalExecutionCoordinator
import com.example.execution.UniversalIntent
import com.example.execution.UniversalSemanticClassifier
import com.example.execution.VerificationResult
import com.example.execution.VerificationStatus
import com.example.model.InstalledAppInfo
import com.example.model.LavaCommand
import com.example.screen.DisplayGeometry
import com.example.screen.HierarchicalRecognitionOutcome
import com.example.screen.HierarchicalTargetRecognizer
import com.example.screen.KavyaVisionInteractionEngine
import com.example.screen.KavyaVisionParser
import com.example.screen.LocalMatchMethod
import com.example.screen.NormalizedBoundingBox
import com.example.screen.OcrTextCandidate
import com.example.screen.OpenCvMatchValidator
import com.example.screen.PixelBounds
import com.example.screen.PrecisionCoordinateMapper
import com.example.screen.RecognitionLevel
import com.example.screen.ScreenOcrMatcher
import com.example.screen.ShortLivedRecognitionCache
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
    // Phase 17 — Universal Intelligent Execution System Tests
    // -------------------------------------------------------------------------

    private val sampleInstalledApps = listOf(
        InstalledAppInfo("Chrome", "com.android.chrome"),
        InstalledAppInfo("YouTube", "com.google.android.youtube"),
        InstalledAppInfo("Spotify", "com.spotify.music"),
        InstalledAppInfo("Amazon", "in.amazon.mShop.android.shopping"),
        InstalledAppInfo("Settings", "com.android.settings"),
        InstalledAppInfo("WhatsApp", "com.whatsapp"),
    )

    @Test
    fun universalCommandRouter_parsesEnglishAndHinglishAcrossAppsWithoutSwitchingDestinations() {
        val chromeOpen = UniversalCommandRouter.parseCommand("Chrome kholo")
        assertEquals(UniversalIntent.OPEN_APP, chromeOpen.mainIntent)
        assertEquals("Chrome", chromeOpen.targetAppQuery)
        assertTrue(chromeOpen.explicitDestinationRequested)

        val chromeSearch = UniversalCommandRouter.parseCommand("Chrome par Minecraft search karo")
        assertEquals(UniversalIntent.WEB_SEARCH, chromeSearch.mainIntent)
        assertEquals("Chrome", chromeSearch.targetAppQuery)
        assertEquals("Minecraft", chromeSearch.searchQuery)
        assertEquals(SemanticUiRole.ADDRESS_INPUT, chromeSearch.targetRole)

        val ytSearch = UniversalCommandRouter.parseCommand("YouTube par Minecraft search karo")
        assertEquals(UniversalIntent.APP_SEARCH, ytSearch.mainIntent)
        assertEquals("YouTube", ytSearch.targetAppQuery)
        assertEquals("Minecraft", ytSearch.searchQuery)
        assertEquals(SemanticUiRole.SEARCH_INPUT, ytSearch.targetRole)

        val settingsSearch = UniversalCommandRouter.parseCommand("Settings mein Wi-Fi search karo")
        assertEquals(UniversalIntent.SETTINGS_SEARCH, settingsSearch.mainIntent)
        assertEquals("Settings", settingsSearch.targetAppQuery)
        assertEquals("Wi-Fi", settingsSearch.searchQuery)

        val msgSend = UniversalCommandRouter.parseCommand("Rahul ko WhatsApp par message bhejo: Hello bro")
        assertEquals(UniversalIntent.MESSAGE_SEND, msgSend.mainIntent)
        assertEquals("Rahul", msgSend.recipient)
        assertEquals("Hello bro", msgSend.messageContent)
        assertTrue(msgSend.requiresConfirmation)

        val msgPrepare = UniversalCommandRouter.parseCommand("Rahul ko WhatsApp par message likho: Hello bro")
        assertEquals(UniversalIntent.MESSAGE_PREPARE, msgPrepare.mainIntent)
        assertFalse(msgPrepare.requiresConfirmation)

        val directDecisionChrome = DirectActionResolver.evaluateForGoal(
            goal = DynamicGoalPlanner.buildInitialPlan(chromeSearch)[1],
            context = DirectRouteContext(installedApps = sampleInstalledApps),
        )
        assertTrue(directDecisionChrome.supported)
        assertEquals(DirectRouteKind.ACTION_VIEW_SEARCH_URL, directDecisionChrome.routeKind)
        assertEquals("com.android.chrome", directDecisionChrome.targetPackage)
        assertTrue(directDecisionChrome.uriString!!.contains("google.com/search?q=Minecraft"))
    }

    @Test
    fun directRouteSuccess_skipsUiFallbackAndShortCircuitsRedundantSubmit() = runTest {
        var directCalls = 0
        var recognizerCalls = 0
        var uiActionCalls = 0

        val coordinator = UniversalExecutionCoordinator(
            contextProvider = { DirectRouteContext(installedApps = sampleInstalledApps) },
            directExecutor = object : DirectStepExecutor {
                override suspend fun executeDirect(
                    goal: ExecutionGoal,
                    decision: DirectRouteDecision,
                ): Pair<ActionResult, VerificationResult> {
                    directCalls++
                    return ActionResult(
                        dispatched = true,
                        executionMethod = ExecutionMethod.DIRECT,
                        actionType = goal.actionType,
                        detail = "Direct ${decision.routeKind} succeeded",
                        targetPackage = decision.targetPackage,
                    ) to VerificationResult(
                        status = VerificationStatus.VERIFIED,
                        summary = "Verified direct ${decision.routeKind}",
                        observedPackage = decision.targetPackage,
                    )
                }
            },
            recognizer = object : ScreenTargetRecognizer {
                override suspend fun recognizeTarget(goal: ExecutionGoal, attempt: Int): ScreenTarget? {
                    recognizerCalls++
                    return null
                }
            },
            uiExecutor = object : UiStepActionExecutor {
                override suspend fun executeUiAction(request: ActionRequest, goal: ExecutionGoal): ActionResult {
                    uiActionCalls++
                    error("UI executor must not run when direct route verifies")
                }
            },
            verifier = object : StepVerificationEngine {
                override suspend fun verify(goal: ExecutionGoal, actionResult: ActionResult, target: ScreenTarget?): VerificationResult {
                    return VerificationResult(VerificationStatus.VERIFIED, "OK")
                }
            },
            confirmationHandler = object : GoalConfirmationHandler {
                override suspend fun confirmGoal(goal: ExecutionGoal): Boolean = true
            },
        )

        val result = coordinator.executeCommand("Chrome par Minecraft search karo")
        assertTrue(result.completed)
        assertEquals(2, directCalls) // g1 OPEN_APP + g2 ACTION_VIEW_SEARCH_URL
        assertEquals(0, recognizerCalls)
        assertEquals(0, uiActionCalls)
        // Dependent g3 SUBMIT was cleanly skipped because direct search URL already loaded results
        assertEquals(ExecutionGoalStatus.SKIPPED, result.goals.last().status)
    }

    @Test
    fun directRouteFailure_fallsBackToUiOnlyForThatStepAndNeverRepeatsVerifiedGoals() = runTest {
        var openAppExecutions = 0
        val uiActionsExecuted = mutableListOf<UniversalActionType>()

        val coordinator = UniversalExecutionCoordinator(
            contextProvider = { DirectRouteContext(installedApps = sampleInstalledApps) },
            directExecutor = object : DirectStepExecutor {
                override suspend fun executeDirect(
                    goal: ExecutionGoal,
                    decision: DirectRouteDecision,
                ): Pair<ActionResult, VerificationResult> {
                    return if (goal.actionType == UniversalActionType.OPEN_APP) {
                        openAppExecutions++
                        ActionResult(true, ExecutionMethod.DIRECT, goal.actionType, "Opened Chrome", targetPackage = "com.android.chrome") to
                            VerificationResult(VerificationStatus.VERIFIED, "Chrome foreground", observedPackage = "com.android.chrome")
                    } else {
                        // Direct search URL fails -> must fall back to UI ONLY for g2 TYPE, never repeating g1 OPEN_APP!
                        ActionResult(false, ExecutionMethod.DIRECT, goal.actionType, "Direct search failed", errorReason = "Handler rejected") to
                            VerificationResult(VerificationStatus.FAILED, "Direct search URL failed")
                    }
                }
            },
            recognizer = object : ScreenTargetRecognizer {
                override suspend fun recognizeTarget(goal: ExecutionGoal, attempt: Int): ScreenTarget {
                    return ScreenTarget(
                        semanticRole = goal.targetRole,
                        textOrLabel = "Address bar",
                        packageContext = "com.android.chrome",
                        pixelX = 540,
                        pixelY = 140,
                        recognitionMethod = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                        confidence = 0.96f,
                        isValidated = true,
                    )
                }
            },
            uiExecutor = object : UiStepActionExecutor {
                override suspend fun executeUiAction(request: ActionRequest, goal: ExecutionGoal): ActionResult {
                    uiActionsExecuted.add(request.actionType)
                    return ActionResult(true, ExecutionMethod.UI_AUTOMATION, request.actionType, "Executed ${request.actionType}")
                }
            },
            verifier = object : StepVerificationEngine {
                override suspend fun verify(goal: ExecutionGoal, actionResult: ActionResult, target: ScreenTarget?): VerificationResult {
                    return VerificationResult(VerificationStatus.VERIFIED, "Verified ${goal.actionType}")
                }
            },
            confirmationHandler = object : GoalConfirmationHandler {
                override suspend fun confirmGoal(goal: ExecutionGoal): Boolean = true
            },
        )

        val result = coordinator.executeCommand("Chrome par Minecraft search karo")
        assertTrue(result.completed)
        assertEquals(1, openAppExecutions) // Completed goal g1 NEVER repeated!
        // Strictly separated TYPE then SUBMIT executed via UI fallback
        assertEquals(listOf(UniversalActionType.TYPE, UniversalActionType.SUBMIT), uiActionsExecuted)
        assertEquals(listOf("g1_open_destination", "g2_type_search", "g3_submit_search"), result.executedGoalIds)
    }

    @Test
    fun perStepDirectReevaluation_evaluatesDirectRouteFreshOnSubsequentGoalAfterUiStep() = runTest {
        val methodsByGoal = mutableMapOf<String, ExecutionMethod>()
        val goals = listOf(
            ExecutionGoal(
                id = "g1_click_tab",
                description = "Click Videos tab",
                intent = UniversalIntent.CLICK_ELEMENT,
                actionType = UniversalActionType.CLICK,
                targetElementQuery = "Videos",
                targetRole = SemanticUiRole.TAB,
            ),
            ExecutionGoal(
                id = "g2_open_chrome",
                description = "Open Chrome",
                intent = UniversalIntent.OPEN_APP,
                actionType = UniversalActionType.OPEN_APP,
                targetAppQuery = "Chrome",
                dependencies = listOf("g1_click_tab"),
            ),
        )

        val coordinator = UniversalExecutionCoordinator(
            contextProvider = { DirectRouteContext(installedApps = sampleInstalledApps) },
            directExecutor = object : DirectStepExecutor {
                override suspend fun executeDirect(goal: ExecutionGoal, decision: DirectRouteDecision): Pair<ActionResult, VerificationResult> {
                    methodsByGoal[goal.id] = ExecutionMethod.DIRECT
                    return ActionResult(true, ExecutionMethod.DIRECT, goal.actionType, "Opened") to
                        VerificationResult(VerificationStatus.VERIFIED, "Foreground verified")
                }
            },
            recognizer = object : ScreenTargetRecognizer {
                override suspend fun recognizeTarget(goal: ExecutionGoal, attempt: Int): ScreenTarget {
                    return ScreenTarget(
                        semanticRole = SemanticUiRole.TAB,
                        textOrLabel = "Videos",
                        pixelX = 300,
                        pixelY = 200,
                        recognitionMethod = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                        confidence = 0.95f,
                        isValidated = true,
                    )
                }
            },
            uiExecutor = object : UiStepActionExecutor {
                override suspend fun executeUiAction(request: ActionRequest, goal: ExecutionGoal): ActionResult {
                    methodsByGoal[goal.id] = ExecutionMethod.UI_AUTOMATION
                    return ActionResult(true, ExecutionMethod.UI_AUTOMATION, request.actionType, "Clicked")
                }
            },
            verifier = object : StepVerificationEngine {
                override suspend fun verify(goal: ExecutionGoal, actionResult: ActionResult, target: ScreenTarget?): VerificationResult {
                    return VerificationResult(VerificationStatus.VERIFIED, "UI updated")
                }
            },
            confirmationHandler = object : GoalConfirmationHandler {
                override suspend fun confirmGoal(goal: ExecutionGoal): Boolean = true
            },
        )

        val intent = UniversalCommandRouter.parseCommand("Tap Videos")
        val res = coordinator.executeIntent(intent, initialGoals = goals)
        assertTrue(res.completed)
        assertEquals(ExecutionMethod.UI_AUTOMATION, methodsByGoal["g1_click_tab"])
        assertEquals(ExecutionMethod.DIRECT, methodsByGoal["g2_open_chrome"])
    }

    @Test
    fun wrongEditableFieldIsRejected_andRoleScopedMatcherNeverTypesIntoWrongInput() = runTest {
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

        // Requesting ADDRESS_INPUT when only MESSAGE_COMPOSER exists MUST fail safely!
        val wrongRoleLookup = AccessibilityUiMatcher.findEditableTargetByRole(
            expectedRole = SemanticUiRole.ADDRESS_INPUT,
            targetQuery = "address bar",
            widthPx = phoneGeometry.widthPx,
            heightPx = phoneGeometry.heightPx,
            activePackage = "com.whatsapp",
            candidates = listOf(messageBox),
        )
        assertEquals(AccessibilityLookupStatus.NOT_FOUND, wrongRoleLookup.status)

        // Coordinator also blocks typing if recognizer returns incompatible semantic role.
        var uiDispatched = 0
        val coordinator = UniversalExecutionCoordinator(
            contextProvider = { DirectRouteContext() },
            directExecutor = object : DirectStepExecutor {
                override suspend fun executeDirect(goal: ExecutionGoal, decision: DirectRouteDecision) =
                    error("Unused")
            },
            recognizer = object : ScreenTargetRecognizer {
                override suspend fun recognizeTarget(goal: ExecutionGoal, attempt: Int): ScreenTarget {
                    return ScreenTarget(
                        semanticRole = SemanticUiRole.MESSAGE_COMPOSER,
                        textOrLabel = "Type a message",
                        pixelX = 400,
                        pixelY = 2100,
                        recognitionMethod = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                        confidence = 0.9f,
                        isValidated = true,
                    )
                }
            },
            uiExecutor = object : UiStepActionExecutor {
                override suspend fun executeUiAction(request: ActionRequest, goal: ExecutionGoal): ActionResult {
                    uiDispatched++
                    return ActionResult(true, ExecutionMethod.UI_AUTOMATION, request.actionType, "Typed")
                }
            },
            verifier = object : StepVerificationEngine {
                override suspend fun verify(goal: ExecutionGoal, actionResult: ActionResult, target: ScreenTarget?) =
                    VerificationResult(VerificationStatus.VERIFIED, "OK")
            },
            confirmationHandler = object : GoalConfirmationHandler {
                override suspend fun confirmGoal(goal: ExecutionGoal): Boolean = true
            },
            maxRetriesPerGoal = 1,
        )

        val wrongTypeGoal = ExecutionGoal(
            id = "g_type_url",
            description = "Type URL",
            intent = UniversalIntent.WEB_SEARCH,
            actionType = UniversalActionType.TYPE,
            targetRole = SemanticUiRole.ADDRESS_INPUT,
            inputText = "Minecraft",
        )
        val res = coordinator.executeIntent(
            intent = UniversalCommandRouter.parseCommand("Type Minecraft"),
            initialGoals = listOf(wrongTypeGoal),
        )
        assertFalse(res.completed)
        assertEquals(0, uiDispatched)
    }

    @Test
    fun verificationFailureTriggersBoundedRecovery_andNeverTreatsDispatchAsVerified() = runTest {
        var verifyAttempts = 0
        val coordinator = UniversalExecutionCoordinator(
            contextProvider = { DirectRouteContext() },
            directExecutor = object : DirectStepExecutor {
                override suspend fun executeDirect(goal: ExecutionGoal, decision: DirectRouteDecision) =
                    error("Unused")
            },
            recognizer = object : ScreenTargetRecognizer {
                override suspend fun recognizeTarget(goal: ExecutionGoal, attempt: Int): ScreenTarget {
                    return ScreenTarget(
                        semanticRole = SemanticUiRole.BUTTON,
                        textOrLabel = "Next",
                        pixelX = 500,
                        pixelY = 1800,
                        recognitionMethod = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                        confidence = 0.92f,
                        isValidated = true,
                    )
                }
            },
            uiExecutor = object : UiStepActionExecutor {
                override suspend fun executeUiAction(request: ActionRequest, goal: ExecutionGoal): ActionResult {
                    // Always reports dispatched=true, yet verification returns FAILED on attempt 1 and VERIFIED on attempt 2!
                    return ActionResult(true, ExecutionMethod.UI_AUTOMATION, request.actionType, "Dispatched")
                }
            },
            verifier = object : StepVerificationEngine {
                override suspend fun verify(goal: ExecutionGoal, actionResult: ActionResult, target: ScreenTarget?): VerificationResult {
                    verifyAttempts++
                    return if (verifyAttempts == 1) {
                        VerificationResult(VerificationStatus.FAILED, "Screen did not change on first try")
                    } else {
                        VerificationResult(VerificationStatus.VERIFIED, "Screen transitioned on recovery retry")
                    }
                }
            },
            confirmationHandler = object : GoalConfirmationHandler {
                override suspend fun confirmGoal(goal: ExecutionGoal): Boolean = true
            },
            maxRetriesPerGoal = 2,
        )

        val res = coordinator.executeCommand("Tap Next")
        assertTrue(res.completed)
        assertEquals(2, verifyAttempts)
        assertEquals(VerificationStatus.VERIFIED, res.lastVerification?.status)
    }

    @Test
    fun messageSendRequiresConfirmation_andDecliningStopsBeforeSend() = runTest {
        var confirmationAsked = false
        var sendClicked = false

        val coordinator = UniversalExecutionCoordinator(
            contextProvider = { DirectRouteContext(installedApps = sampleInstalledApps) },
            directExecutor = object : DirectStepExecutor {
                override suspend fun executeDirect(goal: ExecutionGoal, decision: DirectRouteDecision): Pair<ActionResult, VerificationResult> {
                    return ActionResult(true, ExecutionMethod.DIRECT, goal.actionType, "Opened chat") to
                        VerificationResult(VerificationStatus.VERIFIED, "Chat open")
                }
            },
            recognizer = object : ScreenTargetRecognizer {
                override suspend fun recognizeTarget(goal: ExecutionGoal, attempt: Int): ScreenTarget {
                    return ScreenTarget(
                        semanticRole = goal.targetRole,
                        textOrLabel = goal.targetElementQuery,
                        pixelX = 500,
                        pixelY = 2100,
                        recognitionMethod = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                        confidence = 0.95f,
                        isValidated = true,
                    )
                }
            },
            uiExecutor = object : UiStepActionExecutor {
                override suspend fun executeUiAction(request: ActionRequest, goal: ExecutionGoal): ActionResult {
                    if (goal.intent == UniversalIntent.MESSAGE_SEND) sendClicked = true
                    return ActionResult(true, ExecutionMethod.UI_AUTOMATION, request.actionType, "Done")
                }
            },
            verifier = object : StepVerificationEngine {
                override suspend fun verify(goal: ExecutionGoal, actionResult: ActionResult, target: ScreenTarget?) =
                    VerificationResult(VerificationStatus.VERIFIED, "Verified")
            },
            confirmationHandler = object : GoalConfirmationHandler {
                override suspend fun confirmGoal(goal: ExecutionGoal): Boolean {
                    confirmationAsked = true
                    return false // User declines!
                }
            },
        )

        val res = coordinator.executeCommand("Rahul ko WhatsApp par message bhejo: Hello")
        assertTrue(confirmationAsked)
        assertFalse(sendClicked)
        assertFalse(res.completed)
        assertTrue(res.blockedForUser)
        assertEquals(ExecutionGoalStatus.BLOCKED_CONFIRMATION, res.goals.last().status)
    }

    @Test
    fun visionFallbackUsesCheapFastGaModelsFirst_andAutoNormalizes1000ScaleBoxes() {
        val cheapModels = KavyaVisionInteractionEngine.CHEAP_FAST_VISION_MODELS
        assertEquals(listOf("gemini-3.5-flash-lite", "gemini-4-hydrogen"), cheapModels)

        val models = KavyaVisionInteractionEngine.VISION_FALLBACK_MODELS
        assertEquals(listOf("gemini-3.5-flash-lite", "gemini-4-hydrogen", "gemini-3.8-flash"), models)
        assertTrue(models.none { it.contains("gemini-2.0") || it.contains("gemini-2.5") || it.contains("preview") })

        // Busy-line cooldown skips overloaded 429/503 model immediately on subsequent requests!
        KavyaVisionInteractionEngine.clearBusyCooldowns()
        val t0 = 100_000L
        KavyaVisionInteractionEngine.markModelBusy("gemini-3.5-flash-lite", 60_000L, nowMs = t0)
        val avoidingBusy = KavyaVisionInteractionEngine.orderModelsAvoidingBusy(models, nowMs = t0 + 1_000L)
        assertEquals(listOf("gemini-4-hydrogen", "gemini-3.8-flash"), avoidingBusy)
        val afterRecovery = KavyaVisionInteractionEngine.orderModelsAvoidingBusy(models, nowMs = t0 + 65_000L)
        assertEquals("gemini-3.5-flash-lite", afterRecovery.first())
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
    fun replanPreservingVerified_neverDropsOrRequeuesCompletedGoals() {
        val existing = listOf(
            ExecutionGoal("g1", "Open Chrome", UniversalIntent.OPEN_APP, UniversalActionType.OPEN_APP, status = ExecutionGoalStatus.VERIFIED),
            ExecutionGoal("g2", "Type query", UniversalIntent.WEB_SEARCH, UniversalActionType.TYPE, status = ExecutionGoalStatus.FAILED),
        )
        val replanned = DynamicGoalPlanner.replanPreservingVerified(
            existingGoals = existing,
            replacementPendingGoals = listOf(
                ExecutionGoal("g1", "Open Chrome again", UniversalIntent.OPEN_APP, UniversalActionType.OPEN_APP, status = ExecutionGoalStatus.PENDING),
                ExecutionGoal("g2_alt", "Tap search icon then type", UniversalIntent.WEB_SEARCH, UniversalActionType.TYPE, status = ExecutionGoalStatus.PENDING),
            ),
        )
        assertEquals(2, replanned.size)
        assertEquals("g1", replanned[0].id)
        assertEquals(ExecutionGoalStatus.VERIFIED, replanned[0].status)
        assertEquals("g2_alt", replanned[1].id)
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
    fun nativeAppSearch_alwaysUsesNativeAppIntentNeverBrowserUrlAcrossAllApps() {
        val commands = listOf(
            Triple("Open YouTube and search Minecraft", "com.google.android.youtube", "Minecraft"),
            Triple("Open YouTube app and search lofi beats", "com.google.android.youtube", "lofi beats"),
            Triple("YouTube kholo aur Minecraft search karo", "com.google.android.youtube", "Minecraft"),
            Triple("Hey Lava, can you open Spotify and search Arijit Singh?", "com.spotify.music", "Arijit Singh"),
            Triple("Open Amazon then search wireless earbuds", "in.amazon.mShop.android.shopping", "wireless earbuds"),
        )

        val routeCtx = DirectRouteContext(installedApps = sampleInstalledApps)
        commands.forEach { (rawCmd, expectedPkg, expectedQuery) ->
            val parsed = UniversalCommandRouter.parseCommand(rawCmd)
            assertEquals("Expected APP_SEARCH for '$rawCmd'", UniversalIntent.APP_SEARCH, parsed.mainIntent)
            assertEquals(expectedQuery, parsed.searchQuery)
            assertEquals(SemanticUiRole.SEARCH_INPUT, parsed.targetRole)

            val plan = DynamicGoalPlanner.buildInitialPlan(parsed)
            assertEquals(3, plan.size)

            val openDecision = DirectActionResolver.evaluateForGoal(plan[0], routeCtx)
            assertEquals(DirectRouteKind.ANDROID_APP_LAUNCH_INTENT, openDecision.routeKind)
            assertEquals(expectedPkg, openDecision.targetPackage)

            val searchDecision = DirectActionResolver.evaluateForGoal(plan[1], routeCtx)
            assertTrue(searchDecision.supported)
            assertEquals(
                "Native app search must NEVER use ACTION_VIEW_SEARCH_URL for '$rawCmd'",
                DirectRouteKind.ANDROID_IN_APP_SEARCH_INTENT,
                searchDecision.routeKind,
            )
            assertEquals(expectedPkg, searchDecision.targetPackage)
            assertNull("Native app search must NOT attach a web URL", searchDecision.uriString)
        }

        // Explicit browser commands still route to Chrome via ACTION_VIEW_SEARCH_URL.
        val chromeCmd = UniversalCommandRouter.parseCommand("Open Chrome and search weather today")
        assertEquals(UniversalIntent.WEB_SEARCH, chromeCmd.mainIntent)
        val chromeSearchDecision = DirectActionResolver.evaluateForGoal(
            DynamicGoalPlanner.buildInitialPlan(chromeCmd)[1],
            routeCtx,
        )
        assertEquals(DirectRouteKind.ACTION_VIEW_SEARCH_URL, chromeSearchDecision.routeKind)
        assertEquals("com.android.chrome", chromeSearchDecision.targetPackage)
    }

    @Test
    fun nativeAppSearchFallback_opensNativeAppAndFallsBackToInAppSearchIconWithoutOpeningChrome() = runTest {
        // Collapsed search trigger icon (e.g., YouTube/Spotify magnifying glass button) classifies as SEARCH_INPUT.
        val collapsedSearchIcon = UiElementSnapshot(
            index = 0,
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

        val openedPackages = mutableListOf<String>()
        val uiActions = mutableListOf<UniversalActionType>()

        val coordinator = UniversalExecutionCoordinator(
            contextProvider = { DirectRouteContext(installedApps = sampleInstalledApps) },
            directExecutor = object : DirectStepExecutor {
                override suspend fun executeDirect(
                    goal: ExecutionGoal,
                    decision: DirectRouteDecision,
                ): Pair<ActionResult, VerificationResult> {
                    assertFalse(
                        "Browser package must never be launched for native app search",
                        UniversalCommandRouter.isBrowserAppQueryOrPackage(decision.targetPackage),
                    )
                    return when (decision.routeKind) {
                        DirectRouteKind.ANDROID_APP_LAUNCH_INTENT -> {
                            openedPackages.add(decision.targetPackage.orEmpty())
                            ActionResult(true, ExecutionMethod.DIRECT, goal.actionType, "Opened Spotify", targetPackage = decision.targetPackage) to
                                VerificationResult(VerificationStatus.VERIFIED, "Spotify foreground", observedPackage = decision.targetPackage)
                        }
                        DirectRouteKind.ANDROID_IN_APP_SEARCH_INTENT -> {
                            // Simulate app without ACTION_SEARCH activity -> must cleanly fall back to in-app UI!
                            ActionResult(false, ExecutionMethod.DIRECT, goal.actionType, "ACTION_SEARCH unsupported", errorReason = "Unresolved") to
                                VerificationResult(VerificationStatus.FAILED, "Fallback to in-app UI")
                        }
                        else -> error("Unexpected direct route: ${decision.routeKind}")
                    }
                }
            },
            recognizer = object : ScreenTargetRecognizer {
                override suspend fun recognizeTarget(goal: ExecutionGoal, attempt: Int): ScreenTarget {
                    return ScreenTarget(
                        semanticRole = goal.targetRole,
                        textOrLabel = "Search",
                        packageContext = "com.spotify.music",
                        pixelX = 910,
                        pixelY = 140,
                        recognitionMethod = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                        confidence = 0.96f,
                        isValidated = true,
                    )
                }
            },
            uiExecutor = object : UiStepActionExecutor {
                override suspend fun executeUiAction(request: ActionRequest, goal: ExecutionGoal): ActionResult {
                    uiActions.add(request.actionType)
                    return ActionResult(true, ExecutionMethod.UI_AUTOMATION, request.actionType, "In-app ${request.actionType}")
                }
            },
            verifier = object : StepVerificationEngine {
                override suspend fun verify(goal: ExecutionGoal, actionResult: ActionResult, target: ScreenTarget?) =
                    VerificationResult(VerificationStatus.VERIFIED, "Verified inside Spotify", observedPackage = "com.spotify.music")
            },
            confirmationHandler = object : GoalConfirmationHandler {
                override suspend fun confirmGoal(goal: ExecutionGoal): Boolean = true
            },
        )

        val result = coordinator.executeCommand("Open Spotify and search Arijit Singh")
        assertTrue(result.completed)
        assertEquals(listOf("com.spotify.music"), openedPackages)
        assertEquals(listOf(UniversalActionType.TYPE, UniversalActionType.SUBMIT), uiActions)
    }

    @Test
    fun browserRedirectGuard_redirectsChromeToExplicitlyRequestedNativeAppAndPreservesExplicitChrome() {
        val chromeOpen = LavaCommand.OpenApp(packageName = "com.android.chrome", appLabel = "Chrome")

        val ytGuarded = UniversalCommandRouter.guardAgainstUnrequestedBrowserRedirect(
            command = chromeOpen,
            lastUserText = "open youtube and search anything",
            installedApps = sampleInstalledApps,
        ) as LavaCommand.OpenApp
        assertEquals("com.google.android.youtube", ytGuarded.packageName)

        val spotifyGuarded = UniversalCommandRouter.guardAgainstUnrequestedBrowserRedirect(
            command = chromeOpen,
            lastUserText = "please open Spotify and play some songs",
            installedApps = sampleInstalledApps,
        ) as LavaCommand.OpenApp
        assertEquals("com.spotify.music", spotifyGuarded.packageName)

        val explicitChrome = UniversalCommandRouter.guardAgainstUnrequestedBrowserRedirect(
            command = chromeOpen,
            lastUserText = "Open Chrome and search Minecraft",
            installedApps = sampleInstalledApps,
        ) as LavaCommand.OpenApp
        assertEquals("com.android.chrome", explicitChrome.packageName)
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
