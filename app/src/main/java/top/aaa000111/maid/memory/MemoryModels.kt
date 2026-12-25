package top.aaa000111.maid.memory

import java.nio.charset.StandardCharsets

/**
 * LyraLab 4-layer memory data model ported to Maid.
 */
enum class MemoryKind(val wireName: String) {
    PREFERENCE("preference"),
    FACT("fact"),
    EXPERIENCE("experience"),
    PROCEDURE("procedure"),
    DECISION("decision"),
    RELATIONSHIP("relationship"),
    ;

    companion object {
        fun fromWireName(name: String): MemoryKind? = entries.firstOrNull { it.wireName == name }
    }
}

enum class MemoryScope(val wireName: String) {
    GLOBAL("global"),
    PROJECT("project"),
    WORKSPACE("workspace"),
    AGENT("agent"),
    ;

    companion object {
        fun fromWireName(name: String): MemoryScope? = when (name) {
            "global", "user" -> GLOBAL
            "project" -> PROJECT
            "workspace" -> WORKSPACE
            "agent" -> AGENT
            else -> null
        }
    }
}

object MemoryIds {
    const val CORE_ID = "@core"
    const val PAGE_PREFIX = "pages/"
    const val NOTE_PREFIX = "notes/"
    const val LEGACY_NOTE_PREFIX = "note-"

    fun isValidMemoryId(id: String): Boolean {
        if (id.isEmpty() || id.length > 128) return false
        return id.all { ch ->
            (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '_' || ch == '-'
        }
    }

    fun parseNoteId(identifier: String): Long? {
        val digits = when {
            identifier.startsWith(NOTE_PREFIX) -> identifier.removePrefix(NOTE_PREFIX)
            identifier.startsWith(LEGACY_NOTE_PREFIX) -> identifier.removePrefix(LEGACY_NOTE_PREFIX)
            else -> return null
        }
        if (digits.isEmpty() || digits.first() == '0') return null
        if (!digits.all { it in '0'..'9' }) return null
        val seq = digits.toLongOrNull() ?: return null
        return seq.takeIf { it > 0L }
    }

    fun formatNoteId(seq: Long): String {
        require(seq > 0L) { "Note sequence must be positive" }
        return "$NOTE_PREFIX$seq"
    }

    fun formatPageId(key: String): String = if (key.isEmpty()) "" else "$PAGE_PREFIX$key"

    fun pageKeyFromId(id: String): String {
        val stripped = id.removePrefix(PAGE_PREFIX)
        require(isValidMemoryId(stripped)) { "Invalid memory page ID: $id" }
        return stripped
    }
}

data class MemoryEvidence(
    val sessionId: String,
    val agentId: String,
    val messageId: String,
) {
    fun validate() {
        require(sessionId.isNotBlank() && agentId.isNotBlank() && messageId.isNotBlank()) {
            "Memory evidence IDs cannot be blank"
        }
    }
}

data class MemoryAccess(
    val projectId: String = "",
    val workspace: String = "",
    val agentId: String = "",
) {
    fun owner(scope: MemoryScope): String = when (scope) {
        MemoryScope.GLOBAL -> ""
        MemoryScope.PROJECT -> projectId
        MemoryScope.WORKSPACE -> workspace
        MemoryScope.AGENT -> agentId
    }

    fun allows(scope: MemoryScope, scopeId: String): Boolean =
        scope == MemoryScope.GLOBAL || (scopeId.isNotEmpty() && scopeId == owner(scope))
}

data class MemoryPartition(
    val scope: MemoryScope = MemoryScope.GLOBAL,
    val id: String = "",
) {
    fun contains(itemScope: MemoryScope, itemScopeId: String): Boolean =
        scope == itemScope && id == itemScopeId

    companion object {
        private const val MAX_OWNER_UTF8_BYTES = 32_768

        fun validateScope(scope: MemoryScope, owner: String) {
            if ((scope == MemoryScope.GLOBAL) != owner.isEmpty()) {
                throw IllegalArgumentException("Invalid memory scope owner for ${scope.wireName}")
            }
            if (owner.contains('\u0000') ||
                owner.toByteArray(StandardCharsets.UTF_8).size > MAX_OWNER_UTF8_BYTES ||
                (owner.isNotEmpty() && owner.isBlank())
            ) {
                throw IllegalArgumentException("Invalid memory scope owner value")
            }
        }

        fun defaultPartition(access: MemoryAccess): MemoryPartition = when {
            access.projectId.isNotEmpty() -> MemoryPartition(MemoryScope.PROJECT, access.projectId)
            access.workspace.isNotEmpty() -> MemoryPartition(MemoryScope.WORKSPACE, access.workspace)
            else -> MemoryPartition(MemoryScope.GLOBAL, "")
        }

        fun recordPartition(record: ToRecord): MemoryPartition {
            if (record.agentOnly) {
                return MemoryPartition(MemoryScope.AGENT, record.agentId)
            }
            return defaultPartition(
                MemoryAccess(
                    projectId = record.projectId,
                    workspace = record.workspace,
                    agentId = record.agentId,
                ),
            )
        }
    }
}

data class MemoryEntry(
    val id: String,
    val kind: MemoryKind = MemoryKind.FACT,
    val scope: MemoryScope = MemoryScope.GLOBAL,
    val scopeId: String = "",
    val title: String,
    val content: String,
    val tags: List<String> = emptyList(),
    val related: List<String> = emptyList(),
    val evidence: List<MemoryEvidence> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val importance: Double = 0.5,
    val confidence: Double = 0.5,
    val pinned: Boolean = false,
    val sourceNotes: List<Long> = emptyList(),
    val mergedIds: List<String> = emptyList(),
    val procedureRecords: List<Long> = emptyList(),
)

data class MemoryNote(
    val seq: Long = 0L,
    val kind: MemoryKind = MemoryKind.FACT,
    val scope: MemoryScope = MemoryScope.GLOBAL,
    val scopeId: String = "",
    val title: String,
    val content: String,
    val tags: List<String> = emptyList(),
    val evidence: MemoryEvidence,
    val createdAt: Long = 0L,
)

enum class DreamMessageRole(val wireName: String) {
    SYSTEM("system"),
    DEVELOPER("developer"),
    USER("user"),
    ASSISTANT("assistant"),
    TOOL("tool"),
    ;

