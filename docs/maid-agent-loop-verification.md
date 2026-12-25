# Maid 普通对话循环验收

[循环契约](maid-agent-loop-contract.md) · [测试目录](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance) · [原有聊天路径](architecture.md)

## 范围

- `ChatScreen` 默认使用 `ChatViewModel.agentLoopSource`。普通发送由 `sendMessage` 进入 `ChatTaskDispatcher.submitMessage`，任务由 `sendTaskMessage` 进入 `submitInput`。入口测试从这两个调度器方法驱动真实的 `ChatSession`、`ChatAgentManager`、`ChatAgent` 和会话存储。普通对话从接受输入起就按 `sessionId`、`runId` 停止，原任务保留 `stopSession`。
- `ConversationTurn` 组合 `AgentLoop`、`KoogModelProvider`、上下文预算和界面状态。归档检索使用 `GuardedToolExecutor`，只允许经单次确认的本会话历史查询。纯文本任务的 `RunTaskResultStore` 与独立快照文件只用于合成等待及恢复测试。生产会话使用原 JSON 的可选字段。
- [ChatEntryFixtures.kt](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ChatEntryFixtures.kt) 提供完整响应和流式帧两种 `ScriptedChatProvider`，并用 `TextFixture` 统计调用。协议测试通过 Ktor `MockEngine` 和内存字节通道读取模拟 SSE。记忆和会话测试使用 JUnit 临时目录，检索使用 `InMemoryChatRagStore`。未调用真实账号、外部模型或设备。
- 只读参考 LyraLab 的 `Desktop/src/agent/{agentState.hpp,agent.cpp,agentTasks.cpp,agentSnapshot.cpp,contextBuilder.hpp}`。对照 `tests/agent_state.cpp` 的 `verifyAgentIsolation`、`verifyUnexecutedCalls`、`verifyCallResultPairs` 和 `verifyBatchedYield` 检查会话归属、畸形批次、结果配对和一次领取。对照 `tests/session_resume.cpp` 检查旧 ID 和未完成任务的中断状态。Maid 保留原有权限检查和模型配置，恢复后由用户发起新的输入。未复制 C++ 实现。

## 聊天入口验收矩阵

下列方法位于 [ChatEntryAcceptanceTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ChatEntryAcceptanceTest.kt) 与 [ChatRecoveryAcceptanceTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ChatRecoveryAcceptanceTest.kt)。等待条件使用协程信号和会话流，超时只用于发现挂起。

| 场景 | 测试方法 | 可观察结果 |
| --- | --- | --- |
| 普通多轮 | `followUpSeesExactlyOnePreviousExchangeAndKeepsModelMetadata` | 空白输入被拒绝，第二问只带一次首轮上下文，回复保留模型和服务商 |
| 并发错序与切换会话 | `switchedSessionCanFinishFirstWithoutStealingTheEarlierReply` | A 挂起时拒绝重复提交，切到 B 并先完成 B，A 随后只写回 A，选中项仍为 B |
| 取消晚到 | `stoppedProviderReturningLateCannotCommitOrClearItsReplacement` | 通过 `confirmStop` 停止旧请求，新输入提交后旧回包才到。旧回复不写卡片或历史，旧停止按钮无法停止新任务 |
| 工具文本隔离 | `toolTextRemainsAResultAndCannotSubmitAnotherCallOrUserInput` | 带角色、工具名和审批字段的合成文本只进入工具结果，不触发另一条输入或调用 |
| 权限未满足 | `confirmationWithoutPrivilegeDoesNotRunProtectedTextRead` | 异会话无法确认，原会话确认后仍按空权限重检，受保护读取次数为零 |
| 旧授权卡片隔离 | `restoredPermissionCardCannotApproveAnotherTextRead` | 重开等待确认时的磁盘副本，旧请求不重放。旧卡片的模拟权限重检即使匹配，新请求仍等待单独确认，拒绝后读取次数为零 |
| 流式失败和终止 | `failedStreamCannotCommitPreviewAndNextStreamCommitsOnlyOnce` | 失败前的增量不入历史，下一次流的增量和完成事件只形成一条最终回复。两次模拟 ChatGPT 请求均保留模型 ID 和 `reasoning.effort` |
| 中断重开 | `openingDiskSnapshotTakenDuringToolDoesNotReplayOrResumeIt` | 工具执行中关闭临时存储后让原请求完成。使用新调度器重开副本，`restoreAgentSnapshot` 与界面均显示中断，不能停止。下一问只带已完成历史，工具总计执行一次 |
| 旧会话兼容 | `legacySessionOpensWithoutLoopMetadataOrLiveStream` | 版本 2 文件没有循环字段也可加载，保留旧消息 ID、停止流式展示，显式新输入才请求模型 |

### 接线后的专项验收

[ConversationEntryTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ConversationEntryTest.kt) 和 [ConversationHistoryEntryTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ConversationHistoryEntryTest.kt) 覆盖下列边界。

