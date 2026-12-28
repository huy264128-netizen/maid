# Agent Manager 与异步工具

[返回 README](../README.md) · [架构](architecture.md) · [技能与执行证据](skills.md)

Manager 是一个 ToolSet。具体业务工具用 `@Tool` 注册，提交执行闭包后立即返回任务 ID；等待工具按 ID 返回最终 String 结果。所有子能力 Manager 均直接挂载到统一主智能体 `ChatAgent`（以及自相似子代理）的 `LoopToolCatalog` 中，通过 `KoogToolBridge` 接入 `AgentLoop`。

## 最小模型

`AgentManager` 内部只有一张 `taskId → Deferred<String>` 任务表。参数由具体工具的闭包捕获，不建立通用 Request 模型，不再经过额外的异步包装器或任务控制器。

`submitTask { ... }` 在启动前将任务放入表中，然后返回 ID。任务可以并发执行，一个任务失败不会取消其他任务。执行体中的业务结果在返回前转换为 String。

`waitTask(id)` 复用同一 Deferred：等待不会消耗结果，可以重复等待。取消等待协程不取消任务；任务异常返回失败文本，未知 ID 返回 Unknown task。提交返回 ID 仅表示任务已创建，不表示业务完成或验证通过。

## 工具入口

生产代码位于 `app/src/main/java/top/aaa000111/maid/agent/`。

| Manager | 启动工具（返回 ID） | 等待工具（返回结果） | 内部业务边界 |
| --- | --- | --- | --- |
| ChatAgentManager | executeChatTask | waitChatTask | `ChatAgent` 统一主循环与聊天记忆 |
| DeviceActionAgentManager | executeDeviceTask | waitDeviceTask | Android 授权、安全检查和设备锁 |
| ProotLinuxAgentManager | executeProotLinuxTask、executeProotLinuxTaskWithLlmApi | waitLinuxTask | 专用终端、任务锁、临时凭据清理 |
| VirtualDisplayAgentManager | createVirtualDisplay、executeVirtualDisplayTask、releaseVirtualDisplay | waitVirtualDisplayTask | 受信任虚拟显示器、UI 树读取与截图视觉 |
| ResearchAgentManager | executeResearchTask | waitResearchTask | 检索、阅读与来源整理 |
| BrowserUseAgentManager | executeBrowserTask | waitBrowserTask | 应用内 WebView 标签页、导航事件、离屏画面与输入 |
| ImageGenAgentManager | listImageGenTargets、generateImage | waitImageGeneration | 云端生图服务商与会话图片附件交付 |
| SearchEngineManager（`search/`） | 五类 search 工具、readWebPage、readRawPage、readRenderedWebPage、checkSearchEngines | waitSearchTask | 搜索路由、网页抓取和来源记录 |

### 无头浏览器任务

主智能体（及其子代理）在 Android 运行时可直接委托 `BrowserUseAgentManager` 操作公开 HTTPS 网页。每个任务建立自己的离屏浏览器，最多四个标签页，结束后释放。浏览器返回标签的 URL 和导航状态，支持按版本等待事件、使用截图像素输入，以及通过 `TimedWait` 定时挂起或启动异步计时。

- `searchBrowserHtml(tabId, goal)` 读取当前标签页的渲染后 HTML，并由 `ModelRole.MAIN` 提取相关信息和证据，HTML 输入按主模型上下文分配预算，并为提示和回复保留空间。WebView 单次回传限制在 256 KiB 的页面数据内，截断时会在结果中标明。
- `inspectBrowserFrame(tabId, question)` 遵循自动多模态视觉路由：当 `ModelRole.MAIN` 与 `ModelRole.VISION` 指向同一模型时，通过 `DirectImageReadToolSet.enqueueDirectImage` 将截图直接送入多模态上下文；配置了独立视觉模型时则交由 `ModelRole.VISION` 分析。

### 联网调研与搜索任务

`ResearchAgent` 每次调研创建 `SearchEngineManager`。静态正文和原始响应分别由 `readWebPage` 和 `readRawPage` 读取。`readRenderedWebPage` 单独使用系统 WebView 渲染公开 HTTPS 页面，再用 Ksoup 提取正文。三个入口均返回任务 ID，由 `waitSearchTask` 取得结果。搜索次数、阅读次数和来源在实际任务执行中记录。底层 `SearchEngine` / `SearchEngineRouter` 的挂起业务 API 继续供内部和设置页使用。

等待逻辑由基类实现。每个具体 Manager 只用一个具名 `@Tool` 方法转发到基类，避免多个 Manager 同时挂载时产生同名工具；具体启动工具仍正常通过 Koog 的 `tools(manager)` 注册，再经 `KoogToolBridge.fromRegistry` 桥接到 `AgentLoop`。

调用示例：

```kotlin
val manager = ResearchAgentManager(researchAgent)
val taskId = manager.executeResearchTask(topic = "主题 A")
// 此时可以继续提交其他任务。
val result: String = manager.waitResearchTask(taskId)
```

`ChatAgent` 在单轮运行中按需构造全部下游 Manager 并挂载到当前轮次的 `LoopToolCatalog`；内部子能力 Agent 只挂载其自身所需的下游工具，不把自己的 Manager 注册给自己。ID 只属于同一个 Manager 实例，模型需在依赖结果或汇报完成前调用对应等待工具，不能把 ID 当作结论，也不能在下一轮重新创建 Manager 后继续使用旧 ID。

## 图片生成任务

