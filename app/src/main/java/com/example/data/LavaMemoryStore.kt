package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.example.model.CommandExecutionStatus
import com.example.model.ConversationMessage
import com.example.model.ConversationRole
import com.example.model.ScrollDirection
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Single persistent local Room table storing LAVA's durable memory:
 * - Finalized conversation history (user, assistant, tool messages)
 * - User-approved memories and preferences
 * - Ongoing project and task context
 * - Learned app UI selectors (revalidated against live Accessibility tree before use)
 * - Reusable interaction skills
 * - Per-app/screen adaptive scroll calibration data
 *
 * Strictly excludes API keys/secrets, audio/PCM streams, and screenshots.
 */
@Entity(
    tableName = "lava_memory_records",
    indices = [
        Index(value = ["memoryType"]),
        Index(value = ["sessionId"]),
        Index(value = ["appPackage"]),
        Index(value = ["updatedAt"]),
    ],
)
data class LavaMemoryRecord(
    @PrimaryKey val id: String,
    val memoryType: String,
    val sessionId: String,
    val role: String,
    val content: String,
    val appPackage: String? = null,
    val screenContext: String? = null,
    val metadataJson: String = "{}",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

object LavaMemoryTypes {
    const val CONVERSATION = "CONVERSATION"
    const val TOOL_RESULT = "TOOL_RESULT"
    const val USER_MEMORY = "USER_MEMORY"
    const val PROJECT_TASK = "PROJECT_TASK"
    const val UI_SELECTOR = "UI_SELECTOR"
    const val SKILL = "SKILL"
    const val GESTURE_CALIBRATION = "GESTURE_CALIBRATION"
    const val SCREEN_PATTERN = "SCREEN_PATTERN"
    const val ACTION_OUTCOME = "ACTION_OUTCOME"
    const val WORKFLOW = "WORKFLOW"
    const val FAILURE_MEMORY = "FAILURE_MEMORY"
    const val EXECUTION_CHECKPOINT = "EXECUTION_CHECKPOINT"
    const val SCHEDULED_TIME_TASK = "SCHEDULED_TIME_TASK"
    const val LONG_HORIZON_WORKFLOW = "LONG_HORIZON_WORKFLOW"
}

data class LearnedUiSelector(
    val id: String,
    val appPackage: String,
    val screenContext: String,
    val targetQuery: String,
    val viewIdResourceName: String?,
    val className: String?,
    val label: String?,
    val hintText: String?,
    val isSearchControl: Boolean,
    val normCenterX: Float,
    val normCenterY: Float,
    val successCount: Int,
    val updatedAt: Long,
    val normWidth: Float = 0f,
    val normHeight: Float = 0f,
    val visualRefFileId: String? = null,
    val recognitionMethod: String? = null,
    val lastVerifiedAt: Long = updatedAt,
    val appVersion: String? = null,
    val displayWidthPx: Int = 0,
    val displayHeightPx: Int = 0,
    val displayRotation: Int = 0,
    val failureCount: Int = 0,
    val isStale: Boolean = false,
)

data class ScrollCalibration(
    val appPackage: String,
    val direction: ScrollDirection,
    val distanceScaleFactor: Float,
    val sampleCount: Int,
    val updatedAt: Long,
)

@Dao
interface LavaMemoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: LavaMemoryRecord)

    @Query("SELECT * FROM lava_memory_records WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): LavaMemoryRecord?

    @Query(
        """
        SELECT * FROM lava_memory_records
        WHERE memoryType = :memoryType
        ORDER BY updatedAt DESC
        LIMIT :limit
        """
    )
    suspend fun getRecentByType(memoryType: String, limit: Int): List<LavaMemoryRecord>

    @Query(
        """
        SELECT * FROM lava_memory_records
        WHERE memoryType IN ('CONVERSATION', 'TOOL_RESULT')
        ORDER BY createdAt DESC
        LIMIT :limit
        """
    )
    suspend fun getRecentConversation(limit: Int): List<LavaMemoryRecord>

    @Query(
        """
        SELECT * FROM lava_memory_records
        WHERE memoryType IN ('CONVERSATION', 'TOOL_RESULT')
        ORDER BY createdAt DESC
        LIMIT :limit
        """
    )
    fun observeRecentConversation(limit: Int): Flow<List<LavaMemoryRecord>>

    @Query(
        """
        SELECT * FROM lava_memory_records
        WHERE memoryType = 'CONVERSATION' AND sessionId != :excludeSessionId
        ORDER BY createdAt DESC
        LIMIT :limit
        """
    )
    suspend fun getPreviousSessionMessages(excludeSessionId: String, limit: Int): List<LavaMemoryRecord>

    @Query(
        """
        SELECT * FROM lava_memory_records
        WHERE content LIKE '%' || :query || '%'
           OR COALESCE(appPackage, '') LIKE '%' || :query || '%'
           OR COALESCE(screenContext, '') LIKE '%' || :query || '%'
        ORDER BY updatedAt DESC
        LIMIT :limit
        """
    )
    suspend fun searchRecords(query: String, limit: Int): List<LavaMemoryRecord>

    @Query(
        """
        SELECT * FROM lava_memory_records
        WHERE memoryType = 'UI_SELECTOR' AND appPackage = :appPackage
        ORDER BY updatedAt DESC
        LIMIT :limit
        """
    )
    suspend fun getSelectorsForApp(appPackage: String, limit: Int): List<LavaMemoryRecord>

    @Query(
        """
        SELECT * FROM lava_memory_records
        WHERE memoryType = 'GESTURE_CALIBRATION'
          AND appPackage = :appPackage
          AND screenContext = :directionKey
        LIMIT 1
        """
    )
    suspend fun getScrollCalibration(appPackage: String, directionKey: String): LavaMemoryRecord?

    @Query("DELETE FROM lava_memory_records WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT COUNT(*) FROM lava_memory_records")
    suspend fun countAll(): Int
}

@Database(
    entities = [LavaMemoryRecord::class],
    version = 1,
    exportSchema = false,
)
abstract class LavaMemoryDatabase : RoomDatabase() {
    abstract fun memoryDao(): LavaMemoryDao

    companion object {
        @Volatile
        private var instance: LavaMemoryDatabase? = null

        fun getInstance(context: Context): LavaMemoryDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LavaMemoryDatabase::class.java,
                    "lava_memory.db",
                )
                    // Non-destructive Room configuration: never wipe existing chat history,
                    // user memories, or learned UI records on schema upgrades.
                    .build()
                    .also { instance = it }
            }
        }
    }
}

/**
 * Pure helper object for secret filtering, user-memory extraction, and compact prompt formatting.
 * Unit-testable on the JVM without Android framework dependencies.
 */
