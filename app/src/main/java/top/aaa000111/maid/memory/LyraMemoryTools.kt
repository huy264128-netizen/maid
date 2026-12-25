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
import java.util.UUID

/**
 * Self-contained memory tool descriptor & handler abstraction so Wave 2 can wire
 * all memory tools directly into `AgentLoop` without coupling memory internals to Koog.
 */
data class MemoryToolResult(
    val text: String,
    val isError: Boolean = false,
)

data class MemoryToolSpec(
    val name: String,
    val description: String,
    val parametersSchemaJson: String,
    val isWriteTool: Boolean = false,
    val execute: suspend (argumentsJson: String) -> MemoryToolResult,
)

/**
 * Port of LyraLab `Desktop/src/tool/memoryTools.{hpp,cpp}` and `Desktop/src/tool/dreamTools.hpp`.
 * All JSON tool outputs pass through [MemoryPrivacy.redactMemoryJson].
 */
object LyraMemoryTools {
    private val json = Json { ignoreUnknownKeys = true }
    private const val MAX_PREVIEW_CHARS = 160

    const val TOOL_MEMORY_SEARCH = "memory_search"
    const val TOOL_MEMORY_READ = "memory_read"
    const val TOOL_MEMORY_REMEMBER = "memory_remember"
    const val TOOL_MEMORY_FORGET = "memory_forget"

    const val TOOL_MEMORY_LIST = "memory_list"
    const val TOOL_MEMORY_CREATE = "memory_create"
    const val TOOL_MEMORY_UPDATE = "memory_update"
    const val TOOL_MEMORY_DELETE = "memory_delete"
    const val TOOL_INBOX_LIST = "inbox_list"
    const val TOOL_RECORD_LIST = "record_list"
    const val TOOL_RECORD_READ = "record_read"

    private const val SEARCH_SCHEMA =
        """{"type":"object","properties":{"scope":{"type":"string","enum":["global","project","workspace","agent"]},"scope_id":{"type":"string"},"query":{"type":"string","description":"Space-separated keywords to match"},"kind":{"type":"string","enum":["preference","fact","experience","procedure","decision","relationship"]},"tags":{"type":"array","items":{"type":"string"}},"limit":{"type":"integer","minimum":1,"maximum":50,"default":10},"include_inbox":{"type":"boolean","default":true}},"additionalProperties":false}"""

    private const val READ_SCHEMA =
        """{"type":"object","properties":{"id":{"type":"string","description":"Page ID (pages/<id>), pending note ID (notes/<seq>), or @core"}},"required":["id"],"additionalProperties":false}"""

    private const val REMEMBER_SCHEMA =
        """{"type":"object","properties":{"scope":{"type":"string","enum":["global","project","workspace","agent"]},"title":{"type":"string","description":"Short descriptive title"},"content":{"type":"string","description":"UTF-8 Markdown note content"},"kind":{"type":"string","enum":["preference","fact","experience","procedure","decision","relationship"],"default":"fact"},"tags":{"type":"array","items":{"type":"string"}}},"required":["title","content"],"additionalProperties":false}"""

    private const val FORGET_SCHEMA =
        """{"type":"object","properties":{"id":{"type":"string","description":"Page ID (pages/<id>) or pending note ID (notes/<seq>)"}},"required":["id"],"additionalProperties":false}"""

    private const val PAGINATION_SCHEMA =
        """{"type":"object","properties":{"offset":{"type":"integer","minimum":0},"limit":{"type":"integer","minimum":1,"maximum":50}},"required":[],"additionalProperties":false}"""

    private const val CREATE_SCHEMA =
        """{"type":"object","properties":{"scope":{"type":"string","enum":["global","project","workspace","agent"]},"title":{"type":"string"},"content":{"type":"string"},"kind":{"type":"string","enum":["preference","fact","experience","procedure","decision","relationship"]},"source":{"type":"integer","minimum":0}},"required":["title","content","source"],"additionalProperties":false}"""

    private const val UPDATE_SCHEMA =
        """{"type":"object","properties":{"id":{"type":"string"},"title":{"type":"string"},"content":{"type":"string"},"pinned":{"type":"boolean"},"source":{"type":"integer","minimum":0}},"required":["id"],"additionalProperties":false}"""

