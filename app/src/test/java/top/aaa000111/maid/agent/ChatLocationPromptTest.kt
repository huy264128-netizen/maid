package top.aaa000111.maid.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLocationPromptTest {
    @Test
    fun locationIsAppendedWithoutReplacingBasePromptOrPersona() {
        val prompt = ChatAgent.buildEffectiveSystemPrompt(
            baseSystemPrompt = "BASE_SYSTEM",
            personaText = "PERSONA_TEXT",
            locationContext = "定位状态：未授权定位，实际位置未知",
        )
        assertTrue(prompt.contains("BASE_SYSTEM"))
        assertTrue(prompt.contains("PERSONA_TEXT"))
        assertTrue(prompt.contains("[当前设备位置上下文]"))
        assertTrue(prompt.contains("实际位置未知"))
    }

    @Test
    fun emptyLocationDoesNotAddAnEmptyContextSection() {
        val prompt = ChatAgent.buildEffectiveSystemPrompt(
            baseSystemPrompt = "BASE_SYSTEM",
            personaText = "",
        )
        assertFalse(prompt.contains("[当前设备位置上下文]"))
    }
}