    companion object {
        fun fromWireName(name: String): DreamMessageRole? = entries.firstOrNull { it.wireName == name }
    }
}

data class DreamToolCall(
    val id: String,
    val name: String,
)

data class DreamToolResult(
    val callId: String,
    val name: String?,
    val text: String,
    val isError: Boolean = false,
)

data class DreamMessageItem(
    val messageId: String,
    val role: DreamMessageRole,
    val text: String = "",
    val refusal: String? = null,
    val toolCalls: List<DreamToolCall> = emptyList(),
    val toolResults: List<DreamToolResult> = emptyList(),
)

data class ToRecord(
    val sequence: Long = 0L,
    val sessionId: String,
    val agentId: String,
    val messages: List<DreamMessageItem>,
    val workspace: String = "",
    val projectId: String = "",
    val createdAt: Long = 0L,
    val agentOnly: Boolean = false,
)

data class MemoryQuery(
    val text: String = "",
    val kind: MemoryKind? = null,
    val scope: MemoryScope? = null,
    val scopeId: String? = null,
    val tags: List<String> = emptyList(),
    val limit: Int = 10,
    val includeInbox: Boolean = true,
    val access: MemoryAccess? = null,
)

data class MemorySearchResult(
    val entries: List<EntryHit> = emptyList(),
    val notes: List<NoteHit> = emptyList(),
    val revision: Long = 0L,
) {
    data class EntryHit(val entry: MemoryEntry, val score: Double)
    data class NoteHit(val note: MemoryNote, val score: Double)
}

data class MutedSourceLinks(
    val pages: List<String> = emptyList(),
    val notes: List<Long> = emptyList(),
    val evidence: List<MemoryEvidence> = emptyList(),
) {
    fun cites(record: ToRecord): Boolean {
        if (evidence.isEmpty()) return false
        val messageIds = record.messages.map { it.messageId }.toSet()
        return evidence.any { ev ->
            ev.sessionId == record.sessionId &&
                ev.agentId == record.agentId &&
                ev.messageId in messageIds
        }
    }
}

data class MemorySnapshot(
    val revision: Long = 0L,
    val watermark: Long = 0L,
    val recordWatermark: Long = 0L,
    val coreMemory: String = "",
    val entries: List<MemoryEntry> = emptyList(),
    val quarantinedRecords: List<Long> = emptyList(),
    val quarantinedNotes: List<Long> = emptyList(),
) {
    fun findEntry(id: String): MemoryEntry? {
        val key = id.removePrefix(MemoryIds.PAGE_PREFIX)
        return entries.firstOrNull { it.id == key }
    }
}

object WikiLinks {
    const val INDEX_MARKER = "<!-- Maid:wiki-index -->"
    const val LEGACY_LYRA_INDEX_MARKER = "<!-- LyraLab:wiki-index -->"
    private const val MAX_INDEX_UTF8_BYTES = 4096
    private val LINK_REGEX = Regex("""\[\[(?:pages/)?([a-zA-Z0-9_-]{1,128})]]""")

