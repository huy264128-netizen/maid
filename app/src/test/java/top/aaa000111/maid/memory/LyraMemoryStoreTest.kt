package top.aaa000111.maid.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class LyraMemoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun evidence(msg: String = "msg-1") = MemoryEvidence("sess-1", "agent-1", msg)

    @Test
    fun persistsAcrossReopenAndRetainsMaxEightRevisionsWithRollback() {
        val dir = tempFolder.newFolder("mem")
        val store = LyraMemoryStore(dir)

        for (i in 1..10) {
            val base = store.pinContext()
            val entry = MemoryEntry(
                id = "page_$i",
                kind = MemoryKind.FACT,
                scope = MemoryScope.GLOBAL,
                title = "Topic $i",
                content = "Content for revision $i",
                evidence = listOf(evidence("m-$i")),
                updatedAt = i.toLong(),
            )
            val nextEntries = base.snapshot.entries + entry
            val core = WikiLinks.appendIndex("Core rev $i", nextEntries)
            store.publishDream(
                base.snapshot.copy(coreMemory = core, entries = nextEntries),
                base,
            )
        }

        val revisions = store.listRevisions()
        // 8 retained revisions + rev 0
        assertEquals(9, revisions.size)
        assertEquals(10L, revisions.first())
        assertEquals(0L, revisions.last())
        assertTrue(store.readCoreMemory().contains(WikiLinks.INDEX_MARKER))
        assertTrue(store.readCoreMemory().contains("[[pages/page_10]]"))

        // Reopen from disk and verify state
        val reopened = LyraMemoryStore(dir)
        assertEquals(10L, reopened.activeSnapshot().revision)
        assertEquals("Content for revision 10", reopened.readEntry("pages/page_10")?.content)

        // Rollback to rev 5
        reopened.rollbackToRevision(5L)
        assertEquals(5L, reopened.activeSnapshot().revision)
        assertNotNull(reopened.readEntry("page_5"))
        assertNull(reopened.readEntry("page_6"))

        // Rollback to rev 0 (empty)
        reopened.rollbackToRevision(0L)
        assertEquals(0L, reopened.activeSnapshot().revision)
        assertTrue(reopened.listPages().isEmpty())
    }

    @Test
    fun forgetMutesTransitiveMergedIdsSourceNotesAndCleansWikiLinks() {
        val dir = tempFolder.newFolder("mem_forget")
        val store = LyraMemoryStore(dir)
        val note = store.appendNote(
            MemoryNote(
                title = "Secret Pref",
                content = "User likes dark mode",
                evidence = evidence("m-note"),
            ),
        )
        val base = store.pinContext()
        val entryA = MemoryEntry(
            id = "pref_merged",
            kind = MemoryKind.PREFERENCE,
            title = "Merged Pref",
            content = "Consolidated pref",
            evidence = listOf(evidence("m-note")),
            sourceNotes = listOf(note.seq),
            mergedIds = listOf("old_pref"),
        )
        val entryB = MemoryEntry(
            id = "other_page",
            kind = MemoryKind.FACT,
            title = "Other",
            content = "See [[pages/pref_merged]] for details.",
            related = listOf("pref_merged"),
            evidence = listOf(evidence("m-other")),
        )
        val core = WikiLinks.appendIndex("Core references [[pages/pref_merged]].", listOf(entryA, entryB))
        store.publishDream(
            base.snapshot.copy(
                watermark = note.seq,
                coreMemory = core,
                entries = listOf(entryA, entryB),
            ),
            base,
        )

        assertTrue(store.forget("pages/pref_merged"))
        assertNull(store.readEntry("pref_merged"))
        val updatedOther = store.readEntry("other_page")!!
        assertFalse(updatedOther.content.contains("pref_merged"))
        assertFalse(updatedOther.related.contains("pref_merged"))
        assertFalse(store.readCoreMemory().contains("pref_merged"))
        assertTrue(store.readCoreMemory().contains("[[pages/other_page]]"))

        // Record citing the forgotten message is muted
        val mutedRecord = ToRecord(
            sequence = 1L,
            sessionId = "sess-1",
            agentId = "agent-1",
            messages = listOf(DreamMessageItem("m-note", DreamMessageRole.USER, "hi")),
        )
        assertTrue(store.isRecordMuted(mutedRecord))

        // Reload preserves muted state
        val reloaded = LyraMemoryStore(dir)
        assertNull(reloaded.readEntry("pref_merged"))
        assertTrue(reloaded.isRecordMuted(mutedRecord))
    }

    @Test
    fun publishDreamRejectsCasConflictOnRevisionOrNewlyMutedItem() {
        val store = LyraMemoryStore(null)
        val n1 = store.appendNote(MemoryNote(title = "N1", content = "First", evidence = evidence("m1")))
        val base1 = store.pinContext()
        val base2 = store.pinContext()

        store.publishDream(base1.snapshot.copy(watermark = n1.seq), base1)
        try {
            store.publishDream(base2.snapshot.copy(watermark = n1.seq), base2)
            fail("Expected ConcurrentModificationException on stale revision")
        } catch (_: ConcurrentModificationException) {
            // expected
        }

        val n2 = store.appendNote(MemoryNote(title = "N2", content = "Second", evidence = evidence("m2")))
        val base3 = store.pinContext()
        assertTrue(store.forget(MemoryIds.formatNoteId(n2.seq)))
        try {
            store.publishDream(base3.snapshot.copy(watermark = n2.seq), base3)
            fail("Expected ConcurrentModificationException when note muted during dreaming")
        } catch (_: ConcurrentModificationException) {
            // expected
        }
    }

    @Test
    fun searchSupportsEnglishScoringChineseCjkBigramsRelatedBoostAndAccessControl() {
        val store = LyraMemoryStore(null)
        val base = store.pinContext()
        val entries = listOf(
            MemoryEntry(
                id = "invoice_guide",
                kind = MemoryKind.PROCEDURE,
                scope = MemoryScope.GLOBAL,
                title = "按季度整理差旅发票",
                content = "每季度末导出PDF并归类。",
                tags = listOf("财务", "发票"),
                related = listOf("reimburse_rules", "private_agent_page"),
                updatedAt = 10L,
            ),
            MemoryEntry(
                id = "reimburse_rules",
                kind = MemoryKind.FACT,
                scope = MemoryScope.GLOBAL,
                title = "报销审批人",
                content = "超过五千元需要总监审批。",
                updatedAt = 9L,
            ),
            MemoryEntry(
                id = "private_agent_page",
                kind = MemoryKind.FACT,
                scope = MemoryScope.AGENT,
                scopeId = "agent-secret",
                title = "Secret Agent Note",
                content = "Only agent-secret can see this.",
                updatedAt = 11L,
            ),
            MemoryEntry(
                id = "gradle_tips",
                kind = MemoryKind.EXPERIENCE,
                scope = MemoryScope.PROJECT,
                scopeId = "proj-maid",
                title = "Gradle Build Cache",
                content = "Run ./gradlew :app:testDebugUnitTest to verify JVM tests.",
                tags = listOf("android", "gradle"),
                pinned = true,
                updatedAt = 12L,
            ),
        )
        store.publishDream(base.snapshot.copy(entries = entries), base)

        val publicAccess = MemoryAccess(projectId = "proj-maid", agentId = "agent-1")

        // Chinese long-sentence query matched via CJK bigrams + 1-hop related boost
        val zhResult = store.search(MemoryQuery(text = "差旅发票怎么整理", access = publicAccess))
        assertTrue(zhResult.entries.any { it.entry.id == "invoice_guide" })
        assertTrue(zhResult.entries.any { it.entry.id == "reimburse_rules" })
        // Related link to private_agent_page must NOT leak across access boundary
        assertFalse(zhResult.entries.any { it.entry.id == "private_agent_page" })

        // English keyword match + project isolation
        val enResult = store.search(MemoryQuery(text = "gradle testDebugUnitTest", access = publicAccess))
        assertEquals("gradle_tips", enResult.entries.first().entry.id)

        val otherProject = store.search(MemoryQuery(text = "gradle", access = MemoryAccess(projectId = "proj-other")))
        assertTrue(otherProject.entries.isEmpty())
    }

    @Test
    fun recordQueuePersistsRecoversTornTailAndProjectsDreamMessages() {
        val dir = tempFolder.newFolder("rec_queue")
        val queue = RecordQueue(dir, initialConsumed = 0L)
        queue.push(
            ToRecord(
                sessionId = "s1",
                agentId = "a1",
                messages = listOf(
                    DreamMessageItem("m1", DreamMessageRole.USER, "My api_key=sk-1234567890abcdef12"),
                    DreamMessageItem(
                        messageId = "m2",
                        role = DreamMessageRole.TOOL,
                        toolResults = listOf(
                            DreamToolResult("c1", "memory_search", "sensitive memory content"),
                            DreamToolResult("c2", "shell_read", "x".repeat(5000)),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(1, queue.pendingCount())

        // Append torn line without newline to simulate crash mid-write
        File(dir, "records.jsonl").appendBytes("{\"sequence\":\"2\",\"truncated".toByteArray(StandardCharsets.UTF_8))

        val recovered = RecordQueue(dir, initialConsumed = 0L)
        assertEquals(1, recovered.pendingCount())
        val acquired = recovered.acquire()
        assertEquals(1, acquired.size)

        // Verify dreamMessage projection
        val userProj = RecordQueue.dreamMessage(acquired[0].messages[0]).toString()
        assertFalse(userProj.contains("sk-1234567890abcdef12"))
        assertTrue(userProj.contains(MemoryPrivacy.REDACTED))

        val toolProj = RecordQueue.dreamMessage(acquired[0].messages[1]).toString()
        assertTrue(toolProj.contains("[Memory result omitted]"))
        assertFalse(toolProj.contains("sensitive memory content"))
        assertTrue(toolProj.contains("…"))

        assertTrue(recovered.commitPrefix(acquired[0].sequence))
        assertEquals(0, recovered.pendingCount())
    }
}
