package com.example.control

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.connectors.GoogleWorkspaceConnector
import com.example.model.GoogleConnectorService
import com.example.notifications.LavaNotificationListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.Locale

data class ContactMatch(
    val displayName: String,
    val phoneNumber: String,
    val email: String = "",
    val source: String = "Device Contacts",
)

data class CommunicationResult(
    val success: Boolean,
    val message: String,
    val requiresManualSendStep: Boolean = false,
    val isAmbiguous: Boolean = false,
    val ambiguousCandidates: List<ContactMatch> = emptyList(),
)

sealed interface ContactResolutionOutcome {
    data class Unique(val contact: ContactMatch) : ContactResolutionOutcome
    data class Ambiguous(val candidates: List<ContactMatch>, val clarificationMessage: String) : ContactResolutionOutcome
    data class NotFound(val reason: String) : ContactResolutionOutcome
}

/**
 * Play-policy-compliant Communication Workflow Controller for Contacts, WhatsApp, SMS, and Calling.
 *
 * - Never requests prohibited CALL_PHONE / SEND_SMS permissions.
 * - Resolves recipients strictly via ContactsContract (when granted) or connected Google Contacts,
 *   and refuses to silently guess when multiple distinct contacts match.
 * - Uses official Android intents: WhatsApp deep links (`api.whatsapp.com/send`), SMS (`ACTION_SENDTO smsto:`),
 *   and Calling (`ACTION_DIAL tel:`), plus NotificationListenerService RemoteInput for verified quick replies.
 */
