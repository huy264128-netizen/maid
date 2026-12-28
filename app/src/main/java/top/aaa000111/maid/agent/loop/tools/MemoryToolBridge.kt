package top.aaa000111.maid.agent.loop.tools

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import top.aaa000111.maid.agent.loop.core.LoopToolDefinition
import top.aaa000111.maid.agent.loop.core.ToolExecutionMode
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.learning.recordToolExecution
import top.aaa000111.maid.memory.MemoryToolSpec

/**
 * Bridges LyraLab [MemoryToolSpec] definitions into [LoopToolDefinition]s for [AgentLoop]
 * (used by both the Main AI and the background Dreaming worker).
 */
object MemoryToolBridge {
    private val json = Json { ignoreUnknownKeys = true }

    fun toDescriptor(spec: MemoryToolSpec): ToolDescriptor {
        val schema = runCatching {
            json.parseToJsonElement(spec.parametersSchemaJson).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))
        val properties = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val requiredSet = (schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.toSet()
            .orEmpty()

        val requiredParams = mutableListOf<ToolParameterDescriptor>()
        val optionalParams = mutableListOf<ToolParameterDescriptor>()
        for ((propName, propElement) in properties) {
            val propObj = propElement as? JsonObject ?: continue
            val desc = (propObj["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val param = ToolParameterDescriptor(
                name = propName,
                description = desc,
                type = parseParamType(propObj),
            )
            if (propName in requiredSet) {
                requiredParams += param
            } else {
                optionalParams += param
            }
        }
        return ToolDescriptor(
            name = spec.name,
            description = spec.description,
            requiredParameters = requiredParams,
            optionalParameters = optionalParams,
        )
    }

    fun toLoopTool(
        spec: MemoryToolSpec,
        agentScopeLabel: String = "",
        lifecycleListener: ToolLifecycleListener? = null,
        recordExecution: Boolean = true,
    ): LoopToolDefinition = LoopToolDefinition(
        descriptor = toDescriptor(spec),
        executionMode = ToolExecutionMode.FOREGROUND,
        isVisible = { true },
        managesTimeout = false,
        execute = { context ->
            val rawArgs = context.call.argumentsJson
            val statusItemId = lifecycleListener?.onToolStart(context, spec.name, rawArgs)
            try {
                val invoke: suspend () -> ToolResult = {
                    val res = spec.execute(rawArgs)
                    ToolResult(
                        callId = context.call.callId,
                        text = res.text,
                        isError = res.isError,
                    )
                }
                val result = if (recordExecution) {
                    recordToolExecution(spec.name, agentScopeLabel, statusItemId, invoke)
                } else {
                    invoke()
                }
                lifecycleListener?.onToolEnd(context, spec.name, statusItemId, result)
                result
            } catch (error: Throwable) {
                if (error is CancellationException) {
                    lifecycleListener?.onToolError(context, spec.name, statusItemId, error)
                    throw error
                }
                lifecycleListener?.onToolError(context, spec.name, statusItemId, error)
                ToolResult(
                    callId = context.call.callId,
                    text = "Tool '${spec.name}' failed: ${error.message ?: error::class.simpleName}",
                    isError = true,
                )
            }
        },
    )

    fun toLoopTools(
        specs: Collection<MemoryToolSpec>,
        agentScopeLabel: String = "",
        lifecycleListener: ToolLifecycleListener? = null,
        recordExecution: Boolean = true,
    ): List<LoopToolDefinition> = specs.map { spec ->
        toLoopTool(
            spec = spec,
            agentScopeLabel = agentScopeLabel,
            lifecycleListener = lifecycleListener,
            recordExecution = recordExecution,
        )
    }

    private fun parseParamType(obj: JsonObject): ToolParameterType {
        val enumValues = (obj["enum"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        if (!enumValues.isNullOrEmpty()) {
            return ToolParameterType.Enum(enumValues.toTypedArray())
        }
        return when (obj["type"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "integer" -> ToolParameterType.Integer
            "number" -> ToolParameterType.Float
            "boolean" -> ToolParameterType.Boolean
            "array" -> {
                val itemObj = obj["items"] as? JsonObject
                val itemType = itemObj?.let(::parseParamType) ?: ToolParameterType.String
                ToolParameterType.List(itemType)
            }
            "object" -> {
                val propsObj = obj["properties"] as? JsonObject ?: JsonObject(emptyMap())
                val req = (obj["required"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                val props = propsObj.entries.mapNotNull { (name, elem) ->
                    val child = elem as? JsonObject ?: return@mapNotNull null
                    ToolParameterDescriptor(
                        name = name,
                        description = (child["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        type = parseParamType(child),
                    )
                }
                ToolParameterType.Object(
                    properties = props,
                    requiredProperties = req,
                )
            }
            else -> ToolParameterType.String
        }
    }
}
