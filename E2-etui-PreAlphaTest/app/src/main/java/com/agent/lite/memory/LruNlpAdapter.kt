package com.agent.lite.memory

import android.content.Context
import com.e2core.lrunlp.api.LruCompressionPolicy
import com.e2core.lrunlp.api.LruFragment
import com.e2core.lrunlp.api.LruMode
import com.e2core.lrunlp.api.LruNlpEngine
import java.io.InputStream

/**
 * Isolating Adapter bridging E2 Core's open-source [CompressionProvider] interface
 * to the standalone closed-source [LruNlpEngine].
 *
 * Guarantees:
 * - Zero proprietary algorithm internals leak to callers.
 * - Any runtime anomaly or invariant failure degrades transparently to [BasicCompressor]
 *   without crashing the Android Agent or losing protected constraints.
 */
class LruNlpAdapter(
    private val engine: LruNlpEngine,
    private val fallback: BasicCompressor = BasicCompressor()
) : CompressionProvider {

    override val providerName: String = "LRU-NLP/${engine.version}"
    override val counterFingerprint: String get() = engine.tokenCounter.fingerprint
    override val isExactCounter: Boolean get() = engine.tokenCounter.exact

    override fun estimateTokens(text: String): Int =
        try {
            engine.tokenCounter.count(text)
        } catch (_: Throwable) {
            fallback.estimateTokens(text)
        }

    override fun segment(text: String): List<SegmentDraft> =
        try {
            engine.segment(text).map { d ->
                SegmentDraft(
                    text = d.text,
                    startByte = d.startByte,
                    endByte = d.endByte,
                    flags = d.flags
                )
            }
        } catch (_: Throwable) {
            fallback.segment(text)
        }

    override fun analyzeFlags(text: String): Set<String> =
        try {
            engine.analyzeFlags(text)
        } catch (_: Throwable) {
            fallback.analyzeFlags(text)
        }

    override fun extractTerms(text: String): Set<String> =
        try {
            engine.extractIndexTerms(text)
        } catch (_: Throwable) {
            fallback.extractTerms(text)
        }

    override fun exactDedupeKey(text: String): String? =
        try {
            engine.exactDedupeKey(text)
        } catch (_: Throwable) {
            null
        }

    override fun scoreFragment(
        fragment: MemoryFragmentRecord,
        nowEpochSeconds: Long,
        maxAccessCount: Long
    ): Double =
        try {
            engine.scorePriority(fragment.toLru(), nowEpochSeconds, maxAccessCount)
        } catch (_: Throwable) {
            fallback.scoreFragment(fragment, nowEpochSeconds, maxAccessCount)
        }

    override fun compress(
        fragments: List<MemoryFragmentRecord>,
        tokenBudget: Int,
        policy: CompressionPolicy
    ): CompressionPlanResult {
        if (tokenBudget < 0) {
            throw IllegalArgumentException("tokenBudget must be non-negative")
        }
        return try {
            val lruFragments = fragments.map { it.toLru() }
            val lruPolicy = LruCompressionPolicy(
                mode = if (policy.mode == MemoryMode.CONTEXT) LruMode.CONTEXT else LruMode.LONG_TERM,
                nowEpochSeconds = policy.nowEpochSeconds,
                recentTurns = policy.recentTurns,
                pinnedIds = policy.pinnedIds,
                relevantIds = policy.relevantIds,
                enableMerge = policy.enableMerge,
                enableProjectIntroTemplate = policy.enableTemplates
            )
            val out = engine.compress(lruFragments, tokenBudget, lruPolicy)
            if (out.deletedFragmentIds.isNotEmpty()) {
                // Enforce strict non-destructive rule: algorithm may NEVER request raw deletion
                return fallback.compress(fragments, tokenBudget, policy)
            }
            val mapped = CompressionPlanResult(
                compressedText = out.compressedText,
                originalTokens = out.originalTokens,
                compressedTokens = out.compressedTokens,
                losslessTokens = out.losslessTokens,
                retainedFragmentIds = out.retainedFragmentIds,
                excludedFragmentIds = out.excludedFragmentIds,
                actions = out.actions.map { a ->
                    CompressionActionLog(
                        rule = a.rule,
                        fragmentIds = a.ids,
                        versions = a.versions,
                        zone = a.zone,
                        reason = a.reason,
                        output = a.output
                    )
                },
                validationStatus = out.validationStatus,
                status = out.status,
                protectedTokens = out.protectedTokens,
                counterId = out.counterId,
                exact = out.exact,
                fallbackUsed = false
            )
            if (validate(fragments, mapped, tokenBudget, policy.pinnedIds)) {
                mapped
            } else {
                fallback.compress(fragments, tokenBudget, policy)
            }
        } catch (_: Throwable) {
            fallback.compress(fragments, tokenBudget, policy)
        }
    }

    override fun validate(
        originalFragments: List<MemoryFragmentRecord>,
        result: CompressionPlanResult,
        tokenBudget: Int,
        pinnedIds: Set<String>
    ): Boolean {
        if (result.status == "BUDGET_INFEASIBLE") {
            return result.compressedText.isEmpty() && result.protectedTokens > tokenBudget
        }
        if (result.status != "OK" || result.validationStatus != "PASS") return false
        if (result.compressedTokens > tokenBudget) return false
        if (estimateTokens(result.compressedText) > tokenBudget) return false

        val retainedSet = result.retainedFragmentIds.toSet()
        if (!retainedSet.containsAll(pinnedIds)) return false

        // Verify every protected / active-constraint / negation-protected fragment is retained verbatim
        for (frag in originalFragments) {
            if (frag.protectionLevel > 0 || frag.isActiveConstraint || frag.id in pinnedIds) {
                if (frag.id !in retainedSet) return false
                // Protected fragments must never have their negation or literal text rewritten
                if (!result.compressedText.contains(frag.text.trim())) return false
            }
        }
        return true
    }

    private fun MemoryFragmentRecord.toLru(): LruFragment = LruFragment(
        id = id,
        blockId = blockId,
        text = text,
        memoryType = if (memoryType == MemoryMode.CONTEXT) LruMode.CONTEXT else LruMode.LONG_TERM,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastAccessAt = lastAccessAt,
        accessCount = accessCount,
        tokenCount = tokenCount,
        importance = importance,
        confidence = confidence,
        protectionLevel = protectionLevel,
        hasNegation = hasNegation,
        hasNumber = hasNumber,
        hasTime = hasTime,
        isActiveConstraint = isActiveConstraint,
        version = version,
        role = role,
        sourceId = sourceId,
        startByte = startByte,
        endByte = endByte,
        riskFlags = riskFlags,
        counterId = counterId
    )

    companion object {
        fun createFromAndroidAssets(context: Context): LruNlpAdapter {
            val engine = LruNlpEngine.createExactOrFallback {
                context.assets.open(LruNlpEngine.ASSET_VOCAB_NAME)
            }
            return LruNlpAdapter(engine)
        }

        fun createFromStream(vocabStreamProvider: () -> InputStream): LruNlpAdapter {
            val engine = LruNlpEngine.createExactOrFallback(vocabStreamProvider)
            return LruNlpAdapter(engine)
        }
    }
}
