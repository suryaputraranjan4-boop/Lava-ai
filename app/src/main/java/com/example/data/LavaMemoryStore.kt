package com.example.data

import android.content.Context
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
import java.util.Locale
import java.util.UUID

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
                    .fallbackToDestructiveMigration(dropAllTables = true)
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
}

/**
 * Local Room-backed persistent memory repository for LAVA.
 * Manages finalized conversation persistence (without streaming duplicates),
 * memory recall/search, learned UI selectors, reusable skills, and scroll calibration.
 */
class LavaMemoryStore private constructor(
    private val dao: LavaMemoryDao,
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
    ) {
        if (appPackage.isBlank() || targetQuery.isBlank()) return
        val id = LavaMemoryHelper.selectorStableId(appPackage, targetQuery)
        val existing = dao.getById(id)
        val prevCount = existing?.let {
            runCatching { JSONObject(it.metadataJson).optInt("successCount", 0) }.getOrDefault(0)
        } ?: 0
        val now = System.currentTimeMillis()
        val meta = JSONObject().apply {
            put("targetQuery", targetQuery.trim())
            viewIdResourceName?.let { put("viewId", it) }
            className?.let { put("className", it) }
            label?.let { put("label", it) }
            hintText?.let { put("hintText", it) }
            put("isSearchControl", isSearchControl)
            put("normCenterX", normCenterX.toDouble())
            put("normCenterY", normCenterY.toDouble())
            put("successCount", prevCount + 1)
        }
        val summary = buildString {
            append(targetQuery.trim())
            viewIdResourceName?.let { append(" [id=").append(it.substringAfterLast('/')).append(']') }
            label?.let { append(" \"").append(it.take(40)).append('"') }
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
                metadataJson = meta.toString(),
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
        )
    }

    suspend fun getLearnedSelectorsForApp(appPackage: String, limit: Int = 20): List<LearnedUiSelector> {
        if (appPackage.isBlank()) return emptyList()
        return dao.getSelectorsForApp(appPackage, limit).mapNotNull { record ->
            val meta = runCatching { JSONObject(record.metadataJson) }.getOrNull() ?: return@mapNotNull null
            LearnedUiSelector(
                id = record.id,
                appPackage = record.appPackage ?: return@mapNotNull null,
                screenContext = record.screenContext.orEmpty(),
                targetQuery = meta.optString("targetQuery", record.content),
                viewIdResourceName = meta.optString("viewId", "").ifBlank { null },
                className = meta.optString("className", "").ifBlank { null },
                label = meta.optString("label", "").ifBlank { null },
                hintText = meta.optString("hintText", "").ifBlank { null },
                isSearchControl = meta.optBoolean("isSearchControl", false),
                normCenterX = meta.optDouble("normCenterX", 0.5).toFloat(),
                normCenterY = meta.optDouble("normCenterY", 0.5).toFloat(),
                successCount = meta.optInt("successCount", 1),
                updatedAt = record.updatedAt,
            )
        }
    }

    suspend fun removeStaleSelector(selectorId: String) {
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

    companion object {
        @Volatile
        private var instance: LavaMemoryStore? = null

        fun getInstance(context: Context): LavaMemoryStore {
            return instance ?: synchronized(this) {
                instance ?: LavaMemoryStore(
                    LavaMemoryDatabase.getInstance(context.applicationContext).memoryDao()
                ).also { instance = it }
            }
        }
    }
}
