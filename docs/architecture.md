# 架构与代码导航

[返回 README](../README.md) · [开发指南](development.md)

本文描述当前代码的职责划分。包目录均相对于 `app/src/main/java/top/aaa000111/maid/`。

## 总体结构

```mermaid
flowchart TD
    Application[MaidApplication] --> Runtime[AppRuntime]
    UI[ChatScreen / ChatViewModel] --> Dispatcher[ChatBackgroundRuntime / ChatTaskDispatcher]
    Dispatcher --> Session[ChatSession]
    Dispatcher --> ChatManager[ChatAgentManager]
    Dispatcher --> Approval[ApprovalQueue]
    ChatManager --> Chat[ChatAgent]
    Session --> Store[ChatSessionRepository / 附件存储]
    Chat --> Loop[ConversationTurn / AgentLoop]
    Loop --> Adapter[KoogModelProvider / ChatContextBuilder]
    Adapter --> Providers[LlmProviderRegistry / PromptExecutor]
    Chat --> Memory[LyraMemoryRuntime / DreamConsolidator]
    Loop --> Catalog[LoopToolCatalog / KoogToolBridge / MemoryToolBridge]
    Catalog --> Subagent[SubagentScheduler / ManagedSubagentRuntime]
    Catalog --> DeviceManager[DeviceActionAgentManager]
    Catalog --> LinuxManager[ProotLinuxAgentManager]
    Catalog --> DisplayManager[VirtualDisplayAgentManager]
    Catalog --> ResearchManager[ResearchAgentManager]
    Catalog --> BrowserManager[BrowserUseAgentManager]
    Catalog --> ExtraTools[ImageGen / ScheduledTask / AlarmClock / Skills / Vision]
    DeviceManager --> Device[DeviceActionAgent]
    Device --> Tools[AndroidToolsetDispatcher / PrivilegeBackend]
    LinuxManager --> Linux[ProotLinuxAgentLifecycleManager / ProotLinuxAgent]
    Linux --> Proot[TermuxProotRuntime / ProotConnection]
    ResearchManager --> Research[ResearchAgent]
    Research --> Search[SearchEngineRouter / WebPageFetcher]
    Chat --> Binding[AppRuntime 双角色模型绑定]
    Binding --> Providers
```

图中展示主要调用方向，未展开全部视觉、授权与配置依赖。

## 启动与运行态

入口是 [MaidApplication.kt](../app/src/main/java/top/aaa000111/maid/MaidApplication.kt)。它调用 `AppRuntime.init`，刷新 Shizuku 状态，并在 IO 协程中同步模型执行器、TinyModel 与搜索配置。独立 IO 协程调用 `AppRuntime.prepareSearchAtStartup`，使用固定本机配置，安装缺失的 SearXNG 并启动；安装失败保留管理器错误状态，下次应用进程启动重试。

[AppRuntime.kt](../app/src/main/java/top/aaa000111/maid/runtime/AppRuntime.kt) 是应用级运行态组合入口，负责仓储与管理器初始化、双角色模型绑定与缓存（`mainExecutor`、`visionExecutor`）、自动多模态判定、`LyraMemoryRuntime` 生命周期与 Dreaming 驱动绑定、端侧模型、搜索共享实例及资源释放。当前采用显式初始化、仓储单例与可注入依赖的组合方式；新功能应先沿用这些边界。

## 统一主智能体与事件循环

Maid 采用单一统一主智能体（`ChatAgent`），通过 [ConversationTurn](../app/src/main/java/top/aaa000111/maid/agent/loop/ConversationTurn.kt) 驱动基于 LyraLab 设计的完整 [AgentLoop](../app/src/main/java/top/aaa000111/maid/agent/loop/core/AgentLoop.kt)。所有用户对话与后台定时任务都走同一条主循环。

