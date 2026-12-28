package top.aaa000111.maid.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import top.aaa000111.maid.R
import top.aaa000111.maid.agent.ChatAgent
import top.aaa000111.maid.agent.ChatAgentManager
import top.aaa000111.maid.agent.loop.ConversationTurn
import top.aaa000111.maid.agent.loop.guard.ApprovalRequest
import top.aaa000111.maid.agent.loop.persistence.SnapshotRole
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiSnapshot
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiSource
import top.aaa000111.maid.agent.loop.provider.ModelProviderException
import top.aaa000111.maid.agent.loop.subagent.SubagentUiState
import top.aaa000111.maid.learning.LearningRuntime
import top.aaa000111.maid.learning.TaskExecutionContext
import top.aaa000111.maid.learning.TaskRecorder
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.LlmProviderRegistry
import top.aaa000111.maid.provider.ModelConfigRepository
import top.aaa000111.maid.provider.ModelRole
import top.aaa000111.maid.provider.ProviderAvailability
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 负责验证主模型（[ModelRole.MAIN]）及凭据是否已就绪的前置检查结果。
 */
sealed interface ChatModelAvailability {
    data object Ready : ChatModelAvailability
    data class Unavailable(val noticeMessage: String) : ChatModelAvailability
}

fun interface ChatModelAvailabilityChecker {
    suspend fun checkAvailability(): ChatModelAvailability
}

/**
 * 独立的后台对话任务调度器：
 * 1. 持有独立线程池调度器与 [SupervisorJob] 协程作用域，完全脱离 `Activity` / `ChatViewModel.viewModelScope` 生命周期；
 * 2. 统一管理应用级 [ChatSession] 列表及每个会话的后台运行状态；
 * 3. 所有用户输入与定时任务统一经由 [ConversationTurn] + LyraLab `AgentLoop` 执行，支持流式输出、
 *    `Yielding` 中途补充输入、失败重试、断点恢复、统一审批队列与子代理管理；
 * 4. 切换或新建 GUI 会话不会中断任何正在后台执行的会话任务。
 */
