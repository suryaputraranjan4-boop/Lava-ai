package com.example

import com.example.execution.CommandClassification
import com.example.execution.ContextualStepExecutor
import com.example.execution.ExecutionStep
import com.example.execution.FastAiCommandPlanner
import com.example.execution.IntelligentWaitingMonitor
import com.example.execution.NaturalTimeParser
import com.example.execution.PlannedStepTask
import com.example.execution.StepActionKind
import com.example.execution.StepExecutionEngine
import com.example.execution.StepExecutionMode
import com.example.execution.StepExecutionPlanner
import com.example.execution.StepOutcome
import com.example.execution.StepStatus
import com.example.execution.TimeWaitMode
import com.example.execution.VerifiedFileArtifact
import com.example.execution.WaitConditionSpec
import com.example.execution.WaitOperationKind
import com.example.execution.WaitingCompletionClassifier
import com.example.execution.WaitingEnvironmentProbe
import com.example.execution.WaitingEvaluation
import com.example.execution.WaitingProbeSnapshot
import com.example.execution.WaitingSignalEvent
import com.example.execution.WaitingSignalKind
import com.example.execution.WorkflowCheckpointCodec
import com.example.execution.WorkflowExecutionContext
import com.example.model.InstalledAppInfo
import com.example.model.LavaPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * Comprehensive verification suite covering:
 * - Two independent screen monitoring intervals (Normal Execution vs Waiting Operation)
 * - Unlimited-step long-horizon execution, context preservation, confirmation gates, & resume
 * - All 15 Long-Horizon End-to-End Scenarios (Examples 1..15)
 * - All 10 Waiting-Specific Scenarios (Waiting Examples 1..10)
 */
class LongHorizonWaitingExecutionTest {

    private val installedApps = listOf(
        InstalledAppInfo("Gemini", "com.google.android.apps.bard"),
        InstalledAppInfo("WhatsApp", "com.whatsapp"),
        InstalledAppInfo("Chrome", "com.android.chrome"),
        InstalledAppInfo("YouTube", "com.google.android.youtube"),
        InstalledAppInfo("Drive", "com.google.android.apps.docs"),
        InstalledAppInfo("Gmail", "com.google.android.gm"),
        InstalledAppInfo("Maps", "com.google.android.apps.maps"),
        InstalledAppInfo("Play Store", "com.android.vending"),
        InstalledAppInfo("Photos", "com.google.android.apps.photos"),
        InstalledAppInfo("Instagram", "com.instagram.android"),
        InstalledAppInfo("Files", "com.google.android.documentsui"),
        InstalledAppInfo("Settings", "com.android.settings"),
    )

    private val utcZone: TimeZone = TimeZone.getTimeZone("UTC")

