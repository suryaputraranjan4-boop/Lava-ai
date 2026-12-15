package com.example.ui.screens

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.ConversationStyleMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class StudioGeminiVoiceGender(val label: String) {
    FEMALE("Female"),
    MALE("Male")
}

enum class StudioVoiceCategoryFilter(val label: String) {
    ALL("All (30)"),
    FEMALE("Female (14)"),
    MALE("Male (16)")
}

data class StudioGeminiVoiceProfile(
    val name: String,
    val gender: StudioGeminiVoiceGender,
    val styleTag: String,
    val description: String,
    val isDefault: Boolean = false
)

object StudioGeminiVoiceCatalog {
    const val DEFAULT_VOICE_NAME = "Aoede"

    val officialVoices: List<StudioGeminiVoiceProfile> = listOf(
        // 14 Official Female Voices
        StudioGeminiVoiceProfile("Aoede", StudioGeminiVoiceGender.FEMALE, "Breezy", "Warm, natural, and conversational", isDefault = true),
        StudioGeminiVoiceProfile("Achernar", StudioGeminiVoiceGender.FEMALE, "Soft", "Gentle, calm, and soothing delivery"),
        StudioGeminiVoiceProfile("Autonoe", StudioGeminiVoiceGender.FEMALE, "Bright", "Optimistic, clear, and lively tone"),
        StudioGeminiVoiceProfile("Callirrhoe", StudioGeminiVoiceGender.FEMALE, "Easy-going", "Relaxed, friendly, and effortless"),
        StudioGeminiVoiceProfile("Despina", StudioGeminiVoiceGender.FEMALE, "Smooth", "Polished, fluid, and composed"),
        StudioGeminiVoiceProfile("Erinome", StudioGeminiVoiceGender.FEMALE, "Clear", "Crisp, articulate, and studio-clean"),
        StudioGeminiVoiceProfile("Gacrux", StudioGeminiVoiceGender.FEMALE, "Mature", "Grounded, poised, and reassuring"),
        StudioGeminiVoiceProfile("Kore", StudioGeminiVoiceGender.FEMALE, "Firm", "Confident, direct, and focused"),
        StudioGeminiVoiceProfile("Laomedeia", StudioGeminiVoiceGender.FEMALE, "Upbeat", "Energetic, radiant, and expressive"),
        StudioGeminiVoiceProfile("Leda", StudioGeminiVoiceGender.FEMALE, "Youthful", "Fresh, bright, and agile phrasing"),
        StudioGeminiVoiceProfile("Pulcherrima", StudioGeminiVoiceGender.FEMALE, "Forward", "Bold, vibrant, and commanding"),
        StudioGeminiVoiceProfile("Sulafat", StudioGeminiVoiceGender.FEMALE, "Warm", "Inviting, empathetic, and rich"),
        StudioGeminiVoiceProfile("Vindemiatrix", StudioGeminiVoiceGender.FEMALE, "Gentle", "Thoughtful, serene, and balanced"),
        StudioGeminiVoiceProfile("Zephyr", StudioGeminiVoiceGender.FEMALE, "Bright", "Airy, modern, and crisp presence"),
        // 16 Official Male Voices
        StudioGeminiVoiceProfile("Puck", StudioGeminiVoiceGender.MALE, "Upbeat", "Playful, spirited, and engaging"),
        StudioGeminiVoiceProfile("Charon", StudioGeminiVoiceGender.MALE, "Informative", "Steady, clear, and well-paced"),
        StudioGeminiVoiceProfile("Fenrir", StudioGeminiVoiceGender.MALE, "Excitable", "Dynamic, bold, and high-energy"),
        StudioGeminiVoiceProfile("Orus", StudioGeminiVoiceGender.MALE, "Firm", "Authoritative, sharp, and decisive"),
        StudioGeminiVoiceProfile("Achird", StudioGeminiVoiceGender.MALE, "Friendly", "Approachable, warm, and personable"),
        StudioGeminiVoiceProfile("Algenib", StudioGeminiVoiceGender.MALE, "Gravelly", "Deep, textured, and cinematic"),
        StudioGeminiVoiceProfile("Algieba", StudioGeminiVoiceGender.MALE, "Smooth", "Rich, resonant, and velvety"),
        StudioGeminiVoiceProfile("Alnilam", StudioGeminiVoiceGender.MALE, "Firm", "Steady, clear, and dependable"),
        StudioGeminiVoiceProfile("Enceladus", StudioGeminiVoiceGender.MALE, "Breathy", "Intimate, calm, and understated"),
        StudioGeminiVoiceProfile("Iapetus", StudioGeminiVoiceGender.MALE, "Clear", "Balanced, precise, and studio-grade"),
        StudioGeminiVoiceProfile("Rasalgethi", StudioGeminiVoiceGender.MALE, "Informative", "Analytical, poised, and articulate"),
        StudioGeminiVoiceProfile("Sadachbia", StudioGeminiVoiceGender.MALE, "Lively", "Expressive, upbeat, and agile"),
        StudioGeminiVoiceProfile("Sadaltager", StudioGeminiVoiceGender.MALE, "Knowledgeable", "Composed, assured, and insightful"),
        StudioGeminiVoiceProfile("Schedar", StudioGeminiVoiceGender.MALE, "Even", "Neutral, consistent, and reliable"),
        StudioGeminiVoiceProfile("Umbriel", StudioGeminiVoiceGender.MALE, "Easy-going", "Mellow, natural, and unhurried"),
        StudioGeminiVoiceProfile("Zubenelgenubi", StudioGeminiVoiceGender.MALE, "Casual", "Relaxed, candid, and conversational")
    )

