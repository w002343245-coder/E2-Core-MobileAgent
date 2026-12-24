package com.agent.lite.memory

import com.agent.lite.AppStorage
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Sole coordinator for E2 Core's memory lifecycle:
 * creation, incremental ingestion, retrieval, usage tracking, compression transactions,
 * version history rollback, and protection-aware archiving.
 */
class MemoryManager(
    private val storage: MemoryStorage,
    @Volatile var compressionProvider: CompressionProvider
) {

    companion object {
        const val GLOBAL_LONG_TERM_BLOCK = "global_long_term"
        fun sessionBlockId(sessionId: Long): String = "session_$sessionId"
    }

    fun ensureLegacyMigrated(legacyStorage: AppStorage): MigrationReport =
        storage.migrateFromLegacyStorage(
            legacyStorage = legacyStorage,
            provider = compressionProvider,
            globalBlockId = GLOBAL_LONG_TERM_BLOCK
        )

    /**
     * Segments input into semantic drafts via LRU-NLP and stores each non-duplicate semantic
     * fragment atomically in [GLOBAL_LONG_TERM_BLOCK] so LRU-NLP's cross-fragment deduplication,
     * subject enumeration merging, template rewriting, and LRU budget selection operate at
     * fine-grained fragment level when generating the Long-Term Summary.
     */
    fun createMemory(
        content: String,
        role: String = "user",
        protected: Boolean = false,
        importance: Double? = null,
        sourceId: String? = null,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): List<MemoryFragmentRecord> {
        val clean = content.trim()
        if (clean.isBlank()) return emptyList()

        val drafts = runCatching { compressionProvider.segment(clean) }
            .getOrElse { listOf(SegmentDraft(clean, 0, clean.toByteArray(Charsets.UTF_8).size, emptySet())) }

        val currentActive = storage.getBlockFragments(GLOBAL_LONG_TERM_BLOCK)
        val baseSource = sourceId ?: "mem_${nowEpochSeconds}_${UUID.randomUUID().toString().take(8)}"

        val specsToIngest = ArrayList<SourceIngestSpec>()
        val resultFragments = ArrayList<MemoryFragmentRecord>()

        for ((idx, draft) in drafts.withIndex()) {
            val draftText = draft.text.trim()
            if (draftText.isBlank()) continue
            val dup = currentActive.firstOrNull { it.text.trim().equals(draftText, ignoreCase = true) }
            if (dup != null) {
                storage.recordUsageEvent(
                    fragmentId = dup.id,
                    kind = AccessEventKind.USED,
                    eventId = "dup_${nowEpochSeconds}_${idx}_${UUID.randomUUID()}",
                    atEpochSeconds = nowEpochSeconds
                )
                storage.getFragment(dup.id)?.let { resultFragments.add(it) }
            } else {
                val atomicSourceId = if (drafts.size == 1) baseSource else "${baseSource}_seg$idx"
                specsToIngest.add(
                    SourceIngestSpec(
                        blockId = GLOBAL_LONG_TERM_BLOCK,
                        sourceId = atomicSourceId,
                        text = draftText,
                        role = role,
                        nowEpochSeconds = nowEpochSeconds,
                        mode = MemoryMode.LONG_TERM,
                        protected = protected,
                        importance = importance
                    )
                )
            }
        }

        if (specsToIngest.isNotEmpty()) {
            val newIds = storage.ingestMany(specsToIngest, compressionProvider).flatten()
            for (id in newIds) {
                storage.getFragment(id)?.let { resultFragments.add(it) }
            }
        }
        return resultFragments
    }

    /**
     * Builds or retrieves the cached hybrid [LongTermMemorySnapshot] combining:
     * - The persistent LRU-NLP compressed Long-Term Summary (incrementally updated only when block revision changes)
     * - All active semantic fragments and their exact mapping (`retained` / `merged` vs `standby` for query retrieval).
     */
    fun getLongTermMemorySnapshot(
        summaryBudgetTokens: Int,
        forceRecompress: Boolean = false,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): LongTermMemorySnapshot {
        val safeBudget = summaryBudgetTokens.coerceAtLeast(32)
        val fragments = listActiveLongTermMemories()
        val blockMeta = storage.getBlockSummary(GLOBAL_LONG_TERM_BLOCK)
        if (fragments.isEmpty() || blockMeta == null) {
            return LongTermMemorySnapshot(
                revision = blockMeta?.first ?: 0L,
                summaryBudgetTokens = safeBudget,
                fragments = emptyList()
            )
        }

        val currentRevision = blockMeta.first
        val rawTokens = compressionProvider.estimateFragmentsTokens(fragments)

        // Reuse persisted active_run if revision matches and compressed summary fits budget
        var plan = if (!forceRecompress) {
            storage.getActiveCompressionRun(GLOBAL_LONG_TERM_BLOCK, MemoryMode.LONG_TERM)
                ?.takeIf { it.status == "OK" && it.compressedTokens <= safeBudget }
        } else null

        if (plan == null) {
            plan = compressMemory(
                blockId = GLOBAL_LONG_TERM_BLOCK,
                budget = TokenBudget(inputLimit = safeBudget, reserved = 0),
                mode = MemoryMode.LONG_TERM,
                recentTurns = 0,
                query = "",
                nowEpochSeconds = nowEpochSeconds
            )
            // If protected constraints exceed safeBudget, expand gracefully to protectedTokens so constraints are never lost
            if (plan.status == "BUDGET_INFEASIBLE" && plan.protectedTokens > safeBudget) {
                plan = compressMemory(
                    blockId = GLOBAL_LONG_TERM_BLOCK,
                    budget = TokenBudget(inputLimit = plan.protectedTokens + 16, reserved = 0),
                    mode = MemoryMode.LONG_TERM,
                    recentTurns = 0,
                    query = "",
                    nowEpochSeconds = nowEpochSeconds
                )
            }
        }

        val retainedSet = plan.retainedFragmentIds.toSet()
        val standbySet = fragments.map { it.id }.filterNot { it in retainedSet }.toSet()

        // Extract exact rule mapping (e.g. exact/v1, feature-list/v1, project-intro/v1, retain/v1, exclude/v1)
        val ruleMap = HashMap<String, String>()
        for (act in plan.actions) {
            val r = act.rule
            for (fid in act.fragmentIds) {
                // Prioritize rewrite rule labels over generic retain/v1 so UI & audit know how fragment was merged
                val prev = ruleMap[fid]
                if (prev == null || prev == "retain/v1") {
                    ruleMap[fid] = r
                }
            }
        }

        return LongTermMemorySnapshot(
            revision = currentRevision,
            summaryRunId = plan.runId,
            compressedSummary = plan.compressedText,
            summaryTokens = plan.compressedTokens,
            rawTotalTokens = maxOf(rawTokens, plan.originalTokens),
            summaryBudgetTokens = safeBudget,
            retainedFragmentIds = retainedSet,
            standbyFragmentIds = standbySet,
            fragmentRuleMap = ruleMap,
            fragments = fragments
        )
    }

    /**
     * Incrementally ingests conversation messages into `session_<id>` block.
     * Already-ingested message IDs return in O(1) without re-segmenting or re-counting tokens.
     */
    fun ingestConversationMessages(
        sessionId: Long,
        messages: List<Triple<Long, String, String>>, // (messageId, role, text)
        protectedMessageIds: Set<Long> = emptySet(),
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): List<String> {
        val valid = messages.filter { (_, role, text) ->
            text.isNotBlank() && (role == "user" || role == "assistant")
        }
        if (valid.isEmpty()) return emptyList()

        val blockId = sessionBlockId(sessionId)
        val specs = valid.map { (msgId, role, text) ->
            SourceIngestSpec(
                blockId = blockId,
                sourceId = "msg_$msgId",
                text = text.trim(),
                role = role,
                nowEpochSeconds = nowEpochSeconds,
                mode = MemoryMode.CONTEXT,
                protected = msgId in protectedMessageIds
            )
        }
        return storage.ingestMany(specs, compressionProvider).flatten()
    }

    fun updateMemory(
        fragmentId: String,
        newContent: String,
        expectedVersion: Int? = null,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): MemoryFragmentRecord = storage.editFragment(
        fragmentId = fragmentId,
        newText = newContent.trim(),
        expectedVersion = expectedVersion,
        nowEpochSeconds = nowEpochSeconds,
        provider = compressionProvider
    )

    fun listActiveLongTermMemories(): List<MemoryFragmentRecord> =
        storage.getBlockFragments(GLOBAL_LONG_TERM_BLOCK, includeArchived = false)
            .sortedByDescending { maxOf(it.updatedAt, it.createdAt) }

    fun listBlockFragments(blockId: String, includeArchived: Boolean = false): List<MemoryFragmentRecord> =
        storage.getBlockFragments(blockId, includeArchived)

    fun getFragment(fragmentId: String, includeArchived: Boolean = false): MemoryFragmentRecord? =
        storage.getFragment(fragmentId, includeArchived)

    fun getFragmentHistory(fragmentId: String): List<FragmentVersionInfo> =
        storage.getFragmentHistory(fragmentId)

    /**
     * Retrieves relevant memory fragments by query terms and optionally records RETRIEVED events.
     */
    fun retrieveMemory(
        query: String,
        blockId: String = GLOBAL_LONG_TERM_BLOCK,
        limit: Int = 10,
        retrievalEventId: String? = null,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): List<MemoryFragmentRecord> {
        val terms = compressionProvider.extractTerms(query)
        if (terms.isEmpty()) return emptyList()
        val matchedIds = storage.queryByTerms(blockId, terms, limit)
        if (retrievalEventId != null && matchedIds.isNotEmpty()) {
            recordMemoryAccess(matchedIds, AccessEventKind.RETRIEVED, retrievalEventId, nowEpochSeconds)
        }
        return matchedIds.mapNotNull { storage.getFragment(it) }
    }

    fun recordMemoryAccess(
        fragmentIds: List<String>,
        kind: AccessEventKind,
        eventId: String,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ) {
        if (fragmentIds.isEmpty() || eventId.isBlank()) return
        for (id in fragmentIds) {
            runCatching {
                storage.recordUsageEvent(id, kind, eventId, nowEpochSeconds)
            }
        }
        compressionProvider.onAccessRecorded(fragmentIds, kind, eventId, nowEpochSeconds)
    }

    /**
     * Snapshot-isolated compression transaction with automatic validation & failure rollback.
     * If the block changed concurrently or budget is infeasible, the previous active run remains intact.
     */
    fun compressMemory(
        blockId: String,
        budget: TokenBudget,
        mode: MemoryMode = MemoryMode.LONG_TERM,
        recentTurns: Int = 4,
        query: String = "",
        pinnedIds: Set<String> = emptySet(),
        pinnedSources: Set<String> = emptySet(),
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): CompressionPlanResult {
        val summaryPair = storage.getBlockSummary(blockId)
            ?: return CompressionPlanResult(
                blockId = blockId,
                compressedText = "",
                originalTokens = 0,
                compressedTokens = 0,
                losslessTokens = 0,
                retainedFragmentIds = emptyList(),
                excludedFragmentIds = emptyList(),
                actions = emptyList(),
                validationStatus = "PASS",
                status = "OK",
                protectedTokens = 0,
                counterId = compressionProvider.counterFingerprint,
                exact = compressionProvider.isExactCounter
            )

        val snapshotRevision = summaryPair.first
        val fragments = storage.getBlockFragments(blockId, includeArchived = false)
        if (fragments.isEmpty()) {
            return CompressionPlanResult(
                blockId = blockId,
                revision = snapshotRevision,
                compressedText = "",
                originalTokens = 0,
                compressedTokens = 0,
                losslessTokens = 0,
                retainedFragmentIds = emptyList(),
                excludedFragmentIds = emptyList(),
                actions = emptyList(),
                validationStatus = "PASS",
                status = "OK",
                protectedTokens = 0,
                counterId = compressionProvider.counterFingerprint,
                exact = compressionProvider.isExactCounter
            )
        }

        val resolvedPinned = HashSet<String>(pinnedIds)
        if (pinnedSources.isNotEmpty()) {
            for (f in fragments) {
                if (f.sourceId in pinnedSources) resolvedPinned.add(f.id)
            }
        }

        val relevantHits = if (query.isNotBlank()) {
            storage.queryByTerms(blockId, compressionProvider.extractTerms(query), limit = 10).toSet()
        } else {
            emptySet()
        }

        val policy = CompressionPolicy(
            mode = mode,
            nowEpochSeconds = nowEpochSeconds,
            recentTurns = recentTurns,
            pinnedIds = resolvedPinned,
            relevantIds = relevantHits
        )

        val plan = compressionProvider.compress(
            fragments = fragments,
            tokenBudget = budget.available,
            policy = policy
        )

        val runId = UUID.randomUUID().toString().replace("-", "")
        val requestMeta = JSONObject()
            .put("provider", compressionProvider.providerName)
            .put("now", nowEpochSeconds)
            .put("input_limit", budget.inputLimit)
            .put("reserved", budget.reserved)
            .put("available", budget.available)
            .put("mode", mode.wireName)
            .put("recent_turns", recentTurns)
            .put("query", query)
            .put("pinned", JSONArray(resolvedPinned.sorted()))
            .toString()

        val finalized = plan.copy(
            runId = runId,
            blockId = blockId,
            revision = snapshotRevision
        )
        storage.saveCompressionRun(
            runId = runId,
            blockId = blockId,
            expectedRevision = snapshotRevision,
            mode = mode,
            requestJson = requestMeta,
            plan = finalized
        )
        return finalized
    }

    /**
     * Returns pre-compressed active plan when current revision matches and fits budget;
     * otherwise runs incremental compression (or safely falls back to previous active plan on failure).
     */
    fun getOrCompressBlock(
        blockId: String,
        budget: TokenBudget,
        mode: MemoryMode,
        recentTurns: Int = 4,
        query: String = "",
        pinnedIds: Set<String> = emptySet(),
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): CompressionPlanResult {
        if (query.isBlank() && pinnedIds.isEmpty()) {
            val cached = storage.getActiveCompressionRun(blockId, mode)
            if (cached != null && cached.status == "OK" && cached.compressedTokens <= budget.available) {
                return cached
            }
        }
        return try {
            val fresh = compressMemory(
                blockId = blockId,
                budget = budget,
                mode = mode,
                recentTurns = recentTurns,
                query = query,
                pinnedIds = pinnedIds,
                nowEpochSeconds = nowEpochSeconds
            )
            if (fresh.status == "OK") {
                fresh
            } else {
                // Safe rollback to last valid active run if budget became temporarily infeasible
                storage.getActiveCompressionRun(blockId, mode)?.takeIf {
                    it.compressedTokens <= budget.available
                } ?: fresh
            }
        } catch (_: MemoryVersionConflictException) {
            storage.getActiveCompressionRun(blockId, mode) ?: CompressionPlanResult(
                blockId = blockId,
                compressedText = "",
                originalTokens = 0,
                compressedTokens = 0,
                losslessTokens = 0,
                retainedFragmentIds = emptyList(),
                excludedFragmentIds = emptyList(),
                actions = emptyList(),
                validationStatus = "UNSATISFIED",
                status = "BUDGET_INFEASIBLE",
                protectedTokens = 0,
                counterId = compressionProvider.counterFingerprint,
                exact = compressionProvider.isExactCounter
            )
        }
    }

    /**
     * Archives (soft-deletes) a memory by fragment ID, 1-based index, or legacy numeric ID.
     * Obeys protection policy unless [forceOverrideProtection] is true (explicit user UI deletion).
     */
    fun archiveMemory(
        identifier: String,
        forceOverrideProtection: Boolean = false
    ): Boolean {
        val clean = identifier.trim()
        if (clean.isBlank()) return false

        // 1. Direct fragment SHA-256 ID match (or >= 8-char unique prefix match)
        storage.getFragment(clean, includeArchived = false)?.let { frag ->
            return storage.setFragmentArchived(frag.id, archived = true, allowProtectedArchive = forceOverrideProtection)
        }
        if (clean.length >= 8) {
            val prefixMatch = listActiveLongTermMemories().firstOrNull { it.id.startsWith(clean, ignoreCase = true) }
            if (prefixMatch != null) {
                return storage.setFragmentArchived(
                    prefixMatch.id,
                    archived = true,
                    allowProtectedArchive = forceOverrideProtection
                )
            }
        }

        // 2. Legacy numeric ID mapping or 1-based display index fallback for LLM tool calls
        val numericId = clean.toLongOrNull()
        if (numericId != null) {
            storage.findFragmentIdByLegacyId("memories", numericId)?.let { mappedId ->
                return storage.setFragmentArchived(mappedId, archived = true, allowProtectedArchive = forceOverrideProtection)
            }
            val activeList = listActiveLongTermMemories()
            val idx = (numericId - 1L).toInt()
            if (idx in activeList.indices) {
                return storage.setFragmentArchived(
                    activeList[idx].id,
                    archived = true,
                    allowProtectedArchive = forceOverrideProtection
                )
            }
        }
        return false
    }

    fun restoreMemory(
        fragmentId: String,
        targetVersion: Int? = null,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): MemoryFragmentRecord? {
        if (storage.isArchived(fragmentId)) {
            storage.setFragmentArchived(fragmentId, archived = false, allowProtectedArchive = true)
        }
        return if (targetVersion != null) {
            storage.restoreFragmentVersion(
                fragmentId = fragmentId,
                targetVersion = targetVersion,
                expectedVersion = null,
                nowEpochSeconds = nowEpochSeconds,
                provider = compressionProvider
            )
        } else {
            storage.getFragment(fragmentId, includeArchived = false)
        }
    }

    fun restoreCompressionRun(runId: String): CompressionPlanResult =
        storage.restoreCompressionRun(runId)

    fun archiveAllLongTermMemories() {
        storage.archiveAllInBlock(GLOBAL_LONG_TERM_BLOCK)
    }

    fun close() {
        storage.close()
    }
}