    private const val DELETE_SCHEMA =
        """{"type":"object","properties":{"id":{"type":"string"},"merge_into":{"type":"string"}},"required":["id"],"additionalProperties":false}"""

    private const val RECORD_READ_SCHEMA =
        """{"type":"object","properties":{"index":{"type":"integer","minimum":0},"offset":{"type":"integer","minimum":0},"limit":{"type":"integer","minimum":1,"maximum":50}},"required":["index"],"additionalProperties":false}"""

    /**
     * Builds the foreground chat tools (`memory_search`, `memory_read`, and when `!readOnly`:
     * `memory_remember`, `memory_forget`). Subagents should pass `readOnly = true` (or omit
     * memory tools altogether) so the main chat agent remains the sole memory writer.
     */
    fun createMainMemoryTools(
        store: LyraMemoryStore,
        access: MemoryAccess,
        sessionId: String,
        tracker: MemorySessionTracker,
        messageIdProvider: () -> String = { UUID.randomUUID().toString() },
        readOnly: Boolean = false,
        onNoteRecorded: ((MemoryNote) -> Unit)? = null,
        onMemoryForgotten: ((String) -> Unit)? = null,
    ): List<MemoryToolSpec> = buildList {
        add(
            MemoryToolSpec(
                name = TOOL_MEMORY_SEARCH,
                description = "Search long-term memories and pending notes by text, kind, or tags.",
                parametersSchemaJson = SEARCH_SCHEMA,
                isWriteTool = false,
            ) { argsJson ->
                executeSearch(
                    argsJson = argsJson,
                    workspace = null,
                    store = store,
                    access = access,
                    tracker = tracker,
                )
            },
        )
        add(
            MemoryToolSpec(
                name = TOOL_MEMORY_READ,
                description = "Read the full Markdown content, metadata, and evidence of a memory entry (pages/<id>), pending note (notes/<seq>), or core Markdown (@core).",
                parametersSchemaJson = READ_SCHEMA,
                isWriteTool = false,
            ) { argsJson ->
                executeRead(
                    argsJson = argsJson,
                    workspace = null,
                    store = store,
                    access = access,
                    tracker = tracker,
                )
            },
        )
        if (!readOnly) {
            add(
                MemoryToolSpec(
                    name = TOOL_MEMORY_REMEMBER,
                    description = "Record a new pending memory note into the append-only inbox for immediate recall and later background consolidation. Choose the scope for this note. Use agent for private details, project or workspace for local facts and global only for user-wide preferences. The host supplies the scope owner.",
                    parametersSchemaJson = REMEMBER_SCHEMA,
                    isWriteTool = true,
                ) { argsJson ->
                    executeRemember(
                        argsJson = argsJson,
                        store = store,
                        access = access,
                        sessionId = sessionId,
                        messageIdProvider = messageIdProvider,
                        tracker = tracker,
                        onNoteRecorded = onNoteRecorded,
                    )
                },
            )
            add(
                MemoryToolSpec(
                    name = TOOL_MEMORY_FORGET,
                    description = "Immediately hide and mute a memory entry or pending note (notes/<seq>) so it is excluded from recall and future consolidation.",
                    parametersSchemaJson = FORGET_SCHEMA,
                    isWriteTool = true,
                ) { argsJson ->
                    executeForget(
                        argsJson = argsJson,
                        store = store,
                        access = access,
                        onMemoryForgotten = onMemoryForgotten,
                    )
                },
            )
        }
    }

