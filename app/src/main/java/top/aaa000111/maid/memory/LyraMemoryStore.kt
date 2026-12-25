package top.aaa000111.maid.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 4-layer persistent (or in-memory) Wiki & Inbox memory store ported from LyraLab
 * `Desktop/src/memory/memoryStore.{hpp,cpp}`.
 *
 * Disk layout under [rootDir]:
 * - `current.json`                 Active revision pointer + watermarks
 * - `notes/inbox.jsonl`            L1 append-only explicit memory notes
 * - `muted.json`                   Forgotten page IDs, note seqs, and source evidence links
 * - `versions/rev-000001/`
 *     - `MEMORY.md`                L3 global core memory + auto-generated wiki index
 *     - `manifest.json`            L2 page metadata
 *     - `snapshot.json`            Revision watermarks + quarantine lists
 *     - `pages/<id>.md`            L2 page Markdown bodies
 */
class LyraMemoryStore(
    val rootDir: File? = null,
    recoveryRevision: Long? = null,
    private val onNoteAppended: (() -> Unit)? = null,
    private val onForgotten: ((String) -> Unit)? = null,
    private val onRolledBack: (() -> Unit)? = null,
) {
    private val stateLock = ReentrantLock()
    private val publishLock = ReentrantLock()

    private var active: MemorySnapshot = MemorySnapshot()
    private var highestRevision: Long = 0L
    private var lastNoteSeq: Long = 0L
    private val inbox = mutableListOf<MemoryNote>()
    private val mutedIds = LinkedHashSet<String>()
    private val mutedNoteSeqs = LinkedHashSet<Long>()
    private val hidden = mutableListOf<MutedSourceLinks>()

    init {
        if (rootDir != null) {
            if (!rootDir.exists() && !rootDir.mkdirs()) {
                throw IllegalStateException("Unable to create memory directory: ${rootDir.absolutePath}")
            }
            stateLock.withLock {
                loadLocked(recoveryRevision)
            }
        }
    }

    fun activeSnapshot(): MemorySnapshot = stateLock.withLock { active }

    fun readCoreMemory(): String = stateLock.withLock { active.coreMemory }

    fun listPages(access: MemoryAccess? = null): List<MemoryEntry> = stateLock.withLock {
        active.entries.filter { entry ->
            entry.id !in mutedIds && (access == null || access.allows(entry.scope, entry.scopeId))
        }
    }

    fun listPendingNotes(access: MemoryAccess? = null): List<MemoryNote> = stateLock.withLock {
        pendingNotesLocked(active.watermark).filter { note ->
            access == null || access.allows(note.scope, note.scopeId)
        }
    }

    fun listRevisions(): List<Long> = stateLock.withLock { revisionsLocked() }

    fun inspectRevision(revision: Long): MemorySnapshot = stateLock.withLock {
        if (revision == active.revision) return active
        val dir = rootDir ?: throw IllegalStateException("No persisted memory history")
        val loaded = loadSnapshotDirectory(dir, revision, currentProgress = null)
        filterMuted(loaded, mutedIds)
    }

    fun appendNote(note: MemoryNote): MemoryNote {
        require(note.title.isNotBlank() && note.content.isNotBlank()) {
            "Memory note title and content are required"
        }
        note.evidence.validate()
        MemoryPartition.validateScope(note.scope, note.scopeId)

        val saved = stateLock.withLock {
            if (lastNoteSeq == Long.MAX_VALUE) {
                throw ArithmeticException("Memory note sequence exhausted")
            }
            val seq = lastNoteSeq + 1L
            val createdAt = if (note.createdAt > 0L) note.createdAt else System.currentTimeMillis() / 1000L
            val assigned = note.copy(seq = seq, createdAt = createdAt)
            if (rootDir != null) {
                val path = inboxFile(rootDir)
                val lineBytes = encodeNote(assigned).toByteArray(StandardCharsets.UTF_8)
                JournalIo.appendLine(path, lineBytes)
            }
            inbox.add(assigned)
            lastNoteSeq = seq
            assigned
        }
        onNoteAppended?.invoke()
        return saved
    }

    fun pendingNotes(afterWatermark: Long): List<MemoryNote> = stateLock.withLock {
        if (afterWatermark < active.watermark && rootDir != null) {
            val recovered = recoverNotes(rootDir, afterWatermark)
            recovered.filter { it.seq !in mutedNoteSeqs }
        } else {
            pendingNotesLocked(afterWatermark)
        }
    }

    fun readEntry(identifier: String): MemoryEntry? {
        val id = identifier.removePrefix(MemoryIds.PAGE_PREFIX)
        if (!MemoryIds.isValidMemoryId(id)) return null
        return stateLock.withLock {
            if (id in mutedIds) null else active.findEntry(id)
        }
    }

    fun readNote(seq: Long): MemoryNote? = stateLock.withLock {
        if (seq <= 0L || seq <= active.watermark || seq in mutedNoteSeqs) return null
        inbox.firstOrNull { it.seq == seq }
    }

    fun search(query: MemoryQuery): MemorySearchResult = stateLock.withLock {
        searchMemory(active, inbox, mutedIds, mutedNoteSeqs, query)
    }

    fun pinContext(access: MemoryAccess = MemoryAccess()): PinnedMemoryContext = stateLock.withLock {
        PinnedMemoryContext(
            snapshot = active,
            pendingNotes = pendingNotesLocked(active.watermark),
            mutedIds = mutedIds.toSet(),
            mutedNoteSeqs = mutedNoteSeqs.toSet(),
            access = access,
        )
    }

    fun isRecordMuted(record: ToRecord): Boolean = stateLock.withLock {
        hidden.any { it.cites(record) }
    }

    fun forget(identifier: String, access: MemoryAccess? = null): Boolean {
        val matched = forgetImpl(identifier, access)
        if (matched) {
            onForgotten?.invoke(identifier)
        }
        return matched
    }

    private fun forgetImpl(identifier: String, access: MemoryAccess?): Boolean {
        val noteSeq = MemoryIds.parseNoteId(identifier)
        if (noteSeq != null) {
            return stateLock.withLock {
                val note = inbox.firstOrNull { it.seq == noteSeq } ?: return false
                if (noteSeq <= active.watermark || noteSeq in mutedNoteSeqs) return false
                if (access != null && !access.allows(note.scope, note.scopeId)) return false
                val nextMutedSeqs = LinkedHashSet(mutedNoteSeqs).apply { add(noteSeq) }
                val nextHidden = hidden.toMutableList().apply {
                    add(MutedSourceLinks(notes = listOf(noteSeq), evidence = listOf(note.evidence)))
                }
                if (rootDir != null) {
                    writeMutedJson(rootDir, mutedIds, nextMutedSeqs, nextHidden)
                }
                mutedNoteSeqs.clear()
                mutedNoteSeqs.addAll(nextMutedSeqs)
                hidden.clear()
                hidden.addAll(nextHidden)
                true
            }
        }

        val key = MemoryIds.pageKeyFromId(identifier)
        return stateLock.withLock {
            val entry = active.findEntry(key) ?: return false
            if (key in mutedIds) return false
            if (access != null && !access.allows(entry.scope, entry.scopeId)) return false

            val nextMutedSeqs = LinkedHashSet(mutedNoteSeqs).apply { addAll(entry.sourceNotes) }
            val nextMutedIds = LinkedHashSet(mutedIds).apply {
                add(key)
                addAll(entry.mergedIds)
            }
            val nextHidden = hidden.toMutableList().apply {
                add(
                    MutedSourceLinks(
                        pages = entry.mergedIds + key,
                        notes = entry.sourceNotes,
                        evidence = entry.evidence,
                    ),
                )
            }
            val filtered = filterMuted(active, nextMutedIds)
            if (rootDir != null) {
                writeMutedJson(rootDir, nextMutedIds, nextMutedSeqs, nextHidden)
            }
            mutedIds.clear()
            mutedIds.addAll(nextMutedIds)
            mutedNoteSeqs.clear()
            mutedNoteSeqs.addAll(nextMutedSeqs)
            hidden.clear()
            hidden.addAll(nextHidden)
            active = filtered
            true
        }
    }

    fun publishSnapshot(nextSnapshot: MemorySnapshot): Long =
        publish(nextSnapshot, base = null, checkRevision = false)

    fun publishIfCurrent(nextSnapshot: MemorySnapshot): Long =
        publish(nextSnapshot, base = null, checkRevision = true)

    fun publishDream(nextSnapshot: MemorySnapshot, base: PinnedMemoryContext): Long =
        publish(nextSnapshot, base = base, checkRevision = false)

    private fun publish(
        nextSnapshot: MemorySnapshot,
        base: PinnedMemoryContext?,
        checkRevision: Boolean,
    ): Long = publishLock.withLock {
        val previous: MemorySnapshot
        val currentMutedIds: Set<String>
        val nextRevision: Long
        stateLock.withLock {
            previous = active
            if (checkRevision && nextSnapshot.revision != previous.revision) {
                throw ConcurrentModificationException("Memory snapshot revision is stale")
            }
            if (base != null && hasDreamConflictLocked(base, previous, nextSnapshot.watermark)) {
                throw ConcurrentModificationException("Memory changed during Dreaming")
            }
            currentMutedIds = mutedIds.toSet()
            if (highestRevision == Long.MAX_VALUE) {
                throw ArithmeticException("Memory revision exhausted")
            }
            nextRevision = highestRevision + 1L
        }

        validateSnapshot(nextSnapshot)
        val filtered = filterMuted(nextSnapshot, currentMutedIds).copy(revision = nextRevision)

        val stagedDir: File? = if (rootDir != null) {
            val tmp = File(rootDir, ".publish-${UUID.randomUUID()}")
            if (!tmp.mkdirs()) {
                throw IllegalStateException("Unable to create staging directory: ${tmp.absolutePath}")
            }
            try {
                writeSnapshotDirectory(tmp, filtered)
                tmp
            } catch (e: Exception) {
                tmp.deleteRecursively()
                throw e
            }
        } else {
            null
        }

        try {
            stateLock.withLock {
                if (active.revision != previous.revision ||
                    (base != null && hasDreamConflictLocked(base, previous, filtered.watermark))
                ) {
                    throw ConcurrentModificationException("Memory changed during snapshot publication")
                }
                val recoveredInbox: List<MemoryNote>? = if (rootDir != null && stagedDir != null) {
                    val rec = if (filtered.watermark < previous.watermark) {
                        recoverNotes(rootDir, filtered.watermark)
                    } else {
                        null
                    }
                    val currentJson = File(rootDir, "current.json")
                    if (highestRevision == 0L && !currentJson.exists()) {
                        writeCurrentJson(rootDir, 0L, 0L, 0L)
                    }
                    val versionsDir = File(rootDir, "versions")
                    if (!versionsDir.exists() && !versionsDir.mkdirs()) {
                        throw IllegalStateException("Unable to create versions directory")
                    }
                    val destination = File(versionsDir, revisionDirName(nextRevision))
                    moveDirectory(stagedDir, destination)
                    highestRevision = nextRevision
                    writeCurrentJson(rootDir, nextRevision, filtered.watermark, filtered.recordWatermark)
                    rec
                } else {
                    null
                }

                if (recoveredInbox != null) {
                    inbox.clear()
                    inbox.addAll(recoveredInbox)
                } else {
                    inbox.removeAll { it.seq <= filtered.watermark }
                }
                lastNoteSeq = maxOf(lastNoteSeq, filtered.watermark)
                highestRevision = nextRevision
                active = filtered
                if (rootDir != null) {
                    pruneOldRevisions(rootDir, nextRevision)
                }
            }
            nextRevision
        } catch (e: Exception) {
            stagedDir?.let { if (it.exists()) it.deleteRecursively() }
            throw e
        }
    }

    fun rollbackToRevision(targetRevision: Long): Long {
        val dir = rootDir ?: throw IllegalStateException("Cannot rollback an in-memory MemoryStore")
        stateLock.withLock {
            val loaded = loadSnapshotDirectory(dir, targetRevision, currentProgress = null)
            val filtered = filterMuted(loaded, mutedIds)
            val recovered = recoverNotes(dir, filtered.watermark)
            writeCurrentJson(dir, targetRevision, filtered.watermark, filtered.recordWatermark)
            inbox.clear()
            inbox.addAll(recovered)
            active = filtered
        }
        onRolledBack?.invoke()
        return targetRevision
    }

    fun clearAll() {
        publishLock.withLock {
            stateLock.withLock {
                active = MemorySnapshot()
                highestRevision = 0L
                lastNoteSeq = 0L
                inbox.clear()
                mutedIds.clear()
                mutedNoteSeqs.clear()
                hidden.clear()
                if (rootDir != null && rootDir.exists()) {
                    rootDir.listFiles()?.forEach { child ->
                        child.deleteRecursively()
                    }
                }
            }
        }
        onRolledBack?.invoke()
    }

    private fun hasDreamConflictLocked(
        base: PinnedMemoryContext,
        previous: MemorySnapshot,
        throughWatermark: Long,
    ): Boolean {
        if (base.snapshot.revision != previous.revision) return true
        if (base.mutedIds != mutedIds) return true
        return mutedNoteSeqs.any { seq -> seq <= throughWatermark && seq !in base.mutedNoteSeqs }
    }

    private fun pendingNotesLocked(afterWatermark: Long): List<MemoryNote> =
        inbox.filter { it.seq > afterWatermark && it.seq !in mutedNoteSeqs }

    private fun revisionsLocked(): List<Long> {
        val dir = rootDir ?: return listOf(active.revision)
        val versionsDir = File(dir, "versions")
        val revs = versionsDir.listFiles()
            ?.filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
            ?.mapNotNull { file ->
                val rev = parseRevisionDirName(file.name)
                if (rev != null && rev > 0L && file.name == revisionDirName(rev)) rev else null
            }
            ?.sortedDescending()
            .orEmpty()
        return revs + 0L
    }

    private fun loadLocked(recoveryRevision: Long?) {
        val dir = rootDir ?: return
        var revision = recoveryRevision ?: 0L
        var currentProgress: Pair<Long, Long>? = null
        val highest = scanHighestRevision(dir)
        val currentFile = File(dir, "current.json")
        if (recoveryRevision == null && (highest > 0L || currentFile.exists())) {
            val current = readJsonObject(currentFile)
            val version = current["version"]?.jsonPrimitive?.intOrNull ?: -1
            require(version == FORMAT_VERSION) { "Unsupported memory store format version: $version" }
            revision = parseLongField(current, "revision")
            val wm = parseLongField(current, "watermark")
            val recWm = if (current.containsKey("record_watermark")) {
                parseLongField(current, "record_watermark")
            } else {
                0L
            }
            currentProgress = wm to recWm
        }

        val nextMutedIds = LinkedHashSet<String>()
        val nextMutedSeqs = LinkedHashSet<Long>()
        val nextHidden = mutableListOf<MutedSourceLinks>()
        val mutedFile = File(dir, "muted.json")
        if (mutedFile.exists()) {
            val muted = readJsonObject(mutedFile)
            muted["entry_ids"]?.jsonArray?.forEach { el ->
                val id = el.jsonPrimitive.contentOrNull
                if (id != null && MemoryIds.isValidMemoryId(id)) nextMutedIds.add(id)
            }
            muted["note_seqs"]?.jsonArray?.forEach { el ->
                val seq = el.jsonPrimitive.contentOrNull?.toLongOrNull() ?: el.jsonPrimitive.longOrNull
                if (seq != null && seq > 0L) nextMutedSeqs.add(seq)
            }
            muted["sources"]?.jsonArray?.forEach { el ->
                val fields = el.jsonObject
                val pages = fields["pages"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                val notes = readLongList(fields["notes"])
                val evList = fields["evidence"]?.jsonArray?.map { decodeEvidence(it.jsonObject) }.orEmpty()
                nextHidden.add(MutedSourceLinks(pages, notes, evList))
            }
        }

        val loaded = loadSnapshotDirectory(dir, revision, currentProgress)
        val nextInbox = recoverNotes(dir, loaded.watermark)
        val maxSeq = maxOf(loaded.watermark, nextInbox.lastOrNull()?.seq ?: 0L)
        val filtered = filterMuted(loaded, nextMutedIds)

        if (recoveryRevision != null) {
            writeCurrentJson(dir, revision, filtered.watermark, filtered.recordWatermark)
        }

        highestRevision = maxOf(revision, highest)
        lastNoteSeq = maxSeq
        mutedIds.clear()
        mutedIds.addAll(nextMutedIds)
        mutedNoteSeqs.clear()
        mutedNoteSeqs.addAll(nextMutedSeqs)
        hidden.clear()
        hidden.addAll(nextHidden)
        inbox.clear()
        inbox.addAll(nextInbox)
        active = filtered
    }

    companion object {
        const val FORMAT_VERSION = 1
        const val MAX_RETAINED_REVISIONS = 8
        private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
        private val compactJson = Json { ignoreUnknownKeys = true }

        /**
         * LyraLab case-folded keyword search + CJK bigram fallback + 1-hop `related` link boost.
         */
        fun searchMemory(
            snapshot: MemorySnapshot,
            notes: List<MemoryNote>,
            mutedIds: Set<String>,
            mutedNoteSeqs: Set<Long>,
            query: MemoryQuery,
        ): MemorySearchResult {
            val limit = query.limit.coerceIn(0, 50)
            if (limit == 0) return MemorySearchResult(revision = snapshot.revision)

            val rawTokens = tokenizeWhitespace(query.text)
            val cjkBigrams = extractCjkBigrams(query.text)

            val primaryEntries = mutableMapOf<String, MemorySearchResult.EntryHit>()
            for (entry in snapshot.entries) {
                if (entry.id in mutedIds) continue
                if (!matchesFilters(entry.kind, entry.scope, entry.scopeId, entry.tags, query)) continue
                val bonus = (if (entry.pinned) 0.5 else 0.0) + entry.importance * 0.25
                val score = if (rawTokens.isEmpty()) {
                    1.0 + bonus
                } else {
                    val searchText = SearchText.from(MemoryIds.formatPageId(entry.id), entry.title, entry.content, entry.tags)
                    val primary = scoreTextMatch(rawTokens, searchText, bonus)
                    if (primary > 0.0) {
                        primary
                    } else if (cjkBigrams.isNotEmpty()) {
                        scoreCjkBigramFallback(cjkBigrams, searchText, bonus)
                    } else {
                        0.0
                    }
                }
                if (score > 0.0) {
                    primaryEntries[entry.id] = MemorySearchResult.EntryHit(entry, score)
                }
            }

            val entryComparator = Comparator<MemorySearchResult.EntryHit> { a, b ->
                val cmpScore = b.score.compareTo(a.score)
                if (cmpScore != 0) return@Comparator cmpScore
                val cmpTime = b.entry.updatedAt.compareTo(a.entry.updatedAt)
                if (cmpTime != 0) return@Comparator cmpTime
                a.entry.id.compareTo(b.entry.id)
            }

            // 1-hop `related` link boost from top-3 primary hits (preserving access & filter isolation).
            val topSeeds = primaryEntries.values.sortedWith(entryComparator).take(3)
            if (rawTokens.isNotEmpty() && topSeeds.isNotEmpty()) {
                val byId = snapshot.entries.associateBy { it.id }
                for (seed in topSeeds) {
                    val relatedScore = seed.score * 0.5
                    for (relId in seed.entry.related) {
                        if (relId in mutedIds || relId == seed.entry.id) continue
                        val target = byId[relId] ?: continue
                        if (!matchesFilters(target.kind, target.scope, target.scopeId, target.tags, query)) continue
                        val existing = primaryEntries[relId]
                        if (existing == null || relatedScore > existing.score) {
                            primaryEntries[relId] = MemorySearchResult.EntryHit(target, relatedScore)
                        }
                    }
                }
            }

            val sortedEntries = primaryEntries.values.sortedWith(entryComparator).take(limit)

            val sortedNotes = if (query.includeInbox) {
                val noteHits = mutableListOf<MemorySearchResult.NoteHit>()
                for (note in notes) {
                    if (note.seq <= snapshot.watermark || note.seq in mutedNoteSeqs) continue
                    if (!matchesFilters(note.kind, note.scope, note.scopeId, note.tags, query)) continue
                    val score = if (rawTokens.isEmpty()) {
                        1.0
                    } else {
                        val searchText = SearchText.from(
                            MemoryIds.formatNoteId(note.seq),
                            note.title,
                            note.content,
                            note.tags,
                        )
                        val primary = scoreTextMatch(rawTokens, searchText, 0.0)
                        if (primary > 0.0) {
                            primary
                        } else if (cjkBigrams.isNotEmpty()) {
                            scoreCjkBigramFallback(cjkBigrams, searchText, 0.0)
                        } else {
                            0.0
                        }
                    }
                    if (score > 0.0) {
                        noteHits.add(MemorySearchResult.NoteHit(note, score))
                    }
                }
                noteHits.sortedWith(
                    Comparator { a, b ->
                        val cmpScore = b.score.compareTo(a.score)
                        if (cmpScore != 0) cmpScore else b.note.seq.compareTo(a.note.seq)
                    },
                ).take(limit)
            } else {
                emptyList()
            }

            return MemorySearchResult(
                entries = sortedEntries,
                notes = sortedNotes,
                revision = snapshot.revision,
            )
        }

        private data class SearchText(
            val idFolded: String,
            val titleFolded: String,
            val contentFolded: String,
            val tagsFolded: List<String>,
        ) {
            companion object {
                fun from(id: String, title: String, content: String, tags: List<String>): SearchText =
                    SearchText(
                        idFolded = id.lowercase(Locale.ROOT),
                        titleFolded = title.lowercase(Locale.ROOT),
                        contentFolded = content.lowercase(Locale.ROOT),
                        tagsFolded = tags.map { it.lowercase(Locale.ROOT) },
                    )
            }
        }

        private fun tokenizeWhitespace(text: String): List<String> =
            text.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }

        private fun isCjkChar(ch: Char): Boolean {
            val code = ch.code
            return (code in 0x4E00..0x9FFF) ||
                (code in 0x3400..0x4DBF) ||
                (code in 0xF900..0xFAFF)
        }

        private fun extractCjkBigrams(text: String): List<String> {
            val folded = text.lowercase(Locale.ROOT)
            val result = LinkedHashSet<String>()
            val run = StringBuilder()

            fun flushRun() {
                if (run.length >= 2) {
                    for (i in 0 until run.length - 1) {
                        result.add(run.substring(i, i + 2))
                    }
                }
                run.clear()
            }

            for (ch in folded) {
                if (isCjkChar(ch)) {
                    run.append(ch)
                } else {
                    flushRun()
                }
            }
            flushRun()
            return result.toList()
        }

        private fun scoreTextMatch(tokens: List<String>, text: SearchText, bonus: Double): Double {
            var score = 0.0
            var matched = 0
            for (token in tokens) {
                var tokenScore = 0.0
                if (text.idFolded.contains(token)) tokenScore += 4.0
                if (text.titleFolded.contains(token)) tokenScore += 3.0
                if (text.tagsFolded.any { it.contains(token) }) tokenScore += 2.0
                if (text.contentFolded.contains(token)) tokenScore += 1.0
                if (tokenScore > 0.0) {
                    matched++
                    score += tokenScore
                }
            }
            if (matched == 0) return 0.0
            if (matched == tokens.size) {
                score += 2.0 * tokens.size
            }
            return score + bonus
        }

        private fun scoreCjkBigramFallback(bigrams: List<String>, text: SearchText, bonus: Double): Double {
            var rawScore = 0.0
            var matched = 0
            for (gram in bigrams) {
                var gramScore = 0.0
                if (text.titleFolded.contains(gram)) gramScore += 2.0
                if (text.tagsFolded.any { it.contains(gram) }) gramScore += 1.5
                if (text.contentFolded.contains(gram)) gramScore += 0.75
                if (gramScore > 0.0) {
                    matched++
                    rawScore += gramScore
                }
            }
            if (matched == 0) return 0.0
            val coverage = matched.toDouble() / bigrams.size.toDouble()
            return rawScore * (0.5 + 0.5 * coverage) + bonus * 0.5
        }

        private fun matchesFilters(
            itemKind: MemoryKind,
            itemScope: MemoryScope,
            itemScopeId: String,
            itemTags: List<String>,
            query: MemoryQuery,
        ): Boolean {
            if (query.kind != null && itemKind != query.kind) return false
            if (query.scope != null && itemScope != query.scope) return false
            if (query.access != null && !query.access.allows(itemScope, itemScopeId)) return false
            if (query.scopeId != null && itemScopeId != query.scopeId) return false
            if (query.tags.isNotEmpty()) {
                val foldedTags = itemTags.map { it.lowercase(Locale.ROOT) }.toSet()
                if (query.tags.any { it.lowercase(Locale.ROOT) !in foldedTags }) return false
            }
            return true
        }

        private fun filterMuted(snapshot: MemorySnapshot, mutedIds: Set<String>): MemorySnapshot {
            if (mutedIds.isEmpty()) return snapshot
            val (strippedCore, hadIndex) = WikiLinks.stripIndex(snapshot.coreMemory)
            val hiddenIds = LinkedHashSet(mutedIds)
            for (entry in snapshot.entries) {
                if (entry.mergedIds.any { it in mutedIds }) {
                    hiddenIds.add(entry.id)
                }
            }
            var core = strippedCore
            var entries = snapshot.entries.filter { it.id !in hiddenIds }
            for (id in hiddenIds) {
                val (nextCore, nextEntries) = WikiLinks.removeLinks(core, entries, id, "")
                core = nextCore
                entries = nextEntries
            }
            if (hadIndex) {
                core = WikiLinks.appendIndex(core, entries)
            }
            return snapshot.copy(coreMemory = core, entries = entries)
        }

        private fun validateSnapshot(snapshot: MemorySnapshot) {
            validateSequences(snapshot.quarantinedRecords, snapshot.recordWatermark)
            validateSequences(snapshot.quarantinedNotes, snapshot.watermark)
            val seen = HashSet<String>(snapshot.entries.size)
            for (entry in snapshot.entries) {
                MemoryPartition.validateScope(entry.scope, entry.scopeId)
                require(MemoryIds.isValidMemoryId(entry.id)) { "Invalid memory entry ID: ${entry.id}" }
                require(seen.add(entry.id)) { "Duplicate memory entry ID: ${entry.id}" }
                validateMergedIds(entry)
                validateScore(entry.importance, "importance")
                validateScore(entry.confidence, "confidence")
                entry.evidence.forEach { it.validate() }
                for (seq in entry.sourceNotes) {
                    require(seq > 0L && seq <= snapshot.watermark) {
                        "Invalid source note $seq in snapshot (watermark=${snapshot.watermark})"
                    }
                }
                validateSequences(entry.procedureRecords, snapshot.recordWatermark)
            }
        }

        private fun validateMergedIds(entry: MemoryEntry) {
            val seen = HashSet<String>()
            for (id in entry.mergedIds) {
                require(MemoryIds.isValidMemoryId(id) && id != entry.id && seen.add(id)) {
                    "Invalid merged page ID: $id"
                }
            }
        }

        private fun validateScore(value: Double, field: String) {
            require(value.isFinite() && value in 0.0..1.0) {
                "Memory $field must be in [0.0, 1.0]"
            }
        }

        private fun validateSequences(items: List<Long>, through: Long) {
            val seen = HashSet<Long>()
            for (seq in items) {
                require(seq > 0L && seq <= through && seen.add(seq)) {
                    "Invalid memory sequence $seq (through=$through)"
                }
            }
        }

        private fun revisionDirName(revision: Long): String =
            "rev-" + revision.toString().padStart(6, '0')

        private fun revisionRelativePath(revision: Long): String =
            "versions/${revisionDirName(revision)}"

        private fun parseRevisionDirName(name: String): Long? {
            if (!name.startsWith("rev-")) return null
            val digits = name.removePrefix("rev-")
            if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
            return digits.toLongOrNull()
        }

        private fun inboxFile(root: File): File {
            val notesDir = File(root, "notes")
            if (!notesDir.exists() && !notesDir.mkdirs()) {
                throw IllegalStateException("Unable to create notes directory")
            }
            val path = File(notesDir, "inbox.jsonl")
            val legacy = File(root, "inbox.jsonl")
            if (legacy.exists() && !legacy.renameTo(path)) {
                throw IllegalStateException("Unable to migrate legacy inbox.jsonl")
            }
            return path
        }

        private fun recoverNotes(root: File, watermark: Long): List<MemoryNote> {
            val path = inboxFile(root)
            if (!path.exists()) return emptyList()
            return JournalIo.recover(path, watermark, ::decodeNote) { it.seq }
        }

        private fun scanHighestRevision(root: File): Long {
            val versionsDir = File(root, "versions")
            if (!versionsDir.exists()) return 0L
            return versionsDir.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { parseRevisionDirName(it.name) }
                ?.maxOrNull() ?: 0L
        }

        private fun pruneOldRevisions(root: File, activeRevision: Long) {
            val versionsDir = File(root, "versions")
            if (!versionsDir.exists()) return
            val revisions = versionsDir.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { parseRevisionDirName(it.name) }
                ?.sortedDescending()
                .orEmpty()
            if (revisions.size <= MAX_RETAINED_REVISIONS) return
            var kept = 0
            for (rev in revisions) {
                if (rev == activeRevision || kept < MAX_RETAINED_REVISIONS) {
                    kept++
                    continue
                }
                File(versionsDir, revisionDirName(rev)).deleteRecursively()
            }
        }

        private fun moveDirectory(src: File, dest: File) {
            try {
                Files.move(src.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(src.toPath(), dest.toPath())
            }
        }

        private fun writeCurrentJson(root: File, revision: Long, watermark: Long, recordWatermark: Long) {
            val obj = buildJsonObject {
                put("version", JsonPrimitive(FORMAT_VERSION))
                put("revision", JsonPrimitive(revision.toString()))
                put("watermark", JsonPrimitive(watermark.toString()))
                put("record_watermark", JsonPrimitive(recordWatermark.toString()))
                if (revision > 0L) {
                    put("snapshot", JsonPrimitive(revisionRelativePath(revision)))
                }
            }
            JournalIo.writeAtomic(
                File(root, "current.json"),
                json.encodeToString(JsonObject.serializer(), obj).toByteArray(StandardCharsets.UTF_8),
            )
        }

        private fun writeMutedJson(
            root: File,
            mutedIds: Set<String>,
            mutedNoteSeqs: Set<Long>,
            hidden: List<MutedSourceLinks>,
        ) {
            val obj = buildJsonObject {
                put(
                    "entry_ids",
                    buildJsonArray { mutedIds.sorted().forEach { add(JsonPrimitive(it)) } },
                )
                put(
                    "note_seqs",
                    buildJsonArray { mutedNoteSeqs.sorted().forEach { add(JsonPrimitive(it.toString())) } },
                )
                put(
                    "sources",
                    buildJsonArray {
                        for (links in hidden) {
                            add(
                                buildJsonObject {
                                    put("pages", buildJsonArray { links.pages.forEach { add(JsonPrimitive(it)) } })
                                    put(
                                        "notes",
                                        buildJsonArray { links.notes.forEach { add(JsonPrimitive(it.toString())) } },
                                    )
                                    put(
                                        "evidence",
                                        buildJsonArray { links.evidence.forEach { add(encodeEvidence(it)) } },
                                    )
                                },
                            )
                        }
                    },
                )
            }
            JournalIo.writeAtomic(
                File(root, "muted.json"),
                json.encodeToString(JsonObject.serializer(), obj).toByteArray(StandardCharsets.UTF_8),
            )
        }

        private fun writeSnapshotDirectory(revDir: File, snapshot: MemorySnapshot) {
            val pagesDir = File(revDir, "pages")
            if (!pagesDir.exists() && !pagesDir.mkdirs()) {
                throw IllegalStateException("Unable to create pages directory: ${pagesDir.absolutePath}")
            }
            JournalIo.writeAtomic(
                File(revDir, "MEMORY.md"),
                snapshot.coreMemory.toByteArray(StandardCharsets.UTF_8),
            )
            val manifest = buildJsonArray {
                for (entry in snapshot.entries) {
                    JournalIo.writeAtomic(
                        File(pagesDir, "${entry.id}.md"),
                        entry.content.toByteArray(StandardCharsets.UTF_8),
                    )
                    add(encodeEntryMetadata(entry))
                }
            }
            JournalIo.writeAtomic(
                File(revDir, "manifest.json"),
                json.encodeToString(JsonArray.serializer(), manifest).toByteArray(StandardCharsets.UTF_8),
            )
            val metadata = buildJsonObject {
                put("watermark", JsonPrimitive(snapshot.watermark.toString()))
                put("record_watermark", JsonPrimitive(snapshot.recordWatermark.toString()))
                if (snapshot.quarantinedRecords.isNotEmpty()) {
                    put(
                        "quarantined_records",
                        buildJsonArray {
                            snapshot.quarantinedRecords.forEach { add(JsonPrimitive(it.toString())) }
                        },
                    )
                }
                if (snapshot.quarantinedNotes.isNotEmpty()) {
                    put(
                        "quarantined_notes",
                        buildJsonArray {
                            snapshot.quarantinedNotes.forEach { add(JsonPrimitive(it.toString())) }
                        },
                    )
                }
            }
            JournalIo.writeAtomic(
                File(revDir, "snapshot.json"),
                json.encodeToString(JsonObject.serializer(), metadata).toByteArray(StandardCharsets.UTF_8),
            )
        }

        private fun loadSnapshotDirectory(
            root: File,
            revision: Long,
            currentProgress: Pair<Long, Long>?,
        ): MemorySnapshot {
            if (revision == 0L) {
                if (currentProgress != null && (currentProgress.first != 0L || currentProgress.second != 0L)) {
                    throw IllegalStateException("Empty memory revision has nonzero progress")
                }
                return MemorySnapshot(revision = 0L)
            }
            val revDir = File(root, revisionRelativePath(revision))
            if (!revDir.isDirectory) {
                throw IllegalStateException("Memory snapshot directory missing: ${revDir.absolutePath}")
            }
            val metadata = readJsonObject(File(revDir, "snapshot.json"))
            val watermark = parseLongField(metadata, "watermark")
            val recordWatermark = parseLongField(metadata, "record_watermark")
            val quarantinedRecords = readLongList(metadata["quarantined_records"])
            val quarantinedNotes = readLongList(metadata["quarantined_notes"])
            if (currentProgress != null &&
                (currentProgress.first != watermark || currentProgress.second != recordWatermark)
            ) {
                throw IllegalStateException("Memory progress disagrees with snapshot.json")
            }
            val coreMemory = File(revDir, "MEMORY.md").readText(StandardCharsets.UTF_8)
            val manifestArr = readJsonArray(File(revDir, "manifest.json"))
            val seen = HashSet<String>()
            val entries = manifestArr.map { el ->
                val entry = decodeEntry(el.jsonObject, revDir)
                require(seen.add(entry.id)) { "Duplicate memory entry ID in manifest: ${entry.id}" }
                entry
            }
            val snapshot = MemorySnapshot(
                revision = revision,
                watermark = watermark,
                recordWatermark = recordWatermark,
                coreMemory = coreMemory,
                entries = entries,
                quarantinedRecords = quarantinedRecords,
                quarantinedNotes = quarantinedNotes,
            )
            validateSnapshot(snapshot)
            return snapshot
        }

        private fun readJsonObject(file: File): JsonObject =
            compactJson.parseToJsonElement(file.readText(StandardCharsets.UTF_8)).jsonObject

        private fun readJsonArray(file: File): JsonArray =
            compactJson.parseToJsonElement(file.readText(StandardCharsets.UTF_8)).jsonArray

        private fun parseLongField(obj: JsonObject, key: String): Long {
            val prim = obj[key]?.jsonPrimitive
                ?: throw IllegalArgumentException("Missing numeric field: $key")
            return prim.contentOrNull?.toLongOrNull() ?: prim.longOrNull
                ?: throw IllegalArgumentException("Invalid numeric field: $key")
        }

        private fun readLongList(el: kotlinx.serialization.json.JsonElement?): List<Long> {
            if (el == null) return emptyList()
            return el.jsonArray.map { item ->
                val prim = item.jsonPrimitive
                val v = prim.contentOrNull?.toLongOrNull() ?: prim.longOrNull
                require(v != null && v > 0L) { "Invalid sequence number in memory metadata" }
                v
            }
        }

        private fun encodeEvidence(ev: MemoryEvidence): JsonObject = buildJsonObject {
            put("session_id", JsonPrimitive(ev.sessionId))
            put("agent_id", JsonPrimitive(ev.agentId))
            put("message_id", JsonPrimitive(ev.messageId))
        }

        private fun decodeEvidence(obj: JsonObject): MemoryEvidence = MemoryEvidence(
            sessionId = obj["session_id"]?.jsonPrimitive?.contentOrNull ?: "",
            agentId = obj["agent_id"]?.jsonPrimitive?.contentOrNull ?: "",
            messageId = obj["message_id"]?.jsonPrimitive?.contentOrNull ?: "",
        ).also { it.validate() }

        private fun encodeEntryMetadata(entry: MemoryEntry): JsonObject = buildJsonObject {
            put("id", JsonPrimitive(entry.id))
            put("kind", JsonPrimitive(entry.kind.wireName))
            put("scope", JsonPrimitive(entry.scope.wireName))
            put("scope_id", JsonPrimitive(entry.scopeId))
            put("title", JsonPrimitive(entry.title))
            put("file", JsonPrimitive("pages/${entry.id}.md"))
            put("tags", buildJsonArray { entry.tags.forEach { add(JsonPrimitive(it)) } })
            put("related", buildJsonArray { entry.related.forEach { add(JsonPrimitive(it)) } })
            put("evidence", buildJsonArray { entry.evidence.forEach { add(encodeEvidence(it)) } })
            put("source_notes", buildJsonArray { entry.sourceNotes.forEach { add(JsonPrimitive(it.toString())) } })
            put(
                "procedure_records",
                buildJsonArray { entry.procedureRecords.forEach { add(JsonPrimitive(it.toString())) } },
            )
            put("merged_ids", buildJsonArray { entry.mergedIds.forEach { add(JsonPrimitive(it)) } })
            put("created_at", JsonPrimitive(entry.createdAt))
            put("updated_at", JsonPrimitive(entry.updatedAt))
            put("importance", JsonPrimitive(entry.importance))
            put("confidence", JsonPrimitive(entry.confidence))
            put("pinned", JsonPrimitive(entry.pinned))
        }

        private fun decodeEntry(obj: JsonObject, revDir: File): MemoryEntry {
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: ""
            require(MemoryIds.isValidMemoryId(id)) { "Invalid memory entry ID in manifest: $id" }
            val kindStr = obj["kind"]?.jsonPrimitive?.contentOrNull ?: ""
            val kind = MemoryKind.fromWireName(kindStr)
                ?: throw IllegalArgumentException("Unknown memory kind: $kindStr")
            val scopeStr = obj["scope"]?.jsonPrimitive?.contentOrNull ?: ""
            val scope = MemoryScope.fromWireName(scopeStr)
                ?: throw IllegalArgumentException("Unknown memory scope: $scopeStr")
            val scopeId = obj["scope_id"]?.jsonPrimitive?.contentOrNull ?: ""
            MemoryPartition.validateScope(scope, scopeId)
            val expectedFile = "pages/$id.md"
            val legacyFile = "entries/$id.md"
            val relFile = obj["file"]?.jsonPrimitive?.contentOrNull ?: expectedFile
            require(relFile == expectedFile || relFile == legacyFile) {
                "Invalid entry file path in manifest: $relFile"
            }
            val content = File(revDir, relFile).readText(StandardCharsets.UTF_8)
            return MemoryEntry(
                id = id,
                kind = kind,
                scope = scope,
                scopeId = scopeId,
                title = obj["title"]?.jsonPrimitive?.contentOrNull ?: "",
                content = content,
                tags = obj["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                related = obj["related"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                evidence = obj["evidence"]?.jsonArray?.map { decodeEvidence(it.jsonObject) }.orEmpty(),
                createdAt = obj["created_at"]?.jsonPrimitive?.longOrNull ?: 0L,
                updatedAt = obj["updated_at"]?.jsonPrimitive?.longOrNull ?: 0L,
                importance = obj["importance"]?.jsonPrimitive?.doubleOrNull ?: 0.5,
                confidence = obj["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.5,
                pinned = obj["pinned"]?.jsonPrimitive?.booleanOrNull ?: false,
                sourceNotes = readLongList(obj["source_notes"]),
                mergedIds = obj["merged_ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                procedureRecords = readLongList(obj["procedure_records"]),
            )
        }

        private fun encodeNote(note: MemoryNote): String = buildJsonObject {
            put("seq", JsonPrimitive(note.seq.toString()))
            put("kind", JsonPrimitive(note.kind.wireName))
            put("scope", JsonPrimitive(note.scope.wireName))
            put("scope_id", JsonPrimitive(note.scopeId))
            put("title", JsonPrimitive(note.title))
            put("content", JsonPrimitive(note.content))
            put("tags", buildJsonArray { note.tags.forEach { add(JsonPrimitive(it)) } })
            put("evidence", encodeEvidence(note.evidence))
            put("created_at", JsonPrimitive(note.createdAt))
        }.toString()

        private fun decodeNote(bytes: ByteArray): MemoryNote {
            val line = String(bytes, StandardCharsets.UTF_8).trim()
            val obj = compactJson.parseToJsonElement(line).jsonObject
            val seq = parseLongField(obj, "seq")
            require(seq > 0L) { "Invalid note seq" }
            val kindStr = obj["kind"]?.jsonPrimitive?.contentOrNull ?: ""
            val kind = MemoryKind.fromWireName(kindStr)
                ?: throw IllegalArgumentException("Unknown memory note kind: $kindStr")
            val scopeStr = obj["scope"]?.jsonPrimitive?.contentOrNull ?: ""
            val scope = MemoryScope.fromWireName(scopeStr)
                ?: throw IllegalArgumentException("Unknown memory note scope: $scopeStr")
            val scopeId = obj["scope_id"]?.jsonPrimitive?.contentOrNull ?: ""
            MemoryPartition.validateScope(scope, scopeId)
            val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: ""
            val content = obj["content"]?.jsonPrimitive?.contentOrNull ?: ""
            require(title.isNotEmpty() && content.isNotEmpty()) {
                "Memory note title and content are required"
            }
            val evidence = decodeEvidence(
                obj["evidence"]?.jsonObject ?: throw IllegalArgumentException("Missing note evidence"),
            )
            return MemoryNote(
                seq = seq,
                kind = kind,
                scope = scope,
                scopeId = scopeId,
                title = title,
                content = content,
                tags = obj["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                evidence = evidence,
                createdAt = obj["created_at"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }
    }
}