    fun containsIndexMarker(text: String): Boolean =
        text.contains(INDEX_MARKER) || text.contains(LEGACY_LYRA_INDEX_MARKER)

    fun stripIndex(coreMemory: String): Pair<String, Boolean> {
        val pos = maxOf(
            coreMemory.lastIndexOf(INDEX_MARKER),
            coreMemory.lastIndexOf(LEGACY_LYRA_INDEX_MARKER),
        )
        return if (pos < 0) {
            coreMemory to false
        } else {
            coreMemory.substring(0, pos) to true
        }
    }

    fun appendIndex(coreMemory: String, entries: List<MemoryEntry>): String {
        val indexBuilder = StringBuilder()
        var indexBytes = 0
        for (entry in entries) {
            if (entry.scope != MemoryScope.GLOBAL) continue
            val cleanTitle = entry.title.trim().replace(Regex("\\s+"), " ").take(100)
            val line = "- [[${MemoryIds.formatPageId(entry.id)}]] $cleanTitle\n"
            val lineBytes = line.toByteArray(StandardCharsets.UTF_8).size
            if (indexBytes + lineBytes > MAX_INDEX_UTF8_BYTES) break
            indexBuilder.append(line)
            indexBytes += lineBytes
        }
        if (indexBuilder.isEmpty()) return coreMemory
        val base = if (coreMemory.isNotEmpty() && !coreMemory.endsWith('\n')) {
            "$coreMemory\n"
        } else {
            coreMemory
        }
        return "$base$INDEX_MARKER\n## Wiki\n$indexBuilder"
    }

    fun redirect(body: String, sourceId: String, targetId: String): String {
        val replacement = if (targetId.isEmpty()) "" else "[[${MemoryIds.formatPageId(targetId)}]]"
        var updated = body
        for (key in listOf(sourceId, MemoryIds.formatPageId(sourceId))) {
            val link = "[[$key]]"
            if (updated.contains(link)) {
                updated = updated.replace(link, replacement)
            }
        }
        return updated
    }

    fun removeLinks(
        coreMemory: String,
        entries: List<MemoryEntry>,
        removedId: String,
        targetId: String,
    ): Pair<String, List<MemoryEntry>> {
        val updatedCore = redirect(coreMemory, removedId, targetId)
        val updatedEntries = entries.map { entry ->
            val effectiveTarget = if (entry.id == targetId) "" else targetId
            val nextContent = redirect(entry.content, removedId, effectiveTarget)
            val nextRelated = entry.related.toMutableList()
            val hadLink = nextRelated.remove(removedId)
            if (hadLink && targetId.isNotEmpty() && entry.id != targetId && targetId !in nextRelated) {
                nextRelated.add(targetId)
            }
            if (nextContent == entry.content && nextRelated == entry.related) {
                entry
            } else {
                entry.copy(content = nextContent, related = nextRelated)
            }
        }
        return updatedCore to updatedEntries
    }

    fun extractLinkedPageIds(content: String, validIds: Set<String>, selfId: String): List<String> {
        val found = LinkedHashSet<String>()
        for (match in LINK_REGEX.findAll(content)) {
            val id = match.groupValues[1]
            if (id != selfId && id in validIds) {
                found.add(id)
            }
        }
        return found.toList()
    }
}

internal fun truncateUtf8Bytes(text: String, maxBytes: Int): Pair<String, Boolean> {
    val bytes = text.toByteArray(StandardCharsets.UTF_8)
    if (bytes.size <= maxBytes) return text to false
    var end = maxBytes.coerceAtLeast(0)
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
        end--
    }
    return String(bytes, 0, end, StandardCharsets.UTF_8) to true
}
