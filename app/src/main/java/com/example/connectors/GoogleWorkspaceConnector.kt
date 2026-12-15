package com.example.connectors

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.model.GoogleConnectorService
import com.example.model.GoogleServiceStatus
import android.accounts.Account
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed interface GoogleAuthOutcome {
    data class Connected(val service: GoogleConnectorService, val email: String?) : GoogleAuthOutcome
    data class NeedsUserConsent(val service: GoogleConnectorService, val intentSender: IntentSender) : GoogleAuthOutcome
    data class Failed(val service: GoogleConnectorService, val reason: String) : GoogleAuthOutcome
}

data class GoogleApiResult(
    val success: Boolean,
    val message: String,
    val needsReauth: Boolean = false,
)

/**
 * Real Google OAuth & Workspace REST integration for LAVA AI.
 *
 * Uses Google Play Services [Identity.getAuthorizationClient] for official Android OAuth consent
 * and access tokens (kept strictly in-memory, never logged or written to disk).
 */
class GoogleWorkspaceConnector(
    private val context: Context,
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    // In-memory only access tokens keyed by service key; never persisted or logged.
    private val tokenCache = ConcurrentHashMap<String, String>()
    private val connectedKeys = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var verifiedEmail: String? = null

    @Volatile
    private var lastPhotosPickerSessionId: String? = null

    fun restorePersistedState(email: String?, serviceKeys: Set<String>) {
        if (!email.isNullOrBlank()) {
            verifiedEmail = email.trim()
        }
        connectedKeys.clear()
        serviceKeys.forEach { key ->
            val svc = GoogleConnectorService.fromKey(key)
            if (svc != null && svc.isSupportedForPersonalAccounts) {
                connectedKeys.add(svc.key)
            }
        }
    }

    fun getConnectedEmail(): String? = verifiedEmail

    fun getConnectedServiceKeys(): Set<String> = connectedKeys.toSet()

    fun isServiceConnected(service: GoogleConnectorService): Boolean =
        service.isSupportedForPersonalAccounts && connectedKeys.contains(service.key)

    fun buildConnectedServicesSummary(): String {
        val active = GoogleConnectorService.entries.filter { isServiceConnected(it) }
        if (active.isEmpty()) {
            return "Google Connectors: none connected yet. If the user asks to use Gmail, Drive, Contacts, Calendar, Photos, or Tasks, tell them concisely to connect that service in Hamburger Menu -> Connectors."
        }
        val names = active.joinToString(", ") { it.displayName }
        val emailSuffix = verifiedEmail?.let { " ($it)" }.orEmpty()
        return "Connected Google Connectors$emailSuffix: $names. Note: Google Keep is unavailable for personal Google accounts due to Google's Workspace Enterprise API restriction."
    }

    fun buildStatuses(
        busyService: GoogleConnectorService? = null,
        errorByService: Map<GoogleConnectorService, String> = emptyMap(),
    ): List<GoogleServiceStatus> {
        return GoogleConnectorService.entries.map { service ->
            if (!service.isSupportedForPersonalAccounts) {
                GoogleServiceStatus(
                    service = service,
                    isConnected = false,
                    accountEmail = null,
                    statusDetail = "Workspace Enterprise API only",
                    lastError = service.limitationNote,
                    isBusy = false,
                )
            } else {
                val connected = connectedKeys.contains(service.key)
                val err = errorByService[service]
                GoogleServiceStatus(
                    service = service,
                    isConnected = connected,
                    accountEmail = if (connected) verifiedEmail else null,
                    statusDetail = when {
                        busyService == service -> "Connecting..."
                        connected && !verifiedEmail.isNullOrBlank() -> "Connected as $verifiedEmail"
                        connected -> "Connected"
                        else -> "Not connected"
                    },
                    lastError = err,
                    isBusy = busyService == service,
                )
            }
        }
    }

    /**
     * Initiates real Google OAuth authorization for [service].
     * Never marks a service connected unless Google returns an actual OAuth access token.
     */
    suspend fun requestConnect(service: GoogleConnectorService): GoogleAuthOutcome = withContext(Dispatchers.IO) {
        if (!service.isSupportedForPersonalAccounts) {
            return@withContext GoogleAuthOutcome.Failed(
                service = service,
                reason = service.limitationNote ?: "This Google service API is not available for personal accounts.",
            )
        }
        val scopes = service.scopes.map { Scope(it) }
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(scopes)
        val existingEmail = verifiedEmail?.takeIf { it.isNotBlank() }
        if (existingEmail != null && service != GoogleConnectorService.ACCOUNT) {
            builder.setAccount(Account(existingEmail, "com.google"))
        }
        val request = builder.build()

        val authResult = authorizeWithPlayServices(request)
        authResult.fold(
            onSuccess = { result ->
                val pendingIntent = result.pendingIntent
                if (result.hasResolution() && pendingIntent != null) {
                    GoogleAuthOutcome.NeedsUserConsent(service, pendingIntent.intentSender)
                } else {
                    val token = result.accessToken
                    if (token.isNullOrBlank()) {
                        GoogleAuthOutcome.Failed(
                            service,
                            "Google authorization did not return an access token. Check that Google Play Services is signed in and OAuth consent is approved.",
                        )
                    } else {
                        completeAuthorizedToken(service, token)
                    }
                }
            },
            onFailure = { err ->
                Log.w(TAG, "OAuth authorization failed for ${service.key}: ${err.message}")
                GoogleAuthOutcome.Failed(
                    service,
                    normalizePlayAuthError(err),
                )
            },
        )
    }

    /**
     * Completes an interactive OAuth consent flow returned by [ActivityResultContracts.StartIntentSenderForResult].
     */
    suspend fun handleConsentResult(
        service: GoogleConnectorService,
        resultCode: Int,
        data: Intent?,
    ): GoogleAuthOutcome = withContext(Dispatchers.IO) {
        if (data != null) {
            val extracted = runCatching {
                Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
            }
            if (extracted.isSuccess && resultCode == android.app.Activity.RESULT_OK) {
                val token = extracted.getOrNull()?.accessToken
                return@withContext if (token.isNullOrBlank()) {
                    GoogleAuthOutcome.Failed(
                        service,
                        "Google consent finished without returning an access token.",
                    )
                } else {
                    completeAuthorizedToken(service, token)
                }
            }
            val err = extracted.exceptionOrNull()
            if (err is ApiException) {
                Log.w(TAG, "Google OAuth consent ApiException code=${err.statusCode} for ${service.key}: ${err.message}")
                return@withContext when (err.statusCode) {
                    CommonStatusCodes.CANCELED -> GoogleAuthOutcome.Failed(
                        service,
                        "Google sign-in or permission consent was cancelled.",
                    )
                    CommonStatusCodes.DEVELOPER_ERROR -> GoogleAuthOutcome.Failed(
                        service,
                        "Google OAuth rejected this app's Android signing key (DEVELOPER_ERROR / SHA-1 not registered in Google Cloud Console for package ${context.packageName}).",
                    )
                    else -> GoogleAuthOutcome.Failed(service, normalizePlayAuthError(err))
                }
            }
        }
        if (resultCode != android.app.Activity.RESULT_OK) {
            return@withContext GoogleAuthOutcome.Failed(
                service,
                "Google sign-in could not complete. If you picked your account and it closed immediately, ensure your Google account is added as a Test User and this app's Android SHA-1 is registered in Google Cloud OAuth.",
            )
        }
        return@withContext GoogleAuthOutcome.Failed(
            service,
            "Google sign-in returned empty consent data. Please try connecting again.",
        )
    }

    private suspend fun completeAuthorizedToken(
        service: GoogleConnectorService,
        accessToken: String,
    ): GoogleAuthOutcome {
        // Verify the token against Google's official userinfo endpoint so we only report genuine connections.
        val emailResult = fetchUserEmail(accessToken)
        if (emailResult.isFailure) {
            return GoogleAuthOutcome.Failed(
                service,
                emailResult.exceptionOrNull()?.message
                    ?: "Token could not be verified with Google Account services.",
            )
        }
        val email = emailResult.getOrNull()
        if (!email.isNullOrBlank()) {
            verifiedEmail = email
        }
        tokenCache[service.key] = accessToken
        connectedKeys.add(service.key)
        connectedKeys.add(GoogleConnectorService.ACCOUNT.key)
        return GoogleAuthOutcome.Connected(service, verifiedEmail)
    }

    suspend fun disconnect(service: GoogleConnectorService): GoogleApiResult = withContext(Dispatchers.IO) {
        if (service == GoogleConnectorService.ACCOUNT) {
            val tokensToClear = tokenCache.values.distinct()
            tokenCache.clear()
            connectedKeys.clear()
            verifiedEmail = null
            lastPhotosPickerSessionId = null
            tokensToClear.forEach { token ->
                clearPlayServicesToken(token)
                revokeTokenRemote(token)
            }
            return@withContext GoogleApiResult(true, "Disconnected Google Account and all Google services.")
        }

        val token = tokenCache.remove(service.key)
        connectedKeys.remove(service.key)
        if (service == GoogleConnectorService.PHOTOS) {
            lastPhotosPickerSessionId = null
        }
        if (!token.isNullOrBlank()) {
            clearPlayServicesToken(token)
        }
        GoogleApiResult(true, "Disconnected ${service.displayName}.")
    }

    /**
     * Executes a live REST API operation for Gmail, Drive, Contacts, Calendar, Photos Picker, or Tasks.
     */
    suspend fun executeAction(
        serviceName: String,
        action: String,
        query: String = "",
        targetId: String = "",
        to: String = "",
        subject: String = "",
        body: String = "",
        startIso: String = "",
        endIso: String = "",
    ): GoogleApiResult = withContext(Dispatchers.IO) {
        val service = GoogleConnectorService.fromKey(serviceName)
            ?: return@withContext GoogleApiResult(
                false,
                "Unknown Google service '$serviceName'. Supported: account, gmail, drive, contacts, calendar, photos, tasks.",
            )

        if (!service.isSupportedForPersonalAccounts) {
            return@withContext GoogleApiResult(
                false,
                service.limitationNote ?: "Google Keep API is unavailable for personal Google accounts.",
            )
        }

        // Local CalendarContract fallback if Calendar is requested without Google OAuth connected.
        if (service == GoogleConnectorService.CALENDAR && !isServiceConnected(service)) {
            val localFallback = tryLocalCalendarFallback(action, query, subject, body, startIso, endIso)
            if (localFallback != null) return@withContext localFallback
        }

        if (!isServiceConnected(service)) {
            return@withContext GoogleApiResult(
                false,
                "${service.displayName} is not connected. Open Hamburger Menu -> Connectors and connect ${service.displayName} first.",
                needsReauth = true,
            )
        }

        val token = resolveFreshToken(service)
            ?: return@withContext GoogleApiResult(
                false,
                "${service.displayName} authorization expired or requires user consent. Reconnect ${service.displayName} in Connectors.",
                needsReauth = true,
            )

        val normalizedAction = action.trim().lowercase(Locale.US)
        when (service) {
            GoogleConnectorService.ACCOUNT -> handleAccountAction(token)
            GoogleConnectorService.GMAIL -> handleGmailAction(token, normalizedAction, query, targetId, to, subject, body)
            GoogleConnectorService.DRIVE -> handleDriveAction(token, normalizedAction, query, targetId, subject, body)
            GoogleConnectorService.CONTACTS -> handleContactsAction(token, normalizedAction, query)
            GoogleConnectorService.CALENDAR -> handleCalendarAction(token, normalizedAction, query, subject, body, startIso, endIso)
            GoogleConnectorService.PHOTOS -> handlePhotosPickerAction(token, normalizedAction, targetId)
            GoogleConnectorService.TASKS -> handleTasksAction(token, normalizedAction, query, targetId, subject, body)
            GoogleConnectorService.KEEP -> GoogleApiResult(false, service.limitationNote.orEmpty())
        }
    }

    private suspend fun resolveFreshToken(service: GoogleConnectorService): String? {
        tokenCache[service.key]?.takeIf { it.isNotBlank() }?.let { return it }
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(service.scopes.map { Scope(it) })
            .build()
        val result = authorizeWithPlayServices(request).getOrNull() ?: return null
        if (result.hasResolution()) return null
        val token = result.accessToken?.takeIf { it.isNotBlank() } ?: return null
        tokenCache[service.key] = token
        return token
    }

    private fun handleAccountAction(token: String): GoogleApiResult {
        val resp = authenticatedGet("https://www.googleapis.com/oauth2/v3/userinfo", token, GoogleConnectorService.ACCOUNT)
        if (!resp.success) return resp
        val json = JSONObject(resp.message)
        val name = json.optString("name").ifBlank { "Google User" }
        val email = json.optString("email").ifBlank { verifiedEmail.orEmpty() }
        if (email.isNotBlank()) verifiedEmail = email
        return GoogleApiResult(true, "Connected Google Account: $name ($email).")
    }

    private fun handleGmailAction(
        token: String,
        action: String,
        query: String,
        targetId: String,
        to: String,
        subject: String,
        body: String,
    ): GoogleApiResult {
        return when (action) {
            "list", "search", "inbox" -> {
                val qParam = if (query.isNotBlank()) "&q=${encodeUrl(query)}" else ""
                val listResp = authenticatedGet(
                    "https://gmail.googleapis.com/gmail/v1/users/me/messages?maxResults=8$qParam",
                    token,
                    GoogleConnectorService.GMAIL,
                )
                if (!listResp.success) return listResp
                val msgs = JSONObject(listResp.message).optJSONArray("messages")
                if (msgs == null || msgs.length() == 0) {
                    return GoogleApiResult(true, "No Gmail messages matched${if (query.isNotBlank()) " '$query'" else ""}.")
                }
                val summaries = mutableListOf<String>()
                val count = minOf(msgs.length(), 5)
                for (i in 0 until count) {
                    val id = msgs.optJSONObject(i)?.optString("id").orEmpty()
                    if (id.isBlank()) continue
                    val metaResp = authenticatedGet(
                        "https://gmail.googleapis.com/gmail/v1/users/me/messages/$id?format=metadata&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date",
                        token,
                        GoogleConnectorService.GMAIL,
                    )
                    if (metaResp.success) {
                        val mJson = JSONObject(metaResp.message)
                        val headers = extractGmailHeaders(mJson)
                        val from = headers["from"].orEmpty().ifBlank { "Unknown sender" }
                        val subj = headers["subject"].orEmpty().ifBlank { "(No subject)" }
                        val snippet = mJson.optString("snippet").take(90)
                        summaries.add("${i + 1}. [id=$id] $subj — From: $from | $snippet")
                    }
                }
                GoogleApiResult(true, "Gmail messages:\n${summaries.joinToString("\n")}")
            }

            "read", "get" -> {
                val msgId = targetId.trim()
                if (msgId.isBlank()) {
                    return GoogleApiResult(false, "Provide targetId (Gmail message ID) to read an email.")
                }
                val resp = authenticatedGet(
                    "https://gmail.googleapis.com/gmail/v1/users/me/messages/$msgId?format=full",
                    token,
                    GoogleConnectorService.GMAIL,
                )
                if (!resp.success) return resp
                val mJson = JSONObject(resp.message)
                val headers = extractGmailHeaders(mJson)
                val from = headers["from"].orEmpty()
                val subj = headers["subject"].orEmpty()
                val date = headers["date"].orEmpty()
                val decodedBody = extractGmailBodyText(mJson.optJSONObject("payload"))
                    .ifBlank { mJson.optString("snippet") }
                    .take(1500)
                GoogleApiResult(
                    true,
                    "Email [$msgId]\nFrom: $from\nSubject: $subj\nDate: $date\n\n$decodedBody",
                )
            }

            "draft" -> {
                if (to.isBlank()) return GoogleApiResult(false, "Recipient email ('to') is required to create a draft.")
                val rawMime = buildBase64UrlMime(to = to, subject = subject, body = body)
                val payload = JSONObject().put("message", JSONObject().put("raw", rawMime)).toString()
                val resp = authenticatedPost(
                    "https://gmail.googleapis.com/gmail/v1/users/me/drafts",
                    token,
                    payload,
                    GoogleConnectorService.GMAIL,
                )
                if (!resp.success) return resp
                val draftId = JSONObject(resp.message).optString("id")
                GoogleApiResult(true, "Gmail draft created (id=$draftId) to $to with subject '${subject.ifBlank { "(No subject)" }}'.")
            }

            "send" -> {
                if (to.isBlank()) return GoogleApiResult(false, "Recipient email ('to') is required to send an email.")
                val rawMime = buildBase64UrlMime(to = to, subject = subject, body = body)
                val payload = JSONObject().put("raw", rawMime).toString()
                val resp = authenticatedPost(
                    "https://gmail.googleapis.com/gmail/v1/users/me/messages/send",
                    token,
                    payload,
                    GoogleConnectorService.GMAIL,
                )
                if (!resp.success) return resp
                val sentId = JSONObject(resp.message).optString("id")
                GoogleApiResult(true, "Email sent via Gmail (id=$sentId) to $to.")
            }

            else -> GoogleApiResult(false, "Unsupported Gmail action '$action'. Use list, search, read, draft, or send.")
        }
    }

    private fun handleDriveAction(
        token: String,
        action: String,
        query: String,
        targetId: String,
        title: String,
        content: String,
    ): GoogleApiResult {
        return when (action) {
            "list", "search" -> {
                val escapedQuery = query.replace("'", "\\'")
                val qClause = if (escapedQuery.isNotBlank()) {
                    "trashed = false and name contains '$escapedQuery'"
                } else {
                    "trashed = false"
                }
                val url = "https://www.googleapis.com/drive/v3/files?pageSize=10&orderBy=modifiedTime%20desc" +
                    "&fields=files(id,name,mimeType,modifiedTime,size)&q=${encodeUrl(qClause)}"
                val resp = authenticatedGet(url, token, GoogleConnectorService.DRIVE)
                if (!resp.success) return resp
                val files = JSONObject(resp.message).optJSONArray("files")
                if (files == null || files.length() == 0) {
                    return GoogleApiResult(true, "No Google Drive files found${if (query.isNotBlank()) " matching '$query'" else ""}.")
                }
                val lines = buildList {
                    for (i in 0 until files.length()) {
                        val f = files.optJSONObject(i) ?: continue
                        add("${i + 1}. ${f.optString("name")} [id=${f.optString("id")}, type=${f.optString("mimeType")}]")
                    }
                }
                GoogleApiResult(true, "Google Drive files:\n${lines.joinToString("\n")}")
            }

            "read", "get" -> {
                val fileId = targetId.trim()
                if (fileId.isBlank()) return GoogleApiResult(false, "Provide targetId (Drive file ID) to read a file.")
                val metaResp = authenticatedGet(
                    "https://www.googleapis.com/drive/v3/files/$fileId?fields=id,name,mimeType",
                    token,
                    GoogleConnectorService.DRIVE,
                )
                if (!metaResp.success) return metaResp
                val meta = JSONObject(metaResp.message)
                val name = meta.optString("name")
                val mime = meta.optString("mimeType")
                val downloadUrl = if (mime.startsWith("application/vnd.google-apps.")) {
                    "https://www.googleapis.com/drive/v3/files/$fileId/export?mimeType=${encodeUrl("text/plain")}"
                } else {
                    "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"
                }
                val contentResp = authenticatedGet(downloadUrl, token, GoogleConnectorService.DRIVE)
                if (!contentResp.success) return contentResp
                GoogleApiResult(true, "Drive file '$name' ($mime):\n${contentResp.message.take(2000)}")
            }

            "create" -> {
                val fileName = title.ifBlank { query }.ifBlank { "LavaNote_${System.currentTimeMillis()}.txt" }
                val boundary = "lava_drive_boundary_${System.currentTimeMillis()}"
                val metadata = JSONObject().put("name", fileName).put("mimeType", "text/plain").toString()
                val multipartBody = buildString {
                    append("--$boundary\r\n")
                    append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                    append(metadata)
                    append("\r\n--$boundary\r\n")
                    append("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
                    append(content)
                    append("\r\n--$boundary--")
                }
                val request = Request.Builder()
                    .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name")
                    .header("Authorization", "Bearer $token")
                    .post(multipartBody.toRequestBody("multipart/related; boundary=$boundary".toMediaType()))
                    .build()
                val resp = executeHttp(request, GoogleConnectorService.DRIVE)
                if (!resp.success) return resp
                val created = JSONObject(resp.message)
                GoogleApiResult(true, "Created Drive file '${created.optString("name")}' (id=${created.optString("id")}).")
            }

            else -> GoogleApiResult(false, "Unsupported Drive action '$action'. Use list, search, read, or create.")
        }
    }

    private fun handleContactsAction(
        token: String,
        action: String,
        query: String,
    ): GoogleApiResult {
        val url = if (action == "search" && query.isNotBlank()) {
            "https://people.googleapis.com/v1/people:searchContacts?query=${encodeUrl(query)}&readMask=names,phoneNumbers,emailAddresses&pageSize=10"
        } else {
            "https://people.googleapis.com/v1/people/me/connections?personFields=names,phoneNumbers,emailAddresses&pageSize=15"
        }
        val resp = authenticatedGet(url, token, GoogleConnectorService.CONTACTS)
        if (!resp.success) return resp
        val root = JSONObject(resp.message)
        val entries = mutableListOf<String>()
        val resultsArray = root.optJSONArray("results")
        if (resultsArray != null) {
            for (i in 0 until resultsArray.length()) {
                val person = resultsArray.optJSONObject(i)?.optJSONObject("person") ?: continue
                formatPersonSummary(person)?.let { entries.add("${entries.size + 1}. $it") }
            }
        }
        val connectionsArray = root.optJSONArray("connections")
        if (connectionsArray != null) {
            for (i in 0 until connectionsArray.length()) {
                val person = connectionsArray.optJSONObject(i) ?: continue
                formatPersonSummary(person)?.let { entries.add("${entries.size + 1}. $it") }
            }
        }
        return if (entries.isEmpty()) {
            GoogleApiResult(true, "No Google Contacts found${if (query.isNotBlank()) " for '$query'" else ""}.")
        } else {
            GoogleApiResult(true, "Google Contacts:\n${entries.joinToString("\n")}")
        }
    }

    private fun handleCalendarAction(
        token: String,
        action: String,
        query: String,
        summary: String,
        description: String,
        startIso: String,
        endIso: String,
    ): GoogleApiResult {
        return when (action) {
            "list", "upcoming", "search" -> {
                val nowIso = formatIsoUtc(System.currentTimeMillis())
                val qPart = if (query.isNotBlank()) "&q=${encodeUrl(query)}" else ""
                val url = "https://www.googleapis.com/calendar/v3/calendars/primary/events" +
                    "?timeMin=${encodeUrl(nowIso)}&singleEvents=true&orderBy=startTime&maxResults=10$qPart"
                val resp = authenticatedGet(url, token, GoogleConnectorService.CALENDAR)
                if (!resp.success) return resp
                val items = JSONObject(resp.message).optJSONArray("items")
                if (items == null || items.length() == 0) {
                    return GoogleApiResult(true, "No upcoming Google Calendar events found.")
                }
                val lines = buildList {
                    for (i in 0 until items.length()) {
                        val ev = items.optJSONObject(i) ?: continue
                        val title = ev.optString("summary").ifBlank { "(Untitled event)" }
                        val startObj = ev.optJSONObject("start")
                        val whenStr = startObj?.optString("dateTime").orEmpty()
                            .ifBlank { startObj?.optString("date").orEmpty() }
                        add("${i + 1}. $title — $whenStr")
                    }
                }
                GoogleApiResult(true, "Upcoming Google Calendar events:\n${lines.joinToString("\n")}")
            }

            "create", "add" -> {
                val title = summary.ifBlank { query }.ifBlank { "Lava Scheduled Event" }
                val startVal = startIso.ifBlank { formatIsoUtc(System.currentTimeMillis() + 3_600_000L) }
                val endVal = endIso.ifBlank { formatIsoUtc(System.currentTimeMillis() + 7_200_000L) }
                val payload = JSONObject().apply {
                    put("summary", title)
                    if (description.isNotBlank()) put("description", description)
                    put("start", JSONObject().put("dateTime", startVal))
                    put("end", JSONObject().put("dateTime", endVal))
                }.toString()
                val resp = authenticatedPost(
                    "https://www.googleapis.com/calendar/v3/calendars/primary/events",
                    token,
                    payload,
                    GoogleConnectorService.CALENDAR,
                )
                if (!resp.success) return resp
                val created = JSONObject(resp.message)
                GoogleApiResult(true, "Created Google Calendar event '${created.optString("summary")}' starting $startVal.")
            }

            else -> GoogleApiResult(false, "Unsupported Calendar action '$action'. Use list or create.")
        }
    }

    private fun handlePhotosPickerAction(
        token: String,
        action: String,
        sessionIdArg: String,
    ): GoogleApiResult {
        return when (action) {
            "open_picker", "pick", "create_session", "search", "list" -> {
                if (action == "list" && (sessionIdArg.isNotBlank() || !lastPhotosPickerSessionId.isNullOrBlank())) {
                    val sid = sessionIdArg.ifBlank { lastPhotosPickerSessionId.orEmpty() }
                    return listPhotosPickerItems(token, sid)
                }
                val resp = authenticatedPost(
                    "https://photospicker.googleapis.com/v1/sessions",
                    token,
                    "{}",
                    GoogleConnectorService.PHOTOS,
                )
                if (!resp.success) return resp
                val json = JSONObject(resp.message)
                val sessionId = json.optString("id")
                val pickerUri = json.optString("pickerUri")
                if (sessionId.isNotBlank()) {
                    lastPhotosPickerSessionId = sessionId
                }
                if (pickerUri.isNotBlank()) {
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(pickerUri)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    }
                }
                GoogleApiResult(
                    true,
                    "Opened Google Photos Picker session (id=$sessionId). Select photos in Google Photos, then ask me to list picked items.",
                )
            }

            "list_items", "items" -> {
                val sid = sessionIdArg.ifBlank { lastPhotosPickerSessionId.orEmpty() }
                if (sid.isBlank()) {
                    return GoogleApiResult(false, "No active Google Photos Picker session. Start a picker session first.")
                }
                listPhotosPickerItems(token, sid)
            }

            else -> GoogleApiResult(false, "Unsupported Photos action '$action'. Use open_picker or list_items.")
        }
    }

    private fun listPhotosPickerItems(token: String, sessionId: String): GoogleApiResult {
        val resp = authenticatedGet(
            "https://photospicker.googleapis.com/v1/mediaItems?sessionId=${encodeUrl(sessionId)}&pageSize=15",
            token,
            GoogleConnectorService.PHOTOS,
        )
        if (!resp.success) return resp
        val items = JSONObject(resp.message).optJSONArray("mediaItems")
        if (items == null || items.length() == 0) {
            return GoogleApiResult(true, "No photos have been selected in picker session $sessionId yet.")
        }
        val lines = buildList {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val mediaFile = item.optJSONObject("mediaFile")
                val filename = mediaFile?.optString("filename").orEmpty().ifBlank { item.optString("id") }
                val mime = mediaFile?.optString("mimeType").orEmpty()
                add("${i + 1}. $filename ($mime)")
            }
        }
        return GoogleApiResult(true, "Selected Google Photos items:\n${lines.joinToString("\n")}")
    }

    private fun handleTasksAction(
        token: String,
        action: String,
        query: String,
        targetId: String,
        title: String,
        notes: String,
    ): GoogleApiResult {
        return when (action) {
            "list", "search" -> {
                val resp = authenticatedGet(
                    "https://tasks.googleapis.com/tasks/v1/lists/@default/tasks?showCompleted=false&maxResults=15",
                    token,
                    GoogleConnectorService.TASKS,
                )
                if (!resp.success) return resp
                val items = JSONObject(resp.message).optJSONArray("items")
                if (items == null || items.length() == 0) {
                    return GoogleApiResult(true, "Your Google Tasks list has no open tasks.")
                }
                val filtered = buildList {
                    for (i in 0 until items.length()) {
                        val t = items.optJSONObject(i) ?: continue
                        val taskTitle = t.optString("title")
                        if (query.isBlank() || taskTitle.contains(query, ignoreCase = true)) {
                            add("${size + 1}. $taskTitle [id=${t.optString("id")}]")
                        }
                    }
                }
                if (filtered.isEmpty()) {
                    GoogleApiResult(true, "No open Google Tasks matched '$query'.")
                } else {
                    GoogleApiResult(true, "Google Tasks:\n${filtered.joinToString("\n")}")
                }
            }

            "create", "add" -> {
                val taskTitle = title.ifBlank { query }
                if (taskTitle.isBlank()) return GoogleApiResult(false, "Provide a task title to add to Google Tasks.")
                val payload = JSONObject().apply {
                    put("title", taskTitle)
                    if (notes.isNotBlank()) put("notes", notes)
                }.toString()
                val resp = authenticatedPost(
                    "https://tasks.googleapis.com/tasks/v1/lists/@default/tasks",
                    token,
                    payload,
                    GoogleConnectorService.TASKS,
                )
                if (!resp.success) return resp
                val created = JSONObject(resp.message)
                GoogleApiResult(true, "Added Google Task '${created.optString("title")}' (id=${created.optString("id")}).")
            }

            "complete" -> {
                val taskId = targetId.trim()
                if (taskId.isBlank()) return GoogleApiResult(false, "Provide targetId (task ID) to complete a Google Task.")
                val payload = JSONObject().put("status", "completed").toString()
                val request = Request.Builder()
                    .url("https://tasks.googleapis.com/tasks/v1/lists/@default/tasks/$taskId")
                    .header("Authorization", "Bearer $token")
                    .patch(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                val resp = executeHttp(request, GoogleConnectorService.TASKS)
                if (!resp.success) return resp
                GoogleApiResult(true, "Marked Google Task $taskId as completed.")
            }

            else -> GoogleApiResult(false, "Unsupported Google Tasks action '$action'. Use list, create, or complete.")
        }
    }

    private fun tryLocalCalendarFallback(
        action: String,
        query: String,
        summary: String,
        description: String,
        startIso: String,
        endIso: String,
    ): GoogleApiResult? {
        val hasRead = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
        val hasWrite = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
        val normalized = action.trim().lowercase(Locale.US)
        if ((normalized == "list" || normalized == "upcoming" || normalized == "search") && hasRead) {
            return runCatching {
                val now = System.currentTimeMillis()
                val projection = arrayOf(
                    CalendarContract.Events.TITLE,
                    CalendarContract.Events.DTSTART,
                )
                val selection = "${CalendarContract.Events.DTSTART} >= ?"
                val selectionArgs = arrayOf(now.toString())
                val events = mutableListOf<String>()
                context.contentResolver.query(
                    CalendarContract.Events.CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    "${CalendarContract.Events.DTSTART} ASC",
                )?.use { cursor ->
                    while (cursor.moveToNext() && events.size < 10) {
                        val title = cursor.getString(0).orEmpty().ifBlank { "(Untitled)" }
                        val dtStart = cursor.getLong(1)
                        if (query.isBlank() || title.contains(query, ignoreCase = true)) {
                            events.add("${events.size + 1}. $title — ${formatIsoUtc(dtStart)}")
                        }
                    }
                }
                if (events.isEmpty()) {
                    GoogleApiResult(true, "No upcoming events found on device Calendar.")
                } else {
                    GoogleApiResult(true, "Device Calendar events:\n${events.joinToString("\n")}")
                }
            }.getOrNull()
        }
        if ((normalized == "create" || normalized == "add") && hasWrite && hasRead) {
            return runCatching {
                val calId = findPrimaryLocalCalendarId() ?: return@runCatching null
                val startMs = parseIsoToMillis(startIso) ?: (System.currentTimeMillis() + 3_600_000L)
                val endMs = parseIsoToMillis(endIso) ?: (startMs + 3_600_000L)
                val values = ContentValues().apply {
                    put(CalendarContract.Events.CALENDAR_ID, calId)
                    put(CalendarContract.Events.TITLE, summary.ifBlank { query }.ifBlank { "Lava Event" })
                    put(CalendarContract.Events.DESCRIPTION, description)
                    put(CalendarContract.Events.DTSTART, startMs)
                    put(CalendarContract.Events.DTEND, endMs)
                    put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                }
                val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
                if (uri != null) {
                    GoogleApiResult(true, "Created event '${values.getAsString(CalendarContract.Events.TITLE)}' in device Calendar.")
                } else {
                    null
                }
            }.getOrNull()
        }
        return null
    }

    private fun findPrimaryLocalCalendarId(): Long? {
        val projection = arrayOf(CalendarContract.Calendars._ID)
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${CalendarContract.Calendars.VISIBLE} = 1",
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getLong(0)
        }
        return null
    }

    private fun fetchUserEmail(accessToken: String): Result<String?> = runCatching {
        val request = Request.Builder()
            .url("https://www.googleapis.com/oauth2/v3/userinfo")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Google userinfo verification failed (HTTP ${response.code}).")
            }
            JSONObject(raw).optString("email").takeIf { it.isNotBlank() }
        }
    }

    private fun authenticatedGet(
        url: String,
        token: String,
        service: GoogleConnectorService,
    ): GoogleApiResult {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return executeHttp(request, service)
    }

    private fun authenticatedPost(
        url: String,
        token: String,
        jsonBody: String,
        service: GoogleConnectorService,
    ): GoogleApiResult {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return executeHttp(request, service)
    }

    private fun executeHttp(
        request: Request,
        service: GoogleConnectorService,
    ): GoogleApiResult {
        return runCatching {
            httpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (response.code == 401 || response.code == 403) {
                    tokenCache.remove(service.key)
                    if (response.code == 401) {
                        connectedKeys.remove(service.key)
                    }
                    val apiMsg = extractGoogleApiError(raw)
                    return@use GoogleApiResult(
                        success = false,
                        message = "${service.displayName} authorization error (HTTP ${response.code}): $apiMsg. Reconnect in Connectors.",
                        needsReauth = true,
                    )
                }
                if (!response.isSuccessful) {
                    val apiMsg = extractGoogleApiError(raw)
                    return@use GoogleApiResult(
                        success = false,
                        message = "${service.displayName} API error (HTTP ${response.code}): $apiMsg",
                    )
                }
                GoogleApiResult(true, raw)
            }
        }.getOrElse { err ->
            GoogleApiResult(false, "${service.displayName} network error: ${err.message ?: "Request failed"}")
        }
    }

    private suspend fun authorizeWithPlayServices(
        request: AuthorizationRequest,
    ): Result<com.google.android.gms.auth.api.identity.AuthorizationResult> =
        suspendCancellableCoroutine { cont ->
            Identity.getAuthorizationClient(context)
                .authorize(request)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(Result.success(result))
                }
                .addOnFailureListener { error ->
                    if (cont.isActive) cont.resume(Result.failure(error))
                }
        }

    private suspend fun clearPlayServicesToken(token: String) {
        withContext(Dispatchers.IO) {
            runCatching {
                GoogleAuthUtil.clearToken(context, token)
            }
        }
    }

    private fun revokeTokenRemote(token: String) {
        runCatching {
            val req = Request.Builder()
                .url("https://oauth2.googleapis.com/revoke")
                .post("token=${encodeUrl(token)}".toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .build()
            httpClient.newCall(req).execute().close()
        }
    }

    private fun normalizePlayAuthError(err: Throwable): String {
        val raw = err.message.orEmpty()
        return when {
            raw.contains("DEVELOPER_ERROR", ignoreCase = true) || raw.contains("10:") ->
                "Google OAuth configuration error (SHA-1/OAuth client mismatch in Google Cloud Console for this signing key)."
            raw.contains("NETWORK_ERROR", ignoreCase = true) ->
                "Network error contacting Google OAuth. Check internet connectivity."
            raw.contains("SIGN_IN_REQUIRED", ignoreCase = true) ->
                "No Google account is signed in on this Android device. Sign in to Google in Android Settings first."
            raw.isNotBlank() -> raw
            else -> "Google authorization failed."
        }
    }

    companion object {
        private const val TAG = "GoogleWorkspaceConn"

        fun extractGoogleApiError(rawBody: String): String {
            if (rawBody.isBlank()) return "Empty error response"
            return runCatching {
                val err = JSONObject(rawBody).optJSONObject("error")
                val msg = err?.optString("message").orEmpty()
                if (msg.isNotBlank()) msg else rawBody.take(200)
            }.getOrDefault(rawBody.take(200))
        }

        fun buildBase64UrlMime(to: String, subject: String, body: String): String {
            val cleanTo = to.replace("\r", "").replace("\n", "").trim()
            val cleanSubject = subject.replace("\r", "").replace("\n", "").trim()
            val mime = "To: $cleanTo\r\n" +
                "Subject: $cleanSubject\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n\r\n" +
                body
            return Base64.encodeToString(
                mime.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            )
        }

        private fun encodeUrl(value: String): String = URLEncoder.encode(value, "UTF-8")

        private fun extractGmailHeaders(msgJson: JSONObject): Map<String, String> {
            val map = mutableMapOf<String, String>()
            val headers = msgJson.optJSONObject("payload")?.optJSONArray("headers") ?: return map
            for (i in 0 until headers.length()) {
                val h = headers.optJSONObject(i) ?: continue
                val name = h.optString("name").lowercase(Locale.US)
                val value = h.optString("value")
                if (name.isNotBlank()) map[name] = value
            }
            return map
        }

        private fun extractGmailBodyText(payload: JSONObject?): String {
            if (payload == null) return ""
            val bodyData = payload.optJSONObject("body")?.optString("data").orEmpty()
            if (bodyData.isNotBlank() && payload.optString("mimeType").startsWith("text/plain")) {
                return decodeBase64Url(bodyData)
            }
            val parts = payload.optJSONArray("parts") ?: return if (bodyData.isNotBlank()) decodeBase64Url(bodyData) else ""
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val text = extractGmailBodyText(part)
                if (text.isNotBlank()) return text
            }
            return ""
        }

        private fun decodeBase64Url(encoded: String): String = runCatching {
            val bytes = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)
            String(bytes, Charsets.UTF_8)
        }.getOrDefault("")

        private fun formatPersonSummary(person: JSONObject): String? {
            val name = person.optJSONArray("names")?.optJSONObject(0)?.optString("displayName").orEmpty()
            val phone = person.optJSONArray("phoneNumbers")?.optJSONObject(0)?.optString("value").orEmpty()
            val email = person.optJSONArray("emailAddresses")?.optJSONObject(0)?.optString("value").orEmpty()
            if (name.isBlank() && phone.isBlank() && email.isBlank()) return null
            return buildString {
                append(name.ifBlank { "Unnamed" })
                if (phone.isNotBlank()) append(" • Phone: $phone")
                if (email.isNotBlank()) append(" • Email: $email")
            }
        }

        private fun formatIsoUtc(millis: Long): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(Date(millis))
        }

        private fun parseIsoToMillis(iso: String): Long? {
            if (iso.isBlank()) return null
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd HH:mm",
            )
            for (pattern in patterns) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).parse(iso)?.time
                }.getOrNull()
                if (parsed != null) return parsed
            }
            return null
        }
    }
}