| 入口 | 职责 |
| --- | --- |
| `MainActivity.kt` | 主界面入口 |
| `chat/ChatScreen.kt` | Compose 聊天界面、`ApprovalConfirmationDialog` 与可折叠 `SubagentPanel` |
| `chat/ChatViewModel.kt` | 输入状态、当前会话选择、子代理取消、失败重试与中断恢复控制 |
| `chat/ChatBackgroundRuntime.kt` | 应用级任务调度器（`ChatTaskDispatcher`）、会话列表、统一审批队列与后台执行状态 |
| `chat/ChatSession.kt` | 单会话状态、上下文、消息、会话级 `RunTaskResultStore`、子代理状态流与工具交互 |
| `chat/ChatSessionRepository.kt` | 会话快照与恢复 |
| `chat/ToolCallStatusTracker.kt` | 工具执行状态跟踪 |
| `agent/loop/ConversationTurn.kt` | 单轮执行控制：流式状态同步、思考摘要、`Yielding` 唤醒、子代理观察、快照与重试/恢复 |
| `agent/loop/core/` | 单消费者 `AgentLoop`、动态 `LoopToolCatalog`、自动保留工具（`monitor`/`wait`/`yield`）、瞬态重试与孤儿调用闭合 |
| `agent/loop/provider/`、`agent/loop/context/` | `KoogModelProvider`、`ModelInput`（含瞬态 `<memory_context>` 注入与多模态工具回传）、`ChatContextBuilder` 与上下文预算 |
| `agent/loop/tools/` | `KoogToolBridge`（含自动排空 `DirectImageReadToolSet` 图片到 `ToolResult.attachments`）与 `MemoryToolBridge` |
| `agent/loop/guard/`、`agent/loop/batch/` | 统一 FIFO `ApprovalQueue`、`GuardedToolExecutor` 与前台工具批次 `ForegroundToolBatch` |
| `agent/loop/tasks/` | 会话级多运行异步任务存储 `RunTaskResultStore` |
| `agent/loop/subagent/` | `SubagentScheduler`、`SubagentConfig`、`SubagentUiState` 与 `AgentLoopSubagentRuntime` |
| `agent/loop/persistence/`、`agent/loop/presentation/` | 会话快照字段（含 `readyTasks`/`resumePending`/`canRetry`）与 `AgentLoopUiSnapshot` 界面投影 |

一次用户输入由 `ChatViewModel.sendMessage` 提交给 `ChatTaskDispatcher.submitMessage`（`submitInput` 指向同一统一入口）。当会话正处于 `AgentPhase.Yielding` 时，新输入可直接通过 `wakeWithInput` 唤醒循环（注入 `{"status":"user_input"}`）而不中断后台异步任务。调度器通过 `ChatAgentManager` 运行 `ChatAgent`，将结果写回会话状态，UI 通过 Flow 观察变化。调度器拥有独立的作用域与线程池，不依赖某个 Activity 或 ViewModel 的存活；切换会话不会取消其他会话任务。

主智能体直接在其 `LoopToolCatalog` 上挂载全部核心能力：

- **会话输出与权限**：`ChatSession`（`output` / `sendFileCard`）、`ToolsetPermissionToolSet`
- **子能力 Manager**：`DeviceActionAgentManager`、`ProotLinuxAgentManager`、`VirtualDisplayAgentManager`、`ResearchAgentManager`、`BrowserUseAgentManager`、`ImageGenAgentManager`
- **系统与技能工具**：`ScheduledTaskToolSet`、`AlarmClockToolSet`、`SkillToolSet`（配 `taskSkillGuidance`）
- **视觉能力**：按自动多模态路由选择 `DirectImageReadToolSet`（`readImage`）或 `VisionToolSet`（`analyzeImage`）
- **记忆工具**：`MemoryToolBridge` 桥接的 4 个主记忆工具（`memory_search`、`memory_read`、`memory_remember`、`memory_forget`）
- **自相似子代理与异步控制**：`SubagentScheduler`（`subagent_run`、`subagent_cancel`）与 `AgentLoop` 在存在异步工具或任务时自动暴露的 `monitor` / `wait` / `yield`

`location/LocationContext.kt` 提供 `getCurrentLocationInfo(context)`，读取前台定位权限下的近期位置或限时单次定位，并返回位置与时间字符串。`ChatAgent` 在构建系统提示时通过 `AppRuntime.getCurrentLocationInfo()` 追加该快照，固定说明来自 `prompts/chat/location_context.md`；不注册持续位置监听、不单独持久化位置。