object LavaMemoryHelper {
    private val secretPatterns = listOf(
        Regex("""AIza[0-9A-Za-z\-_]{20,}"""),
        Regex("""(?i)(api[_\s-]?key|secret[_\s-]?key|access[_\s-]?token|bearer|password|passcode|otp)\s*[:=]\s*\S+"""),
        Regex("""sk-[0-9A-Za-z]{16,}"""),
    )

    private val rememberTriggerRegex = Regex(
        """(?i)^(?:please\s+)?(?:remember(?:\s+that)?|save\s+(?:this|that)\s+memory|yaad\s+rakhna(?:\s+ki)?|yaad\s+rakho(?:\s+ki)?|mera\s+naam|my\s+name\s+is|call\s+me|i\s+prefer|mujhe\s+pasand\s+hai)\b.*"""
    )

    private val projectTriggerRegex = Regex(
        """(?i).*\b(?:working\s+on|my\s+project|building\s+an?\s+app|current\s+task|ongoing\s+project|project\s+is)\b.*"""
    )

    fun containsSecret(text: String): Boolean {
        if (text.isBlank()) return false
        return secretPatterns.any { it.containsMatchIn(text) }
    }

    fun sanitizeForStorage(text: String, maxChars: Int = 1200): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return ""
        var redacted = cleaned
        for (pattern in secretPatterns) {
            redacted = pattern.replace(redacted, "[REDACTED_SECRET]")
        }
        return if (redacted.length > maxChars) {
            redacted.take(maxChars - 1) + "…"
        } else {
            redacted
        }
    }

    fun extractExplicitUserMemory(userText: String): Pair<String, String>? {
        val trimmed = userText.trim()
        if (trimmed.length < 8 || trimmed.length > 360) return null
        if (containsSecret(trimmed)) return null

        return when {
            rememberTriggerRegex.matches(trimmed) -> LavaMemoryTypes.USER_MEMORY to trimmed
            projectTriggerRegex.matches(trimmed) -> LavaMemoryTypes.PROJECT_TASK to trimmed
            else -> null
        }
    }

    fun extractSearchKeywords(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val stopWords = setOf(
            "the", "and", "for", "that", "this", "with", "from", "have", "what", "when",
            "where", "which", "about", "please", "lava", "could", "would", "should",
            "mein", "hain", "karo", "kya", "hai", "aur", "par", "nahi", "mera", "meri",
        )
        return text.lowercase(Locale.US)
            .split(Regex("""[^a-z0-9]+"""))
            .asSequence()
            .filter { it.length >= 4 && it !in stopWords }
            .distinct()
            .take(4)
            .toList()
    }

    fun buildCompactMemoryPrompt(
        userMemories: List<LavaMemoryRecord>,
        projectTasks: List<LavaMemoryRecord>,
        previousSessionMessages: List<LavaMemoryRecord>,
        recentMessages: List<LavaMemoryRecord>,
        relevantMatches: List<LavaMemoryRecord>,
        appSkills: List<LavaMemoryRecord>,
        maxTotalChars: Int = 2600,
    ): String? {
        val sb = StringBuilder()

        fun appendSection(title: String, lines: List<String>) {
            if (lines.isEmpty() || sb.length >= maxTotalChars) return
            sb.append(title).append('\n')
            for (line in lines) {
                if (sb.length + line.length + 2 > maxTotalChars) break
                sb.append("- ").append(line).append('\n')
            }
        }

        appendSection(
            "User-Approved Persistent Memories:",
            userMemories.take(6).map { it.content.take(180) },
        )

        appendSection(
            "Ongoing Project & Task Context:",
            projectTasks.take(4).map { it.content.take(180) },
        )

        val recentIds = recentMessages.map { it.id }.toSet()
        val distinctPrev = previousSessionMessages.filter { it.id !in recentIds }.reversed().take(6)
        appendSection(
            "Previous Session Summary:",
            distinctPrev.map { "${it.role}: ${it.content.take(160)}" },
        )

        appendSection(
            "Recent Conversation History:",
            recentMessages.reversed().take(8).map { "${it.role}: ${it.content.take(160)}" },
        )

        val usedIds = recentIds + distinctPrev.map { it.id } + userMemories.map { it.id } + projectTasks.map { it.id }
        val filteredRelevant = relevantMatches.filter { it.id !in usedIds }.take(4)
        appendSection(
            "Relevant Historical Memory Matches:",
            filteredRelevant.map { "[${it.memoryType}] ${it.content.take(160)}" },
        )

        appendSection(
            "Learned Verified App UI Skills (Always Revalidate Live Screen):",
            appSkills.take(4).map { rec ->
                val pkg = rec.appPackage?.let { "($it) " }.orEmpty()
                "$pkg${rec.content.take(140)}"
            },
        )

        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    fun selectorStableId(appPackage: String, targetQuery: String): String {
        val normalized = targetQuery.trim().lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9]+"""), "_")
            .trim('_')
            .take(48)
        return "sel_${appPackage.lowercase(Locale.US)}_$normalized"
    }

    fun calibrationStableId(appPackage: String, direction: ScrollDirection): String {
        return "cal_${appPackage.lowercase(Locale.US)}_${direction.name.lowercase(Locale.US)}"
    }

    private val sensitivePackageTokens = listOf(
        "authenticator", "keepass", "1password", "bitwarden", "lastpass", "dashlane",
        "paytm", "phonepe", "paisa", "gpay", "paypal", "venmo", "cashapp", "bank",
        "banking", "wallet", "upi", "cred", "bharatpe", "razorpay", "stripe",
        "keychain", "vault", "lockscreen",
    )

    private val sensitiveFieldTokens = listOf(
        "password", "passcode", "pin", "otp", "cvv", "cvc", "credit card", "debit card",
        "card number", "account number", "routing number", "secret", "private key",
        "seed phrase", "recovery phrase", "2fa", "verification code", "mpin", "upi pin",
    )

    /**
     * Guards app-private visual reference crop persistence against capturing sensitive
     * screens or fields (passwords, OTPs, payment apps, authenticators, or secrets).
     */
    fun isSensitiveUiContext(
        appPackage: String?,
        screenContext: String? = null,
        targetQuery: String? = null,
        label: String? = null,
        hintText: String? = null,
        className: String? = null,
    ): Boolean {
        val pkgLower = appPackage?.trim()?.lowercase(Locale.US).orEmpty()
        if (pkgLower.isNotEmpty() && sensitivePackageTokens.any { pkgLower.contains(it) }) {
            return true
        }
        val combined = listOfNotNull(screenContext, targetQuery, label, hintText, className)
            .joinToString(" ")
            .lowercase(Locale.US)
        if (combined.isEmpty()) return false
        if (containsSecret(combined)) return true
        return sensitiveFieldTokens.any { token ->
            Regex("""\b${Regex.escape(token)}\b""").containsMatchIn(combined)
        }
    }

    /**
     * Pure-Kotlin backward-compatible serializer for [LearnedUiSelector] metadata JSON.
     * Preserves all v1 keys while storing extended visual reference, verification,
     * geometry, and staleness metadata.
     */
    fun serializeLearnedSelectorMeta(
        targetQuery: String,
        viewIdResourceName: String?,
        className: String?,
        label: String?,
        hintText: String?,
        isSearchControl: Boolean,
        normCenterX: Float,
        normCenterY: Float,
        successCount: Int,
        normWidth: Float = 0f,
        normHeight: Float = 0f,
        visualRefFileId: String? = null,
        recognitionMethod: String? = null,
        lastVerifiedAt: Long = 0L,
        appVersion: String? = null,
        displayWidthPx: Int = 0,
        displayHeightPx: Int = 0,
        displayRotation: Int = 0,
        failureCount: Int = 0,
        isStale: Boolean = false,
    ): String {
        val entries = ArrayList<String>(18)
        fun addStr(key: String, value: String?) {
            if (!value.isNullOrBlank()) {
                entries.add("\"${escapeJson(key)}\":\"${escapeJson(value)}\"")
            }
        }
        fun addBool(key: String, value: Boolean) {
            entries.add("\"${escapeJson(key)}\":$value")
        }
        fun addNum(key: String, value: Number) {
            entries.add("\"${escapeJson(key)}\":$value")
        }

        addStr("targetQuery", targetQuery.trim())
        addStr("viewId", viewIdResourceName)
        addStr("className", className)
        addStr("label", label)
        addStr("hintText", hintText)
        addBool("isSearchControl", isSearchControl)
        addNum("normCenterX", normCenterX.toDouble())
        addNum("normCenterY", normCenterY.toDouble())
        addNum("successCount", successCount)
        if (normWidth > 0f) addNum("normWidth", normWidth.toDouble())
        if (normHeight > 0f) addNum("normHeight", normHeight.toDouble())
        addStr("visualRefFileId", visualRefFileId)
        addStr("recognitionMethod", recognitionMethod)
        if (lastVerifiedAt > 0L) addNum("lastVerifiedAt", lastVerifiedAt)
        addStr("appVersion", appVersion)
        if (displayWidthPx > 0) addNum("displayWidthPx", displayWidthPx)
        if (displayHeightPx > 0) addNum("displayHeightPx", displayHeightPx)
        if (displayRotation != 0) addNum("displayRotation", displayRotation)
        if (failureCount > 0) addNum("failureCount", failureCount)
        if (isStale) addBool("isStale", true)

        return "{${entries.joinToString(",")}}"
    }

    /**
     * Backward-compatible pure-Kotlin parser for [LavaMemoryRecord] rows of type [LavaMemoryTypes.UI_SELECTOR].
     * Reads both legacy v1 rows (written without visualRef/staleness/geometry fields) and upgraded rows.
     */
    fun parseLearnedSelectorRecord(record: LavaMemoryRecord): LearnedUiSelector? {
        if (record.memoryType != LavaMemoryTypes.UI_SELECTOR) return null
        val pkg = record.appPackage?.takeIf { it.isNotBlank() } ?: return null
        val fields = parseFlatJsonObject(record.metadataJson) ?: return null

        fun str(key: String): String? = (fields[key] as? String)?.trim()?.ifBlank { null }
        fun bool(key: String, default: Boolean): Boolean = when (val v = fields[key]) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true)
            else -> default
        }
        fun float(key: String, default: Float): Float = when (val v = fields[key]) {
            is Number -> v.toFloat().takeIf { it.isFinite() } ?: default
            is String -> v.toFloatOrNull()?.takeIf { it.isFinite() } ?: default
            else -> default
        }
        fun int(key: String, default: Int): Int = when (val v = fields[key]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: default
            else -> default
        }
        fun long(key: String, default: Long): Long = when (val v = fields[key]) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: default
            else -> default
        }

        return LearnedUiSelector(
            id = record.id,
            appPackage = pkg,
            screenContext = record.screenContext.orEmpty(),
            targetQuery = str("targetQuery") ?: record.content,
            viewIdResourceName = str("viewId"),
            className = str("className"),
            label = str("label"),
            hintText = str("hintText"),
            isSearchControl = bool("isSearchControl", false),
            normCenterX = float("normCenterX", 0.5f).coerceIn(0f, 1f),
            normCenterY = float("normCenterY", 0.5f).coerceIn(0f, 1f),
            successCount = int("successCount", 1).coerceAtLeast(0),
            updatedAt = record.updatedAt,
            normWidth = float("normWidth", 0f).coerceIn(0f, 1f),
            normHeight = float("normHeight", 0f).coerceIn(0f, 1f),
            visualRefFileId = str("visualRefFileId"),
            recognitionMethod = str("recognitionMethod"),
            lastVerifiedAt = long("lastVerifiedAt", record.updatedAt),
            appVersion = str("appVersion"),
            displayWidthPx = int("displayWidthPx", 0).coerceAtLeast(0),
            displayHeightPx = int("displayHeightPx", 0).coerceAtLeast(0),
            displayRotation = int("displayRotation", 0),
            failureCount = int("failureCount", 0).coerceAtLeast(0),
            isStale = bool("isStale", false),
        )
    }

    /**
     * Ranks learned UI selectors for a live lookup:
     * 1. Strict foreground [appPackage] isolation (never cross-matches another app).
     * 2. Excludes stale selectors unless [includeStale] is explicitly true.
     * 3. Prioritizes exact targetQuery match, matching screenContext, strong selector metadata
     *    (resourceId / label / visualRefFileId), verified history, and recency.
     */
    fun rankLearnedSelectors(
        selectors: List<LearnedUiSelector>,
        appPackage: String,
        targetQuery: String,
        screenContext: String? = null,
        isSearchIntent: Boolean = false,
        includeStale: Boolean = false,
    ): List<LearnedUiSelector> {
        val cleanPkg = appPackage.trim()
        val normQuery = targetQuery.trim().lowercase(Locale.US)
        val normContext = screenContext?.trim()?.lowercase(Locale.US).orEmpty()
        if (cleanPkg.isEmpty() || normQuery.isEmpty()) return emptyList()

        return selectors
            .asSequence()
            .filter { it.appPackage == cleanPkg }
            .filter { includeStale || !it.isStale }
            .mapNotNull { sel ->
                val selQuery = sel.targetQuery.trim().lowercase(Locale.US)
                val selLabel = sel.label?.trim()?.lowercase(Locale.US).orEmpty()
                val selIdShort = sel.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()

                var relevance = when {
                    selQuery == normQuery -> 120
                    selLabel.isNotEmpty() && selLabel == normQuery -> 105
                    isSearchIntent && sel.isSearchControl -> 95
                    selIdShort.isNotEmpty() && selIdShort == normQuery -> 90
                    normQuery.length >= 3 && (selQuery.contains(normQuery) || normQuery.contains(selQuery)) -> 60
                    normQuery.length >= 3 && selLabel.isNotEmpty() && (selLabel.contains(normQuery) || normQuery.contains(selLabel)) -> 55
                    else -> 0
                }
                if (relevance == 0) return@mapNotNull null

                if (normContext.isNotEmpty() && sel.screenContext.equals(normContext, ignoreCase = true)) {
                    relevance += 25
                }
                if (!sel.viewIdResourceName.isNullOrBlank()) relevance += 15
                if (!sel.label.isNullOrBlank()) relevance += 10
                if (!sel.visualRefFileId.isNullOrBlank()) relevance += 12
                relevance += (sel.successCount.coerceAtMost(10) * 3)
                relevance -= (sel.failureCount * 20)
                if (sel.isStale) relevance -= 60

                sel to relevance
            }
            .sortedWith(
                compareByDescending<Pair<LearnedUiSelector, Int>> { it.second }
                    .thenByDescending { it.first.lastVerifiedAt }
                    .thenByDescending { it.first.successCount }
            )
            .map { it.first }
            .toList()
    }

    private fun escapeJson(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    private fun parseFlatJsonObject(raw: String): Map<String, Any?>? {
        val s = raw.trim()
        if (!s.startsWith("{") || !s.endsWith("}")) return null
        val out = LinkedHashMap<String, Any?>()
        var idx = 1
        val len = s.length

        fun skipWs() {
            while (idx < len && s[idx].isWhitespace()) idx++
        }

        fun readString(): String? {
            if (idx >= len || s[idx] != '"') return null
            idx++
            val sb = StringBuilder()
            while (idx < len) {
                val c = s[idx++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' && idx < len -> {
                        val esc = s[idx++]
                        when (esc) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> if (idx + 4 <= len) {
                                val hex = s.substring(idx, idx + 4)
                                hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                                idx += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }

        while (idx < len) {
            skipWs()
            if (idx >= len || s[idx] == '}') break
            if (s[idx] == ',') {
                idx++
                continue
            }
            val key = readString() ?: return null
            skipWs()
            if (idx >= len || s[idx] != ':') return null
            idx++
            skipWs()
            if (idx >= len) return null
            val value: Any? = when {
                s[idx] == '"' -> readString() ?: return null
                s.startsWith("true", idx) -> {
                    idx += 4
                    true
                }
                s.startsWith("false", idx) -> {
                    idx += 5
                    false
                }
                s.startsWith("null", idx) -> {
                    idx += 4
                    null
                }
                else -> {
                    val start = idx
                    while (idx < len && s[idx] != ',' && s[idx] != '}' && !s[idx].isWhitespace()) {
                        idx++
                    }
                    val token = s.substring(start, idx)
                    if (token.contains('.') || token.contains('e') || token.contains('E')) {
                        token.toDoubleOrNull() ?: token
                    } else {
                        token.toLongOrNull() ?: token.toDoubleOrNull() ?: token
                    }
                }
            }
            out[key] = value
        }
        return out
    }
}

/**
 * Local Room-backed persistent memory repository for LAVA.
 * Manages finalized conversation persistence (without streaming duplicates),
 * memory recall/search, learned UI selectors (with app-private visual reference crops),
 * reusable skills, and scroll calibration.
 */
class LavaMemoryStore internal constructor(
    private val dao: LavaMemoryDao,
    private val visualRefsDir: File? = null,
) {
    fun observeRecentConversation(limit: Int = 50): Flow<List<LavaMemoryRecord>> {
        return dao.observeRecentConversation(limit)
    }

    suspend fun loadRecentConversationMessages(limit: Int = 40): List<ConversationMessage> {
        return dao.getRecentConversation(limit)
            .reversed()
            .mapNotNull { record ->
                val role = runCatching { ConversationRole.valueOf(record.role) }.getOrNull()
                    ?: return@mapNotNull null
                val meta = runCatching { JSONObject(record.metadataJson) }.getOrNull()
                val toolStatus = meta?.optString("toolStatus", "")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { runCatching { CommandExecutionStatus.valueOf(it) }.getOrNull() }
                val wasInterrupted = meta?.optBoolean("wasInterrupted", false) ?: false
                ConversationMessage(
                    id = record.id,
                    role = role,
                    text = record.content,
                    timestampMs = record.createdAt,
                    wasInterrupted = wasInterrupted,
                    toolStatus = toolStatus,
                )
            }
    }

    /**
     * Upserts a finalized conversation message keyed by its stable [ConversationMessage.id]
     * so streaming updates never produce duplicate rows.
     */
    suspend fun upsertConversationMessage(
        message: ConversationMessage,
        sessionId: String,
        appPackage: String? = null,
    ) {
        val sanitized = LavaMemoryHelper.sanitizeForStorage(message.text)
        if (sanitized.isBlank()) return

        val existing = dao.getById(message.id)
        val now = System.currentTimeMillis()
        val meta = JSONObject().apply {
            put("wasInterrupted", message.wasInterrupted)
            message.toolStatus?.let { put("toolStatus", it.name) }
        }
        val memoryType = if (message.role == ConversationRole.TOOL) {
            LavaMemoryTypes.TOOL_RESULT
        } else {
            LavaMemoryTypes.CONVERSATION
        }

        dao.upsert(
            LavaMemoryRecord(
                id = message.id,
                memoryType = memoryType,
                sessionId = sessionId,
                role = message.role.name,
                content = sanitized,
                appPackage = appPackage ?: existing?.appPackage,
                screenContext = existing?.screenContext,
                metadataJson = meta.toString(),
                createdAt = existing?.createdAt ?: message.timestampMs,
                updatedAt = now,
            )
        )
    }

    suspend fun maybeStoreExplicitUserMemory(userText: String, sessionId: String) {
        val extracted = LavaMemoryHelper.extractExplicitUserMemory(userText) ?: return
        val (type, content) = extracted
        val sanitized = LavaMemoryHelper.sanitizeForStorage(content, maxChars = 400)
        if (sanitized.isBlank() || sanitized.contains("[REDACTED_SECRET]")) return

        val normalizedKey = sanitized.lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9]+"""), "_")
            .take(40)
        val id = "${type.lowercase(Locale.US)}_$normalizedKey"
        val existing = dao.getById(id)
        val now = System.currentTimeMillis()

        dao.upsert(
            LavaMemoryRecord(
                id = id,
                memoryType = type,
                sessionId = sessionId,
                role = ConversationRole.USER.name,
                content = sanitized,
                metadataJson = JSONObject().put("userApproved", true).toString(),
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    suspend fun saveUserMemory(content: String, sessionId: String, isProjectTask: Boolean = false) {
        if (LavaMemoryHelper.containsSecret(content)) return
        val sanitized = LavaMemoryHelper.sanitizeForStorage(content, maxChars = 500)
        if (sanitized.isBlank()) return
        val type = if (isProjectTask) LavaMemoryTypes.PROJECT_TASK else LavaMemoryTypes.USER_MEMORY
        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = "${type.lowercase(Locale.US)}_${UUID.randomUUID().toString().take(8)}",
                memoryType = type,
                sessionId = sessionId,
                role = ConversationRole.USER.name,
                content = sanitized,
                metadataJson = JSONObject().put("userApproved", true).toString(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    suspend fun searchMemory(query: String, limit: Int = 12): List<LavaMemoryRecord> {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return emptyList()
        return dao.searchRecords(cleaned, limit)
    }

    suspend fun buildCompactAiMemoryContext(
        currentSessionId: String,
        queryHint: String? = null,
        currentAppPackage: String? = null,
    ): String? {
        val userMemories = dao.getRecentByType(LavaMemoryTypes.USER_MEMORY, 8)
        val projectTasks = dao.getRecentByType(LavaMemoryTypes.PROJECT_TASK, 6)
        val recentMessages = dao.getRecentConversation(10)
        val previousSession = dao.getPreviousSessionMessages(currentSessionId, 8)

        val relevantMatches = LinkedHashMap<String, LavaMemoryRecord>()
        for (keyword in LavaMemoryHelper.extractSearchKeywords(queryHint)) {
            for (match in dao.searchRecords(keyword, 4)) {
                relevantMatches[match.id] = match
            }
        }

        val skills = dao.getRecentByType(LavaMemoryTypes.SKILL, 6)
            .let { list ->
                if (!currentAppPackage.isNullOrBlank()) {
                    list.sortedByDescending { it.appPackage == currentAppPackage }
                } else {
                    list
                }
            }

        return LavaMemoryHelper.buildCompactMemoryPrompt(
            userMemories = userMemories,
            projectTasks = projectTasks,
            previousSessionMessages = previousSession,
            recentMessages = recentMessages,
            relevantMatches = relevantMatches.values.toList(),
            appSkills = skills,
        )
    }

    suspend fun saveLearnedSelector(
        appPackage: String,
        screenContext: String,
        targetQuery: String,
        viewIdResourceName: String?,
        className: String?,
        label: String?,
        hintText: String?,
        isSearchControl: Boolean,
        normCenterX: Float,
        normCenterY: Float,
        normWidth: Float = 0f,
        normHeight: Float = 0f,
        visualRefFileId: String? = null,
        recognitionMethod: String? = null,
        appVersion: String? = null,
        displayWidthPx: Int = 0,
        displayHeightPx: Int = 0,
        displayRotation: Int = 0,
    ) {
        if (appPackage.isBlank() || targetQuery.isBlank()) return
        val id = LavaMemoryHelper.selectorStableId(appPackage, targetQuery)
        val existingRecord = dao.getById(id)
        val existingParsed = existingRecord?.let { LavaMemoryHelper.parseLearnedSelectorRecord(it) }
        val prevCount = existingParsed?.successCount ?: 0
        val resolvedVisualRef = visualRefFileId ?: existingParsed?.visualRefFileId

        // Clean up replaced visual reference crop if a fresh one was saved.
        val oldRef = existingParsed?.visualRefFileId
        if (!oldRef.isNullOrBlank() && !visualRefFileId.isNullOrBlank() && oldRef != visualRefFileId) {
            deleteVisualReferenceFile(oldRef)
        }

        val now = System.currentTimeMillis()
        val metaJson = LavaMemoryHelper.serializeLearnedSelectorMeta(
            targetQuery = targetQuery.trim(),
            viewIdResourceName = viewIdResourceName ?: existingParsed?.viewIdResourceName,
            className = className ?: existingParsed?.className,
            label = label ?: existingParsed?.label,
            hintText = hintText ?: existingParsed?.hintText,
            isSearchControl = isSearchControl,
            normCenterX = normCenterX.coerceIn(0f, 1f),
            normCenterY = normCenterY.coerceIn(0f, 1f),
            successCount = prevCount + 1,
            normWidth = if (normWidth > 0f) normWidth else (existingParsed?.normWidth ?: 0f),
            normHeight = if (normHeight > 0f) normHeight else (existingParsed?.normHeight ?: 0f),
            visualRefFileId = resolvedVisualRef,
            recognitionMethod = recognitionMethod ?: existingParsed?.recognitionMethod,
            lastVerifiedAt = now,
            appVersion = appVersion ?: existingParsed?.appVersion,
            displayWidthPx = if (displayWidthPx > 0) displayWidthPx else (existingParsed?.displayWidthPx ?: 0),
            displayHeightPx = if (displayHeightPx > 0) displayHeightPx else (existingParsed?.displayHeightPx ?: 0),
            displayRotation = if (displayWidthPx > 0) displayRotation else (existingParsed?.displayRotation ?: 0),
            failureCount = 0,
            isStale = false,
        )
        val summary = buildString {
            append(targetQuery.trim())
            (viewIdResourceName ?: existingParsed?.viewIdResourceName)?.let {
                append(" [id=").append(it.substringAfterLast('/')).append(']')
            }
            (label ?: existingParsed?.label)?.let {
                append(" \"").append(it.take(40)).append('"')
            }
        }
        dao.upsert(
            LavaMemoryRecord(
                id = id,
                memoryType = LavaMemoryTypes.UI_SELECTOR,
                sessionId = "learned_ui",
                role = "SYSTEM",
                content = summary,
                appPackage = appPackage,
                screenContext = screenContext,
                metadataJson = metaJson,
                createdAt = existingRecord?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    suspend fun getLearnedSelectorsForApp(
        appPackage: String,
        limit: Int = 24,
        includeStale: Boolean = false,
    ): List<LearnedUiSelector> {
        if (appPackage.isBlank()) return emptyList()
        return dao.getSelectorsForApp(appPackage, limit)
            .mapNotNull { LavaMemoryHelper.parseLearnedSelectorRecord(it) }
            .filter { includeStale || !it.isStale }
    }

    suspend fun findRankedSelectorsForTarget(
        appPackage: String,
        targetQuery: String,
        screenContext: String? = null,
        isSearchIntent: Boolean = false,
        includeStale: Boolean = false,
    ): List<LearnedUiSelector> {
        val all = getLearnedSelectorsForApp(appPackage, limit = 32, includeStale = includeStale)
        return LavaMemoryHelper.rankLearnedSelectors(
            selectors = all,
            appPackage = appPackage,
            targetQuery = targetQuery,
            screenContext = screenContext,
            isSearchIntent = isSearchIntent,
            includeStale = includeStale,
        )
    }

    suspend fun recordSelectorVerificationSuccess(
        selectorId: String,
        recognitionMethod: String,
        normCenterX: Float? = null,
        normCenterY: Float? = null,
        normWidth: Float? = null,
        normHeight: Float? = null,
        visualRefFileId: String? = null,
        displayWidthPx: Int = 0,
        displayHeightPx: Int = 0,
        displayRotation: Int = 0,
    ) {
        val existing = dao.getById(selectorId) ?: return
        val parsed = LavaMemoryHelper.parseLearnedSelectorRecord(existing) ?: return
        val now = System.currentTimeMillis()
        if (!parsed.visualRefFileId.isNullOrBlank() && !visualRefFileId.isNullOrBlank() && parsed.visualRefFileId != visualRefFileId) {
            deleteVisualReferenceFile(parsed.visualRefFileId)
        }
        val updatedJson = LavaMemoryHelper.serializeLearnedSelectorMeta(
            targetQuery = parsed.targetQuery,
            viewIdResourceName = parsed.viewIdResourceName,
            className = parsed.className,
            label = parsed.label,
            hintText = parsed.hintText,
            isSearchControl = parsed.isSearchControl,
            normCenterX = normCenterX ?: parsed.normCenterX,
            normCenterY = normCenterY ?: parsed.normCenterY,
            successCount = parsed.successCount + 1,
            normWidth = normWidth ?: parsed.normWidth,
            normHeight = normHeight ?: parsed.normHeight,
            visualRefFileId = visualRefFileId ?: parsed.visualRefFileId,
            recognitionMethod = recognitionMethod,
            lastVerifiedAt = now,
            appVersion = parsed.appVersion,
            displayWidthPx = if (displayWidthPx > 0) displayWidthPx else parsed.displayWidthPx,
            displayHeightPx = if (displayHeightPx > 0) displayHeightPx else parsed.displayHeightPx,
            displayRotation = if (displayWidthPx > 0) displayRotation else parsed.displayRotation,
            failureCount = 0,
            isStale = false,
        )
        dao.upsert(existing.copy(metadataJson = updatedJson, updatedAt = now))
    }

    suspend fun recordSelectorFailureOrMarkStale(
        selectorId: String,
        immediateStale: Boolean = false,
    ) {
        val existing = dao.getById(selectorId) ?: return
        val parsed = LavaMemoryHelper.parseLearnedSelectorRecord(existing) ?: return
        val nextFailures = parsed.failureCount + 1
        val stale = immediateStale || nextFailures >= 2
        val now = System.currentTimeMillis()
        val updatedJson = LavaMemoryHelper.serializeLearnedSelectorMeta(
            targetQuery = parsed.targetQuery,
            viewIdResourceName = parsed.viewIdResourceName,
            className = parsed.className,
            label = parsed.label,
            hintText = parsed.hintText,
            isSearchControl = parsed.isSearchControl,
            normCenterX = parsed.normCenterX,
            normCenterY = parsed.normCenterY,
            successCount = parsed.successCount,
            normWidth = parsed.normWidth,
            normHeight = parsed.normHeight,
            visualRefFileId = parsed.visualRefFileId,
            recognitionMethod = parsed.recognitionMethod,
            lastVerifiedAt = parsed.lastVerifiedAt,
            appVersion = parsed.appVersion,
            displayWidthPx = parsed.displayWidthPx,
            displayHeightPx = parsed.displayHeightPx,
            displayRotation = parsed.displayRotation,
            failureCount = nextFailures,
            isStale = stale,
        )
        dao.upsert(existing.copy(metadataJson = updatedJson, updatedAt = now))
    }

    /**
     * Saves a compact, tightly-cropped UI visual reference PNG in app-private storage
     * (`filesDir/ui_visual_refs/`) for local OpenCV recognition. Never stores full screenshots
     * and blocks sensitive contexts (passwords, OTPs, payment/banking apps).
     */
    fun saveVisualReferenceCrop(
        appPackage: String,
        screenContext: String?,
        targetQuery: String,
        label: String?,
        hintText: String?,
        className: String?,
        screenshotBitmap: Bitmap,
        boundsInBitmap: Rect,
    ): String? {
        val dir = visualRefsDir ?: return null
        if (screenshotBitmap.isRecycled || screenshotBitmap.width < 32 || screenshotBitmap.height < 32) return null
        if (LavaMemoryHelper.isSensitiveUiContext(appPackage, screenContext, targetQuery, label, hintText, className)) {
            return null
        }

        val pad = 4
        val left = (boundsInBitmap.left - pad).coerceIn(0, screenshotBitmap.width - 1)
        val top = (boundsInBitmap.top - pad).coerceIn(0, screenshotBitmap.height - 1)
        val right = (boundsInBitmap.right + pad).coerceIn(left + 1, screenshotBitmap.width)
        val bottom = (boundsInBitmap.bottom + pad).coerceIn(top + 1, screenshotBitmap.height)
        val cropW = right - left
        val cropH = bottom - top

        // Reject tiny noise crops or oversized full-screen regions.
        if (cropW < 18 || cropH < 18) return null
        if (cropW > (screenshotBitmap.width * 0.60f).roundToInt() &&
            cropH > (screenshotBitmap.height * 0.45f).roundToInt()
        ) {
            return null
        }

        return try {
            if (!dir.exists()) dir.mkdirs()
            val rawCrop = Bitmap.createBitmap(screenshotBitmap, left, top, cropW, cropH)
            val finalCrop = try {
                val maxEdge = max(rawCrop.width, rawCrop.height)
                if (maxEdge > MAX_VISUAL_REF_EDGE_PX) {
                    val scale = MAX_VISUAL_REF_EDGE_PX.toFloat() / maxEdge.toFloat()
                    val scaledW = (rawCrop.width * scale).roundToInt().coerceAtLeast(18)
                    val scaledH = (rawCrop.height * scale).roundToInt().coerceAtLeast(18)
                    Bitmap.createScaledBitmap(rawCrop, scaledW, scaledH, true).also {
                        if (it !== rawCrop) rawCrop.recycle()
                    }
                } else {
                    rawCrop
                }
            } catch (e: Exception) {
                if (!rawCrop.isRecycled) rawCrop.recycle()
                throw e
            }

            val fileId = "ref_${UUID.randomUUID().toString().replace("-", "").take(16)}.png"
            val targetFile = File(dir, fileId)
            val tmpFile = File(dir, "$fileId.tmp")
            try {
                FileOutputStream(tmpFile).use { fos ->
                    if (!finalCrop.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                        tmpFile.delete()
                        return null
                    }
                }
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                pruneOldVisualReferenceFiles(dir)
                fileId
            } finally {
                if (!finalCrop.isRecycled) finalCrop.recycle()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getVisualReferenceFile(visualRefFileId: String?): File? {
        val dir = visualRefsDir ?: return null
        val cleanId = visualRefFileId?.trim()?.takeIf {
            it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && !it.contains("..") && it.endsWith(".png")
        } ?: return null
        val file = File(dir, cleanId)
        return file.takeIf { it.exists() && it.isFile && it.length() > 0L }
    }

    fun deleteVisualReferenceFile(visualRefFileId: String?) {
        getVisualReferenceFile(visualRefFileId)?.let { runCatching { it.delete() } }
    }

    private fun pruneOldVisualReferenceFiles(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".png") } ?: return
        if (files.size <= MAX_VISUAL_REF_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_VISUAL_REF_FILES)
            .forEach { runCatching { it.delete() } }
    }

    suspend fun removeStaleSelector(selectorId: String) {
        val existing = dao.getById(selectorId)
        existing?.let { rec ->
            LavaMemoryHelper.parseLearnedSelectorRecord(rec)?.visualRefFileId?.let { refId ->
                deleteVisualReferenceFile(refId)
            }
        }
        dao.deleteById(selectorId)
    }

    suspend fun saveVerifiedSkill(
        appPackage: String,
        screenContext: String,
        actionSummary: String,
        sessionId: String,
    ) {
        if (appPackage.isBlank() || actionSummary.isBlank()) return
        val sanitized = LavaMemoryHelper.sanitizeForStorage(actionSummary, maxChars = 220)
        if (sanitized.isBlank() || sanitized.contains("[REDACTED_SECRET]")) return
        val key = sanitized.lowercase(Locale.US).replace(Regex("""[^a-z0-9]+"""), "_").take(42)
        val id = "skill_${appPackage.lowercase(Locale.US)}_$key"
        val existing = dao.getById(id)
        val prevCount = existing?.let {
            runCatching { JSONObject(it.metadataJson).optInt("verifiedCount", 0) }.getOrDefault(0)
        } ?: 0
        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = id,
                memoryType = LavaMemoryTypes.SKILL,
                sessionId = sessionId,
                role = "SYSTEM",
                content = sanitized,
                appPackage = appPackage,
                screenContext = screenContext,
                metadataJson = JSONObject().put("verifiedCount", prevCount + 1).toString(),
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    suspend fun getScrollCalibration(appPackage: String, direction: ScrollDirection): ScrollCalibration? {
        if (appPackage.isBlank()) return null
        val rec = dao.getScrollCalibration(appPackage, direction.name) ?: return null
        val meta = runCatching { JSONObject(rec.metadataJson) }.getOrNull() ?: return null
        val factor = meta.optDouble("distanceScaleFactor", 1.0).toFloat().coerceIn(0.65f, 1.55f)
        val samples = meta.optInt("sampleCount", 1)
        return ScrollCalibration(
            appPackage = appPackage,
            direction = direction,
            distanceScaleFactor = factor,
            sampleCount = samples,
            updatedAt = rec.updatedAt,
        )
    }

    suspend fun updateScrollCalibration(
        appPackage: String,
        direction: ScrollDirection,
        observedFactor: Float,
    ) {
        if (appPackage.isBlank() || !observedFactor.isFinite()) return
        val id = LavaMemoryHelper.calibrationStableId(appPackage, direction)
        val existing = dao.getById(id)
        val prevMeta = existing?.let { runCatching { JSONObject(it.metadataJson) }.getOrNull() }
        val prevFactor = prevMeta?.optDouble("distanceScaleFactor", 1.0)?.toFloat() ?: 1.0f
        val prevCount = prevMeta?.optInt("sampleCount", 0) ?: 0

        // Exponential moving average clamped to safe adaptive bounds.
        val blended = if (prevCount == 0) {
            observedFactor
        } else {
            (prevFactor * 0.7f) + (observedFactor * 0.3f)
        }.coerceIn(0.65f, 1.55f)

        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = id,
                memoryType = LavaMemoryTypes.GESTURE_CALIBRATION,
                sessionId = "calibration",
                role = "SYSTEM",
                content = "Scroll ${direction.apiValue} scale=${"%.2f".format(Locale.US, blended)}",
                appPackage = appPackage,
                screenContext = direction.name,
                metadataJson = JSONObject()
                    .put("distanceScaleFactor", blended.toDouble())
                    .put("sampleCount", prevCount + 1)
                    .toString(),
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    suspend fun recordVerifiedActionOutcome(
        appPackage: String,
        screenContext: String?,
        goalDescription: String,
        executionMethod: String,
        recognitionMethod: String,
        verificationSummary: String,
        sessionId: String,
    ) {
        val sanitizedGoal = LavaMemoryHelper.sanitizeForStorage(goalDescription, maxChars = 180)
        val sanitizedVerify = LavaMemoryHelper.sanitizeForStorage(verificationSummary, maxChars = 220)
        if (sanitizedGoal.isBlank() || sanitizedGoal.contains("[REDACTED_SECRET]")) return
        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = "outcome_${UUID.randomUUID().toString().take(12)}",
                memoryType = LavaMemoryTypes.ACTION_OUTCOME,
                sessionId = sessionId,
                role = "SYSTEM",
                content = "$sanitizedGoal -> $sanitizedVerify",
                appPackage = appPackage.takeIf { it.isNotBlank() },
                screenContext = screenContext?.take(120),
                metadataJson = JSONObject()
                    .put("executionMethod", executionMethod)
                    .put("recognitionMethod", recognitionMethod)
                    .put("status", "VERIFIED")
                    .toString(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    suspend fun recordExecutionFailure(
        appPackage: String?,
        screenContext: String?,
        goalDescription: String,
        executionMethod: String,
        reason: String,
        sessionId: String,
    ) {
        val sanitizedGoal = LavaMemoryHelper.sanitizeForStorage(goalDescription, maxChars = 160)
        val sanitizedReason = LavaMemoryHelper.sanitizeForStorage(reason, maxChars = 220)
        if (sanitizedGoal.isBlank() || sanitizedReason.contains("[REDACTED_SECRET]")) return
        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = "fail_${UUID.randomUUID().toString().take(12)}",
                memoryType = LavaMemoryTypes.FAILURE_MEMORY,
                sessionId = sessionId,
                role = "SYSTEM",
                content = "$sanitizedGoal failed: $sanitizedReason",
                appPackage = appPackage?.takeIf { it.isNotBlank() },
                screenContext = screenContext?.take(120),
                metadataJson = JSONObject()
                    .put("executionMethod", executionMethod)
                    .put("status", "FAILED")
                    .toString(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    suspend fun saveScreenPattern(
        appPackage: String,
        screenContext: String,
        patternSummary: String,
        sessionId: String,
    ) {
        if (appPackage.isBlank() || patternSummary.isBlank()) return
        val sanitized = LavaMemoryHelper.sanitizeForStorage(patternSummary, maxChars = 220)
        if (sanitized.isBlank() || sanitized.contains("[REDACTED_SECRET]")) return
        val key = screenContext.lowercase(Locale.US).replace(Regex("""[^a-z0-9]+"""), "_").take(36)
        val id = "pattern_${appPackage.lowercase(Locale.US)}_$key"
        val existing = dao.getById(id)
        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = id,
                memoryType = LavaMemoryTypes.SCREEN_PATTERN,
                sessionId = sessionId,
                role = "SYSTEM",
                content = sanitized,
                appPackage = appPackage,
                screenContext = screenContext.take(120),
                metadataJson = JSONObject().put("seenCount", 1).toString(),
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    suspend fun saveVerifiedWorkflow(
        appPackage: String?,
        commandSummary: String,
        verifiedGoalDescriptions: List<String>,
        sessionId: String,
    ) {
        val sanitizedCmd = LavaMemoryHelper.sanitizeForStorage(commandSummary, maxChars = 180)
        if (sanitizedCmd.isBlank() || verifiedGoalDescriptions.isEmpty() || sanitizedCmd.contains("[REDACTED_SECRET]")) return
        val key = sanitizedCmd.lowercase(Locale.US).replace(Regex("""[^a-z0-9]+"""), "_").take(42)
        val id = "workflow_$key"
        val existing = dao.getById(id)
        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = id,
                memoryType = LavaMemoryTypes.WORKFLOW,
                sessionId = sessionId,
                role = "SYSTEM",
                content = "$sanitizedCmd :: ${verifiedGoalDescriptions.joinToString(" -> ").take(260)}",
                appPackage = appPackage?.takeIf { it.isNotBlank() },
                metadataJson = JSONObject().put("steps", verifiedGoalDescriptions.size).toString(),
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    suspend fun saveExecutionCheckpoint(
        taskCommand: String,
        checkpointSummary: String,
        sessionId: String,
    ) {
        val sanitized = LavaMemoryHelper.sanitizeForStorage(checkpointSummary, maxChars = 280)
        if (sanitized.isBlank() || sanitized.contains("[REDACTED_SECRET]")) return
        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = "checkpoint_latest",
                memoryType = LavaMemoryTypes.EXECUTION_CHECKPOINT,
                sessionId = sessionId,
                role = "SYSTEM",
                content = sanitized,
                screenContext = LavaMemoryHelper.sanitizeForStorage(taskCommand, maxChars = 100),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    suspend fun saveScheduledTimeTask(task: com.example.execution.ScheduledTimeTask) {
        val now = System.currentTimeMillis()
        dao.upsert(
            LavaMemoryRecord(
                id = task.id,
                memoryType = LavaMemoryTypes.SCHEDULED_TIME_TASK,
                sessionId = "scheduler",
                role = "SYSTEM",
                content = task.label.take(200),
                screenContext = task.status.name,
                metadataJson = task.toJson(),
                createdAt = if (task.createdAtMs > 0L) task.createdAtMs else now,
                updatedAt = now,
            )
        )
    }

    suspend fun getScheduledTimeTask(taskId: String): com.example.execution.ScheduledTimeTask? {
        val rec = dao.getById(taskId) ?: return null
        if (rec.memoryType != LavaMemoryTypes.SCHEDULED_TIME_TASK) return null
        return com.example.execution.ScheduledTimeTask.fromJson(rec.metadataJson)
    }

    suspend fun loadPendingScheduledTimeTasks(limit: Int = 50): List<com.example.execution.ScheduledTimeTask> {
        return dao.getRecentByType(LavaMemoryTypes.SCHEDULED_TIME_TASK, limit)
            .mapNotNull { com.example.execution.ScheduledTimeTask.fromJson(it.metadataJson) }
            .filter { it.status == com.example.execution.ScheduledTaskStatus.PENDING }
            .sortedBy { it.targetEpochMs }
    }

    suspend fun saveWorkflowCheckpointJson(
        workflowId: String,
        originalCommand: String,
        status: String,
        checkpointJson: String,
    ) {
        val now = System.currentTimeMillis()
        val existing = dao.getById(workflowId)
        dao.upsert(
            LavaMemoryRecord(
                id = workflowId,
                memoryType = LavaMemoryTypes.LONG_HORIZON_WORKFLOW,
                sessionId = "workflow",
                role = "SYSTEM",
                content = LavaMemoryHelper.sanitizeForStorage(originalCommand, maxChars = 240),
                screenContext = status,
                metadataJson = checkpointJson,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    suspend fun loadLatestIncompleteWorkflowJson(): String? {
        return dao.getRecentByType(LavaMemoryTypes.LONG_HORIZON_WORKFLOW, 12)
            .firstOrNull { it.screenContext == "RUNNING" || it.screenContext == "PAUSED" || it.screenContext == "WAITING" }
            ?.metadataJson
    }

    suspend fun deleteWorkflowCheckpoint(workflowId: String) {
        dao.deleteById(workflowId)
    }

    companion object {
        private const val MAX_VISUAL_REF_EDGE_PX = 192
        private const val MAX_VISUAL_REF_FILES = 80
        private const val VISUAL_REFS_SUBDIR = "ui_visual_refs"

        @Volatile
        private var instance: LavaMemoryStore? = null

        fun getInstance(context: Context): LavaMemoryStore {
            return instance ?: synchronized(this) {
                val appCtx = context.applicationContext
                instance ?: LavaMemoryStore(
                    dao = LavaMemoryDatabase.getInstance(appCtx).memoryDao(),
                    visualRefsDir = File(appCtx.filesDir, VISUAL_REFS_SUBDIR),
                ).also { instance = it }
            }
        }
    }
}
