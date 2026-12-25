package top.aaa000111.maid.agent.loop.guard

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.AuthorizedToolExecutor
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolRequest
import top.aaa000111.maid.agent.loop.core.ToolResult
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

internal data class ToolApprovalId(
    val sessionId: String,
    val round: AgentRound,
    val callId: String,
    val toolName: String,
    val requestId: UUID,
)

internal class ToolApprovalRequest(val id: ToolApprovalId, val arguments: Map<String, String>)

internal data class ToolApprovalDecision(val id: ToolApprovalId, val approved: Boolean)

/** 只接收宿主 UI 的明确决定。挂起取消时应撤下对应的询问，不从模型、工具正文或历史卡片构造决定。 */
internal fun interface UserToolApproval {
    suspend fun confirm(request: ToolApprovalRequest): ToolApprovalDecision?
}

/**
 * 一个会话的循环独占一个实例。由模型适配器在发出每轮请求时用 [advertise] 固定实际
 * 声明的工具，在停止和 finally 清理时用 [revoke] 撤销该轮。每次调用都需明确批准，默认两分钟过期。
 * 审批只在当前收集协程中消费，无可导出或恢复的授权。
 * 旧权限卡片、系统权限判断和敏感操作执行时校验仍由原路径负责，此处不接入那些能力。
 */
internal class GuardedToolExecutor(
    private val sessionId: String,
    private val approval: UserToolApproval? = null,
    private val approvalTimeout: Duration = 2.minutes,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : AuthorizedToolExecutor {
    private class Round(val id: AgentRound, val tools: Map<String, ChatToolDeclaration>) {
        val claimed = mutableSetOf<String>()
        val pending = mutableSetOf<Job>()
    }

    private val lock = Any()
    private var active: Round? = null
    private var lastRound: AgentRound? = null

    init {
        require(sessionId.isNotBlank())
        require(approvalTimeout.isPositive() && approvalTimeout.isFinite())
    }

    fun advertise(request: ModelRequest, tools: Collection<ChatToolDeclaration>) {
        require(request.input.sessionId == sessionId)
        val catalog = tools.associateBy { it.name }
        require(catalog.size == tools.size) { "Duplicate chat tool declaration" }
        val pending = synchronized(lock) {
            // AgentLoop 在进程内递增 runId，在同一次运行中递增 roundId。撤销后保留编号防止重放。
            val last = lastRound
            val next = request.round
            require(last == null || next.runId > last.runId ||
                (next.runId == last.runId && next.roundId > last.roundId)
            ) { "Stale or duplicate tool catalog" }
            lastRound = next
            val previous = active
            active = Round(next, catalog)
            previous?.pending?.toList().orEmpty()
        }
        pending.forEach { it.cancel() }
    }

    /** 停止或结束时只撤销对应轮次，迟到的清理不会影响新一轮。 */
    fun revoke(round: AgentRound) {
        val pending = synchronized(lock) {
            val current = active?.takeIf { it.id == round } ?: return
            active = null
            current.pending.toList()
        }
        pending.forEach { it.cancel() }
    }

    override fun execute(request: ToolRequest): Flow<ToolEvent> {
        // 冷流可能稍后才收集，不能改用那时新挂载的同名工具。
        val round = synchronized(lock) { active }
        val call = request.call
        return flow {
            currentCoroutineContext().ensureActive()
            val tool = if (round != null && claim(round, request)) round.tools[call.name] else null
            val arguments = tool?.arguments(call.argumentsJson)
            val result = if (round == null || tool == null || arguments == null || approval == null) {
                denied(call.callId)
            } else {
                emit(ToolEvent.Yielding(round.id, call.callId))
                confirmAndInvoke(round, call.callId, tool, arguments, approval)
            }
            emit(ToolEvent.Finished(request.round, result))
        }
    }

    private fun claim(round: Round, request: ToolRequest): Boolean = synchronized(lock) {
        val id = request.call.callId
        active === round && request.sessionId == sessionId && request.round == round.id &&
            id.length in 1..256 && id.none { it.isWhitespace() || it.isISOControl() } &&
            round.claimed.add(id)
    }

    private suspend fun confirmAndInvoke(
        round: Round,
        callId: String,
        tool: ChatToolDeclaration,
        arguments: Map<String, String>,
        approval: UserToolApproval,
    ): ToolResult = coroutineScope {
        val job = currentCoroutineContext().job
        synchronized(lock) {
            if (active !== round) return@coroutineScope denied(callId)
            round.pending.add(job)
        }
        try {
            job.ensureActive()
            val id = ToolApprovalId(sessionId, round.id, callId, tool.name, UUID.randomUUID())
            if (!approved(approval, ToolApprovalRequest(id, arguments)) || synchronized(lock) { active !== round }) {
                return@coroutineScope denied(callId)
            }
            // 使用询问时的同一个适配器和不可变参数，不再解析原文或按名字重新查找执行器。
            job.ensureActive()
            ToolResult(callId, tool.invoke(arguments))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ToolResult(callId, "Tool execution failed", isError = true)
        } finally {
            synchronized(lock) { round.pending.remove(job) }
        }
    }

    private suspend fun approved(approval: UserToolApproval, request: ToolApprovalRequest): Boolean {
        val issued = timeSource.markNow()
        val decision = try {
            withTimeoutOrNull(approvalTimeout) { approval.confirm(request) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return false
        // 同步回调可能不挂起，也要在消费决定时再次检查有效期。
        val elapsed = issued.elapsedNow()
        return decision.approved && decision.id == request.id && !elapsed.isNegative() && elapsed < approvalTimeout
    }

    private fun denied(callId: String) = ToolResult(callId, "Tool request denied", isError = true)
}
