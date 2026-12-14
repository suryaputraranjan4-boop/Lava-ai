package com.example.control

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.example.connectors.GoogleWorkspaceConnector
import com.example.model.GoogleConnectorService
import com.example.notifications.LavaNotificationListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLEncoder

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
)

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

    suspend fun prepareWhatsAppMessage(recipient: String, message: String): CommunicationResult =
        withContext(Dispatchers.IO) {
            val trimmedRecipient = recipient.trim()
            val trimmedMsg = message.trim()
            if (trimmedRecipient.isEmpty()) {
                return@withContext CommunicationResult(false, "Specify a WhatsApp recipient name or phone number.")
            }

            // If there is an active WhatsApp notification from this exact recipient supporting quick reply,
            // we can send directly through Android's official Notification RemoteInput.
            val listener = LavaNotificationListenerService.activeOrNull()
            if (listener != null && trimmedMsg.isNotBlank()) {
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
                return@withContext CommunicationResult(false, resolved.errorMessage)
            }
            val normalizedDigits = normalizeWhatsAppPhone(resolved.phoneNumber)
            val encodedText = URLEncoder.encode(trimmedMsg, "UTF-8")
            val uri = Uri.parse("https://api.whatsapp.com/send?phone=$normalizedDigits&text=$encodedText")
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Prefer installed WhatsApp package if present
                when {
                    isPackageInstalled("com.whatsapp") -> setPackage("com.whatsapp")
                    isPackageInstalled("com.whatsapp.w4b") -> setPackage("com.whatsapp.w4b")
                }
            }
            return@withContext runCatching {
                context.startActivity(intent)
                CommunicationResult(
                    success = true,
                    message = "Opened WhatsApp chat with ${resolved.displayLabel} (${resolved.phoneNumber}) pre-filled with your message. Tap Send or ask me to tap Send on screen.",
                    requiresManualSendStep = true,
                )
            }.getOrElse { err ->
                CommunicationResult(false, "Unable to open WhatsApp: ${err.message}")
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
                return@withContext CommunicationResult(false, resolved.errorMessage)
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
                return@withContext CommunicationResult(false, resolved.errorMessage)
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
    )

    private suspend fun resolveSinglePhoneRecipient(input: String): ResolvedRecipient {
        val cleaned = input.trim()
        // Direct phone number input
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
        // Prefer exact name match when unambiguous
        val exact = matches.filter { it.displayName.equals(cleaned, ignoreCase = true) }
        val uniqueCandidates = (if (exact.isNotEmpty()) exact else matches)
            .distinctBy { normalizePhoneDigits(it.phoneNumber) }

        if (uniqueCandidates.size > 1) {
            val list = uniqueCandidates.take(4).joinToString(", ") { "${it.displayName} (${it.phoneNumber})" }
            return ResolvedRecipient(
                errorMessage = "Multiple contacts match '$cleaned': $list. Ask the user to clarify which contact or phone number to use before proceeding.",
            )
        }
        val chosen = uniqueCandidates.first()
        return ResolvedRecipient(displayLabel = chosen.displayName, phoneNumber = chosen.phoneNumber)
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

    companion object {
        fun isLikelyPhoneNumber(value: String): Boolean {
            val stripped = value.replace(Regex("[\\s\\-().]"), "")
            return stripped.matches(Regex("^\\+?[0-9]{6,15}$"))
        }

        fun normalizePhoneDigits(phone: String): String = phone.filter { it.isDigit() }

        fun normalizeWhatsAppPhone(phone: String): String {
            val digits = phone.filter { it.isDigit() }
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
    }
}
