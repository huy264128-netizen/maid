package top.aaa000111.maid.agent.loop

import ai.koog.prompt.message.Attachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.aaa000111.maid.agent.loop.context.ChatAttachmentRefs
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.UserInput
import top.aaa000111.maid.prompt.PromptResources

internal object ConversationPrompt {
    fun system(custom: String?, persona: String, memoryEnabled: Boolean): String = buildList {
        custom?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        add(PromptResources.read("chat/conversation.md"))
        add(PromptResources.read(if (memoryEnabled) "chat/memory_enabled.md" else "chat/memory_disabled.md"))
        if (persona.isNotBlank()) add(PromptResources.read("chat/persona_intro.md") + "\n" + persona.trim())
    }.joinToString("\n\n")

    /** Only this input's registered references. Never add the whole URI pool or read a file as text. */
    suspend fun payload(
        session: ChatSession,
        input: UserInput,
        resolveImage: (suspend (String) -> Attachment.Image?)?,
    ): Pair<String, List<Attachment.Image>> {
        if (input.normalizedImageUris.isEmpty() && input.normalizedFileUris.isEmpty()) {
            return input.normalizedText to emptyList()
        }
        val refs = ChatAttachmentRefs.resolve(session.snapshot(), input)
        val images = linkedMapOf<String, Attachment.Image>()
        if (resolveImage != null) {
            for (image in refs.images) {
                currentCoroutineContext().ensureActive()
                val uri = session.accessAttachmentUri(image.uri)
                val attachment = try {
                    resolveImage(uri)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (attachment != null) images[image.id] = attachment
            }
        }
        val metadata = buildJsonArray {
            for (file in refs.files + refs.images) {
                add(buildJsonObject {
                    put("id", file.id)
                    put("name", file.normalizedFileName)
                    if (file.description.isNotBlank()) put("description", file.description)
                    put("imageIncluded", file.id in images)
                })
            }
        }
        val text = listOf(
            input.normalizedText, PromptResources.read("chat/conversation_attachments.md"), metadata.toString(),
        ).filter { it.isNotEmpty() }.joinToString("\n\n")
        return text to images.values.toList()
    }
}
