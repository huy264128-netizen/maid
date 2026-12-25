package top.aaa000111.maid.agent.loop

import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.message.Attachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import top.aaa000111.maid.agent.ChatModelBinding
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentLoop
import top.aaa000111.maid.agent.loop.core.AgentModelProvider
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentPhase
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.guard.GuardedToolExecutor
import top.aaa000111.maid.agent.loop.persistence.AgentSessionSnapshot
import top.aaa000111.maid.agent.loop.persistence.SnapshotModelOptions
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.persistence.forRestore
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiSnapshot
import top.aaa000111.maid.agent.loop.presentation.toUiSnapshot
import top.aaa000111.maid.agent.loop.provider.KoogModelProvider
import top.aaa000111.maid.agent.loop.provider.ModelInput
import top.aaa000111.maid.agent.loop.provider.ProviderSignal
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.learning.TaskExecutionContext
import top.aaa000111.maid.provider.ReasoningPromptExecutor

/**
 * One accepted UI message. The dispatcher checks job identity under its lock on every publication
 * and on the final commit. A stopped job cannot publish into a replacement turn in the same session.
 */
internal class ConversationTurn(
    private val session: ChatSession,
    private val whileOwned: (action: () -> Unit) -> Boolean,
) {
    private val id = session.id
    private val start = AgentLoop.Start(id)
    private val status = session.loopStatus
    val approval = HistoryApproval(session.historyRequest, whileOwned)

    @Volatile private var loop: AgentLoop? = null
    private var terminal: AgentLoopUiSnapshot? = null

    fun <T : Any> whileCurrent(action: () -> T): T {
        var result: T? = null
        if (!whileOwned { result = action() }) throw CancellationException()
        return checkNotNull(result)
    }

    fun start() {
        session.setAgentSnapshot(AgentSessionSnapshot(id, status = SnapshotRunStatus.RUNNING))
        status.value = AgentLoopUiSnapshot(id, AgentLoopUiPhase.WaitingModel, start.round)
    }

    suspend fun generate(
        binding: ChatModelBinding,
        prompt: Prompt,
        text: String,
        attachments: List<Attachment>,
        history: ConversationHistory?,
    ): String = coroutineScope {
        val lookup = history?.takeIf { LLMCapability.Tools in binding.model.capabilities }
        val guard = lookup?.let { GuardedToolExecutor(id, approval) }
        val input = ModelInput(
            initialPrompt = prompt,
            attachments = attachments,
            tools = listOfNotNull(lookup?.descriptor),
        )
        val provider = KoogModelProvider(binding, input, ::observeSignal)
        var advertised: AgentRound? = null
        val model = AgentModelProvider { request ->
            whileCurrent {
                if (lookup != null && guard != null) {
                    guard.advertise(request, listOf(lookup.declaration))
                    advertised = request.round
                }
                provider.generate(request)
            }
        }
        val running = AgentLoop(model, guard, maxToolRounds = if (lookup == null) 0 else 1)
        val metadata = AgentSessionSnapshot(
            id,
            model = binding.provider?.let {
                SnapshotModelOptions(
                    providerId = it.id,
                    modelId = binding.model.id,
                    reasoningEffort = (binding.executor as? ReasoningPromptExecutor)?.effort?.id,
                )
            },
            status = SnapshotRunStatus.RUNNING,
        )
        // Invalid optional model identifiers must not prevent saving the interruption marker.
        val validated = try {
            metadata.forRestore(id)
            metadata
        } catch (_: IllegalArgumentException) {
            metadata.copy(model = null)
        }
        whileCurrent {
            loop = running
            session.setAgentSnapshot(validated)
        }

        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            running.snapshot.collect { snapshot ->
                if (snapshot.phase != AgentPhase.Idle) {
                    whileOwned {
                        val next = snapshot.toUiSnapshot(id)
                        val previous = status.value
                        status.value = if (previous?.round == next.round && next.phase == AgentLoopUiPhase.WaitingModel) {
                            next.copy(summary = previous?.summary.orEmpty())
                        } else next
                    }
                }
            }
        }
        val outcome = try {
            running.run(AgentInput(id, text), start)
        } finally {
            observer.cancel()
            advertised?.let { guard?.revoke(it) }
            loop = null
        }
        currentCoroutineContext().ensureActive()
        whileCurrent { terminal = outcome.toUiSnapshot(id) }
        when (outcome) {
            is AgentOutcome.Completed -> outcome.text
            is AgentOutcome.Failed -> throw outcome.cause
            is AgentOutcome.ModelCancelled, is AgentOutcome.UserCancelled -> throw CancellationException()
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

    suspend fun commit(binding: ChatModelBinding, user: String, attachments: List<Attachment>, reply: String) {
        currentCoroutineContext().ensureActive()
        val item = ChatItem.AssistantMessage(markdown = reply, provider = binding.provider, modelId = binding.model.id)
        val finished = checkNotNull(terminal)
        check(finished.phase == AgentLoopUiPhase.Completed)
        whileCurrent {
            session.commitConversation(user, attachments, item)
            status.value = finished
        }
        currentCoroutineContext()[TaskExecutionContext]?.recordOutput(item.id)
    }

    /** Called with the owner lock, including when cancellation precedes the first provider frame. */
    fun finish(phase: AgentLoopUiPhase) {
        approval.clear()
        if (status.value?.phase == AgentLoopUiPhase.Completed) return
        status.value = AgentLoopUiSnapshot(id, phase, terminal?.round ?: status.value?.round)
        session.snapshot().agentSnapshot?.let {
            session.setAgentSnapshot(it.copy(status = SnapshotRunStatus.IDLE))
        }
    }

    fun stop() {
        loop?.cancel(start.round.runId)
    }
}
