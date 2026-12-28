# Maid 统一主智能体循环验收

[循环契约](maid-agent-loop-contract.md) · [测试目录](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance) · [项目架构](architecture.md)

## 范围

- `ChatScreen` 使用 `ChatViewModel.agentLoopSource` 订阅统一主智能体的循环状态，并通过 `SubagentPanel` 与 `ApprovalConfirmationDialog` 展示子代理状态和统一审批请求。所有用户输入均由 `ChatViewModel.sendMessage` 进入 `ChatTaskDispatcher.submitMessage`（`submitInput` 指向同一统一路径），不再区分普通对话与任务模式。
- `ConversationTurn` 组合完整的 `AgentLoop`、`KoogModelProvider`、`LoopToolCatalog`（含 `KoogToolBridge`、`MemoryToolBridge`、`SubagentScheduler`）、会话级 `RunTaskResultStore`、上下文预算与界面状态，支持 `Yielding` 期间用户输入唤醒、瞬态自动重试、手动 `retrySession`、`resumeSession` / `dismissResume` 与可选快照持久化。
- [ChatEntryFixtures.kt](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ChatEntryFixtures.kt) 提供完整响应和流式帧两种 `ScriptedChatProvider`，协议测试通过 Ktor `MockEngine` 和内存字节通道读取模拟 SSE。记忆与 Dreaming 测试使用 JUnit 临时目录与内存驱动。未调用真实账号、外部模型或设备。
- 架构设计参考 LyraLab 的事件循环、异步任务协同、4 层记忆整理与会话恢复边界，Maid 保留自身的 Android 权限检查、安全策略、双角色模型路由与 Kotlin/Koog 适配实现。

## 聊天入口与统一主智能体验收矩阵

下列测试位于 [ChatEntryAcceptanceTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ChatEntryAcceptanceTest.kt)、[ChatRecoveryAcceptanceTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ChatRecoveryAcceptanceTest.kt)、[ConversationEntryTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/ConversationEntryTest.kt) 与 [MainAgentIntegrationTest](../app/src/test/java/top/aaa000111/maid/agent/MainAgentIntegrationTest.kt)。

| 场景 | 测试入口 | 可观察结果 |
| --- | --- | --- |
| 统一多轮对话 | `ChatEntryAcceptanceTest` | 空白输入被拒绝，多轮上下文按预算构建，回复保留模型和服务商元数据 |
| 并发错序与切换会话 | `ChatEntryAcceptanceTest` | 会话 A 挂起时拒绝重复提交，切到 B 并先完成 B，A 随后只写回 A，选中项仍为 B |
| 取消晚到 | `ChatEntryAcceptanceTest` | 停止旧请求后提交新输入，迟到的旧回包不写卡片或历史，旧停止按钮无法停止新任务 |
| 工具文本隔离 | `ChatEntryAcceptanceTest` | 带角色、工具名和审批字段的合成文本只进入工具结果，不触发另一条输入或调用 |
| 权限与旧审批隔离 | `ChatEntryAcceptanceTest` | 异会话无法确认，权限未满足时不执行受保护操作；重开磁盘副本后旧审批卡片无法批准新请求 |
| 流式失败与终止 | `ChatEntryAcceptanceTest`、`ProviderProtocolTest` | 失败前的增量不入历史；ChatGPT Responses 提前断流、仅有 `[DONE]`、正文与调用冲突均被拒绝，仅有效 `response.completed` 提交 |
| 中断重开与旧会话兼容 | `ChatRecoveryAcceptanceTest` | 工具执行中落盘副本恢复为中断且不自动重放；版本 2 旧会话无 `agentSnapshot` 也可正常加载 |
| 思考摘要作用域 | `ChatRecoveryAcceptanceTest` | 公开摘要仅在 `WaitingModel` 阶段可见，正文开始或结束时清除，不写入正式历史 |
| 统一主 AI 能力直连与 4 层记忆 | `MainAgentIntegrationTest` | 主智能体直接通过 `AgentLoop` 调用工具并使用 `LyraMemoryRuntime`（`<memory_context>` 注入、4 个记忆工具、完成轮次记录），无需独立规划层 |
| 自相似子代理与只读记忆 | `MainAgentIntegrationTest`、`SubagentSchedulerTest` | 子代理克隆完整主 AI 能力并更新 `SubagentPanel` 状态，深度/并发/配额/超时生效，禁止写记忆，父取消时级联取消并清理资源 |
| `Yielding` 唤醒、手动重试与统一审批 | `MainAgentIntegrationTest`、`ApprovalQueueTest` | `Yielding` 期间用户输入直接唤醒循环并保持后台任务运行；可重试失败后 `retrySession` 续跑；`ApprovalQueue` FIFO 序列化审批与取消 |

