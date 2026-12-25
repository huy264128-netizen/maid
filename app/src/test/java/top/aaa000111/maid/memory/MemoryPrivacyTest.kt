package top.aaa000111.maid.memory

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryPrivacyTest {

    @Test
    fun redactsEnglishAndChineseSecretsAndTokens() {
        val raw = buildString {
            appendLine("password=mySuperSecret123")
            appendLine("api_key: \"sk-proj-1234567890abcdef\"")
            appendLine("密码：abc123456")
            appendLine("口令: secretPhrase")
            appendLine("密钥=my_secret_key")
            appendLine("令牌：tok_99887766")
            appendLine("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.signature123")
            appendLine("Cookie: sessionid=xyz987")
            appendLine("ghp_1234567890abcdef123456")
            appendLine("AIzaSyD-1234567890abcdef")
            appendLine("xoxb-1234567890-abcdef1234")
            appendLine("https://alice:topsecret@example.com/repo.git")
        }

        val redacted = MemoryPrivacy.redactMemoryText(raw)
        assertFalse(redacted.contains("mySuperSecret123"))
        assertFalse(redacted.contains("sk-proj-1234567890abcdef"))
        assertFalse(redacted.contains("abc123456"))
        assertFalse(redacted.contains("secretPhrase"))
        assertFalse(redacted.contains("my_secret_key"))
        assertFalse(redacted.contains("tok_99887766"))
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(redacted.contains("sessionid=xyz987"))
        assertFalse(redacted.contains("ghp_1234567890"))
        assertFalse(redacted.contains("AIzaSyD"))
        assertFalse(redacted.contains("xoxb-1234567890"))
        assertFalse(redacted.contains("alice:topsecret@"))
        assertTrue(redacted.contains(MemoryPrivacy.REDACTED))
    }

    @Test
    fun redactsPemPrivateKeys() {
        val pem = """
            prefix
            -----BEGIN RSA PRIVATE KEY-----
            MIIEpAIBAAKCAQEA1234567890
            -----END RSA PRIVATE KEY-----
            suffix
        """.trimIndent()
        val redacted = MemoryPrivacy.redactMemoryText(pem)
        assertEquals("prefix\n[redacted]\nsuffix", redacted)
    }

    @Test
    fun redactsSensitiveJsonKeysAndNestedStrings() {
        val input = buildJsonObject {
            put("title", JsonPrimitive("Normal title"))
            put("password", JsonPrimitive("plain-value-without-prefix"))
            put("client_secret", JsonPrimitive("xyz"))
            put("密码", JsonPrimitive("1234"))
            put("note", JsonPrimitive("Use Bearer tok_abcdef1234567890"))
            put(
                "nested",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("access_token", JsonPrimitive("hidden"))
                            put("safe", JsonPrimitive("keep me"))
                        },
                    )
                },
            )
        }

        val redacted = MemoryPrivacy.redactMemoryJson(input).jsonObject
        assertEquals("Normal title", redacted["title"]?.jsonPrimitive?.content)
        assertEquals(MemoryPrivacy.REDACTED, redacted["password"]?.jsonPrimitive?.content)
        assertEquals(MemoryPrivacy.REDACTED, redacted["client_secret"]?.jsonPrimitive?.content)
        assertEquals(MemoryPrivacy.REDACTED, redacted["密码"]?.jsonPrimitive?.content)
        assertEquals("Use [redacted]", redacted["note"]?.jsonPrimitive?.content)

        val nestedObj = redacted["nested"]!!.jsonArray[0].jsonObject
        assertEquals(MemoryPrivacy.REDACTED, nestedObj["access_token"]?.jsonPrimitive?.content)
        assertEquals("keep me", nestedObj["safe"]?.jsonPrimitive?.content)
    }
}
