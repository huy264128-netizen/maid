# Maid 统一主智能体循环契约

[架构](architecture.md) · [Agent Manager 与异步工具](agent_managers.md)

包为 `top.aaa000111.maid.agent.loop.core`。类型以 [AgentLoopContract.kt](../app/src/main/java/top/aaa000111/maid/agent/loop/core/AgentLoopContract.kt) 为准。本循环作为统一主智能体（`ChatAgent`）与自相似子代理的通用执行核心，沿用调用者的协程、会话锁、双角色模型配置与审批边界，完整支持动态工具目录、前台/后台异步工具、`monitor`/`wait`/`yield` 任务控制、`Yielding` 期间用户输入唤醒、瞬态自动重试、手动重试/中断恢复、多模态工具回传与瞬态 `<memory_context>` 注入。

## 生产接线

1. **统一入口**：输入栏直接发送到 `ChatViewModel.sendMessage` 与 `ChatTaskDispatcher.submitMessage`（`submitInput` 指向同一统一路径，不再区分普通对话与任务模式）。调度器为每轮创建一个 [ConversationTurn](../app/src/main/java/top/aaa000111/maid/agent/loop/ConversationTurn.kt)，通过 `AgentLoop.Start` 在模型可用性检查前分配运行编号，限同一会话领取一次。若当前会话处于 `AgentPhase.Yielding`，新输入直接经 `wakeWithInput` 唤醒等待中的循环（注入 `{"status":"user_input"}`）而不中止后台异步任务。
2. **工具目录与能力装配**：`ChatAgent.chatWithDetails` 在会话锁内装配 `MainAgentToolsBundle`，经 [KoogToolBridge](../app/src/main/java/top/aaa000111/maid/agent/loop/tools/KoogToolBridge.kt) 与 [MemoryToolBridge](../app/src/main/java/top/aaa000111/maid/agent/loop/tools/MemoryToolBridge.kt) 构建动态 `LoopToolCatalog`，直接挂载会话输出、权限申请、设备操作、PRoot Linux、虚拟显示器、调研、无头浏览器、图片生成、定时任务、系统闹钟、技能、自动多模态视觉（`DirectImageReadToolSet` 或 `VisionToolSet`）、4 个主记忆工具及 `SubagentScheduler`（`subagent_run` / `subagent_cancel`）。工具执行保留 `ChatSessionContext` 与 `TaskExecutionContext` 协程上下文，并自动排空 `DirectImageReadToolSet` 图片至 `ToolResult.attachments`。
3. **上下文、记忆与模型适配**：`ChatAgent` 每轮开始前通过 `LyraMemoryRuntime.pinContext` 生成瞬态 `<memory_context>` 文本传入 `ModelInput.memoryContext`。每次模型请求由 `KoogModelProvider` 与 `ChatContextBuilder` 按每轮 `request.tools` 构建受模型上下文长度限制的副本，在首个系统消息之后临时插入 `<memory_context>`，并将含图片的 `ToolResult.attachments` 与 `exchange.wakeInput` 编码到当轮上下文，不改写持久化历史。详见[模型适配](../app/src/main/java/top/aaa000111/maid/agent/loop/provider/README.md)。
4. **统一审批队列**：[ApprovalQueue](../app/src/main/java/top/aaa000111/maid/agent/loop/guard/ApprovalQueue.kt) 提供应用级 FIFO 审批调度（`ApprovalRequest`、`ApprovalKind`、`ApprovalPolicy`），支持 `enqueueAndAwait`、`respond`、`cancel`、`cancelForSession`、`cancelAll` 及 `asUserToolApproval` 适配，并由 `ChatScreen` 中的 `ApprovalConfirmationDialog` 呈现。
5. **界面状态、重试与恢复**：调度器实现 `AgentLoopUiSource`，同时向 UI 暴露 `SubagentPanel`（`SubagentUiState` + `cancelSubagent`）、失败手动重试（`retrySession`）与中断恢复/忽略（`resumeSession` / `dismissResume`）。完成时在同一状态更新中提交助手消息、历史与空闲标记，并在启用记忆时向 `LyraMemoryRuntime.recordCompletedRun` 记录脱敏交互日志。[可选快照](../app/src/main/java/top/aaa000111/maid/agent/loop/persistence/README.md) 随原会话 JSON 保存，重开后仅标记恢复待确认（`resumePending`），不会自动重放工具。

