# 主智能体循环的模型适配

`KoogModelProvider` 实现 `AgentModelProvider`。宿主沿用已解析的 `ChatModelBinding`，每次运行创建一份 `ModelInput`。初始提示包含系统消息和历史对话，当前用户输入由 `AgentInput` 提供，并支持传入瞬态 `memoryContext` 与动态工具列表。

```kotlin
val input = ModelInput(
    initialPrompt = session.buildPrompt(systemPrompt, temperature),
    tools = catalog.visibleDescriptors(hasTasks),
    attachments = resolvedAttachments,
    memoryContext = memoryContextText,
)
val provider = KoogModelProvider(binding, input)
val outcome = AgentLoop(provider, catalog).run(AgentInput(session.id, modelTurnInput, resolvedAttachments))
```

- `generate(request)` 是冷流。每次收集都发起一次模型请求，优先使用每轮 `request.tools`（动态反映当前轮次可见工具与 `monitor`/`wait`/`yield` 控制工具）。调用方取消协程时保留取消语义；上游主动取消且收集者仍有效时返回 `ModelEvent.Cancelled`。
- `ChatContextBuilder.build` 每轮按该绑定的上下文长度裁剪发送副本，不修改原始历史、附件及模型配置。若 `ModelInput.memoryContext` 非空，会将其作为瞬态 `<memory_context>` 块插入在首个 `Message.System` 之后而不写入 `initialPrompt`。工具调用与结果按 `callId` 配对并保留工具角色；当 `ToolResult.attachments` 非空时追加多模态 `Message.User` 图片反馈；当 `exchange.wakeInput` 非空时追加对应的用户唤醒消息。裁剪期间 `ChatContextBudget` 会保留 `monitor`/`wait`/`yield` 与异步启动确认中的 `task_id`/`status` 头部信息。
- `GenerationOptions` 可覆盖采样温度、输出上限、思考预算、工具选择和本次请求超时。思考强度由角色绑定提供。强制调用只应用于首轮。
- `streaming = true` 优先使用 Koog 流式接口。当前 Koog 的 Gemini 流式请求会遗漏工具列表，且受 Ktor SSE 封装影响，非 ChatGPT 角色的显式思考强度参数需要完整请求路径。带工具的 Gemini 请求及使用 `ReasoningPromptExecutor`（显式设置了思考强度）的非 ChatGPT 角色预先选择 `execute`，收到完整结果后发送文本事件；ChatGPT 继续使用 Responses SSE 执行器。
- `onSignal` 接收带轮次标识的临时 `Usage` 和可见 `ReasoningDelta`。直接传入已解析绑定时，适配器自动为 Responses 派生本次请求的摘要回调，同时保留原角色强度、HTTP 客户端和账号处理。只显示服务商主动返回的公开摘要；正文开始、取消或结束时清除，摘要和内部推理均不写入历史。
- `ModelProviderException.kind` 仅保留错误类别，并通过 `ModelProviderException.Kind.isTransient` 填充 `ModelEvent.Failed.retryable`，供 `AgentLoop` 决定是否触发自动退避重试。不要在日志或快照中保存原始执行器、请求、参数、工具结果、响应头或异常详情。Responses 执行器在首个终态停止读取，仅有效的 `response.completed` 能结束成功请求；提前 EOF、仅有 `[DONE]`、未闭合调用或正文与调用冲突都会被拒绝，`response.cancelled` 走模型取消。

在项目根目录运行本包的内存和假 HTTP 测试：

```bash
./gradlew :app:testDebugUnitTest --tests 'top.aaa000111.maid.agent.loop.provider.*'
```
