package top.aaa000111.maid.agent.loop.batch

import kotlinx.coroutines.CancellationException
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ModelEvent
import top.aaa000111.maid.agent.loop.core.ModelFinishReason
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolExchange
import top.aaa000111.maid.agent.loop.core.ToolRequest
import top.aaa000111.maid.agent.loop.core.ToolResult

/** 只有 Ready 可追加到下一次 ModelRequest.exchanges。整轮取消只补齐历史记录。 */
internal sealed interface BatchUpdate {
    data object Pending : BatchUpdate
    data object Yielding : BatchUpdate
    data class Ready(val exchange: ToolExchange) : BatchUpdate
    data class Cancelled(val round: AgentRound, val results: List<ToolResult>) : BatchUpdate

    enum class Rejected : BatchUpdate {
        WrongRound, MissingCallId, UnknownCallId, WrongSource, DuplicateResult, Closed
    }
}

/**
 * 单个模型响应的前台调用。构造时校验整批，再由调用方将 [requests] 交给已有授权执行器。
 * 回调必须携带派发时捕获的同一请求实例，不能用工具返回的 ID 重建来源。正文始终是工具数据。
 * 同步区只归集内存数据，最后一个结果和整轮取消中只有一个能关闭批次。
 */
internal class ForegroundToolBatch(sessionId: String, model: ModelEvent.Finished) {
    val round = model.round
    private val output = model.output.copy(toolCalls = buildList { addAll(model.output.toolCalls) })
    private val byId = mutableMapOf<String, ToolRequest>()
    private val results = mutableMapOf<String, ToolResult>()
    val requests: List<ToolRequest>

    init {
        require(sessionId.isNotBlank()) { "Missing session ID" }
        require(output.finishReason == ModelFinishReason.ToolCalls && output.toolCalls.isNotEmpty()) {
            "Expected a complete, non-empty tool batch"
        }
        requests = buildList {
            for (call in output.toolCalls) {
                require(call.callId.isNotBlank()) { "Missing tool call ID" }
                require(call.name.isNotBlank()) { "Missing tool name" }
                val request = ToolRequest(round, sessionId, call)
                require(byId.put(call.callId, request) == null) { "Duplicate tool call ID" }
                add(request)
            }
        }
    }

    @get:Synchronized
    val pendingCount: Int get() = requests.size - results.size

    @Synchronized
    fun accept(source: ToolRequest, event: ToolEvent): BatchUpdate {
        if (source.round != round || event.round != round) return BatchUpdate.Rejected.WrongRound
        if (pendingCount == 0) return BatchUpdate.Rejected.Closed
        if (event.callId.isBlank()) return BatchUpdate.Rejected.MissingCallId
        val request = byId[event.callId] ?: return BatchUpdate.Rejected.UnknownCallId
        if (request !== source) return BatchUpdate.Rejected.WrongSource
        if (event.callId in results) return BatchUpdate.Rejected.DuplicateResult

        when (event) {
            is ToolEvent.Yielding -> return BatchUpdate.Yielding
            is ToolEvent.Finished -> results[event.callId] = event.result
        }
        if (pendingCount != 0) return BatchUpdate.Pending
        return BatchUpdate.Ready(ToolExchange(round, output, orderedResults()))
    }

    /** 仅处理单个工具的异常终态。调用方协程自身被取消时仍须传播取消，并通过 [cancel] 收尾。 */
    fun failed(source: ToolRequest, cause: Exception): BatchUpdate {
        // 不把异常中的参数、路径或私密文本传给模型。
        val text = if (cause is CancellationException) CANCELLED else "Tool execution failed"
        val result = ToolResult(source.call.callId, text, isError = true)
        return accept(source, ToolEvent.Finished(source.round, result))
    }

    @Synchronized
    fun cancel(round: AgentRound): BatchUpdate {
        if (round != this.round) return BatchUpdate.Rejected.WrongRound
        if (pendingCount == 0) return BatchUpdate.Rejected.Closed
        for (id in byId.keys) {
            results.getOrPut(id) { ToolResult(id, CANCELLED, isError = true) }
        }
        return BatchUpdate.Cancelled(round, orderedResults())
    }

    private fun orderedResults(): List<ToolResult> = buildList(requests.size) {
        for (request in requests) add(results.getValue(request.call.callId))
    }

    private companion object {
        const val CANCELLED = "Tool wait cancelled"
    }
}
