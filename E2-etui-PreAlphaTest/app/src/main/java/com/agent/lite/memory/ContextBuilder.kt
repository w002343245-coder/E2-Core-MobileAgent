package com.agent.lite.memory

import com.agent.lite.AppSettings
import com.agent.lite.AttachmentHelper
import com.agent.lite.AttachmentKind
import com.agent.lite.ChatMessage
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class AssembledContextResult(
    val openAiMessages: JSONArray,
    val totalEstimatedTokens: Int,
    val tokenBudgetLimit: Int,
    val systemTokens: Int,
    val taskStateTokens: Int,
    val recentConversationTokens: Int,
    val longTermSummaryTokens: Int = 0,
    val longTermFragmentTokens: Int = 0,
    val longTermMemoryTokens: Int,
    val historicalCompressedTokens: Int,
    val usedLongTermFragmentIds: List<String>,
    val usedHistoricalFragmentIds: List<String>,
    val compressedHistoryPreview: String,
    val degradationNotes: List<String>
)

/**
 * Independent five-zone Context Builder separated from the LRU-NLP compression engine.
 *
 * Strictly enforces zone hierarchy & protection invariants:
 * 1. System Instructions (Read-only, never modified or compressed by LRU-NLP)
 * 2. Current Task State (Current user prompt + active tool call/result chain — protected)
 * 3. Recent Conversation (Whole-turn raw recent messages preserving tool_calls <-> tool pairing)
 * 4. Relevant Long-Term Memory (Query-retrieved & compressed within long-term sub-budget)
 * 5. Compressed Historical Context (Evicted earlier session turns compressed offline by LRU-NLP)
 */