## 对接入口

```kotlin
class AgentLoop(
    provider: AgentModelProvider,
    toolCatalog: LoopToolCatalog,
    config: AgentLoopConfig = AgentLoopConfig(),
    taskStore: RunTaskResultStore? = null,
    fallbackExecutor: AuthorizedToolExecutor? = null,
) {
    val snapshot: StateFlow<AgentSnapshot>
    val canRetry: Boolean
    val resumePending: Boolean
    val asyncTasks: StateFlow<List<AsyncTaskInfo>>?

    suspend fun run(input: AgentInput): AgentOutcome
    suspend fun run(input: AgentInput, start: Start): AgentOutcome
    suspend fun retry(): AgentOutcome
    suspend fun resume(overrideInput: AgentInput? = null): AgentOutcome
    fun dismissResume(): Boolean
    fun clearRetry()
    fun submitDuringYield(input: AgentInput): Boolean
    fun wakeWithInput(sessionId: String, text: String, attachments: List<Attachment> = emptyList()): Boolean
    fun cancel(runId: Long): Boolean
    fun captureSnapshot(...): AgentSessionSnapshot
    fun restoreSnapshot(snapshot: AgentSessionSnapshot): Boolean
    fun close()
}

fun interface AgentModelProvider {
    fun generate(request: ModelRequest): Flow<ModelEvent>
}

fun interface AuthorizedToolExecutor {
    fun execute(request: ToolRequest): Flow<ToolEvent>
}
```

兼容简化构造器 `AgentLoop(provider, tools, maxToolRounds)` 仍予保留，供纯前台或最小化测试使用。

- **输入与轮次**：`AgentInput(sessionId, text, attachments)` 携带文本及可选图片附件。一次运行独占一个循环实例，运行标识 `AgentRound(runId, roundId)` 首轮为 1，每个完成提交的工具批次令轮次加 1。标识仅在进程内有效。
- **配置边界**：`AgentLoopConfig` 默认 `maxToolRounds = 64`、`maxModelRetries = 2`（指数退避 `500ms..10_000ms`）、前台工具默认超时 `5` 分钟、异步工具默认超时 `30` 分钟（均支持 `toolTimeoutOverrideMs` 覆盖）。
- **模型请求与事件**：`ModelRequest(round, input, exchanges, tools)` 提供用户输入、已完成 `List<ToolExchange>`（含 `wakeInput`）以及当轮可见工具列表。`ModelEvent` 包含 `TextDelta`、`ReasoningDelta`、`Finished(round, output)`、`Failed(round, cause, retryable)` 与 `Cancelled(round)`。仅明确 `ModelFinishReason.Stop` 可提交最终正文，`ToolCalls` 可触发工具批次；缺失终态、截断或畸形参数归为 `Incomplete`。
- **工具目录与多模态结果**：[LoopToolCatalog](../app/src/main/java/top/aaa000111/maid/agent/loop/core/LoopToolCatalog.kt) 区分 `ToolExecutionMode.FOREGROUND` 与 `ASYNC`，支持按轮 `isVisible` 过滤、`managesTimeout` 以及 `LoopToolContext.reportProgress` / `onCancel` / `isCancelled`。`ToolResult(callId, text, isError, attachments, imageCaption)` 可携带图片附件供下一轮模型直接查看；正文始终作为不可信数据。
- **内置异步任务控制工具**：只要存在可见的异步工具或 `RunTaskResultStore` 中存在运行中/就绪任务，循环自动向模型广告保留工具 `monitor`、`wait` 与 `yield`。
- **快照与结果**：`AgentSnapshot(phase, round, preview, pendingTools, canRetry, resumePending, activeAsyncTasks, readyAsyncTasks)` 仅携带不可变 UI 状态。`AgentOutcome` 包括 `Completed(round, text, exchanges, reasoningSummary)`、`Failed(round, cause, exchanges, canRetry)`、`UserCancelled` 与 `ModelCancelled`。

