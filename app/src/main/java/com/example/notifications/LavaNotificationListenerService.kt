package com.example.notifications

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.example.model.ActiveNotificationItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

private const val TAG = "LavaNotifListener"

/**
 * Genuine Android NotificationListenerService for LAVA AI.
 *
 * Reads active notifications (originating app, title, content, actions, quick-reply support),
 * opens notifications, triggers notification actions, and sends RemoteInput quick replies.
 */
class LavaNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
        refreshSnapshot()
        Log.i(TAG, "LavaNotificationListenerService connected.")
    }

    override fun onListenerDisconnected() {
        if (activeInstance === this) {
            activeInstance = null
        }
        Log.i(TAG, "LavaNotificationListenerService disconnected.")
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshSnapshot()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshSnapshot()
    }

    fun refreshSnapshot(): List<ActiveNotificationItem> {
        val current = runCatching { activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
        val pm = packageManager
        val items = current
            .filter { sbn ->
                val n = sbn.notification
                // Skip ongoing silent foreground service banners from our own app.
                !(sbn.packageName == packageName && (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0)
            }
            .sortedByDescending { it.postTime }
            .map { sbn ->
                val extras = sbn.notification.extras
                val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
                val text = bigText.ifBlank {
                    extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                }
                val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
                val appLabel = runCatching {
                    val ai = pm.getApplicationInfo(sbn.packageName, 0)
                    pm.getApplicationLabel(ai).toString()
                }.getOrDefault(sbn.packageName)

                val actions = sbn.notification.actions.orEmpty()
                val actionLabels = actions.mapNotNull { it.title?.toString()?.trim()?.takeIf { t -> t.isNotEmpty() } }
                val canReply = actions.any { !it.remoteInputs.isNullOrEmpty() }

                ActiveNotificationItem(
                    key = sbn.key,
                    packageName = sbn.packageName,
                    appName = appLabel,
                    title = title,
                    text = text,
                    subText = subText,
                    postedAtMs = sbn.postTime,
                    canReply = canReply,
                    actionLabels = actionLabels,
                )
            }
        _notificationsFlow.value = items
        return items
    }

    fun findMatchingNotification(key: String?, appOrQuery: String?): StatusBarNotification? {
        val all = runCatching { activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
        if (!key.isNullOrBlank()) {
            all.firstOrNull { it.key == key }?.let { return it }
        }
        val q = appOrQuery?.trim()?.lowercase(Locale.US).orEmpty()
        if (q.isEmpty()) return all.maxByOrNull { it.postTime }

        val pm = packageManager
        return all
            .sortedByDescending { it.postTime }
            .firstOrNull { sbn ->
                val extras = sbn.notification.extras
                val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.lowercase(Locale.US).orEmpty()
                val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.lowercase(Locale.US).orEmpty()
                val appLabel = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString().lowercase(Locale.US)
                }.getOrDefault(sbn.packageName.lowercase(Locale.US))
                sbn.packageName.lowercase(Locale.US).contains(q) ||
                    appLabel.contains(q) ||
                    title.contains(q) ||
                    text.contains(q)
            }
    }

    fun openNotification(key: String?, appOrQuery: String?): Pair<Boolean, String> {
        val sbn = findMatchingNotification(key, appOrQuery)
            ?: return false to "No matching active notification found."
        val pendingIntent = sbn.notification.contentIntent
            ?: return false to "Notification from ${sbn.packageName} does not have an open action."
        return runCatching {
            pendingIntent.send()
            true to "Opened notification from ${resolveAppLabel(sbn.packageName)}."
        }.getOrElse { err ->
            false to "Failed to open notification: ${err.message}"
        }
    }

    fun triggerNotificationAction(
        key: String?,
        appOrQuery: String?,
        actionLabel: String,
    ): Pair<Boolean, String> {
        val sbn = findMatchingNotification(key, appOrQuery)
            ?: return false to "No matching active notification found."
        val targetAction = sbn.notification.actions.orEmpty().firstOrNull { action ->
            val t = action.title?.toString()?.trim().orEmpty()
            t.equals(actionLabel.trim(), ignoreCase = true) ||
                t.contains(actionLabel.trim(), ignoreCase = true)
        } ?: return false to "Action \"$actionLabel\" is not available on that notification."

        val intent = targetAction.actionIntent
            ?: return false to "Action \"$actionLabel\" cannot be invoked."
        return runCatching {
            intent.send()
            true to "Triggered notification action \"${targetAction.title}\" on ${resolveAppLabel(sbn.packageName)}."
        }.getOrElse { err ->
            false to "Failed to execute notification action: ${err.message}"
        }
    }

    fun sendQuickReply(
        key: String?,
        appOrQuery: String?,
        replyText: String,
    ): Pair<Boolean, String> {
        val message = replyText.trim()
        if (message.isEmpty()) return false to "Reply text cannot be empty."
        val sbn = findMatchingNotification(key, appOrQuery)
            ?: return false to "No matching active notification found to reply to."
        val replyAction = sbn.notification.actions.orEmpty().firstOrNull { !it.remoteInputs.isNullOrEmpty() }
            ?: return false to "Notification from ${resolveAppLabel(sbn.packageName)} does not support direct quick reply."
        val remoteInputs = replyAction.remoteInputs ?: return false to "No RemoteInput found for quick reply."
        val actionIntent = replyAction.actionIntent ?: return false to "Quick reply action intent missing."

        return runCatching {
            val fillInIntent = Intent()
            val bundle = Bundle()
            for (input in remoteInputs) {
                bundle.putCharSequence(input.resultKey, message)
            }
            RemoteInput.addResultsToIntent(remoteInputs, fillInIntent, bundle)
            actionIntent.send(this, 0, fillInIntent)
            val title = sbn.notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            true to "Sent quick reply via ${resolveAppLabel(sbn.packageName)}${if (title.isNotBlank()) " to $title" else ""}."
        }.getOrElse { err ->
            false to "Failed to send quick reply: ${err.message}"
        }
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    companion object {
        @Volatile
        private var activeInstance: LavaNotificationListenerService? = null

        private val _notificationsFlow = MutableStateFlow<List<ActiveNotificationItem>>(emptyList())
        val notificationsFlow: StateFlow<List<ActiveNotificationItem>> = _notificationsFlow.asStateFlow()

        fun activeOrNull(): LavaNotificationListenerService? = activeInstance

        fun isEnabled(context: Context): Boolean {
            val enabledListeners = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ).orEmpty()
            val expected = ComponentName(context, LavaNotificationListenerService::class.java)
            return enabledListeners.split(':').any { entry ->
                val cn = ComponentName.unflattenFromString(entry)
                cn == expected || entry.equals(expected.flattenToShortString(), ignoreCase = true)
            }
        }
    }
}
