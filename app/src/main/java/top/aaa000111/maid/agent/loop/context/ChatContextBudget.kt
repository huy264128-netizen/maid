package top.aaa000111.maid.agent.loop.context

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.aaa000111.maid.agent.loop.core.TaskControlTools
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

    /**
     * 先保留异步任务控制结果（wait/yield/monitor/started）中的 task_id/status 元数据头，
     * 再按短结果优先、其余均分的策略压缩普通工具结果。仅替换正文，ID、工具名和元数据保持原样。
     */
    private fun shortenResults() {
        if (total <= limit) return

        // Step 1: Compress task-control results while preserving task_id / status headers.
        for (index in messages.indices) {
            if (total <= limit) return
            val original = messages[index] as? Message.Tool.Result ?: continue
            val summarized = summarizeTaskResult(original) ?: continue
            val newBody = ChatTokenEstimate.text(summarized)
            if (newBody < bodies[index]) {
                messages[index] = original.copy(content = summarized)
                total -= bodies[index] - newBody
                bodies[index] = newBody
                shortenedResults++
            }
        }
        if (total <= limit) return

        // Step 2: Fair-share remaining space across ordinary tool results (excluding preserved task headers).
        val candidates = messages.indices.filter { index ->
            val msg = messages[index] as? Message.Tool.Result ?: return@filter false
            bodies[index] > markerTokens && !isProtectedTaskAck(msg)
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

        /** Protect compact async `{"status":"started","task_id":"...","tool":"..."}` acks from truncation. */
        fun isProtectedTaskAck(result: Message.Tool.Result): Boolean {
            val content = result.content.trim()
            if (content.length > 512 || !content.startsWith('{') || !content.endsWith('}')) return false
            val obj = runCatching { Json.parseToJsonElement(content) as? JsonObject }.getOrNull() ?: return false
            val status = (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val taskId = (obj["task_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val tool = (obj["tool"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return status == "started" && !taskId.isNullOrBlank() && !tool.isNullOrBlank()
        }

        /**
         * If [result] is a `monitor`, `wait`, or `yield` tool result carrying structured task headers,
         * drop heavy payloads while keeping every `task_id` / `status` / `tool` / `call_id` header intact
         * with `"truncated": true`. Returns null for non-task-control results.
         */
        fun summarizeTaskResult(result: Message.Tool.Result): String? {
            if (!TaskControlTools.isReserved(result.tool)) return null
            val content = result.content
            if (result.tool == TaskControlTools.MONITOR) {
                val obj = runCatching { Json.parseToJsonElement(content) as? JsonObject }.getOrNull() ?: return null
                if ("progress" !in obj) return null
                val summarized = buildJsonObject {
                    for ((k, v) in obj) {
                        if (k == "progress") {
                            put("progress", buildJsonObject { put("truncated", true) })
                        } else {
                            put(k, v)
                        }
                    }
                }.toString()
                return summarized.takeIf { it.length < content.length }
            }

            // wait / yield format: each task begins with a single-line JSON header containing task_id & status
            val headers = mutableListOf<JsonObject>()
            for (line in content.lineSequence()) {
                if (!line.startsWith('{') || !line.endsWith('}') || "\"task_id\"" !in line) continue
                val obj = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: continue
                val taskId = (obj["task_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val status = (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (!taskId.isNullOrBlank() && !status.isNullOrBlank()) {
                    headers.add(
                        buildJsonObject {
                            for ((k, v) in obj) {
                                when (k) {
                                    "content_count", "attachment_count" -> put(k, 0)
                                    else -> put(k, v)
                                }
                            }
                            put("truncated", true)
                        },
                    )
                }
            }
            if (headers.isEmpty()) return null
            val summary = headers.joinToString("\n") { it.toString() }
            return summary.takeIf { it.length < content.length }
        }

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
