package top.aaa000111.maid.agent.loop.persistence

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files

class FileAgentSnapshotStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val root get() = folder.root.toPath()
    private val directory get() = root.resolve("agent_snapshots").toFile()
    private val session = sessionFixture()
    private val owner = session.sessionId

    @Test
    fun reopeningOnlyReturnsAClosedCopyAndNeverWritesToDisk() = runBlocking {
        val store = FileAgentSnapshotStore(root)
        assertNull(store.restore(owner))
        assertFalse(directory.exists())
        val live = session.copy(tasks = session.tasks.map { it.copy(status = SnapshotTaskStatus.RUNNING) })
        store.save(owner, live)
        val committed = directory.listFiles()!!.single()
        val before = committed.readBytes()
        val abandoned = directory.resolve("${committed.nameWithoutExtension}.123.tmp")
        abandoned.writeText("unfinished")
        val reopened = FileAgentSnapshotStore(root)
        val restored = requireNotNull(reopened.restore(owner))
        assertEquals(SnapshotRunStatus.INTERRUPTED, restored.status)
        assertEquals(SnapshotTaskStatus.INTERRUPTED, restored.tasks.single().status)
        assertEquals(restored, reopened.restore(owner))
        assertArrayEquals(before, committed.readBytes())
        assertEquals("unfinished", abandoned.readText())
        assertEquals(SnapshotTaskStatus.RUNNING, live.tasks.single().status)
    }

    @Test
    fun similarIdsStaySeparateAndAFileFromAnotherSessionIsRejected() = runBlocking {
        val store = FileAgentSnapshotStore(root)
        val other = sessionFixture("session_alpha")
        store.save(owner, session)
        val firstFile = directory.listFiles()!!.single()
        store.save(other.sessionId, other)
        assertEquals(2, directory.listFiles()!!.size)
        assertEquals(session, store.restore(owner))
        assertEquals(other, store.restore(other.sessionId))
        val secondFile = directory.listFiles()!!.single { it != firstFile }
        firstFile.writeBytes(secondFile.readBytes())
        assertNull(store.restore(owner))
        assertEquals(other, store.restore(other.sessionId))
        val abandoned = directory.resolve("${firstFile.nameWithoutExtension}.123.tmp").apply { writeText("?") }
        val unrelated = directory.resolve("unrelated.json").apply { writeText("untouched") }
        store.delete(owner)
        assertFalse(abandoned.exists())
        assertEquals(other, store.restore(other.sessionId))
        store.clear()
        assertNull(store.restore(other.sessionId))
        assertEquals(listOf(unrelated), directory.listFiles()!!.toList())
    }

    @Test
    fun failedValidationAndFailedPublishLeaveNoPartialReplacement() = runBlocking {
        val store = FileAgentSnapshotStore(root)
        store.save(owner, session)
        val other = sessionFixture("foreign")
        for (invalid in listOf(other, session.copy(tasks = other.tasks), session.copy(messages = other.messages))) {
            val failure = runCatching { store.save(owner, invalid) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(session, store.restore(owner))
        }
        val target = directory.listFiles()!!.single()
        val backup = folder.root.resolve("fixture_backup.json")
        Files.move(target.toPath(), backup.toPath())
        assertTrue(target.mkdir())
        val failure = runCatching { store.save(owner, session) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf(target), directory.listFiles()!!.toList())
        assertTrue(target.isDirectory)
        assertTrue(backup.isFile)
    }

    @Test
    fun invalidUtf8TruncationAndOversizeFailWithoutOverwritingTheSource() = runBlocking {
        val store = FileAgentSnapshotStore(root)
        store.save(owner, session)
        val file = directory.listFiles()!!.single()
        val valid = file.readBytes()
        val badEncoding = valid.clone().apply { this[indexOf('u'.code.toByte())] = 0xff.toByte() }
        for (invalid in listOf(byteArrayOf(), valid.copyOf(valid.size / 2), badEncoding)) {
            file.writeBytes(invalid)
            assertNull(store.restore(owner))
            assertArrayEquals(invalid, file.readBytes())
        }
        RandomAccessFile(file, "rw").use { it.setLength(32L * 1024 * 1024) }
        assertNull(store.restore(owner))
        assertEquals(32L * 1024 * 1024, file.length())
        store.save(owner, session)
        assertEquals(session, store.restore(owner))
    }

    @Test
    fun stillValidJsonWithAlteredTextIsRejectedAndLegacyFilesRemainReadable() = runBlocking {
        val store = FileAgentSnapshotStore(root)
        store.save(owner, session)
        val file = directory.listFiles()!!.single()
        val before = file.readText()
        val corrupted = before.replace("合成回答", "合成回签")
        assertTrue(before != corrupted)
        file.writeText(corrupted)
        assertNull(store.restore(owner))
        assertEquals(corrupted, file.readText())

        val legacy = AgentSnapshotCodec.encode(owner, session).toString()
        file.writeText(legacy)
        assertEquals(session, store.restore(owner))
        assertEquals(legacy, file.readText())
    }

    @Test
    fun independentReaderAlwaysSeesACompleteVersionDuringReplacement() = runBlocking {
        val writer = FileAgentSnapshotStore(root)
        val reader = FileAgentSnapshotStore(root)
        val second = session.copy(messages = session.messages.take(1), tasks = emptyList(), model = null)
        writer.save(owner, session)
        val writing = async {
            repeat(16) { index -> writer.save(owner, if (index % 2 == 0) session else second) }
        }
        repeat(32) {
            val observed = reader.restore(owner)
            assertTrue(observed == session || observed == second)
        }
        writing.await()
        assertEquals(second, reader.restore(owner))
        assertEquals(1, directory.listFiles()!!.size)
    }
}
