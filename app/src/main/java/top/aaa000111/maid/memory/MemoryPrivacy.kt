package top.aaa000111.maid.memory

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Outbound privacy redaction ported from LyraLab `Desktop/src/memory/privacy.cpp`.
 * Applied on outbound projections without mutating stored raw evidence.
 */
object MemoryPrivacy {
    const val REDACTED = "[redacted]"

    private val PRIVATE_KEY_REGEX = Regex(
        """-----BEGIN (?:[A-Z0-9 ]* )?PRIVATE KEY-----[\s\S]*?(?:-----END (?:[A-Z0-9 ]* )?PRIVATE KEY-----|\z)""",
    )

    private val HEADER_REGEX = Regex(
        """(?:proxy-authorization|authorization|set-cookie|cookie)["']?\s*[:=]\s*[^\r\n]*""",
        RegexOption.IGNORE_CASE,
    )

    private val ASSIGNMENT_REGEX = Regex(
        """(?:\b(?:[a-z0-9_]*_)?(?:pass(?:word|wd|phrase)|api[_-]?key|auth[_-]?token|secret|(?:refresh|access|id)[_-]?token|token|credential|client[_-]?secret)\b|密码|口令|密钥|令牌)["']?\s*[:=：]\s*(?:"(?:[^"\\]|\\.)*"|'[^']*'|[^\s,;}&]+)""",
        RegexOption.IGNORE_CASE,
    )

    private val TOKEN_REGEX = Regex(
        """(?:\bBearer\s+[a-zA-Z0-9._~+/=-]+|\b(?:sk-|gh[pousr]_|github_pat_|AIza|xox[baprs]-)[a-zA-Z0-9._-]{12,}|\beyJ[a-zA-Z0-9_-]+\.[a-zA-Z0-9_-]+\.[a-zA-Z0-9_-]+|(?:https?|ftp)://[^\s/@]+:[^\s/@]+@)""",
        RegexOption.IGNORE_CASE,
    )

    private val SENSITIVE_JSON_KEY_REGEX = Regex(
        """\A(?:[a-z0-9]+[-_])*(?:authorization|cookie|pass(?:word|wd|phrase)|api[-_]?key|(?:auth|access|refresh|session|id)?[-_]?token|(?:client[-_]?)?secret|private[-_]?key|credential|密码|口令|密钥|令牌)\z""",
        RegexOption.IGNORE_CASE,
    )

    private val PATTERNS = listOf(
        PRIVATE_KEY_REGEX,
        HEADER_REGEX,
        ASSIGNMENT_REGEX,
        TOKEN_REGEX,
    )

    fun redactMemoryText(text: String): String {
        var current = text
        for (pattern in PATTERNS) {
            current = pattern.replace(current, REDACTED)
        }
        return current
    }

    fun redactMemoryJson(value: JsonElement): JsonElement = when (value) {
        is JsonPrimitive -> {
            if (value.isString) {
                JsonPrimitive(redactMemoryText(value.content))
            } else {
                value
            }
        }
        is JsonArray -> buildJsonArray {
            for (item in value) {
                add(redactMemoryJson(item))
            }
        }
        is JsonObject -> buildJsonObject {
            for ((key, child) in value) {
                if (SENSITIVE_JSON_KEY_REGEX.matches(key)) {
                    put(key, JsonPrimitive(REDACTED))
                } else {
                    put(key, redactMemoryJson(child))
                }
            }
        }
    }
}
