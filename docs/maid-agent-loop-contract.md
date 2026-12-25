# Maid 普通对话循环契约

[架构](architecture.md) · [原有 Manager 与任务边界](agent_managers.md)

包为 `top.aaa000111.maid.agent.loop.core`。类型以 [AgentLoopContract.kt](../app/src/main/java/top/aaa000111/maid/agent/loop/core/AgentLoopContract.kt) 为准。这里只管理一次普通对话，沿用调用者的协程、会话锁、模型配置与审批边界。工具默认关闭。生产宿主只在满足归档、模型能力和步数条件时提供一个需单次确认的本会话只读检索工具。

## 生产接线

1. 输入栏默认发送到 `ChatViewModel.sendMessage` 和 `ChatTaskDispatcher.submitMessage`。调度器只接受自己管理的会话，为每条消息创建一个 [ConversationTurn](../app/src/main/java/top/aaa000111/maid/agent/loop/ConversationTurn.kt)。`AgentLoop.Start` 在模型可用性检查之前分配首轮编号，限同一会话领取一次。
2. `ChatSession.inputForTurn`、`ChatAgentManager.chatWithDetails` 和 `ChatAgent` 的内部重载显式传递该对象。会话锁覆盖每轮请求。沿用模型绑定、角色思考强度、人设、长期记忆开关、热窗口和直接图片配置。Koog 在现有记忆节点之间调用普通对话循环，工具注册表为空。保存长期记忆时只把完整回答交给原有抽取逻辑。
3. [ConversationPrompt](../app/src/main/java/top/aaa000111/maid/agent/loop/ConversationPrompt.kt) 通过本会话附件表匹配本轮引用。未直接解析的文件和图片只带元数据。每次请求由 `KoogModelProvider` 和 `ChatContextBuilder` 构建受模型长度限制的副本，保留实际存储的历史。Responses 从原绑定派生请求级摘要监听器，要求明确成功的终止事件。详见[模型适配](../app/src/main/java/top/aaa000111/maid/agent/loop/provider/README.md)。
4. [ConversationHistory](../app/src/main/java/top/aaa000111/maid/agent/loop/ConversationHistory.kt) 只声明 `chat_search_history(query)`。本会话有归档、模型支持工具且配置允许工具调用时，最多处理一批请求。每次发送最多弹出一次确认，调用需匹配会话、运行、轮次、调用 ID、工具名和随机请求 ID。拒绝、超时、重复或非法参数都不会访问索引。批准后只查本会话热窗口之前的内容，最多三段。检索片段留在工具角色，不能触发任务分流。
5. 调度器实现 `AgentLoopUiSource`。Compose 按会话订阅稳定的状态流。增量和公开摘要只读，停止时在调度锁内重查会话、运行编号和作业所有权。切换会话只切换订阅。完成时在同一状态更新中提交助手消息、用户和助手历史以及空闲标记。[可选快照](../app/src/main/java/top/aaa000111/maid/agent/loop/persistence/README.md) 随原会话 JSON 一次保存，重开后不能继续旧请求、审批或工具。

输入栏选中「任务」后只对本次发送调用 `submitInput`。原有程序化任务、任务工具和等待方法保留。当前提问和规划补充走原交互路径，过期的补充不会新建任务。普通请求、返回文本和失败均不能自动选择任务模式。纯文本 `RunTaskResultStore` 只在合成等待测试中组合使用，未引入新的自主执行或后台调度。

## 对接入口

```kotlin
class AgentLoop(
    provider: AgentModelProvider,
    tools: AuthorizedToolExecutor? = null,
    maxToolRounds: Int = 0,
) {
    val snapshot: StateFlow<AgentSnapshot>
    suspend fun run(input: AgentInput): AgentOutcome
    fun cancel(runId: Long): Boolean
}

fun interface AgentModelProvider {
    fun generate(request: ModelRequest): Flow<ModelEvent>
}

fun interface AuthorizedToolExecutor {
    fun execute(request: ToolRequest): Flow<ToolEvent>
}
```

