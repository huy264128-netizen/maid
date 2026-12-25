package top.aaa000111.maid.memory

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class MemoryContextAndToolsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun formatsMemoryContextWithRedactionAndEnforces200LineAnd25600ByteCaps() {
        val emptyPinned = PinnedMemoryContext()
        assertTrue(emptyPinned.isEmpty())
        assertNull(emptyPinned.formatInjectedContext())

        val access = MemoryAccess(projectId = "p1", agentId = "a1")
        val pinned = PinnedMemoryContext(
            snapshot = MemorySnapshot(
                coreMemory = "User uses Kotlin. token=sk-1234567890abcdef12",
                entries = listOf(
                    MemoryEntry(
                        id = "pin_1",
                        scope = MemoryScope.PROJECT,
                        scopeId = "p1",
                        title = "Build Tip",
                        content = "Use Gradle 9.",
                        pinned = true,
                    ),
                    MemoryEntry(
                        id = "other_proj",
                        scope = MemoryScope.PROJECT,
                        scopeId = "p2",
                        title = "Hidden",
                        content = "Should not appear",
                        pinned = true,
                    ),
                ),
            ),
            pendingNotes = listOf(
                MemoryNote(
                    seq = 1L,
                    scope = MemoryScope.GLOBAL,
                    title = "Recent",
                    content = "Prefers Chinese responses",
                    evidence = MemoryEvidence("s1", "a1", "m1"),
                ),
            ),
            access = access,
        )

        val formatted = pinned.formatInjectedContext()!!
        assertTrue(formatted.contains("<memory_context>"))
        assertTrue(formatted.contains("## Core Memory"))
        assertTrue(formatted.contains("## Pinned Memories"))
        assertTrue(formatted.contains("### Build Tip [pages/pin_1]"))
        assertTrue(formatted.contains("## Recent Notes"))
        assertTrue(formatted.contains("### Recent [notes/1]"))
        assertFalse(formatted.contains("Should not appear"))
        assertFalse(formatted.contains("sk-1234567890abcdef12"))
        assertTrue(formatted.contains(MemoryPrivacy.REDACTED))

        // Enforce 200-line cap
        val manyLines = (1..250).joinToString("\n") { "Line $it" }
        val lineCapped = PinnedMemoryContext(
            snapshot = MemorySnapshot(coreMemory = manyLines),
        ).formatInjectedContext()!!
        val innerLineCapped = lineCapped.substringAfter("<memory_context>\n").substringBefore("\n</memory_context>")
        assertTrue(innerLineCapped.contains(MemoryContextFormatter.TRUNCATION_MARKER.trim()))
        assertTrue(innerLineCapped.lines().size <= MemoryContextFormatter.MAX_LINES)

        // Enforce 25,600-byte UTF-8 cap cleanly with multibyte Chinese chars
        val hugeChinese = "中文记忆内容".repeat(3000)
        val byteCapped = PinnedMemoryContext(
            snapshot = MemorySnapshot(coreMemory = hugeChinese),
        ).formatInjectedContext()!!
        val innerByteCapped = byteCapped.substringAfter("<memory_context>\n").substringBefore("\n</memory_context>")
        assertTrue(innerByteCapped.contains(MemoryContextFormatter.TRUNCATION_MARKER.trim()))
        assertTrue(innerByteCapped.toByteArray(StandardCharsets.UTF_8).size <= MemoryContextFormatter.MAX_UTF8_BYTES)
    }

    @Test
    fun mainToolsRespectReadOnlyScopeTaintingAndRedaction() = runBlocking {
        val store = LyraMemoryStore(null)
        val access = MemoryAccess(projectId = "proj-1", workspace = "/work", agentId = "agent-1")
        val tracker = MemorySessionTracker(access)

        // Read-only mode for subagents exposes only search & read
        val readOnlyTools = LyraMemoryTools.createMainMemoryTools(
            store = store,
            access = access,
            sessionId = "s1",
            tracker = tracker,
            readOnly = true,
        )
        assertEquals(listOf("memory_search", "memory_read"), readOnlyTools.map { it.name })

        // Main agent gets all 4 tools
        val tools = LyraMemoryTools.createMainMemoryTools(
            store = store,
            access = access,
            sessionId = "s1",
            tracker = tracker,
            readOnly = false,
        ).associateBy { it.name }
        assertEquals(4, tools.size)

        // Remember a project-scoped note (default scope from projectId)
        val remRes = tools.getValue("memory_remember").execute(
            """{"title":"API Note","content":"password=secret123 remember this","kind":"fact"}""",
        )
        assertFalse(remRes.isError)
        val remObj = json.parseToJsonElement(remRes.text).jsonObject
        assertEquals("project", remObj["scope"]?.jsonPrimitive?.content)
        val noteId = remObj["note_id"]!!.jsonPrimitive.content
        assertFalse(tracker.isAgentOnly)

        // Reading the note returns redacted content
        val readRes = tools.getValue("memory_read").execute("""{"id":"$noteId"}""")
        assertFalse(readRes.isError)
        assertFalse(readRes.text.contains("secret123"))
        assertTrue(readRes.text.contains(MemoryPrivacy.REDACTED))

        // Forging another scope_id is rejected
        val forgedRes = tools.getValue("memory_remember").execute(
            """{"title":"Bad","content":"X","scope":"project","scope_id":"other-proj"}""",
        )
        assertTrue(forgedRes.isError)

        // Writing an agent-scoped note taints the session tracker to agentOnly
        val privRes = tools.getValue("memory_remember").execute(
            """{"title":"Private","content":"Only for this agent","scope":"agent"}""",
        )
        assertFalse(privRes.isError)
        assertTrue(tracker.isAgentOnly)
        assertEquals(MemoryScope.AGENT, tracker.defaultWriteScope())

        // Subsequent omitted-scope remember defaults to agent because session is tainted
        val afterTaint = tools.getValue("memory_remember").execute(
            """{"title":"Followup","content":"Auto private"}""",
        )
        assertEquals("agent", json.parseToJsonElement(afterTaint.text).jsonObject["scope"]?.jsonPrimitive?.content)

        // Forget note works and hides it from search
        val forgetRes = tools.getValue("memory_forget").execute("""{"id":"$noteId"}""")
        assertFalse(forgetRes.isError)
        assertTrue(json.parseToJsonElement(forgetRes.text).jsonObject["matched"]?.jsonPrimitive?.booleanOrNull == true)

        val searchRes = tools.getValue("memory_search").execute("""{"query":"API"}""")
        val notes = json.parseToJsonElement(searchRes.text).jsonObject["pending_notes"]!!.jsonArray
        assertTrue(notes.none { it.jsonObject["note_id"]?.jsonPrimitive?.content == noteId })
        assertTrue(notes.isEmpty())
    }

    @Test
    fun dreamToolsEnforceProcedurePromotionPreferenceEvidenceCoreGuardsAndMergeRedirect() = runBlocking {
        val store = LyraMemoryStore(null)
        val note = store.appendNote(
            MemoryNote(
                title = "Initial Note",
                content = "Keep responses concise",
                kind = MemoryKind.PREFERENCE,
                evidence = MemoryEvidence("s1", "a1", "m-note"),
            ),
        )
        val rec1 = ToRecord(
            sequence = 1L,
            sessionId = "s1",
            agentId = "a1",
            messages = listOf(
                DreamMessageItem("m1", DreamMessageRole.USER, "I prefer dark theme"),
                DreamMessageItem("m2", DreamMessageRole.ASSISTANT, "Noted"),
                DreamMessageItem(
                    "m3",
                    DreamMessageRole.TOOL,
                    toolResults = listOf(DreamToolResult("c1", "run_tests", "PASSED", isError = false)),
                ),
            ),
        )
        val rec2 = ToRecord(
            sequence = 2L,
            sessionId = "s2",
            agentId = "a1",
            messages = listOf(
                DreamMessageItem(
                    "m4",
                    DreamMessageRole.TOOL,
                    toolResults = listOf(DreamToolResult("c2", "run_tests", "PASSED", isError = false)),
                ),
            ),
        )

        val workspace = DreamWorkspace(store.pinContext(), listOf(rec1, rec2))
        workspace.setSources(
            listOf(
                DreamSource(MemoryEvidence("s1", "a1", "m1"), MemoryScope.GLOBAL, "", recordSeq = 1L, role = DreamMessageRole.USER),
                DreamSource(MemoryEvidence("s1", "a1", "m2"), MemoryScope.GLOBAL, "", recordSeq = 1L, role = DreamMessageRole.ASSISTANT),
                DreamSource(MemoryEvidence("s1", "a1", "m3"), MemoryScope.GLOBAL, "", recordSeq = 1L, successfulTool = true, role = DreamMessageRole.TOOL),
                DreamSource(MemoryEvidence("s2", "a1", "m4"), MemoryScope.GLOBAL, "", recordSeq = 2L, successfulTool = true, role = DreamMessageRole.TOOL),
            ),
        )
        val tools = LyraMemoryTools.createDreamMemoryTools(workspace).associateBy { it.name }

        // record_list & record_read & inbox_list work
        assertEquals(2, json.parseToJsonElement(tools.getValue("record_list").execute("{}").text).jsonObject["total"]?.jsonPrimitive?.content?.toInt())
        assertFalse(tools.getValue("record_read").execute("""{"index":0}""").isError)
        assertEquals(1, json.parseToJsonElement(tools.getValue("inbox_list").execute("{}").text).jsonObject["total"]?.jsonPrimitive?.content?.toInt())

        // Preference citing assistant message is rejected; citing user message succeeds
        assertTrue(
            tools.getValue("memory_create").execute(
                """{"title":"Theme","content":"Dark","kind":"preference","source":1}""",
            ).isError,
        )
        val prefCreate = tools.getValue("memory_create").execute(
            """{"title":"Theme","content":"Dark","kind":"preference","source":0}""",
        )
        assertFalse(prefCreate.isError)
        val prefId = json.parseToJsonElement(prefCreate.text).jsonObject["id"]!!.jsonPrimitive.content

        // Procedure starts as Experience on first run, promotes to Procedure on 2nd distinct successful run
        val proc1 = tools.getValue("memory_create").execute(
            """{"title":"Run Tests","content":"Run unit tests","kind":"procedure","source":2}""",
        )
        assertFalse(proc1.isError)
        val procId = json.parseToJsonElement(proc1.text).jsonObject["id"]!!.jsonPrimitive.content
        assertEquals(MemoryKind.EXPERIENCE, workspace.snapshot().findEntry(procId)?.kind)

        val proc2 = tools.getValue("memory_create").execute(
            """{"title":"Run Tests","content":"Run unit tests","kind":"procedure","source":3}""",
        )
        assertFalse(proc2.isError)
        assertEquals(MemoryKind.PROCEDURE, workspace.snapshot().findEntry(procId)?.kind)

        // Editing Procedure body demotes it back to Experience
        assertFalse(tools.getValue("memory_update").execute("""{"id":"$procId","content":"Run all gradle tests"}""").isError)
        assertEquals(MemoryKind.EXPERIENCE, workspace.snapshot().findEntry(procId)?.kind)

        // @core rejects indexMarker, accepts clean markdown
        assertTrue(
            tools.getValue("memory_update").execute(
                """{"id":"@core","content":"Bad ${WikiLinks.INDEX_MARKER}"}""",
            ).isError,
        )
        assertFalse(
            tools.getValue("memory_update").execute(
                """{"id":"@core","content":"Core links [[$prefId]]"}""",
            ).isError,
        )

        // Merge prefId into procId redirects links in @core and records mergedIds
        assertFalse(
            tools.getValue("memory_delete").execute(
                """{"id":"$prefId","merge_into":"$procId"}""",
            ).isError,
        )
        val finished = workspace.finish()
        assertTrue(finished.coreMemory.contains("[[$procId]]"))
        assertFalse(finished.coreMemory.contains(prefId))
        val target = finished.findEntry(procId)!!
        assertTrue(MemoryIds.pageKeyFromId(prefId) in target.mergedIds)
        assertEquals(note.seq, finished.watermark)
        assertEquals(2L, finished.recordWatermark)
    }
}