后台运行是进程内生命周期能力，不保证 Android 杀进程后未完成的任务自动续跑。持久化会话恢复后可由用户在界面显式触发恢复（`resumeSession`）或忽略（`dismissResume`），不会在打开会话时自动重放工具。

文件与图片通过 `SessionAttachmentStorage`、`UriFileTransfer` 等组件处理。会话存储变化需要同时考虑消息、模型历史、附件引用和恢复兼容性。

## 自相似子代理（`agent/loop/subagent/`）

主智能体可通过异步工具 `subagent_run` 派生自相似子代理，或通过前台工具 `subagent_cancel` 取消正在运行的子代理。`ChatAgent` 内的 `ManagedSubagentRuntime` 基于 `AgentLoopSubagentRuntime` 为每个子代理构建完整克隆：

- **能力同构**：拥有独立的 `AgentLoop`、模型绑定、自动多模态视觉路由以及全部工具能力，并可在 `depth + 1 < config.maxDepth` 时继续嵌套派生下一级子代理。
- **防护边界**：默认 `SubagentConfig` 限制最大深度 `maxDepth = 2`、最大并发 `maxConcurrent = 3`、单次父运行最大请求数 `maxRequestsPerRun = 8`、提示词上限 `8,192` 字符、结果上限 `12,000` 字符、执行超时 `15` 分钟、默认工具轮次 `32`（上限 `64`）。
- **记忆只读与资源清理**：子代理可读取 `<memory_context>` 及只读记忆工具（`memory_search`、`memory_read`），禁止挂载写记忆工具（`memory_remember`、`memory_forget`），完成后也不调用 `recordCompletedRun`。父运行取消或退出时自动级联取消所有子代理，并在 `finally` 中调用 `close()` 释放子代理持有的 Manager 与虚拟显示器。
- **界面可见性**：`SubagentScheduler.subagents` 推送 `List<SubagentUiState>` 到 `ChatSession`，由 `ChatScreen` 中的可折叠 `SubagentPanel` 展示进度并支持逐项停止（`cancelSubagent`）。

## 4 层记忆与后台 Dreaming（`memory/`）

`top.aaa000111.maid.memory` 实现了参考 LyraLab 设计的 4 层本地长期记忆与后台整理系统，存储在 `filesDir/maid_memory/`：

| 层级 / 组件 | 持久化位置与职责 |
| --- | --- |
| **L0 原始交互日志（`RecordQueue`）** | `records.jsonl` 与 `records.retry.jsonl`：对话完成后写入脱敏投影（工具输出截断至 4096 B、省略记忆工具正文），带 `fsync` 与尾行截断恢复 |
| **L1 显式记忆收件箱（`notes/inbox.jsonl`）** | 存放主智能体通过 `memory_remember` 主动记下的即时笔记，支持先写即查并由 Dreaming 合并入 Wiki |
| **L2 版本化 Markdown Wiki（`LyraMemoryStore`）** | `current.json`、`muted.json` 与 `versions/rev-XXXXXX/{MEMORY.md, manifest.json, snapshot.json, pages/<id>.md}`：最多保留 8 个历史版本（`MAX_RETAINED_REVISIONS = 8`），原子临时目录暂存并切换 `current.json`，支持 CAS 发布、按版本回滚与级联遗忘 |
| **L3 核心索引与瞬态上下文（`MemoryContextFormatter`）** | `MEMORY.md` 携带全局 Wiki 索引（`<!-- Maid:wiki-index -->`，上限 4096 B）；每轮运行前通过 `pinContext` 固定快照并生成瞬态 `<memory_context>`（限 200 行与 25,600 UTF-8 字节），由 `ModelInput` 临时插在系统提示之后，不改写持久化对话历史 |

核心运行与安全边界：

