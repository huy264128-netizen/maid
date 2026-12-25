package top.aaa000111.maid.agent.loop.context

import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.SessionAttachment
import top.aaa000111.maid.chat.UserInput

/** 一次输入在当前会话中的引用。未注册或类型不符的引用不代用其他附件，不触发 URI 读取。 */
internal class ChatAttachmentRefs private constructor(
    val files: List<SessionAttachment>,
    val images: List<SessionAttachment>,
    val missingFiles: List<String>,
    val missingImages: List<String>,
) {
    companion object {
        /** 每次从传入的快照重新解析，避免复用其他会话内的同名 ID 或已删除的附件。 */
        fun resolve(session: ChatSession.Snapshot, input: UserInput): ChatAttachmentRefs {
            val byId = mutableMapOf<String, SessionAttachment>()
            val byUri = mutableMapOf<String, SessionAttachment>()
            for (attachment in session.attachments) {
                if (attachment.normalizedId.isEmpty() || attachment.normalizedUri.isEmpty()) continue
                byId.putIfAbsent(attachment.normalizedId, attachment)
                byUri.putIfAbsent(attachment.normalizedUri, attachment)
                byUri.putIfAbsent(attachment.normalizedOriginalUri, attachment)
            }

            fun select(refs: List<String>, image: Boolean, missing: MutableList<String>): List<SessionAttachment> {
                val selected = linkedMapOf<String, SessionAttachment>()
                for (ref in refs) {
                    val match = byId[ref] ?: byUri[ref]
                    if (match == null || match.isImage != image) {
                        missing += ref
                    } else {
                        selected.putIfAbsent(match.normalizedId, match)
                    }
                }
                return selected.values.toList()
            }

            val missingFiles = mutableListOf<String>()
            val missingImages = mutableListOf<String>()
            return ChatAttachmentRefs(
                files = select(input.normalizedFileUris, image = false, missingFiles),
                images = select(input.normalizedImageUris, image = true, missingImages),
                missingFiles = missingFiles,
                missingImages = missingImages,
            )
        }
    }
}