    fun findByName(name: String?): StudioGeminiVoiceProfile {
        val trimmed = name?.trim().orEmpty()
        return officialVoices.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
            ?: officialVoices.first()
    }

    fun filterVoices(
        voices: List<StudioGeminiVoiceProfile> = officialVoices,
        category: StudioVoiceCategoryFilter = StudioVoiceCategoryFilter.ALL,
        query: String = ""
    ): List<StudioGeminiVoiceProfile> {
        val normalized = query.trim().lowercase()
        return voices.filter { voice ->
            val matchesCategory = when (category) {
                StudioVoiceCategoryFilter.ALL -> true
                StudioVoiceCategoryFilter.FEMALE -> voice.gender == StudioGeminiVoiceGender.FEMALE
                StudioVoiceCategoryFilter.MALE -> voice.gender == StudioGeminiVoiceGender.MALE
            }
            val matchesQuery = normalized.isEmpty() ||
                voice.name.lowercase().contains(normalized) ||
                voice.styleTag.lowercase().contains(normalized) ||
                voice.description.lowercase().contains(normalized)
            matchesCategory && matchesQuery
        }
    }

    /**
     * Pure-Kotlin parser/merger for Google's GET /v1beta/voices payload so it runs cleanly
     * on both Android and local JVM unit tests.
     */
    fun mergeWithRemoteVoicesJson(
        rawJson: String,
        baseVoices: List<StudioGeminiVoiceProfile> = officialVoices
    ): List<StudioGeminiVoiceProfile> {
        if (rawJson.isBlank()) return baseVoices
        val existingByLower = baseVoices.associateBy { it.name.lowercase() }
        val result = baseVoices.toMutableList()
        val seen = existingByLower.keys.toMutableSet()

        val nameRegex = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"")
        for (match in nameRegex.findAll(rawJson)) {
            val rawName = match.groupValues.getOrNull(1)?.trim().orEmpty()
            val shortName = rawName.substringAfterLast('/').trim()
            if (shortName.isEmpty() || shortName.contains(' ')) continue
            val key = shortName.lowercase()
            if (seen.add(key)) {
                result.add(
                    StudioGeminiVoiceProfile(
                        name = shortName.replaceFirstChar { it.uppercaseChar() },
                        gender = StudioGeminiVoiceGender.FEMALE,
                        styleTag = "Gemini Official",
                        description = "Live-synced Google Gemini voice"
                    )
                )
            }
        }
        return result
    }
}