    /**
     * Builds the 9 Dreaming worker tools (`memory_search`, `memory_read`, `memory_list`,
     * `memory_create`, `memory_update`, `memory_delete`, `inbox_list`, `record_list`, `record_read`)
     * operating strictly on the isolated [workspace] draft.
     */
    fun createDreamMemoryTools(workspace: DreamWorkspace): List<MemoryToolSpec> = listOf(
        MemoryToolSpec(
            name = TOOL_MEMORY_SEARCH,
            description = "Search draft Wiki pages and pending notes in the current consolidation batch.",
            parametersSchemaJson = SEARCH_SCHEMA,
            isWriteTool = false,
        ) { argsJson ->
            executeSearch(argsJson = argsJson, workspace = workspace, store = null, access = null, tracker = null)
        },
        MemoryToolSpec(
            name = TOOL_MEMORY_READ,
            description = "Read a draft Wiki page (pages/<id>), batch note (notes/<seq>), or @core.",
            parametersSchemaJson = READ_SCHEMA,
            isWriteTool = false,
        ) { argsJson ->
            executeRead(argsJson = argsJson, workspace = workspace, store = null, access = null, tracker = null)
        },
        MemoryToolSpec(
            name = TOOL_MEMORY_LIST,
            description = "List draft Wiki pages with IDs and titles.",
            parametersSchemaJson = PAGINATION_SCHEMA,
            isWriteTool = false,
        ) { argsJson ->
            withDraft(argsJson) { args ->
                val entries = workspace.snapshot().entries
                listPage(args, entries.size) { i ->
                    val e = entries[i]
                    buildJsonObject {
                        put("id", JsonPrimitive(MemoryIds.formatPageId(e.id)))
                        put("title", JsonPrimitive(e.title))
                        put("scope", JsonPrimitive(e.scope.wireName))
                        put("scope_id", JsonPrimitive(e.scopeId))
                    }
                }
            }
        },
        MemoryToolSpec(
            name = TOOL_MEMORY_CREATE,
            description = "Create a Markdown page. Cite the current page source index. Use [[pages/id]] links. Keep the source scope or choose agent for private record details.",
            parametersSchemaJson = CREATE_SCHEMA,
            isWriteTool = true,
        ) { argsJson ->
            withDraft(argsJson) { args ->
                val kind = if ("kind" in args) {
                    val kindName = requiredString(args, "kind")
                    MemoryKind.fromWireName(kindName) ?: throw IllegalArgumentException("Invalid kind: $kindName")
                } else {
                    MemoryKind.EXPERIENCE
                }
                val scope = if ("scope" in args) {
                    val scopeName = requiredString(args, "scope")
                    MemoryScope.fromWireName(scopeName)
                        ?: throw IllegalArgumentException("Invalid memory scope: $scopeName")
                } else {
                    null
                }
                val title = requiredString(args, "title")
                val content = requiredString(args, "content")
                val source = requiredNonNegInt(args, "source")
                val id = if (scope != null) {
                    workspace.createScoped(title, content, kind, source, scope)
                } else {
                    workspace.create(title, content, kind, source)
                }
                buildJsonObject { put("id", JsonPrimitive(MemoryIds.formatPageId(id))) }
            }
        },
        MemoryToolSpec(
            name = TOOL_MEMORY_UPDATE,
            description = "Edit a draft page by ID. Cite source to add evidence. For @core supply only id and content. The navigation index is generated separately.",
            parametersSchemaJson = UPDATE_SCHEMA,
            isWriteTool = true,
        ) { argsJson ->
            withDraft(argsJson) { args ->
                val rawId = requiredString(args, "id")
                val title = if ("title" in args) requiredString(args, "title") else null
                val content = if ("content" in args) requiredString(args, "content") else null
                val source = if ("source" in args) requiredNonNegInt(args, "source") else null
                val pinned = if ("pinned" in args) {
                    args["pinned"]?.jsonPrimitive?.booleanOrNull
                        ?: throw IllegalArgumentException("Expected boolean pinned")
                } else {
                    null
                }
                val id = if (rawId == MemoryIds.CORE_ID) rawId else MemoryIds.pageKeyFromId(rawId)
                workspace.update(id, title, content, pinned, source)
                buildJsonObject {
                    put(
                        "updated",
                        JsonPrimitive(if (id == MemoryIds.CORE_ID) id else MemoryIds.formatPageId(id)),
                    )
                }
            }
        },
        MemoryToolSpec(
            name = TOOL_MEMORY_DELETE,
            description = "Remove a draft page. For a merge, first update the target body, then pass merge_into to transfer evidence and redirect links.",
            parametersSchemaJson = DELETE_SCHEMA,
            isWriteTool = true,
        ) { argsJson ->
            withDraft(argsJson) { args ->
                val id = MemoryIds.pageKeyFromId(requiredString(args, "id"))
                val target = if ("merge_into" in args) {
                    val rawTarget = requiredString(args, "merge_into")
                    require(rawTarget.isNotEmpty()) { "Empty merge target" }
                    MemoryIds.pageKeyFromId(rawTarget)
                } else {
                    ""
                }
                workspace.erase(id, target)
                buildJsonObject { put("removed", JsonPrimitive(MemoryIds.formatPageId(id))) }
            }
        },
        MemoryToolSpec(
            name = TOOL_INBOX_LIST,
            description = "List the current batch of pending notes and their staged Wiki page IDs.",
            parametersSchemaJson = PAGINATION_SCHEMA,
            isWriteTool = false,
        ) { argsJson ->
            withDraft(argsJson) { args ->
                val notes = workspace.input().pendingNotes
                val pageIds = workspace.notePages()
                listPage(args, notes.size) { i ->
                    buildJsonObject {
                        for ((k, v) in noteToJson(notes[i])) put(k, v)
                        put("page_id", JsonPrimitive(MemoryIds.formatPageId(pageIds[i])))
                    }
                }
            }
        },
        MemoryToolSpec(
            name = TOOL_RECORD_LIST,
            description = "List conversation records in this batch by zero-based index.",
            parametersSchemaJson = PAGINATION_SCHEMA,
            isWriteTool = false,
        ) { argsJson ->
            withDraft(argsJson) { args ->
                val batch = workspace.records()
                listPage(args, batch.size) { i ->
                    val rec = batch[i]
                    buildJsonObject {
                        put("index", JsonPrimitive(i))
                        put("sequence", JsonPrimitive(rec.sequence.toString()))
                        put("workspace", JsonPrimitive(rec.workspace))
                        put("messages", JsonPrimitive(rec.messages.size))
                    }
                }
            }
        },
        MemoryToolSpec(
            name = TOOL_RECORD_READ,
            description = "Read messages from a batch record by index. Offset and limit count messages.",
            parametersSchemaJson = RECORD_READ_SCHEMA,
            isWriteTool = false,
        ) { argsJson ->
            withDraft(argsJson) { args ->
                val index = requiredNonNegInt(args, "index")
                val batch = workspace.records()
                if (index >= batch.size) {
                    throw IndexOutOfBoundsException("Record index out of range: $index")
                }
                val messages = batch[index].messages
                listPage(args, messages.size) { i ->
                    RecordQueue.dreamMessage(messages[i])
                }
            }
        },
    )

