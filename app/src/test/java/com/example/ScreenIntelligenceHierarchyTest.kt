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
import com.example.screen.DisplayGeometry
import com.example.screen.HierarchicalRecognitionOutcome
import com.example.screen.HierarchicalTargetRecognizer
import com.example.screen.KavyaVisionParser
import com.example.screen.LocalMatchMethod
import com.example.screen.OpenCvMatchValidator
import com.example.screen.PixelBounds
import com.example.screen.RecognitionLevel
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
