package top.aaa000111.maid.memory

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DreamConsolidatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun userRecord(
        sessionId: String,
        agentId: String,
        msgId: String,
        text: String,
        projectId: String = "",
        agentOnly: Boolean = false,
    ) = ToRecord(
        sessionId = sessionId,
        agentId = agentId,
        messages = listOf(DreamMessageItem(msgId, DreamMessageRole.USER, text)),
        projectId = projectId,
        agentOnly = agentOnly,
    )

    @Test
    fun preStagesNotesOnEmptyJsonAndIsolatesPartitions() = runBlocking {
        val dir = tempFolder.newFolder("dream_part")
        val runtime = LyraMemoryRuntime.create(dir)
        try {
            runtime.setPolicy(recording = true, useMemory = true, dreaming = true)
            runtime.configureDreaming(DreamOptions(schedule = DreamSchedule.MANUAL, retryLimit = 0))

            // Add 1 global note and 2 records in different partitions (global + project)
            val note = runtime.store.appendNote(
                MemoryNote(
                    scope = MemoryScope.GLOBAL,
                    title = "Global Note",
                    content = "User speaks Chinese",
                    evidence = MemoryEvidence("s1", "a1", "mn1"),
                ),
            )
            runtime.recordQueue.push(userRecord("s1", "a1", "m1", "Global chat message"))
            runtime.recordQueue.push(userRecord("s2", "a1", "m2", "Project chat message", projectId = "proj-x"))

            val seenScopes = mutableListOf<String>()
            runtime.setDriver(
                object : DreamLlmDriver {
                    override val supportsTools = false
                    override val contextWindowTokens = 8192
                    override suspend fun runDreamPage(
                        developerPrompt: String,
                        userPageJson: String,
                        tools: List<MemoryToolSpec>,
                    ): DreamLlmResponse {
                        val scopeTag = developerPrompt.substringAfter("Source scope: ").trim()
                        seenScopes.add(scopeTag)
                        return if (scopeTag == "project") {
                            DreamLlmResponse(
                                text = """{"entries":[{"source":0,"title":"Proj Fact","content":"In proj-x","kind":"fact","disposition":"durable"},{"source":0,"title":"Temp","content":"Skip me","disposition":"temporary"}]}""",
                            )
                        } else {
                            // Return empty entries: pre-staged global note must still publish!
                            DreamLlmResponse(text = """{"entries":[]}""")
                        }
                    }
                },
            )

            assertTrue(runtime.runDreamUntilIdle(forceManual = true))
            assertEquals(listOf("global", "project"), seenScopes)
            assertEquals(note.seq, runtime.store.activeSnapshot().watermark)
            assertEquals(2L, runtime.store.activeSnapshot().recordWatermark)

            val allPages = runtime.listPages()
            assertTrue(allPages.any { it.title == "Global Note" && it.scope == MemoryScope.GLOBAL && it.pinned })
            assertTrue(allPages.any { it.title == "Proj Fact" && it.scope == MemoryScope.PROJECT && it.scopeId == "proj-x" })
            assertFalse(allPages.any { it.title == "Temp" })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun supportsToolModeAndJsonCorrectionMode() = runBlocking {
        val runtime = LyraMemoryRuntime.create(null)
        try {
            runtime.setPolicy(recording = true, useMemory = true, dreaming = true)
            runtime.configureDreaming(DreamOptions(schedule = DreamSchedule.MANUAL, retryLimit = 0))

            runtime.recordQueue.push(userRecord("s1", "a1", "m1", "My favorite language is Kotlin"))
            runtime.setDriver(
                object : DreamLlmDriver {
                    override val supportsTools = true
                    override val contextWindowTokens = 16384
                    override suspend fun runDreamPage(
                        developerPrompt: String,
                        userPageJson: String,
                        tools: List<MemoryToolSpec>,
                    ): DreamLlmResponse {
                        val byName = tools.associateBy { it.name }
                        val create = byName.getValue("memory_create").execute(
                            """{"title":"Language","content":"Kotlin","kind":"preference","source":0}""",
                        )
                        assertFalse(create.isError)
                        val core = byName.getValue("memory_update").execute(
                            """{"id":"@core","content":"Primary language: Kotlin"}""",
                        )
                        assertFalse(core.isError)
                        return DreamLlmResponse(text = """{"entries":[]}""")
                    }
                },
            )
            assertTrue(runtime.runDreamUntilIdle(forceManual = true))
            val langPage = runtime.listPages().first { it.title == "Language" }
            assertEquals("Kotlin", langPage.content)
            assertTrue(runtime.readCoreMemory().contains("Primary language: Kotlin"))

            // Next run: JSON correction updates existing preference
            runtime.recordQueue.push(userRecord("s2", "a1", "m2", "Actually I switched to Rust"))
            runtime.setDriver(
                object : DreamLlmDriver {
                    override val supportsTools = false
                    override val contextWindowTokens = 16384
                    override suspend fun runDreamPage(
                        developerPrompt: String,
                        userPageJson: String,
                        tools: List<MemoryToolSpec>,
                    ): DreamLlmResponse = DreamLlmResponse(
                        text = """{"entries":[{"source":0,"title":"Language","content":"Rust","kind":"preference","disposition":"correction","corrects":"${MemoryIds.formatPageId(langPage.id)}"}]}""",
                    )
                },
            )
            assertTrue(runtime.runDreamUntilIdle(forceManual = true))
            assertEquals("Rust", runtime.store.readEntry(langPage.id)?.content)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun foregroundPriorityPreemptsWithoutConsumingRetries() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runtime = LyraMemoryRuntime.create(null, scope = scope)
        try {
            runtime.setPolicy(recording = true, useMemory = true, dreaming = true)
            runtime.configureDreaming(
                DreamOptions(schedule = DreamSchedule.MANUAL, foregroundPriority = true, retryLimit = 1),
            )
            runtime.recordQueue.push(userRecord("s1", "a1", "m1", "Remember this"))

            val started = CompletableDeferred<Unit>()
            var attempt = 0
            runtime.setDriver(
                object : DreamLlmDriver {
                    override val supportsTools = false
                    override val contextWindowTokens = 8192
                    override suspend fun runDreamPage(
                        developerPrompt: String,
                        userPageJson: String,
                        tools: List<MemoryToolSpec>,
                    ): DreamLlmResponse {
                        attempt++
                        if (attempt == 1) {
                            started.complete(Unit)
                            delay(10_000L)
                        }
                        return DreamLlmResponse(
                            text = """{"entries":[{"source":0,"title":"Saved","content":"After yield","kind":"fact"}]}""",
                        )
                    }
                },
            )

            val job = launch { runtime.runDreamUntilIdle(forceManual = true) }
            started.await()
            runtime.setForegroundBusy(true)
            job.join()

            // Retries must remain 0 and record stays pending
            assertEquals(0, runtime.status.value.retries)
            assertEquals(1, runtime.recordQueue.pendingCount())
            assertFalse(runtime.status.value.paused)

            // Foreground becomes idle -> retry succeeds
            runtime.setForegroundBusy(false)
            assertTrue(runtime.runDreamUntilIdle(forceManual = true))
            assertEquals(0, runtime.recordQueue.pendingCount())
            assertNotNull(runtime.listPages().firstOrNull { it.title == "Saved" })
        } finally {
            runtime.close()
            scope.cancel()
        }
    }

    @Test
    fun bisectsAndQuarantinesSingleBadRecordWithoutStallingGoodRecords() = runBlocking {
        val dir = tempFolder.newFolder("dream_quarantine")
        val runtime = LyraMemoryRuntime.create(dir)
        try {
            runtime.setPolicy(recording = true, useMemory = true, dreaming = true)
            runtime.configureDreaming(
                DreamOptions(schedule = DreamSchedule.MANUAL, retryLimit = 0, retryDelayMs = 10L),
            )

            runtime.recordQueue.push(userRecord("s1", "a1", "m1", "GOOD_1"))
            runtime.recordQueue.push(userRecord("s2", "a1", "m2", "POISON_RECORD"))
            runtime.recordQueue.push(userRecord("s3", "a1", "m3", "GOOD_3"))

            var poisonFixed = false
            runtime.setDriver(
                object : DreamLlmDriver {
                    override val supportsTools = false
                    override val contextWindowTokens = 8192
                    override suspend fun runDreamPage(
                        developerPrompt: String,
                        userPageJson: String,
                        tools: List<MemoryToolSpec>,
                    ): DreamLlmResponse {
                        if (!poisonFixed && userPageJson.contains("POISON_RECORD")) {
                            return DreamLlmResponse(text = "not-valid-json")
                        }
                        val title = when {
                            userPageJson.contains("GOOD_1") -> "Good1"
                            userPageJson.contains("POISON_RECORD") -> "RecoveredPoison"
                            else -> "Good3"
                        }
                        return DreamLlmResponse(
                            text = """{"entries":[{"source":0,"title":"$title","content":"OK","kind":"fact"}]}""",
                        )
                    }
                },
            )

            assertTrue(runtime.runDreamUntilIdle(forceManual = true))

            val snap = runtime.store.activeSnapshot()
            assertEquals(3L, snap.recordWatermark)
            assertEquals(listOf(2L), snap.quarantinedRecords)
            assertEquals(0, runtime.recordQueue.pendingCount())
            assertTrue(runtime.listPages().any { it.title == "Good1" })
            assertTrue(runtime.listPages().any { it.title == "Good3" })
            assertFalse(runtime.listPages().any { it.title == "RecoveredPoison" })

            // Fix poison and replay quarantined record
            poisonFixed = true
            runtime.retryFailed()
            assertTrue(runtime.runDreamUntilIdle(forceManual = false))
            assertTrue(runtime.store.activeSnapshot().quarantinedRecords.isEmpty())
            assertTrue(runtime.listPages().any { it.title == "RecoveredPoison" })

            // clearAllMemory wipes disk & state cleanly
            runtime.clearAllMemory()
            assertTrue(runtime.listPages().isEmpty())
            assertEquals(0L, runtime.store.activeSnapshot().revision)
            assertEquals(0, runtime.recordQueue.pendingCount())
        } finally {
            runtime.close()
        }
    }
}
