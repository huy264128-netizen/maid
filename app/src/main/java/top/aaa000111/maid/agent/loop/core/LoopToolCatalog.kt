package top.aaa000111.maid.agent.loop.core

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType

enum class ToolExecutionMode {
    FOREGROUND,
    ASYNC,
}

/** Built-in task control tool names dispatched directly by [AgentLoop]. */
object TaskControlTools {
    const val MONITOR = "monitor"
    const val WAIT = "wait"
    const val YIELD = "yield"

    private val reservedNames = setOf(MONITOR, WAIT, YIELD)

    fun isReserved(name: String): Boolean = name in reservedNames

    private val idParam = ToolParameterDescriptor(
        name = "id",
        description = "Task handle returned in task_id",
        type = ToolParameterType.String,
    )

    val yieldDescriptor = ToolDescriptor(
        name = YIELD,
        description = "Collect all ready async results in completion order. Each task's metadata precedes its output. " +
            "Wait only if tasks are running and none are ready. User input can interrupt the wait.",
        requiredParameters = emptyList(),
        optionalParameters = emptyList(),
    )

    val waitDescriptor = ToolDescriptor(
        name = WAIT,
        description = "Wait for the async task with the specified handle and collect its result. " +
            "Returns immediately for a completed or unknown task. User input can interrupt the wait.",
        requiredParameters = listOf(idParam),
        optionalParameters = emptyList(),
    )

    val monitorDescriptor = ToolDescriptor(
        name = MONITOR,
        description = "Check an async task's status and latest reported progress now, without waiting or collecting its result. " +
            "Prefer wait or yield when you only need the final result.",
        requiredParameters = listOf(idParam),
        optionalParameters = emptyList(),
    )

    val allDescriptors: List<ToolDescriptor> = listOf(yieldDescriptor, waitDescriptor, monitorDescriptor)
}

/**
 * Per-invocation execution context passed to a [LoopToolDefinition].
 * Progress reporting is available only for [ToolExecutionMode.ASYNC] tools.
 */
class LoopToolContext(
    val round: AgentRound,
    val sessionId: String,
    val call: ToolCall,
    val taskId: String? = null,
    private val progressReporter: ((String) -> Boolean)? = null,
    private val cancelRegistrar: ((() -> Unit) -> Unit)? = null,
    private val cancelledCheck: () -> Boolean = { false },
) {
    /**
     * Publish a bounded UTF-8 JSON object (<= 8 KiB) describing current progress.
     * Replaces the previous snapshot; does not complete the task or wake wait/yield.
     */
    fun reportProgress(json: String): Boolean = progressReporter?.invoke(json) ?: false

    /** Register a lightweight cleanup callback invoked if this call times out or is cancelled. */
    fun onCancel(handler: () -> Unit) {
        cancelRegistrar?.invoke(handler)
    }

    fun isCancelled(): Boolean = cancelledCheck()
}

data class LoopToolDefinition(
    val descriptor: ToolDescriptor,
    val executionMode: ToolExecutionMode = ToolExecutionMode.FOREGROUND,
    val isVisible: () -> Boolean = { true },
    val managesTimeout: Boolean = false,
    val execute: suspend (LoopToolContext) -> ToolResult,
) {
    val name: String get() = descriptor.name
}

/**
 * Validated, immutable tool catalog for an [AgentLoop].
 * Rejects empty, duplicate, or reserved task-control names (`monitor`, `wait`, `yield`).
 */
class LoopToolCatalog(tools: Collection<LoopToolDefinition> = emptyList()) {
    val definitions: List<LoopToolDefinition>
    private val byName: Map<String, LoopToolDefinition>

    init {
        val list = tools.toList()
        val map = LinkedHashMap<String, LoopToolDefinition>(list.size)
        for (tool in list) {
            val name = tool.name
            require(name.isNotBlank()) { "Tool name must not be blank" }
            require(!TaskControlTools.isReserved(name)) {
                "Tool name '$name' is reserved for agent task control"
            }
            require(map.put(name, tool) == null) {
                "Duplicate tool name in catalog: $name"
            }
        }
        definitions = list
        byName = map
    }

    fun find(name: String): LoopToolDefinition? = byName[name]

    fun visibleDefinitions(): List<LoopToolDefinition> = definitions.filter { it.isVisible() }

    /**
     * Build the tool descriptors advertised for a model round.
     * Async tools automatically receive the handle/control usage hint, and `yield`/`wait`/`monitor`
     * are appended whenever any visible async tool exists or [hasPendingOrReadyTasks] is true.
     */
    fun visibleDescriptors(hasPendingOrReadyTasks: Boolean = false): List<ToolDescriptor> {
        val visible = visibleDefinitions()
        var hasAsync = hasPendingOrReadyTasks
        val result = ArrayList<ToolDescriptor>(visible.size + 3)
        for (tool in visible) {
            if (tool.executionMode == ToolExecutionMode.ASYNC) {
                hasAsync = true
                result.add(
                    tool.descriptor.copy(
                        description = tool.descriptor.description + ASYNC_HINT_SUFFIX,
                    ),
                )
            } else {
                result.add(tool.descriptor)
            }
        }
        if (hasAsync) {
            result.addAll(TaskControlTools.allDescriptors)
        }
        return result
    }

    fun hasVisibleAsyncTools(): Boolean =
        definitions.any { it.executionMode == ToolExecutionMode.ASYNC && it.isVisible() }

    operator fun plus(other: LoopToolCatalog): LoopToolCatalog =
        LoopToolCatalog(definitions + other.definitions)

    fun withTools(extra: Collection<LoopToolDefinition>): LoopToolCatalog =
        LoopToolCatalog(definitions + extra)

    companion object {
        val EMPTY = LoopToolCatalog()

        private const val ASYNC_HINT_SUFFIX =
            "\nReturns task_id. Use monitor to inspect progress without collecting, " +
                "wait to collect this result, or yield to collect all ready results. " +
                "Collection retires the handle."
    }
}