## 事件边界

| AgentPhase | 可推进的条件 |
| --- | --- |
| Idle | 接受一次新运行、重试（`canRetry`）或恢复（`resumePending`） |
| WaitingModel | 接受本轮完整模型终态；若尚未收到任何输出且 `retryable == true`，按退避策略自动重试，忽略错误标识与迟到事件 |
| WaitingTools | 等待当前批次已登记的前台调用全部完成、异步调用完成登记 |
| Yielding | 已通过 `yield` 挂起等待后台异步任务，期间可被就绪任务或用户新输入（`wakeWithInput` / `submitDuringYield`）唤醒 |
| Cancelling | 停止接收新工作，取消子协程与本轮异步任务并闭合未完成调用，收尾后回到 Idle |

## 自相似子代理契约（`agent/loop/subagent/`）

[SubagentScheduler](../app/src/main/java/top/aaa000111/maid/agent/loop/subagent/SubagentScheduler.kt) 与 [SubagentModels.kt](../app/src/main/java/top/aaa000111/maid/agent/loop/subagent/SubagentModels.kt) 在 `depth < config.maxDepth` 时向 `LoopToolCatalog` 暴露两个工具：

- `subagent_run`（`ASYNC`）：校验深度、并发数、单轮请求配额与提示词长度后，通过宿主 `runtimeFactory` 派生自相似 `SubagentRuntime`（默认基于 `AgentLoopSubagentRuntime` 包装独立 `AgentLoop`），在后台运行并持续上报进度到 `RunTaskResultStore` 与 `subagents: StateFlow<List<SubagentUiState>>`。
- `subagent_cancel`（`FOREGROUND`）：按 `task_id` 取消指定子代理。

默认 `SubagentConfig`：`maxDepth = 2`、`maxConcurrent = 3`、`maxRequestsPerRun = 8`、`maxPromptChars = 8_192`、`maxResultChars = 12_000`、`executionTimeoutMs = 15 分钟`、`defaultMaxToolRounds = 32`、`maxToolRoundsCap = 64`。父运行结束或取消时自动级联取消其名下子代理，且保证在 `finally` 中调用 `runtime.close()`。

## 调用、重试与收尾

[AgentLoop.kt](../app/src/main/java/top/aaa000111/maid/agent/loop/core/AgentLoop.kt) 在调用方协程下创建本次运行的作用域，模型和工具生产者向独享的有界 `Channel` 发送密封事件，由单个消费者顺序处理。

- **瞬态重试与手动重试**：仅在当轮尚未收到任何输出（`!receivedOutput`）且错误标记 `retryable == true`（由 `ModelProviderException.Kind.isTransient` 判定）时进行自动退避重试；耗尽自动重试或可重试失败退出后保留重试点（`canRetry = true`），用户可手动触发 `retry()`。
- **工具批次与异步存储**：前台调用由 [ForegroundToolBatch](../app/src/main/java/top/aaa000111/maid/agent/loop/batch/ForegroundToolBatch.kt) 按原始调用顺序配对；异步调用登记至会话级多运行 [RunTaskResultStore](../app/src/main/java/top/aaa000111/maid/agent/loop/tasks/RunTaskResultStore.kt)（进度上报单条限 8 KiB JSON 合并更新）。
- **孤儿调用闭合与取消**：达到 `maxToolRounds`、收到 `Incomplete` 或执行 `cancel(runId)` 时，循环确保所有已发出的 `ToolCall` 均有闭合结果，且只退役该 `runId` 关联的异步任务。外层协程取消继续传播 `CancellationException`。
- **外层职责**：只有 `Completed` 可作为最终回复提交，预览与原始异常不写入正式对话历史。

## 离线验证

可在 Maid 仓库根目录执行循环核心与扩展单元测试：

```bash
./gradlew :app:testDebugUnitTest \
  --tests 'top.aaa000111.maid.agent.loop.*' \
  --tests 'top.aaa000111.maid.agent.MainAgentIntegrationTest'
```

完整验收矩阵、集成测试覆盖与验证记录见[验收说明](maid-agent-loop-verification.md)。