- **运行态入口（`LyraMemoryRuntime`）**：由 `AppRuntime.init` 初始化并绑定 `KoogDreamLlmDriver`（默认 `DreamSchedule.IDLE`）。提供策略切换（`recording`/`useMemory`/`dreaming`）、前后台忙闲标记（`setForegroundBusy`/`markUserActivity`）、立即整理（`triggerDreamNow`）、状态流 `status: StateFlow<DreamStatus>`、版本检查与回滚以及清空记忆（`clearAllMemory`）。
- **记忆作用域与污点追踪（`MemoryModels.kt`、`MemorySessionTracker.kt`）**：支持 `GLOBAL` / `PROJECT` / `WORKSPACE` / `AGENT` 作用域与访问控制（`MemoryAccess`），追踪本轮接触的记忆作用域以确定默认写入作用域，检索支持关键词、中文 CJK 二元组回退与 1 跳 `related` 链接加权。
- **隐私脱敏（`MemoryPrivacy.kt`）**：`redactMemoryText` / `redactMemoryJson` 在写入日志、笔记和 Wiki 前自动脱敏 PEM 私钥、鉴权与 Cookie 请求头、中英文敏感键值对（如密码/口令/密钥/令牌）、`Bearer`/`sk-`/`gh*`/`github_pat_`/`AIza`/`xox*`/JWT 与 `user:pass@` 凭据。
- **工具集合（`LyraMemoryTools.kt`）**：主智能体暴露 4 个工具（`memory_search`、`memory_read`、`memory_remember`、`memory_forget`；子代理仅 `readOnly = true` 的前两个）；后台 Dreaming worker 拥有 9 个专用工具（`memory_search`、`memory_read`、`memory_list`、`memory_create`、`memory_update`、`memory_delete`、`inbox_list`、`record_list`、`record_read`）。
- **后台整理引擎（`DreamConsolidator.kt`）**：预暂存收件箱笔记、单分区批处理、前台对话到来时主动让出（`foregroundPriority`）而不消耗重试次数、指数退避，以及出错时的二分隔离（bisect + quarantine + replay）。

## MaidLang 脚本核心

`:app` 编入 [MaidLang 的 Kotlin 核心](../third_party/maidlang/README.md)，可在应用内解析脚本、解释 AST 或编译字节码（含 `BytecodeFile` 编解码）并在 VM 执行。应用级单例 [MaidLangNativeRegistry](../app/src/main/java/top/aaa000111/maid/runtime/MaidLangNativeRegistry.kt) 预注册内置 Android 工具集对应的原生函数（记录所属 `toolsetId` 与候选可用权限组）、维护权限组配置与 `external fun` 声明，并通过单次 `lexer` 扫描实现源码缺失工具集检查（`check`），可按需向 `Interpreter` 与 `VM` 提供隔离的 `NativeRegistry` 快照。

## 系统任务调度

- [AlarmScheduler](../app/src/main/java/top/aaa000111/maid/runtime/AlarmScheduler.kt) 按墙钟时间安排一次系统广播。调用方传入应用内已在 Manifest 注册的接收器、稳定 ID 和可选参数。同一接收器和 ID 可替换或取消，接收器可从 `EXTRA_ALARM_ID` 读取 ID。系统可能延迟投递，设备重启后需重新登记。接收器宜声明为不导出，耗时工作可交给 WorkManager。
- [WorkScheduler](../app/src/main/java/top/aaa000111/maid/runtime/WorkScheduler.kt) 按名称提交一次性或周期性 `WorkRequest`，也可观察或取消。调用方在请求中声明 Worker、参数和执行约束，重试由 Worker 返回结果配置，冲突策略由调用方选择。WorkManager 负责持久化和系统重调度，周期任务的最短间隔为 15 分钟。
- [MaidLangTaskStore](../app/src/main/java/top/aaa000111/maid/runtime/MaidLangTaskStore.kt) 负责编译 MaidLang 源码（自动补充未显式声明的内置原生函数 `external fun` 声明并校验权限）、以 `.mlbc` 字节码 + `.json` 元数据持久化到私有目录并返回 `taskId`，以及按 `taskId` 在权限过滤后的 MaidLang VM 中执行。
- [ScheduledTaskExecution.kt](../app/src/main/java/top/aaa000111/maid/runtime/ScheduledTaskExecution.kt) 提供统一的两种触发载荷（启动带提示词的新对话会话、按 `taskId` 执行已编译 MaidLang 脚本）、[ScheduledTaskExecutor](../app/src/main/java/top/aaa000111/maid/runtime/ScheduledTaskExecution.kt)、[ScheduledTaskWorker](../app/src/main/java/top/aaa000111/maid/runtime/ScheduledTaskExecution.kt) 与不导出的 [ScheduledAlarmReceiver](../app/src/main/java/top/aaa000111/maid/runtime/ScheduledTaskExecution.kt)（收到广播后立即移交 WorkManager 异步执行）。
- [ScheduledTaskToolSet](../app/src/main/java/top/aaa000111/maid/agent/ScheduledTaskToolSet.kt) 将 `makeTask`、内置声明/已编译任务查询以及 AlarmManager / WorkManager 定时调度与取消暴露为 Koog `@Tool`，直接挂载在 `ChatAgent`（及其自相似子代理）。

