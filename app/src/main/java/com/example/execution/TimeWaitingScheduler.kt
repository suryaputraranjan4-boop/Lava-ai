package com.example.execution

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.LavaMemoryStore
import com.example.service.LavaSessionController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

enum class TimeWaitMode {
    RELATIVE_DURATION,
    ABSOLUTE_CLOCK_TIME,
}

enum class ScheduleAccuracy {
    EXACT_ALARM,
    INEXACT_BATTERY_POLICY,
    ACTIVE_CLOCK_WAIT,
}

enum class ScheduledTaskStatus {
    PENDING,
    TRIGGERED,
    CANCELLED,
    FAILED,
}

/**
 * Result of parsing a natural-language relative or absolute time instruction.
 * Pure Kotlin (timezone + clock injectable) for deterministic unit testing.
 */
data class ParsedTimeDirective(
    val mode: TimeWaitMode,
    val durationMs: Long = 0L,
    val targetEpochMs: Long = 0L,
    val hour24: Int? = null,
    val minute: Int? = null,
    val displayTimeLabel: String = "",
    val isReminderOnly: Boolean = false,
    val reminderMessage: String = "",
    val followUpCommand: String = "",
    val rolledToNextDay: Boolean = false,
    val alreadyPassedToday: Boolean = false,
    val isAmbiguousAmPm: Boolean = false,
)

/**
 * Durable record representing a scheduled time-based waiting task or reminder.
 * Stored inside [LavaMemoryStore] (`SCHEDULED_TIME_TASK`) so pending timers survive app restarts.
 */
data class ScheduledTimeTask(
    val id: String,
    val originalCommand: String,
    val label: String,
    val mode: TimeWaitMode,
    val targetEpochMs: Long,
    val createdAtMs: Long,
    val durationMs: Long = 0L,
    val isReminderOnly: Boolean = true,
    val reminderMessage: String = "",
    val followUpTaskJson: String = "",
    val status: ScheduledTaskStatus = ScheduledTaskStatus.PENDING,
    val triggeredAtMs: Long = 0L,
    val accuracy: ScheduleAccuracy = ScheduleAccuracy.ACTIVE_CLOCK_WAIT,
) {
    fun remainingMs(nowMs: Long = System.currentTimeMillis()): Long = max(0L, targetEpochMs - nowMs)

    fun toJson(): String {
        return JSONObject()
            .put("id", id)
            .put("originalCommand", originalCommand)
            .put("label", label)
            .put("mode", mode.name)
            .put("targetEpochMs", targetEpochMs)
            .put("createdAtMs", createdAtMs)
            .put("durationMs", durationMs)
            .put("isReminderOnly", isReminderOnly)
            .put("reminderMessage", reminderMessage)
            .put("followUpTaskJson", followUpTaskJson)
            .put("status", status.name)
            .put("triggeredAtMs", triggeredAtMs)
            .put("accuracy", accuracy.name)
            .toString()
    }

    companion object {
        fun fromJson(raw: String): ScheduledTimeTask? {
            return runCatching {
                val obj = JSONObject(raw)
                val id = obj.optString("id", "").trim()
                if (id.isEmpty()) return null
                ScheduledTimeTask(
                    id = id,
                    originalCommand = obj.optString("originalCommand", ""),
                    label = obj.optString("label", "Scheduled task"),
                    mode = runCatching { TimeWaitMode.valueOf(obj.optString("mode", TimeWaitMode.RELATIVE_DURATION.name)) }
                        .getOrDefault(TimeWaitMode.RELATIVE_DURATION),
                    targetEpochMs = obj.optLong("targetEpochMs", 0L),
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                    durationMs = obj.optLong("durationMs", 0L),
                    isReminderOnly = obj.optBoolean("isReminderOnly", true),
                    reminderMessage = obj.optString("reminderMessage", ""),
                    followUpTaskJson = obj.optString("followUpTaskJson", ""),
                    status = runCatching { ScheduledTaskStatus.valueOf(obj.optString("status", ScheduledTaskStatus.PENDING.name)) }
                        .getOrDefault(ScheduledTaskStatus.PENDING),
                    triggeredAtMs = obj.optLong("triggeredAtMs", 0L),
                    accuracy = runCatching { ScheduleAccuracy.valueOf(obj.optString("accuracy", ScheduleAccuracy.ACTIVE_CLOCK_WAIT.name)) }
                        .getOrDefault(ScheduleAccuracy.ACTIVE_CLOCK_WAIT),
                )
            }.getOrNull()
        }
    }
}

