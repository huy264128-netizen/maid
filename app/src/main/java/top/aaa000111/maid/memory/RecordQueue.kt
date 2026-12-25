package top.aaa000111.maid.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * L0 completed-run journal & double-buffered queue ported from LyraLab
 * `Desktop/src/dream/recordQueue.{hpp,cpp}` and `Desktop/src/memory/journal.hpp`.
 */
class RecordQueue(
    private val directory: File? = null,
    initialConsumed: Long = 0L,
    private val onAvailable: (() -> Unit)? = null,
    private val onWriteStatusChanged: (() -> Unit)? = null,
) {
    private val lock = Any()
    private val journalFile: File? = directory?.let { File(it, "records.jsonl") }
    private val retryFile: File? = directory?.let { File(it, "records.retry.jsonl") }

    private var sequence: Long = initialConsumed
    private val failed = ArrayDeque<ToRecord>()
    private var staged: Boolean = false
    private var checkTail: Boolean = false
    private var lastError: String = ""
    private val pending = mutableListOf<ToRecord>()
    private val active = mutableListOf<ToRecord>()

    init {
        if (directory != null) {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create record journal directory: ${directory.absolutePath}")
            }
            reloadAfter(initialConsumed)
        }
    }

    fun push(record: ToRecord) {
        validateRecord(record)
        val stamped = if (record.createdAt <= 0L) {
            record.copy(createdAt = System.currentTimeMillis() / 1000L)
        } else {
            record
        }
        submit(stamped)
    }

    fun failedCount(): Int = synchronized(lock) { failed.size }

    fun writeError(): String = synchronized(lock) { lastError }

    fun pendingCount(): Int = synchronized(lock) { active.size + pending.size }

    fun retryFailed(): Int = submit(null)

    fun reloadAfter(consumed: Long) {
        synchronized(lock) {
            val journal = journalFile ?: throw IllegalStateException("Cannot replay an in-memory record queue")
            val recovered = if (journal.exists()) {
                JournalIo.recover(journal, consumed, ::decodeRecord) { it.sequence }
            } else {
                emptyList()
            }
            val last = maxOf(consumed, recovered.lastOrNull()?.sequence ?: consumed)
            if (failed.isEmpty() && retryFile != null && retryFile.exists()) {
                val retries = JournalIo.recover(
                    retryFile,
                    last,
                    ::decodeRecord,
                    repairTail = false,
                ) { it.sequence }
                failed.addAll(retries)
                staged = true
            }
            if (failed.isNotEmpty() && failed.first().sequence <= last) {
                throw IllegalStateException("Record replay conflicts with a pending write")
            }
            if (failed.isEmpty()) {
                discardRetryFileLocked()
            } else if (lastError.isEmpty()) {
                lastError = "Interrupted record write awaiting retry"
            }
            sequence = last
            checkTail = false
            active.clear()
            pending.clear()
            pending.addAll(recovered)
        }
    }

    fun readRecord(id: Long): ToRecord? = synchronized(lock) {
        if (id <= 0L || id > sequence) return null
        for (batch in listOf(active, pending)) {
            batch.firstOrNull { it.sequence == id }?.let { return it }
        }
        val journal = journalFile ?: return null
        if (!journal.exists()) return null
        var result: ToRecord? = null
        JournalIo.scanBackwards(journal, repairTail = false) { bytes ->
            val record = decodeRecord(bytes)
            when {
                record.sequence > id -> true
                record.sequence == id -> {
                    result = record
                    false
                }
                else -> false
            }
        }
        result
    }

    fun acquire(): List<ToRecord> = synchronized(lock) {
        if (active.isEmpty() && pending.isNotEmpty()) {
            active.addAll(pending)
            pending.clear()
        }
        active.toList()
    }

    fun commitPrefix(throughSequence: Long): Boolean = synchronized(lock) {
        val index = active.indexOfFirst { it.sequence == throughSequence }
        if (index < 0) return false
        repeat(index + 1) { active.removeAt(0) }
        true
    }

    fun clear() {
        synchronized(lock) {
            sequence = 0L
            failed.clear()
            staged = false
            checkTail = false
            lastError = ""
            pending.clear()
            active.clear()
            journalFile?.delete()
            retryFile?.delete()
        }
    }

    private fun submit(record: ToRecord?): Int {
        var wake = false
        var changed = false
        var error: String? = null
        val retries: Int
        synchronized(lock) {
            val wasEmpty = pending.isEmpty()
            retries = failed.size
            val wasFailing = lastError.isNotEmpty()
            if (record != null) {
                val previous = if (failed.isEmpty()) sequence else failed.last().sequence
                if (previous == Long.MAX_VALUE) {
                    throw ArithmeticException("Record journal sequence exhausted")
                }
                val assigned = record.copy(sequence = previous + 1L)
                if (journalFile == null) {
                    pending.add(assigned)
                    sequence++
                } else {
                    failed.addLast(assigned)
                    staged = false
                }
            }
            try {
                if (failed.isNotEmpty()) {
                    persistLocked()
                }
                discardRetryFileLocked()
            } catch (e: Exception) {
                val suffix = if (staged) " (saved for retry)" else " (unsaved records are in memory only)"
                lastError = (e.message ?: "Record write failed") + suffix
                error = lastError
            }
            wake = wasEmpty && pending.isNotEmpty()
            changed = wasFailing || lastError.isNotEmpty()
        }
        if (wake) onAvailable?.invoke()
        if (changed) onWriteStatusChanged?.invoke()
        if (error != null) throw IllegalStateException(error)
        return retries
    }

    private fun persistLocked() {
        val journal = journalFile ?: return
        val retry = retryFile ?: return
        var firstLine: ByteArray? = null
        if (!staged) {
            val payload = buildString {
                for (item in failed) {
                    val line = encodeRecord(item)
                    if (firstLine == null) {
                        firstLine = line.toByteArray(StandardCharsets.UTF_8)
                    }
                    append(line).append('\n')
                }
            }.toByteArray(StandardCharsets.UTF_8)
            JournalIo.writeAtomic(retry, payload)
            staged = true
        }
        if (checkTail && journal.exists()) {
            val found = JournalIo.recover(journal, sequence, ::decodeRecord) { it.sequence }
            for (entry in found) {
                if (failed.isEmpty() || encodeRecord(entry) != encodeRecord(failed.first())) {
                    throw IllegalStateException("Unexpected record journal entry during retry")
                }
                pending.add(entry)
                sequence = entry.sequence
                failed.removeFirst()
                firstLine = null
            }
            checkTail = false
        }
        while (failed.isNotEmpty()) {
            val item = failed.first()
            val bytes = firstLine ?: encodeRecord(item).toByteArray(StandardCharsets.UTF_8)
            try {
                JournalIo.appendLine(journal, bytes)
            } catch (e: Exception) {
                checkTail = true
                throw e
            }
            pending.add(item)
            sequence = item.sequence
            failed.removeFirst()
            firstLine = null
        }
    }

    private fun discardRetryFileLocked() {
        if (!staged) return
        val retry = retryFile ?: return
        if (retry.exists() && !retry.delete()) {
            lastError = "Unable to remove committed recovery file: ${retry.absolutePath}"
            return
        }
        staged = false
        lastError = ""
    }

    companion object {
        private const val TOOL_RESULT_BUDGET_BYTES = 4096
        private const val MAX_OWNER_UTF8_BYTES = 32_768
        private val json = Json { ignoreUnknownKeys = true }

        fun validateRecord(record: ToRecord) {
            require(record.sessionId.isNotBlank() && record.agentId.isNotBlank()) {
                "Conversation record requires session and agent IDs"
            }
            require(record.messages.isNotEmpty()) { "Empty conversation record" }
            require(record.createdAt >= 0L) { "Invalid record timestamp" }
            validateOwnerString(record.workspace)
            validateOwnerString(record.projectId)
            val seenIds = HashSet<String>(record.messages.size)
            for (message in record.messages) {
                require(message.messageId.isNotBlank() && seenIds.add(message.messageId)) {
                    "Record message IDs must be non-blank and unique"
                }
            }
        }

        private fun validateOwnerString(owner: String) {
            if (owner.isEmpty()) return
            require(
                !owner.contains('\u0000') &&
                    owner.isNotBlank() &&
                    owner.toByteArray(StandardCharsets.UTF_8).size <= MAX_OWNER_UTF8_BYTES,
            ) { "Invalid conversation record metadata" }
        }

        fun containsMemoryLookup(messages: List<DreamMessageItem>): Boolean {
            fun isLookup(name: String?): Boolean = name == "memory_read" || name == "memory_search"
            return messages.any { msg ->
                msg.toolCalls.any { isLookup(it.name) } || msg.toolResults.any { isLookup(it.name) }
            }
        }

        /**
         * Model-facing projection shared by paging and `record_read`.
         * Strips attachments/reasoning, replaces tool arguments with `{}`,
         * omits `memory_*` tool result bodies, truncates other tool outputs to 4096 UTF-8 bytes + `…`,
         * and runs privacy redaction.
         */
        fun dreamMessage(message: DreamMessageItem): JsonObject {
            val items = buildJsonArray {
                if (message.text.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("text"))
                            put("text", JsonPrimitive(message.text))
                        },
                    )
                }
                if (!message.refusal.isNullOrEmpty()) {
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("refusal"))
                            put("text", JsonPrimitive(message.refusal))
                        },
                    )
                }
                for (call in message.toolCalls) {
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("tool_call"))
                            put("id", JsonPrimitive(call.id))
                            put("name", JsonPrimitive(call.name))
                            put("arguments", JsonPrimitive("{}"))
                        },
                    )
                }
                for (result in message.toolResults) {
                    val projectedText = if (result.name != null && result.name.startsWith("memory_")) {
                        "[Memory result omitted]"
                    } else {
                        val (truncated, didTruncate) = truncateUtf8Bytes(result.text, TOOL_RESULT_BUDGET_BYTES)
                        if (didTruncate) "$truncated…" else truncated
                    }
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("tool_result"))
                            put("call_id", JsonPrimitive(result.callId))
                            if (result.name != null) put("name", JsonPrimitive(result.name))
                            put("is_error", JsonPrimitive(result.isError))
                            put(
                                "content",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("type", JsonPrimitive("text"))
                                            put("text", JsonPrimitive(projectedText))
                                        },
                                    )
                                },
                            )
                        },
                    )
                }
            }
            val raw = buildJsonObject {
                put("message_id", JsonPrimitive(message.messageId))
                put("role", JsonPrimitive(message.role.wireName))
                put("items", items)
            }
            return MemoryPrivacy.redactMemoryJson(raw).jsonObject
        }

        fun encodeRecord(record: ToRecord): String {
            require(record.sequence > 0L) { "Record journal sequence cannot be zero" }
            validateRecord(record)
            val obj = buildJsonObject {
                put("sequence", JsonPrimitive(record.sequence.toString()))
                put("session_id", JsonPrimitive(record.sessionId))
                put("agent_id", JsonPrimitive(record.agentId))
                put(
                    "input",
                    buildJsonArray {
                        for (msg in record.messages) {
                            add(encodeMessage(msg))
                        }
                    },
                )
                put("workspace", JsonPrimitive(record.workspace))
                put("project_id", JsonPrimitive(record.projectId))
                put("created_at", JsonPrimitive(record.createdAt))
                put("agent_only", JsonPrimitive(record.agentOnly))
            }
            return obj.toString()
        }

        fun decodeRecord(bytes: ByteArray): ToRecord {
            val line = String(bytes, StandardCharsets.UTF_8).trim()
            val obj = json.parseToJsonElement(line).jsonObject
            val sequence = obj["sequence"]?.jsonPrimitive?.let {
                it.contentOrNull?.toLongOrNull() ?: it.longOrNull
            } ?: throw IllegalArgumentException("Invalid record journal sequence")
            require(sequence > 0L) { "Invalid record journal sequence" }
            val sessionId = obj["session_id"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Missing session_id")
            val agentId = obj["agent_id"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Missing agent_id")
            val inputArray = obj["input"]?.jsonArray
                ?: throw IllegalArgumentException("Missing input array")
            val messages = inputArray.map { decodeMessage(it.jsonObject) }
            val workspace = obj["workspace"]?.jsonPrimitive?.contentOrNull ?: ""
            val projectId = obj["project_id"]?.jsonPrimitive?.contentOrNull ?: ""
            val createdAt = obj["created_at"]?.jsonPrimitive?.longOrNull ?: 0L
            val agentOnly = obj["agent_only"]?.jsonPrimitive?.booleanOrNull
                ?: containsMemoryLookup(messages)
            val record = ToRecord(
                sequence = sequence,
                sessionId = sessionId,
                agentId = agentId,
                messages = messages,
                workspace = workspace,
                projectId = projectId,
                createdAt = createdAt,
                agentOnly = agentOnly,
            )
            validateRecord(record)
            return record
        }

        private fun encodeMessage(msg: DreamMessageItem): JsonObject = buildJsonObject {
            put("message_id", JsonPrimitive(msg.messageId))
            put("role", JsonPrimitive(msg.role.wireName))
            put("text", JsonPrimitive(msg.text))
            if (msg.refusal != null) put("refusal", JsonPrimitive(msg.refusal))
            if (msg.toolCalls.isNotEmpty()) {
                put(
                    "tool_calls",
                    buildJsonArray {
                        for (call in msg.toolCalls) {
                            add(
                                buildJsonObject {
                                    put("id", JsonPrimitive(call.id))
                                    put("name", JsonPrimitive(call.name))
                                },
                            )
                        }
                    },
                )
            }
            if (msg.toolResults.isNotEmpty()) {
                put(
                    "tool_results",
                    buildJsonArray {
                        for (result in msg.toolResults) {
                            add(
                                buildJsonObject {
                                    put("call_id", JsonPrimitive(result.callId))
                                    if (result.name != null) put("name", JsonPrimitive(result.name))
                                    put("text", JsonPrimitive(result.text))
                                    put("is_error", JsonPrimitive(result.isError))
                                },
                            )
                        }
                    },
                )
            }
        }

        private fun decodeMessage(obj: JsonObject): DreamMessageItem {
            val messageId = obj["message_id"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Missing message_id")
            val roleStr = obj["role"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("Missing role")
            val role = DreamMessageRole.fromWireName(roleStr)
                ?: throw IllegalArgumentException("Unknown role: $roleStr")
            val text = obj["text"]?.jsonPrimitive?.contentOrNull ?: ""
            val refusal = obj["refusal"]?.jsonPrimitive?.contentOrNull
            val toolCalls = (obj["tool_calls"] as? JsonArray)?.map { el ->
                val callObj = el.jsonObject
                DreamToolCall(
                    id = callObj["id"]?.jsonPrimitive?.contentOrNull ?: "",
                    name = callObj["name"]?.jsonPrimitive?.contentOrNull ?: "",
                )
            }.orEmpty()
            val toolResults = (obj["tool_results"] as? JsonArray)?.map { el ->
                val resObj = el.jsonObject
                DreamToolResult(
                    callId = resObj["call_id"]?.jsonPrimitive?.contentOrNull ?: "",
                    name = resObj["name"]?.jsonPrimitive?.contentOrNull,
                    text = resObj["text"]?.jsonPrimitive?.contentOrNull ?: "",
                    isError = resObj["is_error"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }.orEmpty()
            return DreamMessageItem(
                messageId = messageId,
                role = role,
                text = text,
                refusal = refusal,
                toolCalls = toolCalls,
                toolResults = toolResults,
            )
        }
    }
}

internal object JournalIo {
    fun writeAtomic(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IllegalStateException("Missing parent directory for ${target.path}")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Unable to create directory: ${parent.absolutePath}")
        }
        val tmp = File(parent, ".${target.name}.tmp.${System.nanoTime()}")
        try {
            Files.newByteChannel(
                tmp.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) {
                    channel.write(buf)
                }
                if (channel is java.nio.channels.FileChannel) {
                    channel.force(true)
                }
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun appendLine(file: File, lineBytes: ByteArray) {
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Unable to create directory: ${parent.absolutePath}")
        }
        RandomAccessFile(file, "rw").use { raf ->
            val offset = raf.length()
            if (offset > 0L) {
                raf.seek(offset - 1L)
                if (raf.read() != '\n'.code) {
                    throw IllegalStateException("Incomplete journal tail: ${file.absolutePath}")
                }
            }
            val fullLine = ByteArray(lineBytes.size + 1)
            System.arraycopy(lineBytes, 0, fullLine, 0, lineBytes.size)
            fullLine[lineBytes.size] = '\n'.code.toByte()
            try {
                raf.seek(offset)
                raf.write(fullLine)
                raf.fd.sync()
            } catch (e: Exception) {
                if (raf.length() != offset) {
                    runCatching { raf.setLength(offset) }
                }
                throw e
            }
        }
    }

    fun scanBackwards(file: File, repairTail: Boolean, visitLine: (ByteArray) -> Boolean) {
        if (!file.exists()) return
        val mode = if (repairTail) "rw" else "r"
        RandomAccessFile(file, mode).use { raf ->
            val fileSize = raf.length()
            if (fileSize == 0L) return
            var end = -1L

            fun visit(start: Long): Boolean {
                if (end < 0L) {
                    if (start != fileSize) {
                        if (!repairTail) {
                            throw IllegalStateException("Incomplete journal: ${file.absolutePath}")
                        }
                        raf.setLength(start)
                    }
                } else {
                    val len = (end - start).toInt()
                    if (len > 0) {
                        val buf = ByteArray(len)
                        raf.seek(start)
                        raf.readFully(buf)
                        if (!visitLine(buf)) return false
                    }
                }
                end = start
                return true
            }

            var more = true
            var offset = fileSize
            val blockBuf = ByteArray(64 * 1024)
            while (offset > 0L && more) {
                val size = minOf(offset, blockBuf.size.toLong()).toInt()
                offset -= size
                raf.seek(offset)
                raf.readFully(blockBuf, 0, size)
                for (i in size downTo 1) {
                    if (blockBuf[i - 1] == '\n'.code.toByte()) {
                        if (!visit(offset + i)) {
                            more = false
                            break
                        }
                    }
                }
            }
            if (more) {
                visit(0L)
            }
        }
    }

    fun <T> recover(
        file: File,
        consumed: Long,
        decode: (ByteArray) -> T,
        repairTail: Boolean = true,
        sequenceOf: (T) -> Long,
    ): List<T> {
        val items = mutableListOf<T>()
        scanBackwards(file, repairTail) { bytes ->
            val item = decode(bytes)
            val seq = sequenceOf(item)
            if (items.isNotEmpty() && seq >= sequenceOf(items.last())) {
                throw IllegalStateException("Journal sequence is not strictly increasing")
            }
            if (seq <= consumed) {
                false
            } else {
                items.add(item)
                true
            }
        }
        items.reverse()
        return items
    }
}
