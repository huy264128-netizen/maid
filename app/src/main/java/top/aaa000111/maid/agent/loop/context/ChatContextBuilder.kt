package top.aaa000111.maid.agent.loop.context

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.provider.ModelInput

/** 仅作本地估计。统计值不包含会话内容、附件地址或工具参数。 */
internal data class ChatContextUsage(
    val contextLength: Long,
    val reservedOutputTokens: Long,
    val estimatedInputTokens: Long,
    val omittedMessages: Int,
    val omittedAttachments: Int,
    val shortenedResults: Int,
) {
    val inputLimit: Long get() = contextLength - reservedOutputTokens
}

internal class ChatContextResult(val prompt: Prompt, val usage: ChatContextUsage)

internal class ChatContextOverflowException(
    val inputLimit: Long,
    val requiredInputTokens: Long,
) : IllegalArgumentException("Chat context requires at least $requiredInputTokens input tokens, limit $inputLimit")

/**
 * 每次请求都从原始快照构建。调用方负责系统提示、可见历史、记忆开关与已获授权的附件解析。
 * 裁剪结果只传给本次模型请求，不回写会话，也不作为下一轮历史。
 */
internal object ChatContextBuilder {
    /** 复用模型适配层对本轮输入、工具批次和有效生成参数的转换。 */
    fun build(input: ModelInput, request: ModelRequest, model: LLModel): ChatContextResult {
        val prompt = input.promptFor(request)
        // ModelInput 在历史后追加一次真实输入，后续 ToolExchange 中没有 User。
        // 即使恢复的历史以 readImage 结果结尾，也不能误把新上传的图片归入旧批次。
        val currentUserIndex = prompt.messages.indexOfLast { it is Message.User }
        return fit(prompt, model, input.tools, currentUserIndex)
    }

    /**
     * 已组装 Koog Prompt 的适配入口。若工具会追加多模态 User，传入真实用户输入的下标；
     * 使用完整原始 Prompt 时该下标在同一轮内不变。
     */
    fun fit(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor> = emptyList(),
        currentUserIndex: Int = prompt.messages.lastUserInputIndex(),
    ): ChatContextResult {
        require(prompt.messages.getOrNull(currentUserIndex) is Message.User) { "Missing current user input" }
        return ChatContextBudget(prompt, model, tools, currentUserIndex).fit()
    }
}
