package top.aaa000111.maid.agent

import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.reflect.tools
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Attachment
import ai.koog.prompt.message.Message
import ai.koog.prompt.params.LLMParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import top.aaa000111.maid.agent.loop.ConversationTurn
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentLoop
import top.aaa000111.maid.agent.loop.core.AgentLoopConfig
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentSnapshot
import top.aaa000111.maid.agent.loop.core.LoopToolCatalog
import top.aaa000111.maid.agent.loop.core.LoopToolContext
import top.aaa000111.maid.agent.loop.core.ToolExchange
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.agent.loop.persistence.AgentSessionSnapshot
import top.aaa000111.maid.agent.loop.provider.GenerationOptions
import top.aaa000111.maid.agent.loop.provider.KoogModelProvider
import top.aaa000111.maid.agent.loop.provider.ModelInput
import top.aaa000111.maid.agent.loop.subagent.AgentLoopSubagentRuntime
import top.aaa000111.maid.agent.loop.subagent.SubagentConfig
import top.aaa000111.maid.agent.loop.subagent.SubagentRuntime
import top.aaa000111.maid.agent.loop.subagent.SubagentScheduler
import top.aaa000111.maid.agent.loop.subagent.SubagentSpawnSpec
import top.aaa000111.maid.agent.loop.tools.KoogToolBridge
import top.aaa000111.maid.agent.loop.tools.MemoryToolBridge
import top.aaa000111.maid.agent.loop.tools.ToolLifecycleListener
import top.aaa000111.maid.androidtool.AndroidPrivilege
import top.aaa000111.maid.androidtool.ToolsetPermissionCatalog
import top.aaa000111.maid.androidtool.ToolsetPermissionToolSet
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.ChatSessionContext
import top.aaa000111.maid.chat.SessionAttachment
import top.aaa000111.maid.chat.ToolCallDisplayFormatter
import top.aaa000111.maid.chat.UserInput
import top.aaa000111.maid.learning.LearningRuntime
import top.aaa000111.maid.learning.TaskExecutionContext
import top.aaa000111.maid.memory.DreamMessageItem
import top.aaa000111.maid.memory.DreamMessageRole
import top.aaa000111.maid.memory.DreamToolCall
import top.aaa000111.maid.memory.DreamToolResult
import top.aaa000111.maid.memory.LyraMemoryRuntime
import top.aaa000111.maid.memory.MemoryAccess
import top.aaa000111.maid.memory.MemorySessionTracker
import top.aaa000111.maid.prompt.PromptResources
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.ModelRole
import top.aaa000111.maid.provider.RoleModelSelection
import top.aaa000111.maid.runtime.AppRuntime
import top.aaa000111.maid.settings.AgentStepConfig
import top.aaa000111.maid.settings.AgentStepConfigRepository
import top.aaa000111.maid.settings.PersonaRepository
import top.aaa000111.maid.skill.taskSkillGuidance
import top.aaa000111.maid.skill.withTaskSkills
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [ChatAgent] 单次执行所使用的底层模型绑定信息。
 */
data class ChatModelBinding(
    val executor: PromptExecutor,
    val model: LLModel,
    val provider: LlmProvider? = null,
)

/**
 * [ChatAgent] 一次对话轮次的返回结果与元数据。
 */
data class ChatAgentReply(
    val content: String,
    val provider: LlmProvider?,
    val modelId: String,
    val historySize: Int,
    val sessionId: String = "",
    val exchanges: List<ToolExchange> = emptyList(),
)

/**
 * 统一全能主智能体（基于 LyraLab [AgentLoop]）：
 * 1. 所有用户对话与后台定时任务均走同一条主循环，不再拆分普通对话/任务模式或 Planner；
 * 2. 直接挂载所有核心能力：设备操作、PRoot Linux、虚拟显示器、联网调研、应用内浏览器、
 *    图片生成、定时任务与 MaidLang、系统闹钟、权限请求、Skill、视觉/原生多模态；
 * 3. 通过 [LyraMemoryRuntime] 实现 4 层记忆注入（`<memory_context>`）、记忆工具与完成轮次记录；
 * 4. 通过 [SubagentScheduler] 派生与主 AI 能力完全一致的自相似子代理（子代理不写长期记忆）。
 */
