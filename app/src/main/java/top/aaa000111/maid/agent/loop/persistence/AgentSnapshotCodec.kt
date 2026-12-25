package top.aaa000111.maid.agent.loop.persistence

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * 可作为原会话 JSON 中独立的可选字段，与原会话一次提交。调用方从会话本身取得
 * `expectedSessionId`，不使用当前选中的会话或文件里自报的 ID。坏快照整体丢弃，
 * 不拼接部分工具结果，旧会话没有这个字段时仍走原聊天记录的恢复路径。
 */
object AgentSnapshotCodec {
    const val VERSION = 1

    /** 在副本中关闭未完成状态，不改变正在运行的会话。无效输入在写文件前失败。 */
    fun encode(expectedSessionId: String, snapshot: AgentSessionSnapshot): JsonObject {
        val saved = snapshot.forRestore(expectedSessionId)
        return buildJsonObject {
            put("version", VERSION)
            put("sessionId", saved.sessionId)
            put("status", saved.status.name.lowercase())
            put("messages", JsonArray(saved.messages.map { it.toJson() }))
            put("tasks", JsonArray(saved.tasks.map { it.toJson() }))
            put("attachmentIds", saved.attachmentIds.toJson())
            saved.model?.let { put("model", it.toJson()) }
            if (saved.readyTasks.isNotEmpty()) {
                put("readyTasks", JsonArray(saved.readyTasks.map { it.toJson() }))
            }
            if (saved.resumePending) {
                put("resumePending", true)
            }
            if (saved.toolRounds > 0) {
                put("toolRounds", saved.toolRounds)
            }
            saved.maxToolRounds?.let { put("maxToolRounds", it) }
            if (saved.canRetry) {
                put("canRetry", true)
            }
        }
    }

