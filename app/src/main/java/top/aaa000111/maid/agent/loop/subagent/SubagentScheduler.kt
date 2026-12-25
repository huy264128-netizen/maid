package top.aaa000111.maid.agent.loop.subagent

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.LoopToolContext
import top.aaa000111.maid.agent.loop.core.LoopToolDefinition
import top.aaa000111.maid.agent.loop.core.ToolExecutionMode
import top.aaa000111.maid.agent.loop.core.ToolResult
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Self-similar subagent scheduler for Maid's main AI.
 *
 * Exposes `subagent_run` ([ToolExecutionMode.ASYNC]) and `subagent_cancel` ([ToolExecutionMode.FOREGROUND])
 * when `depth < config.maxDepth`. Parent collects results via the loop's built-in `monitor`, `wait`, and `yield`.
 *
 * Enforces recursion depth limit, concurrency queueing, per-run request quota, monotonic execution timeout,
 * result size truncation, parent cancellation cascading, guaranteed `runtime.close()`, and Compose UI state.
 */
class SubagentScheduler(
    val depth: Int = 0,
    val config: SubagentConfig = SubagentConfig(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val runtimeFactory: (SubagentSpawnSpec) -> SubagentRuntime,
) {
    init {
        require(depth >= 0) { "depth must be >= 0" }
    }

    private class ManagedJob(
        val spec: SubagentSpawnSpec,
        @Volatile var ui: SubagentUiState,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var executionJob: Job? = null,
        @Volatile var runtime: SubagentRuntime? = null,
    ) {
        fun requestCancel() {
            if (!cancelled.compareAndSet(false, true)) return
            runCatching { runtime?.cancel() }
            executionJob?.cancel()
        }
    }

    private val lock = Any()
    private val semaphore = Semaphore(config.maxConcurrent)
    private val activeJobs = LinkedHashMap<String, ManagedJob>()
    private val recentHistory = ArrayDeque<SubagentUiState>()
    private val requestsByRun = HashMap<Long, Int>()

    private val uiFlow = MutableStateFlow<List<SubagentUiState>>(emptyList())
    val subagents: StateFlow<List<SubagentUiState>> = uiFlow.asStateFlow()

    fun createTools(): List<LoopToolDefinition> = listOf(
        LoopToolDefinition(
            descriptor = SUBAGENT_RUN_DESCRIPTOR,
            executionMode = ToolExecutionMode.ASYNC,
            isVisible = { depth < config.maxDepth },
            managesTimeout = true,
            execute = { context -> handleSpawn(context) },
        ),
        LoopToolDefinition(
            descriptor = SUBAGENT_CANCEL_DESCRIPTOR,
            executionMode = ToolExecutionMode.FOREGROUND,
            isVisible = { depth < config.maxDepth },
            managesTimeout = false,
            execute = { context -> handleCancel(context) },
        ),
    )

    /** Cancel a single active/queued subagent by task ID (callable from UI Stop button or `subagent_cancel`). */
    fun cancelTask(taskId: String, expectedRunId: Long? = null): Boolean {
        val target = synchronized(lock) {
            val job = activeJobs[taskId] ?: return false
            if (expectedRunId != null && job.spec.parentRunId != expectedRunId) return false
            job
        }
        target.requestCancel()
        return true
    }

    /** Cancel all active/queued subagents spawned by a specific parent run. */
    fun cancelRun(parentRunId: Long) {
        val targets = synchronized(lock) {
            activeJobs.values.filter { it.spec.parentRunId == parentRunId }.toList()
        }
        targets.forEach { it.requestCancel() }
    }

    /** Cancel all active/queued subagents managed by this scheduler (e.g. when closing a session). */
    fun cancelAll() {
        val targets = synchronized(lock) { activeJobs.values.toList() }
        targets.forEach { it.requestCancel() }
    }

    private suspend fun handleSpawn(context: LoopToolContext): ToolResult {
        val taskId = context.taskId ?: context.call.callId
        val childDepth = depth + 1

        if (depth >= config.maxDepth) {
            return subagentResult(context.call.callId, taskId, "depth_limit_reached", childDepth)
        }

        val parsed = parseSpawnArgs(context.call.argumentsJson)
            ?: return subagentResult(context.call.callId, taskId, "invalid_arguments", childDepth)

        val quotaAllowed = synchronized(lock) {
            val used = requestsByRun[context.round.runId] ?: 0
            if (used >= config.maxRequestsPerRun || taskId in activeJobs) {
                false
            } else {
                requestsByRun[context.round.runId] = used + 1
                true
            }
        }
        if (!quotaAllowed) {
            return subagentResult(context.call.callId, taskId, "limit_reached", childDepth)
        }

        val spec = SubagentSpawnSpec(
            taskId = taskId,
            parentSessionId = context.sessionId,
            parentRunId = context.round.runId,
            depth = childDepth,
            task = parsed.task,
            title = parsed.title,
            maxToolRounds = parsed.maxRounds,
        )
        val managed = ManagedJob(
            spec = spec,
            ui = SubagentUiState(
                taskId = taskId,
                parentRunId = context.round.runId,
                depth = childDepth,
                title = parsed.title,
                task = parsed.task,
                status = SubagentStatus.QUEUED,
            ),
        )

        synchronized(lock) {
            activeJobs[taskId] = managed
            publishUiLocked()
        }
        reportProgress(context, managed.ui)

        context.onCancel { managed.requestCancel() }
        if (context.isCancelled() || managed.cancelled.get()) {
            return finishJob(managed, context, SubagentStatus.CANCELLED, errorMessage = "Cancelled before start")
        }

        val deadline = timeSource.markNow()
        val timeoutDuration = config.executionTimeoutMs.milliseconds

        var acquired = false
        return try {
            val remainingBeforeQueue = timeoutDuration - deadline.elapsedNow()
            if (!remainingBeforeQueue.isPositive()) {
                return finishJob(managed, context, SubagentStatus.TIMEOUT, errorMessage = "Timed out while queued")
            }

            // Track current coroutine job so cancelTask() can interrupt semaphore acquisition immediately.
            val acquiredInTime = coroutineScope {
                val job = coroutineContext[Job]
                managed.executionJob = job
                if (managed.cancelled.get() || context.isCancelled()) {
                    return@coroutineScope false
                }
                withTimeoutOrNull(remainingBeforeQueue) {
                    semaphore.acquire()
                    true
                } ?: false
            }

            if (managed.cancelled.get() || context.isCancelled()) {
                if (acquiredInTime) semaphore.release()
                return finishJob(managed, context, SubagentStatus.CANCELLED, errorMessage = "Subagent cancelled")
            }
            if (!acquiredInTime) {
                return finishJob(managed, context, SubagentStatus.TIMEOUT, errorMessage = "Timed out while queued")
            }
            acquired = true

            val remainingForExec = timeoutDuration - deadline.elapsedNow()
            if (!remainingForExec.isPositive()) {
                return finishJob(managed, context, SubagentStatus.TIMEOUT, errorMessage = "Subagent timed out")
            }

            val runtime = try {
                runtimeFactory(spec)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return finishJob(
                    managed,
                    context,
                    SubagentStatus.FAILED,
                    errorMessage = e.message ?: e::class.simpleName,
                )
            }
            managed.runtime = runtime

            try {
                updateActiveUi(managed) {
                    it.copy(status = SubagentStatus.RUNNING, startedAtMillis = clockMillis())
                }
                reportProgress(context, managed.ui)

                if (managed.cancelled.get() || context.isCancelled()) {
                    runtime.cancel()
                    return finishJob(managed, context, SubagentStatus.CANCELLED, errorMessage = "Subagent cancelled")
                }

                val outcome = coroutineScope {
                    managed.executionJob = coroutineContext[Job]
                    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                        runtime.snapshot.collect { snap ->
                            updateActiveUi(managed) { current ->
                                if (!current.isActive) current else current.copy(
                                    currentRound = snap.round?.roundId?.toInt() ?: current.currentRound,
                                    pendingTools = snap.pendingTools,
                                    outputPreview = snap.preview.takeLast(512),
                                )
                            }
                            reportProgress(context, managed.ui)
                        }
                    }
                    try {
                        withTimeoutOrNull(remainingForExec) {
                            runtime.execute(spec.task)
                        }
                    } finally {
                        observer.cancel()
                    }
                }

                if (managed.cancelled.get() || context.isCancelled()) {
                    return finishJob(managed, context, SubagentStatus.CANCELLED, errorMessage = "Subagent cancelled")
                }

                if (outcome == null) {
                    runtime.cancel()
                    return finishJob(managed, context, SubagentStatus.TIMEOUT, errorMessage = "Subagent timed out")
                }

                return when (outcome) {
                    is AgentOutcome.Completed -> {
                        val rawText = outcome.text
                        val truncated = rawText.length > config.maxResultChars
                        val bounded = if (truncated) rawText.substring(0, config.maxResultChars) else rawText
                        val finalStatus = if (truncated) SubagentStatus.PARTIAL else SubagentStatus.COMPLETED
                        finishJob(managed, context, finalStatus, resultText = bounded)
                    }
                    is AgentOutcome.UserCancelled, is AgentOutcome.ModelCancelled -> {
                        finishJob(managed, context, SubagentStatus.CANCELLED, errorMessage = "Subagent cancelled")
                    }
                    is AgentOutcome.Failed -> {
                        finishJob(
                            managed,
                            context,
                            SubagentStatus.FAILED,
                            errorMessage = outcome.cause.message ?: outcome.cause::class.simpleName,
                        )
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    runCatching { runtime.close() }
                    managed.runtime = null
                }
            }
        } catch (_: CancellationException) {
            withContext(NonCancellable) {
                managed.requestCancel()
                finishJob(managed, context, SubagentStatus.CANCELLED, errorMessage = "Subagent cancelled")
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                finishJob(
                    managed,
                    context,
                    SubagentStatus.FAILED,
                    errorMessage = e.message ?: e::class.simpleName,
                )
            }
        } finally {
            managed.executionJob = null
            if (acquired) {
                semaphore.release()
            }
        }
    }

    private fun handleCancel(context: LoopToolContext): ToolResult {
        val raw = context.call.argumentsJson
        val args = if (raw.length <= 256) {
            runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        } else {
            null
        }
        val idElem = args?.get("id") as? JsonPrimitive
        val id = idElem?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() && it.length <= 64 }
        val stopped = args != null && args.size == 1 && id != null &&
            !context.isCancelled() && cancelTask(id, expectedRunId = context.round.runId)
        return ToolResult(
            callId = context.call.callId,
            text = if (stopped) "Subtask stopped" else "No such active subtask",
            isError = !stopped,
        )
    }

    private fun finishJob(
        managed: ManagedJob,
        context: LoopToolContext,
        status: SubagentStatus,
        resultText: String? = null,
        errorMessage: String? = null,
    ): ToolResult {
        val finalUi = managed.ui.copy(
            status = status,
            pendingTools = 0,
            resultText = resultText,
            errorMessage = errorMessage,
            finishedAtMillis = clockMillis(),
        )
        synchronized(lock) {
            managed.ui = finalUi
            if (activeJobs.remove(managed.spec.taskId) != null && config.maxRecentHistory > 0) {
                recentHistory.addFirst(finalUi)
                while (recentHistory.size > config.maxRecentHistory) {
                    recentHistory.removeLast()
                }
            }
            publishUiLocked()
        }
        reportProgress(context, finalUi)
        return subagentResult(
            callId = context.call.callId,
            taskId = managed.spec.taskId,
            status = status.name.lowercase(),
            depth = managed.spec.depth,
            text = resultText,
        )
    }

    private fun updateActiveUi(managed: ManagedJob, transform: (SubagentUiState) -> SubagentUiState) {
        synchronized(lock) {
            if (managed.spec.taskId !in activeJobs) return
            val updated = transform(managed.ui)
            if (updated == managed.ui) return
            managed.ui = updated
            publishUiLocked()
        }
    }

    private fun publishUiLocked() {
        val list = ArrayList<SubagentUiState>(activeJobs.size + recentHistory.size)
        list.addAll(activeJobs.values.map { it.ui })
        list.addAll(recentHistory)
        uiFlow.value = list
    }

    private fun reportProgress(context: LoopToolContext, ui: SubagentUiState) {
        val json = buildJsonObject {
            put("phase", ui.status.name.lowercase())
            put("depth", ui.depth)
            put("round", ui.currentRound)
            put("pending_tools", ui.pendingTools)
            put("output_chars", ui.resultText?.length ?: ui.outputPreview.length)
        }.toString()
        context.reportProgress(json)
    }

    private data class SpawnArgs(
        val task: String,
        val title: String,
        val maxRounds: Int,
    )

    private fun parseSpawnArgs(raw: String): SpawnArgs? {
        if (raw.length > config.maxPromptChars * 4 + 512) return null
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val allowedKeys = setOf("task", "title", "max_rounds")
        if (!allowedKeys.containsAll(obj.keys)) return null

        val taskElem = obj["task"] as? JsonPrimitive ?: return null
        if (!taskElem.isString) return null
        val task = taskElem.content
        if (task.isBlank() || task.length > config.maxPromptChars || containsHiddenControl(task)) return null

        val title = when (val titleElem = obj["title"]) {
            null -> task.trim().replace(Regex("\\s+"), " ").take(48)
            is JsonPrimitive -> {
                if (!titleElem.isString) return null
                val t = titleElem.content.trim()
                if (t.isEmpty() || t.length > 120 || containsHiddenControl(t)) return null
                t
            }
            else -> return null
        }

        val maxRounds = when (val roundsElem = obj["max_rounds"]) {
            null -> config.defaultMaxToolRounds
            is JsonPrimitive -> {
                if (roundsElem.isString) return null
                val n = roundsElem.intOrNull ?: return null
                if (n !in 1..config.maxToolRoundsCap) return null
                n
            }
            else -> return null
        }

        return SpawnArgs(task = task, title = title, maxRounds = maxRounds)
    }

    companion object {
        const val TOOL_SUBAGENT_RUN = "subagent_run"
        const val TOOL_SUBAGENT_CANCEL = "subagent_cancel"

        val SUBAGENT_RUN_DESCRIPTOR = ToolDescriptor(
            name = TOOL_SUBAGENT_RUN,
            description = "Spawn an autonomous subagent with the same capabilities and tools as the main AI " +
                "to handle a self-contained subtask in parallel. Provide clear task instructions. " +
                "Collect the result with wait or yield before finishing.",
            requiredParameters = listOf(
                ToolParameterDescriptor("task", "Self-contained instructions for the subagent", ToolParameterType.String),
            ),
            optionalParameters = listOf(
                ToolParameterDescriptor("title", "Short human-readable label for the subtask", ToolParameterType.String),
                ToolParameterDescriptor("max_rounds", "Optional tool round limit for the subagent", ToolParameterType.Integer),
            ),
        )

        val SUBAGENT_CANCEL_DESCRIPTOR = ToolDescriptor(
            name = TOOL_SUBAGENT_CANCEL,
            description = "Stop an active or queued subagent_run spawned in this run using its task_id. " +
                "Does not collect its result.",
            requiredParameters = listOf(
                ToolParameterDescriptor("id", "Task handle returned in task_id", ToolParameterType.String),
            ),
            optionalParameters = emptyList(),
        )

        private val HIDDEN_CONTROL = Regex("[\\x00-\\x08\\x0B-\\x1F\\x7F-\\x9F\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")

        private fun containsHiddenControl(text: String): Boolean = HIDDEN_CONTROL.containsMatchIn(text)

        private fun subagentResult(
            callId: String,
            taskId: String,
            status: String,
            depth: Int,
            text: String? = null,
        ): ToolResult {
            val isSuccess = status == "completed" || status == "partial"
            val json = buildJsonObject {
                put("task_id", taskId)
                put("status", status)
                put("depth", depth)
                if (isSuccess && !text.isNullOrEmpty()) {
                    put("text", text)
                }
            }.toString()
            return ToolResult(callId = callId, text = json, isError = !isSuccess)
        }
    }
}
