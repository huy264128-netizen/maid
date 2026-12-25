package top.aaa000111.maid.agent.loop.persistence

private data class CallKey(val runId: Long, val roundId: Long, val callId: String)

private fun SnapshotCall.key(): CallKey {
    require(runId > 0 && roundId > 0)
    require(callId.isIdentifier() && toolName.isIdentifier())
    return CallKey(runId, roundId, callId)
}

private fun String.isIdentifier() = isNotBlank() && this == trim() && none { it.isISOControl() }

private fun List<String>.checkedAttachmentIds(): List<String> = toList().also { ids ->
    require(ids.size == ids.toSet().size)
    require(ids.all { id ->
        id.isIdentifier() && id != "." && id != ".." && id.none { it == '/' || it == '\\' || it == ':' }
    })
}

private fun String.isModelReference() =
    isIdentifier() && "://" !in this && none { it in "?&#=" } && !startsWith("Bearer ", ignoreCase = true)

private fun SnapshotModelOptions.validate() {
    require(providerId.isModelReference() && modelId.isModelReference())
    require(customProviderId == null || customProviderId.isModelReference())
    require(reasoningEffort == null || reasoningEffort.isModelReference())
    require(temperature == null || temperature.isFinite() && temperature >= 0)
    require(maxOutputTokens == null || maxOutputTokens > 0)
    require(thinkingBudget == null || thinkingBudget >= 0)
    require(timeoutMillis == null || timeoutMillis > 0)
}

/** 写入与恢复共用同一套归属校验。工具结果只能关联到之前同一轮、同名的调用。 */
internal fun AgentSessionSnapshot.forRestore(expectedSessionId: String): AgentSessionSnapshot {
    require(sessionId.isIdentifier() && sessionId == expectedSessionId)
    require(toolRounds >= 0)
    require(maxToolRounds == null || (maxToolRounds >= 0 && toolRounds <= maxToolRounds))
    model?.validate()
    val messageIds = mutableSetOf<String>()
    val calls = mutableMapOf<CallKey, String>()
    val results = mutableSetOf<CallKey>()
    val savedMessages = messages.map { message ->
        require(message.sessionId == sessionId)
        require(message.id.isIdentifier() && messageIds.add(message.id))
        require(message.createdAtMillis == null || message.createdAtMillis >= 0)
        require(!message.isError || message.role == SnapshotRole.TOOL_RESULT)
        when (message.role) {
            SnapshotRole.USER -> {
                require(message.call == null)
                // runId 只在进程内唯一。重启后的新输入可以复用旧编号，但不能认领上一轮的结果。
                calls.clear()
                results.clear()
            }
            SnapshotRole.ASSISTANT -> require(message.call == null)
            SnapshotRole.TOOL_CALL -> {
                val call = requireNotNull(message.call)
                require(message.text.isEmpty())
                require(calls.put(call.key(), call.toolName) == null)
            }
            SnapshotRole.TOOL_RESULT -> {
                val call = requireNotNull(message.call)
                val key = call.key()
                require(calls[key] == call.toolName && results.add(key))
            }
        }
        message.copy(attachmentIds = message.attachmentIds.checkedAttachmentIds())
    }

    var interrupted = status != SnapshotRunStatus.IDLE || calls.size != results.size
    val taskIds = mutableSetOf<String>()
    val taskCalls = mutableSetOf<CallKey>()
    val savedTasks = tasks.map { task ->
        require(task.sessionId == sessionId)
        require(task.taskId.isIdentifier() && taskIds.add(task.taskId))
        val key = task.call.key()
        require(taskCalls.add(key))
        // 历史窗口可能已经不含任务发起消息。此时仅保留状态，不补造工具结果。
        require(key !in calls || calls[key] == task.call.toolName)
        when (task.status) {
            SnapshotTaskStatus.QUEUED, SnapshotTaskStatus.RUNNING -> {
                interrupted = true
                task.copy(status = SnapshotTaskStatus.INTERRUPTED)
            }
            else -> task
        }
    }

    val readyTaskIds = mutableSetOf<String>()
    val savedReadyTasks = readyTasks.map { ready ->
        require(ready.sessionId == sessionId)
        require(ready.taskId.isIdentifier() && readyTaskIds.add(ready.taskId))
        ready.call.key()
        require(!ready.interrupted || ready.isError)
        ready
    }

    return copy(
        messages = savedMessages,
        tasks = savedTasks,
        readyTasks = savedReadyTasks,
        attachmentIds = attachmentIds.checkedAttachmentIds(),
        status = if (interrupted) SnapshotRunStatus.INTERRUPTED else SnapshotRunStatus.IDLE,
    )
}
