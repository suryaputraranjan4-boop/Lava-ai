package com.example

import android.graphics.Bitmap
import com.example.control.ActionRecoveryController
import com.example.control.ActionSafetyValidator
import com.example.control.CommunicationWorkflowController
import com.example.control.ContactMatch
import com.example.control.ContactResolutionOutcome
import com.example.control.PreActionValidationRequest
import com.example.control.RecoveryActionDecision
import com.example.control.ScreenUiSnapshot
import com.example.control.SensitiveGateCategory
import com.example.control.UiElementSnapshot
import com.example.execution.CommandClassification
import com.example.execution.ExecutionLatencyTelemetry
import com.example.execution.GeminiErrorCategory
import com.example.execution.GeminiHttpOutcome
import com.example.execution.GeminiModelRegistry
import com.example.execution.LatencyStage
import com.example.execution.RoutingPath
import com.example.execution.StepActionKind
import com.example.execution.StepExecutionPlanner
import com.example.execution.StreamingTranscriptCommandParser
import com.example.model.InstalledAppInfo
import com.example.screen.AccessibilityCandidateMatch
import com.example.screen.DisplayGeometry
import com.example.screen.HierarchicalRecognitionOutcome
import com.example.screen.OcrCandidateMatch
import com.example.screen.OcrTextElement
import com.example.screen.OcrTextExtractor
import com.example.screen.ParallelConfidenceSelector
import com.example.screen.ParallelScreenRecognizer
import com.example.screen.PixelBounds
import com.example.screen.RecognitionLevel
import com.example.screen.WinnerSelectionReason
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LavaReArchitectureRobolectricTest {

    private val installedApps = listOf(
        InstalledAppInfo("Google", "com.google.android.googlequicksearchbox"),
        InstalledAppInfo("YouTube", "com.google.android.youtube"),
        InstalledAppInfo("Instagram", "com.instagram.android"),
        InstalledAppInfo("WhatsApp", "com.whatsapp"),
        InstalledAppInfo("Chrome", "com.android.chrome"),
        InstalledAppInfo("Gemini", "com.google.android.apps.bard"),
        InstalledAppInfo("Settings", "com.android.settings"),
        InstalledAppInfo("Messages", "com.google.android.apps.messaging"),
        InstalledAppInfo("Clock", "com.google.android.deskclock"),
    )

    private val geometry = DisplayGeometry(widthPx = 1080, heightPx = 2400, densityDpi = 420, rotationDegrees = 0)

    @Before
    fun resetRegistry() {
        GeminiModelRegistry.clearDiscoveryAndCooldowns()
    }

    @Test
    fun phase1_streamingParserTracksState_holdsIrreversible_resolvesRetractions() {
        val parser = StreamingTranscriptCommandParser { installedApps }
        parser.onDelta("YouTube kholo", isCumulative = false)
        val openYoutube = parser.onTurnCompleted()
        assertEquals(1, openYoutube.size)

        val parser2 = StreamingTranscriptCommandParser { installedApps }
        parser2.onDelta("WhatsApp par Rahul ko Hello message bhej do", isCumulative = false)
        val flushed = parser2.onTurnCompleted()
        assertEquals(1, flushed.size)
        val msgPlan = flushed.first().classification as CommandClassification.ActionPlan
        assertEquals(StepActionKind.DIRECT_WHATSAPP_CHAT, msgPlan.task.steps.first().actionKind)

        // Retraction / cumulative correction replaces first app cleanly
        val parserCorr = StreamingTranscriptCommandParser { installedApps }
        val res = parserCorr.onDelta("Google खोलो नहीं Chrome खोलो।", isCumulative = true)
        assertEquals(1, res.size)
        val plan = res.first().classification as CommandClassification.ActionPlan
        assertEquals("com.android.chrome", plan.task.steps.first().targetPackage)
    }

    @Test
    fun phase2_enHiWordOrder_switchAndSearch() {
        val flexSearch = StepExecutionPlanner.classify("YouTube khol ke Minecraft search karo", installedApps)
        assertTrue("Expected ActionPlan, got $flexSearch", flexSearch is CommandClassification.ActionPlan)
        val searchStep = (flexSearch as CommandClassification.ActionPlan).task.steps.last()
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, searchStep.actionKind)
        assertEquals("com.google.android.youtube", searchStep.targetPackage)
        assertEquals("Minecraft", searchStep.textPayload)

        val switchApp = StepExecutionPlanner.classify("YouTube kholo", installedApps)
        assertTrue(switchApp is CommandClassification.ActionPlan)
        assertEquals(StepActionKind.OPEN_APP, (switchApp as CommandClassification.ActionPlan).task.steps.single().actionKind)
        assertEquals("com.google.android.youtube", switchApp.task.steps.single().targetPackage)
    }

    @Test
    fun phase3_strictAppResolutionAndMultiContactAmbiguity() {
        assertNull(StepExecutionPlanner.resolveInstalledApp("nonexistentappxyz", installedApps))
        val setMissing = StepExecutionPlanner.analyzeAndRoute("Spotify kholo", installedApps)
        assertEquals(RoutingPath.CLARIFICATION_NEEDED, setMissing.routingPath)
        assertTrue(setMissing.classification is CommandClassification.NeedsClarification)

        val outcome = CommunicationWorkflowController.resolveUniqueContactFromCandidates(
            query = "Rahul",
            matches = listOf(
                ContactMatch(displayName = "Rahul Sharma", phoneNumber = "+919876543210"),
                ContactMatch(displayName = "Rahul Verma", phoneNumber = "+919123456789"),
            ),
        )
        assertTrue(outcome is ContactResolutionOutcome.Ambiguous)

        val uniqueSamePhone = CommunicationWorkflowController.resolveUniqueContactFromCandidates(
            query = "Rahul Sharma",
            matches = listOf(
                ContactMatch(displayName = "Rahul Sharma", phoneNumber = "9876543210"),
            ),
        )
        assertTrue(uniqueSamePhone is ContactResolutionOutcome.Unique)
    }

    @Test
    fun phase4_geminiModelDiscoverySeparation_andHttpFailureStateMachine() {
        val sampleDiscoveryJson = """
            {
              "models": [
                {
                  "name": "models/gemini-2.5-flash",
                  "supportedGenerationMethods": ["generateContent", "countTokens"]
                },
                {
                  "name": "models/gemini-3.1-pro-preview",
                  "supportedGenerationMethods": ["generateContent"]
                }
              ]
            }
        """.trimIndent()

        val discovered = GeminiModelRegistry.parseDiscoveredGenerateContentModels(sampleDiscoveryJson)
        assertTrue("gemini-2.5-flash" in discovered)
        assertTrue("gemini-3.1-pro-preview" in discovered)

        // 404 blacklists model immediately, 429 enters cooldown and fails over
        runTest {
            val attempts = mutableListOf<String>()
            val (result, trace) = GeminiModelRegistry.executeWithModelFallback(
                roleAllowlist = listOf("model-404", "model-429", "model-ok"),
                apiKey = "test-key",
            ) { model ->
                attempts.add(model)
                when (model) {
                    "model-404" -> GeminiHttpOutcome(httpCode = 404, errorCategory = GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL) to null
                    "model-429" -> GeminiHttpOutcome(httpCode = 429, errorCategory = GeminiErrorCategory.RATE_LIMITED_429, retryDelayMs = 60_000L) to null
                    else -> GeminiHttpOutcome(httpCode = 200, bodyText = "ok") to "SUCCESS"
                }
            }
            assertEquals("SUCCESS", result)
            assertEquals(listOf("model-404", "model-429", "model-ok"), attempts)
            assertFalse(trace.stoppedOnFatalError)
            assertTrue(GeminiModelRegistry.isModelRetired("model-404"))
            assertTrue(GeminiModelRegistry.isModelInCooldown("model-429"))

            // 401 stops immediately with zero further failover attempts
            val authAttempts = mutableListOf<String>()
            val (authRes, authTrace) = GeminiModelRegistry.executeWithModelFallback(
                roleAllowlist = listOf("model-a", "model-b"),
                apiKey = "bad-key",
            ) { model ->
                authAttempts.add(model)
                GeminiHttpOutcome(httpCode = 401, errorCategory = GeminiErrorCategory.INVALID_API_KEY_401, errorMessage = "Invalid API key") to null
            }
            assertNull(authRes)
            assertEquals(listOf("model-a"), authAttempts)
            assertTrue(authTrace.stoppedOnFatalError)
        }
    }

    @Test
    fun phase5_parallel030ConfidenceRule_exactBoundaries_zeroScoreFusion() {
        val accLow = AccessibilityCandidateMatch(found = true, confidence = 0.29f, pixelX = 100, pixelY = 200)
        val ocrLow = OcrCandidateMatch(found = true, confidence = 0.29f, pixelX = 120, pixelY = 220)
        val bothLow = ParallelConfidenceSelector.selectWinner(accLow, ocrLow)
        assertFalse(bothLow.verified)
        assertTrue(bothLow.requiresGeminiFallback)
        assertEquals(WinnerSelectionReason.BOTH_BELOW_THRESHOLD_ESCALATE_GEMINI, bothLow.selectionReason)

        // Exactly 0.30f meets threshold
        val accExact = AccessibilityCandidateMatch(found = true, confidence = 0.30f, pixelX = 100, pixelY = 200)
        val accWinsExact = ParallelConfidenceSelector.selectWinner(accExact, ocrLow)
        assertTrue(accWinsExact.verified)
        assertFalse(accWinsExact.requiresGeminiFallback)
        assertEquals(RecognitionLevel.LEVEL_1_ACCESSIBILITY, accWinsExact.resolvedLevel)
        assertEquals(0.30f, accWinsExact.confidence, 0.0001f)

        // OCR strictly beats Accessibility when both >= 0.30f and OCR has higher confidence (no score fusion)
        val ocrHigher = OcrCandidateMatch(found = true, confidence = 0.72f, pixelX = 500, pixelY = 900, matchedText = "Play")
        val bothValid = ParallelConfidenceSelector.selectWinner(accExact, ocrHigher)
        assertTrue(bothValid.verified)
        assertEquals(RecognitionLevel.LEVEL_1_OCR, bothValid.resolvedLevel)
        assertEquals(0.72f, bothValid.confidence, 0.0001f)
        assertEquals(500, bothValid.pixelX)
        assertEquals(900, bothValid.pixelY)
    }

    @Test
    fun phase6_parallelCachesAndScreenVersionInvalidation_andGeminiEscalationGate() = runTest {
        var ocrExtractCalls = 0
        var geminiCalls = 0
        val fakeOcr = object : OcrTextExtractor {
            override suspend fun extractElements(bitmap: Bitmap, displayGeometry: DisplayGeometry): List<OcrTextElement> {
                ocrExtractCalls++
                return listOf(
                    OcrTextElement(
                        text = "Subscribe",
                        bounds = PixelBounds(400, 800, 620, 880),
                        confidence = 0.91f,
                    )
                )
            }
        }
        val recognizer = ParallelScreenRecognizer(ocrExtractor = fakeOcr)
        val bmp = Bitmap.createBitmap(108, 240, Bitmap.Config.ARGB_8888)

        val r1 = recognizer.recognizeTargetParallel(
            targetQuery = "Subscribe",
            packageName = "com.google.android.youtube",
            geometry = geometry,
            layoutDigest = 1001,
            fetchAccessibilityElements = { emptyList() },
            fetchScreenBitmap = { bmp },
            geminiVisionFallback = {
                geminiCalls++
                HierarchicalRecognitionOutcome(false, RecognitionLevel.NONE)
            },
        )
        assertTrue(r1.verified)
        assertEquals(RecognitionLevel.LEVEL_1_OCR, r1.resolvedLevel)
        assertEquals("Gemini Vision MUST NOT run when OCR >= 0.30f", 0, geminiCalls)
        assertEquals(1, ocrExtractCalls)

        // Second lookup on identical screenVersion uses OCR cache without re-running extractor
        val r2 = recognizer.recognizeTargetParallel(
            targetQuery = "Subscribe",
            packageName = "com.google.android.youtube",
            geometry = geometry,
            layoutDigest = 1001,
            fetchAccessibilityElements = { emptyList() },
            fetchScreenBitmap = { bmp },
            geminiVisionFallback = {
                geminiCalls++
                HierarchicalRecognitionOutcome(false, RecognitionLevel.NONE)
            },
        )
        assertTrue(r2.ocrCandidate?.fromCache == true)
        assertEquals(1, ocrExtractCalls)

        // Scroll bumps screenVersion and invalidates stale key cleanly
        val prevVer = recognizer.versionTracker.currentVersion()
        val newVer = recognizer.versionTracker.onScrollOccurred()
        assertNotEquals(prevVer, newVer)

        val r3 = recognizer.recognizeTargetParallel(
            targetQuery = "Subscribe",
            packageName = "com.google.android.youtube",
            geometry = geometry,
            layoutDigest = 1001,
            fetchAccessibilityElements = { emptyList() },
            fetchScreenBitmap = { bmp },
        )
        assertFalse(r3.ocrCandidate?.fromCache == true)
        assertEquals(2, ocrExtractCalls)

        // Missing in both Accessibility and OCR (< 0.30f) escalates to Gemini Vision once
        val r4 = recognizer.recognizeTargetParallel(
            targetQuery = "NonExistentButton",
            packageName = "com.google.android.youtube",
            geometry = geometry,
            layoutDigest = 1001,
            fetchAccessibilityElements = { emptyList() },
            fetchScreenBitmap = { bmp },
            geminiVisionFallback = {
                geminiCalls++
                HierarchicalRecognitionOutcome(true, RecognitionLevel.LEVEL_2_GEMINI_FALLBACK, pixelX = 200, pixelY = 300, confidence = 0.85f)
            },
        )
        assertTrue(r4.verified)
        assertEquals(RecognitionLevel.LEVEL_2_GEMINI_FALLBACK, r4.resolvedLevel)
        assertEquals(1, geminiCalls)
    }

    @Test
    fun phase7_safetyValidation_sensitiveScreens_postVerification_andRecoveryController() = runTest {
        // Giant container rejected
        val giant = ActionSafetyValidator.validateBeforeAction(
            PreActionValidationRequest(
                actionLabel = "MainContainer",
                pixelX = 540,
                pixelY = 1200,
                bounds = PixelBounds(0, 0, 1070, 2380),
                geometry = geometry,
            )
        )
        assertFalse(giant.allowed)

        // Stale screenVersion rejected
        val stale = ActionSafetyValidator.validateBeforeAction(
            PreActionValidationRequest(
                actionLabel = "Play",
                pixelX = 540,
                pixelY = 600,
                bounds = PixelBounds(400, 560, 680, 640),
                geometry = geometry,
                expectedScreenVersion = 3L,
                actualScreenVersion = 4L,
            )
        )
        assertFalse(stale.allowed)

        // Sensitive screen gating (OTP / Payment / Permission Dialog)
        val otpCheck = ActionSafetyValidator.detectSensitiveScreen(
            activePackage = "com.bank.app",
            visibleTexts = listOf("Enter OTP verification code to confirm transaction"),
        )
        assertTrue(otpCheck.isSensitive)
        assertEquals(SensitiveGateCategory.OTP_VERIFICATION, otpCheck.category)

        val payCheck = ActionSafetyValidator.detectSensitiveScreen(
            activePackage = "com.shop.app",
            visibleTexts = listOf("Proceed to Pay", "Complete Payment"),
        )
        assertTrue(payCheck.isSensitive)
        assertEquals(SensitiveGateCategory.PAYMENT_CHECKOUT, payCheck.category)

        // Post-action verification catches unchanged UI / missing typed text
        val snapBefore = ScreenUiSnapshot("com.app", "screen_a", emptyMap(), 101, emptyList())
        val snapAfterSame = ScreenUiSnapshot("com.app", "screen_a", emptyMap(), 101, emptyList())
        val noChange = ActionSafetyValidator.evaluatePostActionState(snapBefore, snapAfterSame)
        assertFalse(noChange.verified)

        val snapTyped = ScreenUiSnapshot("com.app", "screen_b", mapOf("Minecraft" to (300 to 120)), 202, emptyList())
        val typedOk = ActionSafetyValidator.evaluatePostActionState(
            beforeSnap = snapBefore,
            afterSnap = snapTyped,
            expectedTypedText = "Minecraft",
        )
        assertTrue(typedOk.verified)
        assertTrue(typedOk.typedTextVerified)

        // RecoveryController dismisses modal blocker ("Not now") cleanly & enforces max retry cap
        val recognizer = ParallelScreenRecognizer()
        val recovery = ActionRecoveryController(recognizer, maxRecoveryAttempts = 3)
        val popupDecision = recovery.decideRecovery(
            attempt = 0,
            targetQuery = "Search",
            expectedPackage = "com.google.android.youtube",
            actualPackage = "com.google.android.youtube",
            geometry = geometry,
            previousNativeClickUsed = false,
            requiresEditableFocus = false,
            lastFailureReason = "Blocked by dialog",
            fetchAccessibilityElements = {
                listOf(
                    UiElementSnapshot(
                        index = 0,
                        left = 300,
                        top = 1200,
                        right = 500,
                        bottom = 1280,
                        text = "Not now",
                        contentDescription = null,
                        hintText = null,
                        viewIdResourceName = "dialog_dismiss",
                        className = "android.widget.Button",
                        packageName = "com.google.android.youtube",
                        isClickable = true,
                        isEnabled = true,
                        isEditable = false,
                        isCheckable = false,
                        isScrollable = false,
                        parentClickable = false,
                        canNativeClick = true,
                    )
                )
            },
            fetchScreenBitmap = { null },
        )
        assertTrue(popupDecision is RecoveryActionDecision.DismissBlockerAndRetry)

        val capDecision = recovery.decideRecovery(
            attempt = 3,
            targetQuery = "Search",
            expectedPackage = "com.google.android.youtube",
            actualPackage = "com.google.android.youtube",
            geometry = geometry,
            previousNativeClickUsed = false,
            requiresEditableFocus = false,
            lastFailureReason = "Still failing",
            fetchAccessibilityElements = { emptyList() },
            fetchScreenBitmap = { null },
        )
        assertTrue(capDecision is RecoveryActionDecision.GiveUp)
    }

    @Test
    fun phase8_executionLatencyTelemetryComputesMedianP90P95AndCacheStats() {
        var fakeClockNs = 1_000_000_000L
        val telemetry = ExecutionLatencyTelemetry(nanoClock = { fakeClockNs })

        listOf(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 100.0).forEach { v ->
            telemetry.recordDurationMs(LatencyStage.NLP_PARSE, v)
        }
        val stats = telemetry.getStageStats(LatencyStage.NLP_PARSE)!!
        assertEquals(10, stats.count)
        assertEquals(10.0, stats.minMs, 0.01)
        assertEquals(100.0, stats.maxMs, 0.01)
        assertEquals(55.0, stats.medianMs, 0.01)
        assertTrue(stats.p90Ms in 90.0..92.0)
        assertTrue(stats.p95Ms in 94.0..97.0)

        val start = telemetry.nowNanos()
        fakeClockNs += 42_500_000L
        val elapsed = telemetry.recordElapsedSince(LatencyStage.ACCESSIBILITY_SCAN, start)
        assertEquals(42.5, elapsed, 0.01)

        telemetry.recordCacheOutcome(hit = true)
        telemetry.recordCacheOutcome(hit = false)
        telemetry.recordResolutionChannel(usedGeminiVision = false)
        telemetry.recordResolutionChannel(usedGeminiVision = true)
        val snap = telemetry.getSnapshot()
        assertEquals(1, snap.cachedHits)
        assertEquals(1, snap.uncachedScans)
        assertEquals(1, snap.localResolutions)
        assertEquals(1, snap.geminiResolutions)
    }
}
