package top.aaa000111.maid.agent.loop.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import top.aaa000111.maid.agent.loop.batch.BatchUpdate
import top.aaa000111.maid.agent.loop.batch.ForegroundToolBatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One caller-owned run at a time. Only the channel consumer changes the round, batch and UI. */
class AgentLoop(
    private val provider: AgentModelProvider,
    private val tools: AuthorizedToolExecutor? = null,
    private val maxToolRounds: Int = 0,
) {
    init {
        require(maxToolRounds >= 0)
    }

    private val active = AtomicReference<Run?>()
    private val state = MutableStateFlow(AgentSnapshot())
    val snapshot: StateFlow<AgentSnapshot> = state.asStateFlow()

    /** The UI needs the same stop target while availability, attachments and memory are prepared. */
    internal class Start(private val sessionId: String) {
        val round = AgentRound(nextRunId.incrementAndGet(), 1)
        private val claimed = AtomicBoolean()

        fun claim(input: AgentInput): Long {
            require(input.sessionId == sessionId)
            check(claimed.compareAndSet(false, true)) { "Run ID already used" }
            return round.runId
        }
    }

    suspend fun run(input: AgentInput): AgentOutcome = run(input, Start(input.sessionId))

    internal suspend fun run(input: AgentInput, start: Start): AgentOutcome {
        require(input.sessionId.isNotBlank() && input.text.isNotBlank())
        currentCoroutineContext().ensureActive()
        val run = Run(input, start.claim(input))
        check(active.compareAndSet(null, run)) { "A conversation is already running" }
        try {
            return run.execute()
        } finally {
            // An Idle observer may start the next turn synchronously. Release ownership first,
            // then clear only this run's last snapshot, never a newer run's WaitingModel.
            val last = state.value
            active.set(null)
            state.compareAndSet(last, AgentSnapshot())
        }
    }

    /** A late confirmation for a previous turn must never stop the current one. */
    fun cancel(runId: Long): Boolean = active.get()?.takeIf { it.id == runId }?.cancel() ?: false

    private inner class Run(private val input: AgentInput, val id: Long) {
        private val events = Channel<Delivery>(Channel.BUFFERED)
        private val ending = AtomicBoolean()
        @Volatile private var runJob: Job? = null
        private var round = AgentRound(id, 1)
        private val exchanges = mutableListOf<ToolExchange>()
        private var batch: ForegroundToolBatch? = null
        private val yielding = mutableSetOf<String>()

        fun cancel(): Boolean {
            if (!ending.compareAndSet(false, true)) return false
            // Wake the consumer without draining deltas. Also cancel producers here so an
            // already queued tool continuation cannot resume while the consumer is waiting.
            events.cancel()
            runJob?.cancelChildren()
            return true
        }

        suspend fun execute(): AgentOutcome = coroutineScope {
            runJob = coroutineContext.job
            try {
                val result = consume(this)
                val outcome = if (ending.compareAndSet(false, true)) result else AgentOutcome.UserCancelled(round)
                if (outcome is AgentOutcome.UserCancelled || outcome is AgentOutcome.ModelCancelled) {
                    state.value = AgentSnapshot(AgentPhase.Cancelling, round)
                }
                outcome
            } catch (e: CancellationException) {
                state.value = AgentSnapshot(AgentPhase.Cancelling, round)
                throw e
            } finally {
                ending.set(true)
                events.cancel()
                batch?.cancel(round)
                // This scope contains only this run's producers. Wait for their cleanup before Idle.
                coroutineContext.cancelChildren()
            }
        }

        private suspend fun consume(scope: CoroutineScope): AgentOutcome {
            startModel(scope)
            while (true) {
                scope.ensureActive()
                val delivery = events.receiveCatching().getOrNull()
                if (delivery == null || ending.get()) return AgentOutcome.UserCancelled(round)
                when (delivery) {
                    is Delivery.Model -> {
                        val event = delivery.event
                        if (batch != null || event.round != round) continue
                        when (event) {
                            is ModelEvent.TextDelta -> {
                                val previous = state.value
                                state.value = previous.copy(preview = previous.preview + event.text)
                            }
                            is ModelEvent.Cancelled -> return AgentOutcome.ModelCancelled(round)
                            is ModelEvent.Failed -> return AgentOutcome.Failed(round, event.cause)
                            is ModelEvent.Finished -> acceptOutput(scope, event)?.let { return it }
                        }
                    }
                    is Delivery.Incomplete -> if (delivery.round == round) {
                        return failure("Stream ended without a matching terminal event")
                    }
                    is Delivery.Tool -> {
                        val current = batch ?: continue
                        val update = when (delivery) {
                            is Delivery.Result -> current.accept(delivery.source, delivery.event)
                            is Delivery.Error -> current.failed(delivery.source, delivery.cause)
                        }
                        val callId = delivery.source.call.callId
                        when (update) {
                            is BatchUpdate.Rejected, is BatchUpdate.Cancelled -> continue
                            BatchUpdate.Yielding -> yielding.add(callId)
                            BatchUpdate.Pending -> yielding.remove(callId)
                            is BatchUpdate.Ready -> {
                                exchanges.add(update.exchange)
                                batch = null
                                yielding.clear()
                                round = AgentRound(id, round.roundId + 1)
                                startModel(scope)
                                continue
                            }
                        }
                        publishTools(current)
                    }
                }
            }
        }

        private fun startModel(scope: CoroutineScope) {
            val request = ModelRequest(round, input, buildList { addAll(exchanges) })
            state.value = AgentSnapshot(AgentPhase.WaitingModel, round)
            scope.launch {
                if (!ending.get()) collectModel(request, provider, events)
            }
        }

        private fun acceptOutput(scope: CoroutineScope, event: ModelEvent.Finished): AgentOutcome? {
            val output = event.output
            when (output.finishReason) {
                ModelFinishReason.Incomplete -> return failure("Incomplete model output")
                ModelFinishReason.Stop -> {
                    if (output.toolCalls.isNotEmpty() || output.text.isBlank()) return failure("Invalid final answer")
                    return AgentOutcome.Completed(round, output.text)
                }
                ModelFinishReason.ToolCalls -> Unit
            }
            val executor = tools ?: return failure("No authorized tool executor")
            if (exchanges.size >= maxToolRounds) return failure("Tool round limit reached")
            val current = try {
                // Validate the entire batch before exposing any call to the executor.
                require(output.toolCalls.all { Json.parseToJsonElement(it.argumentsJson) is JsonObject })
                ForegroundToolBatch(input.sessionId, event)
            } catch (_: IllegalArgumentException) {
                return failure("Invalid tool batch")
            }
            batch = current
            publishTools(current)
            for (request in current.requests) {
                scope.launch {
                    if (!ending.get()) collectTool(request, executor, events)
                }
            }
            return null
        }

        private fun publishTools(current: ForegroundToolBatch) {
            val phase = if (yielding.isEmpty()) AgentPhase.WaitingTools else AgentPhase.Yielding
            state.value = AgentSnapshot(phase, round, pendingTools = current.pendingCount)
        }

        private fun failure(message: String) = AgentOutcome.Failed(round, IllegalStateException(message))
    }

    private companion object {
        val nextRunId = AtomicLong()
    }
}

