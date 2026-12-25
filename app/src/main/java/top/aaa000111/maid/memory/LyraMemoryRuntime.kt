package top.aaa000111.maid.memory

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.UUID

/**
 * Android/App lifecycle facade for the LyraLab 4-layer Memory & Dreaming subsystem.
 *
 * Wave 2 wires this into `AppRuntime` (rooted at `filesDir/maid_memory/`), `ChatAgent`,
 * and `SettingsViewModel`.
 */
class LyraMemoryRuntime private constructor(
    val store: LyraMemoryStore,
    val recordQueue: RecordQueue,
    val consolidator: DreamConsolidator,
) {
    @Volatile
    private var recordingEnabled: Boolean = false

    @Volatile
    private var useMemoryEnabled: Boolean = false

    @Volatile
    private var dreamingEnabled: Boolean = false

    val status: StateFlow<DreamStatus> get() = consolidator.status

    val isRecordingEnabled: Boolean get() = recordingEnabled
    val isUseMemoryEnabled: Boolean get() = useMemoryEnabled
    val isDreamingEnabled: Boolean get() = dreamingEnabled

    fun setDriver(driver: DreamLlmDriver?) {
        consolidator.setDriver(driver)
        consolidator.setPolicyFlags(recordingEnabled, useMemoryEnabled, dreamingEnabled)
    }

    fun setPolicy(
        recording: Boolean = this.recordingEnabled,
        useMemory: Boolean = this.useMemoryEnabled,
        dreaming: Boolean = this.dreamingEnabled,
    ) {
        recordingEnabled = recording
        useMemoryEnabled = useMemory
        dreamingEnabled = dreaming
        consolidator.setPolicyFlags(recording, useMemory, dreaming)
    }

    fun configureDreaming(options: DreamOptions) {
        consolidator.configure(options)
    }

    fun setForegroundBusy(busy: Boolean) {
        consolidator.setForegroundBusy(busy)
    }

    fun markUserActivity() {
        consolidator.markUserActivity()
    }

    fun setPaused(paused: Boolean) {
        consolidator.setPaused(paused)
    }

    fun triggerDreamNow() {
        consolidator.runNow()
    }

    fun retryFailed() {
        consolidator.retryFailed()
    }

    suspend fun runDreamUntilIdle(forceManual: Boolean = true): Boolean =
        consolidator.runUntilIdle(forceManual = forceManual)

    fun createSessionTracker(access: MemoryAccess): MemorySessionTracker =
        MemorySessionTracker(access)

    fun pinContext(
        access: MemoryAccess,
        tracker: MemorySessionTracker? = null,
    ): PinnedMemoryContext {
        if (!useMemoryEnabled) return PinnedMemoryContext(access = access)
        val pinned = store.pinContext(access)
        tracker?.observePinnedContext(pinned)
        return pinned
    }

    fun formatInjectedContext(pinned: PinnedMemoryContext): String? {
        if (!useMemoryEnabled) return null
        return pinned.formatInjectedContext()
    }

    /**
     * Returns the main AI's memory tools (4 tools normally, or 2 read-only tools if [readOnly] is
     * true, or empty list when `useMemory` is disabled).
     */
    fun createMainTools(
        access: MemoryAccess,
        sessionId: String,
        tracker: MemorySessionTracker,
        messageIdProvider: () -> String = { UUID.randomUUID().toString() },
        readOnly: Boolean = false,
    ): List<MemoryToolSpec> {
        if (!useMemoryEnabled) return emptyList()
        return LyraMemoryTools.createMainMemoryTools(
            store = store,
            access = access,
            sessionId = sessionId,
            tracker = tracker,
            messageIdProvider = messageIdProvider,
            readOnly = readOnly,
        )
    }

    /**
     * Records a completed foreground run into L0 (`records.jsonl`) if recording is enabled.
     * Subagents must NOT call this (only the main chat agent records completed runs).
     */
    fun recordCompletedRun(
        sessionId: String,
        agentId: String,
        messages: List<DreamMessageItem>,
        access: MemoryAccess,
        tracker: MemorySessionTracker? = null,
    ): Boolean {
        if (!recordingEnabled || messages.isEmpty()) return false
        val agentOnly = tracker?.isAgentOnly ?: RecordQueue.containsMemoryLookup(messages)
        recordQueue.push(
            ToRecord(
                sessionId = sessionId,
                agentId = agentId,
                messages = messages,
                workspace = access.workspace,
                projectId = access.projectId,
                agentOnly = agentOnly,
            ),
        )
        return true
    }

    fun listPages(access: MemoryAccess? = null): List<MemoryEntry> = store.listPages(access)

    fun listPendingNotes(access: MemoryAccess? = null): List<MemoryNote> = store.listPendingNotes(access)

    fun readCoreMemory(): String = store.readCoreMemory()

    fun listRevisions(): List<Long> = store.listRevisions()

    fun inspectRevision(revision: Long): MemorySnapshot = store.inspectRevision(revision)

    fun rollbackToRevision(revision: Long): Long = store.rollbackToRevision(revision)

    fun forget(id: String, access: MemoryAccess? = null): Boolean = store.forget(id, access)

    fun clearAllMemory() {
        consolidator.setPaused(true)
        recordQueue.clear()
        store.clearAll()
        consolidator.setPaused(false)
    }

    fun close() {
        consolidator.close()
    }

    companion object {
        const val DEFAULT_DIRECTORY_NAME = "maid_memory"

        fun create(
            rootDir: File?,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            clockMs: () -> Long = { System.currentTimeMillis() },
        ): LyraMemoryRuntime {
            var consolidatorRef: DreamConsolidator? = null
            val store = LyraMemoryStore(
                rootDir = rootDir,
                onNoteAppended = { consolidatorRef?.onNoteAppended() },
                onForgotten = { id -> consolidatorRef?.onForgotten(id) },
                onRolledBack = { consolidatorRef?.onRolledBack() },
            )
            val recordQueue = RecordQueue(
                directory = rootDir,
                initialConsumed = store.activeSnapshot().recordWatermark,
                onAvailable = { consolidatorRef?.onRecordEnqueued() },
            )
            val consolidator = DreamConsolidator(
                store = store,
                records = recordQueue,
                scope = scope,
                clockMs = clockMs,
            )
            consolidatorRef = consolidator
            return LyraMemoryRuntime(store, recordQueue, consolidator)
        }
    }
}