    private fun executeSearch(
        argsJson: String,
        workspace: DreamWorkspace?,
        store: LyraMemoryStore?,
        access: MemoryAccess?,
        tracker: MemorySessionTracker?,
    ): MemoryToolResult = try {
        val args = parseObject(argsJson)
        val text = if ("query" in args) requiredString(args, "query") else ""
        val kind = if ("kind" in args) {
            val k = requiredString(args, "kind")
            MemoryKind.fromWireName(k) ?: return errorResult("Unknown memory kind: $k")
        } else {
            null
        }
        val scope = if ("scope" in args) {
            val s = requiredString(args, "scope")
            MemoryScope.fromWireName(s) ?: return errorResult("Unknown memory scope: $s")
        } else {
            null
        }
        val scopeId = if ("scope_id" in args) requiredString(args, "scope_id") else null
        val tags = parseTags(args)
        val limit = if ("limit" in args) {
            val prim = args["limit"]?.jsonPrimitive
            val dbl = prim?.doubleOrNull
            val intVal = prim?.intOrNull
            if (prim == null || prim.isString || dbl == null || intVal == null || dbl != intVal.toDouble() || intVal !in 1..50) {
                return errorResult("Field 'limit' must be an integer between 1 and 50")
            }
            intVal
        } else {
            10
        }
        val includeInbox = if ("include_inbox" in args) {
            val prim = args["include_inbox"]?.jsonPrimitive
            val b = prim?.booleanOrNull
            if (prim == null || prim.isString || b == null) {
                return errorResult("Field 'include_inbox' must be a boolean")
            }
            b
        } else {
            true
        }

        val query = MemoryQuery(
            text = text,
            kind = kind,
            scope = scope,
            scopeId = scopeId,
            tags = tags,
            limit = limit,
            includeInbox = includeInbox,
            access = if (workspace == null) access else null,
        )
        val found = workspace?.search(query) ?: store!!.search(query)

        val entriesArr = buildJsonArray {
            for (hit in found.entries) {
                if (workspace == null) {
                    tracker?.observeMemoryScope(hit.entry.scope, hit.entry.scopeId)
                }
                add(
                    buildJsonObject {
                        put("id", JsonPrimitive(MemoryIds.formatPageId(hit.entry.id)))
                        put("kind", JsonPrimitive(hit.entry.kind.wireName))
                        put("scope", JsonPrimitive(hit.entry.scope.wireName))
                        put("scope_id", JsonPrimitive(hit.entry.scopeId))
                        put("title", JsonPrimitive(hit.entry.title))
                        put("tags", tagsToJson(hit.entry.tags))
                        put("pinned", JsonPrimitive(hit.entry.pinned))
                        put("updated_at", JsonPrimitive(hit.entry.updatedAt))
                        put("preview", JsonPrimitive(previewText(hit.entry.content)))
                    },
                )
            }
        }
        val notesArr = buildJsonArray {
            for (hit in found.notes) {
                if (workspace == null) {
                    tracker?.observeMemoryScope(hit.note.scope, hit.note.scopeId)
                }
                add(
                    buildJsonObject {
                        put("note_id", JsonPrimitive(MemoryIds.formatNoteId(hit.note.seq)))
                        put("seq", JsonPrimitive(hit.note.seq.toString()))
                        put("kind", JsonPrimitive(hit.note.kind.wireName))
                        put("scope", JsonPrimitive(hit.note.scope.wireName))
                        put("scope_id", JsonPrimitive(hit.note.scopeId))
                        put("title", JsonPrimitive(hit.note.title))
                        put("tags", tagsToJson(hit.note.tags))
                        put("content", JsonPrimitive(hit.note.content))
                    },
                )
            }
        }
        jsonResult(
            buildJsonObject {
                put("revision", JsonPrimitive(found.revision.toString()))
                put("entries", entriesArr)
                put("pending_notes", notesArr)
            },
        )
    } catch (e: Exception) {
        errorResult(e.message ?: "Memory search failed")
    }