/** Keep the original request with every tool callback so a result cannot fill a sibling's slot. */
private sealed interface Delivery {
    data class Model(val event: ModelEvent) : Delivery
    data class Incomplete(val round: AgentRound) : Delivery
    sealed interface Tool : Delivery {
        val source: ToolRequest
    }
    data class Result(override val source: ToolRequest, val event: ToolEvent) : Tool
    data class Error(override val source: ToolRequest, val cause: Exception) : Tool
}

private suspend fun collectModel(
    request: ModelRequest,
    provider: AgentModelProvider,
    events: Channel<Delivery>,
) {
    val round = request.round
    var terminal: ModelEvent? = null
    try {
        coroutineScope {
            provider.generate(request).firstOrNull { event ->
                if (event.round != round) return@firstOrNull false
                when (event) {
                    is ModelEvent.TextDelta -> events.send(Delivery.Model(event))
                    is ModelEvent.Finished -> {
                        // Snapshot the provider-owned list before the flow can recycle its buffer.
                        val calls = buildList { addAll(event.output.toolCalls) }
                        terminal = event.copy(output = event.output.copy(toolCalls = calls))
                    }
                    else -> terminal = event
                }
                terminal != null
            }
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        // A cleanup failure cannot replace a terminal event already accepted from this source.
        if (terminal == null) {
            terminal = if (e is CancellationException) ModelEvent.Cancelled(round) else ModelEvent.Failed(round, e)
        }
    }
    events.send(terminal?.let { Delivery.Model(it) } ?: Delivery.Incomplete(round))
}

private suspend fun collectTool(
    request: ToolRequest,
    executor: AuthorizedToolExecutor,
    events: Channel<Delivery>,
) {
    var terminal: Delivery? = null
    try {
        coroutineScope {
            executor.execute(request).firstOrNull { event ->
                if (event.round != request.round || event.callId != request.call.callId) return@firstOrNull false
                val delivery = Delivery.Result(request, event)
                when (event) {
                    is ToolEvent.Yielding -> events.send(delivery)
                    is ToolEvent.Finished -> terminal = delivery
                }
                terminal != null
            }
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        if (terminal == null) terminal = Delivery.Error(request, e)
    }
    events.send(terminal ?: Delivery.Incomplete(request.round))
}