    fun restore(expectedSessionId: String, element: JsonElement?): AgentSessionSnapshot? {
        val root = element as? JsonObject ?: return null
        return try {
            // 缺版本号的旧投影仅允许普通消息省略所属会话。任务和工具消息始终要有来源。
            val legacy = "version" !in root
            require(legacy || root.getValue("version").literal().toInt() == VERSION)
            val sessionId = root.string("sessionId")
            require(sessionId == expectedSessionId)
            AgentSessionSnapshot(
                sessionId = sessionId,
                messages = requireNotNull(root["messages"]).jsonArray.map {
                    it.jsonObject.toMessage(if (legacy) sessionId else null)
                },
                model = root.optional("model")?.jsonObject?.toModel(),
                tasks = root.optional("tasks")?.jsonArray.orEmpty().map { it.jsonObject.toTask() },
                attachmentIds = root.attachmentIds(),
                status = root.optionalString("status")?.let { SnapshotRunStatus.valueOf(it.uppercase()) }
                    ?: SnapshotRunStatus.IDLE,
                readyTasks = root.optional("readyTasks")?.jsonArray.orEmpty().map { it.jsonObject.toReadyTask() },
                resumePending = root.optional("resumePending")?.literal()?.toBooleanStrict() ?: false,
                toolRounds = root.optional("toolRounds")?.literal()?.toInt() ?: 0,
                maxToolRounds = root.optional("maxToolRounds")?.literal()?.toInt(),
                canRetry = root.optional("canRetry")?.literal()?.toBooleanStrict() ?: false,
            ).forRestore(expectedSessionId)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun SnapshotMessage.toJson() = buildJsonObject {
        put("sessionId", sessionId)
        put("id", id)
        put("role", role.name.lowercase())
        put("text", text)
        put("attachmentIds", attachmentIds.toJson())
        call?.let { put("call", it.toJson()) }
        if (isError) put("isError", true)
        createdAtMillis?.let { put("createdAtMillis", it) }
    }

    private fun JsonObject.toMessage(legacyOwner: String?): SnapshotMessage {
        val role = SnapshotRole.valueOf(string("role").uppercase())
        val plain = role == SnapshotRole.USER || role == SnapshotRole.ASSISTANT
        return SnapshotMessage(
            sessionId = if (plain && legacyOwner != null && "sessionId" !in this) {
                legacyOwner
            } else {
                string("sessionId")
            },
            id = string("id"),
            role = role,
            text = optionalString("text").orEmpty(),
            attachmentIds = attachmentIds(),
            call = optional("call")?.jsonObject?.toCall(),
            isError = optional("isError")?.literal()?.toBooleanStrict() ?: false,
            createdAtMillis = optional("createdAtMillis")?.literal()?.toLong(),
        )
    }

    private fun SnapshotCall.toJson() = buildJsonObject {
        put("runId", runId)
        put("roundId", roundId)
        put("callId", callId)
        put("toolName", toolName)
    }

    private fun JsonObject.toCall() = SnapshotCall(
        runId = requireNotNull(get("runId")).literal().toLong(),
        roundId = requireNotNull(get("roundId")).literal().toLong(),
        callId = string("callId"),
        toolName = string("toolName"),
    )

    private fun SnapshotTask.toJson() = buildJsonObject {
        put("sessionId", sessionId)
        put("taskId", taskId)
        put("call", call.toJson())
        put("status", status.name.lowercase())
    }

    private fun JsonObject.toTask() = SnapshotTask(
        sessionId = string("sessionId"),
        taskId = string("taskId"),
        call = requireNotNull(get("call")).jsonObject.toCall(),
        status = optionalString("status")?.let { SnapshotTaskStatus.valueOf(it.uppercase()) }
            ?: SnapshotTaskStatus.INTERRUPTED,
    )

    private fun SnapshotReadyTask.toJson() = buildJsonObject {
        put("sessionId", sessionId)
        put("taskId", taskId)
        put("call", call.toJson())
        put("resultText", resultText)
        if (isError) put("isError", true)
        if (interrupted) put("interrupted", true)
    }

    private fun JsonObject.toReadyTask() = SnapshotReadyTask(
        sessionId = string("sessionId"),
        taskId = string("taskId"),
        call = requireNotNull(get("call")).jsonObject.toCall(),
        resultText = optionalString("resultText").orEmpty(),
        isError = optional("isError")?.literal()?.toBooleanStrict() ?: false,
        interrupted = optional("interrupted")?.literal()?.toBooleanStrict() ?: false,
    )

    private fun SnapshotModelOptions.toJson() = buildJsonObject {
        put("providerId", providerId)
        put("modelId", modelId)
        customProviderId?.let { put("customProviderId", it) }
        reasoningEffort?.let { put("reasoningEffort", it) }
        streaming?.let { put("streaming", it) }
        temperature?.let { put("temperature", it) }
        maxOutputTokens?.let { put("maxOutputTokens", it) }
        thinkingBudget?.let { put("thinkingBudget", it) }
        timeoutMillis?.let { put("timeoutMillis", it) }
    }

    private fun JsonObject.toModel() = SnapshotModelOptions(
        providerId = string("providerId"),
        modelId = string("modelId"),
        customProviderId = optionalString("customProviderId"),
        reasoningEffort = optionalString("reasoningEffort"),
        streaming = optional("streaming")?.literal()?.toBooleanStrict(),
        temperature = optional("temperature")?.literal()?.toDouble(),
        maxOutputTokens = optional("maxOutputTokens")?.literal()?.toInt(),
        thinkingBudget = optional("thinkingBudget")?.literal()?.toInt(),
        timeoutMillis = optional("timeoutMillis")?.literal()?.toLong(),
    )

    private fun List<String>.toJson() = JsonArray(map { JsonPrimitive(it) })

    private fun JsonObject.attachmentIds() =
        optional("attachmentIds")?.jsonArray.orEmpty().map { it.stringValue() }

    private fun JsonObject.optional(key: String) = get(key)?.takeUnless { it == JsonNull }
    private fun JsonObject.optionalString(key: String) = optional(key)?.stringValue()
    private fun JsonObject.string(key: String) = requireNotNull(optionalString(key))

    private fun JsonElement.stringValue(): String {
        require(this is JsonPrimitive && isString)
        return content
    }

    private fun JsonElement.literal(): String {
        require(this is JsonPrimitive && !isString && this != JsonNull)
        return content
    }
}
