package com.example

import com.example.control.CommunicationWorkflowController
import com.example.control.ContactMatch
import com.example.control.ContactResolutionOutcome
import com.example.execution.CommandClassification
import com.example.execution.ExecutionStep
import com.example.execution.FastAiCommandPlanner
import com.example.execution.PlannedStepTask
import com.example.execution.SingleStepExecutor
import com.example.execution.StepActionKind
import com.example.execution.StepExecutionEngine
import com.example.execution.StepExecutionMode
import com.example.execution.StepExecutionPlanner
import com.example.execution.StepOutcome
import com.example.execution.StepStatus
import com.example.execution.StreamingTranscriptCommandParser
import com.example.files.LavaFileManager
import com.example.model.InstalledAppInfo
import com.example.screen.HierarchicalRecognitionOutcome
import com.example.screen.HierarchicalTargetRecognizer
import com.example.screen.RecognitionLevel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutonomousUpgradeTest {

    private val installedApps = listOf(
        InstalledAppInfo("Google", "com.google.android.googlequicksearchbox"),
        InstalledAppInfo("YouTube", "com.google.android.youtube"),
        InstalledAppInfo("Instagram", "com.instagram.android"),
        InstalledAppInfo("WhatsApp", "com.whatsapp"),
        InstalledAppInfo("Chrome", "com.android.chrome"),
        InstalledAppInfo("Gemini", "com.google.android.apps.bard"),
        InstalledAppInfo("Settings", "com.android.settings"),
        InstalledAppInfo("Messages", "com.google.android.apps.messaging"),
    )

    // Test A: Simple command & normal chat distinction
    @Test
    fun testA_simpleCommandOpensDirectly_andNormalChatRemainsNormalChat() {
        val chromeResult = StepExecutionPlanner.classify("Chrome खोलो।", installedApps)
        assertTrue(chromeResult is CommandClassification.ActionPlan)
        val steps = (chromeResult as CommandClassification.ActionPlan).task.steps
        assertEquals(1, steps.size)
        assertEquals(StepActionKind.OPEN_APP, steps[0].actionKind)
        assertEquals("com.android.chrome", steps[0].targetPackage)

        val chatResult = StepExecutionPlanner.classify("Hello Lava, how are you?", installedApps)
        assertTrue(chatResult is CommandClassification.NormalChat)
    }

    // Test B: Rapid multi-app ordered command & intentional repeat preservation
    @Test
    fun testB_rapidMultiAppOrderedCommand_preservesExactOrderAndNonAdjacentRepeats() {
        val fourApps = StepExecutionPlanner.classify(
            "Google खोलो, YouTube खोलो, Instagram खोलो, WhatsApp खोलो।",
            installedApps,
        )
        assertTrue(fourApps is CommandClassification.ActionPlan)
        val fourSteps = (fourApps as CommandClassification.ActionPlan).task.steps
        assertEquals(
            listOf(
                "com.google.android.googlequicksearchbox",
                "com.google.android.youtube",
                "com.instagram.android",
                "com.whatsapp",
            ),
            fourSteps.map { it.targetPackage },
        )
        assertTrue(fourSteps.all { it.actionKind == StepActionKind.OPEN_APP })

        // Complex mixed command with intentional repeated Google and write-only WhatsApp tail
        val complex = StepExecutionPlanner.classify(
            "Google खोलो, YouTube खोलो, Google खोलो, Instagram खोलो, WhatsApp खोलो और Rahul को Hi लिखो।",
            installedApps,
        )
        assertTrue("Expected ActionPlan for complex command, got $complex", complex is CommandClassification.ActionPlan)
        val steps = (complex as CommandClassification.ActionPlan).task.steps

        // Note: adjacent WhatsApp OPEN_APP + DIRECT_WHATSAPP_CHAT collapses into direct chat, OR preserves the earlier apps in order:
        // Verify Google, YouTube, Google (preserved!), Instagram all appear in exact order followed by WhatsApp draft.
        val openPkgs = steps.filter { it.actionKind == StepActionKind.OPEN_APP }.map { it.targetPackage }
        assertTrue(
            "Expected Google -> YouTube -> Google -> Instagram order, got $openPkgs",
            openPkgs.take(4) == listOf(
                "com.google.android.googlequicksearchbox",
                "com.google.android.youtube",
                "com.google.android.googlequicksearchbox",
                "com.instagram.android",
            )
        )

        val waStep = steps.firstOrNull { it.actionKind == StepActionKind.DIRECT_WHATSAPP_CHAT }
        assertNotNull("Expected DIRECT_WHATSAPP_CHAT step", waStep)
        assertEquals("Rahul", waStep!!.recipient)
        assertEquals("Hi", waStep.textPayload)
        assertFalse("लिखो must set autoSend = false", waStep.autoSend)
        assertFalse(
            "Write-only WhatsApp command must NOT schedule CLICK_SEND_BUTTON",
            steps.any { it.actionKind == StepActionKind.CLICK_SEND_BUTTON }
        )
    }

    // Test C: Write vs Send safety & Circle vs Tap safety
    @Test
    fun testC_writeOnlyNeverSends_andCircleOnlyNeverTaps() = runTest {
        val writePlan = (StepExecutionPlanner.classify("Rahul को Hi लिखो।", installedApps) as CommandClassification.ActionPlan).task
        assertEquals(1, writePlan.steps.size)
        assertEquals(StepActionKind.DIRECT_WHATSAPP_CHAT, writePlan.steps[0].actionKind)
        assertEquals("Rahul", writePlan.steps[0].recipient)
        assertEquals("Hi", writePlan.steps[0].textPayload)
        assertFalse(writePlan.steps[0].autoSend)

        // Even if a rogue CLICK_SEND_BUTTON somehow trailed a write-only step, StepExecutionEngine blocks it!
        val executedActions = mutableListOf<StepActionKind>()
        val guardedPlan = PlannedStepTask(
            id = "t_write_guard",
            originalCommand = "Rahul ko Hi likho",
            summaryTitle = "Write draft",
            steps = listOf(
                writePlan.steps[0],
                ExecutionStep(
                    id = "rogue_send",
                    index = 2,
                    title = "Send message",
                    actionKind = StepActionKind.CLICK_SEND_BUTTON,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    autoSend = false,
                ),
            ),
        )
        val engine = StepExecutionEngine(SingleStepExecutor { step ->
            executedActions.add(step.actionKind)
            StepOutcome(true, "Done ${step.actionKind}", step.mode)
        })
        val res = engine.executePlan(guardedPlan) {}
        assertTrue(res.completed)
        assertEquals(listOf(StepActionKind.DIRECT_WHATSAPP_CHAT), executedActions)
        assertEquals(StepStatus.SKIPPED, res.finalState.steps[1].status)

        // Circle vs Tap
        val circlePlan = (StepExecutionPlanner.classify("उस button को circle करो", installedApps) as CommandClassification.ActionPlan).task
        assertEquals(1, circlePlan.steps.size)
        assertEquals(StepActionKind.CIRCLE_ELEMENT, circlePlan.steps[0].actionKind)
        assertTrue(circlePlan.steps[0].annotateOnly)
        assertTrue(circlePlan.steps[0].targetElementQuery.orEmpty().contains("button", ignoreCase = true))

        val tapPlan = (StepExecutionPlanner.classify("उस button को दबाओ", installedApps) as CommandClassification.ActionPlan).task
        assertEquals(1, tapPlan.steps.size)
        assertEquals(StepActionKind.TAP_ELEMENT, tapPlan.steps[0].actionKind)
        assertFalse(tapPlan.steps[0].annotateOnly)
    }

    // Test D: Direct WhatsApp Send
    @Test
    fun testD_directWhatsAppSend_enablesAutoSendAndSchedulesClickSend() {
        val sendPlan = (StepExecutionPlanner.classify("Rahul को Hi भेजो।", installedApps) as CommandClassification.ActionPlan).task
        assertEquals(2, sendPlan.steps.size)
        assertEquals(StepActionKind.DIRECT_WHATSAPP_CHAT, sendPlan.steps[0].actionKind)
        assertEquals("Rahul", sendPlan.steps[0].recipient)
        assertEquals("Hi", sendPlan.steps[0].textPayload)
        assertTrue(sendPlan.steps[0].autoSend)
        assertEquals(StepActionKind.CLICK_SEND_BUTTON, sendPlan.steps[1].actionKind)
        assertTrue(sendPlan.steps[1].autoSend)
    }

    // Test E: Gemini Image Prompt + Gemini App Workflow + Clean Prompt Output
    @Test
    fun testE_geminiImageWorkflow_plansPromptToDownloadAndSanitizesPromptOutput() {
        val classified = StepExecutionPlanner.classify(
            "Gemini खोलो, एक futuristic car की image generate करो।",
            installedApps,
        )
        assertTrue("Expected ActionPlan, got $classified", classified is CommandClassification.ActionPlan)
        val steps = (classified as CommandClassification.ActionPlan).task.steps
        assertEquals(
            listOf(
                StepActionKind.GENERATE_IMAGE_PROMPT,
                StepActionKind.OPEN_APP,
                StepActionKind.TYPE_TEXT,
                StepActionKind.TAP_ELEMENT,
                StepActionKind.RESOLVE_LATEST_MEDIA_URI,
            ),
            steps.map { it.actionKind },
        )
        assertEquals("com.google.android.apps.bard", steps[1].targetPackage)
        assertEquals(StepExecutionPlanner.PROMPT_TEMPLATE_TOKEN, steps[2].textPayload)
        assertEquals("Download", steps[3].targetElementQuery)

        // Verify prompt sanitizer strips conversational fluff & JSON wrapper cleanly
        val jsonPrompt = """```json
            {"prompt": "Sleek matte-black cyberpunk hypercar gliding over wet neon-lit Tokyo asphalt, volumetric rain reflections, 35mm cinematic lighting"}
            ```""".trimIndent()
        val sanitized = FastAiCommandPlanner.sanitizeGeneratedImagePrompt(jsonPrompt)
        assertTrue(sanitized.startsWith("Sleek matte-black cyberpunk hypercar"))
        assertFalse(sanitized.contains("```"))

        val prefixPrompt = "Here is your detailed image prompt: A gleaming autonomous electric coupe in dramatic golden hour light"
        assertEquals(
            "A gleaming autonomous electric coupe in dramatic golden hour light",
            FastAiCommandPlanner.sanitizeGeneratedImagePrompt(prefixPrompt),
        )

        val fallback = FastAiCommandPlanner.buildFallbackImagePrompt("futuristic car")
        assertTrue(fallback.contains("futuristic car"))
        assertTrue(fallback.length > 40)
    }

    // Test F: App-to-App Gemini Image Generation -> MediaStore content:// URI -> WhatsApp Share
    @Test
    fun testF_appToAppImageToWhatsApp_propagatesPromptAndContentUriAcrossSteps() = runTest {
        val classified = StepExecutionPlanner.classify(
            "Gemini में image generate करो और Rahul को WhatsApp पर भेज दो।",
            installedApps,
        )
        assertTrue(classified is CommandClassification.ActionPlan)
        val task = (classified as CommandClassification.ActionPlan).task
        assertEquals(
            listOf(
                StepActionKind.GENERATE_IMAGE_PROMPT,
                StepActionKind.OPEN_APP,
                StepActionKind.TYPE_TEXT,
                StepActionKind.TAP_ELEMENT,
                StepActionKind.RESOLVE_LATEST_MEDIA_URI,
                StepActionKind.SHARE_WHATSAPP_MEDIA,
                StepActionKind.CLICK_SEND_BUTTON,
            ),
            task.steps.map { it.actionKind },
        )

        var typedIntoGemini: String? = null
        var sharedUri: String? = null
        var sharedRecipient: String? = null
        var sendTapped = false

        val engine = StepExecutionEngine(SingleStepExecutor { step ->
            when (step.actionKind) {
                StepActionKind.GENERATE_IMAGE_PROMPT -> StepOutcome(
                    success = true,
                    detail = "Prompt generated",
                    generatedTextOutput = "Ultra-detailed futuristic neon spacecraft hovering over emerald mountains at dusk, 8k cinematic",
                )
                StepActionKind.TYPE_TEXT -> {
                    typedIntoGemini = step.textPayload
                    StepOutcome(true, "Typed prompt", StepExecutionMode.ACCESSIBILITY_UI)
                }
                StepActionKind.RESOLVE_LATEST_MEDIA_URI -> StepOutcome(
                    success = true,
                    detail = "Resolved MediaStore URI",
                    resolvedMediaUriOutput = "content://media/external/images/media/42",
                    resolvedMediaMimeType = "image/png",
                )
                StepActionKind.SHARE_WHATSAPP_MEDIA -> {
                    sharedUri = step.mediaUri
                    sharedRecipient = step.recipient
                    StepOutcome(true, "Shared media", StepExecutionMode.DIRECT)
                }
                StepActionKind.CLICK_SEND_BUTTON -> {
                    sendTapped = true
                    StepOutcome(true, "Sent", StepExecutionMode.ACCESSIBILITY_UI)
                }
                else -> StepOutcome(true, "OK ${step.actionKind}", step.mode)
            }
        })

        val result = engine.executePlan(task) {}
        assertTrue(result.completed)
        assertEquals(
            "Ultra-detailed futuristic neon spacecraft hovering over emerald mountains at dusk, 8k cinematic",
            typedIntoGemini,
        )
        assertEquals("content://media/external/images/media/42", sharedUri)
        assertEquals("Rahul", sharedRecipient)
        assertTrue(sendTapped)

        // Verify LavaFileManager MediaStore candidate selector rejects file:// and prefers newest Gemini download content:// URI
        val selected = LavaFileManager.selectLatestMediaCandidate(
            candidates = listOf(
                LavaFileManager.Companion.MediaStoreImageCandidate(
                    contentUriString = "file:///sdcard/Download/old.png",
                    mimeType = "image/png",
                    displayName = "old.png",
                    dateAddedSec = 9999L,
                    dateModifiedSec = 9999L,
                ),
                LavaFileManager.Companion.MediaStoreImageCandidate(
                    contentUriString = "content://media/external/images/media/10",
                    mimeType = "image/png",
                    displayName = "other.png",
                    dateAddedSec = 100L,
                    dateModifiedSec = 100L,
                    relativePath = "Pictures/",
                ),
                LavaFileManager.Companion.MediaStoreImageCandidate(
                    contentUriString = "content://media/external/images/media/42",
                    mimeType = "image/png",
                    displayName = "gemini_car.png",
                    dateAddedSec = 500L,
                    dateModifiedSec = 500L,
                    relativePath = "Pictures/Gemini/",
                ),
            ),
            minTimestampSec = 200L,
        )
        assertEquals("content://media/external/images/media/42", selected?.contentUriString)
    }

    // Test G: StreamingTranscriptCommandParser — cumulative ASR, repetitions, incomplete holdback, corrections
    @Test
    fun testG_streamingTranscriptCommandParser_handlesCumulativeDeltasRepeatsHoldbacksAndCorrections() {
        // 1. Cumulative ASR hypothesis refinement without duplicates
        val parser1 = StreamingTranscriptCommandParser { installedApps }
        assertTrue(parser1.onDelta("Google", isCumulative = true).isEmpty())
        assertTrue(parser1.onDelta("Google khol", isCumulative = true).isEmpty())
        val firstEmit = parser1.onDelta("Google खोलो।", isCumulative = true)
        assertEquals(1, firstEmit.size)
        val firstPlan = firstEmit[0].classification as CommandClassification.ActionPlan
        assertEquals("com.google.android.googlequicksearchbox", firstPlan.task.steps[0].targetPackage)
        assertTrue("Turn completion must not duplicate already-dispatched clause", parser1.onTurnCompleted().isEmpty())

        // 2. Intentional repetitions across separate clauses preserved
        val parser2 = StreamingTranscriptCommandParser { installedApps }
        val streamDispatches = mutableListOf<String>()
        streamDispatches += parser2.onDelta("Google खोलो, ").mapNotNull {
            (it.classification as? CommandClassification.ActionPlan)?.task?.steps?.firstOrNull()?.targetPackage
        }
        streamDispatches += parser2.onDelta("YouTube खोलो, ").mapNotNull {
            (it.classification as? CommandClassification.ActionPlan)?.task?.steps?.firstOrNull()?.targetPackage
        }
        streamDispatches += parser2.onDelta("Google खोलो").mapNotNull {
            (it.classification as? CommandClassification.ActionPlan)?.task?.steps?.firstOrNull()?.targetPackage
        }
        streamDispatches += parser2.onTurnCompleted().mapNotNull {
            (it.classification as? CommandClassification.ActionPlan)?.task?.steps?.firstOrNull()?.targetPackage
        }
        assertEquals(
            listOf(
                "com.google.android.googlequicksearchbox",
                "com.google.android.youtube",
                "com.google.android.googlequicksearchbox",
            ),
            streamDispatches,
        )

        // 3. Incomplete fragments held back cleanly until turn finishes or resolves
        val parser3 = StreamingTranscriptCommandParser { installedApps }
        assertTrue(parser3.onDelta("Rahul ko", isCumulative = true).isEmpty())
        assertTrue(parser3.onDelta("open", isCumulative = true).isEmpty())

        // 4. Mid-speech correction drops the retracted Google clause and emits only YouTube
        val parser4 = StreamingTranscriptCommandParser { installedApps }
        val corrDispatches = mutableListOf<String>()
        corrDispatches += parser4.onDelta("Google खोलो नहीं YouTube खोलो।", isCumulative = false).flatMap { d ->
            (d.classification as CommandClassification.ActionPlan).task.steps.mapNotNull { it.targetPackage }
        }
        corrDispatches += parser4.onTurnCompleted().flatMap { d ->
            (d.classification as CommandClassification.ActionPlan).task.steps.mapNotNull { it.targetPackage }
        }
        assertEquals(listOf("com.google.android.youtube"), corrDispatches)

        // Multi-clause correction drops only the immediately preceding Chrome clause
        val parser5 = StreamingTranscriptCommandParser { installedApps }
        val multiCorr = parser5.onDelta("Google खोलो, Chrome खोलो, nahi YouTube खोलो।", isCumulative = true)
            .flatMap { (it.classification as CommandClassification.ActionPlan).task.steps.mapNotNull { s -> s.targetPackage } }
        assertEquals(
            listOf(
                "com.google.android.googlequicksearchbox",
                "com.google.android.youtube",
            ),
            multiCorr,
        )
    }

    // Test H: Strict Contact Disambiguation — never silently guess among multiple matching contacts
    @Test
    fun testH_contactDisambiguation_refusesSilentGuessWhenMultipleContactsMatch() {
        val ambiguous = CommunicationWorkflowController.resolveUniqueContactFromCandidates(
            query = "Rahul",
            matches = listOf(
                ContactMatch("Rahul Sharma", "+919876543210"),
                ContactMatch("Rahul Verma", "+919876500000"),
            ),
        )
        assertTrue("Expected Ambiguous when two distinct Rahuls exist", ambiguous is ContactResolutionOutcome.Ambiguous)
        val amb = ambiguous as ContactResolutionOutcome.Ambiguous
        assertEquals(2, amb.candidates.size)
        assertTrue(amb.clarificationMessage.contains("Rahul Sharma"))
        assertTrue(amb.clarificationMessage.contains("Rahul Verma"))

        val uniqueExact = CommunicationWorkflowController.resolveUniqueContactFromCandidates(
            query = "Rahul Sharma",
            matches = listOf(ContactMatch("Rahul Sharma", "+919876543210")),
        )
        assertTrue(uniqueExact is ContactResolutionOutcome.Unique)
        assertEquals("+919876543210", (uniqueExact as ContactResolutionOutcome.Unique).contact.phoneNumber)

        val duplicateSameNumber = CommunicationWorkflowController.resolveUniqueContactFromCandidates(
            query = "Rahul Sharma",
            matches = listOf(
                ContactMatch("Rahul Sharma", "+91 98765-43210", source = "Device Contacts"),
                ContactMatch("Rahul Sharma", "919876543210", source = "Google Contacts"),
            ),
        )
        assertTrue(duplicateSameNumber is ContactResolutionOutcome.Unique)

        val notFound = CommunicationWorkflowController.resolveUniqueContactFromCandidates("Unknown", emptyList())
        assertTrue(notFound is ContactResolutionOutcome.NotFound)
    }

    // Test I: Screen Recognition Hierarchy & Hybrid Planner JSON Validation
    @Test
    fun testI_recognitionHierarchyOrder_andFastPlannerNewActionSchemas() = runTest {
        val trace = mutableListOf<String>()
        val l4Outcome = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                trace.add("L1")
                HierarchicalRecognitionOutcome(verified = false, resolvedLevel = RecognitionLevel.NONE, reason = "missing")
            },
            tryLevel2UiMemory = {
                trace.add("L2")
                HierarchicalRecognitionOutcome(verified = false, resolvedLevel = RecognitionLevel.NONE, reason = "stale")
            },
            tryLevel3LocalOpenCv = {
                trace.add("L3")
                HierarchicalRecognitionOutcome(verified = false, resolvedLevel = RecognitionLevel.NONE, reason = "below threshold")
            },
            tryLevel4GeminiFallback = {
                trace.add("L4")
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_4_GEMINI_FALLBACK,
                    pixelX = 520,
                    pixelY = 1200,
                    confidence = 0.91f,
                )
            },
        )
        assertTrue(l4Outcome.verified)
        assertEquals(listOf("L1", "L2", "L3", "L4"), trace)

        // Clarification classification
        val clarify = FastAiCommandPlanner.parseJsonPlan(
            jsonText = """{"is_action":false,"needs_clarification":true,"clarification_prompt":"Which Rahul should I message?","options":["Rahul Sharma","Rahul Verma"],"steps":[]}""",
            rawCommand = "Message Rahul",
            installedApps = installedApps,
        )
        assertTrue(clarify is CommandClassification.NeedsClarification)
        val c = clarify as CommandClassification.NeedsClarification
        assertEquals("Which Rahul should I message?", c.prompt)
        assertEquals(listOf("Rahul Sharma", "Rahul Verma"), c.options)

        // Write-only JSON & Circle JSON & Gemini image share JSON
        val hybridJson = """
            {
              "is_action": true,
              "understood_goal": "Circle Share, draft WhatsApp message, and generate/share image",
              "steps": [
                {"action": "circle", "target": "Share"},
                {"action": "whatsapp_message", "recipient": "Mom", "message": "Reached safely", "auto_send": false},
                {"action": "generate_image_prompt", "idea": "mountain sunrise"},
                {"action": "open_app", "app": "Gemini"},
                {"action": "type", "text": "{{GENERATED_IMAGE_PROMPT}}"},
                {"action": "tap", "target": "Download"},
                {"action": "resolve_latest_media_uri"},
                {"action": "share_whatsapp_media", "recipient": "Dad", "auto_send": true}
              ]
            }
        """.trimIndent()
        val parsed = FastAiCommandPlanner.parseJsonPlan(hybridJson, "complex hybrid", installedApps)
        assertTrue(parsed is CommandClassification.ActionPlan)
        val parsedSteps = (parsed as CommandClassification.ActionPlan).task.steps
        assertEquals(StepActionKind.CIRCLE_ELEMENT, parsedSteps[0].actionKind)
        assertTrue(parsedSteps[0].annotateOnly)
        assertEquals(StepActionKind.DIRECT_WHATSAPP_CHAT, parsedSteps[1].actionKind)
        assertFalse(parsedSteps[1].autoSend)
        assertFalse(parsedSteps.subList(1, 3).any { it.actionKind == StepActionKind.CLICK_SEND_BUTTON })
        assertTrue(parsedSteps.any { it.actionKind == StepActionKind.GENERATE_IMAGE_PROMPT })
        assertTrue(parsedSteps.any { it.actionKind == StepActionKind.RESOLVE_LATEST_MEDIA_URI })
        assertTrue(parsedSteps.any { it.actionKind == StepActionKind.SHARE_WHATSAPP_MEDIA && it.recipient == "Dad" })
        assertEquals(StepActionKind.CLICK_SEND_BUTTON, parsedSteps.last().actionKind)
    }
}
