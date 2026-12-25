package top.aaa000111.maid.agent.loop.guard

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolRequest
import top.aaa000111.maid.agent.loop.core.ToolResult
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class GuardedToolExecutorTest {
    private val input = AgentInput("session-a", "fixture")
    private val round = AgentRound(1, 1)
    private val model = ModelRequest(round, input)
    private val call = ToolCall("call-1", "chat_preview", """{"text":"hello"}""")
    private val request = ToolRequest(round, input.sessionId, call)
    private var executions = 0
    private val tool = ChatToolDeclaration(call.name, required = setOf("text")) {
        executions++
        it.getValue("text")
    }

    private fun guarded(approval: UserToolApproval) =
        GuardedToolExecutor(input.sessionId, approval).also { it.advertise(model, listOf(tool)) }

    private suspend fun Flow<ToolEvent>.result() = (last() as ToolEvent.Finished).result

    @Test
    fun explicitDecisionIsConsumedOnceWithTheExactArgumentsShown() = runBlocking {
        val required = mutableSetOf("text")
        val optional = mutableSetOf("format")
        lateinit var shown: ToolApprovalRequest
        val declaration = ChatToolDeclaration(call.name, required, optional) {
            assertSame(shown.arguments, it)
            executions++
            it.getValue("text")
        }
        val catalog = mutableListOf(declaration)
        val guard = GuardedToolExecutor(input.sessionId, approval = {
            shown = it
            ToolApprovalDecision(it.id, approved = true)
        })
        guard.advertise(model, catalog)
        catalog.clear()
        required.clear()
        optional.clear()
        val original = request.copy(call = call.copy(argumentsJson = """{"format":"plain","text":"A: \"B\""}"""))
        val events = guard.execute(original)
        assertEquals(
            listOf(ToolEvent.Yielding(round, call.callId), ToolEvent.Finished(round, ToolResult(call.callId, "A: \"B\""))),
            events.toList(),
        )
        assertEquals(mapOf("text" to "A: \"B\"", "format" to "plain"), shown.arguments)
        assertEquals(input.sessionId, shown.id.sessionId)
        assertEquals(round, shown.id.round)
        assertEquals(call.name, shown.id.toolName)
        assertEquals(call.callId, shown.id.callId)
        assertTrue(events.result().isError)
        assertTrue(guard.execute(request).result().isError)
        assertEquals(1, executions)
    }

    @Test
    fun missingCatalogMissingApprovalRefusalOrBrokenUiAllFailClosed() = runBlocking {
        val unbound = GuardedToolExecutor(input.sessionId, approval = { error("must not be asked") })
        assertTrue(unbound.execute(request).result().isError)
        val noUi = GuardedToolExecutor(input.sessionId)
        noUi.advertise(model, listOf(tool))
        assertTrue(noUi.execute(request).result().isError)
        assertTrue(guarded { null }.execute(request).result().isError)
        assertTrue(guarded { ToolApprovalDecision(it.id, false) }.execute(request).result().isError)
        val failure = guarded { error("private fixture") }.execute(request).result()
        assertEquals(ToolResult(call.callId, "Tool request denied", isError = true), failure)
        assertEquals(0, executions)
    }

    @Test
    fun adapterErrorDoesNotDisclosePrivateDetailOrRetryAnApprovedCall() = runBlocking {
        val broken = ChatToolDeclaration(call.name, required = setOf("text")) {
            executions++
            error("private fixture")
        }
        val guard = GuardedToolExecutor(input.sessionId, approval = { ToolApprovalDecision(it.id, true) })
        guard.advertise(model, listOf(broken))
        val failure = guard.execute(request).result()
        assertEquals(ToolResult(call.callId, "Tool execution failed", isError = true), failure)
        assertTrue(guard.execute(request).result().isError)
        assertEquals(1, executions)
    }

    @Test
    fun undeclaredLegacyOrMalformedRequestsNeverReachApproval() = runBlocking {
        var approvals = 0
        val guard = guarded { approvals++; ToolApprovalDecision(it.id, true) }
        val names = listOf(
            "", "wait", "yield", "monitor", "requestToolsetPermission", "executeDeviceTask",
            "planAndExecuteTask", "executeProotLinuxTask", "executeShell", "makeTask",
            "chat_missing", "chat_preview ", "CHAT_PREVIEW",
        )
        for ((index, name) in names.withIndex()) {
            val attempt = request.copy(call = call.copy(callId = "unknown-$index", name = name))
            assertTrue(guard.execute(attempt).result().isError)
        }
        for (id in listOf("", "\t", "line\nbreak", "a".repeat(257))) {
            assertTrue(guard.execute(request.copy(call = call.copy(callId = id))).result().isError)
        }
        for (wrongScope in listOf(
            request.copy(sessionId = "other"),
            request.copy(round = AgentRound(2, 1)),
            request.copy(round = AgentRound(1, 2)),
        )) assertTrue(guard.execute(wrongScope).result().isError)
        val invalid = listOf(
            "", "[]", "null", "{}", "{", """{"text":"x"} junk""", """{"text":"x",}""",
            """{"text":1}""", """{"text":true}""", """{"text":null}""", """{"text":{}}""",
            """{"text":["x"]}""", """{"text":"a","text":"b"}""", """{"text":"a","\u0074ext":"b"}""",
            """{"text":"x","approved":"true"}""", """{"text":"x","sessionId":"other"}""",
            "{\"text\":\"a\nb\"}", "{\"text\":\"a\u0000b\"}", """{"text":"\uD800"}""",
            """{"text":"x","name":"executeDeviceTask"}""", """{"text":"x"}""" + " ".repeat(16_384),
        )
        for ((index, raw) in invalid.withIndex()) {
            val attempt = request.copy(call = call.copy(callId = "invalid-$index", argumentsJson = raw))
            assertTrue("invalid case $index", guard.execute(attempt).result().isError)
        }
        assertEquals(0, approvals)
        assertEquals(0, executions)
    }

    @Test
    fun koogDescriptorDrivesValidationAndUnsupportedTypesCannotBeSilentlyCoerced() = runBlocking {
        val text = ToolParameterDescriptor("text", "Fixture text", ToolParameterType.String)
        val format = ToolParameterDescriptor("format", "Fixture format", ToolParameterType.String)
        val descriptor = ToolDescriptor(call.name, "Preview a fixture", listOf(text), listOf(format))
        val declaration = ChatToolDeclaration(descriptor) { it.getValue("text") }
        val guard = GuardedToolExecutor(input.sessionId, approval = { ToolApprovalDecision(it.id, true) })
        guard.advertise(model, listOf(declaration))
        assertEquals(ToolResult(call.callId, "hello"), guard.execute(request).result())
        val missing = call.copy(callId = "missing", argumentsJson = """{"format":"plain"}""")
        assertTrue(guard.execute(request.copy(call = missing)).result().isError)
        for (fields in listOf(listOf(text, text), listOf(format), listOf(text.copy(type = ToolParameterType.Integer)))) {
            assertThrows(IllegalArgumentException::class.java) {
                ChatToolDeclaration(descriptor.copy(requiredParameters = fields)) { "unreachable" }
            }
        }
    }

    @Test
    fun hostCannotRegisterLegacyOrDuplicateNames() {
        for (name in listOf("", "wait", "executeDeviceTask", "executeShell", "chat_foo.bar")) {
            assertThrows(IllegalArgumentException::class.java) { ChatToolDeclaration(name) { "fixture" } }
        }
        val guard = GuardedToolExecutor(input.sessionId)
        assertThrows(IllegalArgumentException::class.java) { guard.advertise(model, listOf(tool, tool)) }
        assertThrows(IllegalArgumentException::class.java) {
            guard.advertise(model.copy(input = input.copy(sessionId = "other")), listOf(tool))
        }
    }

    @Test
    fun aLateModelRequestCannotReplaceTheCurrentDeclarationOrResetClaims() = runBlocking {
        val guard = guarded { ToolApprovalDecision(it.id, true) }
        val next = AgentRound(1, 2)
        guard.advertise(model.copy(round = next), listOf(tool))
        assertThrows(IllegalArgumentException::class.java) { guard.advertise(model, listOf(tool)) }
        val current = request.copy(round = next)
        assertFalse(guard.execute(current).result().isError)
        assertThrows(IllegalArgumentException::class.java) {
            guard.advertise(model.copy(round = next), listOf(tool))
        }
        assertTrue(guard.execute(current).result().isError)
        assertEquals(1, executions)
    }

    @Test
    fun formattedJsonAndEscapedUnicodeAreDisplayedAndUsedWithoutReinterpretation() = runBlocking {
        val guard = guarded { ToolApprovalDecision(it.id, true) }
        val json = "{\n  \"text\": \"\\uD83C\\uDF31\\t\\n\"\n}"
        val result = guard.execute(request.copy(call = call.copy(argumentsJson = json))).result()
        assertEquals(ToolResult(call.callId, "🌱\t\n"), result)
    }

    @Test
    fun noPartOfTheApprovalIdentityCanBeSubstituted() = runBlocking {
        val changes = listOf<(ToolApprovalId) -> ToolApprovalId>(
            { it.copy(sessionId = "session-b") },
            { it.copy(round = AgentRound(2, 1)) },
            { it.copy(round = AgentRound(1, 2)) },
            { it.copy(callId = "wrong") },
            { it.copy(toolName = "chat_other") },
            { it.copy(requestId = UUID.randomUUID()) },
        )
        for (change in changes) {
            val guard = guarded { ToolApprovalDecision(change(it.id), true) }
            assertTrue(guard.execute(request).result().isError)
        }
        assertEquals(0, executions)
    }

    @Test
    fun timeoutAndEvenSynchronousLateApprovalAreDenied() = runBlocking {
        val clock = TestTimeSource()
        val guard = GuardedToolExecutor(
            input.sessionId,
            approval = { clock += 10.seconds; ToolApprovalDecision(it.id, true) },
            approvalTimeout = 10.seconds,
            timeSource = clock,
        )
        guard.advertise(model, listOf(tool))
        assertTrue(guard.execute(request).result().isError)
        val waiting = GuardedToolExecutor(input.sessionId, { awaitCancellation() }, 50.milliseconds)
        waiting.advertise(model, listOf(tool))
        assertTrue(withTimeout(5_000) { waiting.execute(request).result() }.isError)
        assertEquals(0, executions)
    }

    @Test
    fun concurrentCollectionAndCancellationNeverLeaveAnUnusedGrant() = runBlocking {
        withTimeout(5_000) {
            val shown = CompletableDeferred<ToolApprovalId>()
            val late = CompletableDeferred<ToolApprovalDecision>()
            val guard = guarded { shown.complete(it.id); late.await() }
            val waiting = async { guard.execute(request).result() }
            val first = shown.await()
            assertTrue(guard.execute(request).result().isError)
            waiting.cancelAndJoin()
            late.complete(ToolApprovalDecision(first, true))
            assertTrue(guard.execute(request).result().isError)
            val next = AgentRound(2, 1)
            guard.advertise(model.copy(round = next), listOf(tool))
            guard.revoke(round)
            assertTrue(guard.execute(request.copy(round = next)).result().isError)
            assertEquals(0, executions)
        }
    }

    @Test
    fun startingANewRunCancelsTheOldPromptEvenWhenItsUiReturnsApprovalOnCancellation() = runBlocking {
        withTimeout(5_000) {
            val shown = CompletableDeferred<Unit>()
            val guard = guarded {
                if (it.id.round == round) {
                    shown.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        // 旧 UI 在撤销时也返回一次决定，不能唤醒新运行。
                    }
                }
                ToolApprovalDecision(it.id, true)
            }
            val old = async { guard.execute(request).result() }
            shown.await()
            val next = AgentRound(2, 1)
            guard.advertise(model.copy(round = next), listOf(tool))
            old.join()
            assertTrue(old.isCancelled)
            assertEquals(0, executions)
            guard.revoke(round)
            assertEquals(ToolResult(call.callId, "hello"), guard.execute(request.copy(round = next)).result())
            assertEquals(1, executions)
        }
    }

    @Test
    fun revokingARoundCancelsPendingUiAndInvalidatesUncollectedFlows() = runBlocking {
        withTimeout(5_000) {
            val shown = CompletableDeferred<ToolApprovalId>()
            val guard = guarded { shown.complete(it.id); awaitCancellation() }
            val cold = guard.execute(request.copy(call = call.copy(callId = "queued")))
            val waiting = async { guard.execute(request).result() }
            val first = shown.await()
            guard.revoke(round)
            waiting.join()
            assertTrue(waiting.isCancelled)
            assertThrows(IllegalArgumentException::class.java) { guard.advertise(model, listOf(tool)) }
            guard.advertise(model.copy(round = AgentRound(2, 1)), listOf(tool))
            assertTrue(cold.result().isError)
            val replay = guarded {
                assertNotEquals(first.requestId, it.id.requestId)
                ToolApprovalDecision(first, true)
            }
            assertTrue(replay.execute(request).result().isError)
            assertEquals(0, executions)
        }
    }
}
