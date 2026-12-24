package com.agent.lite.memory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.agent.lite.AppStorage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class MigrationReport(
    val migratedMemories: Int,
    val migratedMessages: Int,
    val alreadyMigrated: Int,
    val backupPath: String?,
    val integrityPassed: Boolean
)

data class SourceIngestSpec(
    val blockId: String,
    val sourceId: String,
    val text: String,
    val role: String,
    val nowEpochSeconds: Long,
    val mode: MemoryMode = MemoryMode.LONG_TERM,
    val protected: Boolean = false,
    val importance: Double? = null,
    val expectedRevision: Long? = null
)

/**
 * Dedicated SQLite storage engine (`e2_memory_lru.db`, schema v3) for E2 Core's Memory System.
 *
 * Separated physically from `agent_lite.db` to prevent `PRAGMA user_version` collisions,
 * enable single-file atomic backup/restore, and ensure API 26-37 SQLite compatibility
 * (replacing `json_each` with standard bound `IN (?,...)` queries).
 */
class MemoryStorage(
    private val context: Context,
    val dbName: String = DEFAULT_DB_NAME
) : SQLiteOpenHelper(context, dbName, null, SCHEMA_VERSION) {

    companion object {
        const val DEFAULT_DB_NAME = "e2_memory_lru.db"
        const val SCHEMA_VERSION = 3
        private const val MAX_COUNT = Long.MAX_VALUE
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        // SQLite application format header id
        db.execSQL("PRAGMA application_id = 1195723851")
        db.execSQL(
            """
            CREATE TABLE block (
                id TEXT PRIMARY KEY,
                revision INTEGER NOT NULL,
                summary TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE source (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                block_id TEXT NOT NULL REFERENCES block(id),
                source_id TEXT NOT NULL,
                raw TEXT NOT NULL,
                role TEXT NOT NULL,
                request_key TEXT NOT NULL,
                UNIQUE(block_id, source_id)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE fragment (
                id TEXT PRIMARY KEY,
                block_id TEXT NOT NULL REFERENCES block(id),
                text TEXT NOT NULL,
                memory_type TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                last_access_at INTEGER NOT NULL,
                access_count INTEGER NOT NULL,
                token_count INTEGER NOT NULL,
                importance REAL NOT NULL,
                confidence REAL NOT NULL,
                protection_level INTEGER NOT NULL,
                has_negation INTEGER NOT NULL,
                has_number INTEGER NOT NULL,
                has_time INTEGER NOT NULL,
                is_active_constraint INTEGER NOT NULL,
                version INTEGER NOT NULL,
                role TEXT NOT NULL,
                source_id TEXT NOT NULL,
                start_byte INTEGER NOT NULL,
                end_byte INTEGER NOT NULL,
                risk_flags TEXT NOT NULL,
                counter_id TEXT NOT NULL,
                archived INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(block_id, source_id) REFERENCES source(block_id, source_id)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX source_frag ON fragment(block_id, source_id, start_byte)")
        db.execSQL(
            """
            CREATE TABLE posting (
                block_id TEXT NOT NULL,
                term TEXT NOT NULL,
                fragment_id TEXT NOT NULL REFERENCES fragment(id),
                PRIMARY KEY(block_id, term, fragment_id)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX fragment_terms ON posting(fragment_id)")
        db.execSQL(
            """
            CREATE TABLE history (
                fragment_id TEXT NOT NULL REFERENCES fragment(id),
                version INTEGER NOT NULL,
                snapshot TEXT NOT NULL,
                PRIMARY KEY(fragment_id, version)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE usage (
                fragment_id TEXT NOT NULL REFERENCES fragment(id),
                kind TEXT NOT NULL,
                event TEXT NOT NULL,
                at INTEGER NOT NULL,
                PRIMARY KEY(fragment_id, kind, event)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE compression_run (
                id TEXT PRIMARY KEY,
                block_id TEXT NOT NULL REFERENCES block(id),
                revision INTEGER NOT NULL,
                mode TEXT NOT NULL,
                request TEXT NOT NULL,
                result TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE active_run (
                block_id TEXT REFERENCES block(id),
                mode TEXT NOT NULL,
                run_id TEXT REFERENCES compression_run(id),
                PRIMARY KEY(block_id, mode)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE exact_index (
                fragment_id TEXT PRIMARY KEY REFERENCES fragment(id),
                block_id TEXT NOT NULL,
                role TEXT NOT NULL,
                mode TEXT NOT NULL,
                digest BLOB NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX exact_bucket ON exact_index(block_id, role, mode, digest)")
        db.execSQL(
            """
            CREATE TABLE legacy_id_map (
                legacy_scope TEXT NOT NULL,
                legacy_id INTEGER NOT NULL,
                block_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                primary_fragment_id TEXT NOT NULL,
                migrated_at INTEGER NOT NULL,
                PRIMARY KEY(legacy_scope, legacy_id)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS compression_run (
                    id TEXT PRIMARY KEY,
                    block_id TEXT NOT NULL REFERENCES block(id),
                    revision INTEGER NOT NULL,
                    mode TEXT NOT NULL,
                    request TEXT NOT NULL,
                    result TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS active_run (
                    block_id TEXT REFERENCES block(id),
                    mode TEXT NOT NULL,
                    run_id TEXT REFERENCES compression_run(id),
                    PRIMARY KEY(block_id, mode)
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 3) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS exact_index (
                    fragment_id TEXT PRIMARY KEY REFERENCES fragment(id),
                    block_id TEXT NOT NULL,
                    role TEXT NOT NULL,
                    mode TEXT NOT NULL,
                    digest BLOB NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS exact_bucket ON exact_index(block_id, role, mode, digest)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS legacy_id_map (
                    legacy_scope TEXT NOT NULL,
                    legacy_id INTEGER NOT NULL,
                    block_id TEXT NOT NULL,
                    source_id TEXT NOT NULL,
                    primary_fragment_id TEXT NOT NULL,
                    migrated_at INTEGER NOT NULL,
                    PRIMARY KEY(legacy_scope, legacy_id)
                )
                """.trimIndent()
            )
        }
    }

    fun <T> inTransaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val result = block(db)
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    // --- Core Read Operations ---

    fun getFragment(fragmentId: String, includeArchived: Boolean = false): MemoryFragmentRecord? {
        val sql = if (includeArchived) {
            "SELECT * FROM fragment WHERE id = ?"
        } else {
            "SELECT * FROM fragment WHERE id = ? AND archived = 0"
        }
        readableDatabase.rawQuery(sql, arrayOf(fragmentId)).use { c ->
            return if (c.moveToFirst()) readFragmentRow(c) else null
        }
    }

    fun isArchived(fragmentId: String): Boolean {
        readableDatabase.rawQuery(
            "SELECT archived FROM fragment WHERE id = ?",
            arrayOf(fragmentId)
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) != 0 else false
        }
    }

    fun getBlockFragments(blockId: String, includeArchived: Boolean = false): List<MemoryFragmentRecord> {
        val archivedClause = if (includeArchived) "" else "AND f.archived = 0"
        val list = ArrayList<MemoryFragmentRecord>()
        readableDatabase.rawQuery(
            """
            SELECT f.* FROM source s
            JOIN fragment f ON s.block_id = f.block_id AND s.source_id = f.source_id
            WHERE s.block_id = ? $archivedClause
            ORDER BY s.seq ASC, f.start_byte ASC
            """.trimIndent(),
            arrayOf(blockId)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(readFragmentRow(c))
            }
        }
        return list
    }

    fun getBlockSummary(blockId: String): Pair<Long, String>? {
        readableDatabase.rawQuery(
            "SELECT revision, summary FROM block WHERE id = ?",
            arrayOf(blockId)
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) to c.getString(1) else null
        }
    }

    fun getFragmentHistory(fragmentId: String): List<FragmentVersionInfo> {
        val out = ArrayList<FragmentVersionInfo>()
        readableDatabase.rawQuery(
            "SELECT version, snapshot FROM history WHERE fragment_id = ? ORDER BY version DESC",
            arrayOf(fragmentId)
        ).use { c ->
            while (c.moveToNext()) {
                val ver = c.getInt(0)
                val snap = JSONObject(c.getString(1))
                out.add(
                    FragmentVersionInfo(
                        fragmentId = fragmentId,
                        version = ver,
                        text = snap.optString("text"),
                        updatedAt = snap.optLong("updated_at")
                    )
                )
            }
        }
        return out
    }

    /**
     * Inverted-index retrieval using standard SQL `IN (?,...)` parameters
     * (100% compatible with Android minSdk 26 SQLite without requiring JSON1 `json_each`).
     */
    fun queryByTerms(blockId: String, queryTerms: Set<String>, limit: Int = 10): List<String> {
        if (limit < 1 || queryTerms.isEmpty()) return emptyList()
        val sortedTerms = queryTerms.sorted()
        val placeholders = sortedTerms.joinToString(",") { "?" }
        val args = Array<String>(sortedTerms.size + 2) { idx ->
            when (idx) {
                0 -> blockId
                sortedTerms.size + 1 -> limit.toString()
                else -> sortedTerms[idx - 1]
            }
        }
        val ids = ArrayList<String>()
        readableDatabase.rawQuery(
            """
            SELECT p.fragment_id, COUNT(*) AS hits
            FROM posting p
            JOIN fragment f ON f.id = p.fragment_id
            JOIN source s ON s.block_id = f.block_id AND s.source_id = f.source_id
            WHERE p.block_id = ? AND f.archived = 0 AND p.term IN ($placeholders)
            GROUP BY p.fragment_id
            ORDER BY hits DESC, s.seq ASC, f.start_byte ASC
            LIMIT ?
            """.trimIndent(),
            args
        ).use { c ->
            while (c.moveToNext()) {
                ids.add(c.getString(0))
            }
        }
        return ids
    }

    // --- Incremental Write, Edit, Archive, Restore & Usage Tracking ---

    fun ingestMany(specs: List<SourceIngestSpec>, provider: CompressionProvider): List<List<String>> {
        if (specs.isEmpty()) return emptyList()
        return inTransaction { db ->
            val appended = LinkedHashMap<String, MutableList<String>>()
            val allIds = specs.map { spec ->
                ingestSingleInTx(db, appended, spec, provider)
            }
            for ((blockId, texts) in appended) {
                if (texts.isEmpty()) continue
                val joined = texts.joinToString("\n")
                db.execSQL(
                    """
                    UPDATE block
                    SET summary = CASE WHEN summary = '' THEN ? ELSE summary || char(10) || ? END
                    WHERE id = ?
                    """.trimIndent(),
                    arrayOf<Any>(joined, joined, blockId)
                )
            }
            allIds
        }
    }

    private fun ingestSingleInTx(
        db: SQLiteDatabase,
        appended: MutableMap<String, MutableList<String>>,
        spec: SourceIngestSpec,
        provider: CompressionProvider
    ): List<String> {
        require(spec.blockId.isNotBlank() && spec.sourceId.isNotBlank() && spec.role.isNotBlank()) {
            "invalid source metadata"
        }
        if (spec.importance != null) {
            require(spec.importance in 0.0..1.0) { "importance outside [0,1]" }
        }
        if (spec.text.isBlank()) {
            throw IllegalArgumentException("empty source")
        }

        val requestKey = computeRequestKey(spec)

        // Idempotent replay check: never re-segment or re-count unchanged source turns!
        db.rawQuery(
            "SELECT request_key FROM source WHERE block_id = ? AND source_id = ?",
            arrayOf(spec.blockId, spec.sourceId)
        ).use { c ->
            if (c.moveToFirst()) {
                val existingKey = c.getString(0)
                val isImmutableChatMsgSource = spec.mode == MemoryMode.CONTEXT && spec.sourceId.startsWith("msg_")
                if (existingKey != requestKey && !isImmutableChatMsgSource) {
                    throw MemoryVersionConflictException("source ID '${spec.sourceId}' reused for another input")
                }
                val existingIds = ArrayList<String>()
                db.rawQuery(
                    "SELECT id FROM fragment WHERE block_id = ? AND source_id = ? ORDER BY start_byte ASC",
                    arrayOf(spec.blockId, spec.sourceId)
                ).use { fc ->
                    while (fc.moveToNext()) existingIds.add(fc.getString(0))
                }
                return existingIds
            }
        }

        val drafts = provider.segment(spec.text)

        db.execSQL(
            "INSERT OR IGNORE INTO block(id, revision, summary) VALUES(?, 0, '')",
            arrayOf<Any>(spec.blockId)
        )

        if (spec.expectedRevision != null) {
            val curRev = queryBlockRevisionInTx(db, spec.blockId)
            if (curRev != spec.expectedRevision) {
                throw MemoryVersionConflictException("block revision changed ($curRev != ${spec.expectedRevision})")
            }
        }

        val sourceCv = ContentValues().apply {
            put("block_id", spec.blockId)
            put("source_id", spec.sourceId)
            put("raw", spec.text)
            put("role", spec.role)
            put("request_key", requestKey)
        }
        db.insertOrThrow("source", null, sourceCv)

        val ids = ArrayList<String>(drafts.size)
        for (draft in drafts) {
            val risk = draft.flags
            val active = spec.protected ||
                "active_task" in risk ||
                (spec.role == "user" && "constraint" in risk)
            val ruleImportance = when {
                active -> 1.0
                "state" in risk || "condition" in risk -> 0.7
                else -> 0.4
            }
            val fragId = computeDeterministicFragmentId(spec.blockId, spec.sourceId, draft.startByte)
            val item = MemoryFragmentRecord(
                id = fragId,
                blockId = spec.blockId,
                text = draft.text,
                memoryType = spec.mode,
                createdAt = spec.nowEpochSeconds,
                updatedAt = spec.nowEpochSeconds,
                lastAccessAt = 0L,
                accessCount = 0L,
                tokenCount = provider.estimateTokens(draft.text),
                importance = spec.importance ?: ruleImportance,
                confidence = 1.0,
                protectionLevel = if (active) 1 else 0,
                hasNegation = "negation" in risk,
                hasNumber = "number" in risk,
                hasTime = "time" in risk,
                isActiveConstraint = active,
                version = 1,
                role = spec.role,
                sourceId = spec.sourceId,
                startByte = draft.startByte,
                endByte = draft.endByte,
                riskFlags = risk.sorted().joinToString(","),
                counterId = provider.counterFingerprint
            )
            db.insertOrThrow("fragment", null, fragmentToContentValues(item, archived = false))
            indexFragmentInTx(db, item, provider)
            ids.add(item.id)
        }

        appended.getOrPut(spec.blockId) { ArrayList() }.addAll(drafts.map { it.text })
        db.execSQL("UPDATE block SET revision = revision + 1 WHERE id = ?", arrayOf<Any>(spec.blockId))
        return ids
    }

    fun editFragment(
        fragmentId: String,
        newText: String,
        expectedVersion: Int?,
        nowEpochSeconds: Long,
        provider: CompressionProvider
    ): MemoryFragmentRecord {
        require(newText.isNotBlank()) { "empty edit" }
        val risk = provider.analyzeFlags(newText)
        return inTransaction { db ->
            val old = queryFragmentInTx(db, fragmentId)
                ?: throw NoSuchElementException("Fragment not found: $fragmentId")
            if (expectedVersion != null && old.version != expectedVersion) {
                throw MemoryVersionConflictException("fragment version changed (${old.version} != $expectedVersion)")
            }
            val active = old.isActiveConstraint ||
                "active_task" in risk ||
                (old.role == "user" && "constraint" in risk)
            val updated = old.copy(
                text = newText,
                version = old.version + 1,
                updatedAt = maxOf(nowEpochSeconds, old.updatedAt),
                tokenCount = provider.estimateTokens(newText),
                counterId = provider.counterFingerprint,
                hasNegation = "negation" in risk,
                hasNumber = "number" in risk,
                hasTime = "time" in risk,
                riskFlags = risk.sorted().joinToString(","),
                isActiveConstraint = active,
                protectionLevel = maxOf(old.protectionLevel, if (active) 1 else 0)
            )
            replaceFragmentInTx(db, updated, archived = false, provider = provider)
            updated
        }
    }

    fun restoreFragmentVersion(
        fragmentId: String,
        targetVersion: Int,
        expectedVersion: Int?,
        nowEpochSeconds: Long,
        provider: CompressionProvider
    ): MemoryFragmentRecord {
        return inTransaction { db ->
            val current = queryFragmentInTx(db, fragmentId)
                ?: throw NoSuchElementException("Fragment not found: $fragmentId")
            if (expectedVersion != null && current.version != expectedVersion) {
                throw MemoryVersionConflictException("fragment version changed")
            }
            val snapshotJson = db.rawQuery(
                "SELECT snapshot FROM history WHERE fragment_id = ? AND version = ?",
                arrayOf(fragmentId, targetVersion.toString())
            ).use { c ->
                if (c.moveToFirst()) JSONObject(c.getString(0))
                else throw NoSuchElementException("Version $targetVersion not found for $fragmentId")
            }

            val restoredText = snapshotJson.getString("text")
            val risk = provider.analyzeFlags(restoredText)
            val restored = current.copy(
                text = restoredText,
                version = current.version + 1,
                updatedAt = maxOf(current.updatedAt, nowEpochSeconds),
                lastAccessAt = current.lastAccessAt,
                accessCount = current.accessCount,
                tokenCount = provider.estimateTokens(restoredText),
                counterId = provider.counterFingerprint,
                importance = snapshotJson.optDouble("importance", current.importance),
                protectionLevel = snapshotJson.optInt("protection_level", current.protectionLevel),
                hasNegation = "negation" in risk,
                hasNumber = "number" in risk,
                hasTime = "time" in risk,
                isActiveConstraint = snapshotJson.optBoolean("is_active_constraint", current.isActiveConstraint),
                riskFlags = risk.sorted().joinToString(",")
            )
            replaceFragmentInTx(db, restored, archived = false, provider = provider)
            restored
        }
    }

    fun setFragmentArchived(
        fragmentId: String,
        archived: Boolean,
        allowProtectedArchive: Boolean
    ): Boolean {
        return inTransaction { db ->
            val current = queryFragmentInTx(db, fragmentId) ?: return@inTransaction false
            if (archived && !allowProtectedArchive && (current.protectionLevel > 0 || current.isActiveConstraint)) {
                throw IllegalStateException("Protected constraint memory cannot be archived without explicit confirmation")
            }
            val cv = ContentValues().apply {
                put("archived", if (archived) 1 else 0)
            }
            db.update("fragment", cv, "id = ?", arrayOf(fragmentId))
            if (archived) {
                db.delete("posting", "fragment_id = ?", arrayOf(fragmentId))
                db.delete("exact_index", "fragment_id = ?", arrayOf(fragmentId))
            }
            rebuildBlockSummaryInTx(db, current.blockId)
            true
        }
    }

    fun archiveAllInBlock(blockId: String) {
        inTransaction { db ->
            val cv = ContentValues().apply { put("archived", 1) }
            db.update("fragment", cv, "block_id = ?", arrayOf(blockId))
            db.delete("posting", "block_id = ?", arrayOf(blockId))
            db.delete("exact_index", "block_id = ?", arrayOf(blockId))
            db.execSQL(
                "UPDATE block SET revision = revision + 1, summary = '' WHERE id = ?",
                arrayOf<Any>(blockId)
            )
        }
    }

    fun recordUsageEvent(
        fragmentId: String,
        kind: AccessEventKind,
        eventId: String,
        atEpochSeconds: Long
    ): Boolean {
        require(eventId.isNotBlank()) { "invalid usage event" }
        return inTransaction { db ->
            val cv = ContentValues().apply {
                put("fragment_id", fragmentId)
                put("kind", kind.wireName)
                put("event", eventId)
                put("at", atEpochSeconds)
            }
            val rowId = db.insertWithOnConflict("usage", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            val added = rowId != -1L
            if (added && kind == AccessEventKind.USED) {
                db.execSQL(
                    """
                    UPDATE fragment
                    SET last_access_at = MAX(last_access_at, ?),
                        access_count = CASE WHEN access_count < ? THEN access_count + 1 ELSE access_count END
                    WHERE id = ?
                    """.trimIndent(),
                    arrayOf<Any>(atEpochSeconds, MAX_COUNT, fragmentId)
                )
            }
            added
        }
    }

    // --- Compression Run Auditing, Activation & Rollback ---

    fun saveCompressionRun(
        runId: String,
        blockId: String,
        expectedRevision: Long,
        mode: MemoryMode,
        requestJson: String,
        plan: CompressionPlanResult
    ) {
        inTransaction { db ->
            val currentRev = queryBlockRevisionInTx(db, blockId)
            if (currentRev != expectedRevision) {
                throw MemoryVersionConflictException("block '$blockId' changed during compression planning ($currentRev != $expectedRevision)")
            }
            val cv = ContentValues().apply {
                put("id", runId)
                put("block_id", blockId)
                put("revision", expectedRevision)
                put("mode", mode.wireName)
                put("request", requestJson)
                put("result", serializePlanResult(plan.copy(runId = runId, blockId = blockId, revision = expectedRevision)))
            }
            db.insertOrThrow("compression_run", null, cv)

            // Only activate when compression succeeded; BUDGET_INFEASIBLE leaves previous active_run intact!
            if (plan.status == "OK" && plan.validationStatus == "PASS") {
                val activeCv = ContentValues().apply {
                    put("block_id", blockId)
                    put("mode", mode.wireName)
                    put("run_id", runId)
                }
                db.insertWithOnConflict("active_run", null, activeCv, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
    }

    fun getActiveCompressionRun(blockId: String, mode: MemoryMode): CompressionPlanResult? {
        readableDatabase.rawQuery(
            """
            SELECT r.result
            FROM active_run a
            JOIN compression_run r ON r.id = a.run_id
            JOIN block b ON b.id = a.block_id AND b.revision = r.revision
            WHERE a.block_id = ? AND a.mode = ?
            """.trimIndent(),
            arrayOf(blockId, mode.wireName)
        ).use { c ->
            return if (c.moveToFirst()) deserializePlanResult(c.getString(0)) else null
        }
    }

    fun restoreCompressionRun(runId: String): CompressionPlanResult {
        return inTransaction { db ->
            val raw = db.rawQuery(
                "SELECT result FROM compression_run WHERE id = ?",
                arrayOf(runId)
            ).use { c ->
                if (c.moveToFirst()) c.getString(0)
                else throw NoSuchElementException("Compression run not found: $runId")
            }
            val parsed = deserializePlanResult(raw)
            val currentRev = queryBlockRevisionInTx(db, parsed.blockId)
            if (currentRev != parsed.revision || parsed.status != "OK") {
                throw MemoryVersionConflictException("only successful plans for the current content revision can be activated")
            }
            val modeWire = db.rawQuery(
                "SELECT mode FROM compression_run WHERE id = ?",
                arrayOf(runId)
            ).use { c ->
                c.moveToFirst()
                c.getString(0)
            }
            val activeCv = ContentValues().apply {
                put("block_id", parsed.blockId)
                put("mode", modeWire)
                put("run_id", runId)
            }
            db.insertWithOnConflict("active_run", null, activeCv, SQLiteDatabase.CONFLICT_REPLACE)
            parsed
        }
    }

    fun findFragmentIdByLegacyId(scope: String, legacyId: Long): String? {
        readableDatabase.rawQuery(
            "SELECT primary_fragment_id FROM legacy_id_map WHERE legacy_scope = ? AND legacy_id = ?",
            arrayOf(scope, legacyId.toString())
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    // --- Safe Legacy Database Migration with Pre-Backup & Failure Recovery ---

    fun migrateFromLegacyStorage(
        legacyStorage: AppStorage,
        provider: CompressionProvider,
        globalBlockId: String = MemoryManager.GLOBAL_LONG_TERM_BLOCK
    ): MigrationReport {
        val targetDbFile = context.getDatabasePath(dbName)
        val backupFile = if (targetDbFile.exists()) {
            File(targetDbFile.parentFile, "$dbName.pre_migration.bak").also { bak ->
                runCatching { targetDbFile.copyTo(bak, overwrite = true) }
            }
        } else null

        // Also backup legacy agent_lite.db read-only before reading
        val legacyDbFile = context.getDatabasePath("agent_lite.db")
        if (legacyDbFile.exists()) {
            val legacyBak = File(legacyDbFile.parentFile, "agent_lite.db.pre_lru.bak")
            if (!legacyBak.exists()) {
                runCatching { legacyDbFile.copyTo(legacyBak, overwrite = false) }
            }
        }

        val legacyMemories = legacyStorage.getMemories()
        val legacySessions = legacyStorage.getSessions()

        try {
            var migratedMemCount = 0
            var alreadyMemCount = 0
            var migratedMsgCount = 0

            inTransaction { db ->
                val specs = ArrayList<SourceIngestSpec>()
                val pendingLegacyMap = ArrayList<Triple<Long, String, Long>>()

                // 1. Migrate cross-conversation memories (chronological order oldest -> newest)
                for (mem in legacyMemories.sortedBy { it.id }) {
                    val existing = db.rawQuery(
                        "SELECT primary_fragment_id FROM legacy_id_map WHERE legacy_scope = 'memories' AND legacy_id = ?",
                        arrayOf(mem.id.toString())
                    ).use { it.moveToFirst() }
                    if (existing) {
                        alreadyMemCount++
                        continue
                    }
                    if (mem.content.isBlank()) continue
                    val srcId = "legacy_mem_${mem.id}"
                    val epochSec = (mem.createdAt / 1000L).coerceAtLeast(1L)
                    specs.add(
                        SourceIngestSpec(
                            blockId = globalBlockId,
                            sourceId = srcId,
                            text = mem.content.trim(),
                            role = "user",
                            nowEpochSeconds = epochSec,
                            mode = MemoryMode.LONG_TERM,
                            protected = false
                        )
                    )
                    pendingLegacyMap.add(Triple(mem.id, srcId, epochSec))
                }

                val appended = LinkedHashMap<String, MutableList<String>>()
                for ((idx, spec) in specs.withIndex()) {
                    val fragIds = ingestSingleInTx(db, appended, spec, provider)
                    val (legacyId, srcId, ts) = pendingLegacyMap[idx]
                    if (fragIds.isNotEmpty()) {
                        val mapCv = ContentValues().apply {
                            put("legacy_scope", "memories")
                            put("legacy_id", legacyId)
                            put("block_id", globalBlockId)
                            put("source_id", srcId)
                            put("primary_fragment_id", fragIds.first())
                            put("migrated_at", ts)
                        }
                        db.insertWithOnConflict("legacy_id_map", null, mapCv, SQLiteDatabase.CONFLICT_REPLACE)
                        migratedMemCount++
                    }
                }

                // 2. Migrate historical conversation messages into session_<id> context blocks
                for (session in legacySessions) {
                    val sessionBlock = "session_${session.id}"
                    val messages = legacyStorage.getMessages(session.id)
                    for (msg in messages) {
                        val triple = ContextBuilder.toMemoryIngestTriple(msg) ?: continue
                        val alreadyMsg = db.rawQuery(
                            "SELECT 1 FROM legacy_id_map WHERE legacy_scope = 'messages' AND legacy_id = ?",
                            arrayOf(msg.id.toString())
                        ).use { it.moveToFirst() }
                        if (alreadyMsg) continue

                        val srcId = "msg_${triple.first}"
                        val epochSec = (msg.createdAt / 1000L).coerceAtLeast(1L)
                        val fragIds = ingestSingleInTx(
                            db = db,
                            appended = appended,
                            spec = SourceIngestSpec(
                                blockId = sessionBlock,
                                sourceId = srcId,
                                text = triple.third,
                                role = triple.second,
                                nowEpochSeconds = epochSec,
                                mode = MemoryMode.CONTEXT,
                                protected = false
                            ),
                            provider = provider
                        )
                        if (fragIds.isNotEmpty()) {
                            val mapCv = ContentValues().apply {
                                put("legacy_scope", "messages")
                                put("legacy_id", msg.id)
                                put("block_id", sessionBlock)
                                put("source_id", srcId)
                                put("primary_fragment_id", fragIds.first())
                                put("migrated_at", epochSec)
                            }
                            db.insertWithOnConflict("legacy_id_map", null, mapCv, SQLiteDatabase.CONFLICT_REPLACE)
                            migratedMsgCount++
                        }
                    }
                }

                for ((blockId, texts) in appended) {
                    if (texts.isEmpty()) continue
                    val joined = texts.joinToString("\n")
                    db.execSQL(
                        """
                        UPDATE block
                        SET summary = CASE WHEN summary = '' THEN ? ELSE summary || char(10) || ? END
                        WHERE id = ?
                        """.trimIndent(),
                        arrayOf<Any>(joined, joined, blockId)
                    )
                }
            }

            // 3. Post-migration integrity verification
            val nonBlankLegacyCount = legacyMemories.count { it.content.isNotBlank() }
            val activeFrags = getBlockFragments(globalBlockId, includeArchived = true)
            val mappedCount = readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM legacy_id_map WHERE legacy_scope = 'memories'",
                null
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

            val integrityOk = mappedCount >= nonBlankLegacyCount &&
                (nonBlankLegacyCount == 0 || activeFrags.isNotEmpty())

            if (!integrityOk) {
                throw IllegalStateException("Post-migration integrity verification failed ($mappedCount < $nonBlankLegacyCount)")
            }

            return MigrationReport(
                migratedMemories = migratedMemCount,
                migratedMessages = migratedMsgCount,
                alreadyMigrated = alreadyMemCount,
                backupPath = backupFile?.absolutePath,
                integrityPassed = true
            )
        } catch (e: Throwable) {
            // Automatic failure recovery from pre-migration backup file
            if (backupFile != null && backupFile.exists()) {
                runCatching {
                    close()
                    backupFile.copyTo(targetDbFile, overwrite = true)
                }
            }
            throw e
        }
    }

    // --- Internal SQLite Helpers ---

    private fun queryBlockRevisionInTx(db: SQLiteDatabase, blockId: String): Long {
        db.rawQuery("SELECT revision FROM block WHERE id = ?", arrayOf(blockId)).use { c ->
            if (!c.moveToFirst()) throw NoSuchElementException("Block not found: $blockId")
            return c.getLong(0)
        }
    }

    private fun queryFragmentInTx(db: SQLiteDatabase, fragmentId: String): MemoryFragmentRecord? {
        db.rawQuery("SELECT * FROM fragment WHERE id = ?", arrayOf(fragmentId)).use { c ->
            return if (c.moveToFirst()) readFragmentRow(c) else null
        }
    }

    private fun replaceFragmentInTx(
        db: SQLiteDatabase,
        item: MemoryFragmentRecord,
        archived: Boolean,
        provider: CompressionProvider
    ) {
        val cv = fragmentToContentValues(item, archived)
        cv.remove("id")
        db.update("fragment", cv, "id = ?", arrayOf(item.id))
        indexFragmentInTx(db, item, provider)
        rebuildBlockSummaryInTx(db, item.blockId)
    }

    private fun indexFragmentInTx(
        db: SQLiteDatabase,
        item: MemoryFragmentRecord,
        provider: CompressionProvider
    ) {
        // 1. Exact closed-statement deduplication index
        db.delete("exact_index", "fragment_id = ?", arrayOf(item.id))
        val exactKey = provider.exactDedupeKey(item.text)
        if (exactKey != null && item.protectionLevel == 0 && item.confidence == 1.0) {
            val digestBytes = MessageDigest.getInstance("SHA-256")
                .digest(exactKey.toByteArray(Charsets.UTF_8))
            val eCv = ContentValues().apply {
                put("fragment_id", item.id)
                put("block_id", item.blockId)
                put("role", item.role)
                put("mode", item.memoryType.wireName)
                put("digest", digestBytes)
            }
            db.insertOrThrow("exact_index", null, eCv)
        }

        // 2. Inverted search posting index
        db.delete("posting", "fragment_id = ?", arrayOf(item.id))
        for (term in provider.extractTerms(item.text).sorted()) {
            val pCv = ContentValues().apply {
                put("block_id", item.blockId)
                put("term", term)
                put("fragment_id", item.id)
            }
            db.insertWithOnConflict("posting", null, pCv, SQLiteDatabase.CONFLICT_IGNORE)
        }

        // 3. Immutable version history snapshot
        val hCv = ContentValues().apply {
            put("fragment_id", item.id)
            put("version", item.version)
            put("snapshot", serializeFragmentSnapshot(item))
        }
        db.insertWithOnConflict("history", null, hCv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun rebuildBlockSummaryInTx(db: SQLiteDatabase, blockId: String) {
        val texts = ArrayList<String>()
        db.rawQuery(
            """
            SELECT f.text FROM source s
            JOIN fragment f ON f.block_id = s.block_id AND f.source_id = s.source_id
            WHERE s.block_id = ? AND f.archived = 0
            ORDER BY s.seq ASC, f.start_byte ASC
            """.trimIndent(),
            arrayOf(blockId)
        ).use { c ->
            while (c.moveToNext()) texts.add(c.getString(0))
        }
        db.execSQL(
            "UPDATE block SET revision = revision + 1, summary = ? WHERE id = ?",
            arrayOf<Any>(texts.joinToString("\n"), blockId)
        )
    }

    private fun readFragmentRow(c: Cursor): MemoryFragmentRecord = MemoryFragmentRecord(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        blockId = c.getString(c.getColumnIndexOrThrow("block_id")),
        text = c.getString(c.getColumnIndexOrThrow("text")),
        memoryType = MemoryMode.fromWire(c.getString(c.getColumnIndexOrThrow("memory_type"))),
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
        updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
        lastAccessAt = c.getLong(c.getColumnIndexOrThrow("last_access_at")),
        accessCount = c.getLong(c.getColumnIndexOrThrow("access_count")),
        tokenCount = c.getInt(c.getColumnIndexOrThrow("token_count")),
        importance = c.getDouble(c.getColumnIndexOrThrow("importance")),
        confidence = c.getDouble(c.getColumnIndexOrThrow("confidence")),
        protectionLevel = c.getInt(c.getColumnIndexOrThrow("protection_level")),
        hasNegation = c.getInt(c.getColumnIndexOrThrow("has_negation")) != 0,
        hasNumber = c.getInt(c.getColumnIndexOrThrow("has_number")) != 0,
        hasTime = c.getInt(c.getColumnIndexOrThrow("has_time")) != 0,
        isActiveConstraint = c.getInt(c.getColumnIndexOrThrow("is_active_constraint")) != 0,
        version = c.getInt(c.getColumnIndexOrThrow("version")),
        role = c.getString(c.getColumnIndexOrThrow("role")),
        sourceId = c.getString(c.getColumnIndexOrThrow("source_id")),
        startByte = c.getInt(c.getColumnIndexOrThrow("start_byte")),
        endByte = c.getInt(c.getColumnIndexOrThrow("end_byte")),
        riskFlags = c.getString(c.getColumnIndexOrThrow("risk_flags")),
        counterId = c.getString(c.getColumnIndexOrThrow("counter_id"))
    )

    private fun fragmentToContentValues(item: MemoryFragmentRecord, archived: Boolean) = ContentValues().apply {
        put("id", item.id)
        put("block_id", item.blockId)
        put("text", item.text)
        put("memory_type", item.memoryType.wireName)
        put("created_at", item.createdAt)
        put("updated_at", item.updatedAt)
        put("last_access_at", item.lastAccessAt)
        put("access_count", item.accessCount)
        put("token_count", item.tokenCount)
        put("importance", item.importance)
        put("confidence", item.confidence)
        put("protection_level", item.protectionLevel)
        put("has_negation", if (item.hasNegation) 1 else 0)
        put("has_number", if (item.hasNumber) 1 else 0)
        put("has_time", if (item.hasTime) 1 else 0)
        put("is_active_constraint", if (item.isActiveConstraint) 1 else 0)
        put("version", item.version)
        put("role", item.role)
        put("source_id", item.sourceId)
        put("start_byte", item.startByte)
        put("end_byte", item.endByte)
        put("risk_flags", item.riskFlags)
        put("counter_id", item.counterId)
        put("archived", if (archived) 1 else 0)
    }

    private fun serializeFragmentSnapshot(item: MemoryFragmentRecord): String =
        JSONObject()
            .put("id", item.id)
            .put("block_id", item.blockId)
            .put("text", item.text)
            .put("memory_type", item.memoryType.wireName)
            .put("created_at", item.createdAt)
            .put("updated_at", item.updatedAt)
            .put("last_access_at", item.lastAccessAt)
            .put("access_count", item.accessCount)
            .put("token_count", item.tokenCount)
            .put("importance", item.importance)
            .put("confidence", item.confidence)
            .put("protection_level", item.protectionLevel)
            .put("has_negation", item.hasNegation)
            .put("has_number", item.hasNumber)
            .put("has_time", item.hasTime)
            .put("is_active_constraint", item.isActiveConstraint)
            .put("version", item.version)
            .put("role", item.role)
            .put("source_id", item.sourceId)
            .put("start_byte", item.startByte)
            .put("end_byte", item.endByte)
            .put("risk_flags", item.riskFlags)
            .put("counter_id", item.counterId)
            .toString()

    private fun serializePlanResult(plan: CompressionPlanResult): String {
        val actionsArr = JSONArray()
        for (a in plan.actions) {
            actionsArr.put(
                JSONObject()
                    .put("rule", a.rule)
                    .put("ids", JSONArray(a.fragmentIds))
                    .put("versions", JSONArray(a.versions))
                    .put("zone", a.zone)
                    .put("reason", a.reason)
                    .put("output", a.output)
            )
        }
        return JSONObject()
            .put("run_id", plan.runId)
            .put("block_id", plan.blockId)
            .put("revision", plan.revision)
            .put("compressed_text", plan.compressedText)
            .put("original_tokens", plan.originalTokens)
            .put("compressed_tokens", plan.compressedTokens)
            .put("lossless_tokens", plan.losslessTokens)
            .put("retained_fragment_ids", JSONArray(plan.retainedFragmentIds))
            .put("excluded_fragment_ids", JSONArray(plan.excludedFragmentIds))
            .put("compression_actions", actionsArr)
            .put("validation_status", plan.validationStatus)
            .put("status", plan.status)
            .put("protected_tokens", plan.protectedTokens)
            .put("counter_id", plan.counterId)
            .put("exact", plan.exact)
            .put("fallback_used", plan.fallbackUsed)
            .toString()
    }

    private fun deserializePlanResult(raw: String): CompressionPlanResult {
        val obj = JSONObject(raw)
        val retainedArr = obj.optJSONArray("retained_fragment_ids") ?: JSONArray()
        val excludedArr = obj.optJSONArray("excluded_fragment_ids") ?: JSONArray()
        val actArr = obj.optJSONArray("compression_actions") ?: JSONArray()

        val actions = List(actArr.length()) { i ->
            val a = actArr.getJSONObject(i)
            val idArr = a.optJSONArray("ids") ?: JSONArray()
            val verArr = a.optJSONArray("versions") ?: JSONArray()
            CompressionActionLog(
                rule = a.optString("rule"),
                fragmentIds = List(idArr.length()) { idx -> idArr.optString(idx) },
                versions = List(verArr.length()) { idx -> verArr.optInt(idx) },
                zone = if (a.isNull("zone")) null else a.optString("zone"),
                reason = if (a.isNull("reason")) null else a.optString("reason"),
                output = if (a.isNull("output")) null else a.optString("output")
            )
        }

        return CompressionPlanResult(
            runId = obj.optString("run_id"),
            blockId = obj.optString("block_id"),
            revision = obj.optLong("revision"),
            compressedText = obj.optString("compressed_text"),
            originalTokens = obj.optInt("original_tokens"),
            compressedTokens = obj.optInt("compressed_tokens"),
            losslessTokens = obj.optInt("lossless_tokens"),
            retainedFragmentIds = List(retainedArr.length()) { i -> retainedArr.optString(i) },
            excludedFragmentIds = List(excludedArr.length()) { i -> excludedArr.optString(i) },
            actions = actions,
            validationStatus = obj.optString("validation_status"),
            status = obj.optString("status"),
            protectedTokens = obj.optInt("protected_tokens"),
            counterId = obj.optString("counter_id"),
            exact = obj.optBoolean("exact"),
            fallbackUsed = obj.optBoolean("fallback_used", false)
        )
    }

    private fun computeRequestKey(spec: SourceIngestSpec): String {
        val arr = JSONArray()
            .put(spec.text)
            .put(spec.role)
            .put(spec.mode.wireName)
            .put(spec.protected)
            .put(spec.importance ?: JSONObject.NULL)
        return sha256Hex(arr.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * Matches Python `hashlib.sha256(json.dumps([block, source_id, draft.start_byte]).encode()).hexdigest()`
     * byte-for-byte (including Python json.dumps default `, ` separator).
     */
    private fun computeDeterministicFragmentId(block: String, sourceId: String, startByte: Int): String {
        val pyJsonList = "[${escapeJsonAscii(block)}, ${escapeJsonAscii(sourceId)}, $startByte]"
        return sha256Hex(pyJsonList.toByteArray(Charsets.UTF_8))
    }

    private fun escapeJsonAscii(s: String): String {
        val sb = StringBuilder(s.length + 4)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20 || ch.code > 0x7E) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(64)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }
}