class CommunicationWorkflowController(
    private val context: Context,
    private val googleConnector: GoogleWorkspaceConnector,
) {

    fun hasContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun lookupContacts(query: String): CommunicationResult = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return@withContext CommunicationResult(false, "Provide a contact name or phone number to search.")
        }
        val matches = findContacts(trimmed)
        if (matches.isEmpty()) {
            val hint = buildString {
                if (!hasContactsPermission()) append(" Grant Contacts permission in Permissions.")
                if (!googleConnector.isServiceConnected(GoogleConnectorService.CONTACTS)) {
                    append(" Or connect Google Contacts in Connectors.")
                }
            }
            return@withContext CommunicationResult(false, "No contact found matching '$trimmed'.$hint")
        }
        val lines = matches.take(8).mapIndexed { idx, c ->
            "${idx + 1}. ${c.displayName} — ${c.phoneNumber} (${c.source})"
        }
        CommunicationResult(true, "Matching contacts:\n${lines.joinToString("\n")}")
    }

    suspend fun prepareWhatsAppMessage(
        recipient: String,
        message: String,
        allowQuickReply: Boolean = true,
    ): CommunicationResult =
        withContext(Dispatchers.IO) {
            val trimmedRecipient = recipient.trim()
            val trimmedMsg = message.trim()
            if (trimmedRecipient.isEmpty()) {
                return@withContext CommunicationResult(false, "Specify a WhatsApp recipient name or phone number.")
            }

            // If there is an active WhatsApp notification from this exact recipient supporting quick reply
            // and auto-send is requested, we can send directly through Android's Notification RemoteInput.
            val listener = LavaNotificationListenerService.activeOrNull()
            if (allowQuickReply && listener != null && trimmedMsg.isNotBlank()) {
                val activeWa = LavaNotificationListenerService.notificationsFlow.value.firstOrNull { notif ->
                    (notif.packageName == "com.whatsapp" || notif.packageName == "com.whatsapp.w4b") &&
                        notif.canReply &&
                        notif.title.contains(trimmedRecipient, ignoreCase = true)
                }
                if (activeWa != null) {
                    val (ok, detail) = listener.sendQuickReply(activeWa.key, null, trimmedMsg)
                    if (ok) {
                        return@withContext CommunicationResult(true, detail, requiresManualSendStep = false)
                    }
                }
            }

            val resolved = resolveSinglePhoneRecipient(trimmedRecipient)
            if (resolved.errorMessage != null) {
                return@withContext CommunicationResult(
                    success = false,
                    message = resolved.errorMessage,
                    isAmbiguous = resolved.isAmbiguous,
                    ambiguousCandidates = resolved.candidates,
                )
            }
            val normalizedDigits = normalizeWhatsAppPhone(
                phone = resolved.phoneNumber,
                defaultCountryCode = detectDefaultCountryCallingCode(),
            )
            val encodedText = URLEncoder.encode(trimmedMsg, "UTF-8")
            val uri = Uri.parse("https://api.whatsapp.com/send?phone=$normalizedDigits&text=$encodedText")
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Prefer installed WhatsApp package directly (never route through Chrome)
                when {
                    isPackageInstalled("com.whatsapp") -> setPackage("com.whatsapp")
                    isPackageInstalled("com.whatsapp.w4b") -> setPackage("com.whatsapp.w4b")
                }
            }
            return@withContext runCatching {
                context.startActivity(intent)
                CommunicationResult(
                    success = true,
                    message = "Opened WhatsApp chat with ${resolved.displayLabel} (${resolved.phoneNumber}) pre-filled with your message. Ready to Send.",
                    requiresManualSendStep = true,
                )
            }.getOrElse { err ->
                CommunicationResult(false, "Unable to open WhatsApp: ${err.message}")
            }
        }

    suspend fun shareMediaToWhatsApp(
        recipient: String,
        mediaUri: Uri,
        mimeType: String = "image/*",
        caption: String = "",
    ): CommunicationResult = withContext(Dispatchers.IO) {
        val trimmedRecipient = recipient.trim()
        if (trimmedRecipient.isEmpty()) {
            return@withContext CommunicationResult(
                success = false,
                message = "Which contact should I share this image with on WhatsApp?",
                isAmbiguous = true,
            )
        }
        val resolved = resolveSinglePhoneRecipient(trimmedRecipient)
        if (resolved.errorMessage != null) {
            return@withContext CommunicationResult(
                success = false,
                message = resolved.errorMessage,
                isAmbiguous = resolved.isAmbiguous,
                ambiguousCandidates = resolved.candidates,
            )
        }
        val normalizedDigits = normalizeWhatsAppPhone(
            phone = resolved.phoneNumber,
            defaultCountryCode = detectDefaultCountryCallingCode(),
        )
        val waPkg = when {
            isPackageInstalled("com.whatsapp") -> "com.whatsapp"
            isPackageInstalled("com.whatsapp.w4b") -> "com.whatsapp.w4b"
            else -> null
        } ?: return@withContext CommunicationResult(false, "WhatsApp is not installed on this device.")

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType.ifBlank { "image/*" }
            putExtra(Intent.EXTRA_STREAM, mediaUri)
            if (caption.isNotBlank()) {
                putExtra(Intent.EXTRA_TEXT, caption.trim())
            }
            if (normalizedDigits.isNotBlank()) {
                putExtra("jid", "$normalizedDigits@s.whatsapp.net")
            }
            setPackage(waPkg)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return@withContext runCatching {
            context.startActivity(intent)
            CommunicationResult(
                success = true,
                message = "Opened WhatsApp to share media with ${resolved.displayLabel} (${resolved.phoneNumber}).",
                requiresManualSendStep = true,
            )
        }.getOrElse { err ->
            CommunicationResult(false, "Unable to share media to WhatsApp: ${err.message}")
        }
    }

    suspend fun prepareSmsMessage(recipient: String, message: String): CommunicationResult =
        withContext(Dispatchers.IO) {
            val trimmedRecipient = recipient.trim()
            if (trimmedRecipient.isEmpty()) {
                return@withContext CommunicationResult(false, "Specify an SMS recipient name or phone number.")
            }
            val resolved = resolveSinglePhoneRecipient(trimmedRecipient)
            if (resolved.errorMessage != null) {
                return@withContext CommunicationResult(
                    success = false,
                    message = resolved.errorMessage,
                    isAmbiguous = resolved.isAmbiguous,
                    ambiguousCandidates = resolved.candidates,
                )
            }
            val smsUri = Uri.parse("smsto:${Uri.encode(resolved.phoneNumber)}")
            val intent = Intent(Intent.ACTION_SENDTO, smsUri).apply {
                putExtra("sms_body", message.trim())
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return@withContext runCatching {
                context.startActivity(intent)
                CommunicationResult(
                    success = true,
                    message = "Opened your SMS app for ${resolved.displayLabel} (${resolved.phoneNumber}) with the message pre-filled. Confirm and tap Send.",
                    requiresManualSendStep = true,
                )
            }.getOrElse { err ->
                CommunicationResult(false, "Unable to open SMS app: ${err.message}")
            }
        }

    suspend fun preparePhoneCall(recipient: String): CommunicationResult =
        withContext(Dispatchers.IO) {
            val trimmedRecipient = recipient.trim()
            if (trimmedRecipient.isEmpty()) {
                return@withContext CommunicationResult(false, "Specify a contact name or phone number to call.")
            }
            val resolved = resolveSinglePhoneRecipient(trimmedRecipient)
            if (resolved.errorMessage != null) {
                return@withContext CommunicationResult(
                    success = false,
                    message = resolved.errorMessage,
                    isAmbiguous = resolved.isAmbiguous,
                    ambiguousCandidates = resolved.candidates,
                )
            }
            val dialUri = Uri.parse("tel:${Uri.encode(resolved.phoneNumber)}")
            val intent = Intent(Intent.ACTION_DIAL, dialUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return@withContext runCatching {
                context.startActivity(intent)
                CommunicationResult(
                    success = true,
                    message = "Opened the Phone dialer with ${resolved.displayLabel} (${resolved.phoneNumber}) ready to call.",
                    requiresManualSendStep = true,
                )
            }.getOrElse { err ->
                CommunicationResult(false, "Unable to open Phone dialer: ${err.message}")
            }
        }

    private data class ResolvedRecipient(
        val displayLabel: String = "",
        val phoneNumber: String = "",
        val errorMessage: String? = null,
        val isAmbiguous: Boolean = false,
        val candidates: List<ContactMatch> = emptyList(),
    )

    private suspend fun resolveSinglePhoneRecipient(input: String): ResolvedRecipient {
        val cleaned = input.trim()
        if (isLikelyPhoneNumber(cleaned)) {
            return ResolvedRecipient(displayLabel = cleaned, phoneNumber = cleaned)
        }
        val matches = findContacts(cleaned)
        if (matches.isEmpty()) {
            val permNote = if (!hasContactsPermission()) {
                " Contacts permission is not granted yet — grant it in Permissions or give the phone number directly."
            } else {
                ""
            }
            return ResolvedRecipient(errorMessage = "Could not find a contact named '$cleaned'.$permNote")
        }
        return when (val outcome = resolveUniqueContactFromCandidates(cleaned, matches)) {
            is ContactResolutionOutcome.Unique -> ResolvedRecipient(
                displayLabel = outcome.contact.displayName,
                phoneNumber = outcome.contact.phoneNumber,
            )
            is ContactResolutionOutcome.Ambiguous -> ResolvedRecipient(
                errorMessage = outcome.clarificationMessage,
                isAmbiguous = true,
                candidates = outcome.candidates,
            )
            is ContactResolutionOutcome.NotFound -> ResolvedRecipient(
                errorMessage = outcome.reason,
            )
        }
    }

    private suspend fun findContacts(query: String): List<ContactMatch> {
        val results = mutableListOf<ContactMatch>()
        if (hasContactsPermission()) {
            runCatching {
                val projection = arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                )
                val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
                val arg = "%$query%"
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    selection,
                    arrayOf(arg, arg),
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
                )?.use { cursor ->
                    while (cursor.moveToNext() && results.size < 15) {
                        val name = cursor.getString(0).orEmpty().trim()
                        val number = cursor.getString(1).orEmpty().trim()
                        if (name.isNotBlank() && number.isNotBlank()) {
                            results.add(ContactMatch(displayName = name, phoneNumber = number, source = "Device Contacts"))
                        }
                    }
                }
            }
        }
        if (results.isEmpty() && googleConnector.isServiceConnected(GoogleConnectorService.CONTACTS)) {
            val googleRes = googleConnector.executeAction(
                serviceName = "contacts",
                action = "search",
                query = query,
            )
            if (googleRes.success) {
                parseGoogleContactsLines(googleRes.message).forEach { results.add(it) }
            }
        }
        return results
    }

    private fun isPackageInstalled(pkg: String): Boolean = runCatching {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    private fun detectDefaultCountryCallingCode(): String {
        val iso = runCatching {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            tm?.networkCountryIso?.takeIf { it.isNotBlank() }
                ?: tm?.simCountryIso?.takeIf { it.isNotBlank() }
        }.getOrNull()
            ?: Locale.getDefault().country
        return countryCallingCodeForIso(iso)
    }

    companion object {
        fun isLikelyPhoneNumber(value: String): Boolean {
            val stripped = value.replace(Regex("[\\s\\-().]"), "")
            return stripped.matches(Regex("^\\+?[0-9]{6,15}$"))
        }

        fun normalizePhoneDigits(phone: String): String = phone.filter { it.isDigit() }

        fun countryCallingCodeForIso(isoCountry: String?): String {
            return when (isoCountry?.trim()?.uppercase(Locale.US)) {
                "IN" -> "91"
                "US", "CA" -> "1"
                "GB", "UK" -> "44"
                "AU" -> "61"
                "AE" -> "971"
                "SA" -> "966"
                "SG" -> "65"
                "NP" -> "977"
                "BD" -> "880"
                "PK" -> "92"
                "DE" -> "49"
                "FR" -> "33"
                "BR" -> "55"
                else -> "91"
            }
        }

        /**
         * Normalizes a saved contact number for WhatsApp's `api.whatsapp.com/send?phone=` deep link:
         * - Preserves numbers that already include a `+` or international country prefix (11–15 digits).
         * - Strips leading trunk `0` on 11-digit local numbers (`09876543210` -> `919876543210`).
         * - Prepends [defaultCountryCode] (e.g. `91`) for 10-digit local numbers so WhatsApp opens
         *   the contact chat directly instead of showing "Phone number isn't on WhatsApp".
         */
        fun normalizeWhatsAppPhone(phone: String, defaultCountryCode: String = "91"): String {
            val trimmed = phone.trim()
            val hasExplicitPlus = trimmed.startsWith("+")
            val digits = trimmed.filter { it.isDigit() }
            if (digits.isEmpty()) return ""
            if (hasExplicitPlus) return digits
            if (digits.startsWith("00") && digits.length > 10) {
                return digits.drop(2)
            }
            if (digits.length == 11 && digits.startsWith("0")) {
                return defaultCountryCode + digits.drop(1)
            }
            if (digits.length == 10) {
                return defaultCountryCode + digits
            }
            return digits
        }

        fun parseGoogleContactsLines(raw: String): List<ContactMatch> {
            val matches = mutableListOf<ContactMatch>()
            raw.lines().forEach { line ->
                val phoneIdx = line.indexOf("Phone:")
                if (phoneIdx >= 0) {
                    val namePart = line.substringAfter(". ", "").substringBefore(" •").trim()
                    val phonePart = line.substring(phoneIdx + 6).substringBefore(" •").trim()
                    if (namePart.isNotBlank() && phonePart.isNotBlank()) {
                        matches.add(ContactMatch(displayName = namePart, phoneNumber = phonePart, source = "Google Contacts"))
                    }
                }
            }
            return matches
        }

        /**
         * Strictly disambiguates contact matches:
         * - Only auto-selects when exactly ONE distinct contact/number matches (or a single exact full-name match).
         * - NEVER silently guesses when multiple distinct contacts match (e.g. "Rahul Sharma" and "Rahul Verma").
         */
        fun resolveUniqueContactFromCandidates(
            query: String,
            matches: List<ContactMatch>,
        ): ContactResolutionOutcome {
            val cleaned = query.trim()
            if (cleaned.isEmpty() || matches.isEmpty()) {
                return ContactResolutionOutcome.NotFound("Could not find a contact named '$cleaned'.")
            }
            val distinctMatches = matches
                .filter { it.phoneNumber.isNotBlank() }
                .distinctBy { "${it.displayName.trim().lowercase(Locale.US)}|${normalizePhoneDigits(it.phoneNumber)}" }
                .distinctBy { normalizePhoneDigits(it.phoneNumber) }

            if (distinctMatches.isEmpty()) {
                return ContactResolutionOutcome.NotFound("Could not find a contact named '$cleaned'.")
            }

            // Exact full-name match only wins unambiguously if all matches share the single exact person.
            val exact = distinctMatches.filter { it.displayName.trim().equals(cleaned, ignoreCase = true) }
            if (exact.size == 1 && distinctMatches.size == 1) {
                return ContactResolutionOutcome.Unique(exact.first())
            }
            if (exact.size > 1) {
                val options = exact.take(6).mapIndexed { idx, c ->
                    "${idx + 1}. ${c.displayName} (${c.phoneNumber})"
                }.joinToString(", ")
                return ContactResolutionOutcome.Ambiguous(
                    candidates = exact.take(6),
                    clarificationMessage = "Multiple contacts are named '$cleaned': $options. Please clarify which contact you want.",
                )
            }

            if (distinctMatches.size == 1) {
                return ContactResolutionOutcome.Unique(distinctMatches.first())
            }

            val firstWordMatches = distinctMatches.filter {
                it.displayName.trim().substringBefore(' ').equals(cleaned, ignoreCase = true)
            }
            val startsWithMatches = distinctMatches.filter {
                it.displayName.trim().startsWith(cleaned, ignoreCase = true)
            }
            val candidatesToAsk = when {
                firstWordMatches.size >= 2 -> firstWordMatches
                startsWithMatches.size >= 2 -> startsWithMatches
                else -> distinctMatches
            }.take(6)

            val options = candidatesToAsk.mapIndexed { idx, c ->
                "${idx + 1}. ${c.displayName} (${c.phoneNumber})"
            }.joinToString(", ")
            return ContactResolutionOutcome.Ambiguous(
                candidates = candidatesToAsk,
                clarificationMessage = "Multiple contacts match '$cleaned': $options. Which one should I select?",
            )
        }
    }
}
