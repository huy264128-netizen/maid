package top.aaa000111.maid.agent.loop.core

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.message.Attachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.aaa000111.maid.agent.loop.batch.BatchUpdate
import top.aaa000111.maid.agent.loop.batch.ForegroundToolBatch
import top.aaa000111.maid.agent.loop.persistence.AgentSessionSnapshot
import top.aaa000111.maid.agent.loop.persistence.SnapshotCall
import top.aaa000111.maid.agent.loop.persistence.SnapshotMessage
import top.aaa000111.maid.agent.loop.persistence.SnapshotModelOptions
import top.aaa000111.maid.agent.loop.persistence.SnapshotRole
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.persistence.forRestore
import top.aaa000111.maid.agent.loop.provider.ModelProviderException
import top.aaa000111.maid.agent.loop.tasks.AsyncTaskInfo
import top.aaa000111.maid.agent.loop.tasks.CollectedTask
import top.aaa000111.maid.agent.loop.tasks.RunTaskResultStore
import top.aaa000111.maid.agent.loop.tasks.TaskClaim
import top.aaa000111.maid.agent.loop.tasks.TaskHandle
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One caller-owned run at a time. Only the channel consumer changes the round, batch and UI. */
class AgentLoop(
    private val provider: AgentModelProvider,
    private val tools: AuthorizedToolExecutor? = null,
    maxToolRounds: Int = 0,
    private val toolCatalog: LoopToolCatalog? = null,
    private val config: AgentLoopConfig = AgentLoopConfig(
        maxToolRounds = maxToolRounds,
        maxModelRetries = 0,
    ),
    taskStore: RunTaskResultStore? = null,
) {
    constructor(
        provider: AgentModelProvider,
        toolCatalog: LoopToolCatalog,
        config: AgentLoopConfig = AgentLoopConfig(),
        taskStore: RunTaskResultStore? = null,
        fallbackExecutor: AuthorizedToolExecutor? = null,
    ) : this(
        provider = provider,
        tools = fallbackExecutor,
        maxToolRounds = config.maxToolRounds,
        toolCatalog = toolCatalog,
        config = config,
        taskStore = taskStore,
    )

    init {
        require(maxToolRounds >= 0)
    }

    private data class RetryPoint(
        val input: AgentInput,
        val exchanges: List<ToolExchange>,
        val toolRounds: Int,
        val maxToolRounds: Int,
    )

    private data class ResumeState(
        val sessionId: String,
        val input: AgentInput?,
        val exchanges: List<ToolExchange>,
        val toolRounds: Int,
        val maxToolRounds: Int,
    )

    private class ActiveAsyncJob(
        val taskId: String,
        val runId: Long,
        val cancelHandlers: MutableList<() -> Unit> = mutableListOf(),
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var job: Job? = null,
    ) {
        fun cancelNow() {
            if (!cancelled.compareAndSet(false, true)) return
            val handlers = synchronized(cancelHandlers) {
                val copy = cancelHandlers.toList()
                cancelHandlers.clear()
                copy
            }
            for (handler in handlers) {
                runCatching { handler() }
            }
            job?.cancel()
        }
    }

    private val active = AtomicReference<Run?>()
    private val state = MutableStateFlow(AgentSnapshot())
    val snapshot: StateFlow<AgentSnapshot> = state.asStateFlow()

    private val storeRef = AtomicReference<RunTaskResultStore?>(taskStore)
    private val retryPointRef = AtomicReference<RetryPoint?>()
    private val resumeStateRef = AtomicReference<ResumeState?>()
    private val lastCompletedSessionRef = AtomicReference<String?>()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asyncJobsByRun = ConcurrentHashMap<Long, MutableList<ActiveAsyncJob>>()

    val canRetry: Boolean
        get() = retryPointRef.get() != null && active.get() == null && resumeStateRef.get() == null

    val resumePending: Boolean
        get() = resumeStateRef.get() != null

    val asyncTasks: StateFlow<List<AsyncTaskInfo>>?
        get() = storeRef.get()?.tasks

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
        val runId = start.claim(input)
        return executeRun(
            input = input,
            runId = runId,
            initialExchanges = emptyList(),
            initialToolRounds = 0,
            effectiveMaxToolRounds = config.maxToolRounds,
        )
    }

    /**
     * Retry the last failed model round without duplicating user input or re-running committed tool batches.
     */
    suspend fun retry(): AgentOutcome {
        currentCoroutineContext().ensureActive()
        check(active.get() == null) { "A conversation is already running" }
        check(resumeStateRef.get() == null) { "Dismiss or resume the pending restored run first" }
        val point = retryPointRef.getAndSet(null) ?: throw IllegalStateException("No retryable failure")
        val runId = nextRunId.incrementAndGet()
        val retaggedExchanges = point.exchanges.map { it.copy(round = it.round.copy(runId = runId)) }
        return executeRun(
            input = point.input,
            runId = runId,
            initialExchanges = retaggedExchanges,
            initialToolRounds = point.toolRounds,
            effectiveMaxToolRounds = point.maxToolRounds,
        )
    }

    /**
     * Resume a restored interrupted run. If [overrideInput] is omitted, uses the restored user input.
     */
    suspend fun resume(overrideInput: AgentInput? = null): AgentOutcome {
        currentCoroutineContext().ensureActive()
        check(active.get() == null) { "A conversation is already running" }
        val pending = resumeStateRef.getAndSet(null) ?: throw IllegalStateException("No pending resume")
        val input = overrideInput ?: pending.input
            ?: throw IllegalStateException("Restored run has no input; supply overrideInput")
        require(input.sessionId == pending.sessionId && input.text.isNotBlank())
        val runId = nextRunId.incrementAndGet()
        val maxRounds = pending.maxToolRounds.coerceAtMost(config.maxToolRounds)
            .coerceAtLeast(pending.toolRounds)
        val retaggedExchanges = pending.exchanges.map { it.copy(round = it.round.copy(runId = runId)) }
        return executeRun(
            input = input,
            runId = runId,
            initialExchanges = retaggedExchanges,
            initialToolRounds = pending.toolRounds,
            effectiveMaxToolRounds = maxRounds,
        )
    }

    /** Dismiss a pending restored run while preserving restored readyTasks. */
    fun dismissResume(): Boolean {
        if (active.get() != null) return false
        val removed = resumeStateRef.getAndSet(null) != null
        if (removed) {
            publishIdleSnapshot()
        }
        return removed
    }

    fun clearRetry() {
        if (retryPointRef.getAndSet(null) != null && active.get() == null) {
            publishIdleSnapshot()
        }
    }

    /**
     * Submit new user input while the loop is in [AgentPhase.Yielding] waiting on async `wait`/`yield` calls.
     * Pending control calls receive `{"status":"user_input"}`, background tasks keep running, and
     * the new user message is appended after the committed tool batch.
     */
    fun submitDuringYield(input: AgentInput): Boolean {
        if (input.sessionId.isBlank() || input.text.isBlank()) return false
        val current = active.get() ?: return false
        return current.submitWakeInput(input)
    }

    fun wakeWithInput(
        sessionId: String,
        text: String,
        attachments: List<Attachment> = emptyList(),
    ): Boolean = submitDuringYield(AgentInput(sessionId, text, attachments))

    /** A late confirmation for a previous turn must never stop the current one. */
    fun cancel(runId: Long): Boolean = active.get()?.takeIf { it.id == runId }?.cancel() ?: false

    /**
     * Capture a point-in-time snapshot of this loop (messages/exchanges, tasks, readyTasks, resumePending,
     * toolRounds, canRetry) without mutating or interrupting live execution.
     */
    fun captureSnapshot(
        sessionId: String,
        model: SnapshotModelOptions? = null,
        attachmentIds: List<String> = emptyList(),
    ): AgentSessionSnapshot {
        val currentRun = active.get()
        val retryPoint = retryPointRef.get()
        val resumeState = resumeStateRef.get()
        val store = storeRef.get()

        val isCancelling = state.value.phase == AgentPhase.Cancelling
        val excludeRunId = if (isCancelling && currentRun != null) currentRun.id else null

        val messages = buildList {
            val sourceInput = currentRun?.input ?: retryPoint?.input ?: resumeState?.input
            val sourceExchanges = currentRun?.snapshotExchanges()
                ?: retryPoint?.exchanges
                ?: resumeState?.exchanges
                ?: emptyList()
            if (sourceInput != null) {
                add(
                    SnapshotMessage(
                        sessionId = sessionId,
                        id = "u-${sourceInput.hashCode()}-${sourceExchanges.size}",
                        role = SnapshotRole.USER,
                        text = sourceInput.text,
                    ),
                )
            }
            var seq = 0
            for (exchange in sourceExchanges) {
                if (exchange.output.text.isNotEmpty()) {
                    add(
                        SnapshotMessage(
                            sessionId = sessionId,
                            id = "a-${exchange.round.runId}-${exchange.round.roundId}-${seq++}",
                            role = SnapshotRole.ASSISTANT,
                            text = exchange.output.text,
                        ),
                    )
                }
                for (call in exchange.output.toolCalls) {
                    add(
                        SnapshotMessage(
                            sessionId = sessionId,
                            id = "tc-${exchange.round.runId}-${exchange.round.roundId}-${call.callId}",
                            role = SnapshotRole.TOOL_CALL,
                            call = SnapshotCall(exchange.round.runId, exchange.round.roundId, call.callId, call.name),
                        ),
                    )
                }
                val byId = exchange.results.associateBy { it.callId }
                for (call in exchange.output.toolCalls) {
                    val result = byId[call.callId] ?: continue
                    add(
                        SnapshotMessage(
                            sessionId = sessionId,
                            id = "tr-${exchange.round.runId}-${exchange.round.roundId}-${call.callId}",
                            role = SnapshotRole.TOOL_RESULT,
                            text = result.text,
                            call = SnapshotCall(exchange.round.runId, exchange.round.roundId, call.callId, call.name),
                            isError = result.isError,
                        ),
                    )
                }
                exchange.wakeInput?.let { wake ->
                    add(
                        SnapshotMessage(
                            sessionId = sessionId,
                            id = "uw-${exchange.round.runId}-${exchange.round.roundId}-${seq++}",
                            role = SnapshotRole.USER,
                            text = wake.text,
                        ),
                    )
                }
            }
        }

        val tasks = store?.exportSnapshotTasks(excludeRunId) ?: emptyList()
        val readyTasks = store?.exportReadyTasks(excludeRunId) ?: emptyList()
        val hasRunningRun = currentRun != null && !isCancelling
        val hasRetry = retryPoint != null
        val effectiveResumePending = hasRunningRun || hasRetry || resumeState != null
        val toolRounds = currentRun?.currentToolRounds()
            ?: retryPoint?.toolRounds
            ?: resumeState?.toolRounds
            ?: 0
        val maxToolRounds = currentRun?.effectiveMaxToolRounds
            ?: retryPoint?.maxToolRounds
            ?: resumeState?.maxToolRounds
            ?: config.maxToolRounds

        return AgentSessionSnapshot(
            sessionId = sessionId,
            messages = messages,
            model = model,
            tasks = tasks,
            attachmentIds = attachmentIds,
            status = when {
                hasRunningRun -> SnapshotRunStatus.RUNNING
                effectiveResumePending -> SnapshotRunStatus.INTERRUPTED
                else -> SnapshotRunStatus.IDLE
            },
            readyTasks = readyTasks,
            resumePending = effectiveResumePending,
            toolRounds = toolRounds,
            maxToolRounds = maxToolRounds,
            canRetry = hasRetry,
        ).forRestore(sessionId)
    }

    /**
     * Restore a previously captured snapshot into an idle loop.
     * Restores `readyTasks` so `wait`/`yield`/`monitor` can consume them, and sets `resumePending` if needed.
     */
    fun restoreSnapshot(snapshot: AgentSessionSnapshot) {
        check(active.get() == null) { "Cannot restore snapshot while a run is active" }
        val validated = snapshot.forRestore(snapshot.sessionId)
        val store = ensureTaskStore(validated.sessionId)
        if (validated.readyTasks.isNotEmpty()) {
            val maxRestoredRunId = store.restoreReadyTasks(validated.readyTasks)
            bumpRunIdAbove(maxRestoredRunId)
        }
        retryPointRef.set(null)
        if (validated.resumePending) {
            val lastUserText = validated.messages.lastOrNull { it.role == SnapshotRole.USER }?.text
            val restoredInput = lastUserText?.takeIf { it.isNotBlank() }?.let {
                AgentInput(validated.sessionId, it)
            }
            resumeStateRef.set(
                ResumeState(
                    sessionId = validated.sessionId,
                    input = restoredInput,
                    exchanges = emptyList(),
                    toolRounds = validated.toolRounds,
                    maxToolRounds = validated.maxToolRounds ?: config.maxToolRounds,
                ),
            )
        } else {
            resumeStateRef.set(null)
        }
        lastCompletedSessionRef.set(validated.sessionId)
        publishIdleSnapshot()
    }

    /** Cancel all background async tool jobs owned by this loop. */
    fun close() {
        active.get()?.cancel()
        val allJobs = asyncJobsByRun.values.flatten()
        asyncJobsByRun.clear()
        allJobs.forEach { it.cancelNow() }
        storeRef.get()?.cancel()
        backgroundScope.cancel()
    }

    private suspend fun executeRun(
        input: AgentInput,
        runId: Long,
        initialExchanges: List<ToolExchange>,
        initialToolRounds: Int,
        effectiveMaxToolRounds: Int,
    ): AgentOutcome {
        val run = Run(
            input = input,
            id = runId,
            initialExchanges = initialExchanges,
            initialToolRounds = initialToolRounds,
            effectiveMaxToolRounds = effectiveMaxToolRounds,
        )
        check(active.compareAndSet(null, run)) { "A conversation is already running" }
        retryPointRef.set(null)
        resumeStateRef.set(null)
        lastCompletedSessionRef.set(input.sessionId)
        var outcome: AgentOutcome? = null
        try {
            outcome = run.execute()
            return outcome
        } finally {
            // An Idle observer may start the next turn synchronously. Release ownership first,
            // then clear only this run's last snapshot, never a newer run's WaitingModel.
            val last = state.value
            val idle = buildIdleSnapshot()
            active.set(null)
            state.compareAndSet(last, idle)
        }
    }

    private fun ensureTaskStore(sessionId: String): RunTaskResultStore {
        val existing = storeRef.get()
        if (existing != null) return existing
        val created = RunTaskResultStore(sessionId = sessionId, boundRunId = null)
        return if (storeRef.compareAndSet(null, created)) created else checkNotNull(storeRef.get())
    }

    private fun buildIdleSnapshot(): AgentSnapshot {
        val store = storeRef.get()
        return AgentSnapshot(
            phase = AgentPhase.Idle,
            canRetry = retryPointRef.get() != null && resumeStateRef.get() == null,
            resumePending = resumeStateRef.get() != null,
            activeAsyncTasks = store?.activeCount ?: 0,
            readyAsyncTasks = store?.readyCount ?: 0,
        )
    }

    private fun publishIdleSnapshot() {
        if (active.get() == null) {
            state.value = buildIdleSnapshot()
        }
    }

    private fun cancelAsyncJobsForRun(runId: Long) {
        val jobs = asyncJobsByRun.remove(runId) ?: return
        jobs.forEach { it.cancelNow() }
    }

    private inner class Run(
        val input: AgentInput,
        val id: Long,
        initialExchanges: List<ToolExchange>,
        initialToolRounds: Int,
        val effectiveMaxToolRounds: Int,
    ) {
        private val events = Channel<Delivery>(Channel.BUFFERED)
        private val ending = AtomicBoolean()
        @Volatile private var runJob: Job? = null
        @Volatile private var runScope: CoroutineScope? = null
        private var round = AgentRound(id, (initialExchanges.maxOfOrNull { it.round.roundId } ?: 0L) + 1L)
        private val exchangesLock = Any()
        private val exchanges = initialExchanges.toMutableList()
        private var toolRounds = initialToolRounds

        // Legacy foreground batch (when toolCatalog == null)
        private var legacyBatch: ForegroundToolBatch? = null
        private val legacyYielding = mutableSetOf<String>()

        // Rich catalog batch (when toolCatalog != null)
        private var catalogBatch: CatalogBatch? = null
        private var advertisedTools: Map<String, LoopToolDefinition> = emptyMap()
        private var advertisedTaskControls: Boolean = false

        // Retry tracking for current model round
        private var roundRetryCount = 0
        private var receivedOutput = false
        private var waitingToRetry = false
        private val reasoningBuffer = StringBuilder()

        fun currentToolRounds(): Int = synchronized(exchangesLock) { toolRounds }

        fun snapshotExchanges(): List<ToolExchange> = synchronized(exchangesLock) {
            val copy = exchanges.toMutableList()
            catalogBatch?.let { activeBatch ->
                copy.add(activeBatch.closedExchange("Tool wait interrupted by session restore"))
            }
            copy
        }

        fun submitWakeInput(wake: AgentInput): Boolean {
            if (ending.get()) return false
            if (wake.sessionId != input.sessionId) return false
            if (state.value.phase != AgentPhase.Yielding) return false
            if (events.trySend(Delivery.WakeUserInput(wake)).isSuccess) return true
            val scope = runScope ?: return false
            scope.launch {
                if (!ending.get()) events.send(Delivery.WakeUserInput(wake))
            }
            return true
        }

        fun notifyAsyncTaskChanged() {
            if (ending.get()) return
            if (events.trySend(Delivery.AsyncTaskChanged).isSuccess) return
            runScope?.launch {
                if (!ending.get()) events.send(Delivery.AsyncTaskChanged)
            }
        }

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
            runScope = this
            try {
                val result = consume(this)
                val outcome = if (ending.compareAndSet(false, true)) {
                    result
                } else {
                    closeInFlightBatchForCancellation()
                    AgentOutcome.UserCancelled(round, snapshotCommittedExchanges())
                }
                if (outcome is AgentOutcome.UserCancelled || outcome is AgentOutcome.ModelCancelled) {
                    publishState(AgentPhase.Cancelling)
                    retireCurrentRunTasks()
                }
                outcome
            } catch (e: CancellationException) {
                publishState(AgentPhase.Cancelling)
                retireCurrentRunTasks()
                throw e
            } finally {
                ending.set(true)
                events.cancel()
                legacyBatch?.cancel(round)
                // This scope contains only this run's producers. Wait for their cleanup before Idle.
                coroutineContext.cancelChildren()
            }
        }

        private fun retireCurrentRunTasks() {
            cancelAsyncJobsForRun(id)
            storeRef.get()?.retireRunTasks(id)
        }

        private fun closeInFlightBatchForCancellation() {
            synchronized(exchangesLock) {
                catalogBatch?.let { batch ->
                    exchanges.add(batch.closedExchange("User stopped the run. Tool execution may continue."))
                    catalogBatch = null
                }
                legacyBatch?.let { batch ->
                    val cancelled = batch.cancel(round)
                    if (cancelled is BatchUpdate.Cancelled) {
                        // Legacy batch is closed cleanly
                    }
                }
            }
        }

        private fun snapshotCommittedExchanges(): List<ToolExchange> =
            synchronized(exchangesLock) { exchanges.toList() }

        private suspend fun consume(scope: CoroutineScope): AgentOutcome {
            startModel(scope, isRetry = false)
            while (true) {
                scope.ensureActive()
                val delivery = events.receiveCatching().getOrNull()
                if (delivery == null || ending.get()) {
                    closeInFlightBatchForCancellation()
                    return AgentOutcome.UserCancelled(round, snapshotCommittedExchanges())
                }
                when (delivery) {
                    is Delivery.Model -> {
                        val event = delivery.event
                        if (hasActiveBatch() || event.round != round || waitingToRetry) continue
                        when (event) {
                            is ModelEvent.TextDelta -> {
                                if (event.text.isNotEmpty()) receivedOutput = true
                                val previous = state.value
                                state.value = previous.copy(preview = previous.preview + event.text)
                            }
                            is ModelEvent.ReasoningDelta -> {
                                if (event.text.isNotEmpty()) {
                                    receivedOutput = true
                                    reasoningBuffer.append(event.text)
                                }
                            }
                            is ModelEvent.Cancelled -> {
                                return AgentOutcome.ModelCancelled(round, snapshotCommittedExchanges())
                            }
                            is ModelEvent.Failed -> {
                                handleModelFailure(scope, event)?.let { return it }
                            }
                            is ModelEvent.Finished -> acceptOutput(scope, event)?.let { return it }
                        }
                    }
                    is Delivery.RetryTimer -> {
                        if (!waitingToRetry || delivery.round != round || delivery.attempt != roundRetryCount) continue
                        waitingToRetry = false
                        startModel(scope, isRetry = true)
                    }
                    is Delivery.Incomplete -> if (delivery.round == round && !waitingToRetry) {
                        val cause = IllegalStateException("Stream ended without a matching terminal event")
                        saveRetryPoint()
                        return AgentOutcome.Failed(round, cause, snapshotCommittedExchanges(), canRetry = true)
                    }
                    is Delivery.Tool -> {
                        val current = legacyBatch ?: continue
                        val update = when (delivery) {
                            is Delivery.Result -> current.accept(delivery.source, delivery.event)
                            is Delivery.Error -> current.failed(delivery.source, delivery.cause)
                        }
                        val callId = delivery.source.call.callId
                        when (update) {
                            is BatchUpdate.Rejected, is BatchUpdate.Cancelled -> continue
                            BatchUpdate.Yielding -> legacyYielding.add(callId)
                            BatchUpdate.Pending -> legacyYielding.remove(callId)
                            is BatchUpdate.Ready -> {
                                synchronized(exchangesLock) { exchanges.add(update.exchange) }
                                legacyBatch = null
                                legacyYielding.clear()
                                round = AgentRound(id, round.roundId + 1)
                                startModel(scope, isRetry = false)
                                continue
                            }
                        }
                        publishLegacyTools(current)
                    }
                    is Delivery.CatalogToolDone -> {
                        val batch = catalogBatch ?: continue
                        if (delivery.round != batch.round) continue
                        batch.acceptForegroundResult(delivery.callId, delivery.result)
                        advanceCatalogBatch(scope)
                    }
                    Delivery.AsyncTaskChanged -> {
                        if (catalogBatch != null) {
                            advanceCatalogBatch(scope)
                        }
                    }
                    is Delivery.WakeUserInput -> {
                        val batch = catalogBatch ?: continue
                        if (state.value.phase != AgentPhase.Yielding) continue
                        batch.interruptWaitingControls(delivery.input)
                        advanceCatalogBatch(scope)
                    }
                }
            }
        }

        private fun hasActiveBatch(): Boolean = legacyBatch != null || catalogBatch != null

        private fun handleModelFailure(scope: CoroutineScope, event: ModelEvent.Failed): AgentOutcome? {
            val isTransient = event.retryable ||
                (event.cause is ModelProviderException && event.cause.kind.isTransient)
            if (isTransient && !receivedOutput && roundRetryCount < config.maxModelRetries) {
                val shift = roundRetryCount.coerceAtMost(20)
                val delayMs = minOf(config.retryMaxDelayMs, config.retryInitialDelayMs shl shift)
                roundRetryCount++
                waitingToRetry = true
                val attempt = roundRetryCount
                val targetRound = round
                scope.launch {
                    if (delayMs > 0L) delay(delayMs)
                    if (!ending.get()) {
                        events.send(Delivery.RetryTimer(targetRound, attempt))
                    }
                }
                return null
            }
            saveRetryPoint()
            return AgentOutcome.Failed(round, event.cause, snapshotCommittedExchanges(), canRetry = true)
        }

        private fun saveRetryPoint() {
            val committed = snapshotCommittedExchanges()
            retryPointRef.set(
                RetryPoint(
                    input = input,
                    exchanges = committed,
                    toolRounds = toolRounds,
                    maxToolRounds = effectiveMaxToolRounds,
                ),
            )
        }

        private fun startModel(scope: CoroutineScope, isRetry: Boolean) {
            if (!isRetry) {
                roundRetryCount = 0
            }
            receivedOutput = false
            waitingToRetry = false
            reasoningBuffer.setLength(0)

            val descriptors: List<ToolDescriptor> = if (toolCatalog != null) {
                val store = storeRef.get()
                val visible = toolCatalog.visibleDefinitions()
                advertisedTools = visible.associateBy { it.name }
                val hasPendingOrReady = (store?.totalCount ?: 0) > 0
                val hasAsync = visible.any { it.executionMode == ToolExecutionMode.ASYNC } || hasPendingOrReady
                advertisedTaskControls = hasAsync
                toolCatalog.visibleDescriptors(hasPendingOrReadyTasks = hasPendingOrReady)
            } else {
                advertisedTools = emptyMap()
                advertisedTaskControls = false
                emptyList()
            }

            val request = ModelRequest(
                round = round,
                input = input,
                exchanges = snapshotCommittedExchanges(),
                tools = descriptors,
            )
            publishState(AgentPhase.WaitingModel)
            scope.launch {
                if (!ending.get()) collectModel(request, provider, events)
            }
        }

        private fun acceptOutput(scope: CoroutineScope, event: ModelEvent.Finished): AgentOutcome? {
            val output = event.output
            when (output.finishReason) {
                ModelFinishReason.Incomplete -> {
                    if (output.toolCalls.isNotEmpty() && isValidToolCalls(output.toolCalls)) {
                        val closed = output.toolCalls.map {
                            ToolResult(it.callId, "Model generation stopped before tool execution", isError = true)
                        }
                        synchronized(exchangesLock) {
                            exchanges.add(ToolExchange(round, output, closed))
                        }
                    }
                    saveRetryPoint()
                    return AgentOutcome.Failed(
                        round = round,
                        cause = IllegalStateException("Incomplete model output"),
                        exchanges = snapshotCommittedExchanges(),
                        canRetry = true,
                    )
                }
                ModelFinishReason.Stop -> {
                    if (output.toolCalls.isNotEmpty() || output.text.isBlank()) {
                        return failure("Invalid final answer")
                    }
                    retryPointRef.set(null)
                    val summary = output.reasoningSummary ?: reasoningBuffer.toString().takeIf { it.isNotEmpty() }
                    return AgentOutcome.Completed(round, output.text, snapshotCommittedExchanges(), summary)
                }
                ModelFinishReason.ToolCalls -> Unit
            }

            if (toolCatalog == null && tools == null) {
                return failure("No authorized tool executor")
            }
            if (output.toolCalls.isEmpty() || !isValidToolCalls(output.toolCalls)) {
                return failure("Invalid tool batch")
            }

            if (toolRounds >= effectiveMaxToolRounds) {
                val closed = output.toolCalls.map {
                    ToolResult(it.callId, "Agent tool round limit reached", isError = true)
                }
                synchronized(exchangesLock) {
                    exchanges.add(ToolExchange(round, output, closed))
                }
                return AgentOutcome.Failed(
                    round = round,
                    cause = IllegalStateException("Tool round limit reached"),
                    exchanges = snapshotCommittedExchanges(),
                    canRetry = false,
                )
            }

            toolRounds++

            if (toolCatalog != null) {
                startCatalogBatch(scope, output)
                return null
            }

            val executor = checkNotNull(tools)
            val current = try {
                ForegroundToolBatch(input.sessionId, event)
            } catch (_: IllegalArgumentException) {
                return failure("Invalid tool batch")
            }
            legacyBatch = current
            publishLegacyTools(current)
            for (request in current.requests) {
                scope.launch {
                    if (!ending.get()) collectTool(request, executor, events)
                }
            }
            return null
        }

        private fun isValidToolCalls(calls: List<ToolCall>): Boolean {
            val seen = mutableSetOf<String>()
            for (call in calls) {
                if (call.callId.isBlank() || call.name.isBlank()) return false
                if (!seen.add(call.callId)) return false
                val parsed = runCatching { Json.parseToJsonElement(call.argumentsJson) }.getOrNull()
                if (parsed !is JsonObject) return false
            }
            return true
        }

        private fun startCatalogBatch(scope: CoroutineScope, output: ModelOutput) {
            val batch = CatalogBatch(round, output)
            catalogBatch = batch
            publishCatalogBatch(batch, waitingForAsync = false)

            // Phase 1: Register async tasks and launch foreground tools before resolving task controls.
            for (call in output.toolCalls) {
                if (advertisedTaskControls && TaskControlTools.isReserved(call.name)) {
                    batch.markAsControl(call.callId)
                    continue
                }
                val def = advertisedTools[call.name]
                if (def == null) {
                    val fallback = tools
                    if (fallback != null) {
                        val request = ToolRequest(round, input.sessionId, call)
                        scope.launch {
                            val result = runFallbackTool(request, fallback)
                            if (!ending.get()) {
                                events.send(Delivery.CatalogToolDone(round, call.callId, result))
                            }
                        }
                    } else {
                        batch.acceptForegroundResult(
                            call.callId,
                            ToolResult(call.callId, "Unknown tool: ${call.name}", isError = true),
                        )
                    }
                    continue
                }

                when (def.executionMode) {
                    ToolExecutionMode.ASYNC -> launchAsyncTool(scope, batch, def, call)
                    ToolExecutionMode.FOREGROUND -> launchForegroundTool(scope, def, call)
                }
            }

            // Phase 2: Resolve task control calls (monitor/wait/yield) and advance if ready.
            advanceCatalogBatch(scope)
        }

        private fun launchForegroundTool(scope: CoroutineScope, def: LoopToolDefinition, call: ToolCall) {
            val targetRound = round
            scope.launch {
                val cancelled = AtomicBoolean(false)
                val cancelHandlers = mutableListOf<() -> Unit>()
                fun fireCancelHandlers() {
                    if (!cancelled.compareAndSet(false, true)) return
                    val copy = synchronized(cancelHandlers) {
                        val list = cancelHandlers.toList()
                        cancelHandlers.clear()
                        list
                    }
                    for (handler in copy) runCatching { handler() }
                }

                val toolContext = LoopToolContext(
                    round = targetRound,
                    sessionId = input.sessionId,
                    call = call,
                    taskId = null,
                    progressReporter = null,
                    cancelRegistrar = { handler ->
                        if (cancelled.get()) {
                            runCatching { handler() }
                        } else {
                            synchronized(cancelHandlers) { cancelHandlers.add(handler) }
                        }
                    },
                    cancelledCheck = { cancelled.get() || ending.get() },
                )

                val timeoutMs = effectiveTimeoutMs(def)
                val result = try {
                    if (timeoutMs != null && timeoutMs > 0L) {
                        withTimeoutOrNull(timeoutMs) { def.execute(toolContext) }
                            ?: run {
                                fireCancelHandlers()
                                ToolResult(call.callId, "Tool timed out. Cancellation requested.", isError = true)
                            }
                    } else {
                        def.execute(toolContext)
                    }
                } catch (e: CancellationException) {
                    fireCancelHandlers()
                    throw e
                } catch (_: Exception) {
                    ToolResult(call.callId, "Tool execution failed", isError = true)
                }
                val normalized = result.copy(callId = call.callId)
                if (!ending.get()) {
                    events.send(Delivery.CatalogToolDone(targetRound, call.callId, normalized))
                }
            }
        }

        private fun launchAsyncTool(
            scope: CoroutineScope,
            batch: CatalogBatch,
            def: LoopToolDefinition,
            call: ToolCall,
        ) {
            val store = ensureTaskStore(input.sessionId)
            val request = ToolRequest(round, input.sessionId, call)
            val handle = store.register(request)
            if (handle == null) {
                batch.acceptForegroundResult(
                    call.callId,
                    ToolResult(call.callId, "Unable to register async task", isError = true),
                )
                return
            }

            // Immediate ack into current batch
            val ackJson = buildJsonObject {
                put("status", "started")
                put("task_id", handle.taskId)
                put("tool", call.name)
            }.toString()
            batch.acceptForegroundResult(call.callId, ToolResult(call.callId, ackJson))

            val activeJob = ActiveAsyncJob(taskId = handle.taskId, runId = round.runId)
            asyncJobsByRun.computeIfAbsent(round.runId) { mutableListOf() }.let { list ->
                synchronized(list) { list.add(activeJob) }
            }

            val inheritedContext = scope.coroutineContext.minusKey(Job)
            val targetRound = round
            val timeoutMs = effectiveTimeoutMs(def)

            activeJob.job = backgroundScope.launch(inheritedContext) {
                try {
                    if (activeJob.cancelled.get()) {
                        completeAsync(store, handle, ToolResult(call.callId, "Cancelled before execution", isError = true))
                        return@launch
                    }
                    store.markRunning(handle)
                    val toolContext = LoopToolContext(
                        round = targetRound,
                        sessionId = input.sessionId,
                        call = call,
                        taskId = handle.taskId,
                        progressReporter = { json ->
                            if (activeJob.cancelled.get()) false else store.updateProgress(handle, json)
                        },
                        cancelRegistrar = { handler ->
                            if (activeJob.cancelled.get()) {
                                runCatching { handler() }
                            } else {
                                synchronized(activeJob.cancelHandlers) { activeJob.cancelHandlers.add(handler) }
                            }
                        },
                        cancelledCheck = { activeJob.cancelled.get() },
                    )
                    val result = try {
                        if (timeoutMs != null && timeoutMs > 0L) {
                            withTimeoutOrNull(timeoutMs) { def.execute(toolContext) }
                                ?: run {
                                    activeJob.cancelNow()
                                    ToolResult(call.callId, "Tool timed out. Cancellation requested.", isError = true)
                                }
                        } else {
                            def.execute(toolContext)
                        }
                    } catch (_: CancellationException) {
                        activeJob.cancelNow()
                        ToolResult(call.callId, "Tool cancelled", isError = true)
                    } catch (_: Exception) {
                        ToolResult(call.callId, "Tool execution failed", isError = true)
                    }
                    withContext(NonCancellable) {
                        completeAsync(store, handle, result.copy(callId = call.callId))
                    }
                } finally {
                    asyncJobsByRun[targetRound.runId]?.let { list ->
                        synchronized(list) { list.remove(activeJob) }
                    }
                }
            }
        }

        private fun completeAsync(store: RunTaskResultStore, handle: TaskHandle, result: ToolResult) {
            store.complete(handle, ToolEvent.Finished(handle.round, result))
            active.get()?.notifyAsyncTaskChanged()
            publishIdleSnapshot()
        }

        private fun effectiveTimeoutMs(def: LoopToolDefinition): Long? {
            config.toolTimeoutOverrideMs?.let { return it.takeIf { ms -> ms > 0L } }
            if (def.managesTimeout) return null
            val defaultMs = when (def.executionMode) {
                ToolExecutionMode.FOREGROUND -> config.defaultForegroundToolTimeoutMs
                ToolExecutionMode.ASYNC -> config.defaultAsyncToolTimeoutMs
            }
            return defaultMs.takeIf { it > 0L }
        }

        private suspend fun runFallbackTool(request: ToolRequest, executor: AuthorizedToolExecutor): ToolResult {
            var finished: ToolResult? = null
            try {
                executor.execute(request).firstOrNull { event ->
                    if (event.round == request.round && event.callId == request.call.callId && event is ToolEvent.Finished) {
                        finished = event.result
                        true
                    } else {
                        false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return ToolResult(request.call.callId, "Tool execution failed", isError = true)
            }
            return finished ?: ToolResult(request.call.callId, "Tool ended without result", isError = true)
        }

        private fun advanceCatalogBatch(scope: CoroutineScope) {
            val batch = catalogBatch ?: return
            var waitingForAsync = false
            for (call in batch.output.toolCalls) {
                if (batch.hasResult(call.callId) || !batch.isControl(call.callId)) continue
                val resolved = resolveTaskControl(call)
                if (resolved != null) {
                    batch.acceptControlResult(call.callId, resolved)
                } else {
                    waitingForAsync = true
                }
            }
            if (batch.isComplete()) {
                val exchange = batch.toExchange()
                synchronized(exchangesLock) { exchanges.add(exchange) }
                catalogBatch = null
                round = AgentRound(id, round.roundId + 1)
                startModel(scope, isRetry = false)
            } else {
                publishCatalogBatch(batch, waitingForAsync)
            }
        }

        private fun resolveTaskControl(call: ToolCall): ToolResult? {
            val args = runCatching { Json.parseToJsonElement(call.argumentsJson) }.getOrNull() as? JsonObject
                ?: return controlError(call.callId, "invalid_arguments")
            val store = storeRef.get()

            if (call.name == TaskControlTools.YIELD) {
                if (args.isNotEmpty()) return controlError(call.callId, "invalid_arguments")
                if (store == null) return controlOk(call.callId, "no_pending_tasks")
                return when (val claim = store.yield()) {
                    is TaskClaim.Ready -> formatCollectedTaskResult(call.callId, claim.results)
                    is TaskClaim.Pending -> null
                    TaskClaim.NoPendingTasks -> controlOk(call.callId, "no_pending_tasks")
                    TaskClaim.Cancelled -> controlError(call.callId, "cancelled")
                    TaskClaim.UnknownTask -> controlError(call.callId, "unknown_task")
                }
            }

            if (args.size != 1) return controlError(call.callId, "invalid_arguments")
            val idElem = args["id"] as? JsonPrimitive
            if (idElem == null || !idElem.isString || idElem.content.isBlank()) {
                return controlError(call.callId, "invalid_arguments")
            }
            val handleId = idElem.content

            if (call.name == TaskControlTools.MONITOR) {
                val json = store?.monitorJson(handleId)
                    ?: return unknownTaskError(call.callId, handleId)
                return ToolResult(call.callId, json, isError = false)
            }

            if (call.name == TaskControlTools.WAIT) {
                if (store == null) return unknownTaskError(call.callId, handleId)
                return when (val claim = store.wait(handleId)) {
                    is TaskClaim.Ready -> formatCollectedTaskResult(call.callId, claim.results)
                    is TaskClaim.Pending -> null
                    TaskClaim.UnknownTask, TaskClaim.Cancelled, TaskClaim.NoPendingTasks ->
                        unknownTaskError(call.callId, handleId)
                }
            }

            return controlError(call.callId, "unknown_control")
        }

        private fun publishLegacyTools(current: ForegroundToolBatch) {
            val phase = if (legacyYielding.isEmpty()) AgentPhase.WaitingTools else AgentPhase.Yielding
            publishState(phase, pendingTools = current.pendingCount)
        }

        private fun publishCatalogBatch(batch: CatalogBatch, waitingForAsync: Boolean) {
            val phase = if (waitingForAsync) AgentPhase.Yielding else AgentPhase.WaitingTools
            publishState(phase, pendingTools = batch.pendingCount())
        }

        private fun publishState(phase: AgentPhase, pendingTools: Int = 0) {
            val store = storeRef.get()
            state.value = AgentSnapshot(
                phase = phase,
                round = round,
                pendingTools = pendingTools,
                activeAsyncTasks = store?.activeCount ?: 0,
                readyAsyncTasks = store?.readyCount ?: 0,
            )
        }

        private fun failure(message: String) =
            AgentOutcome.Failed(round, IllegalStateException(message), snapshotCommittedExchanges())
    }

    private class CatalogBatch(
        val round: AgentRound,
        val output: ModelOutput,
    ) {
        private val results = LinkedHashMap<String, ToolResult>()
        private val controlIds = LinkedHashSet<String>()
        private var wakeInput: AgentInput? = null

        fun markAsControl(callId: String) {
            controlIds.add(callId)
        }

        fun isControl(callId: String): Boolean = callId in controlIds
        fun hasResult(callId: String): Boolean = callId in results

        fun acceptForegroundResult(callId: String, result: ToolResult) {
            if (callId !in results) {
                results[callId] = result
            }
        }

        fun acceptControlResult(callId: String, result: ToolResult) {
            if (callId !in results) {
                results[callId] = result
            }
        }

        fun interruptWaitingControls(input: AgentInput) {
            for (call in output.toolCalls) {
                if (call.callId in controlIds && call.callId !in results) {
                    results[call.callId] = controlOk(call.callId, "user_input")
                }
            }
            wakeInput = input
        }

        fun pendingCount(): Int = output.toolCalls.size - results.size
        fun isComplete(): Boolean = results.size == output.toolCalls.size

        fun toExchange(): ToolExchange = ToolExchange(
            round = round,
            output = output,
            results = output.toolCalls.map { results.getValue(it.callId) },
            wakeInput = wakeInput,
        )

        fun closedExchange(reason: String): ToolExchange = ToolExchange(
            round = round,
            output = output,
            results = output.toolCalls.map {
                results[it.callId] ?: ToolResult(it.callId, reason, isError = true)
            },
            wakeInput = wakeInput,
        )
    }

    private companion object {
        val nextRunId = AtomicLong()

        fun bumpRunIdAbove(minRunId: Long) {
            while (true) {
                val current = nextRunId.get()
                if (current >= minRunId) return
                if (nextRunId.compareAndSet(current, minRunId)) return
            }
        }

        fun controlOk(callId: String, status: String) = ToolResult(
            callId = callId,
            text = buildJsonObject { put("status", status) }.toString(),
            isError = false,
        )

        fun controlError(callId: String, status: String) = ToolResult(
            callId = callId,
            text = buildJsonObject { put("status", status) }.toString(),
            isError = true,
        )

        fun unknownTaskError(callId: String, taskId: String) = ToolResult(
            callId = callId,
            text = buildJsonObject {
                put("status", "unknown_task")
                put("task_id", taskId)
            }.toString(),
            isError = true,
        )

        fun formatCollectedTaskResult(callId: String, collected: List<CollectedTask>): ToolResult {
            val sb = StringBuilder()
            val attachments = mutableListOf<Attachment.Image>()
            var allErrors = true
            collected.forEachIndexed { index, item ->
                val status = when {
                    item.isInterrupted -> "interrupted"
                    item.result.isError -> "failed"
                    else -> "completed"
                }
                val header = buildJsonObject {
                    put("status", status)
                    put("task_id", item.handle.taskId)
                    put("tool", item.handle.toolName)
                    put("call_id", item.handle.callId)
                    if (collected.size > 1) {
                        put("content_count", 1 + item.result.attachments.size)
                    }
                    if (item.result.attachments.isNotEmpty() || collected.size > 1) {
                        put("attachment_count", item.result.attachments.size)
                    }
                }.toString()
                if (index > 0) sb.append('\n')
                sb.append(header).append('\n').append(item.result.text)
                attachments.addAll(item.result.attachments)
                allErrors = allErrors && item.result.isError
            }
            return ToolResult(
                callId = callId,
                text = sb.toString(),
                isError = allErrors,
                attachments = attachments,
            )
        }
    }
}

/** Keep the original request with every tool callback so a result cannot fill a sibling's slot. */
private sealed interface Delivery {
    data class Model(val event: ModelEvent) : Delivery
    data class RetryTimer(val round: AgentRound, val attempt: Int) : Delivery
    data class Incomplete(val round: AgentRound) : Delivery
    sealed interface Tool : Delivery {
        val source: ToolRequest
    }
    data class Result(override val source: ToolRequest, val event: ToolEvent) : Tool
    data class Error(override val source: ToolRequest, val cause: Exception) : Tool
    data class CatalogToolDone(val round: AgentRound, val callId: String, val result: ToolResult) : Delivery
    data object AsyncTaskChanged : Delivery
    data class WakeUserInput(val input: AgentInput) : Delivery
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
                    is ModelEvent.TextDelta, is ModelEvent.ReasoningDelta -> events.send(Delivery.Model(event))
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
            terminal = if (e is CancellationException) {
                ModelEvent.Cancelled(round)
            } else {
                val retryable = e is ModelProviderException && e.kind.isTransient
                ModelEvent.Failed(round, e, retryable = retryable)
            }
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
