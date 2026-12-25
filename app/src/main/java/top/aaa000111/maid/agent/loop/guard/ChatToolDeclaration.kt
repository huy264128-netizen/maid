package top.aaa000111.maid.agent.loop.guard

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.Json

/**
 * 只接受宿主显式提供的普通对话适配器。chat_ 与原有 Koog 工具名称隔离，
 * 不从 ToolRegistry 反射、按名字转发或回退到设备、脚本、委派及调度工具。
 * 首批声明只支持扁平字符串参数，其他结构在询问用户之前拒绝。
 */
internal class ChatToolDeclaration(
    val name: String,
    required: Set<String> = emptySet(),
    optional: Set<String> = emptySet(),
    internal val invoke: suspend (Map<String, String>) -> String,
) {
    /** 传入 ModelInput 使用的同一份描述，避免另写一份参数名单。描述本身不包含执行权限。 */
    constructor(descriptor: ToolDescriptor, invoke: suspend (Map<String, String>) -> String) : this(
        descriptor.name,
        stringFields(descriptor.requiredParameters),
        stringFields(descriptor.optionalParameters),
        invoke,
    )

    private val requiredKeys = required.toSet()
    private val keys = requiredKeys + optional

    init {
        require(TOOL_NAME.matches(name))
        require(requiredKeys.intersect(optional).isEmpty() && keys.all { it.isNotBlank() })
    }

    internal fun arguments(raw: String): Map<String, String>? {
        if (raw.length > MAX_ARGUMENT_CHARS || raw.hasRawControl()) return null
        val arguments = try {
            Json.decodeFromString(StringArguments, raw)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return arguments.takeIf { keys.containsAll(it.keys) && it.keys.containsAll(requiredKeys) }
    }

    // Json 的字符串解码允许裸控制字符。结构间允许空白，字符串内须使用转义形式。
    private fun String.hasRawControl(): Boolean {
        var quoted = false
        var escaped = false
        for (char in this) {
            if (char < ' ' && (quoted || char !in "\t\r\n")) return true
            if (char == '"' && !escaped) quoted = !quoted
            escaped = char == '\\' && !escaped
        }
        return false
    }

    private companion object {
        val TOOL_NAME = Regex("chat_[A-Za-z][A-Za-z0-9_]{0,58}")
        const val MAX_ARGUMENT_CHARS = 16_384

        fun stringFields(parameters: List<ToolParameterDescriptor>) = buildSet {
            for (parameter in parameters) {
                require(parameter.type == ToolParameterType.String && add(parameter.name)) {
                    "Expected unique string parameters"
                }
            }
        }
    }
}

/** 直接读取成员，避免先转为 JsonObject 时同名参数（包括转义形式）被静默覆盖。 */
private object StringArguments : DeserializationStrategy<Map<String, String>> {
    override val descriptor = MapSerializer(String.serializer(), String.serializer()).descriptor

    override fun deserialize(decoder: Decoder): Map<String, String> = buildMap {
        val utf8 = Charsets.UTF_8.newEncoder()
        decoder.decodeStructure(descriptor) {
            while (true) {
                val index = decodeElementIndex(descriptor)
                if (index == CompositeDecoder.DECODE_DONE) break
                val key = decodeStringElement(descriptor, index)
                require(utf8.canEncode(key) && !containsKey(key))
                val valueIndex = decodeElementIndex(descriptor)
                require(valueIndex == index + 1)
                val value = decodeStringElement(descriptor, valueIndex)
                // 拒绝单独的代理码元，避免展示与实际传输时生成不同的替换字符。
                require(utf8.canEncode(value))
                put(key, value)
            }
        }
    }
}