## 独立循环与高级特性验收矩阵

测试位于 [AgentLoopTest](../app/src/test/java/top/aaa000111/maid/agent/loop/core/AgentLoopTest.kt)、[AgentLoopAdvancedTest](../app/src/test/java/top/aaa000111/maid/agent/loop/core/AgentLoopAdvancedTest.kt)、[AgentLoopAcceptanceTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/AgentLoopAcceptanceTest.kt)、[YieldRecoveryAcceptanceTest](../app/src/test/java/top/aaa000111/maid/agent/loop/acceptance/YieldRecoveryAcceptanceTest.kt) 与 [KoogToolBridgeTest](../app/src/test/java/top/aaa000111/maid/agent/loop/tools/KoogToolBridgeTest.kt)。

| 场景 | 测试覆盖 | 可观察结果 |
| --- | --- | --- |
| 前台批次与顺序配对 | `AgentLoopAcceptanceTest`、`ForegroundToolBatchTest` | 乱序完成与拒绝项按原始调用顺序拼装，整批就绪后才续问一次，拒绝项保留错误标记 |
| 重复 `callId` 与缺失终态 | `AgentLoopAcceptanceTest`、`AgentLoopTest` | 重复或冲突 `callId` 永不进入审批或执行；流耗尽缺少终态事件时不释放工具 |
| `monitor` / `wait` / `yield` 与异步任务 | `AgentLoopAdvancedTest`、`RunTaskResultStoreTest` | 存在异步工具或任务时自动暴露保留控制工具；`yield` 按完成顺序收取就绪结果，支持用户新输入唤醒 |
| 瞬态自动重试与手动重试/恢复 | `AgentLoopAdvancedTest`、`AgentSnapshotCodecTest` | 未输出前的瞬态错误按指数退避自动重试；支持 `captureSnapshot` / `restoreSnapshot` / `resume` / `dismissResume` 且兼容旧版 v1 快照 JSON |
| 多模态 `ToolResult` 与 `<memory_context>` | `KoogToolBridgeTest`、`KoogModelProviderTest` | `DirectImageReadToolSet` 排空图片进入 `ToolResult.attachments` 并随当轮消息回传模型；`<memory_context>` 临时插入系统消息之后且不污染 `initialPrompt` |
| 4 层记忆与 Dreaming | `MemoryPrivacyTest`、`LyraMemoryStoreTest`、`MemoryContextAndToolsTest`、`DreamConsolidatorTest` | 覆盖隐私脱敏、L0–L3 原子发布与版本回滚、CJK 检索、`MemorySessionTracker` 污点追踪、前台抢占让出、二分隔离与重放 |

## 复现命令

在仓库根目录执行：

```bash
# 循环、子代理、工具桥接与验收测试
./gradlew :app:testDebugUnitTest \
  --tests 'top.aaa000111.maid.agent.loop.*' \
  --tests 'top.aaa000111.maid.agent.MainAgentIntegrationTest'

# 4 层记忆与 Dreaming 测试
./gradlew :app:testDebugUnitTest --tests 'top.aaa000111.maid.memory.*'

# 双角色模型配置与迁移测试
./gradlew :app:testDebugUnitTest --tests 'top.aaa000111.maid.provider.*'

# 完整 JVM 单元测试与 Debug APK 构建
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

## 最近一次完整集成验证记录

在统一主智能体、双角色模型、完整 `AgentLoop`、自相似子代理与 4 层记忆系统合入 `main` 分支后，执行了以下自动检查：

| 检查 | 结果 |
| --- | --- |
| Debug APK 构建（`:app:assembleDebug`） | `BUILD SUCCESSFUL` |
| 完整 JVM 单元测试（`:app:testDebugUnitTest`） | `BUILD SUCCESSFUL`，426 / 426 项全部通过，0 失败、0 跳过 |
| 模块专项覆盖 | 含 `agent.loop.*`（159 项）、`memory.*`（20 项）、`provider.*`、`MainAgentIntegrationTest` 及全部已有业务回归测试 |

测试报告位于 `app/build/test-results/testDebugUnitTest/`。

## 未验证范围

以上验证均在 JVM 单元测试与 Debug 编译打包环境下完成。尚未在 Android 真机或模拟器上运行设备端测试、点击真机 Compose 界面（含 `SubagentPanel` / `ApprovalConfirmationDialog` 布局）、验证系统杀进程恢复、平台 URI 授权、真实云端模型协议差异、Shizuku/Root/无障碍/虚拟显示器权限后端、PRoot 终端或端侧 LiteRT GPU 推理。
