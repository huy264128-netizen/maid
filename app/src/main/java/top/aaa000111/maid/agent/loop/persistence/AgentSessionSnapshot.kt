package top.aaa000111.maid.agent.loop.persistence

/**
 * 单个会话的历史投影。只在事件间取值，列表不应引用仍在修改的运行时集合。
 * [status] 为 RUNNING 表示保存时本轮尚未结束，恢复得到的副本只会是 IDLE 或 INTERRUPTED。
 * 不保存 Job、工具参数、审批、回调；[readyTasks] 保存可由 wait/yield 领取的已完成/中断异步结果。
 */
data class AgentSessionSnapshot(
    val sessionId: String,
    val messages: List<SnapshotMessage> = emptyList(),
    val model: SnapshotModelOptions? = null,
    val tasks: List<SnapshotTask> = emptyList(),
    val attachmentIds: List<String> = emptyList(),
    val status: SnapshotRunStatus = SnapshotRunStatus.IDLE,
    val readyTasks: List<SnapshotReadyTask> = emptyList(),
    val resumePending: Boolean = false,
    val toolRounds: Int = 0,
    val maxToolRounds: Int? = null,
    val canRetry: Boolean = false,
)

enum class SnapshotRunStatus { IDLE, RUNNING, INTERRUPTED }

enum class SnapshotRole { USER, ASSISTANT, TOOL_CALL, TOOL_RESULT }

/** TOOL_RESULT 的 text 始终是非可信数据，不能转为用户或系统指令。 */
data class SnapshotMessage(
    val sessionId: String,
    val id: String,
    val role: SnapshotRole,
    val text: String = "",
    val attachmentIds: List<String> = emptyList(),
    val call: SnapshotCall? = null,
    val isError: Boolean = false,
    val createdAtMillis: Long? = null,
)

/** 仅用于关联历史中的调用、结果和状态，不能向新进程的循环投递事件。 */
data class SnapshotCall(
    val runId: Long,
    val roundId: Long,
    val callId: String,
    val toolName: String,
)

data class SnapshotTask(
    val sessionId: String,
    val taskId: String,
    val call: SnapshotCall,
    val status: SnapshotTaskStatus,
)

/** 按完成顺序保存的未消费异步结果（含保存时运行中转为 interrupted 的结果），供恢复后由 wait/yield 领取。 */
data class SnapshotReadyTask(
    val sessionId: String,
    val taskId: String,
    val call: SnapshotCall,
    val resultText: String,
    val isError: Boolean = false,
    val interrupted: Boolean = false,
)

enum class SnapshotTaskStatus { QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED, INTERRUPTED }

/** 只存可公开的模型选择与采样选项。凭据、请求头、端点及额外参数仍由原配置仓库管理。 */
data class SnapshotModelOptions(
    val providerId: String,
    val modelId: String,
    val customProviderId: String? = null,
    val reasoningEffort: String? = null,
    val streaming: Boolean? = null,
    val temperature: Double? = null,
    val maxOutputTokens: Int? = null,
    val thinkingBudget: Int? = null,
    val timeoutMillis: Long? = null,
)
