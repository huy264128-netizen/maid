package top.aaa000111.maid.agent.loop.tools

import ai.koog.agents.core.tools.DirectToolCallsEnabler
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.InternalAgentToolsApi
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.reflect.tools
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.aaa000111.maid.agent.DirectImageReadToolSet
import top.aaa000111.maid.agent.loop.core.LoopToolCatalog
import top.aaa000111.maid.agent.loop.core.LoopToolContext
import top.aaa000111.maid.agent.loop.core.LoopToolDefinition
import top.aaa000111.maid.agent.loop.core.ToolExecutionMode
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.learning.recordToolExecution
import java.lang.reflect.InvocationTargetException

/** Optional lifecycle hooks so Compose UI tool cards and telemetry stay synchronized with loop tool calls. */
interface ToolLifecycleListener {
    suspend fun onToolStart(context: LoopToolContext, toolName: String, argsJson: String): String? = null
    suspend fun onToolEnd(context: LoopToolContext, toolName: String, statusItemId: String?, result: ToolResult) {}
    suspend fun onToolError(context: LoopToolContext, toolName: String, statusItemId: String?, error: Throwable) {}
}

/**
 * Bridges Koog [Tool] / [ToolRegistry] / [ToolSet] instances into [LoopToolDefinition] / [LoopToolCatalog].
 * - Preserves caller `CoroutineContext` (`ChatSessionContext`, `TaskExecutionContext`, etc.).
 * - Invokes [recordToolExecution] when `TaskExecutionContext` is active.
 * - Detects [DirectImageReadToolSet] pending images and attaches them directly to [ToolResult.attachments].
 */
object KoogToolBridge {
    @OptIn(InternalAgentToolsApi::class)
    private val directEnabler = object : DirectToolCallsEnabler {}

    private val json = Json { ignoreUnknownKeys = true }

    /** Convert a Koog [ToolDescriptor] into a standard JSON Schema [JsonObject]. */
    fun toJsonSchema(descriptor: ToolDescriptor): JsonObject {
        val properties = buildJsonObject {
            for (param in descriptor.requiredParameters) {
                put(param.name, parameterSchema(param))
            }
            for (param in descriptor.optionalParameters) {
                put(param.name, parameterSchema(param))
            }
        }
        return buildJsonObject {
            put("type", "object")
            put("properties", properties)
            if (descriptor.requiredParameters.isNotEmpty()) {
                put(
                    "required",
                    JsonArray(descriptor.requiredParameters.map { JsonPrimitive(it.name) }),
                )
            }
            put("additionalProperties", false)
        }
    }

    private fun parameterSchema(param: ToolParameterDescriptor): JsonObject {
        val base = typeSchema(param.type)
        if (param.description.isBlank()) return base
        return JsonObject(base + ("description" to JsonPrimitive(param.description)))
    }

