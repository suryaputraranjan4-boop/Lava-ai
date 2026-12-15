package com.example

import com.example.execution.CommandClassification
import com.example.execution.ExecutionStep
import com.example.execution.FastAiCommandPlanner
import com.example.execution.SingleStepExecutor
import com.example.execution.StepActionKind
import com.example.execution.StepExecutionEngine
import com.example.execution.StepExecutionMode
import com.example.execution.StepExecutionOverlayState
import com.example.execution.StepExecutionPlanner
import com.example.execution.StepOutcome
import com.example.execution.StepStatus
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
}
