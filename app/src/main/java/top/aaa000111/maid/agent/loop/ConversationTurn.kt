package top.aaa000111.maid.agent.loop

import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.message.Attachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.aaa000111.maid.agent.ChatModelBinding
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentLoop
import top.aaa000111.maid.agent.loop.core.AgentLoopConfig
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentPhase
import top.aaa000111.maid.agent.loop.core.LoopToolCatalog
import top.aaa000111.maid.agent.loop.core.ToolExchange
import top.aaa000111.maid.agent.loop.persistence.AgentSessionSnapshot
import top.aaa000111.maid.agent.loop.persistence.SnapshotModelOptions
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.persistence.forRestore
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiSnapshot
import top.aaa000111.maid.agent.loop.presentation.toUiSnapshot
import top.aaa000111.maid.agent.loop.provider.GenerationOptions
import top.aaa000111.maid.agent.loop.provider.KoogModelProvider
import top.aaa000111.maid.agent.loop.provider.ModelInput
import top.aaa000111.maid.agent.loop.provider.ProviderSignal
import top.aaa000111.maid.agent.loop.subagent.SubagentScheduler
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.learning.TaskExecutionContext
import top.aaa000111.maid.provider.ReasoningPromptExecutor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unified foreground turn controller bridging a [ChatSession] to LyraLab's [AgentLoop].
 *
 * Manages streaming UI status, reasoning summaries, `Yielding` user-input wake-ups,
 * subagent cancellation/UI observation, snapshot persistence, and `retry()` / `resume()`.
 */