private class GeminiVoiceStudioService {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeTrack: AudioTrack? = null

    suspend fun fetchRemoteVoices(apiKey: String): Result<List<StudioGeminiVoiceProfile>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Add your Gemini API key to sync live voices."))
        }
        runCatching {
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/voices?key=$apiKey")
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@runCatching StudioGeminiVoiceCatalog.officialVoices
                }
                StudioGeminiVoiceCatalog.mergeWithRemoteVoicesJson(body)
            }
        }
    }

    suspend fun previewVoice(
        apiKey: String,
        voice: StudioGeminiVoiceProfile,
        onPlaybackStarted: () -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Add your Gemini API key in Setup to preview voices."))
        }
        stopPreview()
        runCatching {
            val sampleText = "Hi, I'm ${voice.name}, ready to assist you with LAVA."
            val payload = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().apply {
                            put("parts", JSONArray().put(JSONObject().put("text", sampleText)))
                        }
                    )
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("responseModalities", JSONArray().put("AUDIO"))
                        put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", voice.name)
                                )
                            )
                        )
                    }
                )
            }

            val ttsModels = listOf("gemini-3.8-flash-lite-tts", "gemini-2.5-flash-preview-tts")
            var pcmBytes: ByteArray? = null
            var lastErr = "Preview unavailable"
            for (ttsModel in ttsModels) {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$ttsModel:generateContent"
                val request = Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", apiKey.trim())
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                val bytes = httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val err = runCatching {
                            JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
                        }.getOrDefault("")
                        lastErr = if (err.isNotBlank()) err else "Preview unavailable (HTTP ${response.code})"
                        null
                    } else {
                        extractAudioBytes(body)
                    }
                }
                if (bytes != null) {
                    pcmBytes = bytes
                    break
                }
            }

            playPcm24k(
                pcmBytes ?: throw IllegalStateException(lastErr),
                onPlaybackStarted
            )
        }
    }

    private fun extractAudioBytes(rawJson: String): ByteArray? {
        val root = JSONObject(rawJson)
        val candidates = root.optJSONArray("candidates") ?: return null
        for (i in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(i)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: continue
            for (j in 0 until parts.length()) {
                val inlineData = parts.optJSONObject(j)?.optJSONObject("inlineData") ?: continue
                val b64 = inlineData.optString("data")
                if (b64.isNotBlank()) {
                    return Base64.decode(b64, Base64.DEFAULT)
                }
            }
        }
        return null
    }

    private suspend fun playPcm24k(pcmBytes: ByteArray, onPlaybackStarted: () -> Unit) {
        val sampleRate = 24_000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 16_384))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeTrack = track
        try {
            track.play()
            withContext(Dispatchers.Main) { onPlaybackStarted() }
            var offset = 0
            val chunkSize = 4096
            while (offset < pcmBytes.size && kotlinx.coroutines.currentCoroutineContext().isActive) {
                val len = minOf(chunkSize, pcmBytes.size - offset)
                val written = track.write(pcmBytes, offset, len)
                if (written <= 0) break
                offset += written
            }
            val remainingMs = ((minBuf.toLong() * 1000L) / (sampleRate * 2L)).coerceIn(80L, 450L)
            delay(remainingMs)
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
                track.stop()
                track.release()
            }
            if (activeTrack === track) {
                activeTrack = null
            }
        }
    }

    fun stopPreview() {
        val track = activeTrack
        activeTrack = null
        if (track != null) {
            runCatching {
                track.pause()
                track.flush()
                track.stop()
                track.release()
            }
        }
    }
}

