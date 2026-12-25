# 普通对话的模型适配

`KoogModelProvider` 实现 `AgentModelProvider`。宿主沿用已解析的 `ChatModelBinding`，每次用户输入创建一份 `ModelInput`。初始提示只含系统消息和可见历史，当前用户输入由 `AgentInput` 提供。示例只进行普通对话。

```kotlin
val input = ModelInput(
    initialPrompt = session.buildPrompt(systemPrompt, temperature, historyOverride = visibleHistory),
    attachments = resolvedAttachments,
)
val provider = KoogModelProvider(binding, input)
val outcome = AgentLoop(provider).run(AgentInput(session.id, modelTurnInput))
```

- `generate(request)` 是冷流。每次收集都发起一次模型请求。宿主应在同一次收集中处理文本增量和终止事件。调用方取消协程时保留取消语义。上游主动取消且收集者仍有效时返回 `ModelEvent.Cancelled`。
- `ChatContextBuilder.build` 每轮按该绑定的上下文长度裁剪发送副本。历史、附件及模型配置保持原样。工具调用和结果按调用 ID 配对，结果保持工具角色。只有收到成功终止事件后才将整批调用交给循环，工具描述本身不授予执行权限。
- `GenerationOptions` 可覆盖采样温度、输出上限、思考预算、工具选择和本次请求超时。思考强度仍由角色绑定提供。强制调用只应用于首轮。传输协议按已有执行器支持的参数处理。
- `streaming = true` 优先使用 Koog 流式接口。当前 Koog 的 Gemini 流式请求遗漏工具列表。受 Ktor 的 SSE 封装影响，OpenAI 流式请求的 `reasoning_effort` 会留在 `additional_properties` 中。带工具的 Gemini 请求及显式设置思考强度的非 ChatGPT 角色预先选择 `execute`，收到完整结果后发送文本事件，不自动重试。ChatGPT 继续使用现有 Responses 执行器。
- `onSignal` 接收带轮次标识的临时 `Usage` 和可见 `ReasoningDelta`。直接传入已解析的绑定时，适配器自动为 Responses 派生本次请求的摘要回调，同时保留原角色强度、HTTP 客户端和账号处理。也可使用 `bindingForRequest` 构建其他请求级执行器。只显示服务商主动返回的公开摘要。正文开始、取消或结束时清除，摘要和内部推理均不写入历史。
- `ModelProviderException.kind` 只保留错误类别。不要在日志或快照中保存原始执行器、请求、参数、工具结果、响应头或异常详情。普通聊天的 Responses 执行器在首个终态停止读取。只有有效的 `response.completed` 能结束成功请求。提前 EOF、仅有 `[DONE]`、尚未闭合的调用、正文或调用冲突都不会提交，`response.cancelled` 走模型取消。原任务路径保留原执行器行为。其他服务商仍以 Koog 公开的终止帧或完整响应为边界。

在项目根目录运行本包的内存和假 HTTP 测试。

```bash
flock /tmp/maid-agent-gradle.lock ./gradlew --offline --max-workers=2 :app:testDebugUnitTest --tests 'top.aaa000111.maid.agent.loop.provider.*'
```