    private fun executeRead(
        argsJson: String,
        workspace: DreamWorkspace?,
        store: LyraMemoryStore?,
        access: MemoryAccess?,
        tracker: MemorySessionTracker?,
    ): MemoryToolResult = try {
        val args = parseObject(argsJson)
        val id = requiredString(args, "id")
        if (id.isEmpty()) return errorResult("Field 'id' is required and must be a non-empty string")

        if (id == MemoryIds.CORE_ID) {
            val content = workspace?.snapshot()?.coreMemory ?: store!!.readCoreMemory()
            return jsonResult(
                buildJsonObject {
                    put("id", JsonPrimitive(MemoryIds.CORE_ID))
                    put("content", JsonPrimitive(content))
                },
            )
        }

        val noteSeq = MemoryIds.parseNoteId(id)
        if (workspace != null) {
            if (noteSeq != null) {
                val note = workspace.input().pendingNotes.firstOrNull { it.seq == noteSeq }
                    ?: return errorResult("Unknown draft note: $id")
                return jsonResult(noteToJson(note))
            }
            val entry = workspace.snapshot().findEntry(id)
                ?: return errorResult("Unknown draft page: $id")
            return jsonResult(entryToJson(entry))
        }

        if (noteSeq != null) {
            val note = store!!.readNote(noteSeq)
            if (note == null || (access != null && !access.allows(note.scope, note.scopeId))) {
                return errorResult("Memory note not found: $id")
            }
            tracker?.observeMemoryScope(note.scope, note.scopeId)
            return jsonResult(noteToJson(note))
        }

        val entry = store!!.readEntry(id)
        if (entry == null || (access != null && !access.allows(entry.scope, entry.scopeId))) {
            return errorResult("Memory entry not found: $id")
        }
        tracker?.observeMemoryScope(entry.scope, entry.scopeId)
        jsonResult(entryToJson(entry))
    } catch (e: Exception) {
        errorResult(e.message ?: "Memory read failed")
    }

