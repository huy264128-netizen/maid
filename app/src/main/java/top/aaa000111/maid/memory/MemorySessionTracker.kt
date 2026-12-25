package top.aaa000111.maid.memory

/**
 * Tracks the most restrictive memory scope observed across a conversation's history.
 * Mirrors LyraLab `AgentImpl::observeMemoryScope` and `recordingScope` taint tracking:
 * once private/agent-scoped or cross-partition non-global data enters model context,
 * subsequent completed runs are marked `agentOnly` so paraphrased private details cannot
 * leak into global/project/workspace Wiki pages during Dreaming.
 */
class MemorySessionTracker(
    initialAccess: MemoryAccess,
) {
    private val lock = Any()
    private var access: MemoryAccess = initialAccess
    private var recordingScope: MemoryPartition = MemoryPartition.defaultPartition(initialAccess)

    val currentRecordingScope: MemoryPartition
        get() = synchronized(lock) { recordingScope }

    val isAgentOnly: Boolean
        get() = synchronized(lock) { recordingScope.scope == MemoryScope.AGENT }

    fun updateAccess(newAccess: MemoryAccess) {
        synchronized(lock) {
            access = newAccess
            val nextOwner = MemoryPartition.defaultPartition(newAccess)
            if (recordingScope.scope == MemoryScope.GLOBAL) {
                recordingScope = nextOwner
            } else if (recordingScope != nextOwner) {
                taintToAgentLocked()
            }
        }
    }

    fun observePinnedContext(pinned: PinnedMemoryContext) {
        synchronized(lock) {
            val owner = MemoryPartition.defaultPartition(pinned.access)
            if (recordingScope.scope == MemoryScope.GLOBAL) {
                recordingScope = owner
            } else if (recordingScope != owner) {
                taintToAgentLocked()
            }
            for (entry in pinned.snapshot.entries) {
                if (entry.pinned && entry.id !in pinned.mutedIds && pinned.access.allows(entry.scope, entry.scopeId)) {
                    observeScopeLocked(entry.scope, entry.scopeId)
                }
            }
            for (note in pinned.pendingNotes) {
                if (note.seq !in pinned.mutedNoteSeqs && pinned.access.allows(note.scope, note.scopeId)) {
                    observeScopeLocked(note.scope, note.scopeId)
                }
            }
        }
    }

    fun observeMemoryScope(scope: MemoryScope, scopeId: String = "") {
        synchronized(lock) {
            observeScopeLocked(scope, scopeId)
        }
    }

    fun defaultWriteScope(): MemoryScope = synchronized(lock) {
        if (recordingScope.scope == MemoryScope.AGENT) {
            MemoryScope.AGENT
        } else {
            MemoryPartition.defaultPartition(access).scope
        }
    }

    fun reset(newAccess: MemoryAccess = access) {
        synchronized(lock) {
            access = newAccess
            recordingScope = MemoryPartition.defaultPartition(newAccess)
        }
    }

    private fun observeScopeLocked(scope: MemoryScope, scopeId: String) {
        if (scope == MemoryScope.GLOBAL) return
        if (scope != recordingScope.scope || (scopeId.isNotEmpty() && scopeId != recordingScope.id)) {
            taintToAgentLocked()
        }
    }

    private fun taintToAgentLocked() {
        recordingScope = MemoryPartition(MemoryScope.AGENT, access.agentId)
    }
}
