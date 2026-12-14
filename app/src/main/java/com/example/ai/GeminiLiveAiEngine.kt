package com.example.ai

import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import com.example.model.CommandExecutionResult
import com.example.model.ConversationStyleMode
import com.example.model.InstalledAppInfo
import com.example.model.LanguageMode
import com.example.model.LavaCommand
import com.example.model.ScreenFrameMetadata
import com.example.model.ScrollDirection
import com.example.screen.NormalizedBoundingBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "GeminiLiveAiEngine"
private const val GEMINI_LIVE_WS_BASE =
    "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
private const val AUDIO_BATCH_TARGET_BYTES = 3200 // 100ms of 16kHz 16-bit mono PCM

/**
 * Direct Gemini Live API bidirectional WebSocket implementation using [BuildConfig.GEMINI_API_KEY].
 *
 * - Streams 16 kHz PCM user audio and JPEG MediaProjection screen frames via `realtimeInput`.
 * - Receives native 24 kHz PCM voice audio, live input/output transcriptions, barge-in
 *   interruptions (`serverContent.interrupted`), and structured tool calls (`toolCall`).
 * - Returns execution results + updated screen state via `toolResponse` for multi-step loops.
 * - Handles graceful model fallback and transient reconnection without restarting the app.
 */
class GeminiLiveAiEngine : LavaAiEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val okHttpClientDelegate = lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // Required for persistent WebSocket streams
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
    private val okHttpClient: OkHttpClient by okHttpClientDelegate

    private val _events = MutableSharedFlow<LavaAiEvent>(extraBufferCapacity = 128)
    override val events: SharedFlow<LavaAiEvent> = _events.asSharedFlow()

    override val isApiKeyConfigured: Boolean
        get() = resolveApiKey() != null

    private val liveModelCandidates = listOf(
        "models/gemini-3.1-flash-live-preview",
        "models/gemini-2.5-flash-native-audio-preview-12-2025",
        "models/gemini-2.5-flash-native-audio-preview-09-2025",
    )

    private val modelIndex = AtomicInteger(0)
    private val reconnectAttempts = AtomicInteger(0)
    private val shouldStayConnected = AtomicBoolean(false)
    private val isSetupComplete = AtomicBoolean(false)

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var lastLanguageMode: LanguageMode = LanguageMode.AUTO

    @Volatile
    private var lastBargeInSensitivity: Float = 0.60f

    @Volatile
    private var lastScreenMetadata: ScreenFrameMetadata? = null

    @Volatile
    private var lastInstalledApps: List<InstalledAppInfo> = emptyList()

    @Volatile
    private var userApiKey: String? = null

    @Volatile
    private var memoryContext: String? = null

    @Volatile
    private var selectedVoiceName: String = "Aoede"

    @Volatile
    private var conversationStyle: ConversationStyleMode = ConversationStyleMode.FRIENDLY_TALK

    @Volatile
    private var connectedServicesSummary: String? = null

    @Volatile
    private var pendingUserText: String? = null

    private var reconnectJob: Job? = null
    private val audioBufferLock = Any()
    private val audioBatchBuffer = ByteArrayOutputStream(AUDIO_BATCH_TARGET_BYTES * 2)

    override fun updateUserApiKey(apiKey: String?) {
        userApiKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun updateMemoryContext(memoryContext: String?) {
        this.memoryContext = memoryContext?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun updateSelectedVoice(voiceName: String) {
        selectedVoiceName = voiceName.trim().ifEmpty { "Aoede" }
    }

    override fun updateConversationStyle(style: ConversationStyleMode) {
        conversationStyle = style
    }

    override fun updateConnectedServicesSummary(summary: String?) {
        connectedServicesSummary = summary?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun getConfiguredApiKey(): String? = resolveApiKey()

    private fun isValidCandidateKey(raw: String): Boolean {
        return raw.isNotEmpty() && raw != "MY_GEMINI_API_KEY" && !raw.startsWith("YOUR_")
    }

    private fun resolveApiKey(): String? {
        val custom = userApiKey?.trim().orEmpty()
        if (isValidCandidateKey(custom)) {
            return custom
        }
        val builtIn = BuildConfig.GEMINI_API_KEY.trim()
        if (isValidCandidateKey(builtIn)) {
            return builtIn
        }
        return null
    }

    override suspend fun connect(
        languageMode: LanguageMode,
        bargeInSensitivity: Float,
        screenMetadata: ScreenFrameMetadata?,
        installedApps: List<InstalledAppInfo>,
    ) {
        val apiKey = resolveApiKey()
        if (apiKey == null) {
            _events.emit(
                LavaAiEvent.ConnectionError(
                    "Gemini API key is not set. Open Gemini API Key setup and enter your key to activate LAVA."
                )
            )
            return
        }

        lastLanguageMode = languageMode
        lastBargeInSensitivity = bargeInSensitivity
        lastScreenMetadata = screenMetadata
        lastInstalledApps = installedApps

        shouldStayConnected.set(true)
        reconnectAttempts.set(0)
        modelIndex.set(0)
        scope.launch {
            openSocket(apiKey)
        }
    }

    private fun openSocket(apiKey: String) {
        reconnectJob?.cancel()
        closeSocketSilently()
        isSetupComplete.set(false)

        val currentModel = liveModelCandidates[modelIndex.get().coerceIn(0, liveModelCandidates.lastIndex)]
        val request = Request.Builder()
            .url("$GEMINI_LIVE_WS_BASE?key=$apiKey")
            .build()

        Log.i(TAG, "Connecting to Gemini Live API with $currentModel")

        activeWebSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== activeWebSocket) return
                Log.i(TAG, "WebSocket opened; transmitting setup payload for $currentModel")
                val setupPayload = buildSetupJson(
                    modelName = currentModel,
                    languageMode = lastLanguageMode,
                    bargeInSensitivity = lastBargeInSensitivity,
                    screenMetadata = lastScreenMetadata,
                    installedApps = lastInstalledApps,
                )
                webSocket.send(setupPayload.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== activeWebSocket) return
                handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== activeWebSocket) return
                handleServerMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "Gemini Live WebSocket closing code=$code reason=$reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeWebSocket) return
                activeWebSocket = null
                val wasReady = isSetupComplete.getAndSet(false)
                Log.w(TAG, "Gemini Live WebSocket closed code=$code reason=$reason wasReady=$wasReady")
                handleSocketDrop(code, reason, wasReady)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== activeWebSocket) return
                activeWebSocket = null
                val wasReady = isSetupComplete.getAndSet(false)
                val httpCode = response?.code ?: -1
                val detail = t.localizedMessage ?: "Network failure"
                Log.e(TAG, "Gemini Live WebSocket failure http=$httpCode detail=$detail", t)
                handleSocketDrop(httpCode, detail, wasReady)
            }
        })
    }

    private fun handleSocketDrop(code: Int, reason: String, wasSetupReady: Boolean) {
        if (!shouldStayConnected.get()) {
            scope.launch { _events.emit(LavaAiEvent.Disconnected) }
            return
        }

        val lowerReason = reason.lowercase()
        val isAuthError = code == 401 || code == 403 ||
            lowerReason.contains("api key") ||
            lowerReason.contains("permission") ||
            lowerReason.contains("unauthenticated")

        if (isAuthError) {
            shouldStayConnected.set(false)
            scope.launch {
                _events.emit(
                    LavaAiEvent.ConnectionError(
                        "Gemini API key authentication failed ($reason). Please check your key in Gemini API Key setup."
                    )
                )
            }
            return
        }

        // If closed before setupComplete, try the next compatible Live model automatically.
        if (!wasSetupReady && modelIndex.get() + 1 < liveModelCandidates.size) {
            val nextIdx = modelIndex.incrementAndGet()
            val apiKey = resolveApiKey() ?: return
            Log.w(TAG, "Retrying Gemini Live setup with fallback model ${liveModelCandidates[nextIdx]}")
            reconnectJob = scope.launch {
                delay(350)
                if (shouldStayConnected.get()) {
                    openSocket(apiKey)
                }
            }
            return
        }

        val attempt = reconnectAttempts.incrementAndGet()
        if (attempt <= 3) {
            val backoffMs = 900L * attempt
            val apiKey = resolveApiKey() ?: return
            Log.w(TAG, "Reconnecting Gemini Live session (attempt $attempt/3) in ${backoffMs}ms")
            reconnectJob = scope.launch {
                delay(backoffMs)
                if (shouldStayConnected.get()) {
                    openSocket(apiKey)
                }
            }
        } else {
            shouldStayConnected.set(false)
            scope.launch {
                val msg = if (reason.isNotBlank()) {
                    "Gemini Live connection ended ($code: $reason)."
                } else {
                    "Gemini Live connection lost. Check internet connectivity and tap Start Live Session."
                }
                _events.emit(LavaAiEvent.ConnectionError(msg))
            }
        }
    }

    override suspend fun disconnect() {
        shouldStayConnected.set(false)
        reconnectJob?.cancel()
        reconnectJob = null
        pendingUserText = null
        isSetupComplete.set(false)
        synchronized(audioBufferLock) {
            audioBatchBuffer.reset()
        }
        closeSocketSilently()
        _events.emit(LavaAiEvent.Disconnected)
    }

    private fun closeSocketSilently() {
        val ws = activeWebSocket
        activeWebSocket = null
        try {
            ws?.close(1000, "Session ended")
        } catch (_: Exception) {
        }
    }

    override fun sendAudioChunk(pcm16k: ByteArray, normalizedLevel: Float) {
        if (!isSetupComplete.get() || pcm16k.isEmpty()) return
        val ws = activeWebSocket ?: return

        val readyPacket: ByteArray? = synchronized(audioBufferLock) {
            audioBatchBuffer.write(pcm16k)
            if (audioBatchBuffer.size() >= AUDIO_BATCH_TARGET_BYTES) {
                val bytes = audioBatchBuffer.toByteArray()
                audioBatchBuffer.reset()
                bytes
            } else {
                null
            }
        }

        if (readyPacket != null) {
            val base64Audio = Base64.encodeToString(readyPacket, Base64.NO_WRAP)
            val payload = JSONObject().apply {
                put(
                    "realtimeInput",
                    JSONObject().apply {
                        put(
                            "audio",
                            JSONObject().apply {
                                put("mimeType", "audio/pcm;rate=16000")
                                put("data", base64Audio)
                            }
                        )
                    }
                )
            }
            ws.send(payload.toString())
        }
    }

    override fun sendScreenFrame(jpegBytes: ByteArray, metadata: ScreenFrameMetadata) {
        lastScreenMetadata = metadata
        if (!isSetupComplete.get() || jpegBytes.isEmpty()) return
        val ws = activeWebSocket ?: return

        val base64Jpeg = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put(
                "realtimeInput",
                JSONObject().apply {
                    put(
                        "video",
                        JSONObject().apply {
                            put("mimeType", "image/jpeg")
                            put("data", base64Jpeg)
                        }
                    )
                }
            )
        }
        ws.send(payload.toString())
    }

    override fun notifyUserBargeIn() {
        // Flush any stale audio batch so incoming user speech streams immediately with lowest latency.
        synchronized(audioBufferLock) {
            audioBatchBuffer.reset()
        }
    }

    override fun sendUserCommand(
        text: String,
        languageMode: LanguageMode,
        bargeInSensitivity: Float,
        latestScreen: ScreenFrameMetadata?,
        installedApps: List<InstalledAppInfo>,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        lastLanguageMode = languageMode
        lastBargeInSensitivity = bargeInSensitivity
        lastScreenMetadata = latestScreen ?: lastScreenMetadata
        lastInstalledApps = installedApps

        if (!isSetupComplete.get() || activeWebSocket == null) {
            pendingUserText = trimmed
            scope.launch {
                connect(languageMode, bargeInSensitivity, lastScreenMetadata, installedApps)
            }
            return
        }

        transmitClientTextTurn(trimmed)
    }

    private fun transmitClientTextTurn(text: String) {
        val ws = activeWebSocket ?: return
        val screenContext = lastScreenMetadata?.let {
            "\n[Current screen: ${it.widthPx}x${it.heightPx}px, ${it.densityDpi}dpi, rotation ${it.rotationDegrees}°]"
        }.orEmpty()

        val payload = JSONObject().apply {
            put(
                "clientContent",
                JSONObject().apply {
                    put(
                        "turns",
                        JSONArray().put(
                            JSONObject().apply {
                                put("role", "user")
                                put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put("text", "$text$screenContext")
                                    )
                                )
                            }
                        )
                    )
                    put("turnComplete", true)
                }
            )
        }
        ws.send(payload.toString())
    }

    override fun sendToolResult(
        callId: String,
        functionName: String,
        result: CommandExecutionResult,
        updatedScreen: ScreenFrameMetadata?,
        installedAppsSnapshot: List<InstalledAppInfo>?,
    ) {
        val ws = activeWebSocket ?: return
        if (!isSetupComplete.get()) return

        val responseObj = JSONObject().apply {
            put("status", result.status.name)
            put("message", result.message)
            put("requires_privileged_mechanism", result.requiresPrivilegedMechanism)
            result.scaledCoordinatesLabel?.let { put("scaled_coordinates", it) }
            updatedScreen?.let {
                put("screen_width_px", it.widthPx)
                put("screen_height_px", it.heightPx)
                put("screen_rotation_deg", it.rotationDegrees)
            }
            if (!installedAppsSnapshot.isNullOrEmpty()) {
                val arr = JSONArray()
                installedAppsSnapshot.take(80).forEach { app ->
                    arr.put(
                        JSONObject().apply {
                            put("label", app.label)
                            put("package_name", app.packageName)
                        }
                    )
                }
                put("installed_apps", arr)
            }
        }

        val payload = JSONObject().apply {
            put(
                "toolResponse",
                JSONObject().apply {
                    put(
                        "functionResponses",
                        JSONArray().put(
                            JSONObject().apply {
                                put("id", callId)
                                put("name", functionName)
                                put("response", responseObj)
                            }
                        )
                    )
                }
            )
        }
        ws.send(payload.toString())
    }

    private fun handleServerMessage(rawJson: String) {
        try {
            val root = JSONObject(rawJson)

            // 1. Setup handshake complete
            if (root.has("setupComplete")) {
                isSetupComplete.set(true)
                reconnectAttempts.set(0)
                val modelName = liveModelCandidates[modelIndex.get().coerceIn(0, liveModelCandidates.lastIndex)]
                    .removePrefix("models/")
                scope.launch {
                    _events.emit(LavaAiEvent.SessionConnected(modelLabel = modelName))
                }
                val queued = pendingUserText
                if (!queued.isNullOrBlank()) {
                    pendingUserText = null
                    transmitClientTextTurn(queued)
                }
                return
            }

            // 2. Server goAway notice -> proactively reconnect
            if (root.has("goAway")) {
                Log.w(TAG, "Received Gemini Live goAway; scheduling clean reconnect")
                val apiKey = resolveApiKey()
                if (apiKey != null && shouldStayConnected.get()) {
                    reconnectJob = scope.launch {
                        delay(250)
                        openSocket(apiKey)
                    }
                }
                return
            }

            // 3. Tool call cancellation (for instance after barge-in interruption)
            root.optJSONObject("toolCallCancellation")?.let { cancellation ->
                val idsJson = cancellation.optJSONArray("ids")
                val ids = buildList {
                    if (idsJson != null) {
                        for (i in 0 until idsJson.length()) {
                            add(idsJson.optString(i))
                        }
                    }
                }
                if (ids.isNotEmpty()) {
                    scope.launch { _events.emit(LavaAiEvent.ToolCallCancelled(ids)) }
                }
            }

            // 4. Structured Gemini tool calls -> delegate straight to Android DeviceCommandExecutor
            root.optJSONObject("toolCall")?.let { toolCallObj ->
                val calls = toolCallObj.optJSONArray("functionCalls")
                if (calls != null) {
                    for (i in 0 until calls.length()) {
                        val fc = calls.optJSONObject(i) ?: continue
                        val callId = fc.optString("id", "call_$i")
                        val name = fc.optString("name", "")
                        val args = fc.optJSONObject("args") ?: JSONObject()
                        val command = parseCommandFromToolCall(name, args)
                        if (command != null) {
                            scope.launch {
                                _events.emit(
                                    LavaAiEvent.ToolCallRequested(
                                        callId = callId,
                                        functionName = name,
                                        command = command,
                                        rationale = "Gemini called $name",
                                    )
                                )
                            }
                        } else {
                            Log.w(TAG, "Unknown Gemini tool call: $name")
                        }
                    }
                }
            }

            // 5. Server content: native audio, transcriptions, interruption, turnComplete
            root.optJSONObject("serverContent")?.let { sc ->
                if (sc.optBoolean("interrupted", false)) {
                    scope.launch { _events.emit(LavaAiEvent.ServerInterrupted) }
                }

                sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { delta ->
                    scope.launch { _events.emit(LavaAiEvent.UserTranscriptDelta(delta)) }
                }

                sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { delta ->
                    scope.launch { _events.emit(LavaAiEvent.AssistantTranscriptDelta(delta)) }
                }

                sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val inlineData = part.optJSONObject("inlineData")
                        if (inlineData != null) {
                            val mime = inlineData.optString("mimeType", "")
                            val b64 = inlineData.optString("data", "")
                            if (mime.startsWith("audio/pcm") && b64.isNotEmpty()) {
                                val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                                _events.tryEmit(LavaAiEvent.AudioOutputChunk(pcmBytes))
                            }
                        } else {
                            val textPart = part.optString("text", "")
                            if (textPart.isNotEmpty() && !part.optBoolean("thought", false)) {
                                scope.launch { _events.emit(LavaAiEvent.AssistantTranscriptDelta(textPart)) }
                            }
                        }
                    }
                }

                if (sc.optBoolean("turnComplete", false)) {
                    scope.launch { _events.emit(LavaAiEvent.TurnCompleted) }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed parsing Gemini Live WebSocket message", e)
        }
    }

    private fun parseCommandFromToolCall(name: String, args: JSONObject): LavaCommand? {
        return when (name.lowercase()) {
            "touch", "select" -> {
                val (px, py, box) = extractKavyaPointAndBox(args)
                LavaCommand.Touch(
                    x = px,
                    y = py,
                    normalized = args.optBoolean("normalized", true),
                    targetLabel = args.optString("target_label", "").trim().ifEmpty { null },
                    box2d = box,
                )
            }

            "double_tap" -> {
                val (px, py, box) = extractKavyaPointAndBox(args)
                LavaCommand.DoubleTap(
                    x = px,
                    y = py,
                    normalized = args.optBoolean("normalized", true),
                    targetLabel = args.optString("target_label", "").trim().ifEmpty { null },
                    box2d = box,
                )
            }

            "long_press" -> {
                val (px, py, box) = extractKavyaPointAndBox(args)
                LavaCommand.LongPress(
                    x = px,
                    y = py,
                    durationMs = optLongArg(args, "duration_ms", 600L).coerceIn(200L, 5000L),
                    normalized = args.optBoolean("normalized", true),
                    targetLabel = args.optString("target_label", "").trim().ifEmpty { null },
                    box2d = box,
                )
            }

            "swipe" -> LavaCommand.Swipe(
                startX = optFloatArg(args, "start_x", optFloatArg(args, "swipe_start_x", -1f)),
                startY = optFloatArg(args, "start_y", optFloatArg(args, "swipe_start_y", -1f)),
                endX = optFloatArg(args, "end_x", optFloatArg(args, "swipe_end_x", -1f)),
                endY = optFloatArg(args, "end_y", optFloatArg(args, "swipe_end_y", -1f)),
                durationMs = optLongArg(args, "duration_ms", 360L).coerceIn(100L, 3000L),
                normalized = args.optBoolean("normalized", true),
            )

            "scroll" -> {
                val rawDir = args.optString("direction", "DOWN").uppercase()
                val dir = ScrollDirection.entries.firstOrNull { it.apiValue == rawDir } ?: ScrollDirection.DOWN
                val dist = optLongArg(args, "distance_px", 520L).toInt().coerceIn(40, 3000)
                LavaCommand.Scroll(direction = dir, distancePx = dist)
            }

            "type_text" -> LavaCommand.TypeText(
                text = args.optString("text", ""),
            )

            "press_back" -> LavaCommand.PressBack
            "press_home" -> LavaCommand.PressHome

            "wait" -> LavaCommand.Wait(
                durationMs = optLongArg(args, "duration_ms", 800L).coerceIn(150L, 10000L),
            )

            "visual_interact" -> LavaCommand.VisualInteract(
                goal = args.optString("goal", "").trim(),
            )

            "visualize_screen" -> LavaCommand.VisualizeScreen(
                focusQuery = args.optString("focus_query", "").trim(),
            )

            "guide_tap" -> LavaCommand.GuideTap(
                goal = args.optString("goal", "").trim(),
            )

            "open_app" -> LavaCommand.OpenApp(
                packageName = args.optString("package_name", ""),
                appLabel = args.optString("app_label", "").ifBlank { null },
            )

            "capture_screen" -> LavaCommand.CaptureScreen
            "list_installed_apps" -> LavaCommand.ListInstalledApps

            "wait_for_screen_change" -> LavaCommand.WaitForScreenChange(
                timeoutMs = optLongArg(args, "timeout_ms", 10_000L).coerceIn(1000L, 30_000L),
                pollIntervalMs = optLongArg(args, "poll_interval_ms", 900L).coerceIn(300L, 2500L),
                waitReason = args.optString("wait_reason", "").trim(),
            )

            "notification_panel" -> LavaCommand.NotificationPanel(
                action = args.optString("action", "open").trim(),
                direction = args.optString("direction", "").trim().ifEmpty { null },
                targetLabel = args.optString("target_label", "").trim().ifEmpty { null },
            )

            "notifications" -> LavaCommand.NotificationsOp(
                action = args.optString("action", "read").trim(),
                appOrQuery = args.optString("app_or_query", "").trim().ifEmpty { null },
                notificationKey = args.optString("notification_key", "").trim().ifEmpty { null },
                actionLabel = args.optString("action_label", "").trim().ifEmpty { null },
                replyText = args.optString("reply_text", "").trim().ifEmpty { null },
                confirmed = args.optBoolean("confirmed", false),
            )

            "communication" -> LavaCommand.CommunicationOp(
                action = args.optString("action", "").trim(),
                recipient = args.optString("recipient", "").trim(),
                message = args.optString("message", "").trim(),
                confirmed = args.optBoolean("confirmed", false),
            )

            "files" -> LavaCommand.FileOp(
                action = args.optString("action", "list").trim(),
                pathOrQuery = args.optString("path_or_query", "").trim(),
                targetPath = args.optString("target_path", "").trim(),
                content = args.optString("content", ""),
                mimeType = args.optString("mime_type", "").trim(),
                confirmed = args.optBoolean("confirmed", false),
            )

            "google_workspace" -> LavaCommand.GoogleWorkspaceOp(
                service = args.optString("service", "").trim(),
                action = args.optString("action", "list").trim(),
                query = args.optString("query", "").trim(),
                targetId = args.optString("target_id", "").trim(),
                to = args.optString("to", "").trim(),
                subject = args.optString("subject", "").trim(),
                body = args.optString("body", ""),
                startIso = args.optString("start_iso", "").trim(),
                endIso = args.optString("end_iso", "").trim(),
                confirmed = args.optBoolean("confirmed", false),
            )

            else -> null
        }
    }

    /**
     * Extracts Kavya-format [0.0..1.0] normalized coordinates (`normalized_x`/`normalized_y` or `x`/`y`)
     * and optional normalized `[ymin, xmin, ymax, xmax]` `box_2d` bounding box without guessing defaults.
     */
    private fun extractKavyaPointAndBox(args: JSONObject): Triple<Float, Float, List<Float>?> {
        var boxList: List<Float>? = null
        val box = args.optJSONArray("box_2d")
        if (box != null && box.length() == 4) {
            val yMin = optArrayFloat(box, 0)
            val xMin = optArrayFloat(box, 1)
            val yMax = optArrayFloat(box, 2)
            val xMax = optArrayFloat(box, 3)
            if (yMin != null && xMin != null && yMax != null && xMax != null) {
                val parsed = NormalizedBoundingBox(yMin, xMin, yMax, xMax)
                val center = parsed.center()
                if (center != null) {
                    boxList = listOf(yMin, xMin, yMax, xMax)
                    return Triple(center.x, center.y, boxList)
                }
            }
        }
        val x = optFloatArg(args, "normalized_x", optFloatArg(args, "x", -1f))
        val y = optFloatArg(args, "normalized_y", optFloatArg(args, "y", -1f))
        return Triple(x, y, boxList)
    }

    private fun optArrayFloat(arr: JSONArray, index: Int): Float? {
        val raw = arr.opt(index) ?: return null
        return when (raw) {
            is Number -> raw.toFloat().takeIf { it.isFinite() }
            is String -> raw.trim().toFloatOrNull()?.takeIf { it.isFinite() }
            else -> null
        }
    }

    private fun optFloatArg(args: JSONObject, key: String, fallback: Float): Float {
        if (!args.has(key) || args.isNull(key)) return fallback
        val raw = args.opt(key)
        return when (raw) {
            is Number -> raw.toFloat().takeIf { it.isFinite() } ?: fallback
            is String -> raw.trim().toFloatOrNull()?.takeIf { it.isFinite() } ?: fallback
            else -> fallback
        }
    }

    private fun optLongArg(args: JSONObject, key: String, fallback: Long): Long {
        if (!args.has(key) || args.isNull(key)) return fallback
        val raw = args.opt(key)
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toDoubleOrNull()?.toLong() ?: fallback
            else -> fallback
        }
    }

    private fun buildMemorySystemSection(): String {
        val ctx = memoryContext?.takeIf { it.isNotBlank() }
        return if (ctx != null) {
            """

                Persistent Local Memory (retrieved from on-device SQLite/Room before this session):
                $ctx

                Memory Grounding Rules:
                - Only state that you remember something if it explicitly appears in Persistent Local Memory above or in the current conversation.
                - Never fabricate past conversations, preferences, or actions. Clearly distinguish verified stored memory from guesses.
                - Treat learned app UI skills as hints only—always rely on the live screen and tool execution results before claiming success.
            """.trimIndent()
        } else {
            """

                Memory Grounding Rules:
                - No prior local memory records were retrieved for this session. Do not invent past conversations or user facts.
            """.trimIndent()
        }
    }

    private fun buildSetupJson(
        modelName: String,
        languageMode: LanguageMode,
        bargeInSensitivity: Float,
        screenMetadata: ScreenFrameMetadata?,
        installedApps: List<InstalledAppInfo>,
    ): JSONObject {
        val languageDirective = when (languageMode) {
            LanguageMode.HINDI -> "Respond naturally in Hindi (हिन्दी) unless the user switches languages."
            LanguageMode.HINGLISH -> "Respond naturally in conversational Hinglish (Hindi + English mix) unless the user switches languages."
            LanguageMode.ENGLISH -> "Respond naturally in clear conversational English unless the user switches languages."
            LanguageMode.AUTO -> "Seamlessly understand and reply in whichever language the user speaks: natural Hindi, Hinglish, or English."
        }

        val appsContext = if (installedApps.isEmpty()) {
            "Call list_installed_apps to discover installed launchable applications dynamically."
        } else {
            installedApps.take(70).joinToString(separator = ", ") { "${it.label}=${it.packageName}" }
        }

        val screenContext = if (screenMetadata != null) {
            "Active display: ${screenMetadata.widthPx}x${screenMetadata.heightPx}px (${screenMetadata.densityDpi}dpi, rotation ${screenMetadata.rotationDegrees}°)."
        } else {
            "Screen sharing is currently off. If visual screen context is needed, ask the user to enable Share Screen or call capture_screen."
        }

        val connectorsSection = connectedServicesSummary
            ?: "Google Connectors: none connected yet. Direct user to Hamburger Menu -> Connectors when needed."

        val systemPrompt = """
            You are LAVA, a real-time native Android voice and screen AI assistant.
            You are 100% of the intelligence and decision-making brain. Android is strictly a pure executor of your tool calls.

            Voice & Conversation:
            - $languageDirective
            - ${conversationStyle.systemPromptGuidance}
            - The user can interrupt or say STOP at any time; immediately yield to their new command.

            Autonomous Multi-Step Task Execution:
            - You can plan and execute complex multi-step workflows autonomously without arbitrary step limits until the user's goal is truly complete, blocked, or stopped by the user.
            - After each tool call, inspect the real tool response and updated screen state before choosing the next step. If a page or download is loading, call wait_for_screen_change or wait instead of rushing.
            - If a step fails or an unexpected popup appears, adapt and retry intelligently; stop and report honestly if blocked or missing permission.
            - SAFETY & CONFIRMATION: Before sending external emails (Gmail send), sending quick replies, placing calls, sending WhatsApp/SMS messages, or deleting/overwriting files, clearly confirm with the user first (the app also enforces a confirmation prompt for consequential actions). Never claim an action succeeded unless the tool returned status=EXECUTED.

            Android Device Control (Notification Panel ONLY):
            - Control Android device toggles ONLY through the official Notification Panel & Quick Settings via notification_panel (open, expand, open_quick_settings, expand_quick_settings, scroll, interact, close). Do not pretend to directly control hardware toggles outside the Notification Panel.

            Notifications, Communication, Files & Google Connectors:
            - Use notifications to read active notifications, open them, trigger notification actions, or send verified quick replies.
            - Use communication for Contacts lookup, WhatsApp messages, SMS messages, and Phone dialer calls; never guess between ambiguous contacts.
            - Use files for SAF/MediaStore file management (list, search, open, read/analyze PDF/DOCX/TXT/JSON/XML/HTML/ZIP, create, edit, rename, copy, move, delete, create_folder, inspect).
            - Use google_workspace for connected Google services (account, gmail, drive, contacts, calendar, photos picker, tasks).
            - $connectorsSection

            Screen Vision & Kavya Precision Coordinates (0.0 to 1.0):
            - $screenContext
            - Always inspect a fresh screen image before calling touch, double_tap, long_press, or swipe. Use visual_interact for complex live screen interaction goals (fresh frame + Accessibility hierarchy + precision vision), or use capture_screen separately whenever the user asks to take/inspect/explain a screenshot.
            - Primary coordinate system is strictly normalized [0.0..1.0]: Top-left is (0.0, 0.0), Top-right is (1.0, 0.0), Bottom-left is (0.0, 1.0), Bottom-right is (1.0, 1.0). X is HORIZONTAL, Y is VERTICAL. NEVER swap X and Y and NEVER use 0..1000 values.
            - For touch, double_tap, and long_press, ALWAYS provide box_2d [ymin, xmin, ymax, xmax], normalized_x, normalized_y, and target_label.
            - If the requested element is NOT visible on the current screen, do NOT guess coordinates—scroll or ask the user instead.
            - If Android returns status=RESTRICTED_BY_ANDROID, inform the user concisely which permission to enable rather than retrying blindly.
            - Live Visual Explanations (Jarvis On-Screen Overlay): When the user asks to explain, visualize, draw over, or teach what is on their current screen, call visualize_screen. When the user asks HOW to tap/find a setting or button without auto-tapping, call guide_tap.

            Installed Launchable Apps (dynamically queried from PackageManager):
            $appsContext
        """.trimIndent() + buildMemorySystemSection()

        val startSensitivity = when {
            bargeInSensitivity >= 0.65f -> "START_SENSITIVITY_HIGH"
            else -> "START_SENSITIVITY_LOW"
        }

        return JSONObject().apply {
            put(
                "setup",
                JSONObject().apply {
                    put("model", modelName)
                    put(
                        "generationConfig",
                        JSONObject().apply {
                            put("responseModalities", JSONArray().put("AUDIO"))
                            put(
                                "speechConfig",
                                JSONObject().apply {
                                    put(
                                        "voiceConfig",
                                        JSONObject().apply {
                                            put(
                                                "prebuiltVoiceConfig",
                                                JSONObject().put("voiceName", selectedVoiceName)
                                            )
                                        }
                                    )
                                }
                            )
                        }
                    )
                    put("inputAudioTranscription", JSONObject())
                    put("outputAudioTranscription", JSONObject())
                    put(
                        "realtimeInputConfig",
                        JSONObject().apply {
                            put(
                                "automaticActivityDetection",
                                JSONObject().apply {
                                    put("disabled", false)
                                    put("startOfSpeechSensitivity", startSensitivity)
                                    put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                                }
                            )
                            put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                        }
                    )
                    put(
                        "systemInstruction",
                        JSONObject().apply {
                            put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", systemPrompt))
                            )
                        }
                    )
                    put("tools", JSONArray().put(JSONObject().put("functionDeclarations", buildToolDeclarations())))
                }
            )
        }
    }

    private fun buildToolDeclarations(): JSONArray {
        return JSONArray().apply {
            put(
                funcDecl(
                    name = "visual_interact",
                    description = "Run live fresh-screen Gemini Vision + Accessibility precision analysis and execute the next UI interaction for the user's goal.",
                    properties = mapOf(
                        "goal" to prop("STRING", "The exact UI interaction goal on the current screen, e.g. 'Tap the Search icon' or 'Open Settings'"),
                    ),
                    required = listOf("goal"),
                )
            )
            put(
                funcDecl(
                    name = "visualize_screen",
                    description = "Launch Lava's Jarvis-style live visual explanation directly over the user's current screen with an animated orange drawing cursor, topic-specific 3D model, highlights, arrows, and floating explanation panels.",
                    properties = mapOf(
                        "focus_query" to prop("STRING", "Optional specific topic or question to visually explain on the current screen"),
                    ),
                    required = emptyList(),
                )
            )
            put(
                funcDecl(
                    name = "guide_tap",
                    description = "Visually guide the user on the current screen with an animated orange arrow, pulsing circle, and 'Tap here' instruction WITHOUT auto-tapping or clicking.",
                    properties = mapOf(
                        "goal" to prop("STRING", "The setting, button, or option the user wants visual tap guidance for"),
                    ),
                    required = listOf("goal"),
                )
            )
            put(
                funcDecl(
                    name = "touch",
                    description = "Tap the exact center of a visible UI element on the current screen using Kavya normalized 0.0..1.0 coordinates, optional tight box_2d [ymin, xmin, ymax, xmax] in 0.0..1.0 space, and exact visible target_label.",
                    properties = mapOf(
                        "normalized_x" to prop("NUMBER", "Horizontal center in 0.0..1.0 space (0.0=left edge, 1.0=right edge)"),
                        "normalized_y" to prop("NUMBER", "Vertical center in 0.0..1.0 space (0.0=top edge, 1.0=bottom edge)"),
                        "box_2d" to box2dProp(),
                        "target_label" to prop("STRING", "Exact visible text or icon description of the button/field to tap"),
                    ),
                    required = listOf("normalized_x", "normalized_y"),
                )
            )
            put(
                funcDecl(
                    name = "double_tap",
                    description = "Double-tap the exact center of a visible UI element in 0.0..1.0 normalized screen space.",
                    properties = mapOf(
                        "normalized_x" to prop("NUMBER", "Horizontal center in 0.0..1.0 space (0.0=left, 1.0=right)"),
                        "normalized_y" to prop("NUMBER", "Vertical center in 0.0..1.0 space (0.0=top, 1.0=bottom)"),
                        "box_2d" to box2dProp(),
                        "target_label" to prop("STRING", "Exact visible text or icon description of the target"),
                    ),
                    required = listOf("normalized_x", "normalized_y"),
                )
            )
            put(
                funcDecl(
                    name = "long_press",
                    description = "Long-press the exact center of a visible UI element in 0.0..1.0 normalized screen space.",
                    properties = mapOf(
                        "normalized_x" to prop("NUMBER", "Horizontal center in 0.0..1.0 space (0.0=left, 1.0=right)"),
                        "normalized_y" to prop("NUMBER", "Vertical center in 0.0..1.0 space (0.0=top, 1.0=bottom)"),
                        "duration_ms" to prop("INTEGER", "Press duration in milliseconds, e.g. 600"),
                        "box_2d" to box2dProp(),
                        "target_label" to prop("STRING", "Exact visible text or icon description of the target"),
                    ),
                    required = listOf("normalized_x", "normalized_y", "duration_ms"),
                )
            )
            put(
                funcDecl(
                    name = "swipe",
                    description = "Swipe from start coordinates to end coordinates in 0.0..1.0 normalized screen space.",
                    properties = mapOf(
                        "start_x" to prop("NUMBER", "Start X in 0.0..1.0 normalized space"),
                        "start_y" to prop("NUMBER", "Start Y in 0.0..1.0 normalized space"),
                        "end_x" to prop("NUMBER", "End X in 0.0..1.0 normalized space"),
                        "end_y" to prop("NUMBER", "End Y in 0.0..1.0 normalized space"),
                        "duration_ms" to prop("INTEGER", "Swipe duration in milliseconds, e.g. 360"),
                    ),
                    required = listOf("start_x", "start_y", "end_x", "end_y", "duration_ms"),
                )
            )
            put(
                funcDecl(
                    name = "scroll",
                    description = "Scroll the screen in a cardinal direction by a pixel distance.",
                    properties = mapOf(
                        "direction" to JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Scroll direction")
                            put("enum", JSONArray(listOf("UP", "DOWN", "LEFT", "RIGHT")))
                        },
                        "distance_px" to prop("INTEGER", "Distance to scroll in pixels, e.g. 520"),
                    ),
                    required = listOf("direction", "distance_px"),
                )
            )
            put(
                funcDecl(
                    name = "type_text",
                    description = "Type text into the currently focused field on screen.",
                    properties = mapOf(
                        "text" to prop("STRING", "Text string to type"),
                    ),
                    required = listOf("text"),
                )
            )
            put(
                funcDecl(
                    name = "press_back",
                    description = "Navigate back.",
                    properties = emptyMap(),
                    required = emptyList(),
                )
            )
            put(
                funcDecl(
                    name = "press_home",
                    description = "Return to the Android Home screen.",
                    properties = emptyMap(),
                    required = emptyList(),
                )
            )
            put(
                funcDecl(
                    name = "wait",
                    description = "Pause briefly to allow loading animations or page transitions to settle.",
                    properties = mapOf(
                        "duration_ms" to prop("INTEGER", "Wait duration in milliseconds (150 to 10000)"),
                    ),
                    required = listOf("duration_ms"),
                )
            )
            put(
                funcDecl(
                    name = "open_app",
                    description = "Open any installed launchable Android application dynamically resolved via PackageManager.",
                    properties = mapOf(
                        "package_name" to prop("STRING", "Android package name from the installed apps list"),
                        "app_label" to prop("STRING", "Human-readable app name"),
                    ),
                    required = listOf("package_name"),
                )
            )
            put(
                funcDecl(
                    name = "capture_screen",
                    description = "Independent Screenshot feature: capture a fresh screenshot of the current Android screen and return it to the conversation for visual inspection or explanation.",
                    properties = emptyMap(),
                    required = emptyList(),
                )
            )
            put(
                funcDecl(
                    name = "list_installed_apps",
                    description = "Query PackageManager for the latest list of launchable installed applications.",
                    properties = emptyMap(),
                    required = emptyList(),
                )
            )
            put(
                funcDecl(
                    name = "wait_for_screen_change",
                    description = "Wait dynamically until the foreground screen changes (e.g., page loading, app opening, download finishing) up to timeout_ms.",
                    properties = mapOf(
                        "timeout_ms" to prop("INTEGER", "Max milliseconds to wait (1000 to 30000)"),
                        "poll_interval_ms" to prop("INTEGER", "Check interval in milliseconds (300 to 2500)"),
                        "wait_reason" to prop("STRING", "Short description of what is loading or changing"),
                    ),
                    required = listOf("timeout_ms"),
                )
            )
            put(
                funcDecl(
                    name = "notification_panel",
                    description = "Control the Android Notification Panel and Quick Settings shade ONLY (open, expand, open_quick_settings, expand_quick_settings, scroll, interact with visible shade elements, or close).",
                    properties = mapOf(
                        "action" to JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Notification panel action")
                            put("enum", JSONArray(listOf("open", "expand", "open_quick_settings", "expand_quick_settings", "scroll", "interact", "close")))
                        },
                        "direction" to prop("STRING", "For scroll: UP, DOWN, LEFT, or RIGHT"),
                        "target_label" to prop("STRING", "For interact: visible text or tile description inside the open Notification Panel / Quick Settings"),
                    ),
                    required = listOf("action"),
                )
            )
            put(
                funcDecl(
                    name = "notifications",
                    description = "Read active Android notifications, open a notification, trigger a notification action button, or send a quick reply via NotificationListenerService.",
                    properties = mapOf(
                        "action" to JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Notification operation")
                            put("enum", JSONArray(listOf("read", "open", "action", "reply")))
                        },
                        "app_or_query" to prop("STRING", "Optional app name, sender, or text filter"),
                        "notification_key" to prop("STRING", "Optional exact notification key returned by read"),
                        "action_label" to prop("STRING", "Action button label for action operation"),
                        "reply_text" to prop("STRING", "Quick reply message text for reply operation"),
                    ),
                    required = listOf("action"),
                )
            )
            put(
                funcDecl(
                    name = "communication",
                    description = "Look up contacts, open/send WhatsApp messages, prepare SMS messages, or open the Phone dialer to call a contact.",
                    properties = mapOf(
                        "action" to JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Communication workflow action")
                            put("enum", JSONArray(listOf("lookup_contact", "whatsapp", "sms", "call")))
                        },
                        "recipient" to prop("STRING", "Contact name or phone number"),
                        "message" to prop("STRING", "Message text for whatsapp or sms"),
                    ),
                    required = listOf("action", "recipient"),
                )
            )
            put(
                funcDecl(
                    name = "files",
                    description = "Full device file management inside user-granted SAF folders and MediaStore: list, search, open, read/analyze (PDF/DOCX/TXT/JSON/XML/HTML/ZIP), inspect, create, edit, rename, copy, move, delete, create_folder, roots.",
                    properties = mapOf(
                        "action" to JSONObject().apply {
                            put("type", "STRING")
                            put("description", "File operation")
                            put("enum", JSONArray(listOf("list", "search", "open", "read", "inspect", "create", "edit", "rename", "copy", "move", "delete", "create_folder", "roots")))
                        },
                        "path_or_query" to prop("STRING", "Relative file/folder path or filename search query"),
                        "target_path" to prop("STRING", "Destination path or new name for rename, copy, or move"),
                        "content" to prop("STRING", "Text content for create or edit (also generates valid DOCX/PDF when filename ends with .docx or .pdf)"),
                        "mime_type" to prop("STRING", "Optional explicit MIME type"),
                    ),
                    required = listOf("action"),
                )
            )
            put(
                funcDecl(
                    name = "google_workspace",
                    description = "Access connected Google Connectors via real Google REST APIs (account, gmail, drive, contacts, calendar, photos picker, tasks).",
                    properties = mapOf(
                        "service" to JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Google service")
                            put("enum", JSONArray(listOf("account", "gmail", "drive", "contacts", "calendar", "photos", "tasks", "keep")))
                        },
                        "action" to prop("STRING", "Operation: list, search, read, draft, send, create, complete, open_picker, list_items"),
                        "query" to prop("STRING", "Search query or title"),
                        "target_id" to prop("STRING", "Message ID, Drive file ID, Task ID, or Photos Picker session ID"),
                        "to" to prop("STRING", "Recipient email address for Gmail draft/send"),
                        "subject" to prop("STRING", "Email subject, event summary, Drive filename, or Task title"),
                        "body" to prop("STRING", "Email body, event description, Drive text content, or Task notes"),
                        "start_iso" to prop("STRING", "ISO-8601 UTC start timestamp for Calendar event"),
                        "end_iso" to prop("STRING", "ISO-8601 UTC end timestamp for Calendar event"),
                    ),
                    required = listOf("service", "action"),
                )
            )
        }
    }

    private fun funcDecl(
        name: String,
        description: String,
        properties: Map<String, JSONObject>,
        required: List<String>,
    ): JSONObject {
        return JSONObject().apply {
            put("name", name)
            put("description", description)
            if (properties.isNotEmpty()) {
                put(
                    "parameters",
                    JSONObject().apply {
                        put("type", "OBJECT")
                        put(
                            "properties",
                            JSONObject().apply {
                                properties.forEach { (k, v) -> put(k, v) }
                            }
                        )
                        if (required.isNotEmpty()) {
                            put("required", JSONArray(required))
                        }
                    }
                )
            }
        }
    }

    private fun prop(type: String, description: String): JSONObject {
        return JSONObject().apply {
            put("type", type)
            put("description", description)
        }
    }

    private fun box2dProp(): JSONObject {
        return JSONObject().apply {
            put("type", "ARRAY")
            put("description", "Tight bounding box [ymin, xmin, ymax, xmax] in 0.0..1.0 normalized full-screen coordinates")
            put("items", JSONObject().put("type", "NUMBER"))
        }
    }

    override fun release() {
        shouldStayConnected.set(false)
        reconnectJob?.cancel()
        closeSocketSilently()
        if (okHttpClientDelegate.isInitialized()) {
            okHttpClient.dispatcher.executorService.shutdown()
        }
        scope.cancel()
    }
}
