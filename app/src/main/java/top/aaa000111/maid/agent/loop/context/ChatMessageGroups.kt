package top.aaa000111.maid.agent.loop.context

import ai.koog.prompt.message.Message
import top.aaa000111.maid.agent.DirectImageReadToolSet

/** readImage 的多模态回传也用 User 角色，不能把真实用户的问题划入上一轮。 */
private fun List<Message>.isImageFeedback(index: Int): Boolean =
    (getOrNull(index - 1) as? Message.Tool.Result)?.tool == DirectImageReadToolSet.TOOL_NAME &&
        (getOrNull(index) as? Message.User)?.attachments?.isNotEmpty() == true

internal fun List<Message>.lastUserInputIndex(): Int {
    var latest = -1
    for (index in indices) {
        if (this[index] is Message.User && (latest < 0 || !isImageFeedback(index))) latest = index
    }
    return latest
}

/** 保留原始下标，避免用内容相同的消息作键。旧轮次损坏时整轮略过，本轮损坏则拒绝提交。 */
internal class ChatMessageGroups(private val messages: List<Message>, currentUserIndex: Int) {
    val history = mutableListOf<IntRange>()
    val invalidHistory = mutableListOf<IntRange>()
    val currentBatches = mutableListOf<IntRange>()

    init {
        var start = 0
        for (index in 1..currentUserIndex) {
            if (index < currentUserIndex && (messages[index] !is Message.User || messages.isImageFeedback(index))) {
                continue
            }
            val turn = start until index
            if (complete(turn)) history += turn else invalidHistory += turn
            start = index
        }
        require(complete(currentUserIndex..messages.lastIndex, currentBatches)) {
            "Invalid or incomplete tool exchange in current chat turn"
        }
    }

    /** 一批连续调用允许结果乱序返回；每个 ID 只能由同名工具匹配一次，不允许跨角色配对。 */
    private fun complete(turn: IntRange, batches: MutableList<IntRange>? = null): Boolean {
        val pending = mutableMapOf<String, String>()
        var batchStart = -1
        var returning = false
        for (index in turn) {
            when (val message = messages[index]) {
                is Message.Tool.Call -> {
                    val id = message.id
                    if (returning || id.isNullOrBlank() || message.tool.isBlank()) return false
                    if (pending.isEmpty()) {
                        batchStart = if (messages.getOrNull(index - 1) is Message.Assistant) index - 1 else index
                    }
                    if (pending.put(id, message.tool) != null) return false
                }
                is Message.Tool.Result -> {
                    if (pending.remove(message.id) != message.tool) return false
                    returning = pending.isNotEmpty()
                    if (!returning && batches != null) {
                        val end = if (messages.isImageFeedback(index + 1)) index + 1 else index
                        batches += batchStart..end
                    }
                }
                else -> if (pending.isNotEmpty()) return false
            }
        }
        return pending.isEmpty()
    }
}
