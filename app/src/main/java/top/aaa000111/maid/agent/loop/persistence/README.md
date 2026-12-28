# 主智能体的 Agent 快照

本包提供可选 JSON 字段的编解码器、旧会话投影和独立文件存储。Maid 生产聊天在会话 JSON 中使用可选的 `agentSnapshot` 字段。现有会话的标题、界面卡片、模型历史和附件元数据仍由 `ChatSessionRepository` 管理。

## 循环侧

- 在一次事件处理完成后复制稳定列表，使用输入发起时绑定的 `sessionId`。等待模型、工具、`Yielding` 或取消清理时，将 `AgentSessionSnapshot.status` 设为 `RUNNING`；空闲时为 `IDLE`。预览片段不能作为完整回复提交。
- 每条 `SnapshotMessage` 带消息 ID 和所属会话。对已校验的工具批次，按原顺序先记录 `TOOL_CALL`，再记录 `TOOL_RESULT`，二者共享同一个 `SnapshotCall(runId, roundId, callId, toolName)`。调用仅存标识，结果的 `text` 只放允许展示的内容并保留工具角色，不能提升为系统或用户指令。
- `SnapshotTask` 从登记任务时捕获的归属信息和状态生成；可选扩展字段还包含 `readyTasks: List<SnapshotReadyTask>`、`resumePending: Boolean`、`toolRounds: Int`、`maxToolRounds: Int` 与 `canRetry: Boolean`（旧版 v1 JSON 缺少这些字段时可向后兼容解码）。禁止从快照中的任务 ID 重建活跃协程句柄。进程重启后轮次编号可重新计数，下一条用户消息或显式恢复会开始新的调用匹配范围。
- `SnapshotModelOptions` 只接收服务商、模型、自定义档案 ID、思考强度及显式采样选项。不要传入端点、请求头、凭据、工具选择或原始参数。新输入或恢复请求仍由当前模型配置、可用性检查和审批流程处理。

## 会话仓库侧

[ChatSessionRepository](../../../chat/ChatSessionRepository.kt) 继续读取版本 2 的会话，额外识别可选的版本 1 字段 `agentSnapshot`。生产循环保存状态、已校验的模型引用、思考强度以及待恢复/就绪任务元数据；消息、附件和历史沿用原字段，避免另存一份正文。展示投影可调用 `session.restoreAgentSnapshot(session.id)`，它会从原卡片和附件表补全展示内容。

`ChatSession.commitConversation` 一次更新助手卡片、历史记录和空闲标记。沿用原保存队列、临时文件与同目录替换逻辑，文件系统不支持原子移动时沿用原替换方式。运行中的保存副本写成 `INTERRUPTED`。旧会话无需批量改写，字段损坏或会话不匹配时忽略该字段并继续加载原消息。

```kotlin
// 序列化前已校验元数据，编码异常只应影响可选字段。
session.agentSnapshot?.let { put("agentSnapshot", AgentSnapshotCodec.encode(session.id, it)) }

// 原会话解码完成后，expectedSessionId 来自本次打开的会话。
val restored = AgentSnapshotCodec.restore(expectedSessionId, root["agentSnapshot"])
```

旧会话缺字段时，扩展函数仅从现有消息和本会话附件表提取显示数据，不打开 URI，也不推断调用 ID 或模型绑定。原聊天记录仍完整保留。字段损坏、未知版本或归属错配时返回 `null`，调用方可继续显示原会话，不要重放工具。未完成的运行和任务在保存副本及恢复后标记为 `interrupted`，可用 `restoredUiSnapshot()` 展示，并允许用户在界面中显式选择恢复（`resumeSession`）或忽略（`dismissResume`）。打开会话本身不调用模型、不恢复审批、不提交事件。

若宿主需要独立文件，使用单一 `FileAgentSnapshotStore(root)` 实例及其挂起方法 `save(sessionId, snapshot)`、`restore(sessionId)`、`delete(sessionId)`、`clear()`。传入应用私有目录，并随原会话执行删除和清空。独立文件与原会话之间没有跨文件事务。

文件位于 `agent_snapshots/` 子目录，使用同目录临时文件、数据同步和原子移动。文件上限为 8 MiB，超限或无法原子移动时保存失败。新文件附加 CRC32，用于检测意外损坏，不提供来源认证。旧文件可缺少校验值。损坏文件读取返回 `null` 并保留原文件。聊天文本按普通应用私有文件保存，模型选项的字段筛选不会清洗用户主动输入的文本。