    private fun executeRemember(
        argsJson: String,
        store: LyraMemoryStore,
        access: MemoryAccess,
        sessionId: String,
        messageIdProvider: () -> String,
        tracker: MemorySessionTracker,
        onNoteRecorded: ((MemoryNote) -> Unit)?,
    ): MemoryToolResult = try {
        val args = parseObject(argsJson)
        val title = requiredString(args, "title").trim()
        val content = requiredString(args, "content")
        if (title.isEmpty()) return errorResult("Field 'title' is required and must be a non-empty string")
        if (content.trim().isEmpty()) return errorResult("Field 'content' is required and must be a non-empty string")

        val kind = if ("kind" in args) {
            val k = requiredString(args, "kind")
            MemoryKind.fromWireName(k) ?: return errorResult("Unknown memory kind: $k")
        } else {
            MemoryKind.FACT
        }
        val scope = if ("scope" in args) {
            val s = requiredString(args, "scope")
            MemoryScope.fromWireName(s) ?: return errorResult("Unknown memory scope: $s")
        } else {
            tracker.defaultWriteScope()
        }
        val scopeId = access.owner(scope)
        MemoryPartition.validateScope(scope, scopeId)
        if ("scope_id" in args) {
            val provided = requiredString(args, "scope_id")
            if (provided != scopeId) {
                throw IllegalArgumentException("Scope owner does not match this run")
            }
        }
        val tags = parseTags(args)
        val evidence = MemoryEvidence(
            sessionId = sessionId,
            agentId = access.agentId.ifBlank { sessionId },
            messageId = messageIdProvider().ifBlank { UUID.randomUUID().toString() },
        )
        tracker.observeMemoryScope(scope, scopeId)
        val saved = store.appendNote(
            MemoryNote(
                kind = kind,
                scope = scope,
                scopeId = scopeId,
                title = title,
                content = content,
                tags = tags,
                evidence = evidence,
            ),
        )
        onNoteRecorded?.invoke(saved)
        jsonResult(
            buildJsonObject {
                put("status", JsonPrimitive("recorded"))
                put("scope", JsonPrimitive(saved.scope.wireName))
                put("note_id", JsonPrimitive(MemoryIds.formatNoteId(saved.seq)))
                put("seq", JsonPrimitive(saved.seq.toString()))
            },
        )
    } catch (e: Exception) {
        errorResult(e.message ?: "Memory remember failed")
    }

    private fun executeForget(
        argsJson: String,
        store: LyraMemoryStore,
        access: MemoryAccess,
        onMemoryForgotten: ((String) -> Unit)?,
    ): MemoryToolResult = try {
        val args = parseObject(argsJson)
        val id = requiredString(args, "id")
        if (id.isEmpty()) return errorResult("Field 'id' is required and must be a non-empty string")
        val seq = MemoryIds.parseNoteId(id)
        val canonical = if (seq != null) {
            MemoryIds.formatNoteId(seq)
        } else {
            MemoryIds.formatPageId(MemoryIds.pageKeyFromId(id))
        }
        val matched = store.forget(id, access)
        if (matched) onMemoryForgotten?.invoke(id)
        jsonResult(
            buildJsonObject {
                put("status", JsonPrimitive("forgotten"))
                put("id", JsonPrimitive(canonical))
                put("matched", JsonPrimitive(matched))
            },
        )
    } catch (e: Exception) {
        errorResult(e.message ?: "Memory forget failed")
    }

    private inline fun withDraft(argsJson: String, block: (JsonObject) -> JsonObject): MemoryToolResult = try {
        val args = parseObject(argsJson)
        jsonResult(block(args))
    } catch (e: Exception) {
        errorResult(e.message ?: "Dream tool failed")
    }

    private fun parseObject(argsJson: String): JsonObject {
        if (argsJson.isBlank()) return JsonObject(emptyMap())
        val el = json.parseToJsonElement(argsJson)
        return el as? JsonObject ?: throw IllegalArgumentException("Arguments must be a valid JSON object")
    }

    private fun requiredString(args: JsonObject, key: String): String {
        val prim = args[key]?.jsonPrimitive
        if (prim == null || !prim.isString) {
            throw IllegalArgumentException("Expected string field: $key")
        }
        return prim.content
    }