@Composable
fun VoiceStudioScreen(
    selectedVoiceName: String,
    conversationStyle: ConversationStyleMode,
    apiKey: String?,
    onSelectVoice: (String) -> Unit,
    onSelectConversationStyle: (ConversationStyleMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val studioService = remember { GeminiVoiceStudioService() }

    var voices by remember { mutableStateOf(StudioGeminiVoiceCatalog.officialVoices) }
    var currentVoiceName by remember { mutableStateOf(selectedVoiceName) }
    var selectedCategory by remember { mutableStateOf(StudioVoiceCategoryFilter.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    var syncingCatalog by remember { mutableStateOf(false) }
    var syncStatusNote by remember { mutableStateOf<String?>(null) }
    var appliedToastText by remember { mutableStateOf<String?>(null) }

    var loadingPreviewVoice by remember { mutableStateOf<String?>(null) }
    var playingPreviewVoice by remember { mutableStateOf<String?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedVoiceName) {
        if (!currentVoiceName.equals(selectedVoiceName, ignoreCase = true)) {
            currentVoiceName = selectedVoiceName
        }
    }

    val activeProfile = remember(currentVoiceName, voices) {
        voices.firstOrNull { it.name.equals(currentVoiceName, ignoreCase = true) }
            ?: StudioGeminiVoiceCatalog.findByName(currentVoiceName)
    }

    val filteredVoices = remember(voices, selectedCategory, searchQuery) {
        StudioGeminiVoiceCatalog.filterVoices(voices, selectedCategory, searchQuery)
    }

    DisposableEffect(Unit) {
        onDispose {
            previewJob?.cancel()
            studioService.stopPreview()
        }
    }

    LaunchedEffect(apiKey) {
        if (!apiKey.isNullOrBlank()) {
            syncingCatalog = true
            studioService.fetchRemoteVoices(apiKey)
                .onSuccess { merged ->
                    if (merged.size > voices.size) {
                        voices = merged
                    }
                    syncStatusNote = "${merged.size} official Gemini voices ready • Tap any voice to apply"
                }
                .onFailure {
                    syncStatusNote = "30 official Gemini voices ready • Tap any voice to apply"
                }
            syncingCatalog = false
        }
    }

    LaunchedEffect(appliedToastText) {
        if (!appliedToastText.isNullOrBlank()) {
            delay(2200L)
            appliedToastText = null
        }
    }

    fun selectVoiceImmediately(voice: StudioGeminiVoiceProfile) {
        feedbackMessage = null
        currentVoiceName = voice.name
        appliedToastText = "Voice changed to ${voice.name}"
        onSelectVoice(voice.name)
    }

    fun togglePreview(voice: StudioGeminiVoiceProfile) {
        if (playingPreviewVoice == voice.name || loadingPreviewVoice == voice.name) {
            previewJob?.cancel()
            previewJob = null
            studioService.stopPreview()
            loadingPreviewVoice = null
            playingPreviewVoice = null
            return
        }
        previewJob?.cancel()
        studioService.stopPreview()
        feedbackMessage = null
        loadingPreviewVoice = voice.name
        playingPreviewVoice = null
        previewJob = scope.launch {
            val result = studioService.previewVoice(
                apiKey = apiKey.orEmpty(),
                voice = voice,
                onPlaybackStarted = {
                    loadingPreviewVoice = null
                    playingPreviewVoice = voice.name
                }
            )
            result.onFailure { err ->
                if (err !is CancellationException) {
                    feedbackMessage = err.message ?: "Unable to preview ${voice.name}"
                }
            }
            if (loadingPreviewVoice == voice.name) loadingPreviewVoice = null
            if (playingPreviewVoice == voice.name) playingPreviewVoice = null
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp)
                .testTag("voice_studio_list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "active_voice_banner") {
                ActiveVoiceHeroCard(
                    voice = activeProfile,
                    syncNote = syncStatusNote ?: "30 official Gemini voices • Tap any voice to apply",
                    isSyncing = syncingCatalog,
                    isLoadingPreview = loadingPreviewVoice == activeProfile.name,
                    isPlayingPreview = playingPreviewVoice == activeProfile.name,
                    onPreviewClick = { togglePreview(activeProfile) },
                    onRefreshClick = {
                        if (!syncingCatalog && !apiKey.isNullOrBlank()) {
                            scope.launch {
                                syncingCatalog = true
                                studioService.fetchRemoteVoices(apiKey)
                                    .onSuccess { merged ->
                                        voices = merged
                                        syncStatusNote = "Synced ${merged.size} official Gemini voices"
                                    }
                                    .onFailure {
                                        syncStatusNote = "Using 30 official Gemini voices"
                                    }
                                syncingCatalog = false
                            }
                        }
                    }
                )
            }

            item(key = "conversation_style_selector") {
                ConversationStyleSelectorCard(
                    selectedStyle = conversationStyle,
                    onSelectStyle = onSelectConversationStyle
                )
            }

            item(key = "search_and_filters") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("voice_studio_search"),
                        placeholder = {
                            Text(
                                text = "Search 30 Gemini voices or styles…",
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Search,
                                contentDescription = "Search voices",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "Clear search",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        )
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StudioVoiceCategoryFilter.entries.forEach { category ->
                            val selected = selectedCategory == category
                            val chipBg by animateColorAsState(
                                targetValue = if (selected) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                animationSpec = tween(220, easing = FastOutSlowInEasing),
                                label = "voice_chip_bg"
                            )
                            val chipBorder by animateColorAsState(
                                targetValue = if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                                },
                                animationSpec = tween(220, easing = FastOutSlowInEasing),
                                label = "voice_chip_border"
                            )
                            Surface(
                                onClick = { selectedCategory = category },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("voice_filter_${category.name.lowercase()}"),
                                shape = RoundedCornerShape(14.dp),
                                color = chipBg,
                                border = BorderStroke(1.dp, chipBorder)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = category.label,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = !appliedToastText.isNullOrBlank(),
                        enter = fadeIn(tween(150)) + expandVertically(tween(180, easing = FastOutSlowInEasing)),
                        exit = fadeOut(tween(150)) + shrinkVertically(tween(180, easing = FastOutSlowInEasing))
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.50f))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = "Voice applied",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = appliedToastText.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = !feedbackMessage.isNullOrBlank(),
                        enter = fadeIn(tween(200)) + expandVertically(tween(220, easing = FastOutSlowInEasing)),
                        exit = fadeOut(tween(180)) + shrinkVertically(tween(200, easing = FastOutSlowInEasing))
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = feedbackMessage.orEmpty(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            if (filteredVoices.isEmpty()) {
                item(key = "empty_voices") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "No voices match \"$searchQuery\"",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Try searching by voice name (e.g. Aoede, Charon, Fenrir) or style.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(
                    items = filteredVoices,
                    key = { it.name }
                ) { voice ->
                    val isSelected = voice.name.equals(activeProfile.name, ignoreCase = true)
                    VoiceStudioCard(
                        voice = voice,
                        isSelected = isSelected,
                        isLoadingPreview = loadingPreviewVoice == voice.name,
                        isPlayingPreview = playingPreviewVoice == voice.name,
                        onSelect = { selectVoiceImmediately(voice) },
                        onPreviewClick = { togglePreview(voice) },
                    )
                }
            }

            item(key = "footer_spacer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun ActiveVoiceHeroCard(
    voice: StudioGeminiVoiceProfile,
    syncNote: String,
    isSyncing: Boolean,
    isLoadingPreview: Boolean,
    isPlayingPreview: Boolean,
    onPreviewClick: () -> Unit,
    onRefreshClick: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val pulseTransition = rememberInfiniteTransition(label = "active_voice_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.14f,
        targetValue = 0.28f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "active_voice_alpha"
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("voice_studio_active_card"),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.2.dp, primary.copy(alpha = 0.55f))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            primary.copy(alpha = if (isPlayingPreview) pulseAlpha else 0.14f),
                            Color.Transparent
                        )
                    )
                )
                .padding(18.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(primary.copy(alpha = 0.2f))
                                .border(1.dp, primary.copy(alpha = 0.55f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isPlayingPreview) Icons.Filled.GraphicEq else Icons.Filled.RecordVoiceOver,
                                contentDescription = "Active speaking voice",
                                tint = primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "ACTIVE LAVA VOICE",
                                style = MaterialTheme.typography.labelSmall,
                                letterSpacing = 1.6.sp,
                                color = primary
                            )
                            AnimatedContent(
                                targetState = voice,
                                transitionSpec = {
                                    fadeIn(tween(220, easing = FastOutSlowInEasing)) togetherWith
                                        fadeOut(tween(150, easing = FastOutSlowInEasing))
                                },
                                label = "active_voice_title"
                            ) { target ->
                                Text(
                                    text = "${target.name} • ${target.gender.label}",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        IconButton(
                            onClick = onPreviewClick,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("voice_studio_preview_active")
                        ) {
                            when {
                                isLoadingPreview -> CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = primary
                                )
                                isPlayingPreview -> Icon(
                                    imageVector = Icons.Filled.Stop,
                                    contentDescription = "Stop voice preview",
                                    tint = primary
                                )
                                else -> Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = "Preview active voice",
                                    tint = primary
                                )
                            }
                        }
                        IconButton(
                            onClick = onRefreshClick,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("voice_studio_refresh")
                        ) {
                            if (isSyncing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = "Sync official Gemini voices",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "${voice.styleTag} — ${voice.description}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text(
                    text = syncNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
                )
            }
        }
    }
}

@Composable
private fun VoiceStudioCard(
    voice: StudioGeminiVoiceProfile,
    isSelected: Boolean,
    isLoadingPreview: Boolean,
    isPlayingPreview: Boolean,
    onSelect: () -> Unit,
    onPreviewClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val borderColor by animateColorAsState(
        targetValue = if (isSelected) primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "voice_card_border"
    )
    val containerColor by animateColorAsState(
        targetValue = if (isSelected) {
            primary.copy(alpha = 0.16f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "voice_card_bg"
    )

    Surface(
        onClick = onSelect,
        modifier = modifier
            .fillMaxWidth()
            .testTag("voice_card_${voice.name.lowercase()}"),
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) primary.copy(alpha = 0.24f)
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = voice.name.take(2).uppercase(),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = if (isSelected) primary else MaterialTheme.colorScheme.onSurface
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = voice.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = "${voice.gender.label} · ${voice.styleTag}",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isSelected) primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
                Text(
                    text = voice.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = onPreviewClick,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("voice_preview_${voice.name.lowercase()}")
            ) {
                when {
                    isLoadingPreview -> CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = primary
                    )
                    isPlayingPreview -> Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = "Stop ${voice.name} preview",
                        tint = primary
                    )
                    else -> Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "Preview ${voice.name}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (isSelected) primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    if (isSelected) primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                )
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = "Selected voice",
                            tint = Color.Black,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    Text(
                        text = if (isSelected) "Active" else "Use",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isSelected) Color.Black else MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun ConversationStyleSelectorCard(
    selectedStyle: ConversationStyleMode,
    onSelectStyle: (ConversationStyleMode) -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("voice_studio_conversation_style_card"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "CONVERSATION STYLE",
                        style = MaterialTheme.typography.labelSmall,
                        letterSpacing = 1.4.sp,
                        color = primary
                    )
                    Text(
                        text = "Applies to both voice & text replies — always concise",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ConversationStyleMode.entries.forEach { mode ->
                    val selected = mode == selectedStyle
                    val bg by animateColorAsState(
                        targetValue = if (selected) primary.copy(alpha = 0.20f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                        animationSpec = tween(220, easing = FastOutSlowInEasing),
                        label = "style_bg"
                    )
                    val border by animateColorAsState(
                        targetValue = if (selected) primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.30f),
                        animationSpec = tween(220, easing = FastOutSlowInEasing),
                        label = "style_border"
                    )
                    Surface(
                        onClick = { onSelectStyle(mode) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("conversation_style_${mode.name.lowercase()}"),
                        shape = RoundedCornerShape(16.dp),
                        color = bg,
                        border = BorderStroke(if (selected) 1.4.dp else 1.dp, border)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = mode.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) primary else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Filled.CheckCircle,
                                        contentDescription = "${mode.displayName} selected",
                                        tint = primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            Text(
                                text = mode.tagline,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
