package com.example

import com.example.control.CommunicationWorkflowController
import com.example.files.LavaFileManager
import com.example.model.ConversationStyleMode
import com.example.model.GoogleConnectorService
import com.example.model.LavaCommand
import com.example.service.AutonomousTaskGuard
import com.example.ui.screens.StudioGeminiVoiceCatalog
import com.example.ui.screens.StudioGeminiVoiceGender
import com.example.ui.screens.StudioVoiceCategoryFilter
import com.example.visualization.FloatingPanelKind
import com.example.visualization.LavaVisualExplanationEngine
import com.example.visualization.Motion3DKind
import com.example.visualization.NormRect
import com.example.visualization.OverlayLayoutSolver
import com.example.visualization.ScreenMarkKind
import com.example.visualization.Shape3DKind
import com.example.visualization.VisualExplanationPlanParser
import com.example.visualization.VisualizationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualizationSystemTest {

    @Test
    fun wikipediaBlackHolePlan_parses3DModelMarksPanelsAndVoiceBeats() {
        val blackHoleJson = """
            ```json
            {
              "topic": "Black Hole",
              "summary": "A region of spacetime where gravity prevents even light from escaping.",
              "mode": "EXPLAIN_SCREEN",
              "subject_bounds": [0.16, 0.08, 0.56, 0.92],
              "scene3d": {
                "title": "Black Hole Structure",
                "subtitle": "Event Horizon & Accretion Disk",
                "category": "black_hole",
                "parts": [
                  { "id": "event_horizon", "label": "Event Horizon", "shape": "SPHERE", "position": [0, 0, 0], "size": [1.0, 1.0, 1.0], "tone": "CRIMSON_CORE" },
                  { "id": "accretion_disk", "label": "Accretion Disk", "shape": "DISK", "position": [0, 0, 0], "size": [2.8, 0.15, 2.8], "tone": "MOLTEN_ORANGE", "motion": { "type": "SPIN", "axis": "y", "speed": 1.4 } },
                  { "id": "gravity_well", "label": "Spacetime Curvature", "shape": "GRAVITY_WELL", "position": [0, -0.6, 0], "size": [3.2, 1.3, 3.2], "tone": "MAGMA_AMBER" }
                ]
              },
              "beats": [
                {
                  "id": "b0",
                  "say": "A black hole curves spacetime so intensely that nothing crossing the event horizon can escape.",
                  "duration_ms": 4200,
                  "highlight_part_id": "event_horizon",
                  "marks": [
                    { "kind": "HIGHLIGHT", "box_2d": [0.18, 0.10, 0.28, 0.88], "label": "Event Horizon", "tone": "MOLTEN_ORANGE" },
                    { "kind": "ARROW", "from": [0.22, 0.34], "to": [0.48, 0.25], "label": "Point of no return", "tone": "EMBER_GOLD" }
                  ],
                  "panel": {
                    "kind": "FACTS",
                    "title": "Black Hole Essentials",
                    "items": ["Escape velocity exceeds speed of light", "Accretion disk glows from extreme friction"]
                  }
                },
                {
                  "id": "b1",
                  "say": "Massive stars collapse under their own gravity to form stellar black holes.",
                  "duration_ms": 4000,
                  "highlight_part_id": "accretion_disk",
                  "marks": [
                    { "kind": "RING", "box_2d": [0.35, 0.20, 0.52, 0.80], "label": "Accretion Disk" }
                  ],
                  "panel": {
                    "kind": "FLOWCHART",
                    "title": "Black Hole Formation",
                    "nodes": [
                      { "id": "star", "label": "Massive Star" },
                      { "id": "nova", "label": "Supernova" },
                      { "id": "bh", "label": "Black Hole" }
                    ],
                    "links": [
                      { "from": "star", "to": "nova" },
                      { "from": "nova", "to": "bh" }
                    ]
                  }
                }
              ]
            }
            ```
        """.trimIndent()

        val plan = VisualExplanationPlanParser.parsePlanJson(
            rawText = blackHoleJson,
            mode = VisualizationMode.EXPLAIN_SCREEN,
        )

        assertNotNull(plan)
        val nonNullPlan = plan!!
        assertEquals("Black Hole", nonNullPlan.topic)
        assertEquals(VisualizationMode.EXPLAIN_SCREEN, nonNullPlan.mode)
        val scene3d = nonNullPlan.scene3d
        assertNotNull(scene3d)
        assertEquals(3, scene3d!!.parts.size)
        assertEquals(Motion3DKind.SPIN, scene3d.parts[1].motion.kind)
        assertEquals(Shape3DKind.GRAVITY_WELL, scene3d.parts[2].shape)
        assertEquals(2, nonNullPlan.beats.size)
        assertEquals(FloatingPanelKind.FACTS, nonNullPlan.beats[0].panel?.kind)
        assertEquals(FloatingPanelKind.FLOWCHART, nonNullPlan.beats[1].panel?.kind)
        assertEquals(3, nonNullPlan.beats[1].panel?.flowNodes?.size)
        assertEquals(ScreenMarkKind.HIGHLIGHT, nonNullPlan.beats[0].marks[0].kind)
        assertEquals(ScreenMarkKind.ARROW, nonNullPlan.beats[0].marks[1].kind)
    }

    @Test
    fun topicSpecific3DEnricher_generatesDistinctModelsAcrossDomains() {
        val blackHole = VisualExplanationPlanParser.enrichTopic3DScene(null, "Supermassive Black Hole")
        val heart = VisualExplanationPlanParser.enrichTopic3DScene(null, "Human Heart Anatomy")
        val solar = VisualExplanationPlanParser.enrichTopic3DScene(null, "Solar System Planets")
        val molecule = VisualExplanationPlanParser.enrichTopic3DScene(null, "Water Chemical Molecule")
        val machine = VisualExplanationPlanParser.enrichTopic3DScene(null, "Jet Turbine Engine")
        val architecture = VisualExplanationPlanParser.enrichTopic3DScene(null, "Ancient Temple Architecture")
        val geography = VisualExplanationPlanParser.enrichTopic3DScene(null, "Himalayan Mountain Terrain")

        assertEquals("black_hole", blackHole.categoryHint)
        assertEquals("human_heart", heart.categoryHint)
        assertEquals("solar_system", solar.categoryHint)
        assertEquals("molecule", molecule.categoryHint)
        assertEquals("machine", machine.categoryHint)
        assertEquals("architecture", architecture.categoryHint)
        assertEquals("geography", geography.categoryHint)

        assertTrue(blackHole.parts.any { it.shape == Shape3DKind.DISK })
        assertTrue(blackHole.parts.any { it.shape == Shape3DKind.GRAVITY_WELL })
        assertTrue(heart.parts.any { it.label.contains("Ventricle") })
        assertTrue(solar.parts.any { it.motion.kind == Motion3DKind.ORBIT })
        assertTrue(molecule.parts.any { it.shape == Shape3DKind.BOND_TUBE })
        assertTrue(machine.parts.any { it.shape == Shape3DKind.CYLINDER })
        assertTrue(architecture.parts.any { it.shape == Shape3DKind.BOX })
        assertTrue(geography.parts.any { it.shape == Shape3DKind.TERRAIN_GRID })
        assertNotEquals(blackHole.parts.map { it.label }, heart.parts.map { it.label })
    }

    @Test
    fun tapGuidanceMode_producesVisualTapTargetWithoutAutoClicking() {
        val guideJson = """
            {
              "topic": "Open Language Settings",
              "summary": "Visual guide to change language in Settings.",
              "mode": "TAP_GUIDE",
              "scene3d": null,
              "beats": [
                {
                  "id": "step_1",
                  "say": "Tap the System option highlighted with the orange ring.",
                  "await_user_tap": true,
                  "marks": [
                    {
                      "kind": "TAP_TARGET",
                      "box_2d": [0.72, 0.08, 0.80, 0.92],
                      "label": "Tap here",
                      "detail": "Opens System settings",
                      "step": 1
                    }
                  ],
                  "panel": {
                    "kind": "TAP_INSTRUCTION",
                    "title": "Step 1: Open System",
                    "action_hint": "Tap here",
                    "outcome_hint": "Shows Languages, Gestures, and System Update options."
                  }
                }
              ]
            }
        """.trimIndent()

        val plan = VisualExplanationPlanParser.parsePlanJson(guideJson, VisualizationMode.TAP_GUIDE)
        assertNotNull(plan)
        val nonNullPlan = plan!!
        assertEquals(VisualizationMode.TAP_GUIDE, nonNullPlan.mode)
        assertNull(nonNullPlan.scene3d)
        assertTrue(nonNullPlan.beats.first().awaitUserTap)
        assertEquals(ScreenMarkKind.TAP_TARGET, nonNullPlan.beats.first().marks.first().kind)
        assertEquals("Tap here", nonNullPlan.beats.first().panel?.actionHint)
        assertTrue(nonNullPlan.beats.first().panel?.outcomeHint?.contains("Languages") == true)
    }

    @Test
    fun richFloatingPanels_parseMindMapTableBarChartAndLineGraph() {
        val json = """
            {
              "topic": "Relativity",
              "mode": "EXPLAIN_SCREEN",
              "beats": [
                {
                  "say": "Mind map of key concepts.",
                  "panel": {
                    "kind": "MINDMAP",
                    "title": "Gravity Effects",
                    "branches": [
                      { "title": "Time Dilation", "items": ["Clocks slow"] },
                      { "title": "Lensing", "items": ["Light bends"] }
                    ]
                  }
                },
                {
                  "say": "Comparing star types.",
                  "panel": {
                    "kind": "TABLE",
                    "title": "Stellar Mass",
                    "columns": ["Object", "Mass"],
                    "rows": [["Neutron Star", "1.4-2.1 M"], ["Black Hole", ">3 M"]]
                  }
                },
                {
                  "say": "Escape velocity comparison.",
                  "panel": {
                    "kind": "BAR_CHART",
                    "title": "Escape Velocity",
                    "bars": [{ "label": "Earth", "value": 11, "unit": "km/s" }, { "label": "Horizon", "value": 300000, "unit": "km/s" }]
                  }
                },
                {
                  "say": "Gravity curve near horizon.",
                  "panel": {
                    "kind": "LINE_GRAPH",
                    "title": "Spacetime Curvature",
                    "series": [{ "label": "Curvature", "points": [[1, 1], [2, 4], [3, 9]] }]
                  }
                }
              ]
            }
        """.trimIndent()

        val plan = VisualExplanationPlanParser.parsePlanJson(json, VisualizationMode.EXPLAIN_SCREEN)
        assertNotNull(plan)
        val beats = plan!!.beats
        assertEquals(4, beats.size)
        assertEquals(FloatingPanelKind.MINDMAP, beats[0].panel?.kind)
        assertEquals(2, beats[0].panel?.mindMapBranches?.size)
        assertEquals(FloatingPanelKind.TABLE, beats[1].panel?.kind)
        assertEquals(2, beats[1].panel?.rows?.size)
        assertEquals(FloatingPanelKind.BAR_CHART, beats[2].panel?.kind)
        assertEquals(2, beats[2].panel?.bars?.size)
        assertEquals(FloatingPanelKind.LINE_GRAPH, beats[3].panel?.kind)
        assertEquals(3, beats[3].panel?.graphSeries?.first()?.points?.size)
    }

    @Test
    fun layoutSolver_placesOverlayWindowsCleanlyAcrossPhoneLandscapeAndTablet() {
        val configs = listOf(
            Triple(1080, 2400, 3.0f), // Standard modern Android phone
            Triple(720, 1280, 2.0f),  // Compact phone
            Triple(2400, 1080, 3.0f), // Landscape phone
            Triple(1600, 2560, 2.0f), // Tablet
        )
        val subject = NormRect(0.08f, 0.15f, 0.92f, 0.45f)

        configs.forEach { (w, h, density) ->
            val solved = OverlayLayoutSolver.solve(
                screenWidthPx = w,
                screenHeightPx = h,
                density = density,
                subjectBounds = subject,
                has3DScene = true,
                is3DExpanded = false,
                isPanelExpanded = false,
            )

            assertTrue(
                "3D viewport fits within screen width ($w)",
                solved.viewport3DPlacement.xPx >= 0 &&
                    solved.viewport3DPlacement.xPx + solved.viewport3DPlacement.widthPx <= w,
            )
            assertTrue(
                "3D viewport fits within screen height ($h)",
                solved.viewport3DPlacement.yPx >= 0 &&
                    solved.viewport3DPlacement.yPx + solved.viewport3DPlacement.heightPx <= h,
            )
            assertTrue(
                "Panel fits within screen width ($w)",
                solved.panelPlacement.xPx >= 0 &&
                    solved.panelPlacement.xPx + solved.panelPlacement.widthPx <= w,
            )
            assertTrue(
                "Panel fits within screen height ($h)",
                solved.panelPlacement.yPx >= 0 &&
                    solved.panelPlacement.yPx + solved.panelPlacement.heightPx <= h,
            )
        }
    }

    @Test
    fun visualizationEngine_usesStableNonRetiredFreeTierModels() {
        assertEquals("gemini-3.8-flash", LavaVisualExplanationEngine.VISUALIZATION_MODEL_ID)
        assertEquals("models/gemini-3.8-flash", LavaVisualExplanationEngine.VISUALIZATION_MODEL_PATH)
        val pool = LavaVisualExplanationEngine.STABLE_FREE_TIER_MODELS
        assertEquals(listOf("gemini-3.8-flash", "gemini-4-hydrogen", "gemini-3.5-flash-lite"), pool)
        assertTrue(pool.none { it.contains("preview", ignoreCase = true) })
        assertTrue(pool.none { it.startsWith("gemini-2.") })
        assertEquals(24_000L, LavaVisualExplanationEngine.parseRetryDelayMs("""{"error":{"details":[{"retryDelay":"24s"}]}}"""))
        assertEquals(12_500L, LavaVisualExplanationEngine.parseRetryDelayMs("Please retry in 12.5s."))
        assertNull(LavaVisualExplanationEngine.parseRetryDelayMs("unrelated error"))
    }

    @Test
    fun voiceStudioCatalog_exposesAll30OfficialGeminiVoicesAndFilters() {
        val allVoices = StudioGeminiVoiceCatalog.officialVoices
        assertEquals(30, allVoices.size)
        assertEquals(30, allVoices.map { it.name.lowercase() }.toSet().size)
        assertEquals(14, allVoices.count { it.gender == StudioGeminiVoiceGender.FEMALE })
        assertEquals(16, allVoices.count { it.gender == StudioGeminiVoiceGender.MALE })
        assertEquals("Aoede", StudioGeminiVoiceCatalog.DEFAULT_VOICE_NAME)
        assertEquals("Aoede", StudioGeminiVoiceCatalog.findByName("unknown_voice").name)
        assertEquals("Charon", StudioGeminiVoiceCatalog.findByName("charon").name)

        val femaleOnly = StudioGeminiVoiceCatalog.filterVoices(category = StudioVoiceCategoryFilter.FEMALE)
        val maleOnly = StudioGeminiVoiceCatalog.filterVoices(category = StudioVoiceCategoryFilter.MALE)
        assertEquals(14, femaleOnly.size)
        assertEquals(16, maleOnly.size)

        val searchFenrir = StudioGeminiVoiceCatalog.filterVoices(query = "fenrir")
        assertEquals(1, searchFenrir.size)
        assertEquals("Fenrir", searchFenrir.first().name)

        val merged = StudioGeminiVoiceCatalog.mergeWithRemoteVoicesJson(
            """{"voices":[{"name":"voices/Aoede"},{"name":"voices/Puck"},{"name":"voices/NovaTest"}]}"""
        )
        assertEquals(31, merged.size)
        assertTrue(merged.any { it.name == "NovaTest" })
    }

    @Test
    fun conversationStyleModes_exposeConciseFriendlyAndOfficialTalk() {
        assertEquals(2, ConversationStyleMode.entries.size)
        assertEquals("Friendly Talk", ConversationStyleMode.FRIENDLY_TALK.displayName)
        assertEquals("Official Talk", ConversationStyleMode.OFFICIAL_TALK.displayName)
        assertTrue(ConversationStyleMode.FRIENDLY_TALK.systemPromptGuidance.contains("concise", ignoreCase = true))
        assertTrue(ConversationStyleMode.OFFICIAL_TALK.systemPromptGuidance.contains("concise", ignoreCase = true))
        assertTrue(ConversationStyleMode.OFFICIAL_TALK.systemPromptGuidance.contains("professional", ignoreCase = true))
        assertEquals(ConversationStyleMode.OFFICIAL_TALK, ConversationStyleMode.fromStored("OFFICIAL_TALK"))
        assertEquals(ConversationStyleMode.FRIENDLY_TALK, ConversationStyleMode.fromStored("invalid"))
    }

    @Test
    fun googleConnectors_configureOfficialScopesAndHonestKeepLimitation() {
        assertTrue(GoogleConnectorService.GMAIL.scopes.contains("https://www.googleapis.com/auth/gmail.modify"))
        assertTrue(GoogleConnectorService.DRIVE.scopes.contains("https://www.googleapis.com/auth/drive.file"))
        assertTrue(GoogleConnectorService.CONTACTS.scopes.contains("https://www.googleapis.com/auth/contacts.readonly"))
        assertTrue(GoogleConnectorService.CALENDAR.scopes.contains("https://www.googleapis.com/auth/calendar"))
        assertTrue(GoogleConnectorService.PHOTOS.scopes.contains("https://www.googleapis.com/auth/photospicker.mediaitems.readonly"))
        assertTrue(GoogleConnectorService.TASKS.scopes.contains("https://www.googleapis.com/auth/tasks"))
        assertFalse(GoogleConnectorService.KEEP.isSupportedForPersonalAccounts)
        assertNotNull(GoogleConnectorService.KEEP.limitationNote)
    }

    @Test
    fun fileManager_handlesPathSafetyDocxRoundTripPdfAndTypeDetection() {
        assertNull(LavaFileManager.sanitizeRelativePath("../secret.txt"))
        assertNull(LavaFileManager.sanitizeRelativePath("docs/../../etc/passwd"))
        assertEquals("Notes/plan.txt", LavaFileManager.sanitizeRelativePath("/Notes/plan.txt/"))

        val docxBytes = LavaFileManager.buildMinimalDocxBytes("Hello Lava\nSecond paragraph & notes")
        assertEquals("DOCX", LavaFileManager.detectFileType("report.docx", null, docxBytes))
        val extractedDocx = LavaFileManager.extractDocxText(docxBytes)
        assertTrue(extractedDocx.contains("Hello Lava"))
        assertTrue(extractedDocx.contains("Second paragraph & notes"))

        val zipSummary = LavaFileManager.summarizeZipEntries(docxBytes)
        assertTrue(zipSummary.contains("word/document.xml"))

        val fakePdf = "%PDF-1.4\nBT (Invoice Total 450) Tj ET".toByteArray(Charsets.ISO_8859_1)
        assertEquals("PDF", LavaFileManager.detectFileType("invoice.pdf", null, fakePdf))
        assertEquals("Invoice Total 450", LavaFileManager.extractPdfText(fakePdf))

        assertEquals("JSON", LavaFileManager.detectFileType("config.json", null, "{}".toByteArray()))
        assertEquals("XML", LavaFileManager.detectFileType("layout.xml", null, "<a/>".toByteArray()))
        assertEquals("HTML", LavaFileManager.detectFileType("index.html", null, "<html/>".toByteArray()))
    }

    @Test
    fun autonomousTaskGuard_enforcesStopAndConsequentialConfirmations() {
        assertTrue(AutonomousTaskGuard.isStopCommand("stop"))
        assertTrue(AutonomousTaskGuard.isStopCommand("Ruko"))
        assertTrue(AutonomousTaskGuard.isStopCommand("band karo"))
        assertFalse(AutonomousTaskGuard.isStopCommand("open chrome and search weather"))

        assertTrue(AutonomousTaskGuard.isConfirmCommand("Yes"))
        assertTrue(AutonomousTaskGuard.isConfirmCommand("haan kar do"))
        assertTrue(AutonomousTaskGuard.isRejectCommand("cancel"))

        val sendGmail = LavaCommand.GoogleWorkspaceOp(service = "gmail", action = "send", to = "a@b.com", subject = "Hi")
        val listGmail = LavaCommand.GoogleWorkspaceOp(service = "gmail", action = "list")
        val deleteFile = LavaCommand.FileOp(action = "delete", pathOrQuery = "old.txt")
        val readFile = LavaCommand.FileOp(action = "read", pathOrQuery = "notes.txt")
        val waSend = LavaCommand.CommunicationOp(action = "whatsapp", recipient = "Rahul", message = "Hello")
        val replyNotif = LavaCommand.NotificationsOp(action = "reply", appOrQuery = "WhatsApp", replyText = "On my way")

        assertNotNull(AutonomousTaskGuard.buildConfirmationIfRequired("1", sendGmail))
        assertNull(AutonomousTaskGuard.buildConfirmationIfRequired("2", listGmail))
        assertNotNull(AutonomousTaskGuard.buildConfirmationIfRequired("3", deleteFile))
        assertNull(AutonomousTaskGuard.buildConfirmationIfRequired("4", readFile))
        assertNotNull(AutonomousTaskGuard.buildConfirmationIfRequired("5", waSend))
        assertNotNull(AutonomousTaskGuard.buildConfirmationIfRequired("6", replyNotif))

        val confirmedSend = AutonomousTaskGuard.markConfirmed(sendGmail)
        assertNull(AutonomousTaskGuard.buildConfirmationIfRequired("7", confirmedSend))
    }

    @Test
    fun communicationHelpers_parsePhonesAndGoogleContactsLines() {
        assertTrue(CommunicationWorkflowController.isLikelyPhoneNumber("+91 98765-43210"))
        assertFalse(CommunicationWorkflowController.isLikelyPhoneNumber("Rahul Sharma"))

        val parsed = CommunicationWorkflowController.parseGoogleContactsLines(
            "Google Contacts:\n1. Priya Verma • Phone: +919876543210 • Email: priya@example.com"
        )
        assertEquals(1, parsed.size)
        assertEquals("Priya Verma", parsed.first().displayName)
        assertEquals("+919876543210", parsed.first().phoneNumber)
    }
}
