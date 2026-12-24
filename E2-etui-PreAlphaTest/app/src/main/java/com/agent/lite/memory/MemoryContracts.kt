package com.agent.lite.memory

/**
 * Open-source Memory System contracts for E2 Core.
 * Business logic depends strictly on these interfaces and models, never on proprietary internals.
 */
enum class MemoryMode(val wireName: String) {
    LONG_TERM("long_term"),
    CONTEXT("context");

    companion object {
        fun fromWire(value: String): MemoryMode =
            if (value == "context") CONTEXT else LONG_TERM
    }
}

enum class AccessEventKind(val wireName: String) {
    RETRIEVED("retrieved"),
    USED("used")
}

data class MemoryFragmentRecord(
    val id: String,
    val blockId: String,
    val text: String,
    val memoryType: MemoryMode,
    val createdAt: Long,
    val updatedAt: Long,
    val lastAccessAt: Long,
    val accessCount: Long,
    val tokenCount: Int,
    val importance: Double,
    val confidence: Double,
    val protectionLevel: Int,
    val hasNegation: Boolean,
    val hasNumber: Boolean,
    val hasTime: Boolean,
    val isActiveConstraint: Boolean,
    val version: Int,
    val role: String,
    val sourceId: String,
    val startByte: Int,
    val endByte: Int,
    val riskFlags: String,
    val counterId: String
)

data class SegmentDraft(
    val text: String,
    val startByte: Int,
    val endByte: Int,
    val flags: Set<String>
)

data class FragmentVersionInfo(
    val fragmentId: String,
    val version: Int,
    val text: String,
    val updatedAt: Long
)

/**
 * Hybrid Long-Term Memory state combining:
 * 1) Persistent LRU-NLP compressed global summary (`compressedSummary`)
 * 2) Atomic semantic memory fragments (`fragments`) with explicit Summary <-> Fragment mapping.
 */
data class LongTermMemorySnapshot(
    val revision: Long = 0L,
    val summaryRunId: String = "",
    val compressedSummary: String = "",
    val summaryTokens: Int = 0,
    val rawTotalTokens: Int = 0,
    val summaryBudgetTokens: Int = 512,
    val retainedFragmentIds: Set<String> = emptySet(),
    val standbyFragmentIds: Set<String> = emptySet(),
    val fragmentRuleMap: Map<String, String> = emptyMap(),
    val fragments: List<MemoryFragmentRecord> = emptyList()
)

data class TokenBudget(
    val inputLimit: Int,
    val reserved: Int = 0
) {
    val available: Int
        get() {
            require(reserved in 0..inputLimit) { "Reserved tokens ($reserved) must be within [0, $inputLimit]" }
            return inputLimit - reserved
        }
}

data class CompressionPolicy(
    val mode: MemoryMode = MemoryMode.LONG_TERM,
    val nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    val recentTurns: Int = 4,
    val pinnedIds: Set<String> = emptySet(),
    val relevantIds: Set<String> = emptySet(),
    val enableMerge: Boolean = true,
    val enableTemplates: Boolean = true
)

data class CompressionActionLog(
    val rule: String,
    val fragmentIds: List<String>,
    val versions: List<Int>,
    val zone: String? = null,
    val reason: String? = null,
    val output: String? = null
)

data class CompressionPlanResult(
    val runId: String = "",
    val blockId: String = "",
    val revision: Long = 0L,
    val compressedText: String,
    val originalTokens: Int,
    val compressedTokens: Int,
    val losslessTokens: Int,
    val retainedFragmentIds: List<String>,
    val excludedFragmentIds: List<String>,
    val actions: List<CompressionActionLog>,
    val validationStatus: String,
    val status: String, // "OK" | "BUDGET_INFEASIBLE"
    val protectedTokens: Int,
    val counterId: String,
    val exact: Boolean,
    val fallbackUsed: Boolean = false
)

class MemoryVersionConflictException(message: String) : IllegalStateException(message)

/**
 * Stable Compression Provider interface isolating the compression algorithm from E2 Core.
 * Implementations MUST be stateless with respect to SQLite and MUST NEVER mutate or delete stored memories.
 */
interface CompressionProvider {
    val providerName: String
    val counterFingerprint: String
    val isExactCounter: Boolean

    fun estimateTokens(text: String): Int

    fun estimateFragmentsTokens(fragments: List<MemoryFragmentRecord>): Int =
        if (fragments.isEmpty()) 0 else estimateTokens(fragments.joinToString("\n") { it.text })

    fun segment(text: String): List<SegmentDraft>

    fun analyzeFlags(text: String): Set<String>

    fun extractTerms(text: String): Set<String>

    fun exactDedupeKey(text: String): String?

    fun scoreFragment(
        fragment: MemoryFragmentRecord,
        nowEpochSeconds: Long,
        maxAccessCount: Long
    ): Double

    /**
     * Notifies the provider of an access event (stateless providers may treat as no-op;
     * persistent usage tracking is owned by MemoryManager + MemoryStorage).
     */
    fun onAccessRecorded(fragmentIds: List<String>, kind: AccessEventKind, eventId: String, atEpochSeconds: Long) {}

    fun compress(
        fragments: List<MemoryFragmentRecord>,
        tokenBudget: Int,
        policy: CompressionPolicy
    ): CompressionPlanResult

    fun validate(
        originalFragments: List<MemoryFragmentRecord>,
        result: CompressionPlanResult,
        tokenBudget: Int,
        pinnedIds: Set<String> = emptySet()
    ): Boolean
}