- 入口传入 `AgentInput(sessionId: String, text: String)`。一次运行独占一个循环实例，其他会话使用自己的实例。运行标识 `AgentRound(runId: Long, roundId: Long)` 的首轮为 1，每个已完整提交的工具批次令轮次加 1。标识只在进程内有效。
- `ModelRequest(round, input, exchanges)` 给出用户输入和本次已完成的 `List<ToolExchange>`。外层按运行捕获只读上下文、配置与绑定。模型适配器保留协议所需的原始消息和元数据。每个 `ToolExchange(round, output, results)` 按模型请求顺序配对调用与结果。工具正文只作为不可信数据，不解析成新输入、事件或审批。
- `ModelEvent.TextDelta(round, text)` 只供预览。终态为 `ModelEvent.Finished(round, output)`、`ModelEvent.Failed(round, cause)` 或 `ModelEvent.Cancelled(round)`。只有 `ModelOutput(finishReason, text, toolCalls)` 中明确的 `ModelFinishReason.Stop` 可提交最终正文，`ToolCalls` 可请求完整工具批次。缺失结束标志、截断或部分参数用 `Incomplete`。流结束本身不代表成功。
- 工具请求为 `ToolRequest(round, sessionId, call)`，调用为 `ToolCall(callId, name, argumentsJson)`。工具侧回传 `ToolEvent.Yielding(round, callId)` 或 `ToolEvent.Finished(round, result)`，结果为 `ToolResult(callId, text, isError)`。执行器负责限定允许的工具并在实际执行前校验参数和授权。核心不提供名称到真实工具的映射。
- `AgentSnapshot(phase, round, preview, pendingTools)` 仅携带不可变的 UI 数据。空闲时 round 为空。UI 通过 `StateFlow` 读取最新状态，不能用它重建事件日志。返回值为 `AgentOutcome.Completed`、`AgentOutcome.Failed`、`AgentOutcome.UserCancelled` 或 `AgentOutcome.ModelCancelled`。调用方 Job 被取消时按结构化并发传播 `CancellationException`。

## 事件边界

| AgentPhase | 可推进的条件 |
| --- | --- |
| Idle | 接受一次运行 |
| WaitingModel | 接受本轮完整模型终态，忽略错误标识与迟到事件 |
| WaitingTools | 等待已登记的所有调用各自完成一次 |
| Yielding | 已有执行器显式挂起等待，仍按原批次匹配结果 |
| Cancelling | 停止接收新工作，取消子协程并收尾，回到 Idle |

## 调用与收尾

[AgentLoop.kt](../app/src/main/java/top/aaa000111/maid/agent/loop/core/AgentLoop.kt) 在调用方协程下创建本次运行的作用域，模型和工具生产者向本轮运行独享的有界 `Channel` 发送密封事件，由单个消费者处理。并发调用同一个实例会抛出 `IllegalStateException`。调用者应在会话锁内启动，按会话隔离实例。只有完成清理后才发布 `Idle`，这时可以立即启动下一轮。

- **模型结果**　只接收同一来源、同一运行和轮次的首个终态。适配器回收缓冲区前，循环复制工具调用列表。结束正文必须非空白且不带调用。只有增量、结束流里缺少匹配终态、调用批次为空、缺失名称或调用 ID、批次内 ID 重复、参数无法解码成 JSON 对象时，运行均失败。模型或工具回调不会自动重试。
- **工具批次**　宿主必须同时注入执行器并设置正的 `maxToolRounds`。循环先验证整批并交给 [ForegroundToolBatch](../app/src/main/java/top/aaa000111/maid/agent/loop/batch/ForegroundToolBatch.kt) 建立全部请求，再启动子协程。回调保留请求实例，按原始调用顺序构造结果。单个工具异常由批次转换成脱敏错误，缺少匹配终态则中止运行。只有全部结果就绪才产生下一次模型请求。
- **取消**　`cancel(runId)` 返回 `true` 表示停止请求赢得了与完成事件的竞争。旧运行、重复停止及已完成的运行返回 `false`。停止时立即关闭事件通道并取消本次运行的子协程。实际清理仍依赖适配器配合协程取消。模型独立取消返回 `ModelCancelled`。外层 Job 取消继续抛出 `CancellationException`，不得将其当作工具失败或可提交的回答。
- **外层职责**　只有 `Completed` 可作为最终回复提交。不要把预览或异常原文写入历史。会话记录、长期记忆、模型选择、媒体、权限和有副作用的任务由已有路径负责。循环不写持久化数据，不自动重放工具，不建立全局任务表。

## 离线验证

[AgentLoopTest](../app/src/test/java/top/aaa000111/maid/agent/loop/core/AgentLoopTest.kt) 使用内存模型和合成工具，覆盖流结束、事件归属、批次配对、取消竞态、回调清理和跨会话隔离。可在 Maid 仓库根目录复现。

```bash
flock /tmp/maid-agent-gradle.lock ./gradlew --offline --max-workers=2 :app:testDebugUnitTest \
  --tests 'top.aaa000111.maid.agent.loop.core.AgentLoopTest' \
  --tests 'top.aaa000111.maid.agent.loop.batch.ForegroundToolBatchTest' \
  --tests 'top.aaa000111.maid.agent.loop.provider.KoogModelProviderTest' \
  --tests 'top.aaa000111.maid.agent.loop.guard.GuardedAgentLoopTest' \
  --tests 'top.aaa000111.maid.agent.loop.acceptance.*'
```

普通聊天生产入口、原任务入口、模型兼容、恢复与整套 JVM 回归见[验收说明](maid-agent-loop-verification.md)。
