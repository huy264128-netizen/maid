package top.aaa000111.maid.agent.loop.guard

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import top.aaa000111.maid.agent.loop.core.AgentRound
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

enum class ApprovalKind {
    Other,
    FileRead,
    FileWrite,
    Shell,
    ShellInput,
    DeviceAction,
    Proot,
    Browser,
    Memory,
    Subagent,
    History,
    Permission,
}

enum class ApprovalDecision {
    Ask,
    Allow,
    Deny,
}

data class ApprovalRequest(
    val id: UUID = UUID.randomUUID(),
    val sessionId: String,
    val round: AgentRound,
    val callId: String,
    val kind: ApprovalKind = ApprovalKind.Other,
    val toolName: String,
    val title: String,
    val details: String = "",
    val hint: String = "",
    val arguments: Map<String, String> = emptyMap(),
)

fun interface ApprovalPolicy {
    fun evaluate(request: ApprovalRequest): ApprovalDecision
}

/**
 * Per-session FIFO approval queue modeled after LyraLab's `ApprovalQueue`.
 * - Only the head request is exposed in [pendingRequest] and eligible for [respond].
 * - [cancel] can withdraw any queued item by ID.
 * - Optional synchronous [ApprovalPolicy] can pre-allow or pre-deny; policy exceptions fail closed.
 * - [valid] is rechecked before policy allow, before showing, and before honoring user approval.
 */
class ApprovalQueue(
    private val defaultTimeout: Duration = 2.minutes,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    init {
        require(defaultTimeout.isPositive() && defaultTimeout.isFinite()) {
            "defaultTimeout must be positive and finite"
        }
    }

    private class Entry(
        val request: ApprovalRequest,
        val valid: () -> Boolean,
        val decision: CompletableDeferred<Boolean> = CompletableDeferred(),
    )

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    @Volatile private var policy: ApprovalPolicy? = null

    private val currentPending = MutableStateFlow<ApprovalRequest?>(null)
    val pendingRequest: StateFlow<ApprovalRequest?> = currentPending.asStateFlow()

    private val currentCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = currentCount.asStateFlow()

    fun setPolicy(policy: ApprovalPolicy?) {
        this.policy = policy
    }

    suspend fun enqueueAndAwait(
        request: ApprovalRequest,
        valid: () -> Boolean = { true },
        timeout: Duration = defaultTimeout,
    ): Boolean {
        require(timeout.isPositive() && timeout.isFinite()) { "timeout must be positive and finite" }
        if (!safeValid(valid)) return false

        val decision = policy?.let { activePolicy ->
            try {
                activePolicy.evaluate(request)
            } catch (_: Throwable) {
                ApprovalDecision.Deny
            }
        } ?: ApprovalDecision.Ask

        when (decision) {
            ApprovalDecision.Allow -> return safeValid(valid)
            ApprovalDecision.Deny -> return false
            ApprovalDecision.Ask -> Unit
        }

        val entry = Entry(request, valid)
        val issued = timeSource.markNow()
        synchronized(lock) {
            pruneInvalidLocked()
            if (!safeValid(valid)) return false
            queue.addLast(entry)
            publishHeadLocked()
        }

        return try {
            val approved = withTimeoutOrNull(timeout) { entry.decision.await() } ?: false
            val elapsed = issued.elapsedNow()
            approved && !elapsed.isNegative() && elapsed < timeout && safeValid(valid)
        } catch (e: CancellationException) {
            throw e
        } finally {
            synchronized(lock) {
                if (queue.remove(entry)) {
                    entry.decision.complete(false)
                    pruneInvalidLocked()
                    publishHeadLocked()
                }
            }
        }
    }

    /** Decide the current head request. Stale IDs or non-head IDs are ignored and return false. */
    fun respond(requestId: UUID, approved: Boolean): Boolean {
        val target: Entry
        synchronized(lock) {
            pruneInvalidLocked()
            val head = queue.firstOrNull() ?: return false
            if (head.request.id != requestId) return false
            queue.removeFirst()
            target = head
            pruneInvalidLocked()
            publishHeadLocked()
        }
        val effective = approved && safeValid(target.valid)
        target.decision.complete(effective)
        return true
    }

    /** Cancel any queued or head approval request by ID. */
    fun cancel(requestId: UUID): Boolean {
        val target: Entry
        synchronized(lock) {
            val index = queue.indexOfFirst { it.request.id == requestId }
            if (index < 0) return false
            target = queue.removeAt(index)
            pruneInvalidLocked()
            publishHeadLocked()
        }
        target.decision.complete(false)
        return true
    }

    fun cancelForSession(sessionId: String): Int {
        val removed = mutableListOf<Entry>()
        synchronized(lock) {
            val iter = queue.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.request.sessionId == sessionId) {
                    removed.add(entry)
                    iter.remove()
                }
            }
            if (removed.isNotEmpty()) {
                pruneInvalidLocked()
                publishHeadLocked()
            }
        }
        removed.forEach { it.decision.complete(false) }
        return removed.size
    }

    fun cancelAll() {
        val removed: List<Entry>
        synchronized(lock) {
            removed = queue.toList()
            queue.clear()
            publishHeadLocked()
        }
        removed.forEach { it.decision.complete(false) }
    }

    /** Adapt this queue to [GuardedToolExecutor]'s [UserToolApproval] interface. */
    internal fun asUserToolApproval(
        kind: ApprovalKind = ApprovalKind.Other,
        titleFor: (ToolApprovalRequest) -> String = { it.id.toolName },
        detailsFor: (ToolApprovalRequest) -> String = { req ->
            req.arguments.entries.joinToString("\n") { (k, v) -> "$k: $v" }
        },
        hintFor: (ToolApprovalRequest) -> String = { "" },
    ): UserToolApproval = UserToolApproval { toolRequest ->
        val approvalRequest = ApprovalRequest(
            id = toolRequest.id.requestId,
            sessionId = toolRequest.id.sessionId,
            round = toolRequest.id.round,
            callId = toolRequest.id.callId,
            kind = kind,
            toolName = toolRequest.id.toolName,
            title = titleFor(toolRequest),
            details = detailsFor(toolRequest),
            hint = hintFor(toolRequest),
            arguments = toolRequest.arguments,
        )
        val approved = enqueueAndAwait(approvalRequest)
        ToolApprovalDecision(toolRequest.id, approved)
    }

    private fun pruneInvalidLocked() {
        val iter = queue.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (!safeValid(entry.valid)) {
                iter.remove()
                entry.decision.complete(false)
            }
        }
    }

    private fun publishHeadLocked() {
        currentPending.value = queue.firstOrNull()?.request
        currentCount.value = queue.size
    }

    private fun safeValid(valid: () -> Boolean): Boolean = try {
        valid()
    } catch (_: Throwable) {
        false
    }
}
