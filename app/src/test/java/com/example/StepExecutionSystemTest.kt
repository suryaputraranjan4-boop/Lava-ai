package com.example

import com.example.execution.CommandClassification
import com.example.execution.CommandComplexity
import com.example.execution.CommandResolutionContext
import com.example.execution.DynamicTaskGraphController
import com.example.execution.ExecutionStep
import com.example.execution.FastAiCommandPlanner
import com.example.execution.MidExecutionModificationKind
import com.example.execution.PlannedStepTask
import com.example.execution.RoutingPath
import com.example.execution.SingleStepExecutor
import com.example.execution.StepActionKind
import com.example.execution.StepExecutionEngine
import com.example.execution.StepExecutionMode
import com.example.execution.StepExecutionOverlayState
import com.example.execution.StepExecutionPlanner
import com.example.execution.StepOutcome
import com.example.execution.StepStatus
import com.example.execution.ContextualStepExecutor
import com.example.model.InstalledAppInfo
import com.example.model.LavaCommand
import com.example.service.AutonomousTaskGuard
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StepExecutionSystemTest {

    private val installedApps = listOf(
        InstalledAppInfo("WhatsApp", "com.whatsapp"),
        InstalledAppInfo("YouTube", "com.google.android.youtube"),
        InstalledAppInfo("Spotify", "com.spotify.music"),
        InstalledAppInfo("Instagram", "com.instagram.android"),
        InstalledAppInfo("Chrome", "com.android.chrome"),
        InstalledAppInfo("Settings", "com.android.settings"),
    )

    @Test
    fun normalConversation_neverTriggersStepExecution() {
        val chatInputs = listOf(
            "Hello Lava",
            "How are you doing today?",
            "Aaj mausam kaisa hai?",
            "Explain quantum entanglement simply",
            "Tell me a short joke",
            "Thanks a lot",
        )
        chatInputs.forEach { text ->
            val result = StepExecutionPlanner.classify(text, installedApps)
            assertTrue("Expected NormalChat for '$text'", result is CommandClassification.NormalChat)
            assertFalse("Expected mightBeComplexActionCommand=false for '$text'", StepExecutionPlanner.mightBeComplexActionCommand(text, installedApps))
        }
    }

    @Test
    fun compoundMultiAppSearchCommand_neverSwallowsNextStepsIntoSearchQuery() {
        val variants = listOf(
            "Open YouTube and search Hero and then open Chrome and search Hello",
            "open youtube and search hero and open chrome and search hello",
            "ओपन YouTube एंड सर्च Hero एंड देन ओपन Chrome एंड सर्च Hello",
            "पहले YouTube खोलो और Hero सर्च करो फिर Chrome खोलो और Hello सर्च करो",
        )
        variants.forEach { cmd ->
            val classified = StepExecutionPlanner.classify(cmd, installedApps)
            assertTrue("Expected ActionPlan for '$cmd'", classified is CommandClassification.ActionPlan)
            val steps = (classified as CommandClassification.ActionPlan).task.steps
            // Shortest direct steps: direct YouTube search + direct Chrome search (NO redundant OPEN_APP steps!)
            assertEquals("Expected 2 shortest direct steps for '$cmd'", 2, steps.size)

            assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, steps[0].actionKind)
            assertEquals("com.google.android.youtube", steps[0].targetPackage)
            assertEquals("Hero", steps[0].textPayload?.replaceFirstChar { it.uppercaseChar() })
            assertNull("YouTube native search must never use Chrome URL", steps[0].url)

            assertEquals(StepActionKind.OPEN_BROWSER_SEARCH_URL, steps[1].actionKind)
            assertEquals("com.android.chrome", steps[1].targetPackage)
            assertEquals("Hello", steps[1].textPayload?.replaceFirstChar { it.uppercaseChar() })
        }
    }

    @Test
    fun searchQueryWithConjunction_preservesTomAndJerryWhileSplittingNextAppAction() {
        val cmd = "Open YouTube and search Tom and Jerry and then open Chrome and search Hello"
        val classified = StepExecutionPlanner.classify(cmd, installedApps)
        assertTrue(classified is CommandClassification.ActionPlan)
        val steps = (classified as CommandClassification.ActionPlan).task.steps
        assertEquals(2, steps.size)
        assertEquals("com.google.android.youtube", steps[0].targetPackage)
        assertEquals("Tom and Jerry", steps[0].textPayload)
        assertEquals("com.android.chrome", steps[1].targetPackage)
        assertEquals("Hello", steps[1].textPayload)
    }

    @Test
    fun devanagariCompoundWhatsAppAndYouTube_splitsCleanlyIntoShortestDirectSteps() {
        val cmd = "WhatsApp खोल के Rahul को Hi मैसेज कर दो और फिर YouTube खोल के Minecraft सर्च करो"
        val classified = StepExecutionPlanner.classify(cmd, installedApps)
        assertTrue(classified is CommandClassification.ActionPlan)
        val steps = (classified as CommandClassification.ActionPlan).task.steps
        // Shortest direct steps: Direct WhatsApp Chat -> Auto-Send -> Direct YouTube Search (3 steps total!)
        assertEquals(3, steps.size)
        assertEquals(StepActionKind.DIRECT_WHATSAPP_CHAT, steps[0].actionKind)
        assertEquals("Rahul", steps[0].recipient)
        assertEquals("Hi", steps[0].textPayload)
        assertEquals(StepActionKind.CLICK_SEND_BUTTON, steps[1].actionKind)
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, steps[2].actionKind)
        assertEquals("com.google.android.youtube", steps[2].targetPackage)
        assertEquals("Minecraft", steps[2].textPayload)
    }

    @Test
    fun whatsappCommandsInHindiHinglishEnglish_planDirectChatAndAutoSendWithoutConfirmationPopup() {
        val commands = listOf(
            "WhatsApp खोल के Rahul को Hello मैसेज कर दो",
            "WhatsApp par Rahul ko Hello message bhej do",
            "WhatsApp kholo aur Rahul ko Hello message bhej do",
            "Rahul ko WhatsApp par message bhejo: Hello",
            "Send WhatsApp message to Rahul saying Hello",
        )
        commands.forEach { cmd ->
            val classified = StepExecutionPlanner.classify(cmd, installedApps)
            assertTrue("Expected ActionPlan for '$cmd'", classified is CommandClassification.ActionPlan)
            val plan = (classified as CommandClassification.ActionPlan).task
            assertEquals("Expected minimal 2 steps for '$cmd'", 2, plan.steps.size)
            assertEquals(StepActionKind.DIRECT_WHATSAPP_CHAT, plan.steps[0].actionKind)
            assertEquals(StepExecutionMode.DIRECT, plan.steps[0].mode)
            assertEquals("Rahul", plan.steps[0].recipient)
            assertEquals("Hello", plan.steps[0].textPayload)
            assertEquals(StepActionKind.CLICK_SEND_BUTTON, plan.steps[1].actionKind)
            assertEquals(StepExecutionMode.ACCESSIBILITY_UI, plan.steps[1].mode)
        }

        // Messaging/calling/notification-reply MUST NOT pop up repeated confirmation dialogs!
        assertNull(
            AutonomousTaskGuard.buildConfirmationIfRequired(
                "c1",
                LavaCommand.CommunicationOp(action = "whatsapp", recipient = "Rahul", message = "Hello"),
            )
        )
        assertNull(
            AutonomousTaskGuard.buildConfirmationIfRequired(
                "c2",
                LavaCommand.CommunicationOp(action = "sms", recipient = "Mom", message = "Reached"),
            )
        )
        assertNull(
            AutonomousTaskGuard.buildConfirmationIfRequired(
                "c3",
                LavaCommand.NotificationsOp(action = "reply", appOrQuery = "WhatsApp", replyText = "On my way"),
            )
        )
    }

    @Test
    fun strictStepTickOrdering_neverTicksStepCompleteBeforeExecutionFinishes() = runTest {
        val plan = (
            StepExecutionPlanner.classify(
                "Open YouTube and search Hero and then open Chrome and search Hello",
                installedApps,
            ) as CommandClassification.ActionPlan
            ).task

        val snapshots = mutableListOf<StepExecutionOverlayState>()
        val engine = StepExecutionEngine(
            stepExecutor = SingleStepExecutor { step ->
                // Assert while step `step.index` is running, NO current or future step is COMPLETED!
                val latest = snapshots.last()
                val idx = step.index - 1
                assertEquals(StepStatus.RUNNING, latest.steps[idx].status)
                for (future in (idx + 1) until latest.steps.size) {
                    assertEquals(
                        "Future step ${future + 1} must stay PENDING while step ${step.index} runs",
                        StepStatus.PENDING,
                        latest.steps[future].status,
                    )
                }
                delay(50L)
                StepOutcome(true, "Verified ${step.title}", step.mode)
            }
        )

        val result = engine.executePlan(plan) { snapshots.add(it) }
        assertTrue(result.completed)
        assertEquals(2, result.finalState.completedCount)
        assertTrue(result.finalState.steps.all { it.status == StepStatus.COMPLETED })
    }

    @Test
    fun dynamicStepExpansion_expandsWhatsAppFallbackStepsAndExecutesAllWithoutLimit() = runTest {
        val plan = (StepExecutionPlanner.classify("WhatsApp par Rahul ko Hello message bhej do", installedApps) as CommandClassification.ActionPlan).task
        val observedStates = mutableListOf<StepExecutionOverlayState>()
        val executedKinds = mutableListOf<StepActionKind>()

        val engine = StepExecutionEngine(
            stepExecutor = SingleStepExecutor { step ->
                executedKinds.add(step.actionKind)
                when (step.actionKind) {
                    StepActionKind.DIRECT_WHATSAPP_CHAT -> {
                        // Simulate contact not in Contacts -> dynamically expand full in-app steps!
                        StepOutcome(
                            success = false,
                            detail = "Contact not in Contacts; switching to WhatsApp search",
                            fallbackReplacementSteps = listOf(
                                ExecutionStep("f1", 2, "Open WhatsApp", StepActionKind.OPEN_APP, StepExecutionMode.DIRECT),
                                ExecutionStep("f2", 3, "Search Rahul", StepActionKind.SEARCH_AND_OPEN_CHAT, StepExecutionMode.ACCESSIBILITY_UI),
                                ExecutionStep("f3", 4, "Type Hello", StepActionKind.TYPE_INTO_MESSAGE_BOX, StepExecutionMode.ACCESSIBILITY_UI),
                            ),
                        )
                    }
                    else -> StepOutcome(true, "Completed ${step.title}", step.mode)
                }
            }
        )

        val runResult = engine.executePlan(plan) { observedStates.add(it) }
        assertTrue(runResult.completed)
        assertFalse(runResult.finalState.isRunning)
        assertTrue(runResult.finalState.isCompleted)
        assertEquals(5, runResult.finalState.steps.size) // 1 skipped direct + 3 expanded + 1 auto-send
        assertEquals(StepStatus.SKIPPED, runResult.finalState.steps[0].status)
        assertEquals(StepStatus.COMPLETED, runResult.finalState.steps.last().status)
        assertEquals(
            listOf(
                StepActionKind.DIRECT_WHATSAPP_CHAT,
                StepActionKind.OPEN_APP,
                StepActionKind.SEARCH_AND_OPEN_CHAT,
                StepActionKind.TYPE_INTO_MESSAGE_BOX,
                StepActionKind.CLICK_SEND_BUTTON,
            ),
            executedKinds,
        )
        assertTrue(observedStates.size >= 6)
    }

    @Test
    fun fastAiCommandPlanner_parsesCompoundJsonAndNormalChatCleanly() {
        val actionJson = """
            {
              "is_action": true,
              "summary": "YouTube Hero then Chrome Hello",
              "steps": [
                {"action": "open_app", "app": "YouTube"},
                {"action": "search", "app": "YouTube", "query": "Hero"},
                {"action": "open_app", "app": "Chrome"},
                {"action": "search", "app": "Chrome", "query": "Hello"}
              ]
            }
        """.trimIndent()
        val parsed = FastAiCommandPlanner.parseJsonPlan(
            jsonText = actionJson,
            rawCommand = "Open YouTube and search Hero then Chrome Hello",
            installedApps = installedApps,
        )
        assertTrue(parsed is CommandClassification.ActionPlan)
        val steps = (parsed as CommandClassification.ActionPlan).task.steps
        // Redundant open_app steps before search are collapsed into shortest direct steps!
        assertEquals(2, steps.size)
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, steps[0].actionKind)
        assertEquals("Hero", steps[0].textPayload)
        assertEquals(StepActionKind.OPEN_BROWSER_SEARCH_URL, steps[1].actionKind)
        assertEquals("Hello", steps[1].textPayload)

        val chatParsed = FastAiCommandPlanner.parseJsonPlan(
            jsonText = """{"is_action": false, "steps": []}""",
            rawCommand = "Aaj ka mausam kaisa hai?",
            installedApps = installedApps,
        )
        assertTrue(chatParsed is CommandClassification.NormalChat)
    }

    @Test
    fun unlimitedChainedCommandsAndNativeAppSearch_neverOpenChromeForNativeApps() {
        val chained = StepExecutionPlanner.classify(
            "Open Instagram, tap Search, type travel, scroll down, go back",
            installedApps,
        )
        assertTrue(chained is CommandClassification.ActionPlan)
        val chainedSteps = (chained as CommandClassification.ActionPlan).task.steps
        assertEquals(5, chainedSteps.size)
        assertEquals(StepActionKind.OPEN_APP, chainedSteps[0].actionKind)
        assertEquals(StepActionKind.TAP_ELEMENT, chainedSteps[1].actionKind)
        assertEquals(StepActionKind.TYPE_TEXT, chainedSteps[2].actionKind)
        assertEquals(StepActionKind.SCROLL_SCREEN, chainedSteps[3].actionKind)
        assertEquals(StepActionKind.NAVIGATE_BACK, chainedSteps[4].actionKind)

        // Shortest direct native YouTube search -> 1 step directly to YouTube results, NEVER opens Chrome!
        val ytPlan = (StepExecutionPlanner.classify("Open YouTube and search Minecraft", installedApps) as CommandClassification.ActionPlan).task
        assertEquals(1, ytPlan.steps.size)
        assertEquals("com.google.android.youtube", ytPlan.steps[0].targetPackage)
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, ytPlan.steps[0].actionKind)
        assertNull(ytPlan.steps[0].url)

        // Shortest direct Chrome search -> 1 step directly to Chrome search URL (no blank tab!)
        val chromePlan = (StepExecutionPlanner.classify("Open Chrome and search weather", installedApps) as CommandClassification.ActionPlan).task
        assertEquals(1, chromePlan.steps.size)
        assertEquals(StepActionKind.OPEN_BROWSER_SEARCH_URL, chromePlan.steps[0].actionKind)
        assertEquals("com.android.chrome", chromePlan.steps[0].targetPackage)

        // Browser-redirect guard protects native apps
        val chromeCmd = LavaCommand.OpenApp("com.android.chrome", "Chrome")
        val guarded = StepExecutionPlanner.guardAgainstUnrequestedBrowserRedirect(
            command = chromeCmd,
            lastUserText = "open youtube and search anything",
            installedApps = installedApps,
        ) as LavaCommand.OpenApp
        assertEquals("com.google.android.youtube", guarded.packageName)
    }

    @Test
    fun exactUserReportedTypoCommand_andThanAndSearchFor_neverSwallowsIntoYoutubeQuery() {
        val exactVariants = listOf(
            "open youtube and search for anything and than open chrome and search anything",
            "open youtube and search anything than open chrome and search anything",
            "open youtube and search for anything afterwards go to chrome and search anything",
        )
        exactVariants.forEach { cmd ->
            val classified = StepExecutionPlanner.classify(cmd, installedApps)
            assertTrue("Expected ActionPlan for '$cmd'", classified is CommandClassification.ActionPlan)
            val steps = (classified as CommandClassification.ActionPlan).task.steps
            assertEquals("Expected 2 shortest direct steps for '$cmd'", 2, steps.size)
            assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, steps[0].actionKind)
            assertEquals("com.google.android.youtube", steps[0].targetPackage)
            assertEquals("anything", steps[0].textPayload)
            assertEquals(StepActionKind.OPEN_BROWSER_SEARCH_URL, steps[1].actionKind)
            assertEquals("com.android.chrome", steps[1].targetPackage)
            assertEquals("anything", steps[1].textPayload)
        }
    }

    @Test
    fun understandFirstRouting_selectsCompoundCommandsWhileKeepingChatAndSimpleCommandsInstant() {
        // Compound / multi-app commands MUST go through AI intent understanding first
        assertTrue(
            StepExecutionPlanner.requiresAiIntentUnderstanding(
                "open youtube and search for anything and than open chrome and search anything",
                installedApps,
            )
        )
        assertTrue(
            StepExecutionPlanner.requiresAiIntentUnderstanding(
                "WhatsApp khol ke Rahul ko Hi bhej do aur phir YouTube khol ke songs search karo",
                installedApps,
            )
        )

        // Pure casual conversation -> 0ms overhead (never routed to AI command planner)
        assertFalse(StepExecutionPlanner.requiresAiIntentUnderstanding("Hello Lava", installedApps))
        assertFalse(StepExecutionPlanner.requiresAiIntentUnderstanding("Explain quantum entanglement simply", installedApps))
        assertFalse(StepExecutionPlanner.requiresAiIntentUnderstanding("Aaj mausam kaisa hai?", installedApps))

        // Simple 1-step commands -> instant local (<5ms)
        assertFalse(StepExecutionPlanner.requiresAiIntentUnderstanding("Open YouTube", installedApps))
        assertFalse(StepExecutionPlanner.requiresAiIntentUnderstanding("Go back", installedApps))
    }

    @Test
    fun contaminatedTypeTextGuard_splitsSwallowedTailAndPreservesCleanMultiWordQueries() {
        val split = StepExecutionPlanner.splitContaminatedTypeText(
            rawText = "anything and than open chrome and search anything",
            installedApps = installedApps,
        )
        assertTrue("Expected contaminated text to be split", split != null)
        assertEquals("anything", split!!.first)
        assertEquals(1, split.second.size)
        assertEquals(StepActionKind.OPEN_BROWSER_SEARCH_URL, split.second[0].actionKind)
        assertEquals("com.android.chrome", split.second[0].targetPackage)
        assertEquals("anything", split.second[0].textPayload)

        // Clean multi-word text with "and" must NOT be split
        assertNull(StepExecutionPlanner.splitContaminatedTypeText("Tom and Jerry", installedApps))
        assertNull(StepExecutionPlanner.splitContaminatedTypeText("cats and dogs funny videos", installedApps))
    }

    @Test
    fun fastAiCommandPlanner_usesUnderstoodGoalAndSanitizesContaminatedQueryIfModelSlips() {
        val slippedJson = """
            {
              "is_action": true,
              "understood_goal": "Search anything on YouTube, then search anything on Chrome",
              "steps": [
                {"action": "open_app", "app": "YouTube"},
                {"action": "search", "app": "YouTube", "query": "anything and than open chrome and search anything"}
              ]
            }
        """.trimIndent()
        val parsed = FastAiCommandPlanner.parseJsonPlan(
            jsonText = slippedJson,
            rawCommand = "open youtube and search for anything and than open chrome and search anything",
            installedApps = installedApps,
        )
        assertTrue(parsed is CommandClassification.ActionPlan)
        val task = (parsed as CommandClassification.ActionPlan).task
        assertEquals("Search anything on YouTube, then search anything on Chrome", task.summaryTitle)
        assertEquals(2, task.steps.size)
        assertEquals("com.google.android.youtube", task.steps[0].targetPackage)
        assertEquals("anything", task.steps[0].textPayload)
        assertEquals("com.android.chrome", task.steps[1].targetPackage)
        assertEquals("anything", task.steps[1].textPayload)
    }

    @Test
    fun whatsappPhoneNormalizationAndDirectHindiPhoneCall_workWithoutConfirmationPopup() {
        // 10-digit Indian local numbers and 0-prefixed numbers automatically get country code for WhatsApp deep links
        assertEquals(
            "919876543210",
            com.example.control.CommunicationWorkflowController.normalizeWhatsAppPhone("9876543210", "91"),
        )
        assertEquals(
            "919876543210",
            com.example.control.CommunicationWorkflowController.normalizeWhatsAppPhone("098765 43210", "91"),
        )
        assertEquals(
            "919876543210",
            com.example.control.CommunicationWorkflowController.normalizeWhatsAppPhone("+91 98765-43210", "91"),
        )
        assertEquals(
            "14155550199",
            com.example.control.CommunicationWorkflowController.normalizeWhatsAppPhone("+1 (415) 555-0199", "91"),
        )

        // Hindi direct phone call -> 1 single direct step, zero yes/no confirmation popup!
        val callPlan = StepExecutionPlanner.classify("Rahul को फोन कर दो", installedApps)
        assertTrue(callPlan is CommandClassification.ActionPlan)
        val steps = (callPlan as CommandClassification.ActionPlan).task.steps
        assertEquals(1, steps.size)
        assertEquals(StepActionKind.DIRECT_PHONE_CALL, steps[0].actionKind)
        assertEquals("Rahul", steps[0].recipient)

        assertNull(
            AutonomousTaskGuard.buildConfirmationIfRequired(
                "call_1",
                LavaCommand.CommunicationOp(action = "call", recipient = "Rahul"),
            )
        )
    }

    @Test
    fun hybridNlp_handlesColloquialHindiHinglishAndMidExecutionCorrections() {
        // 1. "YouTube khol bhai, lo-fi beats search kar aur pehla video chala de."
        val ytColloquial = "YouTube khol bhai, lo-fi beats search kar aur pehla video chala de."
        assertTrue(StepExecutionPlanner.requiresAiIntentUnderstanding(ytColloquial, installedApps))
        val ytPlan = StepExecutionPlanner.classify(ytColloquial, installedApps)
        assertTrue(ytPlan is CommandClassification.ActionPlan)
        val ytSteps = (ytPlan as CommandClassification.ActionPlan).task.steps
        assertTrue(ytSteps.size >= 2)
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, ytSteps[0].actionKind)
        assertEquals("com.google.android.youtube", ytSteps[0].targetPackage)
        assertTrue(ytSteps[0].textPayload.orEmpty().contains("lo-fi beats", ignoreCase = true))
        assertTrue(ytSteps.any { it.actionKind == StepActionKind.TAP_ELEMENT })

        // 2. "Chrome pe weather search karo aur uske baad WhatsApp pe Rahul ko hi bhej do."
        val chromeWa = "Chrome pe weather search karo aur uske baad WhatsApp pe Rahul ko hi bhej do."
        assertTrue(StepExecutionPlanner.requiresAiIntentUnderstanding(chromeWa, installedApps))
        val chromeWaPlan = StepExecutionPlanner.classify(chromeWa, installedApps) as CommandClassification.ActionPlan
        assertTrue(chromeWaPlan.task.steps.size >= 2)
        assertEquals(StepActionKind.OPEN_BROWSER_SEARCH_URL, chromeWaPlan.task.steps[0].actionKind)
        assertEquals("weather", chromeWaPlan.task.steps[0].textPayload)
        val waStep = chromeWaPlan.task.steps.firstOrNull { it.targetPackage == "com.whatsapp" }
        assertTrue(waStep != null)
        assertEquals("Rahul", waStep!!.recipient)

        // 3. "Pehle Settings open karna, Wi-Fi check karna, phir YouTube par cricket highlights search kar dena."
        val multiSettings = "Pehle Settings open karna, Wi-Fi check karna, phir YouTube par cricket highlights search kar dena."
        assertTrue(StepExecutionPlanner.requiresAiIntentUnderstanding(multiSettings, installedApps))
        val settingsPlan = StepExecutionPlanner.classify(multiSettings, installedApps) as CommandClassification.ActionPlan
        assertTrue(settingsPlan.task.steps.size >= 3)
        assertEquals(StepActionKind.OPEN_APP, settingsPlan.task.steps[0].actionKind)
        assertEquals("com.android.settings", settingsPlan.task.steps[0].targetPackage)
        assertTrue(
            settingsPlan.task.steps.any {
                it.targetElementQuery.orEmpty().contains("Wi-Fi", ignoreCase = true) ||
                    it.title.contains("Wi-Fi", ignoreCase = true)
            }
        )
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, settingsPlan.task.steps.last().actionKind)
        assertEquals("com.google.android.youtube", settingsPlan.task.steps.last().targetPackage)
        assertTrue(settingsPlan.task.steps.last().textPayload.orEmpty().contains("cricket highlights", ignoreCase = true))

        // 4. Mid-execution correction detection: "Nahi ruk, Chrome nahi YouTube khol."
        val replaceIntent = StepExecutionPlanner.detectMidExecutionModification(
            rawInput = "Nahi ruk, Chrome nahi YouTube khol.",
            activeTask = chromeWaPlan.task,
            installedApps = installedApps,
        )
        assertEquals(MidExecutionModificationKind.REPLACE_PENDING_PLAN, replaceIntent.kind)

        // 5. Mid-execution send cancellation: "Message mat bhej, sirf chat open kar."
        val cancelSend = StepExecutionPlanner.detectMidExecutionModification(
            rawInput = "Message mat bhej, sirf chat open kar.",
            activeTask = chromeWaPlan.task,
            installedApps = installedApps,
        )
        assertEquals(MidExecutionModificationKind.CANCEL_SEND_KEEP_CHAT, cancelSend.kind)
    }

    @Test
    fun contaminatedPayloadDetector_flagsSemanticReplanAndValidatesPlanSchemaAndStreamingPrep() {
        val detection = StepExecutionPlanner.detectContaminatedTypePayload(
            rawText = "lofi beats and then open whatsapp and message Rahul hi",
            installedApps = installedApps,
        )
        assertTrue(detection != null)
        assertTrue(detection!!.requiresSemanticReplan)
        assertEquals("lofi beats", detection.cleanFirstText)

        // Schema validation rejects cyclic dependencies and enforces confirmation on destructive delete!
        val cyclicSteps = listOf(
            ExecutionStep(id = "s1", index = 1, title = "Step 1", actionKind = StepActionKind.OPEN_APP, dependencies = listOf("s2")),
            ExecutionStep(id = "s2", index = 2, title = "Step 2", actionKind = StepActionKind.OPEN_APP, dependencies = listOf("s1")),
        )
        val cyclicCheck = FastAiCommandPlanner.validatePlannedSteps(cyclicSteps)
        assertFalse(cyclicCheck.isValid)

        val deleteStep = listOf(
            ExecutionStep(
                id = "s1",
                index = 1,
                title = "Delete archive",
                actionKind = StepActionKind.FILE_OPERATION,
                fileAction = "delete",
                requiresConfirmation = false,
            )
        )
        val validatedDelete = FastAiCommandPlanner.validatePlannedSteps(deleteStep)
        assertTrue(validatedDelete.isValid)
        assertTrue(
            "Destructive file delete must auto-enforce confirmation",
            validatedDelete.sanitizedSteps.first().requiresConfirmation,
        )

        // Streaming provisional prep ONLY extracts safe reversible hints (never dispatches UI actions)
        val prep = FastAiCommandPlanner.extractProvisionalPrep(
            partialTranscript = "YouTube khol aur Chrome pe",
            installedApps = installedApps,
        )
        assertTrue(prep.reversibleOnly)
        assertTrue(prep.prefetchedPackages.contains("com.google.android.youtube"))
        assertTrue(prep.prefetchedPackages.contains("com.android.chrome"))
    }

    @Test
    fun dynamicTaskGraphController_supportsMidRunAppendReplaceCancelDependenciesAndNonUiPrepBatching() = runTest {
        // Case A: Dynamic append & cancel pending send mid-execution without repeating completed step 1!
        val controller = DynamicTaskGraphController()
        val executedIds = mutableListOf<String>()
        var openCount = 0

        val initialPlan = PlannedStepTask(
            id = "dyn_1",
            originalCommand = "Open WhatsApp and message Rahul",
            summaryTitle = "WhatsApp Rahul",
            steps = listOf(
                ExecutionStep(
                    id = "s1_open",
                    index = 1,
                    title = "Open WhatsApp",
                    actionKind = StepActionKind.OPEN_APP,
                    targetPackage = "com.whatsapp",
                ),
                ExecutionStep(
                    id = "s2_send",
                    index = 2,
                    title = "Send message to Rahul",
                    actionKind = StepActionKind.CLICK_SEND_BUTTON,
                    targetPackage = "com.whatsapp",
                    recipient = "Rahul",
                    textPayload = "Hi",
                    dependencies = listOf("s1_open"),
                ),
            ),
        )

        val engine = StepExecutionEngine(
            stepExecutor = SingleStepExecutor { step ->
                executedIds.add(step.id)
                if (step.id == "s1_open") {
                    openCount++
                    // Mid-run user says: "Message mat bhej, sirf chat open kar" + append new step!
                    controller.cancelPendingMatching("User cancelled message send") {
                        it.actionKind == StepActionKind.CLICK_SEND_BUTTON
                    }
                    controller.appendSteps(
                        listOf(
                            ExecutionStep(
                                id = "s3_open_chat",
                                index = 3,
                                title = "Open Rahul chat",
                                actionKind = StepActionKind.TAP_ELEMENT,
                                targetElementQuery = "Rahul",
                                dependencies = listOf("s1_open"),
                            )
                        ),
                        reason = "Open chat only",
                    )
                }
                StepOutcome(success = true, detail = "Executed ${step.id}")
            },
        )

        val runResult = engine.executePlan(initialPlan, dynamicController = controller) {}
        assertTrue(runResult.completed)
        assertEquals(1, openCount) // Never repeated completed s1_open!
        assertEquals(listOf("s1_open", "s3_open_chat"), executedIds)
        assertEquals(StepStatus.CANCELLED, runResult.finalState.steps.first { it.id == "s2_send" }.status)
        assertEquals(StepStatus.COMPLETED, runResult.finalState.steps.first { it.id == "s3_open_chat" }.status)

        // Case B: Mid-run replacement ("Nahi ruk, Chrome nahi YouTube khol") preserves completed step
        val replaceController = DynamicTaskGraphController()
        val executedReplace = mutableListOf<String>()
        val replacePlan = PlannedStepTask(
            id = "dyn_2",
            originalCommand = "Open Settings then Chrome",
            summaryTitle = "Settings then Chrome",
            steps = listOf(
                ExecutionStep(id = "r1", index = 1, title = "Open Settings", actionKind = StepActionKind.OPEN_APP, targetPackage = "com.android.settings"),
                ExecutionStep(id = "r2_chrome", index = 2, title = "Open Chrome", actionKind = StepActionKind.OPEN_APP, targetPackage = "com.android.chrome"),
            ),
        )
        val replaceEngine = StepExecutionEngine(
            stepExecutor = SingleStepExecutor { step ->
                executedReplace.add(step.id)
                if (step.id == "r1") {
                    replaceController.replacePendingSteps(
                        listOf(
                            ExecutionStep(id = "r2_youtube", index = 2, title = "Open YouTube", actionKind = StepActionKind.OPEN_APP, targetPackage = "com.google.android.youtube")
                        ),
                        reason = "Switched to YouTube",
                    )
                }
                StepOutcome(success = true, detail = "Done ${step.id}")
            },
        )
        val replaceRes = replaceEngine.executePlan(replacePlan, dynamicController = replaceController) {}
        assertTrue(replaceRes.completed)
        assertEquals(listOf("r1", "r2_youtube"), executedReplace)

        // Case C: Concurrent non-UI prep batching runs compatible DIRECT prep steps concurrently while serializing UI steps
        var activeNonUi = 0
        var maxConcurrentNonUi = 0
        var activeUi = 0
        var maxConcurrentUi = 0
        val batchPlan = PlannedStepTask(
            id = "dyn_batch",
            originalCommand = "Prep then UI",
            summaryTitle = "Batch prep then UI",
            steps = listOf(
                ExecutionStep(id = "p1", index = 1, title = "Prep 1", actionKind = StepActionKind.NOTIFY_USER, mode = StepExecutionMode.DIRECT, canBatchNonUiPrep = true),
                ExecutionStep(id = "p2", index = 2, title = "Prep 2", actionKind = StepActionKind.NOTIFY_USER, mode = StepExecutionMode.DIRECT, canBatchNonUiPrep = true),
                ExecutionStep(id = "u1", index = 3, title = "UI Tap 1", actionKind = StepActionKind.TAP_ELEMENT, mode = StepExecutionMode.ACCESSIBILITY_UI, targetElementQuery = "Play", dependencies = listOf("p1", "p2")),
                ExecutionStep(id = "u2", index = 4, title = "UI Tap 2", actionKind = StepActionKind.TAP_ELEMENT, mode = StepExecutionMode.ACCESSIBILITY_UI, targetElementQuery = "Fullscreen", dependencies = listOf("u1")),
            ),
        )
        val batchEngine = StepExecutionEngine(
            stepExecutor = SingleStepExecutor { step ->
                if (step.canBatchNonUiPrep) {
                    activeNonUi++
                    if (activeNonUi > maxConcurrentNonUi) maxConcurrentNonUi = activeNonUi
                    delay(40L)
                    activeNonUi--
                } else {
                    activeUi++
                    if (activeUi > maxConcurrentUi) maxConcurrentUi = activeUi
                    delay(20L)
                    activeUi--
                }
                StepOutcome(success = true, detail = "Done ${step.id}")
            },
        )
        val batchRes = batchEngine.executePlan(batchPlan) {}
        assertTrue(batchRes.completed)
        assertEquals(2, maxConcurrentNonUi)
        assertEquals(1, maxConcurrentUi)
    }

    @Test
    fun greetingsWithKaroSuffix_neverRouteToAutomationAndPreserveNormalChat() {
        val greetingVariants = listOf(
            "Hello karo",
            "Hi karo",
            "Namaste karo",
            "Hello",
            "How are you?",
            "Hey Lava hello",
        )
        greetingVariants.forEach { text ->
            val routing = StepExecutionPlanner.analyzeAndRoute(text, installedApps)
            assertEquals("Expected NORMAL_CHAT for '$text'", CommandComplexity.NORMAL_CHAT, routing.complexity)
            assertEquals("Expected DIRECT_CHAT for '$text'", RoutingPath.DIRECT_CHAT, routing.routingPath)
            assertTrue(routing.classification is CommandClassification.NormalChat)
            assertFalse(StepExecutionPlanner.mightBeComplexActionCommand(text, installedApps))
            assertFalse(StepExecutionPlanner.requiresAiIntentUnderstanding(text, installedApps))
        }
    }

    @Test
    fun anaphoricContextResolution_preservesOriginalTranscriptAndBlocksUnresolvedRefs() {
        val raw = "Uske andar lo-fi music search karo"
        val ctx = CommandResolutionContext(
            lastCommand = "Open YouTube",
            lastAppPackage = "com.google.android.youtube",
            lastAppLabel = "YouTube",
        )
        val routing = StepExecutionPlanner.analyzeAndRoute(raw, installedApps, ctx)
        assertEquals(raw, routing.analysis.originalTranscript)
        assertTrue(routing.analysis.contextReferences.any { it.startsWith("prior_app:") })
        assertTrue(routing.classification is CommandClassification.ActionPlan)
        val plan = (routing.classification as CommandClassification.ActionPlan).task
        assertEquals("com.google.android.youtube", plan.steps.first().targetPackage)

        // Replay prior command while preserving originalTranscript intact
        val replayRouting = StepExecutionPlanner.analyzeAndRoute("Jo pehle bola tha wahi karna", installedApps, ctx)
        assertEquals("Jo pehle bola tha wahi karna", replayRouting.analysis.originalTranscript)
        assertTrue(replayRouting.analysis.contextReferences.any { it.startsWith("prior_command:") })
        assertTrue(replayRouting.classification is CommandClassification.ActionPlan)

        // Empty prior context for anaphoric reference -> NeedsClarification instead of blind execution
        val missingCtxRouting = StepExecutionPlanner.analyzeAndRoute("Uske andar search karo", installedApps, CommandResolutionContext())
        assertEquals(RoutingPath.CLARIFICATION_NEEDED, missingCtxRouting.routingPath)
        assertTrue(missingCtxRouting.classification is CommandClassification.NeedsClarification)
    }

    @Test
    fun semanticValidation_blocksMissingParamsContradictionsAndInvalidDependencies() {
        // Missing search query
        val bareSearch = StepExecutionPlanner.analyzeAndRoute("YouTube par search karo", installedApps)
        assertEquals(RoutingPath.CLARIFICATION_NEEDED, bareSearch.routingPath)
        assertTrue(bareSearch.classification is CommandClassification.NeedsClarification)
        assertTrue(bareSearch.validation.issues.any { it.code == "MISSING_SEARCH_QUERY" })

        // Contradictory command
        val contradiction = StepExecutionPlanner.analyzeAndRoute("WhatsApp kholo aur mat kholo", installedApps)
        assertEquals(RoutingPath.CLARIFICATION_NEEDED, contradiction.routingPath)
        assertTrue(contradiction.validation.issues.any { it.code == "CONTRADICTORY_INTENT" })

        // Invalid dependency ordering
        val analysis = StepExecutionPlanner.analyzeLocally("Open Settings then Open Chrome", installedApps)
        val invalidDepPlan = CommandClassification.ActionPlan(
            PlannedStepTask(
                id = "bad_dep",
                originalCommand = "Open Settings then Chrome",
                summaryTitle = "Bad dep",
                steps = listOf(
                    ExecutionStep(
                        id = "s1",
                        index = 1,
                        title = "Open Settings",
                        actionKind = StepActionKind.OPEN_APP,
                        targetPackage = "com.android.settings",
                        dependencies = listOf("non_existent_step"),
                    )
                ),
            )
        )
        val invalidResult = StepExecutionPlanner.validateSemantically(analysis, invalidDepPlan, installedApps)
        assertFalse(invalidResult.isValid)
        assertTrue(invalidResult.issues.any { it.code == "INVALID_DEPENDENCY_ORDER" })
    }

    @Test
    fun multiFactorComplexityRouting_separatesSimpleMediumAndComplex() {
        val simple = StepExecutionPlanner.analyzeAndRoute("Open YouTube", installedApps)
        assertEquals(CommandComplexity.SIMPLE, simple.complexity)
        assertEquals(RoutingPath.LOCAL_FAST_PATH, simple.routingPath)

        val medium = StepExecutionPlanner.analyzeAndRoute(
            "Open YouTube and search Hero and then open Chrome and search Hello",
            installedApps,
        )
        assertTrue(medium.complexity == CommandComplexity.MEDIUM || medium.complexity == CommandComplexity.COMPLEX)
        assertTrue(medium.classification is CommandClassification.ActionPlan)

        val complex = StepExecutionPlanner.analyzeAndRoute(
            "YouTube khol bhai, lo-fi beats search kar aur pehla video chala de aur uske baad WhatsApp pe Rahul ko bhej de",
            installedApps,
        )
        assertEquals(CommandComplexity.COMPLEX, complex.complexity)
        assertEquals(RoutingPath.AI_PLANNER_PATH, complex.routingPath)
    }

    @Test
    fun stepExecutionLifecycle_emitsReadyWaitingVerifyingBlockedAndPrivacySafeMetrics() = runTest {
        val seenStatuses = linkedSetOf<StepStatus>()
        val plan = PlannedStepTask(
            id = "lifecycle_dag",
            originalCommand = "Wait for prep, tap Verified Button",
            summaryTitle = "Lifecycle test",
            steps = listOf(
                ExecutionStep(
                    id = "s1_wait",
                    index = 1,
                    title = "Wait settle",
                    actionKind = StepActionKind.WAIT_FOR_CONDITION,
                    waitConditionText = "Ready",
                ),
                ExecutionStep(
                    id = "s2_tap",
                    index = 2,
                    title = "Tap Ready Button",
                    actionKind = StepActionKind.TAP_ELEMENT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    targetElementQuery = "Ready Button",
                    dependencies = listOf("s1_wait"),
                    verificationRequirement = "Confirm target view changed",
                ),
                ExecutionStep(
                    id = "s3_blocked",
                    index = 3,
                    title = "Blocked step",
                    actionKind = StepActionKind.OPEN_APP,
                    targetPackage = "com.android.settings",
                    dependencies = listOf("missing_dep"),
                ),
            ),
        )
        val engine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, _ ->
                StepOutcome(
                    success = true,
                    modeUsed = step.mode,
                    detail = "Executed ${step.id}",
                )
            },
        )
        val result = engine.executePlan(plan) { state ->
            state.steps.forEach { seenStatuses.add(it.status) }
        }
        assertTrue(seenStatuses.contains(StepStatus.WAITING))
        assertTrue(seenStatuses.contains(StepStatus.VERIFYING))
        assertTrue(seenStatuses.contains(StepStatus.COMPLETED))
        // Step with missing prerequisite becomes BLOCKED rather than executing blindly
        assertEquals(StepStatus.BLOCKED, result.finalState.steps.first { it.id == "s3_blocked" }.status)
        assertFalse(result.completed)
        assertTrue(result.latencyMetrics.totalEndToEndMs >= 0L)
    }

    @Test
    fun plannerJson_parsesClarificationQuestionIntoNeedsClarification() {
        val json = """
            {
              "is_action": true,
              "clarification_question": "Which contact named Rahul should I message?",
              "understood_goal": "Send WhatsApp message to Rahul",
              "steps": []
            }
        """.trimIndent()
        val parsed = FastAiCommandPlanner.parseJsonPlan(
            jsonText = json,
            rawCommand = "Message Rahul",
            installedApps = installedApps,
        )
        assertTrue(parsed is CommandClassification.NeedsClarification)
        val clarify = parsed as CommandClassification.NeedsClarification
        assertEquals("Which contact named Rahul should I message?", clarify.question)
    }

    @Test
    fun installedNativeApp_neverRoutesToChromeAcrossUrlSearchOrLiveGuardrails() {
        val ytUrlRouting = StepExecutionPlanner.analyzeAndRoute("youtube.com kholo", installedApps)
        assertTrue(ytUrlRouting.classification is CommandClassification.ActionPlan)
        val ytUrlStep = (ytUrlRouting.classification as CommandClassification.ActionPlan).task.steps.first()
        assertEquals(StepActionKind.OPEN_APP, ytUrlStep.actionKind)
        assertEquals("com.google.android.youtube", ytUrlStep.targetPackage)

        val ytSearchUrlRouting = StepExecutionPlanner.analyzeAndRoute(
            "https://www.youtube.com/results?search_query=lo-fi+beats open karo",
            installedApps,
        )
        assertTrue(ytSearchUrlRouting.classification is CommandClassification.ActionPlan)
        val ytSearchStep = (ytSearchUrlRouting.classification as CommandClassification.ActionPlan).task.steps.first()
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, ytSearchStep.actionKind)
        assertEquals("com.google.android.youtube", ytSearchStep.targetPackage)
        assertEquals("lo-fi beats", ytSearchStep.textPayload)

        val alreadyOpenRouting = StepExecutionPlanner.analyzeAndRoute(
            "YouTube open hai usme Hero search karo",
            installedApps,
        )
        assertTrue(alreadyOpenRouting.classification is CommandClassification.ActionPlan)
        val alreadyOpenStep = (alreadyOpenRouting.classification as CommandClassification.ActionPlan).task.steps.first()
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, alreadyOpenStep.actionKind)
        assertEquals("com.google.android.youtube", alreadyOpenStep.targetPackage)
        assertEquals("Hero", alreadyOpenStep.textPayload)

        val fgRouting = StepExecutionPlanner.analyzeAndRoute(
            rawTranscript = "Isme cricket highlights search karo",
            installedApps = installedApps,
            context = CommandResolutionContext(
                activeForegroundPackage = "com.google.android.youtube",
                activeForegroundLabel = "YouTube",
            ),
        )
        assertTrue(fgRouting.classification is CommandClassification.ActionPlan)
        val fgStep = (fgRouting.classification as CommandClassification.ActionPlan).task.steps.first()
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, fgStep.actionKind)
        assertEquals("com.google.android.youtube", fgStep.targetPackage)
        assertEquals("cricket highlights", fgStep.textPayload)

        val guardedOpenChrome = StepExecutionPlanner.guardAgainstUnrequestedBrowserRedirect(
            command = LavaCommand.OpenApp("com.android.chrome", "Chrome"),
            lastUserText = "youtube.com open karo",
            installedApps = installedApps,
        )
        assertTrue(guardedOpenChrome is LavaCommand.OpenApp)
        assertEquals("com.google.android.youtube", (guardedOpenChrome as LavaCommand.OpenApp).packageName)

        val guardedTypeDomain = StepExecutionPlanner.guardAgainstUnrequestedBrowserRedirect(
            command = LavaCommand.TypeText("youtube.com"),
            lastUserText = "Open youtube",
            installedApps = installedApps,
        )
        assertTrue(guardedTypeDomain is LavaCommand.OpenApp)
        assertEquals("com.google.android.youtube", (guardedTypeDomain as LavaCommand.OpenApp).packageName)

        val guardedVisualChrome = StepExecutionPlanner.guardAgainstUnrequestedBrowserRedirect(
            command = LavaCommand.VisualInteract("Open Chrome and search youtube.com"),
            lastUserText = "Mera YouTube kholo",
            installedApps = installedApps,
        )
        assertTrue(guardedVisualChrome is LavaCommand.OpenApp)
        assertEquals("com.google.android.youtube", (guardedVisualChrome as LavaCommand.OpenApp).packageName)

        val aiChromeUrlJson = """
            {
              "is_action": true,
              "understood_goal": "Search Hero on YouTube",
              "steps": [
                {"action": "open_url", "app": "Chrome", "url": "https://www.youtube.com/results?search_query=Hero"}
              ]
            }
        """.trimIndent()
        val aiParsed = FastAiCommandPlanner.parseJsonPlan(aiChromeUrlJson, "Search Hero on YouTube", installedApps)
        assertTrue(aiParsed is CommandClassification.ActionPlan)
        val aiStep = (aiParsed as CommandClassification.ActionPlan).task.steps.first()
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, aiStep.actionKind)
        assertEquals("com.google.android.youtube", aiStep.targetPackage)
        assertEquals("Hero", aiStep.textPayload)
    }

    @Test
    fun unavailableApp_returnsClarificationQuestionInsteadOfSilentChrome() {
        val appsWithoutTelegram = installedApps
        val tgRouting = StepExecutionPlanner.analyzeAndRoute("Open Telegram", appsWithoutTelegram)
        assertEquals(RoutingPath.CLARIFICATION_NEEDED, tgRouting.routingPath)
        assertTrue(tgRouting.classification is CommandClassification.NeedsClarification)
        val tgClarify = tgRouting.classification as CommandClassification.NeedsClarification
        assertTrue(tgClarify.question.contains("Telegram", ignoreCase = true))
        assertTrue(tgClarify.question.contains("available nahi hai", ignoreCase = true))
        assertTrue(tgClarify.question.contains("Chrome", ignoreCase = true))
        assertEquals("Telegram", tgClarify.unavailableAppName)

        val appsWithoutWhatsApp = installedApps.filterNot { it.packageName == "com.whatsapp" }
        val waRouting = StepExecutionPlanner.analyzeAndRoute("WhatsApp pe Rahul ko Hi bhejo", appsWithoutWhatsApp)
        assertEquals(RoutingPath.CLARIFICATION_NEEDED, waRouting.routingPath)
        assertTrue(waRouting.classification is CommandClassification.NeedsClarification)
        val waClarify = waRouting.classification as CommandClassification.NeedsClarification
        assertTrue(waClarify.question.contains("WhatsApp", ignoreCase = true))
        assertTrue(waClarify.question.contains("Chrome", ignoreCase = true))
        assertTrue(waClarify.question.contains("SMS", ignoreCase = true))
        assertEquals("WHATSAPP_MESSAGE", waClarify.pendingActionKind)

        val aiMissingAppJson = """
            {
              "is_action": true,
              "understood_goal": "Search funny reels on Snapchat",
              "steps": [
                {"action": "search", "app": "Snapchat", "query": "funny reels"}
              ]
            }
        """.trimIndent()
        val aiMissing = FastAiCommandPlanner.parseJsonPlan(
            jsonText = aiMissingAppJson,
            rawCommand = "Search funny reels on Snapchat",
            installedApps = installedApps,
        )
        assertTrue(aiMissing is CommandClassification.NeedsClarification)
        val aiClarify = aiMissing as CommandClassification.NeedsClarification
        assertEquals("Snapchat", aiClarify.unavailableAppName)
        assertEquals("funny reels", aiClarify.pendingQuery)
    }

    @Test
    fun unavailableAppClarification_followUpResolvesToBrowserOrAlternateAppOrSms() {
        val searchClarifyCtx = CommandResolutionContext(
            pendingUnavailableApp = "Snapchat",
            pendingClarificationAction = "SEARCH",
            pendingClarificationQuery = "funny reels",
        )
        val browserFollowUp = StepExecutionPlanner.analyzeAndRoute(
            rawTranscript = "Haan Chrome browser me kar do",
            installedApps = installedApps,
            context = searchClarifyCtx,
        )
        assertTrue(browserFollowUp.classification is CommandClassification.ActionPlan)
        val browserStep = (browserFollowUp.classification as CommandClassification.ActionPlan).task.steps.first()
        assertEquals(StepActionKind.OPEN_BROWSER_SEARCH_URL, browserStep.actionKind)
        assertEquals("com.android.chrome", browserStep.targetPackage)
        assertEquals("funny reels", browserStep.textPayload)

        val altAppFollowUp = StepExecutionPlanner.analyzeAndRoute(
            rawTranscript = "YouTube me kar do",
            installedApps = installedApps,
            context = searchClarifyCtx,
        )
        assertTrue(altAppFollowUp.classification is CommandClassification.ActionPlan)
        val ytStep = (altAppFollowUp.classification as CommandClassification.ActionPlan).task.steps.first()
        assertEquals(StepActionKind.IN_APP_SEARCH_INTENT, ytStep.actionKind)
        assertEquals("com.google.android.youtube", ytStep.targetPackage)
        assertEquals("funny reels", ytStep.textPayload)

        val appsWithoutWa = installedApps.filterNot { it.packageName == "com.whatsapp" } +
            InstalledAppInfo("Messages", "com.google.android.apps.messaging")
        val waClarifyCtx = CommandResolutionContext(
            pendingUnavailableApp = "WhatsApp",
            pendingClarificationAction = "WHATSAPP_MESSAGE",
            pendingClarificationRecipient = "Rahul",
            pendingClarificationMessage = "Hi",
        )
        val smsFollowUp = StepExecutionPlanner.analyzeAndRoute(
            rawTranscript = "SMS se bhej do",
            installedApps = appsWithoutWa,
            context = waClarifyCtx,
        )
        assertTrue(smsFollowUp.classification is CommandClassification.ActionPlan)
        val smsSteps = (smsFollowUp.classification as CommandClassification.ActionPlan).task.steps
        assertEquals(StepActionKind.DIRECT_SMS_CHAT, smsSteps.first().actionKind)
        assertEquals("Rahul", smsSteps.first().recipient)
        assertEquals("Hi", smsSteps.first().textPayload)
    }
}

