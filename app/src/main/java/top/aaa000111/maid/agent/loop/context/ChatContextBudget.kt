package top.aaa000111.maid.agent.loop.context

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.aaa000111.maid.provider.LlmModelCatalog

/** 一次请求的工作副本。所有范围都使用原始下标，删除消息不会移动其他范围。 */
internal class ChatContextBudget(
    private val prompt: Prompt,
    model: LLModel,
    tools: List<ToolDescriptor>,
    private val currentUserIndex: Int,
) {
    private val window = model.contextLength.takeIf { it > 0L } ?: LlmModelCatalog.DEFAULT_CONTEXT_LENGTH
    private val reserve = prompt.params.maxTokens?.takeIf { it > 0 }?.toLong()
        ?: minOf((window / 4).coerceAtLeast(1L), 4_096L, model.maxOutputTokens?.takeIf { it > 0L } ?: Long.MAX_VALUE)
    private val limit = (window - reserve).coerceAtLeast(0L)
    private val messages = prompt.messages.toMutableList<Message?>()
    private val bodies = LongArray(messages.size) { ChatTokenEstimate.text(prompt.messages[it].content) }
    private val costs = LongArray(messages.size) { ChatTokenEstimate.message(prompt.messages[it], bodies[it]) }
    private var total = ChatTokenEstimate.overhead(prompt.params, tools) + costs.sum()
    private var omittedAttachments = 0
    private var shortenedResults = 0

    fun fit(): ChatContextResult {
        val groups = ChatMessageGroups(prompt.messages, currentUserIndex)
        groups.invalidHistory.forEach(::omit)
        if (total > limit) omitOldMedia()
        if (total > limit) {
            // 先按工具结果的预览成本选取近期历史。避免单条超长日志挤掉所有历史轮次。
            makeSpace(groups.history, previewTokens = (limit / 8).coerceIn(128L, 2_048L))
        }
        if (total > limit) {
            // 本轮仅可省略已经闭合的早期批次，最后一批至少保留完整调用及每条结果的标记。
            makeSpace(groups.currentBatches.dropLast(1), previewTokens = markerTokens)
            shortenResults()
        }
        val kept = messages.filterNotNull()
        return ChatContextResult(
            prompt = prompt.withMessages { kept },
            usage = ChatContextUsage(
                contextLength = window,
                reservedOutputTokens = reserve,
                estimatedInputTokens = total,
                omittedMessages = messages.size - kept.size,
                omittedAttachments = omittedAttachments,
                shortenedResults = shortenedResults,
            ),
        )
    }

    private fun omitOldMedia() {
        for (index in 0 until currentUserIndex) {
            if (total <= limit) break
            val original = messages[index] as? Message.WithAttachments ?: continue
            if (original.attachments.isEmpty()) continue
            val count = original.attachments.size
            val content = original.content + "\n{\"omittedAttachments\":$count}"
            val replacement = when (original) {
                is Message.User -> original.copy(content = content, attachments = emptyList())
                is Message.Assistant -> original.copy(content = content, attachments = emptyList())
                else -> continue
            }
            val body = ChatTokenEstimate.text(content)
            val cost = ChatTokenEstimate.message(replacement, body)
            if (cost >= costs[index]) continue
            messages[index] = replacement
            total -= costs[index] - cost
            costs[index] = cost
            bodies[index] = body
            omittedAttachments += count
        }
    }

    private fun makeSpace(ranges: List<IntRange>, previewTokens: Long) {
        fun saving(index: Int): Long = if (messages[index] is Message.Tool.Result) {
            (bodies[index] - previewTokens).coerceAtLeast(0L)
        } else {
            0L
        }

        var projected = total - messages.indices.sumOf(::saving)
        for (range in ranges) {
            if (projected <= limit) break
            for (index in range) {
                if (messages[index] !is Message.System) projected -= costs[index] - saving(index)
            }
            omit(range)
        }
    }

    private fun omit(range: IntRange) {
        for (index in range) {
            val message = messages[index] ?: continue
            if (message is Message.System) continue
            if (message is Message.WithAttachments) omittedAttachments += message.attachments.size
            total -= costs[index]
            messages[index] = null
            costs[index] = 0L
        }
    }

    /** 短结果优先保留原文，其余结果均分空间。仅替换内容，ID、工具名和元数据保持原样。 */
    private fun shortenResults() {
        if (total <= limit) return
        val candidates = messages.indices.filter {
            messages[it] is Message.Tool.Result && bodies[it] > markerTokens
        }.sortedBy { bodies[it] }
        val minimum = total - candidates.sumOf { bodies[it] - markerTokens }
        if (minimum > limit) throw ChatContextOverflowException(limit, minimum)

        var spare = limit - minimum
        for ((position, index) in candidates.withIndex()) {
            val allowance = markerTokens + spare / (candidates.size - position)
            val original = messages[index] as Message.Tool.Result
            if (bodies[index] > allowance) {
                val content = excerpt(original.content, allowance)
                val body = ChatTokenEstimate.text(content)
                messages[index] = original.copy(content = content)
                total -= bodies[index] - body
                bodies[index] = body
                shortenedResults++
            }
            spare -= bodies[index] - markerTokens
        }
    }

    private companion object {
        const val MARKER = """{"truncated":true}"""
        val markerTokens = ChatTokenEstimate.text(MARKER)

        /** 只截断结果正文。外部数据即使形似指令或任务元数据，也只能出现在 preview 值中。 */
        fun excerpt(text: String, allowance: Long): String {
            val overhead = """{"truncated":true,"preview":""}""".length
            val end = ChatTokenEstimate.previewEnd(text, allowance * 2L - overhead)
            if (end <= 0) return MARKER
            val preview = buildJsonObject {
                put("truncated", true)
                put("preview", text.substring(0, end))
            }.toString()
            return if (ChatTokenEstimate.text(preview) <= allowance) preview else MARKER
        }
    }
}