## Agent Manager 与调用生命周期

子能力 Agent 的工具入口由对应 Manager 持有，统一继承实现 ToolSet 的 `AgentManager`。基类仅在内存中保存 `taskId → Deferred<String>`，具体 `@Tool` 提交闭包后返回 ID，等待工具按 ID 返回结果；不设额外控制器、全局生命周期登记或结果淘汰。具体 API、实例边界和测试见 [Agent Manager 文档](agent_managers.md)。

## Agent 职责

| Agent / 管理器 | 职责与边界 |
| --- | --- |
| `ChatAgent` | 统一全能主智能体，驱动 `AgentLoop`、管理 4 层长期记忆读写与子代理派生 |
| `DeviceActionAgent` | 调用 Android 工具并结合安全配置拦截敏感操作 |
| `ProotLinuxAgent` / `ProotLinuxAgentLifecycleManager` | Linux 任务、专用终端与文件 I/O 生命周期 |
| `VirtualDisplayAgent` / `VirtualDisplayAgentManager` | 独立受信任虚拟显示器上的应用启动、UI 树读取、截图分析与输入注入 |
| `ResearchAgent` | 分类检索、网页阅读和调研结果收集 |
| `BrowserUseAgent` / `BrowserUseAgentManager` | 离屏无头 WebView 标签页导航、交互、HTML 检索与画面分析 |
| `VisionToolSet` / `DirectImageReadToolSet` | 独立视觉分析（`ModelRole.VISION`）或原生多模态图片输入（`MAIN == VISION`） |

`ChatAgent`、`DeviceActionAgent`、`ProotLinuxAgent`、`VirtualDisplayAgent`、`ResearchAgent` 与 `BrowserUseAgent` 的文本/推理绑定均使用 `ModelRole.MAIN`；视觉路由由 `AppRuntime.shouldUseDirectMultimodalVision()` / `isMainModelSameAsVisionModel()` 统一判断：仅当 `ModelRole.MAIN` 与 `ModelRole.VISION` 指向完全相同的完整模型选择时走原生多模态直接传图，否则由绑定 `ModelRole.VISION` 的 `VisionToolSet` 执行独立视觉分析。

默认系统提示及固定指导片段位于 `app/src/main/resources/prompts/`，通过 `prompt/PromptResources.kt` 读取并缓存；动态模型、权限与会话内容仍由现有组装方法提供。编辑入口和验证方式见[固定提示词管理](prompts.md)。

## Provider 与模型角色

[ModelConfig.kt](../app/src/main/java/top/aaa000111/maid/provider/ModelConfig.kt) 定义两种模型角色：

| 角色 | 键前缀 | 用途 |
| --- | --- | --- |
| `ModelRole.MAIN` | `main` | 普通模型：主智能体对话、任务执行、工具调用、子代理与 Dreaming 整理 |
| `ModelRole.VISION` | `vision` | 视觉模型：图像与屏幕理解；与普通模型选择一致时自动改用普通模型原生多模态 |