| 场景 | 验收内容 |
| --- | --- |
| 流式期间保存和重开 | 预览不落盘，运行副本恢复为中断。完成后助手卡片、两条历史和空闲标记同时可见。损坏或跨会话元数据不影响原卡片 |
| 就绪检查期间停止 | 运行编号已存在。错误编号无效，取消后的迟到错误不能写入下一轮 |
| 问答过期 | 调度前关闭已有提问，延迟到达的回答不会启动新任务。正常回答继续投递 |
| 取消、断流和异常 | 模型取消、EOF、长度截断及模拟异常均不提交预览、不泄漏原始异常、不自动重发 |
| 路径隔离 | 普通请求即使返回旧工具名也不会调用它。用户明确发送任务可调用同一合成工具 |
| 预算、人格和附件 | 裁剪仅影响请求副本，超出预算的当前输入在发送前失败。保留人格、当前附件引用和可直接解析的图片 |
| 长期记忆 | 打开记忆时只有完整回答进入抽取，新会话可以加载保存的合成偏好 |
| 检索批准与范围 | 同一关键词存在于两段对话中。精确批准后只查询当前会话的归档，检索正文保持工具角色 |
| 拒绝与停止 | 错误会话或请求 ID、拒绝、非法参数、隐藏格式字符和旧批准均不访问索引。等待期间停止并恢复不会再次执行 |

`ChatRecoveryAcceptanceTest.visibleSummaryIsScopedToWaitingModelAndOnlyTheFinalTextIsSaved` 在连接保持打开时逐帧输入摘要、正文和结束事件，核对角色强度、摘要清除及磁盘历史。[ProviderProtocolTest](../app/src/test/java/top/aaa000111/maid/agent/loop/provider/ProviderProtocolTest.kt) 验证 Responses 提前结束、冲突正文和调用、正常回显、模型取消及共享绑定的摘要隔离。

## 独立循环验收矩阵

测试位于 [AgentLoopAcceptanceTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/AgentLoopAcceptanceTest.kt) 与 [YieldRecoveryAcceptanceTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/YieldRecoveryAcceptanceTest.kt)。这些用例从实际的事件循环和适配器读取结果，不以模拟模型的最终文案代替执行次数、状态和消息配对断言。

| 场景 | 测试方法 | 可观察结果 |
| --- | --- | --- |
| 前台批次与拒绝 | `reversedBatchAndRefusalMakeOneOrderedContinuation` | 首个调用等待审批，第二个先完成，第三个拒绝执行。等到整批就绪才续问一次，结果按原调用顺序返回，拒绝项保留错误标记 |
| 重复 callId | `duplicateBatchOrConflictingProviderIdsNeverReachApproval` | 直接输入重复批次、流式重复调用、完整回复中同一 ID 对应冲突参数，均不进入审批或执行 |
| 流式终态 | `missingEndCannotReleaseToolAndFirstEndStopsCollection` | 模拟的 Koog 帧流在工具请求后耗尽，缺少 `End` 时不会执行。新流首个 `End` 生效，此后的文本被丢弃 |
| 取消与新轮 | `staleEventsAndPreviousStopButtonCannotAffectNewRun` | 新运行收到旧运行的增量、完成和取消事件，预览与最终结果均只属于新运行，旧 runId 无法停止它 |
| 模拟 yield 与恢复 | `yieldCollectsReadyTextsOnceWhileRestoredCopyStaysInterrupted` | 合成任务按 A、B、C 登记，先后完成 B、A。一次领取只得到 B、A，重复结果无效，C 仍等待。磁盘副本只保留中断记录，不影响原运行或触发新工具 |

前台批次按**调用顺序**配对，yield 按**完成顺序**收取当前就绪的结果。yield 用例由测试宿主登记文本事件并显式传递任务状态，未创建后台任务。原 Manager 的可重复等待语义保持独立。模拟权限不足覆盖原会话的再次检查，显式批准与拒绝覆盖新执行器的 `UserToolApproval`，两种路径均只接触测试文本。

## 离线复现

在缓存好依赖的仓库根目录执行。每条命令使用共享锁，并将 Gradle worker 限制为两个。