    private fun requiredNonNegInt(args: JsonObject, key: String): Int {
        val prim = args[key]?.jsonPrimitive
        val value = prim?.intOrNull
        if (prim == null || prim.isString || value == null || value < 0) {
            throw IllegalArgumentException("Expected nonnegative integer: $key")
        }
        return value
    }

    private fun parseTags(args: JsonObject): List<String> {
        val el = args["tags"] ?: return emptyList()
        val arr = el as? JsonArray ?: throw IllegalArgumentException("Field 'tags' must be an array of strings")
        return arr.map { item ->
            val prim = item as? JsonPrimitive
            if (prim == null || !prim.isString) {
                throw IllegalArgumentException("Field 'tags' must contain strings only")
            }
            prim.content
        }
    }

    private fun listPage(args: JsonObject, totalSize: Int, itemAt: (Int) -> JsonObject): JsonObject {
        val start = if ("offset" in args) requiredNonNegInt(args, "offset") else 0
        val limit = if ("limit" in args) requiredNonNegInt(args, "limit") else 20
        require(limit in 1..50) { "Expected limit between 1 and 50" }
        val items = buildJsonArray {
            var i = start
            while (i < totalSize && i - start < limit) {
                add(itemAt(i))
                i++
            }
        }
        return buildJsonObject {
            put("total", JsonPrimitive(totalSize))
            put("items", items)
        }
    }

    private fun tagsToJson(tags: List<String>): JsonArray = buildJsonArray {
        for (tag in tags) add(JsonPrimitive(tag))
    }

    private fun evidenceToJson(ev: MemoryEvidence): JsonObject = buildJsonObject {
        put("session_id", JsonPrimitive(ev.sessionId))
        put("agent_id", JsonPrimitive(ev.agentId))
        put("message_id", JsonPrimitive(ev.messageId))
    }

    private fun entryToJson(entry: MemoryEntry): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(MemoryIds.formatPageId(entry.id)))
        put("kind", JsonPrimitive(entry.kind.wireName))
        put("scope", JsonPrimitive(entry.scope.wireName))
        put("scope_id", JsonPrimitive(entry.scopeId))
        put("title", JsonPrimitive(entry.title))
        put("content", JsonPrimitive(entry.content))
        put("tags", tagsToJson(entry.tags))
        put("related", buildJsonArray { entry.related.forEach { add(JsonPrimitive(MemoryIds.formatPageId(it))) } })
        put("evidence", buildJsonArray { entry.evidence.forEach { add(evidenceToJson(it)) } })
        put("created_at", JsonPrimitive(entry.createdAt))
        put("updated_at", JsonPrimitive(entry.updatedAt))
        put("importance", JsonPrimitive(entry.importance))
        put("confidence", JsonPrimitive(entry.confidence))
        put("pinned", JsonPrimitive(entry.pinned))
    }

    private fun noteToJson(note: MemoryNote): JsonObject = buildJsonObject {
        put("note_id", JsonPrimitive(MemoryIds.formatNoteId(note.seq)))
        put("seq", JsonPrimitive(note.seq.toString()))
        put("kind", JsonPrimitive(note.kind.wireName))
        put("scope", JsonPrimitive(note.scope.wireName))
        put("scope_id", JsonPrimitive(note.scopeId))
        put("title", JsonPrimitive(note.title))
        put("content", JsonPrimitive(note.content))
        put("tags", tagsToJson(note.tags))
        put("evidence", evidenceToJson(note.evidence))
        put("created_at", JsonPrimitive(note.createdAt))
    }

    private fun previewText(content: String): String {
        val trimmed = content.trim()
        return if (trimmed.length > MAX_PREVIEW_CHARS) {
            trimmed.take(MAX_PREVIEW_CHARS) + "..."
        } else {
            trimmed
        }
    }

    private fun jsonResult(obj: JsonObject): MemoryToolResult = MemoryToolResult(
        text = MemoryPrivacy.redactMemoryJson(obj).toString(),
        isError = false,
    )

    private fun errorResult(message: String): MemoryToolResult = MemoryToolResult(
        text = message,
        isError = true,
    )
}
