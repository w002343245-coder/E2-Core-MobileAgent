package com.agent.lite.memory

import java.text.Normalizer
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

/**
 * Clean-room open-source fallback compressor.
 * Guarantees safe identity-only selection when the closed-source engine is unavailable or reports an anomaly.
 * Never rewrites text; strictly preserves negation, active constraints, and pinned fragments.
 */
class BasicCompressor : CompressionProvider {

    override val providerName: String = "BasicCompressor"
    override val counterFingerprint: String = "utf8-bytes-div3:v1:estimate"
    override val isExactCounter: Boolean = false

    override fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        return (text.toByteArray(Charsets.UTF_8).size + 2) / 3
    }

    override fun segment(text: String): List<SegmentDraft> {
        require(text.isNotBlank()) { "empty source" }
        val flags = analyzeFlags(text)
        val bytes = text.toByteArray(Charsets.UTF_8).size
        return listOf(SegmentDraft(text = text, startByte = 0, endByte = bytes, flags = flags))
    }

    override fun analyzeFlags(text: String): Set<String> {
        val out = LinkedHashSet<String>()
        val lower = text.lowercase(Locale.ROOT)
        if (NEGATION_HINTS.any { lower.contains(it) }) out.add("negation")
        if (CONSTRAINT_HINTS.any { lower.contains(it) }) out.add("constraint")
        if (text.any { it.isDigit() }) out.add("number")
        return out
    }

    override fun extractTerms(text: String): Set<String> {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)
        val terms = LinkedHashSet<String>()
        val wordBuf = StringBuilder()
        for (i in normalized.indices) {
            val ch = normalized[i]
            if (ch in '\u4e00'..'\u9fff') {
                if (wordBuf.isNotEmpty()) {
                    terms.add(wordBuf.toString())
                    wordBuf.setLength(0)
                }
                terms.add(ch.toString())
                if (i + 1 < normalized.length && normalized[i + 1] in '\u4e00'..'\u9fff') {
                    terms.add(normalized.substring(i, i + 2))
                }
            } else if (ch.isLetterOrDigit() || ch == '_' || ch == '-') {
                wordBuf.append(ch)
            } else if (wordBuf.isNotEmpty()) {
                terms.add(wordBuf.toString())
                wordBuf.setLength(0)
            }
        }
        if (wordBuf.isNotEmpty()) terms.add(wordBuf.toString())
        return terms
    }

    override fun exactDedupeKey(text: String): String? = null

    override fun scoreFragment(
        fragment: MemoryFragmentRecord,
        nowEpochSeconds: Long,
        maxAccessCount: Long
    ): Double {
        val anchor = maxOf(fragment.createdAt, fragment.lastAccessAt)
        val age = maxOf(0L, nowEpochSeconds - anchor).toDouble()
        val tau = if (fragment.memoryType == MemoryMode.CONTEXT) 86400.0 else 30.0 * 86400.0
        val recency = exp(-age / tau)
        val freq = if (maxAccessCount > 0L) {
            ln(1.0 + fragment.accessCount.toDouble()) / ln(1.0 + maxAccessCount.toDouble())
        } else 0.0
        return 0.25 * recency + 0.15 * freq + 0.60 * fragment.importance
    }

    override fun compress(
        fragments: List<MemoryFragmentRecord>,
        tokenBudget: Int,
        policy: CompressionPolicy
    ): CompressionPlanResult {
        require(tokenBudget >= 0) { "Negative token budget" }
        val isContext = policy.mode == MemoryMode.CONTEXT

        fun formatFrag(f: MemoryFragmentRecord, zone: String = "history"): String =
            if (isContext) "[$zone/${f.role}] ${f.text}" else f.text

        val originalText = fragments.joinToString("\n") { formatFrag(it) }
        val originalTokens = estimateTokens(originalText)

        val mandatory = fragments.filter { f ->
            f.protectionLevel > 0 || f.isActiveConstraint || f.id in policy.pinnedIds
        }
        val mandatoryText = mandatory.joinToString("\n") { formatFrag(it, "state") }
        val requiredTokens = estimateTokens(mandatoryText)

        if (requiredTokens > tokenBudget) {
            return CompressionPlanResult(
                compressedText = "",
                originalTokens = originalTokens,
                compressedTokens = 0,
                losslessTokens = originalTokens,
                retainedFragmentIds = emptyList(),
                excludedFragmentIds = fragments.map { it.id },
                actions = emptyList(),
                validationStatus = "UNSATISFIED",
                status = "BUDGET_INFEASIBLE",
                protectedTokens = requiredTokens,
                counterId = counterFingerprint,
                exact = false,
                fallbackUsed = true
            )
        }

        val keptIds = HashSet<String>(mandatory.map { it.id })
        val nMax = fragments.maxOfOrNull { it.accessCount } ?: 0L

        val optional = fragments
            .filter { it.id !in keptIds }
            .sortedWith(
                compareBy<MemoryFragmentRecord> { if (it.id in policy.relevantIds) 0 else 1 }
                    .thenByDescending { scoreFragment(it, policy.nowEpochSeconds, nMax) }
            )

        for (cand in optional) {
            val trialIds = keptIds + cand.id
            val trialText = fragments
                .filter { it.id in trialIds }
                .joinToString("\n") { f ->
                    val z = if (f.id in mandatory.map { m -> m.id }) "state" else "history"
                    formatFrag(f, z)
                }
            if (estimateTokens(trialText) <= tokenBudget) {
                keptIds.add(cand.id)
            }
        }

        val finalList = fragments.filter { it.id in keptIds }
        val finalText = finalList.joinToString("\n") { f ->
            val z = if (f.protectionLevel > 0 || f.isActiveConstraint || f.id in policy.pinnedIds) "state" else "history"
            formatFrag(f, z)
        }
        val compressedTokens = estimateTokens(finalText)
        val retained = finalList.map { it.id }
        val excluded = fragments.filter { it.id !in keptIds }.map { it.id }

        return CompressionPlanResult(
            compressedText = finalText,
            originalTokens = originalTokens,
            compressedTokens = compressedTokens,
            losslessTokens = originalTokens,
            retainedFragmentIds = retained,
            excludedFragmentIds = excluded,
            actions = retained.map { id ->
                CompressionActionLog(rule = "basic-retain/v1", fragmentIds = listOf(id), versions = listOf(1))
            },
            validationStatus = "PASS",
            status = "OK",
            protectedTokens = requiredTokens,
            counterId = counterFingerprint,
            exact = false,
            fallbackUsed = true
        )
    }

    override fun validate(
        originalFragments: List<MemoryFragmentRecord>,
        result: CompressionPlanResult,
        tokenBudget: Int,
        pinnedIds: Set<String>
    ): Boolean {
        if (result.status == "BUDGET_INFEASIBLE") return true
        if (result.validationStatus != "PASS") return false
        if (result.compressedTokens > tokenBudget) return false
        val retainedSet = result.retainedFragmentIds.toSet()
        if (!retainedSet.containsAll(pinnedIds)) return false
        val protectedIds = originalFragments
            .filter { it.protectionLevel > 0 || it.isActiveConstraint }
            .map { it.id }
        return retainedSet.containsAll(protectedIds)
    }

    companion object {
        private val NEGATION_HINTS = listOf("不", "未", "无", "禁止", "不得", "not", "never", "cannot", "n't")
        private val CONSTRAINT_HINTS = listOf("必须", "务必", "禁止", "不得", "不要", "请勿", "记住", "must", "never", "do not")
    }
}