```bash
flock /tmp/maid-agent-gradle.lock ./gradlew --offline --max-workers=2 --console=plain :app:testDebugUnitTest --rerun \
  --tests 'top.aaa000111.maid.agent.loop.*' \
  --tests 'top.aaa000111.maid.chat.*' \
  --tests 'top.aaa000111.maid.agent.ChatAgentTest' \
  --tests 'top.aaa000111.maid.provider.*' \
  --tests 'top.aaa000111.maid.rag.*'

for pass in 1 2 3 4 5; do
  flock /tmp/maid-agent-gradle.lock ./gradlew --offline --max-workers=2 --console=plain --quiet :app:testDebugUnitTest --rerun \
    --tests 'top.aaa000111.maid.agent.loop.acceptance.*' \
    --tests 'top.aaa000111.maid.agent.loop.core.*' \
    --tests 'top.aaa000111.maid.agent.loop.guard.*' \
    --tests 'top.aaa000111.maid.agent.loop.tasks.*' || break
done

flock /tmp/maid-agent-gradle.lock ./gradlew --offline --max-workers=2 --console=plain :app:testDebugUnitTest --rerun
flock /tmp/maid-agent-gradle.lock ./gradlew --offline --max-workers=2 --console=plain :app:assembleDebug :app:lintDebug
apksigner verify --verbose app/build/outputs/apk/debug/app-debug.apk
sha256sum app/build/outputs/apk/debug/app-debug.apk
```

## 验证记录

2026-12-24 UTC 在本机 `fd5e332` 的共享工作树验证。首次独立验收时，入口基线 9 项及当时的循环测试 121 项通过。第二阶段接线前重新运行完整 JVM 测试作为本次比较基线。数字按每次执行后的 JUnit XML 统计，后续 Gradle 测试会覆盖同一报告目录。

| 检查 | 本次结果 |
| --- | --- |
| 接线前完整 JVM | 68 个测试类，394 项通过，含 125 项循环测试 |
| 接线后相关回归 | 37 个测试类，254 项通过 |
| 并发和入口重复检查 | 68 项连续执行 5 轮，全部通过，包含 26 项验收测试 |
| 接线后完整 JVM | 70 个测试类，410 项通过，含 20 个循环测试类的 141 项，失败、错误和跳过均为零 |
| Debug APK | 构建成功，版本 0.4.0，628291518 字节，APK v2 签名通过 |
| Lint | 0 个错误、93 个警告、2 个提示。与接线前已有 XML 报告按级别、规则 ID、消息和文件比较，未增减 |

产物为 `app/build/outputs/apk/debug/app-debug.apk`，本次 SHA-256 为 `8fa0ba144f0d1faf7d21306ba4b3473a49a044ba84f48f199521b255f05a0696`。已用 `javap -p -c` 核对 Debug 编译产物的 Compose 回调与 ViewModel 分流，检查 DEX 中的调度器、模型适配器与循环类，并比对 APK 中两份新提示词与源码一致。测试报告位于 `app/build/test-results/testDebugUnitTest/`，Lint 报告位于 `app/build/reports/lint-results-debug.html`。编译期间已有的 Planner 测试类型检查和 JDK 原生库访问警告不影响本次结果。

## 第二阶段文件范围

下表中 Kotlin 生产包相对于 `app/src/main/java/top/aaa000111/maid/`，测试包相对于 `app/src/test/java/top/aaa000111/maid/`。独立组件的其余文件沿用第一阶段工作树。

| 范围 | 文件 |
| --- | --- |
| `agent/` | `ChatAgent.kt`、`ChatAgentManager.kt` |
| `agent/loop/` | `ConversationTurn.kt`、`ConversationHistory.kt`、`ConversationPrompt.kt`、`core/AgentLoop.kt`、`presentation/AgentLoopUiSnapshot.kt`、`persistence/ChatSessionSnapshotAdapter.kt`、`persistence/README.md`、`provider/KoogModelProvider.kt`、`provider/ModelResponse.kt`、`provider/README.md` |
| `chat/` | `ChatBackgroundRuntime.kt`、`ChatSession.kt`、`ChatSessionRepository.kt`、`ChatViewModel.kt`、`ChatScreen.kt`、`ChatInputBar.kt`、`ChatStatusCards.kt` |
| `provider/` | `ChatGptResponsesPromptExecutor.kt`、`ModelReasoning.kt` |
| `app/src/main/` | `res/values/strings.xml`、`resources/prompts/chat/conversation.md`、`resources/prompts/chat/conversation_attachments.md` |
| 测试 `agent/loop/` | `core/AgentLoopTest.kt`、`provider/ProviderProtocolTest.kt`、`acceptance/ChatEntryFixtures.kt`、`acceptance/ChatEntryAcceptanceTest.kt`、`acceptance/ChatRecoveryAcceptanceTest.kt`、`acceptance/ConversationEntryTest.kt`、`acceptance/ConversationHistoryEntryTest.kt` |
| 文档 | `README.md`、`docs/usage.md`、`docs/architecture.md`、`docs/agent_managers.md`、`docs/llm_provider.md`、`docs/maid-agent-loop-contract.md`、`docs/maid-agent-loop-verification.md` |

## 未验证范围

JVM 从调度器的实际生产方法进入。没有安装 APK、点击 Android 真机界面或运行设备测试。未验证真机 Compose 布局、系统杀进程、平台 URI 授权、SQLite、真实模型协议差异、系统权限弹窗及设备能力。未使用真实账号或外部 API。旧任务仍走原权限与安全检查，本次没有执行真实设备、网络或后台控制任务。