`ModelConfigRepository` 与 `ModelConfigGroup` 保留对旧版配置键的向后兼容读取迁移，写入时统一输出 `main` / `vision` 键并清理旧键。

`LlmProvider` 描述服务商及鉴权方式；`LlmProviderRegistry` 处理可用性、执行器创建和模型适配；`ModelConfigRepository` 保存角色选择。API Key 管理列表与模型选择列表不相同，ChatGPT OAuth 不属于 API Key 服务商。

`AppRuntime.resolveModelBinding` 按候选角色解析配置并检查服务商可用性，缓存键关联服务商、自定义端点及模型。凭据失效时需要淘汰对应缓存，不能只更新设置界面。

`ChatGptAuth.kt` 与 `ChatGptResponsesPromptExecutor.kt` 分别处理 ChatGPT 登录会话和 Responses 请求执行。新增服务商时参考[接入指南](llm_provider.md)，并检查现有协议解析测试。

## Android 工具与权限

代码位于 `androidtool/`、`shizuku/` 与 `accessibility/`。

- `AndroidToolSet.requiredPrivileges` 声明支持的权限集合：默认满足其中任意一项即可；空集合表示无需特殊权限。
- `DefaultAndroidToolSets` 注册内置工具集，覆盖输入、按键、音量、手机系统闹钟（`AlarmClockToolSet`，基于 Android `AlarmClock` Intent）、屏幕、Shell、应用、窗口、Root 系统、设备策略、文件、使用情况与系统设置。
- `AlarmClockToolSet` 同时独立挂载到 `ChatAgent`，供直接调用手机自带时钟应用设置闹钟/倒计时、查看列表及关闭/延后响铃闹钟。
- `AndroidToolsetDispatcher` 按权限分发工具，具体执行通过现有后端处理。
- `ToolsetPermissionToolSet` 与会话授权流程配合；工具集可注册不意味着其中每种操作都具备相同后端能力。
- Shizuku 的 Binder 与 UserService 细节见 [Shizuku 文档](shizuku.md)。

新增工具应继续走权限声明、动态注册与执行时校验，避免在 UI 或模型提示词中代替真实权限检查。

[VirtualDisplayManager](../app/src/main/java/top/aaa000111/maid/display/VirtualDisplayManager.kt) 管理使用指定 Surface 的虚拟显示器。无头浏览器复用其私有显示器。主智能体（及其子代理）可直接委托 [VirtualDisplayAgentManager](../app/src/main/java/top/aaa000111/maid/agent/VirtualDisplayAgentManager.kt)，它在创建前检查 Shizuku 授权与后端能力，并按显示器 ID 提交和等待任务。Shizuku UserService 使用 Maid 提供的 Surface 创建并持有受信任的 Agent 显示器。显示器承载独立内容并可被系统枚举，Shizuku 按绑定 ID 读取 UI 树。释放租约或 Maid 进程退出时，UserService 释放显示器。截图分析使用 `ModelRole.VISION` 绑定的视觉工具，输入和观察均绑定到同一显示器。

## PRoot、终端与端侧模型

`TermuxProotRuntime` 管理应用私有目录中的单一 rootfs。初始化源优先使用用户导入归档，其次是内置归档；无可用归档时可生成最小目录骨架，但骨架不代表完整可运行发行版。

`ProotConnection` 封装进程与终端连接，`ProotVtfxTerminalManager` 连接终端渲染。原生构建位于 `app/src/main/cpp/CMakeLists.txt`；`third_party/vtfx/src/main/kotlin` 通过 app 的 source set 直接参与编译。

Linux Agent 建议使用 `/root/<session id>/` 工作目录，但代码明确允许共享和修改 rootfs，不提供会话级强隔离。重置 rootfs 前会通知相关连接释放。

`tinymodel/` 负责模型发现、导入、配置、LiteRT-LM 推理与执行器适配。内置模型先解包到私有目录再交给原生引擎；后端区分 AUTO、GPU 与 CPU。部分模型启用了每次 Conversation 重建 Engine 的隔离策略，不要在未验证状态串扰前移除。