`ChatAgent` 在单轮工具包中持有 `ImageGenAgentManager`。`listImageGenTargets` 读取本地已配置的服务商、自定义档案和默认模型。模型选择页可配置默认图片服务商/端点与模型 ID；`generateImage` 的服务商和模型参数可以省略以使用默认值，也可以按任务覆盖。生成任务异步提交，`waitImageGeneration(taskId)` 成功时返回发起会话的图片附件 ID。图片沿用会话附件存储并显示为图片卡片。会话切换后任务继续，删除原会话后结果不会交付给其他会话。

## 虚拟显示器任务

`ChatAgent`（及其自相似子代理）在单轮工具包中持有独立的 `VirtualDisplayAgentManager`。调用 `createVirtualDisplay` 取得 `displayId`。`executeVirtualDisplayTask(displayId, task)` 异步启动绑定该显示器的新 Agent，`waitVirtualDisplayTask(displayId)` 取得结果。`VirtualDisplayAgent` 使用 `ModelRole.MAIN` 驱动交互；同一显示器在取回上一轮结果后才接受下一次提交，不同显示器可以并行。用完可调用 `releaseVirtualDisplay`。本轮对话或子代理结束、取消时，在 `finally` 中调用 `VirtualDisplayAgentManager.close()` 取消剩余任务并释放显示器及其本地帧资源。

创建前须取得 Shizuku 授权。Shizuku UserService 持有 Agent 的受信任显示器，并检查自身的 `ADD_TRUSTED_DISPLAY` 权限。设备还需支持多显示器 Activity、输入注入与跨显示器启动。Agent 仅操作绑定显示器。除启动 Activity 和注入输入外，`dumpVirtualDisplayUi` 通过 Shizuku 读取该屏的可见 UI 树，`inspectVirtualDisplay` 把该屏的截图交给 `ModelRole.VISION` 绑定的视觉工具。截图走内存传递。Activity 启动仍受模型安全设置和 Android 的多显示器规则约束。

## 自相似子代理与 `AgentLoop` 异步任务

除上述专职子能力 `AgentManager` 外，主智能体还可通过 `SubagentScheduler` 暴露的 `subagent_run`（`ToolExecutionMode.ASYNC`）与 `subagent_cancel`（`ToolExecutionMode.FOREGROUND`）派生同构子代理：

- `subagent_run` 立即登记到会话的 `RunTaskResultStore` 并返回 `task_id`；`AgentLoop` 在检测到可见异步工具或待处理异步任务时，自动向模型暴露保留控制工具 `monitor`、`wait` 与 `yield`。
- 每个子代理都拥有自己独立的 `MainAgentToolsBundle`（含各自的下游 Manager 与可选嵌套 `SubagentScheduler`），互不共享任务 ID，并在退出或被取消时自行关闭全部持有的 Manager 与虚拟显示器。
- 详细状态流转与并发/深度限制见[主智能体循环契约](maid-agent-loop-contract.md)。

## 内存归属与取消边界

任务表保留已完成结果，直到 Manager 不再被引用。不设过期、结果分页、历史淘汰、全局登记、统一关闭或持久任务队列。

启动任务不绑定本次启动工具调用的瞬时 Job，因此启动工具提前返回或某个等待者取消都不会中断正在执行的任务。当持有该 Manager 的上层执行单元（如单轮 `ChatAgent`、单个自相似子代理或单次 `ResearchAgent` 调研）结束或因用户停止而被取消时，其 `finally` 块会调用 `AgentManager.cancelTasks()` 逐个取消表内尚未完成的子任务（并对 `VirtualDisplayAgentManager` 调用 `close()`），防止已退出的轮次遗留后台任务继续占用设备锁、终端、虚拟显示器或网络。执行结束且外部引用释放后，Manager 与表内结果由 GC 回收；若调用方有意长期持有 Manager 而不调用 `cancelTasks()`，任务与结果也会保留相同生命周期。

进程死亡会丢失任务表和结果，不自动重放设备操作。

## 内部同步调用与证据

UI 输入由 `ChatTaskDispatcher.submitMessage`（及兼容入口 `submitInput`）进入 `ChatAgentManager.chatWithDetails` 的内部重载，在原有协程里显式传入 `ConversationTurn` 并返回 `ChatAgentReply`。整个主对话均运行在[统一事件循环](maid-agent-loop-contract.md)上，通过 `KoogToolBridge` 桥接所有工具集并自动记录 `TaskExecutionContext` 中的工具执行证据。

内部 `execute`、`research`、`runTask` 仍可直接返回结构化业务结果；它们不额外建立一套通用任务句柄。

异步任务继承提交时的会话和技能上下文，在实际执行期间建立子任务证据，保留父任务 ID 和 turnId。启动工具本身的 RETURNED 只表示已返回 ID，子任务完成由自己的执行证据记录；不会因启动工具提前返回而把子任务提前标记为 COMPLETED。任务结果正文仍只留在内存，不写入 P0 证据仓库。

设备串行锁、Linux 任务锁与执行时安全检查仍由各自业务实现承担，简化任务表不改变这些约束。

## 验证

```bash
./gradlew :app:testDebugUnitTest --tests 'top.aaa000111.maid.agent.*' --tests 'top.aaa000111.maid.chat.ChatTaskDispatcherTest' --tests 'top.aaa000111.maid.learning.*'
./gradlew :app:assembleDebug
./gradlew :app:lintDebug
```

测试覆盖提交立即返回、并发、重复等待、取消等待者、失败隔离、结果保留、实例间 ID 隔离、多个 Manager 的实际 Koog 与 `KoogToolBridge` 注册，以及启动/等待工具循环、自相似子代理、设备锁、Linux 安全与父子执行证据。真实设备上的权限后端和 PRoot 行为需另行验证。