class ChatTaskDispatcher(
    chatAgent: ChatAgent? = null,
    private val workerDispatcher: CoroutineDispatcher = createDefaultWorkerDispatcher(),
    private val ownsWorkerDispatcher: Boolean = true,
    private val availabilityChecker: ChatModelAvailabilityChecker = DefaultChatModelAvailabilityChecker(),
    private val sessionStore: ChatSessionStore? = null,
    private val taskRecorder: TaskRecorder? = null,
    chatManager: ChatAgentManager? = null,
    private val conversationFailure: ((ModelProviderException.Kind?) -> String)? = null,
    private val sessionTitleGenerator: (suspend (String) -> String?)? = null,
) : AgentLoopUiSource {
    val agentManager = chatManager ?: ChatAgentManager(chatAgent ?: ChatAgent(), workerDispatcher)
    private val scopeJob = SupervisorJob()
    private val executionScope = CoroutineScope(scopeJob + workerDispatcher)

    private val sessionLock = Any()
    private class ActiveTurn(val job: Job, val conversation: ConversationTurn)
    private val activeTurns = mutableMapOf<String, ActiveTurn>()
    private val retryableTurns = mutableMapOf<String, ConversationTurn>()
    private val noSnapshot = MutableStateFlow<AgentLoopUiSnapshot?>(null).asStateFlow()
    private val noApproval = MutableStateFlow<ApprovalRequest?>(null).asStateFlow()
    private val noSubagents = MutableStateFlow<List<SubagentUiState>>(emptyList()).asStateFlow()
    private val sessionCounter = AtomicInteger(0)

    private val _sessions = MutableStateFlow<List<ChatSession>>(emptyList())
    val sessions: StateFlow<List<ChatSession>> = _sessions.asStateFlow()

    private val _runningSessionIds = MutableStateFlow<Set<String>>(emptySet())
    val runningSessionIds: StateFlow<Set<String>> = _runningSessionIds.asStateFlow()

    init {
        restorePersistedSessionsLocked()
    }

    fun ensureInitialSession(defaultTitlePrefix: String): ChatSession {
        synchronized(sessionLock) {
            val existing = _sessions.value.firstOrNull()
            if (existing != null) return existing
            val created = createManagedSession(
                title = defaultTitlePrefix,
                defaultTitlePrefix = defaultTitlePrefix,
            )
            sessionCounter.compareAndSet(0, 1)
            _sessions.value = listOf(created)
            persistSession(created.toPersistedSnapshot())
            return created
        }
    }

    fun preferredInitialSession(defaultTitlePrefix: String): ChatSession {
        synchronized(sessionLock) {
            val currentSessions = _sessions.value
            if (currentSessions.isEmpty()) {
                val created = ensureInitialSession(defaultTitlePrefix)
                sessionStore?.setActiveSessionId(created.id)
                return created
            }
            val savedActiveId = sessionStore?.getActiveSessionId()
            val matched = savedActiveId?.let { targetId ->
                currentSessions.firstOrNull { it.id == targetId }
            }
            val selected = matched ?: currentSessions.first()
            if (matched == null) {
                sessionStore?.setActiveSessionId(selected.id)
            }
            return selected
        }
    }

    fun markActiveSession(sessionId: String) {
        if (sessionId.isBlank()) return
        sessionStore?.setActiveSessionId(sessionId)
    }

    fun createNewSession(defaultTitlePrefix: String): ChatSession {
        synchronized(sessionLock) {
            val nextIndex = (_sessions.value.size + 1).coerceAtLeast(sessionCounter.incrementAndGet())
            val title = if (_sessions.value.isEmpty()) {
                defaultTitlePrefix
            } else {
                "$defaultTitlePrefix $nextIndex"
            }
            val newSession = createManagedSession(
                title = title,
                defaultTitlePrefix = defaultTitlePrefix,
            )
            _sessions.value = listOf(newSession) + _sessions.value
            persistSession(newSession.toPersistedSnapshot())
            sessionStore?.setActiveSessionId(newSession.id)
            return newSession
        }
    }

    /**
     * 为后台定时任务创建新会话并持久化，不抢占用户当前正在查看的活跃会话。
     */
    fun createBackgroundSession(
        title: String,
        defaultTitlePrefix: String = ChatSession.DEFAULT_TITLE,
    ): ChatSession {
        synchronized(sessionLock) {
            sessionCounter.incrementAndGet()
            val resolvedTitle = title.trim().ifEmpty { defaultTitlePrefix }
            val newSession = createManagedSession(
                title = resolvedTitle,
                defaultTitlePrefix = defaultTitlePrefix,
            )
            val hadSessions = _sessions.value.isNotEmpty()
            _sessions.value = listOf(newSession) + _sessions.value
            persistSession(newSession.toPersistedSnapshot())
            if (!hadSessions) {
                sessionStore?.setActiveSessionId(newSession.id)
            }
            return newSession
        }
    }

    fun deleteSession(
        sessionId: String,
        defaultTitlePrefix: String = ChatSession.DEFAULT_TITLE,
    ): ChatSession {
        stopSession(sessionId)
        val disposedRetry: ConversationTurn?
        synchronized(sessionLock) {
            disposedRetry = retryableTurns.remove(sessionId)
            val target = findSession(sessionId)
            target?.approvalQueue?.cancelAll()
            target?.taskStore?.cancel()
            val remaining = _sessions.value.filterNot { it.id == sessionId }
            sessionStore?.deleteSession(sessionId)
            SessionAttachmentStorage.deleteSessionInternalFiles(sessionId)
            if (remaining.isEmpty()) {
                val fallback = createManagedSession(
                    title = defaultTitlePrefix,
                    defaultTitlePrefix = defaultTitlePrefix,
                )
                sessionCounter.compareAndSet(0, 1)
                _sessions.value = listOf(fallback)
                persistSession(fallback.toPersistedSnapshot())
                sessionStore?.setActiveSessionId(fallback.id)
                if (disposedRetry != null) {
                    executionScope.launch { disposedRetry.dispose() }
                }
                return fallback
            }
            _sessions.value = remaining
            val currentActiveId = sessionStore?.getActiveSessionId()
            val nextPreferred = remaining.first()
            if (currentActiveId == null || currentActiveId == sessionId) {
                sessionStore?.setActiveSessionId(nextPreferred.id)
            }
            if (disposedRetry != null) {
                executionScope.launch { disposedRetry.dispose() }
            }
            return nextPreferred
        }
    }

    /**
     * 清空所有历史对话会话与对应的内部附件目录，并创建一个干净的初始会话。
     */
    fun clearAllSessions(
        defaultTitlePrefix: String = ChatSession.DEFAULT_TITLE,
    ): ChatSession {
        val existingIds: List<String>
        synchronized(sessionLock) {
            existingIds = _sessions.value.map { it.id }
        }
        existingIds.forEach { id -> stopSession(id) }
        val toDispose: List<ConversationTurn>
        synchronized(sessionLock) {
            toDispose = retryableTurns.values.toList()
            retryableTurns.clear()
            _sessions.value.forEach { session ->
                session.approvalQueue.cancelAll()
                session.taskStore.cancel()
            }
            SessionAttachmentStorage.deleteAllSessionsInternalFiles(existingIds)
            sessionStore?.clearAllSessions()
            sessionCounter.set(1)
            val fresh = createManagedSession(
                title = defaultTitlePrefix,
                defaultTitlePrefix = defaultTitlePrefix,
            )
            _sessions.value = listOf(fresh)
            persistSession(fresh.toPersistedSnapshot())
            sessionStore?.setActiveSessionId(fresh.id)
            if (toDispose.isNotEmpty()) {
                executionScope.launch { toDispose.forEach { it.dispose() } }
            }
            return fresh
        }
    }

    private fun restorePersistedSessionsLocked() {
        val store = sessionStore ?: return
        val persisted = runCatching { store.loadAllSessions() }.getOrDefault(emptyList())
        if (persisted.isEmpty()) return
        synchronized(sessionLock) {
            if (_sessions.value.isNotEmpty()) return
            val restored = persisted.map { entry ->
                ChatSession(
                    id = entry.id,
                    title = entry.title,
                    createdAtMillis = entry.createdAtMillis,
                    updatedAtMillis = entry.updatedAtMillis,
                    items = entry.items,
                    history = entry.history,
                    fileUriPool = entry.fileUriPool,
                    imageUriPool = entry.imageUriPool,
                    attachments = entry.attachments,
                    restoredAgent = entry.agentSnapshot,
                    chatManager = agentManager,
                    defaultTitlePrefix = entry.defaultTitlePrefix,
                    onPersist = ::persistSession,
                )
            }
            _sessions.value = restored
            sessionCounter.set(restored.size)
        }
    }

    private fun createManagedSession(
        title: String,
        defaultTitlePrefix: String,
    ): ChatSession = ChatSession(
        title = title,
        chatManager = agentManager,
        defaultTitlePrefix = defaultTitlePrefix,
        onPersist = ::persistSession,
    )

    private fun persistSession(snapshot: PersistedChatSession) {
        val store = sessionStore ?: return
        synchronized(sessionLock) {
            val session = findSession(snapshot.id) ?: return
            store.enqueueSave(session.toPersistedSnapshot())
        }
    }

    fun findSession(sessionId: String): ChatSession? {
        return _sessions.value.firstOrNull { it.id == sessionId }
    }

    override fun snapshots(sessionId: String): StateFlow<AgentLoopUiSnapshot?> =
        findSession(sessionId)?.loopSnapshots ?: noSnapshot

    fun pendingApproval(sessionId: String): StateFlow<ApprovalRequest?> =
        findSession(sessionId)?.approvalQueue?.pendingRequest ?: noApproval

    fun respondApproval(sessionId: String, requestId: UUID, approved: Boolean): Boolean =
        findSession(sessionId)?.approvalQueue?.respond(requestId, approved) == true

    fun subagents(sessionId: String): StateFlow<List<SubagentUiState>> =
        findSession(sessionId)?.subagents ?: noSubagents

    fun cancelSubagent(sessionId: String, taskId: String): Boolean {
        val active = synchronized(sessionLock) { activeTurns[sessionId] } ?: return false
        return active.conversation.cancelSubagent(taskId)
    }

    fun isSessionGenerating(sessionId: String): Boolean {
        return sessionId in _runningSessionIds.value
    }

    fun isAnyGenerating(): Boolean {
        return _runningSessionIds.value.isNotEmpty()
    }

    fun isSessionYielding(sessionId: String): Boolean {
        return synchronized(sessionLock) { activeTurns[sessionId]?.conversation?.isYielding() == true }
    }

    /** 统一的主 AI 发送入口（替代旧的普通对话/任务模式分流）。 */
    fun submitMessage(session: ChatSession, input: UserInput): Boolean = submitUnified(session, input)

    /** 兼容旧调用方（含 `ScheduledTaskExecutor` 与单测），统一路由到同一主 AI 循环。 */
    fun submitInput(session: ChatSession, input: UserInput): Boolean = submitUnified(session, input)

    private fun submitUnified(session: ChatSession, input: UserInput): Boolean {
        if (!scopeJob.isActive) return false
        val normalized = input.normalized()
        if (normalized.isBlank) return false

        if (session.hasPendingQuestion()) {
            executionScope.launch {
                runCatching {
                    suspend fun deliver() = session.inputForTurn(
                        normalized, agentManager, conversation = null, supplementalOnly = true,
                    )
                    val recorder = taskRecorder ?: LearningRuntime.recorderOrNull()
                    if (recorder != null) recorder.withActiveTask(session.id) { deliver() } else deliver()
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    session.appendSystemNotice(
                        message = "处理输入失败：${error.message ?: "未知错误"}",
                        isError = true,
                    )
                }
            }
            return true
        }

        // If the active run is currently Yielding on wait/yield, wake it with the new user input
        // without interrupting running background subagents or async tasks.
        val yieldingTurn = synchronized(sessionLock) {
            activeTurns[session.id]?.conversation?.takeIf { it.isYielding() }
        }
        if (yieldingTurn != null) {
            executionScope.launch {
                val userItem = session.recordUserInput(normalized)
                currentCoroutineContext()[TaskExecutionContext]?.recordInput("YIELD_WAKE_INPUT", userItem.id)
                val attachments = runCatching {
                    agentManager.resolveWakeAttachments(session, normalized)
                }.getOrDefault(emptyList())
                val wakeText = normalized.text.ifBlank { "（用户发送了补充附件）" }
                yieldingTurn.wakeWithInput(wakeText, attachments)
            }
            return true
        }

        val previousRetry: ConversationTurn?
        synchronized(sessionLock) {
            if (!scopeJob.isActive || session.id in activeTurns) return false
            if (_sessions.value.isNotEmpty() && findSession(session.id) !== session) {
                // Allow standalone test sessions not registered in _sessions, reject deleted sessions
                // only if another session with the same id exists.
                if (_sessions.value.any { it.id == session.id }) return false
            }
            previousRetry = retryableTurns.remove(session.id)
            lateinit var conversation: ConversationTurn
            conversation = ConversationTurn(session) { action ->
                synchronized(sessionLock) {
                    val current = activeTurns[session.id]
                    if (current != null && current.conversation === conversation && current.job.isActive) {
                        action()
                        true
                    } else false
                }
            }
            lateinit var active: ActiveTurn
            val launchedJob = executionScope.launch(start = CoroutineStart.LAZY) {
                previousRetry?.dispose()
                var terminal = AgentLoopUiPhase.Failed
                try {
                    val shouldGenerateTitle = sessionTitleGenerator != null &&
                        normalized.text.isNotBlank() && session.canGenerateTitle()
                    val reply = withTaskEvidence(session.id) {
                        val availability = availabilityChecker.checkAvailability()
                        currentCoroutineContext().ensureActive()
                        when (availability) {
                            is ChatModelAvailability.Unavailable -> {
                                val inputItem = synchronized(sessionLock) {
                                    if (activeTurns[session.id] !== active) throw CancellationException()
                                    val user = session.recordUserInput(normalized)
                                    session.appendSystemNotice(message = availability.noticeMessage, isError = true)
                                    user
                                }
                                currentCoroutineContext()[TaskExecutionContext]?.recordInput("USER_REQUEST", inputItem.id)
                                (taskRecorder ?: LearningRuntime.recorderOrNull())?.rejectCurrent("model_unavailable")
                                return@withTaskEvidence null
                            }

                            ChatModelAvailability.Ready -> Unit
                        }

                        session.inputForTurn(normalized, agentManager, conversation) as? ChatInputResult.ModelReplied
                    }
                    if (reply != null) terminal = AgentLoopUiPhase.Completed
                    if (shouldGenerateTitle && !reply?.reply?.content.isNullOrBlank()) {
                        launchSessionTitleGeneration(session, normalized.text)
                    }
                } catch (e: CancellationException) {
                    terminal = AgentLoopUiPhase.Cancelled
                    throw e
                } catch (e: Throwable) {
                    synchronized(sessionLock) {
                        if (activeTurns[session.id] === active) {
                            val message = formatFailureMessage(e)
                            session.appendSystemNotice(message, isError = true)
                        }
                    }
                } finally {
                    val shouldDispose = synchronized(sessionLock) {
                        if (activeTurns.remove(session.id, active)) {
                            val keepRetry = terminal == AgentLoopUiPhase.Failed && conversation.canRetry()
                            if (keepRetry) {
                                retryableTurns[session.id] = conversation
                            } else {
                                conversation.finish(terminal)
                            }
                            _runningSessionIds.update { it - session.id }
                            !keepRetry
                        } else {
                            true
                        }
                    }
                    if (shouldDispose) {
                        conversation.disposeResourcesOnly()
                    }
                }
            }

            active = ActiveTurn(launchedJob, conversation)
            activeTurns[session.id] = active
            conversation.start()
            if (activeTurns[session.id] === active) {
                _runningSessionIds.update { it + session.id }
                launchedJob.start()
            }
            return true
        }
    }

    /** Retry the last failed retryable turn without duplicating user input or committed tool batches. */
    fun retrySession(sessionId: String): Boolean {
        val session = findSession(sessionId) ?: return false
        synchronized(sessionLock) {
            if (!scopeJob.isActive || sessionId in activeTurns) return false
            val savedTurn = retryableTurns.remove(sessionId)?.takeIf { it.canRetry() } ?: return false
            lateinit var active: ActiveTurn
            val launchedJob = executionScope.launch(start = CoroutineStart.LAZY) {
                var terminal = AgentLoopUiPhase.Failed
                try {
                    val reply = withTaskEvidence(sessionId) {
                        val availability = availabilityChecker.checkAvailability()
                        currentCoroutineContext().ensureActive()
                        if (availability is ChatModelAvailability.Unavailable) {
                            session.appendSystemNotice(message = availability.noticeMessage, isError = true)
                            return@withTaskEvidence null
                        }
                        agentManager.retryConversation(session, savedTurn)
                    }
                    if (reply != null) terminal = AgentLoopUiPhase.Completed
                } catch (e: CancellationException) {
                    terminal = AgentLoopUiPhase.Cancelled
                    throw e
                } catch (e: Throwable) {
                    synchronized(sessionLock) {
                        if (activeTurns[sessionId] === active) {
                            session.appendSystemNotice(formatFailureMessage(e), isError = true)
                        }
                    }
                } finally {
                    val shouldDispose = synchronized(sessionLock) {
                        if (activeTurns.remove(sessionId, active)) {
                            val keepRetry = terminal == AgentLoopUiPhase.Failed && savedTurn.canRetry()
                            if (keepRetry) {
                                retryableTurns[sessionId] = savedTurn
                            } else {
                                savedTurn.finish(terminal)
                            }
                            _runningSessionIds.update { it - sessionId }
                            !keepRetry
                        } else {
                            true
                        }
                    }
                    if (shouldDispose) {
                        savedTurn.disposeResourcesOnly()
                    }
                }
            }
            active = ActiveTurn(launchedJob, savedTurn)
            activeTurns[sessionId] = active
            _runningSessionIds.update { it + sessionId }
            launchedJob.start()
            return true
        }
    }

    /** Resume a restored interrupted session (`resumePending == true`). */
    fun resumeSession(sessionId: String): Boolean {
        val session = findSession(sessionId) ?: return false
        val savedSnapshot = session.snapshot().agentSnapshot?.takeIf { it.resumePending } ?: return false
        val resumeText = savedSnapshot.messages.lastOrNull { it.role == SnapshotRole.USER }?.text
            ?: session.items.lastOrNull { it is ChatItem.UserMessage }?.let { (it as ChatItem.UserMessage).content }
            ?: "继续执行上次中断的任务。"
        if (resumeText.isBlank()) return false

        synchronized(sessionLock) {
            if (!scopeJob.isActive || sessionId in activeTurns) return false
            val previousRetry = retryableTurns.remove(sessionId)
            lateinit var active: ActiveTurn
            val conversation = ConversationTurn(session) { action ->
                synchronized(sessionLock) {
                    if (activeTurns[sessionId] === active && active.job.isActive) {
                        action()
                        true
                    } else false
                }
            }
            val launchedJob = executionScope.launch(start = CoroutineStart.LAZY) {
                previousRetry?.dispose()
                var terminal = AgentLoopUiPhase.Failed
                try {
                    val reply = withTaskEvidence(sessionId) {
                        val availability = availabilityChecker.checkAvailability()
                        currentCoroutineContext().ensureActive()
                        if (availability is ChatModelAvailability.Unavailable) {
                            session.appendSystemNotice(message = availability.noticeMessage, isError = true)
                            return@withTaskEvidence null
                        }
                        agentManager.chatWithDetails(
                            input = UserInput(text = resumeText),
                            session = session,
                            conversation = conversation,
                            restoredSnapshot = savedSnapshot,
                        )
                    }
                    if (reply != null) terminal = AgentLoopUiPhase.Completed
                } catch (e: CancellationException) {
                    terminal = AgentLoopUiPhase.Cancelled
                    throw e
                } catch (e: Throwable) {
                    synchronized(sessionLock) {
                        if (activeTurns[sessionId] === active) {
                            session.appendSystemNotice(formatFailureMessage(e), isError = true)
                        }
                    }
                } finally {
                    val shouldDispose = synchronized(sessionLock) {
                        if (activeTurns.remove(sessionId, active)) {
                            val keepRetry = terminal == AgentLoopUiPhase.Failed && conversation.canRetry()
                            if (keepRetry) {
                                retryableTurns[sessionId] = conversation
                            } else {
                                conversation.finish(terminal)
                            }
                            _runningSessionIds.update { it - sessionId }
                            !keepRetry
                        } else {
                            true
                        }
                    }
                    if (shouldDispose) {
                        conversation.disposeResourcesOnly()
                    }
                }
            }
            active = ActiveTurn(launchedJob, conversation)
            activeTurns[sessionId] = active
            conversation.start()
            _runningSessionIds.update { it + sessionId }
            launchedJob.start()
            return true
        }
    }

    fun dismissResume(sessionId: String) {
        val session = findSession(sessionId) ?: return
        synchronized(sessionLock) {
            if (sessionId in activeTurns) return
            session.clearResumePending()
        }
    }

    private fun formatFailureMessage(e: Throwable): String {
        val kind = generateSequence(e) { it.cause }.take(8)
            .filterIsInstance<ModelProviderException>().firstOrNull()?.kind
        return if (conversationFailure != null && kind != null) {
            conversationFailure.invoke(kind)
        } else if (conversationFailure != null && e is ModelProviderException) {
            conversationFailure.invoke(e.kind)
        } else {
            "对话请求失败：${e.message ?: kind?.name ?: "未知错误"}"
        }
    }

    private fun launchSessionTitleGeneration(session: ChatSession, firstMessage: String) {
        val generateTitle = sessionTitleGenerator ?: return
        executionScope.launch {
            if (findSession(session.id) !== session || session.hasExplicitTitle()) return@launch
            val title = try {
                withTimeoutOrNull(10_000L) { generateTitle(firstMessage) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch
            synchronized(sessionLock) {
                if (findSession(session.id) === session) {
                    session.applyGeneratedTitle(title)
                }
            }
        }
    }

    private suspend fun <T> withTaskEvidence(sessionId: String, block: suspend () -> T): T {
        val recorder = taskRecorder ?: LearningRuntime.recorderOrNull()
        return if (recorder != null) recorder.run(sessionId, block = block) else block()
    }

    suspend fun awaitActiveTurn(sessionId: String) {
        synchronized(sessionLock) { activeTurns[sessionId]?.job }?.join()
    }

    fun stopSession(sessionId: String) = stopTurn(sessionId, expectedRunId = null)

    override fun stop(sessionId: String, runId: Long) = stopTurn(sessionId, expectedRunId = runId)

    private fun stopTurn(sessionId: String, expectedRunId: Long?) {
        val active = synchronized(sessionLock) {
            val current = activeTurns[sessionId] ?: return
            if (expectedRunId != null) {
                val state = snapshots(sessionId).value ?: return
                if (!state.canStop || state.round?.runId != expectedRunId) return
            }
            activeTurns.remove(sessionId)
            current.conversation.stop()
            current.conversation.finish(AgentLoopUiPhase.Cancelled)
            _runningSessionIds.update { it - sessionId }
            current
        }
        active.job.cancel()
    }

    fun shutdown() {
        executionScope.cancel()
        synchronized(sessionLock) { activeTurns.keys.toList() }.forEach(::stopSession)
        val pendingRetries = synchronized(sessionLock) {
            val list = retryableTurns.values.toList()
            retryableTurns.clear()
            list
        }
        pendingRetries.forEach { turn ->
            turn.disposeSync()
            CoroutineScope(Dispatchers.IO).launch { turn.dispose() }
        }
        if (ownsWorkerDispatcher) {
            val closeable = workerDispatcher as? ExecutorCoroutineDispatcher
            if (closeable != null) {
                runCatching { closeable.close() }
            }
        }
    }

    companion object {
        private val workerThreadId = AtomicInteger(1)

        fun createDefaultWorkerDispatcher(threadCount: Int = 4): ExecutorCoroutineDispatcher {
            val executor = Executors.newFixedThreadPool(threadCount) { runnable ->
                Thread(runnable, "maid-chat-worker-${workerThreadId.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            return executor.asCoroutineDispatcher()
        }
    }
}

internal class DefaultChatModelAvailabilityChecker(
    private val providerDisplayNameResolver: (LlmProvider) -> String = { it.name },
) : ChatModelAvailabilityChecker {
    override suspend fun checkAvailability(): ChatModelAvailability {
        val configs = ModelConfigRepository.getAllConfigs()
        val chatSelection = configs[ModelRole.MAIN]?.takeIf { it.isComplete }
            ?: return ChatModelAvailability.Unavailable(
                "尚未配置普通模型，请先前往设置页面的「模型选择」完成配置。",
            )

        val provider = chatSelection.provider!!
        val availability = LlmProviderRegistry.checkAvailability(
            provider = provider,
            customProviderId = chatSelection.normalizedCustomProviderId,
        )
        if (availability is ProviderAvailability.Unavailable) {
            val providerName = providerDisplayNameResolver(provider)
            val message = if (provider.usesApiKey) {
                "普通模型所属服务商（$providerName）尚未配置 API Key，请先前往设置页面添加密钥。"
            } else {
                availability.reason
            }
            return ChatModelAvailability.Unavailable(message)
        }

        return ChatModelAvailability.Ready
    }
}

/**
 * 全局应用级后台对话调度器单例，生命周期与进程绑定；任务通知观察调度器的运行状态。
 */
object ChatBackgroundRuntime {

    @Volatile
    private var dispatcherInstance: ChatTaskDispatcher? = null

    val current: ChatTaskDispatcher
        get() {
            dispatcherInstance?.let { return it }
            return synchronized(this) {
                dispatcherInstance ?: createRuntimeDispatcher(context = null).also {
                    dispatcherInstance = it
                }
            }
        }

    fun init(context: android.content.Context) {
        val appContext = context.applicationContext
        ChatSessionRepository.init(appContext)
        synchronized(this) {
            val existing = dispatcherInstance
            if (existing == null || (existing.sessions.value.isEmpty() && !existing.isAnyGenerating())) {
                existing?.shutdown()
                dispatcherInstance = createRuntimeDispatcher(appContext)
            }
        }
    }

    internal fun resetForTest() {
        synchronized(this) {
            dispatcherInstance?.shutdown()
            dispatcherInstance = null
        }
    }

    private fun conversationFailureText(kind: ModelProviderException.Kind?) = when (kind) {
        ModelProviderException.Kind.ContextLengthExceeded -> R.string.chat_loop_context_full
        ModelProviderException.Kind.IncompleteStream, ModelProviderException.Kind.InvalidResponse ->
            R.string.chat_loop_incomplete
        ModelProviderException.Kind.Timeout, ModelProviderException.Kind.Network -> R.string.chat_loop_connection_failed
        ModelProviderException.Kind.Authentication, ModelProviderException.Kind.PermissionDenied ->
            R.string.chat_loop_access_failed
        ModelProviderException.Kind.RateLimit -> R.string.chat_loop_rate_limited
        else -> R.string.chat_loop_failed
    }

    private fun createRuntimeDispatcher(context: android.content.Context?): ChatTaskDispatcher {
        val availabilityChecker = DefaultChatModelAvailabilityChecker { provider ->
            context?.getString(provider.displayNameRes) ?: provider.name
        }
        return ChatTaskDispatcher(
            availabilityChecker = availabilityChecker,
            conversationFailure = context?.let { app ->
                { kind -> app.getString(conversationFailureText(kind)) }
            },
            sessionTitleGenerator = ::generateSessionTitle,
            sessionStore = if (ChatSessionRepository.isReady) ChatSessionRepository else null,
        )
    }
}