class ContextBuilder(
    private val memoryManager: MemoryManager
) {

    fun buildContext(
        sessionId: Long,
        settings: AppSettings,
        mcpPromptInjection: String,
        fullSessionHistory: List<ChatMessage>,
        requestEventId: String = UUID.randomUUID().toString(),
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
        tools: JSONArray = JSONArray()
    ): AssembledContextResult {
        val provider = memoryManager.compressionProvider
        // Codex: distinguish a soft working budget from an explicitly selected model window.
        val capacity = settings.availableInputTokens()
        require(capacity > 0) { "模型窗口不足，请降低最大输出长度或核对窗口设置。" }
        val totalBudget = minOf(settings.contextTokenBudget.coerceAtLeast(512), capacity)
        val retrievalLimit = if (totalBudget >= 32000) 20 else 10
        val degradationNotes = ArrayList<String>()

        // --- Zone 1: Protected System Instructions (NEVER sent through LRU-NLP) ---
        val baseSystemInstruction = buildProtectedSystemInstructions(settings, mcpPromptInjection)
        val schemaTokens = if (tools.length() == 0) 0 else provider.estimateTokens(tools.toString()) + 8
        val baseCost = provider.estimateTokens(baseSystemInstruction) + 8 + schemaTokens

        // --- Split History into: [Earlier History] | [Recent Turns] | [Current Task State] ---
        val cleanHistory = trimLeadingOrphanToolMessages(fullSessionHistory)
        val currentTurnStartIdx = cleanHistory.indexOfLast { it.role == "user" }

        val activeTurn: List<ChatMessage>
        val priorMessages: List<ChatMessage>
        if (currentTurnStartIdx >= 0) {
            activeTurn = cleanHistory.subList(currentTurnStartIdx, cleanHistory.size)
            priorMessages = cleanHistory.subList(0, currentTurnStartIdx)
        } else {
            activeTurn = cleanHistory
            priorMessages = emptyList()
        }

        // Codex: compact only the outgoing view. SQLite retains the complete tool results.
        val currentTaskMessages = if (settings.compressEnabled && activeTurn.any { it.role == "tool" }) {
            fitActiveTask(provider, sanitizeMessageSequence(activeTurn), totalBudget - baseCost, degradationNotes)
        } else activeTurn
        val taskNotice = if (degradationNotes.any { it.startsWith("task_compacted") }) {
            "\nEarlier tool steps were condensed. Verify prior effects before repeating actions."
        } else ""
        val systemTokens = baseCost + provider.estimateTokens(taskNotice)
        val currentQuery = currentTaskMessages.firstOrNull { it.role == "user" }?.content.orEmpty()

        // --- Zone 2: Protected Current Task State (Current user instruction + active tool loop) ---
        val taskStateTokens = estimateMessagesTokens(provider, currentTaskMessages, active = true)
        val mandatoryCost = systemTokens + taskStateTokens
        // Codex: reserve the framing actually used in the final prompt before packing fragments.
        val memoryHeader = "\n\n【相关跨对话长期记忆 (Relevant Long-Term Memory)】\n"
        val summaryHeader = "[长期记忆全局摘要]\n"
        val recallHeader = "[当前话题关联记忆片段]\n"
        val historyHeader = "\n\n【已压缩历史上下文】\n"
        val framing = if (settings.crossMemoryEnabled) {
            provider.estimateTokens(memoryHeader + summaryHeader + "\n\n" + recallHeader)
        } else 0
        var remainingBudget = (totalBudget - mandatoryCost - framing).coerceAtLeast(0)
        if (mandatoryCost > totalBudget) {
            degradationNotes.add("mandatory_system_and_task_exceed_target_budget($mandatoryCost>$totalBudget)")
        }

        // --- Partition Prior Messages into Complete User-Anchored Turns ---
        val priorTurns = groupIntoCompleteTurns(priorMessages)

        // Reserve budget share when historical or long-term memory exists so recent raw turns don't starve memories
        val hasLongTermCandidates = settings.crossMemoryEnabled
        val maxRecentBudget = if (settings.compressEnabled) {
            (remainingBudget * 0.60).toInt()
        } else {
            remainingBudget
        }

        // --- Zone 3: Recent Conversation (Admit whole turns backward purely by Token Budget, no message-count cap) ---
        val admittedRecentTurns = ArrayList<List<ChatMessage>>()
        var recentTokens = 0

        for (turn in priorTurns.asReversed()) {
            val turnTokens = estimateMessagesTokens(provider, turn)
            if (recentTokens + turnTokens <= maxRecentBudget || (!settings.compressEnabled && recentTokens + turnTokens <= remainingBudget)) {
                admittedRecentTurns.add(0, turn)
                recentTokens += turnTokens
            } else {
                degradationNotes.add("recent_window_shrunk_turn_moved_to_history")
                break
            }
        }
        remainingBudget = (remainingBudget - recentTokens).coerceAtLeast(0)

        val admittedRecentMessages = admittedRecentTurns.flatten()
        val evictedTurnCount = priorTurns.size - admittedRecentTurns.size
        val evictedHistoricalMessages = if (evictedTurnCount > 0) {
            priorTurns.subList(0, evictedTurnCount).flatten()
        } else {
            emptyList()
        }

        // --- Zone 4: Hybrid Long-Term Memory (4A: LRU-NLP Summary + 4B: Retrieved Fragments) ---
        var longTermSummaryText = ""
        var longTermFragmentsText = ""
        var ltSummaryTokens = 0
        var ltFragmentTokens = 0
        val usedLongTermIds = LinkedHashSet<String>()

        if (hasLongTermCandidates && remainingBudget >= 24) {
            // Codex: let long-term retrieval grow to 8K in larger working windows.
            val share = (totalBudget / 8).coerceAtMost(8192)
            val ltTotalAllowance = if (evictedHistoricalMessages.isNotEmpty() && settings.compressEnabled) {
                minOf(maxOf(1280, share), maxOf(160, remainingBudget / 2), remainingBudget)
            } else minOf(maxOf(1792, share), remainingBudget)

            // 4A. Global Long-Term Summary compressed by LRU-NLP
            val desiredSummaryBudget = minOf(
                settings.longTermSummaryBudget.coerceAtLeast(64),
                maxOf(64, (ltTotalAllowance * 65) / 100)
            ).coerceAtMost(ltTotalAllowance)

            val snapshot = memoryManager.getLongTermMemorySnapshot(
                summaryBudgetTokens = desiredSummaryBudget,
                forceRecompress = false,
                nowEpochSeconds = nowEpochSeconds
            )

            var activeSummaryRetainedIds: Set<String> = emptySet()
            if (snapshot.fragments.isNotEmpty()) {
                if (snapshot.compressedSummary.isNotBlank() && snapshot.summaryTokens <= ltTotalAllowance) {
                    longTermSummaryText = snapshot.compressedSummary
                    ltSummaryTokens = snapshot.summaryTokens
                    activeSummaryRetainedIds = snapshot.retainedFragmentIds
                    usedLongTermIds.addAll(snapshot.retainedFragmentIds)
                    remainingBudget = (remainingBudget - ltSummaryTokens).coerceAtLeast(0)
                } else if (remainingBudget >= 24) {
                    // Tight remaining budget: rescale long-term summary via LRU-NLP
                    degradationNotes.add("lt_summary_rescaled_to_remaining_budget")
                    val scaledPlan = provider.compress(
                        fragments = memoryManager.listBlockFragments(MemoryManager.GLOBAL_LONG_TERM_BLOCK),
                        tokenBudget = ltTotalAllowance,
                        policy = CompressionPolicy(
                            mode = MemoryMode.LONG_TERM,
                            nowEpochSeconds = nowEpochSeconds
                        )
                    )
                    if (scaledPlan.status == "OK" && scaledPlan.compressedText.isNotBlank()) {
                        longTermSummaryText = scaledPlan.compressedText
                        ltSummaryTokens = scaledPlan.compressedTokens
                        activeSummaryRetainedIds = scaledPlan.retainedFragmentIds.toSet()
                        usedLongTermIds.addAll(scaledPlan.retainedFragmentIds)
                        remainingBudget = (remainingBudget - ltSummaryTokens).coerceAtLeast(0)
                    } else {
                        degradationNotes.add("long_term_summary_skipped_budget_infeasible")
                    }
                }

                // 4B. Query-Retrieved Semantic Fragments (recalls standby details + exact [ID] provenance)
                val fragBudgetAllowance = (ltTotalAllowance - ltSummaryTokens)
                    .coerceAtLeast(0)
                    .coerceAtMost(remainingBudget)

                if (currentQuery.isNotBlank() && fragBudgetAllowance >= 16) {
                    val retrieved = memoryManager.retrieveMemory(
                        query = currentQuery,
                        blockId = MemoryManager.GLOBAL_LONG_TERM_BLOCK,
                        limit = retrievalLimit,
                        retrievalEventId = "ret_lt_$requestEventId",
                        nowEpochSeconds = nowEpochSeconds
                    )

                    if (retrieved.isNotEmpty()) {
                        // Prioritize standby fragments (excluded from compact summary) first,
                        // plus direct query hits carrying [ID:...] provenance for edit/delete tools.
                        val retrievedIdSet = retrieved.map { it.id }.toSet()
                        val orderedBlockCandidates = memoryManager
                            .listBlockFragments(MemoryManager.GLOBAL_LONG_TERM_BLOCK)
                            .filter { it.id in retrievedIdSet }

                        // Prefer standby fragments not already verbatim in summary; include summary-retained hits
                        // if budget allows so the LLM knows their exact [ID:...] when user asks to update/forget.
                        val standbyHits = orderedBlockCandidates.filter { it.id !in activeSummaryRetainedIds }
                        val candidatePool = if (standbyHits.isNotEmpty()) {
                            standbyHits + orderedBlockCandidates.filter { it.id in activeSummaryRetainedIds }
                        } else {
                            orderedBlockCandidates
                        }

                        // Budget-pack candidate fragments via LRU-NLP
                        val fragPlan = provider.compress(
                            fragments = candidatePool.distinctBy { it.id },
                            tokenBudget = fragBudgetAllowance,
                            policy = CompressionPolicy(
                                mode = MemoryMode.LONG_TERM,
                                nowEpochSeconds = nowEpochSeconds,
                                relevantIds = retrievedIdSet
                            )
                        )

                        val chosenIds = if (fragPlan.status == "OK") {
                            fragPlan.retainedFragmentIds.toSet()
                        } else {
                            emptySet()
                        }

                        val lines = ArrayList<String>()
                        for (f in candidatePool.distinctBy { it.id }) {
                            if (f.id !in chosenIds) continue
                            val line = "- [ID:${f.id.take(12)}] ${f.text}"
                            val nextText = if (lines.isEmpty()) line else lines.joinToString("\n") + "\n" + line
                            if (provider.estimateTokens(nextText) <= fragBudgetAllowance) {
                                lines.add(line)
                                usedLongTermIds.add(f.id)
                            }
                        }

                        if (lines.isNotEmpty()) {
                            longTermFragmentsText = lines.joinToString("\n")
                            ltFragmentTokens = provider.estimateTokens(longTermFragmentsText)
                            remainingBudget = (remainingBudget - ltFragmentTokens).coerceAtLeast(0)
                        } else if (standbyHits.isNotEmpty()) {
                            degradationNotes.add("retrieved_fragments_excluded_by_sub_budget")
                        }
                    }
                }

                // GPT [E2-RUNTIME-SIMPLIFY] R08 BEGIN
                // Purpose: 注入不代表模型使用，沿用检索事件。
                // GPT [E2-RUNTIME-SIMPLIFY] R08 END
            }
        } else if (hasLongTermCandidates) {
            degradationNotes.add("long_term_memory_omitted_low_remaining_budget")
        }

        val longTermTokens = ltSummaryTokens + ltFragmentTokens
        val longTermRendered = buildString {
            if (longTermSummaryText.isNotBlank()) {
                append(summaryHeader)
                append(longTermSummaryText)
            }
            if (longTermFragmentsText.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(recallHeader)
                append(longTermFragmentsText)
            }
        }

        // --- Zone 5: Compressed Historical Context (Local Offline LRU-NLP Engine) ---
        var historicalRendered = ""
        var historicalTokens = 0
        val usedHistoricalIds = ArrayList<String>()

        if (settings.compressEnabled && evictedHistoricalMessages.isNotEmpty()) {
            remainingBudget = (remainingBudget - provider.estimateTokens(historyHeader)).coerceAtLeast(0)
            try {
                // Incrementally ingest ONLY evicted historical messages (idempotent O(1) for already-ingested IDs)
                val triples = evictedHistoricalMessages.mapNotNull { m -> toMemoryIngestTriple(m) }
                memoryManager.ingestConversationMessages(
                    sessionId = sessionId,
                    messages = triples,
                    nowEpochSeconds = nowEpochSeconds
                )

                if (remainingBudget >= 32) {
                    val sessionBlock = MemoryManager.sessionBlockId(sessionId)
                    // Record retrieval hits for historical context
                    if (currentQuery.isNotBlank()) {
                        memoryManager.retrieveMemory(
                            query = currentQuery,
                            blockId = sessionBlock,
                            limit = retrievalLimit,
                            retrievalEventId = "ret_ctx_$requestEventId",
                            nowEpochSeconds = nowEpochSeconds
                        )
                    }

                    // Filter session block to only evicted message sources so we don't duplicate admittedRecentMessages
                    val evictedSourceSet = evictedHistoricalMessages.map { "msg_${it.id}" }.toSet()
                    val allSessionFragments = memoryManager.listBlockFragments(sessionBlock)
                    val evictedFragments = allSessionFragments.filter { it.sourceId in evictedSourceSet }

                    if (evictedFragments.isNotEmpty()) {
                        val relevantHits = if (currentQuery.isNotBlank()) {
                            val qTerms = provider.extractTerms(currentQuery)
                            evictedFragments
                                .filter { f -> provider.extractTerms(f.text).any { it in qTerms } }
                                .map { it.id }
                                .toSet()
                        } else emptySet()

                        val histPlan = provider.compress(
                            fragments = evictedFragments,
                            tokenBudget = remainingBudget,
                            policy = CompressionPolicy(
                                mode = MemoryMode.CONTEXT,
                                nowEpochSeconds = nowEpochSeconds,
                                recentTurns = 0,
                                relevantIds = relevantHits
                            )
                        )

                        if (histPlan.status == "OK" && histPlan.compressedText.isNotBlank()) {
                            historicalRendered = histPlan.compressedText
                            historicalTokens = histPlan.compressedTokens
                            usedHistoricalIds.addAll(histPlan.retainedFragmentIds)
                            remainingBudget = (remainingBudget - historicalTokens).coerceAtLeast(0)

                        } else if (histPlan.status == "BUDGET_INFEASIBLE") {
                            degradationNotes.add("historical_context_degraded_protected_exceeds_remaining")
                        }
                    }
                } else {
                    degradationNotes.add("historical_context_omitted_budget_exhausted")
                }
            } catch (_: Throwable) {
                degradationNotes.add("historical_context_storage_fallback")
            }
        }

        // --- Final OpenAI Payload Assembly (Strict Zone Separation) ---
        val openAiArr = JSONArray()

        // 1) System message: Protected instructions first, followed by clearly delimited read-only memory/context views
        val finalSystemPayload = buildString {
            append(baseSystemInstruction)
            append(taskNotice)
            if (longTermRendered.isNotBlank()) {
                append(memoryHeader)
                append(longTermRendered)
            }
            if (historicalRendered.isNotBlank()) {
                append(historyHeader)
                append(historicalRendered)
            }
        }
        openAiArr.put(JSONObject().put("role", "system").put("content", finalSystemPayload))

        // 2) Recent Conversation + 3) Protected Current Task State (in exact chronological order)
        var rawWindow = if (settings.compressEnabled) {
            admittedRecentMessages + currentTaskMessages
        } else {
            priorMessages + currentTaskMessages
        }

        // If uncompressed history would overflow an explicit model window, gracefully drop oldest whole prior turns
        // instead of throwing an exception that permanently bricks the session.
        if (!settings.compressEnabled && capacity < Int.MAX_VALUE && priorTurns.isNotEmpty()) {
            val sysFixed = provider.estimateTokens(finalSystemPayload) + 8 + schemaTokens
            var keptTurns = priorTurns
            while (keptTurns.isNotEmpty() &&
                sysFixed + estimateMessagesTokens(provider, keptTurns.flatten() + currentTaskMessages) > capacity
            ) {
                keptTurns = keptTurns.drop(1)
                degradationNotes.add("uncompressed_prior_turn_trimmed_to_fit_window")
            }
            rawWindow = keptTurns.flatten() + currentTaskMessages
        }

        val sanitizedBase = sanitizeMessageSequence(rawWindow)
        val sysFixed = provider.estimateTokens(finalSystemPayload) + 8 + schemaTokens
        // Fit oversized user/document content in the outgoing view when fixed system+schema leaves room,
        // so a large pasted prompt or attachment in SQLite never permanently bricks future turns in the session.
        val sanitizedWindow = if (capacity < Int.MAX_VALUE && sysFixed + 64 < capacity) {
            val messageRoom = capacity - sysFixed
            var fitted = sanitizedBase
            if (estimateMessagesTokens(provider, fitted) > messageRoom) {
                val perUserBudget = (messageRoom - 32).coerceAtLeast(32)
                fitted = fitted.mapIndexed { idx, msg ->
                    if (idx == fitted.lastIndex && msg.role == "user" && provider.estimateTokens(msg.content) > perUserBudget) {
                        degradationNotes.add("active_user_prompt_trimmed_to_window")
                        previewTool(provider, msg, perUserBudget)
                    } else msg
                }
            }
            fitted
        } else sanitizedBase
        val currentTurnIds = currentTaskMessages.map { it.id }.toSet()
        val docCharCap = if (capacity < Int.MAX_VALUE) {
            ((capacity - sysFixed).coerceAtLeast(128) * 2).coerceIn(256, 12000)
        } else 12000

        for (m in sanitizedWindow) {
            appendChatMessageToOpenAi(
                arr = openAiArr,
                m = m,
                settings = settings,
                isInActiveTurn = m.id in currentTurnIds,
                maxDocChars = docCharCap
            )
        }

        // Codex: audit the actual transmitted history, including uncompressed mode and headers.
        val totalEst = sysFixed +
            estimateMessagesTokens(provider, sanitizedWindow) +
            sanitizedWindow.filter { it.id in currentTurnIds && it.toolCallsJson.isNotBlank() }
                .sumOf { provider.estimateTokens(it.reasoningContent) }
        require(totalEst <= capacity) {
            "预计输入 $totalEst tokens，超过可用窗口 $capacity。请开启压缩、减少附件或关闭不用的插件。"
        }
        val previewReport = historicalRendered.trim()

        return AssembledContextResult(
            openAiMessages = openAiArr,
            totalEstimatedTokens = totalEst,
            tokenBudgetLimit = totalBudget,
            systemTokens = systemTokens,
            taskStateTokens = taskStateTokens,
            recentConversationTokens = recentTokens,
            longTermSummaryTokens = ltSummaryTokens,
            longTermFragmentTokens = ltFragmentTokens,
            longTermMemoryTokens = longTermTokens,
            historicalCompressedTokens = historicalTokens,
            usedLongTermFragmentIds = usedLongTermIds.toList(),
            usedHistoricalFragmentIds = usedHistoricalIds,
            compressedHistoryPreview = previewReport,
            degradationNotes = degradationNotes
        )
    }

    private fun buildProtectedSystemInstructions(
        settings: AppSettings,
        mcpPromptInjection: String
    ): String = buildString {
        append("你是 E2 Core，一个运行在 Android 手机上的极简、高效 AI 智能助手。回答简洁清晰；当用户需要设置闹钟、打开手机应用或使用已接入的插件工具时，请直接调用对应工具。")
        if (settings.builtinUiAutomationEnabled) {
            append("\n\n【跨应用屏幕自动化规范】\n")
            append("当用户要求在某个 App 内执行具体操作（如搜索、点击按钮、滑动浏览）时：先调用 open_app 打开目标应用，随后先调用 ui_read_screen 读取带 [#编号] 的屏幕控件树，再基于观察到的节点调用 ui_tap / ui_input_text / ui_swipe / ui_nav；不要盲猜坐标。若返回安全护栏拦截（密码框或支付页），请立即停止并提示用户亲自操作。")
        }
        if (settings.crossMemoryEnabled) {
            append("\n\n【长期记忆工具规范】\n")
            append("当用户透露值得跨会话长期保留的个人信息（如姓名、职业、习惯偏好、技术栈、长期约束或未完成目标）或明确要求“记住”某事时，请调用 save_memory 记录为独立精炼的一句话；当用户要求忘掉某事或旧记忆已过时冲突时，调用 delete_memory 传入对应 ID 删除。")
        }
        if (settings.customSystemPrompt.isNotBlank()) {
            append("\n\n【用户全局自定义指令 (Global Rules)】\n")
            append(settings.customSystemPrompt.trim())
        }
        if (mcpPromptInjection.isNotBlank()) {
            append("\n\n【已启用插件提示词】\n")
            append(mcpPromptInjection)
        }
    }

    private fun groupIntoCompleteTurns(messages: List<ChatMessage>): List<List<ChatMessage>> {
        if (messages.isEmpty()) return emptyList()
        val turns = ArrayList<MutableList<ChatMessage>>()
        for (m in messages) {
            if (m.role == "user" || turns.isEmpty()) {
                turns.add(mutableListOf(m))
            } else {
                turns.last().add(m)
            }
        }
        return turns
    }

    private fun trimLeadingOrphanToolMessages(messages: List<ChatMessage>): List<ChatMessage> {
        val firstUserIdx = messages.indexOfFirst { it.role == "user" }
        return if (firstUserIdx > 0) messages.subList(firstUserIdx, messages.size) else messages
    }

    // Codex: keep tool calls and their parallel results atomic. Preserve the newest batch,
    // then recall older evidence by query overlap using the configured LRU-NLP tokenizer.
    private fun fitActiveTask(
        provider: CompressionProvider,
        turn: List<ChatMessage>,
        available: Int,
        notes: MutableList<String>
    ): List<ChatMessage> {
        val firstCall = turn.indexOfFirst { it.role == "assistant" && it.toolCallsJson.isNotBlank() }
        if (firstCall < 0) return turn
        val prefix = turn.take(firstCall)
        val room = (available - estimateMessagesTokens(provider, prefix, active = true)).coerceAtLeast(0)
        val batches = mutableListOf<MutableList<ChatMessage>>()
        for (message in turn.drop(firstCall)) {
            if (message.role == "assistant" && message.toolCallsJson.isNotBlank()) {
                batches.add(mutableListOf())
            }
            batches.last().add(message)
        }
        val latest = batches.last()
        val fixed = latest.map { if (it.role == "tool") it.copy(content = "") else it }
        val resultRoom = (room - estimateMessagesTokens(provider, fixed, active = true)).coerceAtLeast(0)
        val perResult = (resultRoom / latest.count { it.role == "tool" }.coerceAtLeast(1))
            .coerceIn(32, 8192)
        val newest = latest.map { message ->
            if (message.role != "tool") message else previewTool(provider, message, perResult)
        }
        if (newest != latest) notes.add("tool_result_preview")
        val newestCost = estimateMessagesTokens(provider, newest, active = true)
        // Rebuilding from SQLite must not reintroduce an oversized result on the next step.
        val older = batches.dropLast(1).map { batch ->
            batch.map { if (it.role == "tool") previewTool(provider, it, 8192) else it }
        }
        val oldCost = older.sumOf { estimateMessagesTokens(provider, it, active = true) }
        if (older.isEmpty() || newestCost + oldCost <= room * 0.8) {
            return prefix + older.flatten() + newest
        }

        var remaining = room / 2 - newestCost
        val query = provider.extractTerms(prefix.firstOrNull { it.role == "user" }?.content.orEmpty())
        val retained = sortedMapOf<Int, List<ChatMessage>>()
        val candidates = older.indices.reversed().associateWith { index ->
            older[index].filter { it.role == "tool" }.sumOf {
                provider.extractTerms(it.content.take(512)).count { term -> term in query }
            }
        }.entries.sortedByDescending { it.value }.map { it.key }
        for (index in candidates) {
            if (remaining < 32) break
            val preview = older[index].map {
                if (it.role == "tool") previewTool(provider, it, 192) else it
            }
            val cost = estimateMessagesTokens(provider, preview, active = true)
            if (cost <= remaining) {
                retained[index] = preview
                remaining -= cost
            }
        }
        notes.add("task_compacted(older_batches=${older.size},retained=${retained.size})")
        return prefix + retained.values.flatten() + newest
    }

    private fun previewTool(provider: CompressionProvider, message: ChatMessage, limit: Int): ChatMessage {
        val text = message.content
        if (provider.estimateTokens(text) <= limit) return message
        val marker = "\n[…tool result shortened…]\n"
        var length = minOf(text.length / 2, limit * 2)
        while (length > 0) {
            val head = text.take(length).dropLastWhile { it.isHighSurrogate() }
            val tail = text.takeLast(length).dropWhile { it.isLowSurrogate() }
            val preview = head + marker + tail
            if (provider.estimateTokens(preview) <= limit) return message.copy(content = preview)
            length /= 2
        }
        return message.copy(content = marker)
    }

    private fun estimateMessagesTokens(provider: CompressionProvider, messages: List<ChatMessage>, active: Boolean = false): Int {
        var sum = 0
        for (m in messages) {
            sum += 4 // per-message framing overhead
            if (m.content.isNotEmpty()) sum += provider.estimateTokens(m.content)
            if (m.toolCallsJson.isNotEmpty()) sum += provider.estimateTokens(m.toolCallsJson)
            if (active && m.toolCallsJson.isNotBlank()) sum += provider.estimateTokens(m.reasoningContent)
            if (m.role == "tool") sum += provider.estimateTokens(m.toolCallId)
            if (m.attachmentsJson.isNotEmpty()) {
                for (att in m.parseAttachments()) {
                    sum += when (att.kind) {
                        AttachmentKind.IMAGE -> 260
                        AttachmentKind.DOCUMENT -> provider.estimateTokens(att.extractedText.take(12000))
                    }
                }
            }
        }
        return sum
    }

    companion object {
        /**
         * Single canonical formatter used by ContextBuilder, background pre-compression,
         * and legacy DB migration so `source_id = msg_<id>` always produces an identical request_key.
         */
        fun toMemoryIngestTriple(m: ChatMessage): Triple<Long, String, String>? {
            if (m.id <= 0L) return null
            val textPayload = when (m.role) {
                "user" -> buildString {
                    if (m.content.isNotBlank()) append(m.content.trim())
                    val atts = m.parseAttachments()
                    if (atts.isNotEmpty()) {
                        if (isNotEmpty()) append(' ')
                        append(atts.joinToString { "[附件:${it.displayName}]" })
                    }
                }
                "assistant" -> {
                    val calls = m.parseToolCalls()
                    buildString {
                        if (m.content.isNotBlank()) append(m.content.trim())
                        if (calls.isNotEmpty()) {
                            if (isNotEmpty()) append(' ')
                            append(calls.joinToString { "调用工具 ${it.name}" })
                        }
                    }
                }
                "tool" -> if (m.content.isNotBlank()) "工具(${m.toolName})结果: ${m.content.take(240)}" else ""
                else -> m.content.trim()
            }.trim()

            if (textPayload.isBlank()) return null
            val normalizedRole = if (m.role == "tool") "assistant" else m.role
            if (normalizedRole != "user" && normalizedRole != "assistant") return null
            return Triple(m.id, normalizedRole, textPayload)
        }
    }

    /**
     * Enforces strict OpenAI / DeepSeek / Gemini / Claude conversation invariants to prevent HTTP 400:
     * 1) Drops empty assistant messages (blank content AND no tool_calls)
     * 2) Drops orphan tool messages & synthesizes missing tool responses if a prior turn was interrupted mid-tool-call
     * 3) Merges consecutive user messages left behind by previously failed/cancelled network requests
     */
    private fun sanitizeMessageSequence(messages: List<ChatMessage>): List<ChatMessage> {
        if (messages.isEmpty()) return emptyList()

        // Pass 1: Clean assistant/tool pairing and drop empty assistant / orphan tool rows
        val pass1 = ArrayList<ChatMessage>(messages.size)
        var i = 0
        while (i < messages.size) {
            val cur = messages[i]
            when (cur.role) {
                "user" -> {
                    pass1.add(cur)
                    i++
                }

                "assistant" -> {
                    val calls = cur.parseToolCalls()
                    if (calls.isEmpty()) {
                        if (cur.content.isNotBlank()) {
                            pass1.add(cur)
                        }
                        i++
                    } else {
                        pass1.add(cur)
                        i++
                        val toolResponsesById = LinkedHashMap<String, ChatMessage>()
                        while (i < messages.size && messages[i].role == "tool") {
                            val tMsg = messages[i]
                            if (tMsg.toolCallId.isNotBlank()) {
                                toolResponsesById[tMsg.toolCallId] = tMsg
                            }
                            i++
                        }
                        for (call in calls) {
                            val matched = toolResponsesById[call.id]
                            if (matched != null) {
                                pass1.add(matched)
                            } else {
                                // Heal interrupted tool call so future turns in this session never HTTP 400
                                pass1.add(
                                    ChatMessage(
                                        id = -1L,
                                        sessionId = cur.sessionId,
                                        role = "tool",
                                        content = "[工具调用已中断]",
                                        toolCallId = call.id,
                                        toolName = call.name
                                    )
                                )
                            }
                        }
                    }
                }

                else -> {
                    // Stray orphan tool message without preceding assistant(tool_calls) -> skip
                    i++
                }
            }
        }

        // Pass 2: Merge consecutive user messages so strict alternating providers never return HTTP 400
        val merged = ArrayList<ChatMessage>(pass1.size)
        for (msg in pass1) {
            val prev = merged.lastOrNull()
            if (prev != null && prev.role == "user" && msg.role == "user") {
                val combinedContent = listOf(prev.content.trim(), msg.content.trim())
                    .filter { it.isNotEmpty() }
                    .joinToString("\n\n")
                val combinedAtts = prev.parseAttachments() + msg.parseAttachments()
                merged[merged.lastIndex] = msg.copy(
                    content = combinedContent,
                    attachmentsJson = AttachmentHelper.serializeList(combinedAtts)
                )
            } else {
                merged.add(msg)
            }
        }
        return merged
    }

    private fun supportsVisionImageArray(settings: AppSettings): Boolean {
        if (com.agent.lite.ModelsV2.anyVisionCapable(settings)) return true
        val url = settings.baseUrl.trim().lowercase()
        val model = settings.modelName.trim().lowercase()
        // Official api.deepseek.com text models (`deepseek-chat`, `deepseek-reasoner`) reject `image_url` content arrays with HTTP 400
        if (url.contains("api.deepseek.com") && !model.contains("vl")) {
            return false
        }
        return true
    }

    private fun appendChatMessageToOpenAi(
        arr: JSONArray,
        m: ChatMessage,
        settings: AppSettings,
        isInActiveTurn: Boolean,
        maxDocChars: Int = 12000
    ) {
        val lowerModel = settings.modelName.trim().lowercase()
        val isReasoner = lowerModel.contains("reasoner")

        when (m.role) {
            "user" -> {
                val atts = m.parseAttachments()
                if (atts.isEmpty()) {
                    arr.put(JSONObject().put("role", "user").put("content", m.content.ifBlank { " " }))
                    return
                }
                val docParts = atts.filter { it.kind == AttachmentKind.DOCUMENT && it.extractedText.isNotBlank() }
                val combinedText = buildString {
                    if (m.content.isNotBlank()) append(m.content.trim())
                    for (doc in docParts) {
                        if (isNotEmpty()) append("\n\n")
                        append("【附件文档: ${doc.displayName}】\n")
                        append(doc.extractedText.take(maxDocChars))
                    }
                }
                val imageAtts = atts.filter { it.kind == AttachmentKind.IMAGE }
                val imageUrls = if (supportsVisionImageArray(settings)) {
                    imageAtts.mapNotNull { AttachmentHelper.encodeImageToDataUrl(it.localPath) }
                } else {
                    emptyList()
                }

                if (imageUrls.isEmpty()) {
                    val fallbackNote = if (imageAtts.isNotEmpty() && !supportsVisionImageArray(settings)) {
                        val names = imageAtts.joinToString { it.displayName }
                        "\n\n[系统提示：用户附带了图片 ($names)，但当前所选模型 (${settings.modelName}) 为纯文本接口不支持直接传入图片像素，请礼貌告知用户如需看图可切换至支持视觉的多模态模型。]"
                    } else ""
                    val finalText = (combinedText + fallbackNote).trim().ifBlank { m.content.ifBlank { " " } }
                    arr.put(JSONObject().put("role", "user").put("content", finalText))
                } else {
                    val contentParts = JSONArray()
                    val promptText = combinedText.ifBlank { "请查看并分析所附图片内容。" }
                    contentParts.put(
                        JSONObject()
                            .put("type", "text")
                            .put("text", promptText)
                    )
                    for (dataUrl in imageUrls) {
                        contentParts.put(
                            JSONObject()
                                .put("type", "image_url")
                                .put("image_url", JSONObject().put("url", dataUrl))
                        )
                    }
                    arr.put(JSONObject().put("role", "user").put("content", contentParts))
                }
            }
            "assistant" -> {
                val obj = JSONObject().put("role", "assistant")
                if (m.toolCallsJson.isNotBlank()) {
                    // Official OpenAI spec: null (not empty "") when assistant emits tool_calls without prose
                    if (m.content.isEmpty()) {
                        obj.put("content", JSONObject.NULL)
                    } else {
                        obj.put("content", m.content)
                    }
                    obj.put("tool_calls", JSONArray(m.toolCallsJson))
                    // DeepSeek Thinking Mode (`deepseek-reasoner`) mandates `reasoning_content` on active-turn tool_calls messages
                    if (isInActiveTurn && (isReasoner || m.reasoningContent.isNotEmpty())) {
                        obj.put("reasoning_content", m.reasoningContent)
                    }
                } else {
                    obj.put("content", m.content)
                }
                arr.put(obj)
            }
            "tool" -> {
                if (m.toolCallId.isNotBlank()) {
                    arr.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", m.toolCallId)
                            .put("content", m.content.ifEmpty { "OK" })
                    )
                }
            }
        }
    }
}