    private fun typeSchema(type: ToolParameterType): JsonObject = when (type) {
        ToolParameterType.String -> buildJsonObject { put("type", "string") }
        ToolParameterType.Integer -> buildJsonObject { put("type", "integer") }
        ToolParameterType.Float -> buildJsonObject { put("type", "number") }
        ToolParameterType.Boolean -> buildJsonObject { put("type", "boolean") }
        is ToolParameterType.Enum -> buildJsonObject {
            put("type", "string")
            put("enum", JsonArray(type.entries.map { JsonPrimitive(it) }))
        }
        is ToolParameterType.List -> buildJsonObject {
            put("type", "array")
            put("items", typeSchema(type.itemsType))
        }
        is ToolParameterType.Object -> buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    for (prop in type.properties) {
                        put(prop.name, parameterSchema(prop))
                    }
                },
            )
            if (type.requiredProperties.isNotEmpty()) {
                put("required", JsonArray(type.requiredProperties.map { JsonPrimitive(it) }))
            }
            type.additionalPropertiesType?.let { additional ->
                put("additionalProperties", typeSchema(additional))
            }
        }
    }

    @OptIn(InternalAgentToolsApi::class)
    fun bridgeTool(
        tool: Tool<*, *>,
        executionMode: ToolExecutionMode = ToolExecutionMode.FOREGROUND,
        isVisible: () -> Boolean = { true },
        managesTimeout: Boolean = false,
        directImageToolSet: DirectImageReadToolSet? = null,
        agentScopeLabel: String = "",
        lifecycleListener: ToolLifecycleListener? = null,
        recordExecution: Boolean = true,
    ): LoopToolDefinition = LoopToolDefinition(
        descriptor = tool.descriptor,
        executionMode = executionMode,
        isVisible = isVisible,
        managesTimeout = managesTimeout,
        execute = { context ->
            val rawArgs = context.call.argumentsJson
            val statusItemId = lifecycleListener?.onToolStart(context, tool.name, rawArgs)
            try {
                val jsonObject = parseArgsObject(rawArgs)
                val decodedArgs = tool.decodeArgs(jsonObject)
                val invoke: suspend () -> String = {
                    val rawResult = tool.executeUnsafe(decodedArgs, directEnabler)
                    when (rawResult) {
                        is String -> rawResult
                        else -> tool.encodeResultToStringUnsafe(rawResult)
                    }
                }
                val resultText = if (recordExecution) {
                    recordToolExecution(tool.name, agentScopeLabel, statusItemId, invoke)
                } else {
                    invoke()
                }

                val pendingImages = if (tool.name == DirectImageReadToolSet.TOOL_NAME && directImageToolSet != null) {
                    directImageToolSet.drainPendingImages()
                } else {
                    emptyList()
                }

                val caption = if (pendingImages.isNotEmpty()) {
                    buildString {
                        append("[readImage 已将以下图片直接载入你的原生多模态视觉上下文，请直接观察图片内容并继续任务]")
                        pendingImages.forEachIndexed { index, item ->
                            appendLine()
                            append("- 图片 ${index + 1}：${item.sourceRef}")
                            if (item.focus.isNotBlank()) {
                                append("（关注点：${item.focus}）")
                            }
                        }
                    }
                } else {
                    null
                }

                val toolResult = ToolResult(
                    callId = context.call.callId,
                    text = resultText,
                    isError = false,
                    attachments = pendingImages.map { it.attachment },
                    imageCaption = caption,
                )
                lifecycleListener?.onToolEnd(context, tool.name, statusItemId, toolResult)
                toolResult
            } catch (error: Throwable) {
                val unwrapped = (error as? InvocationTargetException)?.targetException ?: error
                if (unwrapped is CancellationException) {
                    lifecycleListener?.onToolError(context, tool.name, statusItemId, unwrapped)
                    throw unwrapped
                }
                lifecycleListener?.onToolError(context, tool.name, statusItemId, unwrapped)
                ToolResult(
                    callId = context.call.callId,
                    text = "Tool '${tool.name}' failed: ${unwrapped.message ?: unwrapped::class.simpleName}",
                    isError = true,
                )
            }
        },
    )

    fun fromRegistry(
        registry: ToolRegistry,
        asyncToolNames: Set<String> = emptySet(),
        timeoutManagedToolNames: Set<String> = emptySet(),
        visibilityRules: Map<String, () -> Boolean> = emptyMap(),
        directImageToolSet: DirectImageReadToolSet? = null,
        agentScopeLabel: String = "",
        lifecycleListener: ToolLifecycleListener? = null,
        recordExecution: Boolean = true,
    ): LoopToolCatalog {
        val defs = registry.tools.map { tool ->
            bridgeTool(
                tool = tool,
                executionMode = if (tool.name in asyncToolNames) {
                    ToolExecutionMode.ASYNC
                } else {
                    ToolExecutionMode.FOREGROUND
                },
                isVisible = visibilityRules[tool.name] ?: { true },
                managesTimeout = tool.name in timeoutManagedToolNames,
                directImageToolSet = directImageToolSet,
                agentScopeLabel = agentScopeLabel,
                lifecycleListener = lifecycleListener,
                recordExecution = recordExecution,
            )
        }
        return LoopToolCatalog(defs)
    }

    fun fromToolSets(
        vararg toolSets: ToolSet,
        asyncToolNames: Set<String> = emptySet(),
        timeoutManagedToolNames: Set<String> = emptySet(),
        visibilityRules: Map<String, () -> Boolean> = emptyMap(),
        directImageToolSet: DirectImageReadToolSet? = null,
        agentScopeLabel: String = "",
        lifecycleListener: ToolLifecycleListener? = null,
        recordExecution: Boolean = true,
    ): LoopToolCatalog {
        val registry = ToolRegistry {
            toolSets.forEach { tools(it) }
        }
        return fromRegistry(
            registry = registry,
            asyncToolNames = asyncToolNames,
            timeoutManagedToolNames = timeoutManagedToolNames,
            visibilityRules = visibilityRules,
            directImageToolSet = directImageToolSet,
            agentScopeLabel = agentScopeLabel,
            lifecycleListener = lifecycleListener,
            recordExecution = recordExecution,
        )
    }

    private fun parseArgsObject(raw: String): JsonObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        val parsed = json.parseToJsonElement(trimmed)
        require(parsed is JsonObject) { "Tool arguments must be a JSON object" }
        return parsed
    }
}
