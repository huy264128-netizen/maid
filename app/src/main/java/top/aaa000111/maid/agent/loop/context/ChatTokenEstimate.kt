package top.aaa000111.maid.agent.loop.context

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.prompt.message.Attachment
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.Message
import ai.koog.prompt.params.LLMParams
import java.text.BreakIterator
import java.util.Locale

/** 协议封装、工具描述和多模态载荷也占用窗口。只做本地估算，不读取 URL 或解码二进制。 */
internal object ChatTokenEstimate {
    fun overhead(params: LLMParams, tools: List<ToolDescriptor>): Long {
        val schema = params.schema as? LLMParams.Schema.JSON
        return 16L + text(schema?.name) + text(schema?.schema?.toString()) +
            text(params.additionalProperties?.toString()) + tools.sumOf { tool ->
                24L + text(tool.name) + text(tool.description) +
                    tool.requiredParameters.sumOf { parameter(it) + text(it.name) } +
                    tool.optionalParameters.sumOf { parameter(it) }
            }
    }

    private fun parameter(param: ToolParameterDescriptor): Long =
        12L + text(param.name) + text(param.description) + type(param.type)

    private fun type(kind: ToolParameterType): Long = when (kind) {
        is ToolParameterType.Enum -> 8L + kind.entries.sumOf { text(it) + 2L }
        is ToolParameterType.List -> 8L + type(kind.itemsType)
        is ToolParameterType.Object -> 12L + kind.properties.sumOf { parameter(it) } +
            kind.requiredProperties.sumOf { text(it) + 2L } + (kind.additionalPropertiesType?.let { type(it) } ?: 0L)
        else -> 4L
    }

    fun message(message: Message, contentTokens: Long): Long {
        val body = 8L + contentTokens + text(message.metaInfo.metadata?.toString())
        return body + when (message) {
            is Message.Tool -> 8L + text(message.id) + text(message.tool)
            is Message.WithAttachments -> message.attachments.sumOf { attachment(it) }
            else -> 0L
        }
    }

    private fun attachment(item: Attachment): Long {
        val content = item.content
        val metadata = 8L + text(item.fileName) + text(item.mimeType) + text(item.format)
        return metadata + when {
            content is AttachmentContent.PlainText -> text(content.text)
            item is Attachment.Image -> 2_048L
            content is AttachmentContent.URL -> 4_096L + text(content.url)
            else -> {
                val bytes = when (content) {
                    is AttachmentContent.Binary.Bytes -> content.data.size.toLong()
                    is AttachmentContent.Binary.Base64 -> content.base64.length * 3L / 4L
                    else -> 0L
                }
                if (item.mimeType.startsWith("text/") || item.mimeType == "application/json") {
                    (bytes + 1L) / 2L
                } else {
                    maxOf(2_048L, bytes / 128L)
                }
            }
        }
    }

    /** 用每两个 UTF-8 字节约一个 token 做预算，不为长日志再构造一份 ByteArray。 */
    fun text(value: String?): Long {
        if (value == null) return 0L
        var bytes = 0L
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            bytes += utf8Width(codePoint)
            index += Character.charCount(codePoint)
        }
        return (bytes + 1L) / 2L
    }

    /** 先计入 JSON 转义开销，避免反复构造超长预览。仅返回平台字符边界内的有效前缀。 */
    fun previewEnd(text: String, availableBytes: Long): Int {
        var remaining = availableBytes
        var end = 0
        while (remaining > 0 && end < text.length) {
            val codePoint = text.codePointAt(end)
            val bytes = when (codePoint) {
                in 0xD800..0xDFFF -> break // 孤立的 UTF-16 代理项
                8, 9, 10, 12, 13, '"'.code, '\\'.code -> 2
                in 0..31 -> 6
                else -> utf8Width(codePoint)
            }
            if (bytes > remaining) break
            remaining -= bytes
            end += Character.charCount(codePoint)
        }
        if (end == 0 || end == text.length) return end
        val characters = BreakIterator.getCharacterInstance(Locale.ROOT)
        characters.setText(text)
        return if (characters.isBoundary(end)) end else characters.preceding(end)
    }

    private fun utf8Width(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }
}
