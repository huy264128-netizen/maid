package top.aaa000111.maid.agent.loop.persistence

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.ChatSessionJsonCodec

class ChatSessionSnapshotAdapterTest {
    @Test
    fun existingChatCodecRecoversOldAttachmentIdsWithoutCopyingUrisOrPermissions() {
        val raw = """
            {"version":2,"id":"old","createdAtMillis":1,"updatedAtMillis":2,
             "items":[
                {"id":"u","type":"user","content":"旧问题","fileUris":["content://fixture/old.txt"]},
                {"id":"a","type":"assistant","markdown":"旧回复"},
                {"id":"p","type":"permission_request","toolsetId":"private-card","isGranted":true,"isCompleted":true},
                {"id":"t","type":"tool_status","detail":"private-detail","isCompleted":false}
             ]}
        """.trimIndent()
        val chat = requireNotNull(ChatSessionJsonCodec.decodeSession(raw))
        val snapshot = requireNotNull(chat.restoreAgentSnapshot("old"))
        assertEquals(listOf("旧问题", "旧回复"), snapshot.messages.map { it.text })
        assertEquals(listOf(chat.attachments.single().id), snapshot.messages.first().attachmentIds)
        assertEquals(snapshot.messages.first().attachmentIds, snapshot.attachmentIds)
        assertTrue(snapshot.tasks.isEmpty())
        assertNull(snapshot.model)
        assertEquals(SnapshotRunStatus.INTERRUPTED, snapshot.status)
        assertNull(chat.restoreAgentSnapshot("other"))
        val encoded = AgentSnapshotCodec.encode(chat.id, snapshot).toString()
        assertFalse(encoded.contains("content://"))
        assertFalse(encoded.contains("private-"))
        assertFalse(encoded.contains("isGranted"))
        assertEquals(4, chat.items.size)
    }

    @Test
    fun oldUnfinishedCardsDoNotMarkALaterCompletedTurnAsInterrupted() {
        val chat = requireNotNull(
            ChatSessionJsonCodec.decodeSession(
                """{"id":"old","items":[
                    {"id":"p","type":"permission_request","isCompleted":false},
                    {"id":"t","type":"tool_status","isCompleted":false},
                    {"id":"u","type":"user","content":"后续问题"},
                    {"id":"a","type":"assistant","markdown":"已完成"}
                ]}""",
            ),
        )
        val pending = chat.copy(items = chat.items.take(1)).restoreAgentSnapshot(chat.id)
        assertEquals(SnapshotRunStatus.INTERRUPTED, pending?.status)
        val completed = requireNotNull(chat.restoreAgentSnapshot(chat.id))
        assertEquals(SnapshotRunStatus.IDLE, completed.status)
        assertEquals(listOf("u", "a"), completed.messages.map { it.id })
    }

    @Test
    fun takingACopyOfAnActiveChatDoesNotStopItsToolOrCommitAPreview() {
        val live = ChatSession(id = "local")
        live.appendUserItem("合成输入")
        val statusId = live.beginToolCall("fixture", "展示标题", "展示信息")
        live.appendAssistantItem("仅预览", isStreaming = true)
        val frozen = requireNotNull(live.toPersistedSnapshot().restoreAgentSnapshot(live.id))
        assertEquals(SnapshotRunStatus.INTERRUPTED, frozen.status)
        assertEquals(listOf("合成输入"), frozen.messages.map { it.text })
        assertEquals(listOf("fixture"), live.snapshot().activeToolCalls)
        live.endToolCall(statusId, "fixture", "结束")
        assertTrue(live.snapshot().activeToolCalls.isEmpty())
        assertEquals(SnapshotRunStatus.INTERRUPTED, frozen.status)
    }

    @Test
    fun optionalFieldCanBeDecodedAlongsideTheOriginalChatWithoutMixingSessions() {
        val snapshot = sessionFixture()
        val original = ChatSession(id = snapshot.sessionId).apply { appendUserItem("原会话") }
        val raw = ChatSessionJsonCodec.encodeSession(original.toPersistedSnapshot())
        val field = AgentSnapshotCodec.encode(original.id, snapshot)
        val combined = JsonObject(Json.parseToJsonElement(raw).jsonObject + ("agentSnapshot" to field))
        val chat = requireNotNull(ChatSessionJsonCodec.decodeSession(combined.toString()))
        assertEquals(original.items, chat.items)
        assertEquals(snapshot, chat.restoreAgentSnapshot(original.id, combined["agentSnapshot"]))
        assertNull(chat.restoreAgentSnapshot(original.id, JsonPrimitive("bad")))
        val foreign = AgentSnapshotCodec.encode("foreign", sessionFixture("foreign"))
        assertNull(chat.restoreAgentSnapshot(original.id, foreign))
        assertEquals(original.items, chat.items)
    }
}
