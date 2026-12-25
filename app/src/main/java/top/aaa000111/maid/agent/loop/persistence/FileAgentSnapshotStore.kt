package top.aaa000111.maid.agent.loop.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32
import kotlin.coroutines.coroutineContext

/**
 * 独立存储时由仓库持有一个实例，传入应用私有目录。若 [AgentSnapshotCodec] 已嵌入
 * 原会话文件，就不再写本目录。读取不创建目录、不修复或重写文件、也不触发任何任务。
 */
class FileAgentSnapshotStore(root: Path) {
    private val directory = root.resolve("agent_snapshots")
    private val mutex = Mutex()

    /** 原子移动不可用或写入失败时向调用者报告异常，保留旧版本。 */
    suspend fun save(expectedSessionId: String, snapshot: AgentSessionSnapshot) = onDisk<Unit> {
        val payload = AgentSnapshotCodec.encode(expectedSessionId, snapshot)
        val json = JsonObject(payload + (CHECKSUM to checksum(payload)))
        val bytes = json.toString().encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size <= MAX_BYTES) { "Agent snapshot exceeds the size limit" }
        val key = fileKey(expectedSessionId)
        Files.createDirectories(directory)
        check(Files.isDirectory(directory, NOFOLLOW_LINKS))
        val temp = Files.createTempFile(directory, "$key.", ".tmp")
        try {
            FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { channel ->
                val data = ByteBuffer.wrap(bytes)
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            coroutineContext.ensureActive()
            Files.move(temp, directory.resolve("$key.json"), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** 缺失、损坏、版本过新或所属会话不匹配均返回 null，绝不返回部分历史。 */
    suspend fun restore(expectedSessionId: String): AgentSessionSnapshot? = onDisk {
        try {
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return@onDisk null
            val path = directory.resolve("${fileKey(expectedSessionId)}.json")
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return@onDisk null
            val bytes = FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
                val length = channel.size()
                if (length !in 1L..MAX_BYTES.toLong()) return@onDisk null
                val buffer = ByteBuffer.allocate(length.toInt())
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) return@onDisk null
                }
                buffer.array()
            }
            val json = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
                as? JsonObject ?: return@onDisk null
            // 兼容未带校验值的旧快照。即使文本损坏后仍是合法 JSON，也不能悄悄拼入历史。
            val expected = json[CHECKSUM]
            if (expected != null && expected != checksum(JsonObject(json - CHECKSUM))) return@onDisk null
            AgentSnapshotCodec.restore(expectedSessionId, json)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    suspend fun delete(sessionId: String) = onDisk { removeFiles(fileKey(sessionId)) }

    suspend fun clear() = onDisk { removeFiles(null) }

    private fun removeFiles(key: String?) {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(directory).use { files ->
            for (path in files) {
                val name = path.fileName.toString()
                if (key != null && !name.startsWith("$key.")) continue
                if (OWN_FILE.matches(name) && Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(path)
                }
            }
        }
    }

    private suspend fun <T> onDisk(block: suspend () -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { block() } }

    // 旧会话 ID 允许斜线；不可用字符替换会使不同会话落到同一个文件。
    private fun fileKey(id: String): String {
        require(id.isNotBlank())
        val bytes = id.encodeToByteArray(throwOnInvalidSequence = true)
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    // 仅检测意外损坏。来源和工具归属仍须经过编解码器校验。
    private fun checksum(payload: JsonObject): JsonPrimitive {
        val crc = CRC32()
        crc.update(payload.toString().encodeToByteArray(throwOnInvalidSequence = true))
        return JsonPrimitive(crc.value)
    }

    private companion object {
        const val CHECKSUM = "crc32"
        // 在分配内存和解析 JSON 之前拒绝异常大的文件。快照只含文本和 ID，不含附件字节。
        const val MAX_BYTES = 8 * 1024 * 1024
        val OWN_FILE = Regex("""[A-Za-z0-9_-]{43}\.(?:json|[^.]+\.tmp)""")
    }
}