/**
 * Pure-Kotlin natural-language parser for:
 * - Relative durations ("wait 1 minute", "tell me after 2 minutes", "remind me after 30 seconds",
 *   "after two minutes, open YouTube...", "tell me after another one minute", "2 minute baad batao")
 * - Absolute clock times ("tell me when it is 3:15 PM", "notify me at 6:30 AM", "remind me at 8 PM",
 *   "wait until 3:15 PM before sending...", "tell me when the clock reaches 3:15", "at 15:30")
 *
 * Uses local system [TimeZone] and [nowMs] directly — never opens the Clock app.
 */
object NaturalTimeParser {

    private val wordNumbers = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "ek" to 1,
        "two" to 2, "do" to 2,
        "three" to 3, "teen" to 3,
        "four" to 4, "char" to 4, "chaar" to 4,
        "five" to 5, "paanch" to 5, "panch" to 5,
        "six" to 6, "chhe" to 6,
        "seven" to 7, "saat" to 7,
        "eight" to 8, "aath" to 8,
        "nine" to 9, "nau" to 9,
        "ten" to 10, "das" to 10,
        "eleven" to 11, "twelve" to 12, "fifteen" to 15, "pandra" to 15, "pandrah" to 15,
        "twenty" to 20, "bees" to 20, "twenty-five" to 25, "twenty five" to 25,
        "thirty" to 30, "tees" to 30, "forty" to 40, "forty-five" to 45, "forty five" to 45,
        "fifty" to 50, "sixty" to 60,
    )

    private val numberTokenPattern =
        """(?:\d+|twenty[\s-]five|forty[\s-]five|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|twenty|thirty|forty|fifty|sixty|ek|do|teen|chaar|char|paanch|panch|chhe|saat|aath|nau|das|pandrah|pandra|bees|tees|an|a)"""

    private val unitPattern = """(?:seconds?|secs?|sec|s|minutes?|mins?|min|hours?|hrs?|hr|ghante|ghanta)"""

    private val relativeDurationRegex = Regex(
        """\b(?:(?:after|in|for|wait(?:\s+for)?)\s+(?:another\s+)?)?($numberTokenPattern)\s+($unitPattern)(?:\s+(?:and\s+)?($numberTokenPattern)\s+($unitPattern))?\b""",
        RegexOption.IGNORE_CASE,
    )

    private val halfHourRegex = Regex(
        """\b(?:half\s+an\s+hour|aadha\s+ghanta|30\s+min)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Matches: "3:15 PM", "6:30 AM", "8 PM", "4:00 PM", "15:30", "3:15", "3:15 baje"
    private val clockTimeRegex = Regex(
        """\b(?:at|by|until|till|reaches?|becomes?|is|hits?)\s+(\d{1,2})(?::(\d{2}))?\s*(a\.?m\.?|p\.?m\.?|baje)?\b""",
        RegexOption.IGNORE_CASE,
    )

    private val standaloneClockWithMeridiemRegex = Regex(
        """\b(\d{1,2})(?::(\d{2}))?\s*(a\.?m\.?|p\.?m\.?)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Matches Hindi/Hinglish word-number clock times:
    // "Teen baje pandrah minute par remind karna", "saat baje", "3 baje 15 minute", "shaam teen baje"
    private val hindiClockTimeRegex = Regex(
        """\b(?:(subah|morning|shaam|sham|evening|raat|night|dopahar|afternoon)\s+)?($numberTokenPattern)\s+baje(?:\s+($numberTokenPattern)\s+(?:minutes?|mins?|min|minat))?\b""",
        RegexOption.IGNORE_CASE,
    )

    private val reminderLeadRegex = Regex(
        """\b(?:tell\s+me|remind\s+me|remind\s+kar(?:na|o|do|dena)?|notify\s+me|alert\s+me|inform\s+me|let\s+me\s+know|ping\s+me|batao|batana|bata\s+do|bata\s+dena|yaad\s+dila\s+dena|yaad\s+dilao|yaad\s+dilana)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun parseNumberToken(token: String): Int? {
        val clean = token.trim().lowercase(Locale.US)
        clean.toIntOrNull()?.let { return it }
        return wordNumbers[clean]
    }

    fun unitToMillis(unit: String): Long {
        val u = unit.trim().lowercase(Locale.US)
        return when {
            u.startsWith("sec") || u == "s" -> 1_000L
            u.startsWith("min") -> 60_000L
            u.startsWith("h") || u.startsWith("ghant") -> 3_600_000L
            else -> 0L
        }
    }

    /**
     * Parses relative duration anywhere in [text] (only when time-waiting context is present,
     * so normal media descriptions like "a 30-second promotional video" are NEVER misparsed as a timer).
     */
    fun parseRelativeDurationMs(text: String): Long? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val lower = clean.lowercase(Locale.US)

        // Exclude duration adjectives inside media descriptions like "30-second promotional video"
        val strippedMediaAdjectives = clean.replace(
            Regex("""\b\d+[\s-](?:second|sec|minute|min|hour)\s+(?:promotional|promo|short|long|music|intro|demo)?\s*(?:video|clip|reel|audio|song|track|movie|ad)\b""", RegexOption.IGNORE_CASE),
            " ",
        )

        val hasTimeWaitCue = Regex(
            """\b(?:wait(?:\s+for)?|after(?:\s+another)?|in\s+$numberTokenPattern\s+$unitPattern|remind\s+me|tell\s+me|notify\s+me|alert\s+me|inform\s+me|timer|ruk\s*ke|baad|delay)\b""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(strippedMediaAdjectives)
        if (!hasTimeWaitCue) return null

        if (halfHourRegex.containsMatchIn(strippedMediaAdjectives) &&
            (lower.contains("wait") || lower.contains("after") || lower.contains("remind") || lower.contains("tell me") || lower.contains("notify"))
        ) {
            return 30 * 60_000L
        }

        // Prefer matches explicitly preceded by wait/after/in/for/another
        val explicitTriggerRegex = Regex(
            """\b(?:wait(?:\s+for)?|after(?:\s+another)?|in|for)\s+($numberTokenPattern)\s+($unitPattern)(?:\s+(?:and\s+)?($numberTokenPattern)\s+($unitPattern))?\b""",
            RegexOption.IGNORE_CASE,
        )
        val hindiPostRegex = Regex(
            """\b($numberTokenPattern)\s+($unitPattern)\s+(?:baad|ruk\s*ke|ke\s+baad)\b""",
            RegexOption.IGNORE_CASE,
        )
        val match = explicitTriggerRegex.find(strippedMediaAdjectives)
            ?: hindiPostRegex.find(strippedMediaAdjectives)
            ?: relativeDurationRegex.find(strippedMediaAdjectives)
            ?: return null

        val v1 = parseNumberToken(match.groupValues[1]) ?: return null
        val u1 = unitToMillis(match.groupValues[2])
        if (v1 <= 0 || u1 <= 0L) return null
        var totalMs = v1.toLong() * u1

        if (match.groupValues.size >= 5 && match.groupValues[3].isNotBlank() && match.groupValues[4].isNotBlank()) {
            val v2 = parseNumberToken(match.groupValues[3]) ?: 0
            val u2 = unitToMillis(match.groupValues[4])
            if (v2 > 0 && u2 > 0L) {
                totalMs += v2.toLong() * u2
            }
        }
        return totalMs.takeIf { it > 0L }
    }

    /**
     * Parses absolute clock times ("3:15 PM", "6:30 AM", "8 PM", "4:00 PM", "3:15", "15:30")
     * using [nowMs] and [timeZone] without polling or opening the Clock app.
     */
    fun parseAbsoluteTime(
        text: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
        allowRollToNextDay: Boolean = true,
    ): ParsedTimeDirective? {
        val clean = text.trim()
        if (clean.isEmpty()) return null

        val stdMatch = clockTimeRegex.find(clean) ?: standaloneClockWithMeridiemRegex.find(clean)
        val hindiMatch = if (stdMatch == null) hindiClockTimeRegex.find(clean) else null
        if (stdMatch == null && hindiMatch == null) return null

        val matchedFullClause: String
        val rawHour: Int
        val rawMinute: Int
        val meridiemRaw: String

        if (stdMatch != null) {
            matchedFullClause = stdMatch.value
            rawHour = stdMatch.groupValues[1].toIntOrNull() ?: return null
            rawMinute = stdMatch.groupValues[2].takeIf { it.isNotBlank() }?.toIntOrNull() ?: 0
            meridiemRaw = stdMatch.groupValues[3].trim().lowercase(Locale.US).replace(".", "")
            // Guard against plain integers without colon AND without AM/PM (e.g. "at 3 files")
            if (stdMatch.groupValues[2].isBlank() && meridiemRaw.isBlank()) return null
        } else {
            val hm = hindiMatch!!
            matchedFullClause = hm.value
            val periodHint = hm.groupValues[1].trim().lowercase(Locale.US)
            rawHour = parseNumberToken(hm.groupValues[2]) ?: return null
            rawMinute = hm.groupValues[3].takeIf { it.isNotBlank() }?.let { parseNumberToken(it) } ?: 0
            meridiemRaw = when (periodHint) {
                "subah", "morning" -> "am"
                "shaam", "sham", "evening", "raat", "night", "dopahar", "afternoon" -> "pm"
                else -> ""
            }
        }
        if (rawMinute !in 0..59) return null

        val hasExplicitAmPm = meridiemRaw == "am" || meridiemRaw == "pm"
        val is24HourExplicit = rawHour in 13..23 || (rawHour == 0 && !hasExplicitAmPm)

        var hour24: Int
        var isAmbiguous = false
        when {
            meridiemRaw == "pm" -> {
                if (rawHour !in 1..12) return null
                hour24 = if (rawHour == 12) 12 else rawHour + 12
            }
            meridiemRaw == "am" -> {
                if (rawHour !in 1..12) return null
                hour24 = if (rawHour == 12) 0 else rawHour
            }
            is24HourExplicit -> {
                if (rawHour !in 0..23) return null
                hour24 = rawHour
            }
            else -> {
                // Bare 12h clock time like "when the clock reaches 3:15": choose nearest upcoming occurrence
                // within the next 24h (today AM, today PM, or tomorrow AM), and flag ambiguity metadata.
                if (rawHour !in 1..12) return null
                isAmbiguous = true
                val candidateAm = buildTodayTimestamp(nowMs, timeZone, if (rawHour == 12) 0 else rawHour, rawMinute)
                val candidatePm = buildTodayTimestamp(nowMs, timeZone, if (rawHour == 12) 12 else rawHour + 12, rawMinute)
                hour24 = when {
                    candidateAm > nowMs -> if (rawHour == 12) 0 else rawHour
                    candidatePm > nowMs -> if (rawHour == 12) 12 else rawHour + 12
                    else -> if (rawHour == 12) 0 else rawHour
                }
            }
        }

        val todayTargetMs = buildTodayTimestamp(nowMs, timeZone, hour24, rawMinute)
        val alreadyPassedToday = todayTargetMs <= nowMs
        val rolledToNextDay = alreadyPassedToday && allowRollToNextDay
        val finalTargetMs = if (rolledToNextDay) {
            Calendar.getInstance(timeZone).apply {
                timeInMillis = todayTargetMs
                add(Calendar.DAY_OF_MONTH, 1)
            }.timeInMillis
        } else {
            todayTargetMs
        }

        val formattedLabel = formatClockTime(finalTargetMs, timeZone)
        val followUp = extractFollowUpAction(clean, matchedFullClause)
        val isReminderOnly = followUp.isBlank() || isPureReminderPhrase(followUp)
        val reminderMsg = if (isReminderOnly) {
            "It is now $formattedLabel."
        } else {
            "Scheduled time $formattedLabel reached: $followUp"
        }

        return ParsedTimeDirective(
            mode = TimeWaitMode.ABSOLUTE_CLOCK_TIME,
            durationMs = max(0L, finalTargetMs - nowMs),
            targetEpochMs = finalTargetMs,
            hour24 = hour24,
            minute = rawMinute,
            displayTimeLabel = formattedLabel,
            isReminderOnly = isReminderOnly,
            reminderMessage = reminderMsg,
            followUpCommand = if (isReminderOnly) "" else followUp,
            rolledToNextDay = rolledToNextDay,
            alreadyPassedToday = alreadyPassedToday,
            isAmbiguousAmPm = isAmbiguous,
        )
    }

    /**
     * Unified parser for any standalone time-based command or clause.
     * Distinguishes:
     * - Pure reminder ("Wait for one minute and then tell me", "Tell me when the time becomes 3:15 PM")
     * - Delayed action ("After two minutes, open YouTube and search for ...")
     * - Scheduled start ("Wait until 3:15 PM, then open Gemini and generate an image")
     */
    fun parseDirective(
        text: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
        allowRollToNextDay: Boolean = true,
    ): ParsedTimeDirective? {
        val clean = text.trim()
        if (clean.isEmpty()) return null

        // Check absolute clock time first when a clock time is explicitly stated
        parseAbsoluteTime(clean, nowMs, timeZone, allowRollToNextDay)?.let { return it }

        val durationMs = parseRelativeDurationMs(clean) ?: return null
        val targetMs = nowMs + durationMs
        val durationLabel = formatDuration(durationMs)
        val followUp = extractFollowUpActionAfterRelative(clean)
        val isReminderOnly = followUp.isBlank() || isPureReminderPhrase(followUp)
        val reminderMsg = if (isReminderOnly) {
            "Your $durationLabel timer has finished."
        } else {
            "After $durationLabel: $followUp"
        }

        return ParsedTimeDirective(
            mode = TimeWaitMode.RELATIVE_DURATION,
            durationMs = durationMs,
            targetEpochMs = targetMs,
            displayTimeLabel = durationLabel,
            isReminderOnly = isReminderOnly,
            reminderMessage = reminderMsg,
            followUpCommand = if (isReminderOnly) "" else followUp,
        )
    }

    /**
     * Resolves an absolute clock target that was preserved at workflow start (e.g., Waiting Example 10:
     * "Download this video, wait until it is fully downloaded, and then wait until 3:15 PM before sending it").
     * If 3:15 PM has ALREADY passed by the time the download finishes, returns remaining = 0 so the
     * workflow continues immediately!
     */
    fun computeRemainingUntilPreservedTarget(
        preservedTargetEpochMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = max(0L, preservedTargetEpochMs - nowMs)

    private fun buildTodayTimestamp(nowMs: Long, timeZone: TimeZone, hour24: Int, minute: Int): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour24)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun extractFollowUpAction(fullText: String, matchedTimeClause: String): String {
        val idx = fullText.indexOf(matchedTimeClause, ignoreCase = true)
        if (idx < 0) return ""
        val before = fullText.substring(0, idx).trim().trimEnd(',', ';')
        val after = fullText.substring(idx + matchedTimeClause.length).trim()
            .replace(Regex("""^(?:,|;|\band\s+then\b|\bthen\b|\bbefore\b|\band\b|\bto\b)\s*""", RegexOption.IGNORE_CASE), "")
            .trim()

        if (after.isNotEmpty() && !isPureReminderPhrase(after)) {
            return normalizeGerundAction(after)
        }
        val cleanedBefore = before
            .replace(Regex("""\b(?:when\s+(?:the\s+)?(?:time|clock)\s+(?:becomes?|reaches?|hits?|is)|when\s+it\s+is|wait\s+until|wait\s+till|start|perform)\b""", RegexOption.IGNORE_CASE), "")
            .replace(reminderLeadRegex, "")
            .replace(Regex("""^(?:and|then|please|me|to)\s+""", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleanedBefore.isNotEmpty() && !isPureReminderPhrase(cleanedBefore)) {
            return cleanedBefore
        }
        return ""
    }

    private fun extractFollowUpActionAfterRelative(fullText: String): String {
        val m = Regex(
            """(?:wait(?:\s+for)?|after(?:\s+another)?|in)\s+$numberTokenPattern\s+$unitPattern(?:\s+(?:and\s+)?$numberTokenPattern\s+$unitPattern)?""",
            RegexOption.IGNORE_CASE,
        ).find(fullText) ?: Regex(
            """\b$numberTokenPattern\s+$unitPattern\s+(?:baad|ruk\s*ke|ke\s+baad)\b""",
            RegexOption.IGNORE_CASE,
        ).find(fullText) ?: return ""
        val before = fullText.substring(0, m.range.first).trim().trimEnd(',', ';')
        val after = fullText.substring(m.range.last + 1).trim()
            .replace(Regex("""^(?:,|;|\band\s+then\b|\bthen\b|\band\b|\bbaad\b|\bke\s+baad\b|\bpar\b|\bpe\b)\s*""", RegexOption.IGNORE_CASE), "")
            .trim()

        if (after.isNotEmpty() && !isPureReminderPhrase(after)) {
            return after
        }
        val cleanedBefore = before
            .replace(reminderLeadRegex, "")
            .replace(Regex("""\b(?:please|wait|for)\b""", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleanedBefore.isNotEmpty() && !isPureReminderPhrase(cleanedBefore)) {
            return cleanedBefore
        }
        return ""
    }

    private fun normalizeGerundAction(text: String): String {
        return text
            .replace(Regex("""^sending\b""", RegexOption.IGNORE_CASE), "send")
            .replace(Regex("""^opening\b""", RegexOption.IGNORE_CASE), "open")
            .replace(Regex("""^uploading\b""", RegexOption.IGNORE_CASE), "upload")
            .replace(Regex("""^starting\b""", RegexOption.IGNORE_CASE), "start")
            .replace(Regex("""^downloading\b""", RegexOption.IGNORE_CASE), "download")
            .replace(Regex("""^installing\b""", RegexOption.IGNORE_CASE), "install")
    }

    private fun isPureReminderPhrase(phrase: String): Boolean {
        val clean = phrase.trim().lowercase(Locale.US).trimEnd('.', '!', '?')
        if (clean.isEmpty()) return true
        val stripped = clean
            .replace(reminderLeadRegex, "")
            .replace(Regex("""\b(?:and|then|please|me|when|it|is|the|time|clock|reaches|becomes|passes|up|done|over|finished|ready|about|that|bata|batana|dena|kar|karna|do|hai|par|pe|mujhe)\b"""), "")
            .replace(Regex("""[^a-z0-9]"""), "")
        return stripped.isEmpty()
    }

    fun formatDuration(durationMs: Long): String {
        val totalSec = max(0L, (durationMs + 500L) / 1000L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return buildList {
            if (hours > 0) add("$hours ${if (hours == 1L) "hour" else "hours"}")
            if (mins > 0) add("$mins ${if (mins == 1L) "minute" else "minutes"}")
            if (secs > 0 || isEmpty()) add("$secs ${if (secs == 1L) "second" else "seconds"}")
        }.joinToString(" ")
    }

    fun formatClockTime(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val fmt = SimpleDateFormat("h:mm a", Locale.US).apply { this.timeZone = timeZone }
        return fmt.format(Date(epochMs))
    }
}

/**
 * Real Android Time-Based Waiting & Scheduling Engine.
 *
 * - Calculates exact target timestamps from Android system clock (`System.currentTimeMillis()`)
 *   without polling drift and without opening the Clock app.
 * - Registers an [AlarmManager] backup alarm for background survival (checking exact-alarm policy
 *   honestly on Android 12+ and falling back to inexact alarm when battery/OS policy restricts it).
 * - Persists pending [ScheduledTimeTask] records inside [LavaMemoryStore] (`SCHEDULED_TIME_TASK`)
 *   so tasks survive app restarts and recover automatically.
 * - Enforces atomic duplicate-trigger suppression so no reminder or scheduled workflow ever fires twice.
 */
class LavaTimeScheduler(
    private val context: Context,
    private val memoryStore: LavaMemoryStore,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val triggeredIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * Schedules a [ScheduledTimeTask], persists it in Room, registers an [AlarmManager] wakeup,
     * and starts a non-drifting coroutine watcher if [onTaskTriggered] is supplied.
     */
    suspend fun scheduleTask(
        task: ScheduledTimeTask,
        onTaskTriggered: (suspend (ScheduledTimeTask) -> Unit)? = null,
    ): ScheduledTimeTask {
        val accuracy = registerSystemAlarm(task)
        val persisted = task.copy(accuracy = accuracy)
        memoryStore.saveScheduledTimeTask(persisted)

        activeJobs.remove(persisted.id)?.cancel()
        if (onTaskTriggered != null) {
            activeJobs[persisted.id] = scope.launch {
                waitUntilTargetTimestamp(persisted.targetEpochMs)
                fireOnceIfPending(persisted.id, onTaskTriggered)
            }
        }
        return persisted
    }

    /**
     * Suspends accurately until [targetEpochMs] using remaining-time chunks from [nowProvider]
     * (never accumulating polling drift, never capturing screenshots, never opening Clock).
     */
    suspend fun waitUntilTargetTimestamp(
        targetEpochMs: Long,
        onTickRemaining: ((Long) -> Unit)? = null,
    ) {
        while (true) {
            val remaining = targetEpochMs - nowProvider()
            if (remaining <= 0L) {
                onTickRemaining?.invoke(0L)
                return
            }
            onTickRemaining?.invoke(remaining)
            // Sleep in bounded slices so system clock adjustments or cancellations are noticed promptly
            // while still computing every slice against the exact fixed targetEpochMs (zero drift).
            val sleepMs = when {
                remaining > 60_000L -> 15_000L
                remaining > 5_000L -> 1_000L
                else -> remaining
            }
            delay(sleepMs)
        }
    }

    /**
     * Atomically fires a scheduled task ONCE — prevents duplicate triggers when both
     * [AlarmManager] broadcast and an active coroutine wake up near the same timestamp.
     */
    suspend fun fireOnceIfPending(
        taskId: String,
        onTaskTriggered: suspend (ScheduledTimeTask) -> Unit,
    ): Boolean {
        if (!triggeredIds.add(taskId)) return false
        val stored = memoryStore.getScheduledTimeTask(taskId)
        if (stored != null && stored.status != ScheduledTaskStatus.PENDING) {
            return false
        }
        val effective = (stored ?: return false).copy(
            status = ScheduledTaskStatus.TRIGGERED,
            triggeredAtMs = nowProvider(),
        )
        activeJobs.remove(taskId)?.cancel()
        cancelSystemAlarm(taskId)
        memoryStore.saveScheduledTimeTask(effective)
        if (effective.isReminderOnly) {
            postReminderNotification(
                taskId = effective.id,
                title = effective.label.ifBlank { "Lava Reminder" },
                body = effective.reminderMessage.ifBlank { "Scheduled time reached." },
            )
        }
        onTaskTriggered(effective)
        return true
    }

    suspend fun cancelTask(taskId: String) {
        activeJobs.remove(taskId)?.cancel()
        cancelSystemAlarm(taskId)
        val existing = memoryStore.getScheduledTimeTask(taskId) ?: return
        memoryStore.saveScheduledTimeTask(existing.copy(status = ScheduledTaskStatus.CANCELLED))
    }

    /**
     * Recovers pending scheduled tasks persisted across app restarts.
     * - Due tasks (targetEpochMs <= now) fire once immediately.
     * - Future tasks re-register their AlarmManager wakeups and active timers.
     */
    suspend fun recoverPendingTasksOnStartup(
        onTaskTriggered: suspend (ScheduledTimeTask) -> Unit,
    ): List<ScheduledTimeTask> {
        val pending = memoryStore.loadPendingScheduledTimeTasks()
        val now = nowProvider()
        for (task in pending) {
            if (task.targetEpochMs <= now) {
                fireOnceIfPending(task.id, onTaskTriggered)
            } else {
                scheduleTask(task, onTaskTriggered)
            }
        }
        return pending
    }

    private fun registerSystemAlarm(task: ScheduledTimeTask): ScheduleAccuracy {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ScheduleAccuracy.ACTIVE_CLOCK_WAIT
        val pendingIntent = buildAlarmPendingIntent(task.id)
        val triggerAt = max(nowProvider() + 250L, task.targetEpochMs)

        return try {
            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alarmManager.canScheduleExactAlarms()
            } else {
                true
            }
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                ScheduleAccuracy.EXACT_ALARM
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                ScheduleAccuracy.INEXACT_BATTERY_POLICY
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "Exact alarm restricted by Android policy; using inexact alarm.", se)
            runCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }
            ScheduleAccuracy.INEXACT_BATTERY_POLICY
        } catch (e: Exception) {
            Log.w(TAG, "AlarmManager scheduling unavailable; relying on active clock timer.", e)
            ScheduleAccuracy.ACTIVE_CLOCK_WAIT
        }
    }

    private fun cancelSystemAlarm(taskId: String) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { alarmManager.cancel(buildAlarmPendingIntent(taskId)) }
    }

    private fun buildAlarmPendingIntent(taskId: String): PendingIntent {
        val intent = Intent(context, LavaScheduledTaskReceiver::class.java).apply {
            action = ACTION_TRIGGER_SCHEDULED_TASK
            putExtra(EXTRA_TASK_ID, taskId)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, taskId.hashCode(), intent, flags)
    }

    fun postReminderNotification(taskId: String, title: String, body: String): Boolean {
        val hasPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        if (!hasPerm) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted; skipping status-bar notification for $taskId")
            return false
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        ensureReminderChannel(nm)

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            context,
            taskId.hashCode(),
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .build()

        return runCatching {
            nm.notify(taskId.hashCode(), notification)
            true
        }.getOrDefault(false)
    }

    private fun ensureReminderChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                REMINDER_CHANNEL_ID,
                "Lava Scheduled Tasks & Reminders",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Alerts for time-based reminders and scheduled autonomous tasks."
            }
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "LavaTimeScheduler"
        const val ACTION_TRIGGER_SCHEDULED_TASK = "com.example.action.TRIGGER_SCHEDULED_TASK"
        const val EXTRA_TASK_ID = "extra_scheduled_task_id"
        const val REMINDER_CHANNEL_ID = "lava_scheduled_reminders"

        fun newTaskId(): String = "sched_${UUID.randomUUID().toString().take(10)}"
    }
}

/**
 * Internal non-exported BroadcastReceiver woken by [AlarmManager] when a scheduled time task arrives.
 */
class LavaScheduledTaskReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != LavaTimeScheduler.ACTION_TRIGGER_SCHEDULED_TASK) return
        val taskId = intent.getStringExtra(LavaTimeScheduler.EXTRA_TASK_ID)?.trim().orEmpty()
        if (taskId.isEmpty()) return

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                LavaSessionController.getInstance(context.applicationContext)
                    .onScheduledAlarmTriggered(taskId)
            } catch (e: Exception) {
                Log.w("LavaScheduledTaskRecv", "Error handling scheduled alarm $taskId", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