class ChatAgent(
    private val modelRoles: List<ModelRole> = DEFAULT_MODEL_ROLES,
    private val modelBindingProvider: (suspend () -> ChatModelBinding)? = null,
    private val toolRegistry: ToolRegistry = ToolRegistry.EMPTY,
    private val deviceActionAgent: DeviceActionAgent? = DeviceActionAgent.default,
    private val prootLinuxLifecycleManager: ProotLinuxAgentLifecycleManager? = ProotLinuxAgentLifecycleManager.default,
    private val researchAgent: ResearchAgent? = ResearchAgent.default,
    private val visionToolSet: VisionToolSet? = VisionToolSet.default,
    private val directImageInputProvider: (suspend () -> Boolean)? = null,
    private val imageAttachmentResolver: (suspend (String) -> Attachment.Image?)? = null,
    private val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    private val personaProvider: (suspend () -> String)? = null,
    private val enableMemory: Boolean = true,
    private val crossChatMemoryEnabledProvider: (suspend () -> Boolean)? = null,
    private val memoryRuntimeProvider: (() -> LyraMemoryRuntime?)? = null,
    private val maxIterations: Int? = null,
    private val maxIterationsProvider: (suspend () -> Int)? = null,
    private val temperature: Double = DEFAULT_TEMPERATURE,
    val defaultSession: ChatSession = ChatSession(title = ChatSession.DEFAULT_TITLE),
    private val subagentConfig: SubagentConfig = SubagentConfig(),
    private val enableSubagents: Boolean = true,
    private val streaming: Boolean = true,
) {

    val manager: ChatAgentManager by lazy { ChatAgentManager(this) }

    constructor(
        promptExecutor: PromptExecutor,
        model: LLModel,
        provider: LlmProvider? = null,
        toolRegistry: ToolRegistry = ToolRegistry.EMPTY,
        deviceActionAgent: DeviceActionAgent? = null,
        prootLinuxLifecycleManager: ProotLinuxAgentLifecycleManager? = null,
        researchAgent: ResearchAgent? = null,
        visionToolSet: VisionToolSet? = VisionToolSet.default,
        directImageInputProvider: (suspend () -> Boolean)? = null,
        imageAttachmentResolver: (suspend (String) -> Attachment.Image?)? = null,
        systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
        personaProvider: (suspend () -> String)? = null,
        enableMemory: Boolean = true,
        crossChatMemoryEnabledProvider: (suspend () -> Boolean)? = null,
        memoryRuntimeProvider: (() -> LyraMemoryRuntime?)? = null,
        maxIterations: Int? = null,
        maxIterationsProvider: (suspend () -> Int)? = null,
        temperature: Double = DEFAULT_TEMPERATURE,
        defaultSession: ChatSession = ChatSession(title = ChatSession.DEFAULT_TITLE),
        subagentConfig: SubagentConfig = SubagentConfig(),
        enableSubagents: Boolean = true,
        streaming: Boolean = true,
    ) : this(
        modelRoles = DEFAULT_MODEL_ROLES,
        modelBindingProvider = {
            ChatModelBinding(
                executor = promptExecutor,
                model = model,
                provider = provider,
            )
        },
        toolRegistry = toolRegistry,
        deviceActionAgent = deviceActionAgent,
        prootLinuxLifecycleManager = prootLinuxLifecycleManager,
        researchAgent = researchAgent,
        visionToolSet = visionToolSet,
        directImageInputProvider = directImageInputProvider,
        imageAttachmentResolver = imageAttachmentResolver,
        systemPrompt = systemPrompt,
        personaProvider = personaProvider,
        enableMemory = enableMemory,
        crossChatMemoryEnabledProvider = crossChatMemoryEnabledProvider,
        memoryRuntimeProvider = memoryRuntimeProvider,
        maxIterations = maxIterations,
        maxIterationsProvider = maxIterationsProvider,
        temperature = temperature,
        defaultSession = defaultSession,
        subagentConfig = subagentConfig,
        enableSubagents = enableSubagents,
        streaming = streaming,
    )

    suspend fun chat(
        userMessage: String,
        session: ChatSession = defaultSession,
    ): String = chatWithDetails(userMessage = userMessage, session = session).content

    suspend fun chat(
        userInput: UserInput,
        session: ChatSession = defaultSession,
    ): String = chatWithDetails(userInput = userInput, session = session).content

    suspend fun chatWithDetails(
        userMessage: String,
        session: ChatSession = defaultSession,
    ): ChatAgentReply = chatWithDetails(
        userInput = UserInput(text = userMessage),
        session = session,
    )

    suspend fun chatWithDetails(
        userInput: UserInput,
        session: ChatSession = defaultSession,
    ): ChatAgentReply = chatWithDetails(userInput, session, conversation = null, restoredSnapshot = null)

    internal suspend fun chatWithDetails(
        userInput: UserInput,
        session: ChatSession,
        conversation: ConversationTurn?,
        restoredSnapshot: AgentSessionSnapshot? = null,
    ): ChatAgentReply {
        val normalizedInput = userInput.normalized()
        require(!normalizedInput.isBlank) { "User message must not be blank" }

        return LearningRuntime.withTask(session.id) {
            session.withTurnLock {
                val (turnFileAttachments, turnImageAttachments) = session.registerTurnAttachments(
                    fileUris = normalizedInput.fileUris,
                    imageUris = normalizedInput.imageUris,
                    fileDescriptions = normalizedInput.fileDescriptions,
                    imageDescriptions = normalizedInput.imageDescriptions,
                    fileNames = normalizedInput.fileNames,
                    imageNames = normalizedInput.imageNames,
                    touchTimestamp = false,
                )

                val binding = modelBindingProvider?.invoke()
                    ?: resolveDefaultModelBinding(modelRoles)

                currentCoroutineContext()[TaskExecutionContext]?.recordModel(
                    binding.model.id,
                    binding.provider?.id,
                )

                val useDirectImageInput = resolveDirectImageInputMode()
                val memoryRuntime = resolveMemoryRuntime()
                val effectiveEnableMemory = resolveEnableMemory() && memoryRuntime != null && memoryRuntime.isUseMemoryEnabled
                val memoryAccess = MemoryAccess(agentId = AGENT_NAME, workspace = session.id)
                val memoryTracker = if (effectiveEnableMemory) {
                    memoryRuntime.createSessionTracker(memoryAccess)
                } else {
                    null
                }
                val memoryContextText = if (effectiveEnableMemory && memoryTracker != null) {
                    val pinned = memoryRuntime.pinContext(memoryAccess, memoryTracker)
                    memoryRuntime.formatInjectedContext(pinned)
                } else {
                    null
                }

                val currentPrivileges: Set<AndroidPrivilege> = session.checkCurrentPrivileges()
                currentCoroutineContext()[TaskExecutionContext]?.recordEnvironment(
                    JsonObject(
                        mapOf(
                            "privileges" to JsonArray(currentPrivileges.map { JsonPrimitive(it.name) }),
                        ),
                    ),
                )

                val bundle = buildToolBundle(
                    session = session,
                    depth = 0,
                    useDirectImageInput = useDirectImageInput,
                    binding = binding,
                    effectiveEnableMemory = effectiveEnableMemory,
                    memoryRuntime = memoryRuntime,
                    memoryAccess = memoryAccess,
                    memoryTracker = memoryTracker,
                    availablePrivileges = currentPrivileges,
                    publishToolCards = true,
                )

                var bundleOwnedByConversation = false
                try {
                    val (llmUserText, directImageAttachments) = prepareUserPromptPayload(
                        input = normalizedInput,
                        useDirectImageInput = useDirectImageInput,
                        session = session,
                        turnFileAttachments = turnFileAttachments,
                        turnImageAttachments = turnImageAttachments,
                    )

                    val resolvedPersona = resolvePersonaText()
                    val resolvedMaxRounds = resolveMaxToolRounds()
                    val effectiveSystemPrompt = buildEffectiveSystemPrompt(
                        baseSystemPrompt = systemPrompt + taskSkillGuidance(
                            intentQuery = normalizedInput.text,
                            agentType = "CHAT",
                            availablePrivileges = currentPrivileges.mapTo(HashSet()) { it.name },
                            includeCatalog = true,
                        ),
                        personaText = resolvedPersona,
                        locationContext = AppRuntime.getCurrentLocationInfo(),
                        crossChatMemoryEnabled = effectiveEnableMemory,
                        availablePrivileges = currentPrivileges,
                        hasDirectImageReadTool = bundle.directImageToolSet != null,
                        hasSubagents = bundle.subagentScheduler != null && subagentConfig.maxDepth > 0,
                        maxIterations = resolvedMaxRounds,
                    )

                    val initialPrompt = session.buildPrompt(
                        systemPrompt = effectiveSystemPrompt,
                        temperature = temperature,
                        promptId = PROMPT_ID,
                    )

                    memoryRuntime?.setForegroundBusy(true)
                    memoryRuntime?.markUserActivity()

                    val outcome: AgentOutcome.Completed = session.withActiveModel(
                        provider = binding.provider,
                        modelId = binding.model.id,
                    ) {
                        try {
                            withContext(ChatSessionContext(session)) {
                                if (conversation != null) {
                                    bundleOwnedByConversation = true
                                    conversation.execute(
                                        binding = binding,
                                        prompt = initialPrompt,
                                        text = llmUserText,
                                        attachments = directImageAttachments,
                                        toolCatalog = bundle.catalog,
                                        maxToolRounds = resolvedMaxRounds,
                                        memoryContext = memoryContextText,
                                        subagentScheduler = bundle.subagentScheduler,
                                        restoredSnapshot = restoredSnapshot,
                                        streaming = streaming,
                                        onDisposeResources = { bundle.closeAsync() },
                                        onDisposeSync = { bundle.cancelSync() },
                                    )
                                } else {
                                    runDirectLoop(
                                        session = session,
                                        binding = binding,
                                        initialPrompt = initialPrompt,
                                        userText = llmUserText,
                                        attachments = directImageAttachments,
                                        bundle = bundle,
                                        maxToolRounds = resolvedMaxRounds,
                                        memoryContext = memoryContextText,
                                        restoredSnapshot = restoredSnapshot,
                                    )
                                }
                            }
                        } finally {
                            withContext(NonCancellable) {
                                memoryRuntime?.setForegroundBusy(false)
                            }
                        }
                    }

                    if (conversation != null) {
                        conversation.commit(
                            binding = binding,
                            user = llmUserText,
                            attachments = directImageAttachments,
                            reply = outcome.text,
                            exchanges = outcome.exchanges,
                        )
                    } else {
                        session.recordTurnHistory(
                            userMessage = llmUserText,
                            userAttachments = directImageAttachments,
                            exchanges = outcome.exchanges,
                            assistantReply = outcome.text,
                        )
                    }

                    if (effectiveEnableMemory) {
                        val dreamMessages = buildDreamMessages(
                            userText = normalizedInput.text.ifBlank { llmUserText },
                            exchanges = outcome.exchanges,
                            assistantReply = outcome.text,
                        )
                        runCatching {
                            memoryRuntime.recordCompletedRun(
                                sessionId = session.id,
                                agentId = AGENT_NAME,
                                messages = dreamMessages,
                                access = memoryAccess,
                                tracker = memoryTracker,
                            )
                        }
                    }

                    ChatAgentReply(
                        content = outcome.text,
                        provider = binding.provider,
                        modelId = binding.model.id,
                        historySize = session.historySize,
                        sessionId = session.id,
                        exchanges = outcome.exchanges,
                    )
                } finally {
                    if (!bundleOwnedByConversation) {
                        withContext(NonCancellable) {
                            bundle.closeAsync()
                        }
                    }
                }
            }
        }
    }

    internal suspend fun retryConversation(
        session: ChatSession,
        conversation: ConversationTurn,
    ): ChatAgentReply {
        return LearningRuntime.withTask(session.id) {
            session.withTurnLock {
                val binding = checkNotNull(conversation.retryBinding()) { "Missing model binding for retry" }
                val memoryRuntime = resolveMemoryRuntime()
                val effectiveEnableMemory = resolveEnableMemory() && memoryRuntime != null && memoryRuntime.isUseMemoryEnabled
                val memoryAccess = MemoryAccess(agentId = AGENT_NAME, workspace = session.id)

                memoryRuntime?.setForegroundBusy(true)
                memoryRuntime?.markUserActivity()

                val outcome = session.withActiveModel(
                    provider = binding.provider,
                    modelId = binding.model.id,
                ) {
                    try {
                        withContext(ChatSessionContext(session)) {
                            conversation.retryLastFailure()
                        }
                    } finally {
                        withContext(NonCancellable) {
                            memoryRuntime?.setForegroundBusy(false)
                        }
                    }
                }

                conversation.commit(
                    binding = binding,
                    user = conversation.retryUserText(),
                    attachments = conversation.retryAttachments(),
                    reply = outcome.text,
                    exchanges = outcome.exchanges,
                )

                if (effectiveEnableMemory) {
                    val dreamMessages = buildDreamMessages(
                        userText = conversation.retryUserText(),
                        exchanges = outcome.exchanges,
                        assistantReply = outcome.text,
                    )
                    runCatching {
                        memoryRuntime.recordCompletedRun(
                            sessionId = session.id,
                            agentId = AGENT_NAME,
                            messages = dreamMessages,
                            access = memoryAccess,
                            tracker = null,
                        )
                    }
                }

                ChatAgentReply(
                    content = outcome.text,
                    provider = binding.provider,
                    modelId = binding.model.id,
                    historySize = session.historySize,
                    sessionId = session.id,
                    exchanges = outcome.exchanges,
                )
            }
        }
    }

    private suspend fun runDirectLoop(
        session: ChatSession,
        binding: ChatModelBinding,
        initialPrompt: ai.koog.prompt.dsl.Prompt,
        userText: String,
        attachments: List<Attachment>,
        bundle: MainAgentToolsBundle,
        maxToolRounds: Int,
        memoryContext: String?,
        restoredSnapshot: AgentSessionSnapshot?,
    ): AgentOutcome.Completed {
        val supportsTools = LLMCapability.Tools in binding.model.capabilities
        val effectiveCatalog = if (supportsTools) bundle.catalog else LoopToolCatalog.EMPTY
        val effectiveMaxRounds = if (supportsTools) maxToolRounds.coerceAtLeast(0) else 0
        val hasTasks = session.taskStore.activeCount > 0 || session.taskStore.readyCount > 0
        val modelInput = ModelInput(
            initialPrompt = initialPrompt,
            tools = effectiveCatalog.visibleDescriptors(hasTasks),
            attachments = attachments,
            options = GenerationOptions(streaming = streaming),
            memoryContext = memoryContext,
        )
        val provider = KoogModelProvider(binding, modelInput)
        val loop = AgentLoop(
            provider = provider,
            toolCatalog = effectiveCatalog,
            config = AgentLoopConfig(maxToolRounds = effectiveMaxRounds),
            taskStore = session.taskStore,
        )
        if (restoredSnapshot != null) {
            loop.restoreSnapshot(restoredSnapshot)
        }
        val outcome = try {
            if (restoredSnapshot != null && loop.resumePending) {
                loop.resume(AgentInput(session.id, userText, attachments))
            } else {
                loop.run(AgentInput(session.id, userText, attachments))
            }
        } finally {
            withContext(NonCancellable) {
                bundle.subagentScheduler?.cancelAll()
            }
        }
        return when (outcome) {
            is AgentOutcome.Completed -> outcome
            is AgentOutcome.Failed -> throw outcome.cause
            is AgentOutcome.UserCancelled, is AgentOutcome.ModelCancelled -> throw CancellationException()
        }
    }

    private class MainAgentToolsBundle(
        val catalog: LoopToolCatalog,
        val directImageToolSet: DirectImageReadToolSet?,
        val managers: List<AgentManager>,
        val virtualDisplays: VirtualDisplayAgentManager?,
        val subagentScheduler: SubagentScheduler?,
    ) {
        fun cancelSync() {
            subagentScheduler?.cancelAll()
            managers.forEach { runCatching { it.cancelTasks() } }
        }

        suspend fun closeAsync() {
            subagentScheduler?.cancelAll()
            managers.forEach { runCatching { it.cancelTasks() } }
            virtualDisplays?.let { runCatching { it.close() } }
        }
    }

    private suspend fun buildToolBundle(
        session: ChatSession,
        depth: Int,
        useDirectImageInput: Boolean,
        binding: ChatModelBinding,
        effectiveEnableMemory: Boolean,
        memoryRuntime: LyraMemoryRuntime?,
        memoryAccess: MemoryAccess,
        memoryTracker: MemorySessionTracker?,
        availablePrivileges: Set<AndroidPrivilege>,
        publishToolCards: Boolean,
    ): MainAgentToolsBundle {
        val isRoot = depth == 0
        var registry = toolRegistry
        if (isRoot) {
            registry = mergeTools(registry, session.asToolRegistry())
        }
        registry = mergeTools(
            registry,
            ToolRegistry { tools(ToolsetPermissionToolSet(session = session)) },
        )

        val managers = mutableListOf<AgentManager>()

        val deviceManager = deviceActionAgent?.let { DeviceActionAgentManager(it) }
        if (deviceManager != null) {
            managers += deviceManager
            registry = mergeTools(registry, deviceManager.asToolRegistry())
        }

        val linuxManager = prootLinuxLifecycleManager?.let { ProotLinuxAgentManager(it, session) }
        if (linuxManager != null) {
            managers += linuxManager
            registry = mergeTools(registry, linuxManager.asToolRegistry())
        }

        val virtualDisplays = AppRuntime.createVirtualDisplayAgentManager()
        if (virtualDisplays != null) {
            registry = mergeTools(registry, virtualDisplays.asToolRegistry())
        }

        val researchManager = researchAgent?.let { ResearchAgentManager(it) }
        if (researchManager != null) {
            managers += researchManager
            registry = mergeTools(registry, researchManager.asToolRegistry())
        }

        val browserManager = AppRuntime.createBrowserUseAgentManager()
        if (browserManager != null) {
            managers += browserManager
            registry = mergeTools(registry, browserManager.asToolRegistry())
        }

        val imageGenManager = AppRuntime.createImageGenAgentManager(session)
        if (imageGenManager != null) {
            managers += imageGenManager
            registry = mergeTools(registry, imageGenManager.asToolRegistry())
        }

        AppRuntime.createScheduledTaskToolSet()?.let { scheduledToolSet ->
            registry = mergeTools(registry, ToolRegistry { tools(scheduledToolSet) })
        }

        AppRuntime.createAlarmClockToolSet()?.let { alarmClockToolSet ->
            registry = mergeTools(registry, ToolRegistry { tools(alarmClockToolSet) })
        }

        val directImageToolSet = if (useDirectImageInput) {
            DirectImageReadToolSet(
                imageAttachmentResolver = imageAttachmentResolver ?: VisionToolSet::resolveImageAttachment,
            )
        } else {
            null
        }
        if (directImageToolSet != null) {
            registry = mergeTools(registry, ToolRegistry { tools(directImageToolSet) })
        } else if (visionToolSet != null) {
            registry = mergeTools(registry, ToolRegistry { tools(visionToolSet) })
        }

        registry = withTaskSkills(registry)

        val scopeLabel = if (isRoot) "" else "子代理#$depth"
        val lifecycleListener = if (publishToolCards) {
            createSessionToolLifecycleListener(session, scopeLabel)
        } else {
            null
        }

        val koogCatalog = KoogToolBridge.fromRegistry(
            registry = registry,
            directImageToolSet = directImageToolSet,
            agentScopeLabel = scopeLabel,
            lifecycleListener = lifecycleListener,
            recordExecution = true,
        )

        val extraDefs = mutableListOf<top.aaa000111.maid.agent.loop.core.LoopToolDefinition>()
        if (effectiveEnableMemory && memoryRuntime != null && memoryTracker != null) {
            val memSpecs = memoryRuntime.createMainTools(
                access = memoryAccess,
                sessionId = session.id,
                tracker = memoryTracker,
                readOnly = !isRoot,
            )
            extraDefs += MemoryToolBridge.toLoopTools(
                specs = memSpecs,
                agentScopeLabel = scopeLabel,
                lifecycleListener = lifecycleListener,
                recordExecution = true,
            )
        }

        val scheduler = if (enableSubagents && depth < subagentConfig.maxDepth) {
            SubagentScheduler(
                depth = depth,
                config = subagentConfig,
                runtimeFactory = { spec ->
                    createSelfSimilarSubagentRuntime(
                        spec = spec,
                        session = session,
                        parentBinding = binding,
                        useDirectImageInput = useDirectImageInput,
                        effectiveEnableMemory = effectiveEnableMemory,
                        memoryRuntime = memoryRuntime,
                        availablePrivileges = availablePrivileges,
                    )
                },
            )
        } else {
            null
        }
        if (scheduler != null) {
            extraDefs += scheduler.createTools()
        }

        val combinedCatalog = koogCatalog.withTools(extraDefs)
        return MainAgentToolsBundle(
            catalog = combinedCatalog,
            directImageToolSet = directImageToolSet,
            managers = managers,
            virtualDisplays = virtualDisplays,
            subagentScheduler = scheduler,
        )
    }

    private fun createSelfSimilarSubagentRuntime(
        spec: SubagentSpawnSpec,
        session: ChatSession,
        parentBinding: ChatModelBinding,
        useDirectImageInput: Boolean,
        effectiveEnableMemory: Boolean,
        memoryRuntime: LyraMemoryRuntime?,
        availablePrivileges: Set<AndroidPrivilege>,
    ): SubagentRuntime = ManagedSubagentRuntime(
        spec = spec,
        session = session,
        parentBinding = parentBinding,
        useDirectImageInput = useDirectImageInput,
        effectiveEnableMemory = effectiveEnableMemory,
        memoryRuntime = memoryRuntime,
        availablePrivileges = availablePrivileges,
    )

    /**
     * Self-similar subagent runtime: clones the Main AI's full [AgentLoop], model binding,
     * auto-multimodal vision routing, all tool capabilities, and nested [SubagentScheduler]
     * (at `depth + 1` up to `subagentConfig.maxDepth`), while forbidding long-term memory writes
     * and cleaning up all owned managers & virtual displays in `finally`.
     */
    private inner class ManagedSubagentRuntime(
        private val spec: SubagentSpawnSpec,
        private val session: ChatSession,
        private val parentBinding: ChatModelBinding,
        private val useDirectImageInput: Boolean,
        private val effectiveEnableMemory: Boolean,
        private val memoryRuntime: LyraMemoryRuntime?,
        private val availablePrivileges: Set<AndroidPrivilege>,
    ) : SubagentRuntime {
        private val stateFlow = MutableStateFlow(AgentSnapshot())
        override val snapshot: StateFlow<AgentSnapshot> = stateFlow.asStateFlow()

        private val cancelled = AtomicBoolean(false)
        @Volatile private var innerRuntime: AgentLoopSubagentRuntime? = null
        @Volatile private var bundle: MainAgentToolsBundle? = null

        override suspend fun execute(task: String): AgentOutcome {
            if (cancelled.get()) {
                return AgentOutcome.UserCancelled(
                    top.aaa000111.maid.agent.loop.core.AgentRound(spec.parentRunId, 1),
                )
            }
            val subagentSessionId = "${session.id}#subagent-${spec.taskId}"
            val binding = runCatching {
                modelBindingProvider?.invoke() ?: resolveDefaultModelBinding(modelRoles)
            }.getOrDefault(parentBinding)

            val subAccess = MemoryAccess(agentId = "subagent_${spec.taskId}", workspace = session.id)
            val subTracker = if (effectiveEnableMemory && memoryRuntime != null) {
                memoryRuntime.createSessionTracker(subAccess)
            } else {
                null
            }
            val subMemoryContext = if (effectiveEnableMemory && memoryRuntime != null && subTracker != null) {
                val pinned = memoryRuntime.pinContext(subAccess, subTracker)
                memoryRuntime.formatInjectedContext(pinned)
            } else {
                null
            }

            val createdBundle = buildToolBundle(
                session = session,
                depth = spec.depth,
                useDirectImageInput = useDirectImageInput,
                binding = binding,
                effectiveEnableMemory = effectiveEnableMemory,
                memoryRuntime = memoryRuntime,
                memoryAccess = subAccess,
                memoryTracker = subTracker,
                availablePrivileges = availablePrivileges,
                publishToolCards = false,
            )
            bundle = createdBundle

            return try {
                val subSystemPrompt = buildEffectiveSystemPrompt(
                    baseSystemPrompt = systemPrompt + taskSkillGuidance(
                        intentQuery = task,
                        agentType = "CHAT",
                        availablePrivileges = availablePrivileges.mapTo(HashSet()) { it.name },
                    ) + "\n\n[子代理运行说明]\n你是主智能体派生的自相似子代理（深度 ${spec.depth}/${subagentConfig.maxDepth}，任务标题：${spec.title}）。" +
                        "你拥有与主智能体相同的工具能力，但不得向跨会话长期记忆写入新事实。请专注完成分配的子任务，并向主智能体返回清晰、完整、可验证的结果。",
                    personaText = "",
                    locationContext = "",
                    crossChatMemoryEnabled = effectiveEnableMemory,
                    availablePrivileges = availablePrivileges,
                    hasDirectImageReadTool = createdBundle.directImageToolSet != null,
                    hasSubagents = createdBundle.subagentScheduler != null && spec.depth < subagentConfig.maxDepth,
                    maxIterations = spec.maxToolRounds,
                )

                val supportsTools = LLMCapability.Tools in binding.model.capabilities
                val effectiveCatalog = if (supportsTools) createdBundle.catalog else LoopToolCatalog.EMPTY
                val initialPrompt = prompt(
                    id = "${PROMPT_ID}_subagent_${spec.depth}",
                    params = LLMParams(temperature = temperature),
                ) {
                    system(subSystemPrompt)
                }
                val modelInput = ModelInput(
                    initialPrompt = initialPrompt,
                    tools = effectiveCatalog.visibleDescriptors(),
                    options = GenerationOptions(streaming = streaming),
                    memoryContext = subMemoryContext,
                )
                val loop = AgentLoop(
                    provider = KoogModelProvider(binding, modelInput),
                    toolCatalog = effectiveCatalog,
                    config = AgentLoopConfig(
                        maxToolRounds = if (supportsTools) spec.maxToolRounds else 0,
                    ),
                )
                val delegate = AgentLoopSubagentRuntime(
                    subagentSessionId = subagentSessionId,
                    loop = loop,
                    nestedScheduler = createdBundle.subagentScheduler,
                )
                innerRuntime = delegate

                if (cancelled.get()) {
                    delegate.cancel()
                }

                withContext(ChatSessionContext(session)) {
                    coroutineScope {
                        val observer = launch {
                            delegate.snapshot.collect { stateFlow.value = it }
                        }
                        try {
                            delegate.execute(task)
                        } finally {
                            observer.cancel()
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    runCatching { innerRuntime?.close() }
                    createdBundle.closeAsync()
                    innerRuntime = null
                    bundle = null
                }
            }
        }

        override fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            runCatching { innerRuntime?.cancel() }
            runCatching { bundle?.cancelSync() }
        }

        override fun close() {
            cancel()
            runCatching { innerRuntime?.close() }
            runCatching { bundle?.cancelSync() }
            innerRuntime = null
            bundle = null
        }
    }

    private fun createSessionToolLifecycleListener(
        session: ChatSession,
        agentScopeLabel: String,
    ): ToolLifecycleListener = object : ToolLifecycleListener {
        override suspend fun onToolStart(
            context: LoopToolContext,
            toolName: String,
            argsJson: String,
        ): String {
            val displayLabel = ToolCallDisplayFormatter.formatToolDisplayLabel(toolName)
            val cardTitle = ToolCallDisplayFormatter.formatCardTitle(toolName, agentScopeLabel)
            val argsSummary = ToolCallDisplayFormatter.formatArgumentsSummary(argsJson)
            return session.beginToolCall(
                toolDisplayName = displayLabel,
                title = cardTitle,
                detail = argsSummary,
            )
        }

        override suspend fun onToolEnd(
            context: LoopToolContext,
            toolName: String,
            statusItemId: String?,
            result: ToolResult,
        ) {
            if (statusItemId == null) return
            val displayLabel = ToolCallDisplayFormatter.formatToolDisplayLabel(toolName)
            val argsSummary = ToolCallDisplayFormatter.formatArgumentsSummary(context.call.argumentsJson)
            session.endToolCall(
                itemId = statusItemId,
                toolDisplayName = displayLabel,
                completedDetail = ToolCallDisplayFormatter.formatCompletedDetail(
                    argsSummary = argsSummary,
                    rawResultText = result.text,
                ),
            )
        }

        override suspend fun onToolError(
            context: LoopToolContext,
            toolName: String,
            statusItemId: String?,
            error: Throwable,
        ) {
            if (statusItemId == null) return
            val displayLabel = ToolCallDisplayFormatter.formatToolDisplayLabel(toolName)
            val argsSummary = ToolCallDisplayFormatter.formatArgumentsSummary(context.call.argumentsJson)
            session.endToolCall(
                itemId = statusItemId,
                toolDisplayName = displayLabel,
                completedDetail = ToolCallDisplayFormatter.formatCompletedDetail(
                    argsSummary = argsSummary,
                    rawResultText = "执行异常：${error.message ?: error::class.simpleName}",
                ),
            )
        }
    }

    fun historySnapshot(): List<Message> = defaultSession.historySnapshot()

    fun seedHistory(messages: List<Message>) {
        defaultSession.seedHistory(messages)
    }

    fun clearHistory() {
        defaultSession.clearHistory()
    }

    internal suspend fun resolveDirectImageInputMode(): Boolean {
        if (directImageInputProvider != null) {
            return directImageInputProvider.invoke()
        }
        return isMainSameAsVision()
    }

    internal suspend fun resolveWakeAttachments(
        session: ChatSession,
        input: UserInput,
    ): List<Attachment.Image> {
        val imageUris = input.normalizedImageUris
        if (imageUris.isEmpty() || !resolveDirectImageInputMode()) return emptyList()
        val resolver = imageAttachmentResolver ?: VisionToolSet::resolveImageAttachment
        return imageUris.mapNotNull { uri ->
            val accessed = session.accessAttachmentUri(uri)
            runCatching { resolver(accessed) }.getOrNull()
        }
    }

    private suspend fun prepareUserPromptPayload(
        input: UserInput,
        useDirectImageInput: Boolean,
        session: ChatSession,
        turnFileAttachments: List<SessionAttachment> = emptyList(),
        turnImageAttachments: List<SessionAttachment> = emptyList(),
    ): Pair<String, List<Attachment.Image>> {
        val imageUris = input.normalizedImageUris
        val fileUris = input.normalizedFileUris

        if (!useDirectImageInput || imageUris.isEmpty()) {
            val formattedText = buildFormattedUserMessage(
                text = input.normalizedText,
                fileUris = fileUris,
                imageUris = imageUris,
                imageUrisForTool = imageUris,
                unresolvedImageUris = emptyList(),
                hasDirectImages = false,
                sessionFileUriPool = session.fileUriPool,
                sessionImageUriPool = session.imageUriPool,
                turnFileAttachments = turnFileAttachments,
                turnImageAttachments = turnImageAttachments,
                sessionAttachments = session.attachments,
            )
            return formattedText to emptyList()
        }

        val resolver = imageAttachmentResolver ?: VisionToolSet::resolveImageAttachment
        val resolvedAttachments = mutableListOf<Attachment.Image>()
        val unresolvedUris = mutableListOf<String>()
        for (uri in imageUris) {
            val accessedUri = session.accessAttachmentUri(uri)
            val attachment = runCatching { resolver(accessedUri) }.getOrNull()
            if (attachment != null) {
                resolvedAttachments += attachment
            } else {
                unresolvedUris += uri
            }
        }

        val refreshedTurnImages = imageUris.mapNotNull { session.findAttachment(it) }
        val formattedText = buildFormattedUserMessage(
            text = input.normalizedText,
            fileUris = fileUris,
            imageUris = imageUris,
            imageUrisForTool = emptyList(),
            unresolvedImageUris = unresolvedUris,
            hasDirectImages = resolvedAttachments.isNotEmpty(),
            sessionFileUriPool = session.fileUriPool,
            sessionImageUriPool = session.imageUriPool,
            turnFileAttachments = turnFileAttachments,
            turnImageAttachments = refreshedTurnImages,
            sessionAttachments = session.attachments,
        )
        return formattedText to resolvedAttachments
    }

    private fun resolveMemoryRuntime(): LyraMemoryRuntime? {
        return memoryRuntimeProvider?.invoke() ?: AppRuntime.memoryRuntime
    }

    private suspend fun resolveEnableMemory(): Boolean {
        if (!enableMemory) return false
        crossChatMemoryEnabledProvider?.let { return it.invoke() }
        return if (AgentStepConfigRepository.isReady) {
            AgentStepConfigRepository.isCrossChatMemoryEnabled()
        } else {
            true
        }
    }

    private suspend fun resolvePersonaText(): String {
        if (personaProvider != null) {
            return personaProvider.invoke().trim()
        }
        return if (PersonaRepository.isReady) {
            PersonaRepository.getEffectivePersonaText()
        } else {
            ""
        }
    }

    private suspend fun resolveMaxToolRounds(): Int {
        maxIterationsProvider?.let { return it.invoke().coerceAtLeast(1) }
        maxIterations?.let { return it.coerceAtLeast(1) }
        return if (AgentStepConfigRepository.isReady) {
            AgentStepConfigRepository.getStepConfig().chatMaxIterations
        } else {
            DEFAULT_MAX_ITERATIONS
        }
    }

    companion object {
        const val AGENT_NAME = "chat_agent"
        const val PROMPT_ID = "chat_agent_prompt"
        const val DEFAULT_MAX_ITERATIONS = AgentStepConfig.DEFAULT_CHAT_MAX_ITERATIONS
        const val DEFAULT_TEMPERATURE = 0.7

        val DEFAULT_MODEL_ROLES: List<ModelRole> = listOf(
            ModelRole.MAIN,
        )

        val DEFAULT_SYSTEM_PROMPT: String
            get() = PromptResources.read("chat/system.md")

        internal fun isSameModelSelection(
            first: RoleModelSelection?,
            second: RoleModelSelection?,
        ): Boolean = top.aaa000111.maid.provider.isSameModelSelection(first, second)

        internal suspend fun isMainSameAsVision(): Boolean =
            AppRuntime.isMainModelSameAsVisionModel()

        private fun mergeTools(
            base: ToolRegistry,
            extra: ToolRegistry,
        ): ToolRegistry {
            val existingNames = base.tools.mapTo(HashSet()) { it.name }
            val additionalTools = extra.tools.filter { it.name !in existingNames }
            return if (additionalTools.isEmpty()) {
                base
            } else {
                base + ToolRegistry { tools(additionalTools) }
            }
        }

        internal fun buildDreamMessages(
            userText: String,
            exchanges: List<ToolExchange>,
            assistantReply: String,
        ): List<DreamMessageItem> = buildList {
            var seq = 0
            fun nextId(prefix: String) = "${prefix}_${++seq}_${java.util.UUID.randomUUID().toString().take(8)}"

            if (userText.isNotBlank()) {
                add(DreamMessageItem(messageId = nextId("u"), role = DreamMessageRole.USER, text = userText))
            }
            for (exchange in exchanges) {
                val calls = exchange.output.toolCalls.map { call ->
                    DreamToolCall(id = call.callId, name = call.name)
                }
                if (exchange.output.text.isNotBlank() || calls.isNotEmpty()) {
                    add(
                        DreamMessageItem(
                            messageId = nextId("a"),
                            role = DreamMessageRole.ASSISTANT,
                            text = exchange.output.text,
                            toolCalls = calls,
                        ),
                    )
                }
                val callNames = exchange.output.toolCalls.associate { it.callId to it.name }
                val mappedResults = exchange.results.map { result ->
                    DreamToolResult(
                        callId = result.callId,
                        name = callNames[result.callId],
                        text = result.text,
                        isError = result.isError,
                    )
                }
                if (mappedResults.isNotEmpty()) {
                    add(
                        DreamMessageItem(
                            messageId = nextId("t"),
                            role = DreamMessageRole.TOOL,
                            toolResults = mappedResults,
                        ),
                    )
                }
                exchange.wakeInput?.let { wake ->
                    if (wake.text.isNotBlank()) {
                        add(DreamMessageItem(messageId = nextId("w"), role = DreamMessageRole.USER, text = wake.text))
                    }
                }
            }
            if (assistantReply.isNotBlank()) {
                add(DreamMessageItem(messageId = nextId("a"), role = DreamMessageRole.ASSISTANT, text = assistantReply))
            }
        }

        internal fun buildFormattedUserMessage(
            text: String,
            fileUris: List<String>,
            imageUris: List<String> = emptyList(),
            imageUrisForTool: List<String> = imageUris,
            unresolvedImageUris: List<String> = emptyList(),
            hasDirectImages: Boolean = false,
            sessionFileUriPool: List<String> = emptyList(),
            sessionImageUriPool: List<String> = emptyList(),
            turnFileAttachments: List<SessionAttachment> = emptyList(),
            turnImageAttachments: List<SessionAttachment> = emptyList(),
            sessionAttachments: List<SessionAttachment> = emptyList(),
        ): String {
            val effectiveTurnImageUris = (imageUris + imageUrisForTool + unresolvedImageUris).distinct()
            val baseText = text.ifEmpty {
                when {
                    hasDirectImages || effectiveTurnImageUris.isNotEmpty() ->
                        "请查看我发送的图片。"
                    fileUris.isNotEmpty() -> "请查看我发送的文件。"
                    else -> ""
                }
            }

            val allKnownAttachments = if (sessionAttachments.isNotEmpty()) {
                sessionAttachments
            } else {
                ChatSession.mergeAttachmentsWithUris(
                    existing = turnFileAttachments + turnImageAttachments,
                    fileUris = sessionFileUriPool + fileUris,
                    imageUris = sessionImageUriPool + effectiveTurnImageUris,
                )
            }

            fun resolveAttachment(uri: String, isImage: Boolean): SessionAttachment {
                return allKnownAttachments.firstOrNull {
                    it.uri == uri || it.originalUri == uri || it.id == uri
                } ?: SessionAttachment(
                    id = if (isImage) "img_1" else "file_1",
                    description = SessionAttachment.defaultDescriptionFor(uri = uri, isImage = isImage),
                    uri = uri,
                    originalUri = uri,
                    isImage = isImage,
                )
            }

            return buildString {
                append(baseText)
                if (effectiveTurnImageUris.isNotEmpty() || hasDirectImages) {
                    appendLine()
                    appendLine()
                    appendLine(PromptResources.read("chat/user_images_header.md"))
                    if (hasDirectImages) {
                        appendLine(PromptResources.read("chat/user_images_direct.md"))
                    } else if (imageUrisForTool.isNotEmpty()) {
                        appendLine(PromptResources.read("chat/user_images_tool.md"))
                    }
                    effectiveTurnImageUris.forEach { uri ->
                        val att = resolveAttachment(uri, isImage = true)
                        appendLine("- id=${att.id} | 文件名: ${att.normalizedFileName} | 描述: ${att.normalizedDescription} | uri=${att.uri}")
                        appendLine("- ${att.originalUri}")
                    }
                }
                if (unresolvedImageUris.isNotEmpty()) {
                    appendLine()
                    appendLine()
                    appendLine("[未能直接读取为多模态附件的用户图片（信息来源：来自用户的图片）]")
                    unresolvedImageUris.forEach { uri ->
                        val att = resolveAttachment(uri, isImage = true)
                        appendLine("- id=${att.id} | 文件名: ${att.normalizedFileName} | 描述: ${att.normalizedDescription} | uri=${att.uri}")
                    }
                }
                if (fileUris.isNotEmpty()) {
                    appendLine()
                    appendLine()
                    appendLine(PromptResources.read("chat/user_files_header.md"))
                    fileUris.forEach { uri ->
                        val att = resolveAttachment(uri, isImage = false)
                        appendLine("- id=${att.id} | 文件名: ${att.normalizedFileName} | 描述: ${att.normalizedDescription} | uri=${att.uri}")
                        appendLine("- ${att.originalUri}")
                    }
                }
                if (sessionFileUriPool.isNotEmpty() || sessionImageUriPool.isNotEmpty() || sessionAttachments.isNotEmpty()) {
                    appendLine()
                    appendLine()
                    appendLine("[当前会话公用 URI 池（信息来源：当前会话历次输入累计暂存的文件与图片 URI）]")
                    appendLine(PromptResources.read("chat/attachment_pool.md"))
                    val fileAtts = allKnownAttachments.filterNot { it.isImage }
                    val imageAtts = allKnownAttachments.filter { it.isImage }
                    fileAtts.forEach { att ->
                        appendLine("- [文件] id=${att.id} | 文件名: ${att.normalizedFileName} | 描述: ${att.normalizedDescription} | uri=${att.uri}")
                    }
                    sessionFileUriPool.forEach { uri ->
                        appendLine("- [文件 URI] $uri")
                    }
                    imageAtts.forEach { att ->
                        appendLine("- [图片] id=${att.id} | 文件名: ${att.normalizedFileName} | 描述: ${att.normalizedDescription} | uri=${att.uri}")
                    }
                    sessionImageUriPool.forEach { uri ->
                        appendLine("- [图片 URI] $uri")
                    }
                }
            }.trimEnd()
        }

        internal fun buildEffectiveSystemPrompt(
            baseSystemPrompt: String,
            personaText: String,
            crossChatMemoryEnabled: Boolean = true,
            availablePrivileges: Set<AndroidPrivilege> = emptySet(),
            hasDirectImageReadTool: Boolean = false,
            hasSubagents: Boolean = true,
            maxIterations: Int = DEFAULT_MAX_ITERATIONS,
            locationContext: String = "",
        ): String {
            val trimmedBase = baseSystemPrompt.trim()
            val trimmedPersona = personaText.trim()
            val safeMaxIterations = maxIterations.coerceAtLeast(1)
            val stepLimitSection = buildString {
                appendLine("[当前执行轮次限制]")
                append("当前主智能体单次运行最大工具调用轮次上限为 $safeMaxIterations 轮。")
                append(PromptResources.read("chat/step_budget.md"))
            }
            val sourceSection = buildString {
                appendLine(PromptResources.read("chat/context_sources.md"))
                if (crossChatMemoryEnabled) {
                    append(PromptResources.read("chat/memory_enabled.md"))
                } else {
                    append(PromptResources.read("chat/memory_disabled.md"))
                }
            }

            val sections = mutableListOf<String>()
            if (trimmedBase.isNotEmpty()) {
                sections += trimmedBase
            }
            sections += stepLimitSection
            sections += sourceSection
            if (locationContext.isNotBlank()) {
                sections += PromptResources.read("chat/location_context.md") + "\n" + locationContext.trim()
            }
            if (hasDirectImageReadTool) {
                sections += PromptResources.read("chat/direct_images.md")
            }
            if (hasSubagents) {
                sections += "[自相似子代理说明]\n可调用 `subagent_run(task, title?, max_rounds?)` 派生与你能力相同的子代理并行处理独立子目标；使用 `monitor(id)`、`wait(id)`、`yield()` 跟踪并收集结果，使用 `subagent_cancel(id)` 停止指定子代理。"
            }
            sections += ToolsetPermissionCatalog.buildPromptGuidance(availablePrivileges)
            if (trimmedPersona.isNotEmpty()) {
                sections += buildString {
                    appendLine(PromptResources.read("chat/persona_intro.md"))
                    append(trimmedPersona)
                }
            }
            return sections.joinToString("\n\n")
        }

        internal suspend fun resolveDefaultModelBinding(
            preferredRoles: List<ModelRole> = DEFAULT_MODEL_ROLES,
        ): ChatModelBinding {
            return AppRuntime.resolveModelBinding(
                preferredRoles = preferredRoles.ifEmpty { DEFAULT_MODEL_ROLES },
            )
        }
    }
}
