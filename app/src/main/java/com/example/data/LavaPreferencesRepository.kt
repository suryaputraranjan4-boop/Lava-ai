package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.ConversationStyleMode
import com.example.model.LanguageMode
import com.example.model.LavaPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.lavaDataStore: DataStore<Preferences> by preferencesDataStore(name = "lava_prefs")

class LavaPreferencesRepository(private val context: Context) {

    private object Keys {
        val LANGUAGE_MODE = stringPreferencesKey("language_mode")
        val BARGE_IN_SENSITIVITY = floatPreferencesKey("barge_in_sensitivity")
        val CONTINUOUS_LISTENING = booleanPreferencesKey("continuous_listening")
        val CONTINUOUS_SCREEN_OBSERVE = booleanPreferencesKey("continuous_screen_observe")
        val SCREEN_INTERVAL_MS = longPreferencesKey("screen_interval_ms")
        val WAITING_OPERATION_INTERVAL_MS = longPreferencesKey("waiting_operation_interval_ms")
        val VOICE_REPLIES_ENABLED = booleanPreferencesKey("voice_replies_enabled")
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val CUSTOM_GEMINI_API_KEY = stringPreferencesKey("custom_gemini_api_key")
        val SELECTED_VOICE_NAME = stringPreferencesKey("selected_voice_name")
        val CONVERSATION_STYLE = stringPreferencesKey("conversation_style")
        val CONNECTED_GOOGLE_EMAIL = stringPreferencesKey("connected_google_email")
        val CONNECTED_GOOGLE_SERVICES = stringSetPreferencesKey("connected_google_services")
        val GRANTED_STORAGE_TREE_URIS = stringSetPreferencesKey("granted_storage_tree_uris")
    }

    val preferencesFlow: Flow<LavaPreferences> = context.lavaDataStore.data
        .catch { error ->
            if (error is IOException) {
                emit(emptyPreferences())
            } else {
                throw error
            }
        }
        .map { prefs ->
            val languageName = prefs[Keys.LANGUAGE_MODE] ?: LanguageMode.AUTO.name
            val languageMode = LanguageMode.entries.firstOrNull { it.name == languageName } ?: LanguageMode.AUTO
            LavaPreferences(
                languageMode = languageMode,
                bargeInSensitivity = (prefs[Keys.BARGE_IN_SENSITIVITY] ?: 0.60f).coerceIn(0.15f, 0.95f),
                continuousListening = prefs[Keys.CONTINUOUS_LISTENING] ?: true,
                continuousScreenObserve = prefs[Keys.CONTINUOUS_SCREEN_OBSERVE] ?: false,
                screenIntervalMs = (prefs[Keys.SCREEN_INTERVAL_MS] ?: 2000L).coerceIn(1000L, 5000L),
                waitingOperationIntervalMs = (prefs[Keys.WAITING_OPERATION_INTERVAL_MS] ?: DEFAULT_WAITING_INTERVAL_MS)
                    .coerceIn(MIN_WAITING_INTERVAL_MS, MAX_WAITING_INTERVAL_MS),
                voiceRepliesEnabled = prefs[Keys.VOICE_REPLIES_ENABLED] ?: true,
                onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
                customGeminiApiKey = prefs[Keys.CUSTOM_GEMINI_API_KEY].orEmpty(),
                selectedVoiceName = prefs[Keys.SELECTED_VOICE_NAME]?.takeIf { it.isNotBlank() } ?: "Aoede",
                conversationStyle = ConversationStyleMode.fromStored(prefs[Keys.CONVERSATION_STYLE]),
                connectedGoogleEmail = prefs[Keys.CONNECTED_GOOGLE_EMAIL].orEmpty(),
                connectedGoogleServices = prefs[Keys.CONNECTED_GOOGLE_SERVICES].orEmpty(),
                grantedStorageTreeUris = prefs[Keys.GRANTED_STORAGE_TREE_URIS].orEmpty(),
            )
        }

    suspend fun setLanguageMode(mode: LanguageMode) {
        context.lavaDataStore.edit { it[Keys.LANGUAGE_MODE] = mode.name }
    }

    suspend fun setBargeInSensitivity(value: Float) {
        context.lavaDataStore.edit { it[Keys.BARGE_IN_SENSITIVITY] = value.coerceIn(0.15f, 0.95f) }
    }

    suspend fun setContinuousListening(enabled: Boolean) {
        context.lavaDataStore.edit { it[Keys.CONTINUOUS_LISTENING] = enabled }
    }

    suspend fun setContinuousScreenObserve(enabled: Boolean) {
        context.lavaDataStore.edit { it[Keys.CONTINUOUS_SCREEN_OBSERVE] = enabled }
    }

    suspend fun setScreenIntervalMs(intervalMs: Long) {
        context.lavaDataStore.edit { it[Keys.SCREEN_INTERVAL_MS] = intervalMs.coerceIn(1000L, 5000L) }
    }

    suspend fun setWaitingOperationIntervalMs(intervalMs: Long) {
        context.lavaDataStore.edit {
            it[Keys.WAITING_OPERATION_INTERVAL_MS] = intervalMs.coerceIn(MIN_WAITING_INTERVAL_MS, MAX_WAITING_INTERVAL_MS)
        }
    }

    suspend fun setVoiceRepliesEnabled(enabled: Boolean) {
        context.lavaDataStore.edit { it[Keys.VOICE_REPLIES_ENABLED] = enabled }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        context.lavaDataStore.edit { it[Keys.ONBOARDING_COMPLETED] = completed }
    }

    suspend fun setCustomGeminiApiKey(apiKey: String) {
        context.lavaDataStore.edit { it[Keys.CUSTOM_GEMINI_API_KEY] = apiKey.trim() }
    }

    suspend fun setSelectedVoiceName(voiceName: String) {
        val cleaned = voiceName.trim().ifEmpty { "Aoede" }
        context.lavaDataStore.edit { it[Keys.SELECTED_VOICE_NAME] = cleaned }
    }

    suspend fun setConversationStyle(style: ConversationStyleMode) {
        context.lavaDataStore.edit { it[Keys.CONVERSATION_STYLE] = style.name }
    }

    suspend fun updateConnectedGoogleState(email: String?, serviceKeys: Set<String>) {
        context.lavaDataStore.edit { prefs ->
            prefs[Keys.CONNECTED_GOOGLE_EMAIL] = email.orEmpty().trim()
            prefs[Keys.CONNECTED_GOOGLE_SERVICES] = serviceKeys
        }
    }

    suspend fun addGrantedStorageTreeUri(uriString: String) {
        val cleaned = uriString.trim()
        if (cleaned.isEmpty()) return
        context.lavaDataStore.edit { prefs ->
            val current = prefs[Keys.GRANTED_STORAGE_TREE_URIS].orEmpty()
            prefs[Keys.GRANTED_STORAGE_TREE_URIS] = current + cleaned
        }
    }

    suspend fun setGrantedStorageTreeUris(uris: Set<String>) {
        context.lavaDataStore.edit { prefs ->
            prefs[Keys.GRANTED_STORAGE_TREE_URIS] = uris
        }
    }

    companion object {
        const val DEFAULT_WAITING_INTERVAL_MS = 5000L
        const val MIN_WAITING_INTERVAL_MS = 2000L
        const val MAX_WAITING_INTERVAL_MS = 30000L
    }
}