`TinyModelLocalBridge` 提供仅监听 `127.0.0.1` 的本地 HTTP 桥接；`ProotLlmApiEnv` 则处理 Linux 任务的模型环境配置（导出 `MAID_LLM_MAIN_*` / `MAID_LLM_VISION_*` 并兼容旧角色过滤别名）。这些连接涉及凭据和进程生命周期，修改时避免把环境变量中的秘密写入日志。

## 端侧语音识别

[Asr.kt](../app/src/main/java/top/aaa000111/maid/asr/Asr.kt) 提供挂起方法 `Asr.transcribe(samples, sampleRate, modelDirectory)`。输入为单声道、归一化到 `[-1, 1]` 的浮点 PCM 和实际采样率，返回整段转写文本。调用期间保持采样数组不变。短于一帧（25 ms）的输入返回空字符串。

聊天语音输入使用 [SenseVoice Small INT8](https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html)。`BundledVoiceModel` 首次转写时在后台将 APK 中的 `model.int8.onnx` 和 `tokens.txt` 复制到私有目录，复制完成后才启用。若已有完整的手动导入模型则复用。识别在后台串行运行，同一模型目录复用识别器，每段音频的原生流在调用结束时释放。

## 搜索

`SearchEngineRouter` 按搜索分类组织引擎，负责可用性探测、同分类回退、多引擎聚合与去重。`WebPageFetcher` 使用 Ksoup 提取正文，`SearchResultFilter` 提供规则或 TinyModel 过滤。`ProotSearXngManager` 管理本地 PRoot 中的 SearXNG 服务。默认路由仅注册 SearXNG、arXiv、GitHub 和 Hacker News；通用网页使用 SearXNG JSON，百科工具通过 SearXNG 限定 Wikipedia 域名，不再注册直接解析搜索结果 HTML 的引擎。

新增搜索引擎应遵守分类边界，保留取消传播，并为网络解析与回退行为使用 fake HTTP 测试。

## 技能与执行证据

`learning/` 通过协程上下文贯穿后台任务与工具执行，独立记录父子任务和加载的技能版本；任务正常返回与结果验证状态分别保存。

`skill/` 提供不可变技能包、活动版本索引、描述检索和只读加载工具。任务开始固定目录快照，子任务继承版本；模型没有技能写入接口。详细数据流、限制和测试见[技能与执行证据](skills.md)。

## 数据位置

以下路径均在应用私有目录中，以实际配置和仓储实现为准：

| 数据 | 默认位置或组件 |
| --- | --- |
| 会话快照 | `filesDir/maid_sessions/`，会话文件位于其 `sessions/` 子目录 |
| 会话附件 | `filesDir/session_attachments/<sessionId>/`（兼容旧路径 `filesDir/<sessionId>/` 的读取与清理） |
| 外部分享暂存文件 | `cacheDir/open_files/`（通过 `FileProvider` 受控暴露并自动清理过期暂存项） |
| 4 层长期记忆与 Dreaming | `filesDir/maid_memory/`（含 `records.jsonl`、`notes/inbox.jsonl`、`current.json`、`versions/rev-XXXXXX/`） |
| Linux 文件系统 | `filesDir/rootfs/` |
| 自定义初始化归档 | `filesDir/rootfs_init/` |
| 解包或导入的端侧模型 | `filesDir/tiny_models/` |
| 已编译 MaidLang 任务 | `filesDir/maidlang_tasks/`（`.mlbc` 与 `.json`） |
| 技能与任务执行证据 | `noBackupFilesDir/learning/` |
| API Key 与 OAuth 敏感数据 | `SecureKeyStorage`，Tink AES256_GCM 加密后存入 DataStore |

注：`backup_rules.xml` 与 `data_extraction_rules.xml` 已排除 `maid_memory` 等私有目录，并保留历史目录 `koog_memory` 的排除规则以兼容旧版升级设备。

聊天历史、附件、长期记忆和 rootfs 不因此自动获得凭据存储相同的加密保护。模型请求、搜索与设备工具的数据流需要分别评估。
