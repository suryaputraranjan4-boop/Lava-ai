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
import com.example.execution.CommandClassification
import com.example.execution.CommandResolutionContext
import com.example.execution.DynamicTaskGraphController
import com.example.execution.ExecutionStep
import com.example.execution.FastAiCommandPlanner
import com.example.execution.GeminiErrorCategory
import com.example.execution.GeminiHttpOutcome
import com.example.execution.GeminiModelRegistry
import com.example.execution.MidExecutionModificationKind
import com.example.execution.PlannedStepTask
import com.example.execution.RoutingPath
import com.example.execution.SemanticUiRole
import com.example.execution.SingleStepExecutor
import com.example.execution.StepActionKind
import com.example.execution.StepExecutionEngine
import com.example.execution.StepExecutionMode
import com.example.execution.StepExecutionPlanner
import com.example.execution.StepOutcome
import com.example.execution.StepStatus
import com.example.execution.StreamingTranscriptCommandParser
import com.example.execution.UniversalSemanticClassifier
import com.example.model.InstalledAppInfo
import com.example.screen.DisplayGeometry
import com.example.screen.HierarchicalRecognitionOutcome
import com.example.screen.HierarchicalTargetRecognizer
import com.example.screen.KavyaVisionInteractionEngine
import com.example.screen.KavyaVisionParser
import com.example.screen.NormalizedBoundingBox
import com.example.screen.PrecisionCoordinateMapper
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

    private val installedApps = listOf(
        InstalledAppInfo("YouTube", "com.google.android.youtube"),
        InstalledAppInfo("WhatsApp", "com.whatsapp"),
        InstalledAppInfo("Chrome", "com.android.chrome"),
        InstalledAppInfo("Settings", "com.android.settings"),
        InstalledAppInfo("Messages", "com.google.android.apps.messaging"),
        InstalledAppInfo("Gemini", "com.google.android.apps.bard"),
        InstalledAppInfo("Spotify", "com.spotify.music"),
    )

    @Test
    fun level1AccessibilitySuccess_exitsImmediatelyWithoutCallingGemini() = runTest {
        var l1Calls = 0
        var l2Calls = 0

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
            tryLevel2GeminiFallback = {
                l2Calls++
                error("Level 2 Gemini must not run after Level 1 verifies target")
            },
        )

        assertTrue(outcome.verified)
        assertEquals(RecognitionLevel.LEVEL_1_ACCESSIBILITY, outcome.resolvedLevel)
        assertEquals(1, l1Calls)
        assertEquals(0, l2Calls)
        assertEquals(listOf(RecognitionLevel.LEVEL_1_ACCESSIBILITY), outcome.diagnostics.levelsAttempted)
    }

    @Test
    fun level1FailureOrLowConfidence_escalatesStrictlyToLevel2Gemini31ProWithContext() = runTest {
        // Case A: Missing Accessibility node -> Level 2 Gemini fallback
        var capturedMissingCtx = ""
        val missOutcome = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    reason = "Unlabeled canvas button",
                )
            },
            tryLevel2GeminiFallback = { ctx ->
                capturedMissingCtx = ctx
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_2_GEMINI_FALLBACK,
                    pixelX = 820,
                    pixelY = 1920,
                    confidence = 0.93f,
                    reason = "Located via Gemini 3.1 Pro",
                )
            },
        )
        assertTrue(missOutcome.verified)
        assertEquals(RecognitionLevel.LEVEL_2_GEMINI_FALLBACK, missOutcome.resolvedLevel)
        assertTrue(capturedMissingCtx.contains("L1 Accessibility: Unlabeled canvas button"))
        assertEquals(
            listOf(RecognitionLevel.LEVEL_1_ACCESSIBILITY, RecognitionLevel.LEVEL_2_GEMINI_FALLBACK),
            missOutcome.diagnostics.levelsAttempted,
        )

        // Case B: Low-confidence (< 0.78) Level 1 candidate -> escalates cleanly to Level 2 Gemini
        var capturedLowConfCtx = ""
        val lowConfOutcome = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                    pixelX = 120,
                    pixelY = 300,
                    matchedLabel = "Partial weak match",
                    confidence = 0.59f,
                )
            },
            tryLevel2GeminiFallback = { ctx ->
                capturedLowConfCtx = ctx
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_2_GEMINI_FALLBACK,
                    pixelX = 860,
                    pixelY = 2050,
                    confidence = 0.94f,
                )
            },
        )
        assertTrue(lowConfOutcome.verified)
        assertEquals(RecognitionLevel.LEVEL_2_GEMINI_FALLBACK, lowConfOutcome.resolvedLevel)
        assertEquals(860, lowConfOutcome.pixelX)
        assertTrue(capturedLowConfCtx.contains("low confidence"))

        val prompt = KavyaVisionParser.buildVisionPrompt(
            userGoal = "Tap Filters",
            currentApp = "com.example.shop",
            hierarchySummary = "No matching control",
            localFailureContext = capturedMissingCtx,
        )
        assertTrue(prompt.contains("LOCAL RECOGNITION CONTEXT"))
        assertTrue(prompt.contains("Unlabeled canvas button"))
    }

    @Test
    fun ambiguousLevel1Targets_stopSafelyWithoutCallingGeminiOrTappingBlindly() = runTest {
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
        val coordinatorResult = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    isAmbiguous = true,
                    reason = directLookup.reason,
                )
            },
            tryLevel2GeminiFallback = {
                l2Calls++
                HierarchicalRecognitionOutcome(verified = true, resolvedLevel = RecognitionLevel.LEVEL_2_GEMINI_FALLBACK)
            },
        )
        assertFalse(coordinatorResult.verified)
        assertTrue(coordinatorResult.isAmbiguous)
        assertEquals(0, l2Calls)
    }

    @Test
    fun strictVisionAllowlistUsesOnlyGemini31Pro_andAutoNormalizesBoxes() {
        assertEquals(listOf("gemini-3.1-pro-preview"), GeminiModelRegistry.VISION_ALLOWLIST)
        assertEquals("gemini-3.1-pro-preview", KavyaVisionInteractionEngine.SCREEN_VISION_MODEL)
        assertEquals(listOf("gemini-3.1-pro-preview"), KavyaVisionInteractionEngine.VISION_FALLBACK_MODELS)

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
        assertNotNull(action.boundingBox)
        assertEquals(0.10f, action.boundingBox!!.yMin, 0.001f)
        assertEquals(0.20f, action.boundingBox.xMin, 0.001f)
        assertEquals(0.14f, action.boundingBox.yMax, 0.001f)
        assertEquals(0.80f, action.boundingBox.xMax, 0.001f)
        val center = action.resolveNormalizedPoint()!!
        assertEquals(0.50f, center.x, 0.001f)
        assertEquals(0.12f, center.y, 0.001f)

        assertNotNull(NormalizedBoundingBox.fromList(listOf(850f, 760f, 930f, 880f)))
        assertNull(NormalizedBoundingBox.fromList(listOf(1200f, 760f, 1300f, 880f)))
    }

    @Test
    fun wrongEditableFieldAndSemanticRoleMismatchAreRejected() {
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
    fun wideRowPrecisionAndShortLivedCache_preventBlindSnapsAndRespectTtl() {
        val rowNode = UiElementSnapshot(
            index = 0,
            left = 20,
            top = 400,
            right = 1060,
            bottom = 620,
            text = "Song Item Row",
            className = "android.view.ViewGroup",
            packageName = "com.spotify.music",
            isClickable = true,
            canNativeClick = true,
        )
        val decision = AccessibilityUiMatcher.selectBestTarget(
            pixelX = 920,
            pixelY = 510,
            targetLabel = null,
            widthPx = phoneGeometry.widthPx,
            heightPx = phoneGeometry.heightPx,
            densityDpi = phoneGeometry.densityDpi,
            activePackage = "com.spotify.music",
            candidates = listOf(rowNode),
        )
        assertFalse(decision.isAmbiguous)

        var fakeTimeMs = 10_000L
        val cache = ShortLivedRecognitionCache(ttlMs = 2000L, clockMs = { fakeTimeMs })
        val verified = HierarchicalRecognitionOutcome(
            verified = true,
            resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
            pixelX = 300,
            pixelY = 400,
        )
        cache.put("com.example.app", 111, "Search", verified)
        assertNotNull(cache.get("com.example.app", 111, "search"))
        assertNull(cache.get("com.example.app", 222, "search"))
        assertNull(cache.get("com.example.other", 111, "search"))
        cache.put("com.example.app", 111, "Search", verified)
        fakeTimeMs += 2500L
        assertNull(cache.get("com.example.app", 111, "search"))

        assertEquals("search", HierarchicalTargetRecognizer.extractDirectTargetQuery("Tap the search button"))
        assertEquals("Settings", HierarchicalTargetRecognizer.extractDirectTargetQuery("Open Settings icon"))
        assertNull(HierarchicalTargetRecognizer.extractDirectTargetQuery("Scroll down to see more results"))
        assertNull(HierarchicalTargetRecognizer.extractDirectTargetQuery("Go back"))
    }

    @Test
    fun persistentMemory_preservesChatHistoryNonDestructively() = runTest {
        val existingChatRecord = LavaMemoryRecord(
            id = "msg_existing_chat_1",
            memoryType = LavaMemoryTypes.CONVERSATION,
            sessionId = "session_prev",
            role = "USER",
            content = "Remember my morning physics notes",
            createdAt = 500L,
            updatedAt = 500L,
        )
        val fakeDao = InMemoryLavaMemoryDao(mutableListOf(existingChatRecord))
        val tempRefDir: File = Files.createTempDirectory("lava_visual_refs_test").toFile()
        try {
            val store = LavaMemoryStore(dao = fakeDao, visualRefsDir = tempRefDir)
            store.saveExecutionCheckpoint(
                taskCommand = "Search YouTube",
                checkpointSummary = "Completed step 1",
                sessionId = "s_test",
            )
            val chatStillPresent = fakeDao.getById("msg_existing_chat_1")
            assertNotNull(chatStillPresent)
            assertEquals("Remember my morning physics notes", chatStillPresent!!.content)
        } finally {
            tempRefDir.deleteRecursively()
        }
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

            val body429 = """{"error":{"code":429,"details":[{"retryDelay":"25s"}]}}"""
            assertEquals(25_000L, GeminiModelRegistry.parseRetryDelayMs(body429))
            assertEquals(GeminiErrorCategory.RATE_LIMITED_429, GeminiModelRegistry.classifyHttpFailure(429, body429))
            assertEquals(GeminiErrorCategory.INVALID_API_KEY_401, GeminiModelRegistry.classifyHttpFailure(401, ""))
            assertEquals(GeminiErrorCategory.PERMISSION_OR_BILLING_403, GeminiModelRegistry.classifyHttpFailure(403, ""))
            assertEquals(GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL, GeminiModelRegistry.classifyHttpFailure(404, ""))

            GeminiModelRegistry.setDiscoveredModelsForTest(null)
            val t = 10_000L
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

    @Test
    fun unifiedCentralNlp_routesNativeAppsRejectsMissingAppsAndProtectsGreetingsAndStreamingSafety() {
        // 1. Domain URL belonging to installed native app MUST route to native YouTube, NOT Chrome
        val ytUrlRoute = StepExecutionPlanner.analyzeAndRoute("youtube.com kholo", installedApps, CommandResolutionContext())
        assertEquals(RoutingPath.LOCAL_FAST_PATH, ytUrlRoute.routingPath)
        val ytPlan = ytUrlRoute.classification as CommandClassification.ActionPlan
        assertEquals("com.google.android.youtube", ytPlan.task.steps.first().targetPackage)

        // 2. Conversational greeting -> DIRECT_CHAT even with "karo"
        val greetRoute = StepExecutionPlanner.analyzeAndRoute("hello karo", installedApps, CommandResolutionContext())
        assertEquals(RoutingPath.DIRECT_CHAT, greetRoute.routingPath)

        // 3. Bare missing query & contradictory intent -> CLARIFICATION_NEEDED
        val bareRoute = StepExecutionPlanner.analyzeAndRoute("search karo", installedApps, CommandResolutionContext())
        assertEquals(RoutingPath.CLARIFICATION_NEEDED, bareRoute.routingPath)

        val contraRoute = StepExecutionPlanner.analyzeAndRoute("YouTube kholo aur mat kholo", installedApps, CommandResolutionContext())
        assertEquals(RoutingPath.CLARIFICATION_NEEDED, contraRoute.routingPath)

        // 4. FastAiCommandPlanner normalizes unrequested browser URL back to native YouTube
        val aiBrowserUrl = FastAiCommandPlanner.parseJsonPlan(
            jsonText = """{"is_action":true,"understood_goal":"Open YouTube","steps":[{"action":"open_url","url":"https://www.youtube.com/results?search_query=lofi"}]}""",
            rawCommand = "open youtube",
            installedApps = installedApps,
        ) as CommandClassification.ActionPlan
        assertEquals("com.google.android.youtube", aiBrowserUrl.task.steps.first().targetPackage)

        // 5. Missing app in FastAiCommandPlanner returns NeedsClarification rather than opening Chrome silently
        val missingAppAi = FastAiCommandPlanner.parseJsonPlan(
            jsonText = """{"is_action":true,"understood_goal":"Open Hotstar","steps":[{"action":"open_app","app":"Hotstar"}]}""",
            rawCommand = "Hotstar kholo",
            installedApps = installedApps,
        )
        assertTrue(missingAppAi is CommandClassification.NeedsClarification)

        // 6. Streaming parser allows early safe OPEN_APP but blocks mid-sentence unsafe WHATSAPP send & dedups repeats
        val parser = StreamingTranscriptCommandParser(installedAppsProvider = { installedApps })
        val safeEarly = parser.onDelta("open YouTube and then ", isCumulative = false)
        assertEquals(1, safeEarly.size)
        assertTrue(safeEarly.first().isEarlySafeExecution)

        val dupEarly = parser.onDelta("open YouTube and then ", isCumulative = true)
        assertTrue(dupEarly.isEmpty())

        val unsafeMid = parser.onDelta("send WhatsApp to Rahul saying hello and then ", isCumulative = false)
        assertTrue(unsafeMid.isEmpty())
        val finalizedUnsafe = parser.onTurnCompleted()
        assertEquals(1, finalizedUnsafe.size)
        assertFalse(finalizedUnsafe.first().isEarlySafeExecution)

        // 7. Mid-execution modification detection
        val cancelSend = StepExecutionPlanner.detectMidExecutionModification("Message mat bhej, sirf chat open kar", null, installedApps)
        assertEquals(MidExecutionModificationKind.CANCEL_SEND_KEEP_CHAT, cancelSend.kind)
        val replacePlan = StepExecutionPlanner.detectMidExecutionModification("Actually open YouTube instead", null, installedApps)
        assertEquals(MidExecutionModificationKind.REPLACE_PENDING_PLAN, replacePlan.kind)
    }

    @Test
    fun dynamicDagEngine_executesUnlimitedStepsHandlesDependenciesAndMidRunCancel() = runTest {
        val twelveSteps = (1..12).map { i ->
            ExecutionStep(
                id = "step_$i",
                index = i,
                title = "Step $i",
                actionKind = StepActionKind.WAIT_SETTLE,
                mode = StepExecutionMode.DIRECT,
                dependencies = if (i > 1) listOf("step_${i - 1}") else emptyList(),
            )
        }
        val engine = StepExecutionEngine(
            stepExecutor = SingleStepExecutor { step -> StepOutcome(true, "Done ${step.id}") },
        )
        val unlimitedRun = engine.executePlan(
            PlannedStepTask("t_12", "12-step task", "12 Steps", twelveSteps)
        ) {}
        assertTrue(unlimitedRun.completed)
        assertEquals(12, unlimitedRun.finalState.completedCount)

        // Mid-run cancel of CLICK_SEND_BUTTON via DynamicTaskGraphController
        val controller = DynamicTaskGraphController()
        val msgSteps = listOf(
            ExecutionStep("chat_1", 1, "Open Chat", StepActionKind.DIRECT_WHATSAPP_CHAT, StepExecutionMode.DIRECT, autoSend = true),
            ExecutionStep("send_2", 2, "Send", StepActionKind.CLICK_SEND_BUTTON, StepExecutionMode.ACCESSIBILITY_UI, dependencies = listOf("chat_1"), autoSend = true),
        )
        val cancelEngine = StepExecutionEngine(
            stepExecutor = SingleStepExecutor { step ->
                if (step.id == "chat_1") {
                    controller.cancelPendingMatching("User asked not to send") { it.actionKind == StepActionKind.CLICK_SEND_BUTTON }
                }
                StepOutcome(true, "Ok ${step.id}")
            },
        )
        val cancelRun = cancelEngine.executePlan(
            PlannedStepTask("t_msg", "Message Rahul", "Message Rahul", msgSteps),
            dynamicController = controller,
        ) {}
        assertTrue(cancelRun.completed)
        assertEquals(StepStatus.COMPLETED, cancelRun.finalState.steps[0].status)
        assertEquals(StepStatus.CANCELLED, cancelRun.finalState.steps[1].status)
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