internal class ConversationTurn(
    private val session: ChatSession,
    private val whileOwned: (action: () -> Unit) -> Boolean,
) {
    private val id = session.id
    private val start = AgentLoop.Start(id)
    private val status = session.loopStatus

    @Volatile private var loop: AgentLoop? = null
    @Volatile private var activeScheduler: SubagentScheduler? = null
    @Volatile private var lastBinding: ChatModelBinding? = null
    @Volatile private var lastUserText: String = ""
    @Volatile private var lastAttachments: List<Attachment> = emptyList()
    @Volatile private var retryable: Boolean = false
    private val stopped = AtomicBoolean(false)
    private val pendingCleanup = AtomicReference<(suspend () -> Unit)?>(null)
    private val pendingSyncCleanup = AtomicReference<(() -> Unit)?>(null)

    private var terminal: AgentLoopUiSnapshot? = null

    val runId: Long get() = start.round.runId

    fun <T : Any> whileCurrent(action: () -> T): T {
        var result: T? = null
        if (!whileOwned { result = action() }) throw CancellationException()
        return checkNotNull(result)
    }

    fun isYielding(): Boolean = loop?.snapshot?.value?.phase == AgentPhase.Yielding

    fun canRetry(): Boolean = retryable && loop?.canRetry == true

    fun wakeWithInput(text: String, attachments: List<Attachment> = emptyList()): Boolean {
        return loop?.wakeWithInput(id, text, attachments) == true
    }

    fun cancelSubagent(taskId: String): Boolean {
        return activeScheduler?.cancelTask(taskId) == true
    }

    fun start() {
        val currentSnap = session.snapshot().agentSnapshot
        val runningSnap = (currentSnap ?: AgentSessionSnapshot(id))
            .copy(status = SnapshotRunStatus.RUNNING, resumePending = false, canRetry = false)
        session.setAgentSnapshot(runningSnap)
        status.value = AgentLoopUiSnapshot(id, AgentLoopUiPhase.WaitingModel, start.round)
    }

    suspend fun execute(
        binding: ChatModelBinding,
        prompt: Prompt,
        text: String,
        attachments: List<Attachment>,
        toolCatalog: LoopToolCatalog,
        maxToolRounds: Int,
        memoryContext: String? = null,
        subagentScheduler: SubagentScheduler? = null,
        restoredSnapshot: AgentSessionSnapshot? = null,
        streaming: Boolean = true,
        onDisposeResources: (suspend () -> Unit)? = null,
        onDisposeSync: (() -> Unit)? = null,
    ): AgentOutcome.Completed {
        pendingCleanup.set(onDisposeResources)
        pendingSyncCleanup.set(onDisposeSync)
        var enteredLoop = false
        try {
            val supportsTools = LLMCapability.Tools in binding.model.capabilities
            val effectiveCatalog = if (supportsTools) toolCatalog else LoopToolCatalog.EMPTY
            val effectiveMaxRounds = if (supportsTools) maxToolRounds.coerceAtLeast(0) else 0

            val hasTasks = session.taskStore.activeCount > 0 || session.taskStore.readyCount > 0
            val modelInput = ModelInput(
                initialPrompt = prompt,
                tools = effectiveCatalog.visibleDescriptors(hasTasks),
                attachments = attachments,
                options = GenerationOptions(streaming = streaming),
                memoryContext = memoryContext,
            )
            val provider = KoogModelProvider(binding, modelInput, ::observeSignal)
            val running = AgentLoop(
                provider = provider,
                toolCatalog = effectiveCatalog,
                config = AgentLoopConfig(maxToolRounds = effectiveMaxRounds),
                taskStore = session.taskStore,
            )

            if (restoredSnapshot != null) {
                running.restoreSnapshot(restoredSnapshot)
            }

            val modelMeta = validatedModelOptions(binding)
            val runningSnapshot = AgentSessionSnapshot(
                sessionId = id,
                model = modelMeta,
                status = SnapshotRunStatus.RUNNING,
                readyTasks = session.taskStore.exportReadyTasks(),
                resumePending = true,
                maxToolRounds = effectiveMaxRounds,
            )
            val safeSnapshot = runCatching { runningSnapshot.forRestore(id); runningSnapshot }
                .getOrElse { runningSnapshot.copy(model = null) }

            whileCurrent {
                loop = running
                activeScheduler = subagentScheduler
                lastBinding = binding
                lastUserText = text
                lastAttachments = attachments
                retryable = false
                session.setAgentSnapshot(safeSnapshot)
            }

            enteredLoop = true
            return runOnLoop(
                running = running,
                binding = binding,
                subagentScheduler = subagentScheduler,
            ) {
                if (restoredSnapshot != null && running.resumePending) {
                    running.resume(
                        overrideInput = text.takeIf { it.isNotBlank() }?.let { AgentInput(id, it, attachments) },
                    )
                } else {
                    running.run(AgentInput(id, text, attachments), start)
                }
            }
        } finally {
            if (!enteredLoop) {
                disposeActiveResources(activeRunId = null, scheduler = subagentScheduler)
            }
        }
    }

    suspend fun retryLastFailure(): AgentOutcome.Completed {
        val running = checkNotNull(loop) { "No loop available for retry" }
        val binding = checkNotNull(lastBinding) { "No model binding available for retry" }
        check(running.canRetry) { "Last failure is not retryable" }
        val scheduler = activeScheduler
        var enteredLoop = false
        try {
            whileCurrent {
                retryable = false
                status.value = AgentLoopUiSnapshot(id, AgentLoopUiPhase.WaitingModel, start.round)
            }
            enteredLoop = true
            return runOnLoop(
                running = running,
                binding = binding,
                subagentScheduler = scheduler,
            ) {
                running.retry()
            }
        } finally {
            if (!enteredLoop) {
                disposeActiveResources(activeRunId = null, scheduler = scheduler)
            }
        }
    }

    private suspend fun runOnLoop(
        running: AgentLoop,
        binding: ChatModelBinding,
        subagentScheduler: SubagentScheduler?,
        drive: suspend () -> AgentOutcome,
    ): AgentOutcome.Completed = coroutineScope {
        val snapshotObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            running.snapshot.collect { snap ->
                if (snap.phase != AgentPhase.Idle) {
                    whileOwned {
                        val next = snap.toUiSnapshot(id)
                        val previous = status.value
                        status.value = if (previous?.round == next.round && next.phase == AgentLoopUiPhase.WaitingModel) {
                            next.copy(summary = previous?.summary.orEmpty())
                        } else next
                    }
                }
            }
        }
        val subagentObserver = subagentScheduler?.let { scheduler ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                scheduler.subagents.collect { list ->
                    session.updateSubagents(list)
                }
            }
        }

        var outcome: AgentOutcome? = null
        var keepForRetry = false
        try {
            try {
                outcome = drive()
            } finally {
                snapshotObserver.cancel()
                subagentObserver?.cancel()
            }

            val completedOutcome = checkNotNull(outcome)
            currentCoroutineContext().ensureActive()
            whileCurrent {
                terminal = completedOutcome.toUiSnapshot(id)
            }

            when (completedOutcome) {
                is AgentOutcome.Completed -> completedOutcome
                is AgentOutcome.Failed -> {
                    val failedSnap = runCatching {
                        running.captureSnapshot(
                            sessionId = id,
                            model = validatedModelOptions(binding),
                            attachmentIds = session.attachments.map { it.normalizedId },
                        )
                    }.getOrNull()
                    val owned = whileOwned {
                        if (failedSnap != null) session.setAgentSnapshot(failedSnap)
                        status.value = completedOutcome.toUiSnapshot(id)
                    }
                    keepForRetry = owned && !stopped.get() && completedOutcome.canRetry && running.canRetry
                    retryable = keepForRetry
                    throw completedOutcome.cause
                }
                is AgentOutcome.ModelCancelled, is AgentOutcome.UserCancelled -> {
                    throw CancellationException()
                }
            }
        } finally {
            if (!keepForRetry) {
                disposeActiveResources(
                    activeRunId = outcome?.round?.runId ?: running.snapshot.value.round?.runId,
                    scheduler = subagentScheduler,
                )
            }
        }
    }

    private suspend fun disposeActiveResources(
        activeRunId: Long?,
        scheduler: SubagentScheduler?,
    ) {
        withContext(NonCancellable) {
            if (activeRunId != null) {
                scheduler?.cancelRun(activeRunId)
            } else {
                scheduler?.cancelAll()
            }
            val cleanup = pendingCleanup.getAndSet(null)
            pendingSyncCleanup.set(null)
            activeScheduler = null
            loop = null
            runCatching { cleanup?.invoke() }
        }
    }

    private fun observeSignal(signal: ProviderSignal) {
        if (signal !is ProviderSignal.ReasoningDelta) return
        whileOwned {
            val current = loop?.snapshot?.value ?: return@whileOwned
            if (current.round != signal.round || current.phase != AgentPhase.WaitingModel || current.preview.isNotEmpty()) {
                return@whileOwned
            }
            val old = status.value?.takeIf { it.round == signal.round }?.summary.orEmpty()
            status.value = current.toUiSnapshot(id).copy(summary = (old + signal.text).takeLast(4096))
        }
    }

    suspend fun commit(
        binding: ChatModelBinding,
        user: String,
        attachments: List<Attachment>,
        reply: String,
        exchanges: List<ToolExchange> = emptyList(),
    ) {
        currentCoroutineContext().ensureActive()
        val item = if (reply.isNotBlank()) {
            ChatItem.AssistantMessage(
                markdown = reply,
                provider = binding.provider,
                modelId = binding.model.id,
            )
        } else {
            null
        }
        val finished = terminal ?: AgentLoopUiSnapshot(id, AgentLoopUiPhase.Completed, start.round)
        val idleSnapshot = AgentSessionSnapshot(
            sessionId = id,
            model = validatedModelOptions(binding),
            attachmentIds = session.attachments.map { it.normalizedId },
            status = SnapshotRunStatus.IDLE,
            readyTasks = session.taskStore.exportReadyTasks(),
            resumePending = false,
            canRetry = false,
        )
        val safeIdle = runCatching { idleSnapshot.forRestore(id); idleSnapshot }
            .getOrElse { idleSnapshot.copy(model = null) }
        whileCurrent {
            session.commitTurn(
                userMessage = user,
                userAttachments = attachments,
                exchanges = exchanges,
                assistant = item,
                snapshot = safeIdle,
            )
            status.value = finished.copy(
                activeAsyncTasks = session.taskStore.activeCount,
                readyAsyncTasks = session.taskStore.readyCount,
            )
        }
        if (item != null) {
            currentCoroutineContext()[TaskExecutionContext]?.recordOutput(item.id)
        }
    }

    /** Called with the owner lock, including when cancellation precedes the first provider frame. */
    fun finish(phase: AgentLoopUiPhase) {
        if (status.value?.phase == AgentLoopUiPhase.Completed) return
        if (phase == AgentLoopUiPhase.Failed && retryable) {
            // Preserve canRetry UI state and snapshot so the user can tap Retry.
            return
        }
        status.value = AgentLoopUiSnapshot(
            sessionId = id,
            phase = phase,
            round = terminal?.round ?: status.value?.round,
            activeAsyncTasks = session.taskStore.activeCount,
            readyAsyncTasks = session.taskStore.readyCount,
        )
        session.snapshot().agentSnapshot?.let {
            session.setAgentSnapshot(
                it.copy(
                    status = SnapshotRunStatus.IDLE,
                    resumePending = false,
                    canRetry = false,
                    readyTasks = session.taskStore.exportReadyTasks(),
                ),
            )
        }
    }

    fun stop() {
        val firstStop = stopped.compareAndSet(false, true)
        retryable = false
        val currentRunId = loop?.snapshot?.value?.round?.runId
        loop?.cancel(start.round.runId)
        if (currentRunId != null && currentRunId != start.round.runId) {
            loop?.cancel(currentRunId)
        }
        activeScheduler?.cancelRun(start.round.runId)
        if (currentRunId != null && currentRunId != start.round.runId) {
            activeScheduler?.cancelRun(currentRunId)
        } else if (currentRunId == null) {
            activeScheduler?.cancelAll()
        }
        if (firstStop) {
            session.approvalQueue.cancelForSession(id)
        }
    }

    fun disposeSync() {
        stop()
        val syncCleanup = pendingSyncCleanup.getAndSet(null)
        activeScheduler?.cancelAll()
        activeScheduler = null
        loop = null
        runCatching { syncCleanup?.invoke() }
    }

    suspend fun dispose() {
        stop()
        disposeResourcesOnly()
    }

    /** Releases pending tool/virtual-display resources without touching session-scoped approval queues. */
    suspend fun disposeResourcesOnly() {
        val cleanup = pendingCleanup.getAndSet(null)
        pendingSyncCleanup.set(null)
        activeScheduler?.cancelAll()
        activeScheduler = null
        loop = null
        if (cleanup != null) {
            withContext(NonCancellable) {
                runCatching { cleanup() }
            }
        }
    }

    fun retryUserText(): String = lastUserText

    fun retryAttachments(): List<Attachment> = lastAttachments

    fun retryBinding(): ChatModelBinding? = lastBinding

    private fun validatedModelOptions(binding: ChatModelBinding): SnapshotModelOptions? {
        val provider = binding.provider ?: return null
        val options = SnapshotModelOptions(
            providerId = provider.id,
            modelId = binding.model.id,
            reasoningEffort = (binding.executor as? ReasoningPromptExecutor)?.effort?.id,
        )
        return runCatching {
            AgentSessionSnapshot(id, model = options).forRestore(id)
            options
        }.getOrNull()
    }
}