    private fun utcTime(year: Int, monthZeroBased: Int, day: Int, hour24: Int, minute: Int): Long {
        return Calendar.getInstance(utcZone).apply {
            set(year, monthZeroBased, day, hour24, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    // -------------------------------------------------------------------------
    // 1. TWO INDEPENDENT SCREEN MONITORING INTERVALS
    // -------------------------------------------------------------------------

    @Test
    fun independentIntervals_defaultValuesAndDynamicMidTaskUpdate_neverInterfere() = runTest {
        val defaults = LavaPreferences()
        assertEquals("Default Normal Execution Interval must remain 2000ms", 2000L, defaults.screenIntervalMs)
        assertEquals("Default Waiting Operation Interval must be 5000ms", 5000L, defaults.waitingOperationIntervalMs)

        var normalIntervalMs = 1000L
        var waitingIntervalMs = 5000L
        var simulatedClock = 1_000_000L

        var waitTick = 0
        val waitProbe = WaitingEnvironmentProbe {
            waitTick++
            // Mid-wait, user updates Waiting Operation Interval from 5s -> 10s
            if (waitTick == 2) waitingIntervalMs = 10_000L
            when (waitTick) {
                1 -> WaitingProbeSnapshot(
                    timestampMs = simulatedClock,
                    visibleTexts = listOf("Downloading report.pdf", "35%"),
                    hasLoadingIndicator = true,
                    matchingFiles = listOf(VerifiedFileArtifact("report.pdf.crdownload", "/tmp/report.pdf.crdownload", 4096, isPartialTemp = true)),
                )
                2 -> WaitingProbeSnapshot(
                    timestampMs = simulatedClock,
                    visibleTexts = listOf("Downloading report.pdf", "80%"),
                    hasLoadingIndicator = true,
                    matchingFiles = listOf(VerifiedFileArtifact("report.pdf.crdownload", "/tmp/report.pdf.crdownload", 16384, isPartialTemp = true)),
                )
                else -> WaitingProbeSnapshot(
                    timestampMs = simulatedClock,
                    visibleTexts = listOf("Download complete"),
                    hasLoadingIndicator = false,
                    matchingFiles = listOf(VerifiedFileArtifact("report.pdf", "/downloads/report.pdf", 32768)),
                    isDownloadMarkedCompleteBySystem = true,
                )
            }
        }

        val monitor = IntelligentWaitingMonitor(
            probe = waitProbe,
            waitingIntervalMsProvider = { waitingIntervalMs },
            nowProvider = { simulatedClock },
            delayFn = { ms -> simulatedClock += ms },
        )

        val task = PlannedStepTask(
            id = "interval_test",
            originalCommand = "Open Chrome, wait for report download, then open WhatsApp",
            summaryTitle = "Interval isolation test",
            steps = listOf(
                ExecutionStep("s1", 1, "Open Chrome", StepActionKind.OPEN_APP, targetAppQuery = "Chrome", targetPackage = "com.android.chrome"),
                ExecutionStep("s2", 2, "Wait for PDF download", StepActionKind.WAIT_FOR_OPERATION, waitOperationKind = WaitOperationKind.FILE_DOWNLOAD, contextOutputKey = "downloaded_pdf"),
                ExecutionStep("s3", 3, "Open WhatsApp", StepActionKind.OPEN_APP, targetAppQuery = "WhatsApp", targetPackage = "com.whatsapp"),
            ),
        )

        val engine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, _ ->
                when (step.actionKind) {
                    StepActionKind.WAIT_FOR_OPERATION -> {
                        val res = monitor.awaitCompletion(WaitConditionSpec(WaitOperationKind.FILE_DOWNLOAD, expectedFileNameHint = "report.pdf"))
                        StepOutcome(
                            success = res.completed,
                            detail = res.detail,
                            discoveredFile = res.verifiedFile,
                            observedWaitIntervalsMs = res.observedIntervalsMs,
                        )
                    }
                    else -> StepOutcome(true, "Executed ${step.title}")
                }
            },
            normalIntervalMsProvider = { normalIntervalMs },
        )

        val result = engine.executePlan(task) {}
        assertTrue(result.completed)
        // Normal steps used 1000ms before AND after waiting (automatically exited waiting mode!)
        assertEquals(listOf(1000L, 1000L), result.context.observedNormalIntervalsMs)
        // Waiting step used 5000ms first tick, then dynamically switched to 10000ms second tick!
        assertEquals(listOf(5000L, 10000L), result.context.observedWaitingIntervalsMs)
        assertEquals("/downloads/report.pdf", result.context.getArtifact("downloaded_pdf"))
    }

    // -------------------------------------------------------------------------
    // 2. UNLIMITED STEPS + RECOVERABLE RETRY + INTERRUPTION RESUME
    // -------------------------------------------------------------------------

    @Test
    fun unlimitedSteps_twentyFiveStepWorkflow_executesCompletelyWithNoStepCap() = runTest {
        val steps = (1..25).map { i ->
            ExecutionStep(
                id = "step_$i",
                index = i,
                title = "Autonomous action #$i",
                actionKind = StepActionKind.TAP_ELEMENT,
                mode = StepExecutionMode.ACCESSIBILITY_UI,
                targetElementQuery = "Item $i",
                contextOutputKey = "out_$i",
            )
        }
        val task = PlannedStepTask("unlimited_25", "Execute 25 actions", "25-step workflow", steps)
        val engine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, _ ->
                StepOutcome(true, "Done ${step.index}", contextUpdates = mapOf(step.contextOutputKey!! to "v${step.index}"))
            },
        )
        val res = engine.executePlan(task) {}
        assertTrue(res.completed)
        assertEquals(25, res.finalState.completedCount)
        assertEquals("v25", res.context.getArtifact("out_25"))
    }

    @Test
    fun interruptedWorkflow_resumesFromExactNextStepWithoutRepeatingCompletedSteps() = runTest {
        val executedIds = mutableListOf<String>()
        var savedCheckpointJson = ""

        val task = PlannedStepTask(
            id = "resume_test",
            originalCommand = "Download file, move file, compress file, upload file",
            summaryTitle = "Resumable workflow",
            steps = listOf(
                ExecutionStep("s1", 1, "Download file", StepActionKind.WAIT_FOR_OPERATION, waitOperationKind = WaitOperationKind.FILE_DOWNLOAD, contextOutputKey = "dl"),
                ExecutionStep("s2", 2, "Move file", StepActionKind.FILE_OPERATION, fileAction = "move", contextInputKey = "dl", contextOutputKey = "moved"),
                ExecutionStep("s3", 3, "Compress folder", StepActionKind.FILE_OPERATION, fileAction = "zip", contextInputKey = "moved", contextOutputKey = "zip"),
                ExecutionStep("s4", 4, "Upload ZIP", StepActionKind.SHARE_OR_ATTACH_CONTENT, contextInputKey = "zip"),
            ),
        )

        val interruptEngine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, _ ->
                executedIds.add(step.id)
                if (step.id == "s3") throw CancellationException("Simulated interruption")
                StepOutcome(true, "OK ${step.id}", contextUpdates = mapOf(step.contextOutputKey!! to "/path/${step.id}"))
            },
            onCheckpoint = { t, ctx, _ -> savedCheckpointJson = WorkflowCheckpointCodec.encode(t, ctx) },
        )

        var caughtCancel = false
        try {
            interruptEngine.executePlan(task) {}
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        assertTrue(savedCheckpointJson.isNotBlank())

        // Decode checkpoint and resume
        val decoded = WorkflowCheckpointCodec.decode(savedCheckpointJson)
        assertNotNull(decoded)
        val (resumedTask, resumedCtx) = decoded!!
        assertEquals("/path/s2", resumedCtx.getArtifact("moved"))

        val resumeEngine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, ctx ->
                executedIds.add("resumed:${step.id}")
                if (step.id == "s3") {
                    assertEquals("/path/s2", ctx.getArtifact("moved"))
                }
                StepOutcome(true, "OK ${step.id}", contextUpdates = step.contextOutputKey?.let { mapOf(it to "/path/${step.id}") }.orEmpty())
            },
        )

        val finalRes = resumeEngine.executePlan(resumedTask, initialContext = resumedCtx) {}
        assertTrue(finalRes.completed)
        // s1 and s2 were NEVER repeated! Only s3 and s4 ran after resume.
        assertEquals(listOf("s1", "s2", "s3", "resumed:s3", "resumed:s4"), executedIds)
    }

    // -------------------------------------------------------------------------
    // 3. ALL 15 LONG-HORIZON END-TO-END SCENARIOS (Examples 1..15)
    // -------------------------------------------------------------------------

    @Test
    fun scenario01_geminiImageGenerationToWhatsApp() = runTest {
        val cmd = "Open Gemini, generate an image of a futuristic electric car on a rainy Tokyo street, save it, and send it to Rahul on WhatsApp."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.apps.bard" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.AI_IMAGE_GENERATION })
        assertTrue(plan.steps.any { it.targetPackage == "com.whatsapp" && it.recipient.equals("Rahul", ignoreCase = true) })

        val res = executeSimulatedWorkflow(
            plan = plan,
            artifactByKind = mapOf(
                StepActionKind.WAIT_FOR_OPERATION to VerifiedFileArtifact("tokyo_ev.png", "content://media/tokyo_ev.png", 940_000L),
            ),
        )
        assertTrue(res.completed)
        assertEquals("content://media/tokyo_ev.png", res.context.getArtifact("generated_image"))
    }

    @Test
    fun scenario02_chromeApkDownloadInstallAndOpen() = runTest {
        val cmd = "Open Chrome, go to the requested website, download the APK file, wait for the download to complete, install the app, wait for installation to finish, and then open the installed app."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.APK_DOWNLOAD })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.INSTALL_APK })
        assertTrue(plan.steps.last().actionKind == StepActionKind.OPEN_APP)

        val res = executeSimulatedWorkflow(
            plan = plan,
            artifactByKind = mapOf(
                StepActionKind.WAIT_FOR_OPERATION to VerifiedFileArtifact("app-release.apk", "/downloads/app-release.apk", 18_500_000L),
            ),
            extraUpdates = mapOf(StepActionKind.INSTALL_APK to mapOf("installed_package" to "com.vendor.demoapp")),
        )
        assertTrue(res.completed)
        assertEquals("com.vendor.demoapp", res.context.getArtifact("installed_package"))
    }

    @Test
    fun scenario03_youtubeSearchShareLinkToWhatsApp() = runTest {
        val cmd = "Open YouTube, search for a tutorial video on Android Jetpack Compose, open the top relevant video, copy its share link, open WhatsApp, and send the link to Priya."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.youtube" && it.actionKind == StepActionKind.IN_APP_SEARCH_INTENT })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.SHARE_OR_ATTACH_CONTENT && it.contextOutputKey == "shared_link" })
        assertTrue(plan.steps.any { it.targetPackage == "com.whatsapp" && it.recipient.equals("Priya", ignoreCase = true) })

        val res = executeSimulatedWorkflow(
            plan = plan,
            extraUpdates = mapOf(StepActionKind.SHARE_OR_ATTACH_CONTENT to mapOf("shared_link" to "https://youtu.be/compose123")),
        )
        assertTrue(res.completed)
        assertEquals("https://youtu.be/compose123", res.context.getArtifact("shared_link"))
    }

    @Test
    fun scenario04_googleDrivePdfDownloadToWhatsApp() = runTest {
        val cmd = "Open Google Drive, find the file named Project Proposal.pdf, download it, wait until download finishes, then open WhatsApp and send the PDF to Amit."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.apps.docs" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_DOWNLOAD })
        assertTrue(plan.steps.any { it.targetPackage == "com.whatsapp" && it.recipient.equals("Amit", ignoreCase = true) })

        val res = executeSimulatedWorkflow(
            plan = plan,
            artifactByKind = mapOf(
                StepActionKind.WAIT_FOR_OPERATION to VerifiedFileArtifact("Project Proposal.pdf", "/downloads/Project Proposal.pdf", 2_400_000L),
            ),
        )
        assertTrue(res.completed)
        assertEquals("/downloads/Project Proposal.pdf", res.context.getArtifact("downloaded_pdf"))
    }

    @Test
    fun scenario05_gmailAttachmentDownloadAndReplyEmail() = runTest {
        val cmd = "Open Gmail, find the latest email from HR containing an attachment, download the attachment, wait until it is downloaded, then compose a new email to my manager with that file attached and a brief summary."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.gm" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_DOWNLOAD })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.SHARE_OR_ATTACH_CONTENT })

        val res = executeSimulatedWorkflow(
            plan = plan,
            artifactByKind = mapOf(
                StepActionKind.WAIT_FOR_OPERATION to VerifiedFileArtifact("hr_policy.pdf", "/downloads/hr_policy.pdf", 450_000L),
            ),
        )
        assertTrue(res.completed)
    }

    @Test
    fun scenario06_googleMapsLocationShareToWhatsApp() = runTest {
        val cmd = "Open Google Maps, search for Indira Gandhi International Airport, open its details, share the location link, and send it to Dad on WhatsApp."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.apps.maps" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.SHARE_OR_ATTACH_CONTENT && it.contextOutputKey == "maps_location_link" })
        assertTrue(plan.steps.any { it.targetPackage == "com.whatsapp" && it.recipient.equals("Dad", ignoreCase = true) })

        val res = executeSimulatedWorkflow(
            plan = plan,
            extraUpdates = mapOf(StepActionKind.SHARE_OR_ATTACH_CONTENT to mapOf("maps_location_link" to "https://maps.app.goo.gl/igiAirport")),
        )
        assertTrue(res.completed)
        assertEquals("https://maps.app.goo.gl/igiAirport", res.context.getArtifact("maps_location_link"))
    }

    @Test
    fun scenario07_playStoreInstallAndInitialSetup() = runTest {
        val cmd = "Open Play Store, search for Notion, install it, wait until installation completes, open Notion, and complete the initial onboarding screens up to sign-in."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.android.vending" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.APP_INSTALLATION })
        val res = executeSimulatedWorkflow(plan)
        assertTrue(res.completed)
    }

    @Test
    fun scenario08_geminiResearchToDocAndDriveUpload() = runTest {
        val cmd = "Open Gemini, ask it to generate a detailed 5-day travel itinerary for Manali, copy the response, open Notes or Google Docs, create a new document titled Manali Trip Plan, paste the itinerary, save it, and upload it to Google Drive."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.apps.bard" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.FILE_OPERATION && it.fileAction == "create" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_UPLOAD })
        val res = executeSimulatedWorkflow(plan)
        assertTrue(res.completed)
        assertNotNull(res.context.getArtifact("created_document"))
    }

    @Test
    fun scenario09_galleryEditSaveEditedVersionToWhatsApp() = runTest {
        val cmd = "Open Gallery, select the most recent photo, edit it by cropping and adjusting brightness, save the edited version, and send the edited photo to Rohan on WhatsApp."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.contextOutputKey == "edited_image" })
        assertTrue(plan.steps.any { it.contextInputKey == "edited_image" && it.recipient.equals("Rohan", ignoreCase = true) })

        val sentFiles = mutableListOf<String>()
        val engine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, ctx ->
                if (step.contextOutputKey == "edited_image") {
                    ctx.putArtifact("original_image", "IMG_001.jpg")
                    StepOutcome(true, "Saved edited photo", contextUpdates = mapOf("edited_image" to "IMG_001_edited.jpg"))
                } else if (step.actionKind == StepActionKind.SHARE_OR_ATTACH_CONTENT) {
                    val chosen = ctx.getArtifact(step.contextInputKey).orEmpty()
                    sentFiles.add(chosen)
                    StepOutcome(true, "Attached $chosen")
                } else {
                    StepOutcome(true, "OK ${step.title}")
                }
            },
        )
        val res = engine.executePlan(plan) {}
        assertTrue(res.completed)
        assertEquals("Must send EDITED version, never unedited original", listOf("IMG_001_edited.jpg"), sentFiles)
    }

    @Test
    fun scenario10_chromeOnlineFormUploadAndConfirmationBeforeSubmit() = runTest {
        val cmd = "Open Chrome, go to the registration website, fill out my name, email, and phone number, upload my resume from Files, and ask for my confirmation before final submission."
        val plan = requireActionPlan(cmd)
        val gate = plan.steps.firstOrNull { it.actionKind == StepActionKind.USER_CONFIRMATION_GATE || it.requiresConfirmation }
        assertNotNull("Consequential form submission must include confirmation gate", gate)

        // Declining confirmation must STOP before final submission
        var confirmedCalled = false
        val declinedEngine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, _ -> StepOutcome(true, step.title) },
            confirmationHandler = { confirmedCalled = true; false },
        )
        val declinedRes = declinedEngine.executePlan(plan) {}
        assertTrue(confirmedCalled)
        assertFalse(declinedRes.completed)
        assertTrue(declinedRes.cancelledByConfirmation)

        // Approving confirmation completes submission cleanly
        val approvedEngine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, _ -> StepOutcome(true, step.title) },
            confirmationHandler = { true },
        )
        val approvedRes = approvedEngine.executePlan(plan) {}
        assertTrue(approvedRes.completed)
    }

    @Test
    fun scenario11_aiVideoGenerationRenderDownloadToWhatsApp() = runTest {
        val cmd = "Open the AI video generator app, create a 30-second promotional video for a coffee shop, wait until video rendering completes, download the rendered video, wait until download finishes, and send it to my marketing group on WhatsApp."
        val plan = requireActionPlan(cmd)
        // Must NOT misparse "30-second promotional video" as a 30s timer!
        assertFalse(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_TIME })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.VIDEO_RENDERING })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_DOWNLOAD })
        assertTrue(plan.steps.any { it.targetPackage == "com.whatsapp" })
        assertTrue(executeSimulatedWorkflow(plan).completed)
    }

    @Test
    fun scenario12_threeDownloadsFolderMoveVerifyZipDriveUpload() = runTest {
        val cmd = "Download 3 files from the webpage, wait until all 3 downloads finish, create a folder named Client Docs in Files, move all 3 files into that folder, verify they are moved, compress the folder into a ZIP file, and upload the ZIP to Google Drive."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_DOWNLOAD })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.FILE_OPERATION && it.fileAction == "create_folder" && it.fileSourcePath == "Client Docs" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.FILE_OPERATION && it.fileAction == "move" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.FILE_OPERATION && it.fileAction == "verify" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.FILE_OPERATION && it.fileAction == "zip" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_UPLOAD })
        assertTrue(executeSimulatedWorkflow(plan).completed)
    }

    @Test
    fun scenario13_chromeTopicGeminiCaptionImageInstagramPostWithConfirm() = runTest {
        val cmd = "Search Chrome for trending AI news, summarize the top article in Gemini, generate an engaging Instagram caption and matching image, open Instagram, draft a new post with the image and caption, and ask me before publishing."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.android.chrome" })
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.apps.bard" })
        assertTrue(plan.steps.any { it.targetPackage == "com.instagram.android" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.USER_CONFIRMATION_GATE || it.requiresConfirmation })
        val res = executeSimulatedWorkflow(plan, approveConfirmations = true)
        assertTrue(res.completed)
    }

    @Test
    fun scenario14_largeFileDownloadVerifyDriveUploadVerify() = runTest {
        val cmd = "Download a large presentation file from the link, monitor the download using the waiting operation interval until fully complete, verify the file exists in Downloads, upload it to Google Drive, wait for upload completion, and confirm once uploaded."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_DOWNLOAD })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.FILE_OPERATION && it.fileAction == "verify" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_UPLOAD })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.NOTIFY_USER })
        assertTrue(executeSimulatedWorkflow(plan).completed)
    }

    @Test
    fun scenario15_multiAppResearchDocAndDualDistributionEmailPlusWhatsApp() = runTest {
        val cmd = "Search Chrome for top 5 budget laptops in India, collect key specs and prices, ask Gemini to format a clean comparison table, save it as a document, email the document to my team in Gmail, and also send a short summary message on WhatsApp to Karan."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.targetPackage == "com.android.chrome" })
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.apps.bard" })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.FILE_OPERATION && it.fileAction == "create" })
        assertTrue(plan.steps.any { it.targetPackage == "com.google.android.gm" })
        assertTrue(plan.steps.any { it.targetPackage == "com.whatsapp" && it.recipient.equals("Karan", ignoreCase = true) })
        assertTrue(executeSimulatedWorkflow(plan).completed)
    }

    // -------------------------------------------------------------------------
    // 4. ALL 10 WAITING-SPECIFIC SCENARIOS (Waiting Examples 1..10)
    // -------------------------------------------------------------------------

    @Test
    fun waiting01_relativeOneMinuteReminder() = runTest {
        val now = utcTime(2026, Calendar.DECEMBER, 15, 14, 0)
        val cmd = "Wait for one minute and then tell me."
        val plan = requireActionPlan(cmd, nowMs = now)
        assertEquals(2, plan.steps.size)
        assertEquals(StepActionKind.WAIT_FOR_TIME, plan.steps[0].actionKind)
        assertEquals(TimeWaitMode.RELATIVE_DURATION, plan.steps[0].timeWaitMode)
        assertEquals(60_000L, plan.steps[0].waitMs)
        assertEquals(StepActionKind.NOTIFY_USER, plan.steps[1].actionKind)
    }

    @Test
    fun waiting02_absoluteClockTime315PmAndTimeFormatsAndRollover() = runTest {
        val now2pm = utcTime(2026, Calendar.DECEMBER, 15, 14, 0)
        val cmd = "Tell me when the time becomes 3:15 PM."
        val plan = requireActionPlan(cmd, nowMs = now2pm)
        assertEquals(StepActionKind.WAIT_FOR_TIME, plan.steps[0].actionKind)
        assertEquals(TimeWaitMode.ABSOLUTE_CLOCK_TIME, plan.steps[0].timeWaitMode)
        assertEquals(utcTime(2026, Calendar.DECEMBER, 15, 15, 15), plan.steps[0].targetEpochMs)
        assertEquals(StepActionKind.NOTIFY_USER, plan.steps[1].actionKind)

        // Verify additional formats: 6:30 AM (next day rollover from 2 PM), 8 PM, 15:30, bare 3:15
        val amNextDay = NaturalTimeParser.parseAbsoluteTime("Notify me at 6:30 AM", now2pm, utcZone)!!
        assertTrue(amNextDay.rolledToNextDay)
        assertEquals(utcTime(2026, Calendar.DECEMBER, 16, 6, 30), amNextDay.targetEpochMs)

        val eightPm = NaturalTimeParser.parseAbsoluteTime("Remind me at 8 PM", now2pm, utcZone)!!
        assertFalse(eightPm.rolledToNextDay)
        assertEquals(utcTime(2026, Calendar.DECEMBER, 15, 20, 0), eightPm.targetEpochMs)

        val twentyFourHr = NaturalTimeParser.parseAbsoluteTime("Tell me at 15:30", now2pm, utcZone)!!
        assertEquals(utcTime(2026, Calendar.DECEMBER, 15, 15, 30), twentyFourHr.targetEpochMs)

        val bareClock = NaturalTimeParser.parseAbsoluteTime("Tell me when the clock reaches 3:15", now2pm, utcZone)!!
        assertTrue(bareClock.isAmbiguousAmPm)
        assertEquals(utcTime(2026, Calendar.DECEMBER, 15, 15, 15), bareClock.targetEpochMs)
    }

    @Test
    fun waiting03_delayedActionAfterTwoMinutesOpenYouTubeAndSearch() = runTest {
        val now = utcTime(2026, Calendar.DECEMBER, 15, 14, 0)
        val cmd = "After two minutes, open YouTube and search for calm focus music."
        val plan = requireActionPlan(cmd, nowMs = now)
        assertEquals(StepActionKind.WAIT_FOR_TIME, plan.steps[0].actionKind)
        assertEquals(120_000L, plan.steps[0].waitMs)
        assertTrue(plan.steps.any {
            it.actionKind == StepActionKind.IN_APP_SEARCH_INTENT &&
                it.targetPackage == "com.google.android.youtube" &&
                it.textPayload.equals("calm focus music", ignoreCase = true)
        })
    }

    @Test
    fun waiting04_pdfDownloadCompletionAndFailureDetection() = runTest {
        val cmd = "Wait until this PDF finishes downloading and then notify me."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_DOWNLOAD })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.NOTIFY_USER })

        // Classifier MUST reject partial .crdownload and detect real download failure cleanly
        val spec = WaitConditionSpec(WaitOperationKind.FILE_DOWNLOAD, expectedFileNameHint = "doc.pdf")
        val partialEval = WaitingCompletionClassifier.evaluate(
            spec,
            WaitingProbeSnapshot(
                visibleTexts = listOf("Downloading 65%"),
                hasLoadingIndicator = true,
                matchingFiles = listOf(VerifiedFileArtifact("doc.pdf.crdownload", "/dl/doc.pdf.crdownload", 1024, isPartialTemp = true)),
            ),
        )
        assertTrue(partialEval is WaitingEvaluation.InProgress)

        val failedEval = WaitingCompletionClassifier.evaluate(
            spec,
            WaitingProbeSnapshot(visibleTexts = listOf("Download failed — network error")),
        )
        assertTrue("Must detect real download failure instead of false completion", failedEval is WaitingEvaluation.Failed)
    }

    @Test
    fun waiting05_apkInstallationCompletionVerification() = runTest {
        val cmd = "Wait until the APK installation is complete and then let me know."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.APP_INSTALLATION })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.NOTIFY_USER })

        val spec = WaitConditionSpec(WaitOperationKind.APP_INSTALLATION, expectedPackageName = "com.demo.apkapp")
        val installing = WaitingCompletionClassifier.evaluate(
            spec,
            WaitingProbeSnapshot(visibleTexts = listOf("Installing…"), hasLoadingIndicator = true),
        )
        assertTrue(installing is WaitingEvaluation.InProgress)

        val installed = WaitingCompletionClassifier.evaluate(
            spec,
            WaitingProbeSnapshot(
                visibleTexts = listOf("App installed", "Done", "Open"),
                hasLoadingIndicator = false,
                installedPackages = setOf("com.demo.apkapp"),
            ),
        )
        assertTrue(installed is WaitingEvaluation.Completed)
        assertEquals("com.demo.apkapp", (installed as WaitingEvaluation.Completed).verifiedPackage)
    }

    @Test
    fun waiting06_geminiImageGenerationCompletionAndNotify() = runTest {
        val cmd = "Wait for Gemini to finish generating the image and tell me when it is ready."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.AI_IMAGE_GENERATION })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.NOTIFY_USER })

        val spec = WaitConditionSpec(WaitOperationKind.AI_IMAGE_GENERATION)
        val generating = WaitingCompletionClassifier.evaluate(
            spec,
            WaitingProbeSnapshot(visibleTexts = listOf("Creating image…"), hasLoadingIndicator = true),
        )
        assertTrue(generating is WaitingEvaluation.InProgress)

        val ready = WaitingCompletionClassifier.evaluate(
            spec,
            WaitingProbeSnapshot(visibleTexts = listOf("Save image", "Download"), hasLoadingIndicator = false, hasGeneratedMediaArtifact = true),
        )
        assertTrue(ready is WaitingEvaluation.Completed)
    }

    @Test
    fun waiting07_videoRenderingFollowedByFreshOneMinuteTimer() = runTest {
        val cmd = "Wait until the video finishes rendering, and then tell me after another one minute."
        val plan = requireActionPlan(cmd)
        val renderIdx = plan.steps.indexOfFirst { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.VIDEO_RENDERING }
        val timeIdx = plan.steps.indexOfFirst { it.actionKind == StepActionKind.WAIT_FOR_TIME && it.timeWaitMode == TimeWaitMode.RELATIVE_DURATION }
        val notifyIdx = plan.steps.indexOfFirst { it.actionKind == StepActionKind.NOTIFY_USER }

        assertTrue("Render wait must precede relative timer", renderIdx in 0 until timeIdx)
        assertTrue("Timer must precede notification", timeIdx in 0 until notifyIdx)
        assertEquals(60_000L, plan.steps[timeIdx].waitMs)

        // Verify fresh timer starts ONLY AFTER render finishes (simulated clock advances 3 min during render, then +1 min)
        var simClock = 1_000_000L
        var renderCompletedAt = 0L
        var timerCompletedAt = 0L
        val engine = StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, _ ->
                when (step.actionKind) {
                    StepActionKind.WAIT_FOR_OPERATION -> {
                        simClock += 180_000L // 3 minutes of video rendering
                        renderCompletedAt = simClock
                        StepOutcome(true, "Rendered video ready")
                    }
                    StepActionKind.WAIT_FOR_TIME -> {
                        val target = simClock + step.waitMs // Fresh timer computed AFTER render!
                        simClock = target
                        timerCompletedAt = simClock
                        StepOutcome(true, "1 minute elapsed after render")
                    }
                    else -> StepOutcome(true, "Notified user")
                }
            },
        )
        val res = engine.executePlan(plan) {}
        assertTrue(res.completed)
        assertEquals("Relative 1-minute wait must be measured AFTER render completes", 60_000L, timerCompletedAt - renderCompletedAt)
    }

    @Test
    fun waiting08_googleDriveUploadCompletionAndNotify() = runTest {
        val cmd = "Wait until Google Drive finishes uploading the file, then inform me."
        val plan = requireActionPlan(cmd)
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_UPLOAD })
        assertTrue(plan.steps.any { it.actionKind == StepActionKind.NOTIFY_USER })

        val spec = WaitConditionSpec(WaitOperationKind.FILE_UPLOAD, expectedFileNameHint = "deck.pptx")
        assertTrue(
            WaitingCompletionClassifier.evaluate(
                spec,
                WaitingProbeSnapshot(visibleTexts = listOf("Uploading deck.pptx 42%"), hasLoadingIndicator = true),
            ) is WaitingEvaluation.InProgress,
        )
        assertTrue(
            WaitingCompletionClassifier.evaluate(
                spec,
                WaitingProbeSnapshot(visibleTexts = listOf("1 file uploaded", "deck.pptx"), hasLoadingIndicator = false),
            ) is WaitingEvaluation.Completed,
        )
    }

    @Test
    fun waiting09_conditionWaitUntilDownloadButtonAppearsThenClick() = runTest {
        val cmd = "Wait until the Download button appears on the screen and then click it."
        val plan = requireActionPlan(cmd)
        val waitStep = plan.steps.firstOrNull { it.actionKind == StepActionKind.WAIT_FOR_CONDITION }
        val tapStep = plan.steps.firstOrNull { it.actionKind == StepActionKind.TAP_ELEMENT }
        assertNotNull(waitStep)
        assertNotNull(tapStep)
        assertEquals("Download", waitStep!!.waitConditionText)
        assertEquals("Download", tapStep!!.targetElementQuery)

        // Monitor must NOT click prematurely on loading or unrelated buttons
        var clock = 500_000L
        var tick = 0
        val monitor = IntelligentWaitingMonitor(
            probe = WaitingEnvironmentProbe {
                tick++
                when (tick) {
                    1 -> WaitingProbeSnapshot(clock, visibleTexts = listOf("Preparing link…", "Cancel"), hasLoadingIndicator = true)
                    2 -> WaitingProbeSnapshot(clock, visibleTexts = listOf("Please wait…", "Share"), hasLoadingIndicator = true)
                    else -> WaitingProbeSnapshot(clock, visibleTexts = listOf("Your file is ready", "Download"), hasLoadingIndicator = false)
                }
            },
            waitingIntervalMsProvider = { 5000L },
            nowProvider = { clock },
            delayFn = { clock += it },
        )
        val monitorRes = monitor.awaitCompletion(WaitConditionSpec(WaitOperationKind.UI_CONDITION, expectedTextOrButton = "Download"))
        assertTrue(monitorRes.completed)
        assertEquals("Download", monitorRes.matchedElementText)
        assertEquals(3, monitorRes.pollCount)
        assertEquals(listOf(5000L, 5000L), monitorRes.observedIntervalsMs)
    }

    @Test
    fun waiting10_combinedDownloadThenWaitUntil315PmThenSendWhatsApp_bothBeforeAndAfterTargetTime() = runTest {
        // User issues command at 3:05 PM
        val issuedAt305Pm = utcTime(2026, Calendar.DECEMBER, 15, 15, 5)
        val target315Pm = utcTime(2026, Calendar.DECEMBER, 15, 15, 15)
        val cmd = "Download this video, wait until it is fully downloaded, and then wait until 3:15 PM before sending it to Rahul on WhatsApp."

        val plan = requireActionPlan(cmd, nowMs = issuedAt305Pm)
        val dlIdx = plan.steps.indexOfFirst { it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.FILE_DOWNLOAD }
        val timeIdx = plan.steps.indexOfFirst { it.actionKind == StepActionKind.WAIT_FOR_TIME && it.timeWaitMode == TimeWaitMode.ABSOLUTE_CLOCK_TIME }
        val waIdx = plan.steps.indexOfFirst { it.targetPackage == "com.whatsapp" && it.recipient.equals("Rahul", ignoreCase = true) }

        assertTrue(dlIdx in 0 until timeIdx)
        assertTrue(timeIdx in 0 until waIdx)
        assertEquals(target315Pm, plan.steps[timeIdx].targetEpochMs)

        // Case A: Download finishes at 3:10 PM (BEFORE 3:15 PM) -> must wait remaining 5 minutes
        val remainingBefore = NaturalTimeParser.computeRemainingUntilPreservedTarget(
            preservedTargetEpochMs = plan.steps[timeIdx].targetEpochMs,
            nowMs = utcTime(2026, Calendar.DECEMBER, 15, 15, 10),
        )
        assertEquals(5 * 60_000L, remainingBefore)

        // Case B: Download takes long and finishes at 3:18 PM (AFTER 3:15 PM) -> remaining is 0, sends IMMEDIATELY!
        val remainingAfter = NaturalTimeParser.computeRemainingUntilPreservedTarget(
            preservedTargetEpochMs = plan.steps[timeIdx].targetEpochMs,
            nowMs = utcTime(2026, Calendar.DECEMBER, 15, 15, 18),
        )
        assertEquals("If download finishes past 3:15 PM, must proceed immediately without waiting for next day", 0L, remainingAfter)
    }

    @Test
    fun fastAiPlannerJson_parsesAllLongHorizonStepTypesCleanly() {
        val json = """
            {
              "is_action": true,
              "summary": "Download, wait, confirm, and notify",
              "steps": [
                {"action":"wait_operation","operation":"APK_DOWNLOAD","hint":"demo.apk","output_key":"downloaded_apk"},
                {"action":"install_apk","source_key":"downloaded_apk"},
                {"action":"wait_condition","appear":"Open"},
                {"action":"wait_time","mode":"relative","duration_ms":60000,"message":"1 minute elapsed"},
                {"action":"file_op","file_action":"zip","source":"Client Docs","target":"Client Docs.zip","output_key":"zip_archive"},
                {"action":"share_attach","app":"Drive","input_key":"zip_archive"},
                {"action":"confirm_user","message":"Ready to publish post"},
                {"action":"notify_user","message":"Workflow completed"}
              ]
            }
        """.trimIndent()
        val parsed = FastAiCommandPlanner.parseJsonPlan(json, "raw cmd", installedApps)
        assertTrue(parsed is CommandClassification.ActionPlan)
        val steps = (parsed as CommandClassification.ActionPlan).task.steps
        assertEquals(8, steps.size)
        assertEquals(StepActionKind.WAIT_FOR_OPERATION, steps[0].actionKind)
        assertEquals(WaitOperationKind.APK_DOWNLOAD, steps[0].waitOperationKind)
        assertEquals(StepActionKind.INSTALL_APK, steps[1].actionKind)
        assertEquals(StepActionKind.WAIT_FOR_CONDITION, steps[2].actionKind)
        assertEquals(StepActionKind.WAIT_FOR_TIME, steps[3].actionKind)
        assertEquals(StepActionKind.FILE_OPERATION, steps[4].actionKind)
        assertEquals(StepActionKind.SHARE_OR_ATTACH_CONTENT, steps[5].actionKind)
        assertEquals(StepActionKind.USER_CONFIRMATION_GATE, steps[6].actionKind)
        assertTrue(steps[6].requiresConfirmation)
        assertEquals(StepActionKind.NOTIFY_USER, steps[7].actionKind)
    }

    @Test
    fun eventBasedWaiting_wakesImmediatelyOnAccessibilityOrNotificationSignalWithoutSleepingFullInterval() = runTest {
        val events = MutableSharedFlow<WaitingSignalEvent>(extraBufferCapacity = 4)
        var screenText = "Downloading 45%"
        var clock = 0L

        val monitor = IntelligentWaitingMonitor(
            probe = WaitingEnvironmentProbe {
                WaitingProbeSnapshot(
                    foregroundPackage = "com.android.chrome",
                    visibleTexts = listOf(screenText),
                )
            },
            waitingIntervalMsProvider = { 10_000L },
            nowProvider = { clock },
            delayFn = { clock += it },
            eventFlow = events,
        )

        val waiterDeferred = async {
            monitor.awaitCompletion(
                WaitConditionSpec(
                    operationKind = WaitOperationKind.UI_CONDITION,
                    expectedTextOrButton = "Download complete",
                )
            )
        }

        // Yield once so monitor subscribes to eventFlow, then emit completion signal!
        yield()
        screenText = "Download complete"
        events.tryEmit(
            WaitingSignalEvent(
                kind = WaitingSignalKind.ACCESSIBILITY_WINDOW,
                packageName = "com.android.chrome",
                detail = "Download complete",
            )
        )

        val result = waiterDeferred.await()
        assertTrue(result.completed)
        assertEquals("Download complete", result.matchedElementText)
        assertEquals("Expected immediate event wakeup without fallback polling", 1, result.eventWakeupCount)
        assertEquals(0, result.fallbackPollCount)
    }

    @Test
    fun hindiAndHinglishTimeAndWaitingCommands_parseCleanlyWithoutMistakingReminderForChat() {
        val now2Pm = utcTime(2026, Calendar.DECEMBER, 15, 14, 0)

        // 1. "Ek minute baad batana." -> fast local 60s wait + notify user
        assertFalse(StepExecutionPlanner.requiresAiIntentUnderstanding("Ek minute baad batana.", installedApps))
        val ekMinPlan = requireActionPlan("Ek minute baad batana.", nowMs = now2Pm)
        assertEquals(2, ekMinPlan.steps.size)
        assertEquals(StepActionKind.WAIT_FOR_TIME, ekMinPlan.steps[0].actionKind)
        assertEquals(60_000L, ekMinPlan.steps[0].waitMs)
        assertEquals(StepActionKind.NOTIFY_USER, ekMinPlan.steps[1].actionKind)

        // 2. "Teen baje pandrah minute par remind karna." -> 3:15 PM absolute clock wait + notify
        val threeFifteenPlan = requireActionPlan("Teen baje pandrah minute par remind karna.", nowMs = now2Pm)
        assertEquals(2, threeFifteenPlan.steps.size)
        assertEquals(StepActionKind.WAIT_FOR_TIME, threeFifteenPlan.steps[0].actionKind)
        assertEquals(TimeWaitMode.ABSOLUTE_CLOCK_TIME, threeFifteenPlan.steps[0].timeWaitMode)
        assertEquals(utcTime(2026, Calendar.DECEMBER, 15, 15, 15), threeFifteenPlan.steps[0].targetEpochMs)
        assertEquals(StepActionKind.NOTIFY_USER, threeFifteenPlan.steps[1].actionKind)

        // 3. "Jab download complete ho jaye tab open karna." -> WAIT_FOR_OPERATION (FILE_DOWNLOAD) + open step
        val dlPlan = requireActionPlan("Jab download complete ho jaye tab open karna.", nowMs = now2Pm)
        assertTrue(dlPlan.steps.size >= 2)
        assertEquals(StepActionKind.WAIT_FOR_OPERATION, dlPlan.steps[0].actionKind)
        assertEquals(WaitOperationKind.FILE_DOWNLOAD, dlPlan.steps[0].waitOperationKind)
        assertTrue(dlPlan.steps[1].dependencies.contains(dlPlan.steps[0].id))

        // 4. "Jab YouTube video load ho jaye tab next step karna." -> WAIT_FOR_CONDITION + dependent next step
        val ytWaitPlan = requireActionPlan("Jab YouTube video load ho jaye tab next step karna.", nowMs = now2Pm)
        assertTrue(ytWaitPlan.steps.size >= 2)
        assertEquals(StepActionKind.WAIT_FOR_CONDITION, ytWaitPlan.steps[0].actionKind)
        assertTrue(ytWaitPlan.steps[1].dependencies.contains(ytWaitPlan.steps[0].id))
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun requireActionPlan(
        command: String,
        nowMs: Long = utcTime(2026, Calendar.DECEMBER, 15, 14, 0),
    ): PlannedStepTask {
        val classified = StepExecutionPlanner.classify(command, installedApps, nowMs = nowMs, timeZone = utcZone)
        assertTrue("Expected ActionPlan for: $command", classified is CommandClassification.ActionPlan)
        return (classified as CommandClassification.ActionPlan).task
    }

    private suspend fun executeSimulatedWorkflow(
        plan: PlannedStepTask,
        artifactByKind: Map<StepActionKind, VerifiedFileArtifact> = emptyMap(),
        extraUpdates: Map<StepActionKind, Map<String, String>> = emptyMap(),
        approveConfirmations: Boolean = true,
    ) = StepExecutionEngine(
        contextualExecutor = ContextualStepExecutor { step, ctx ->
            val file = if (step.waitOperationKind == WaitOperationKind.APP_INSTALLATION) {
                null
            } else {
                artifactByKind[step.actionKind]
            }
            val updates = linkedMapOf<String, String>()
            extraUpdates[step.actionKind]?.let { updates.putAll(it) }
            if (file != null && !step.contextOutputKey.isNullOrBlank()) {
                updates[step.contextOutputKey] = file.uriOrPath
            } else if (!step.contextOutputKey.isNullOrBlank() &&
                step.contextOutputKey !in updates &&
                ctx.getArtifact(step.contextOutputKey) == null
            ) {
                updates[step.contextOutputKey] = "verified_${step.contextOutputKey}"
            }
            StepOutcome(
                success = true,
                detail = "Verified ${step.title}",
                discoveredFile = file,
                contextUpdates = updates,
            )
        },
        confirmationHandler = { approveConfirmations },
    ).executePlan(plan) {}
}
