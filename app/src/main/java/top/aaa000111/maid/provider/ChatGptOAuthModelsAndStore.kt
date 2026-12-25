package top.aaa000111.maid.provider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import top.aaa000111.maid.security.SecureKeyStorage
import java.math.BigInteger
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.RSAPublicKeySpec

/**
 * OpenAI "Sign in with ChatGPT"（ChatGPT Plan Usage OAuth 2.0 + OIDC + PKCE）协议常量与配置。
 */
data class ChatGptOAuthConfig(
    val issuer: String = DEFAULT_ISSUER,
    val discoveryUrl: String = DEFAULT_DISCOVERY_URL,
    val authorizationEndpoint: String = DEFAULT_AUTHORIZATION_ENDPOINT,
    val tokenEndpoint: String = DEFAULT_TOKEN_ENDPOINT,
    val jwksUri: String = DEFAULT_JWKS_URI,
    val dynamicClientId: String = DYNAMIC_CLIENT_ID,
    val agentNameHint: String = DEFAULT_AGENT_NAME_HINT,
    val resourceIndicator: String = DEFAULT_RESOURCE_INDICATOR,
    val requiredPlanUsageScope: String = REQUIRED_PLAN_USAGE_SCOPE,
    val defaultScopes: List<String> = DEFAULT_SCOPES,
    val callbackPath: String = CALLBACK_PATH,
    val accessTokenRefreshSkewMillis: Long = ACCESS_TOKEN_REFRESH_SKEW_MILLIS,
    val signInTimeoutMillis: Long = SIGN_IN_TIMEOUT_MILLIS,
) {
    companion object {
        const val DEFAULT_ISSUER = "https://auth.openai.com"
        const val DEFAULT_DISCOVERY_URL = "https://auth.openai.com/.well-known/openid-configuration"
        const val DEFAULT_AUTHORIZATION_ENDPOINT = "https://auth.openai.com/api/accounts/authorize"
        const val DEFAULT_TOKEN_ENDPOINT = "https://auth.openai.com/api/accounts/oauth/token"
        const val DEFAULT_JWKS_URI = "https://auth.openai.com/.well-known/jwks.json"
        const val DYNAMIC_CLIENT_ID = "dynamic_agent_client"
        const val DEFAULT_AGENT_NAME_HINT = "Maid"
        const val DEFAULT_RESOURCE_INDICATOR = "https://api.openai.com/v1"
        const val REQUIRED_PLAN_USAGE_SCOPE = "chatgpt.tokens.use.direct"
        const val CALLBACK_PATH = "/auth/callback"
        const val ACCESS_TOKEN_REFRESH_SKEW_MILLIS = 60_000L
        const val SIGN_IN_TIMEOUT_MILLIS = 5 * 60_000L

        val DEFAULT_SCOPES: List<String> = listOf(
            "openid",
            "profile",
            "email",
            "offline_access",
            "resource.invoke",
            REQUIRED_PLAN_USAGE_SCOPE,
        )
    }
}

data class ChatGptUserProfile(
    val subject: String,
    val name: String? = null,
    val email: String? = null,
    val picture: String? = null,
) {
    val displayLabel: String
        get() = email?.takeIf { it.isNotBlank() }
            ?: name?.takeIf { it.isNotBlank() }
            ?: subject
}

data class ChatGptOAuthSession(
    val accessToken: String,
    val refreshToken: String? = null,
    val idToken: String? = null,
    val expiresAtMillis: Long,
    val grantedScopes: Set<String> = emptySet(),
    val profile: ChatGptUserProfile? = null,
) {
    val hasPlanUsageScope: Boolean
        get() = ChatGptOAuthConfig.REQUIRED_PLAN_USAGE_SCOPE in grantedScopes

    fun isAccessTokenExpired(
        nowMillis: Long = System.currentTimeMillis(),
        skewMillis: Long = ChatGptOAuthConfig.ACCESS_TOKEN_REFRESH_SKEW_MILLIS,
    ): Boolean = nowMillis + skewMillis >= expiresAtMillis
}

enum class ChatGptAuthStatus {
    SIGNED_OUT,
    SIGNING_IN,
    SIGNED_IN_READY,
    SIGNED_IN_WITHOUT_PLAN_SCOPE,
    SESSION_EXPIRED,
}

data class ChatGptAuthState(
    val status: ChatGptAuthStatus = ChatGptAuthStatus.SIGNED_OUT,
    val profile: ChatGptUserProfile? = null,
    val grantedScopes: Set<String> = emptySet(),
    val expiresAtMillis: Long? = null,
    val issuedClientId: String? = null,
    val isBusy: Boolean = false,
    val lastError: String? = null,
) {
    val isSignedIn: Boolean
        get() = status == ChatGptAuthStatus.SIGNED_IN_READY ||
            status == ChatGptAuthStatus.SIGNED_IN_WITHOUT_PLAN_SCOPE

    val isPlanUsageReady: Boolean
        get() = status == ChatGptAuthStatus.SIGNED_IN_READY

    val needsReconsent: Boolean
        get() = status == ChatGptAuthStatus.SIGNED_IN_WITHOUT_PLAN_SCOPE

    val needsReLogin: Boolean
        get() = status == ChatGptAuthStatus.SESSION_EXPIRED
}

class ChatGptAuthException(
    message: String,
    val errorCode: String? = null,
    val requiresReLogin: Boolean = false,
    val requiresReconsent: Boolean = false,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

data class ChatGptHttpResponse(
    val statusCode: Int,
    val body: String,
)

interface ChatGptOAuthHttpClient {
    suspend fun get(url: String): ChatGptHttpResponse
    suspend fun postForm(url: String, formParams: Map<String, String>): ChatGptHttpResponse
}

/**
 * 基于 JDK 标准库（[KeyFactory] + [Signature] `SHA256withRSA`）的 OIDC ID Token 本地 JWKS RS256 验签器。
 *
 * - 零额外第三方依赖；
 * - 按 `kid` 在内存中缓存已解析的 RSA 公钥，遇到未知 `kid` 时自动强制刷新一次 JWKS 以兼容服务端密钥轮换。
 */
internal class ChatGptJwksVerifier(
    private val httpClient: ChatGptOAuthHttpClient,
    private val jwksUriProvider: suspend () -> String,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cacheMutex = Mutex()

    @Volatile
    private var cachedKeysByKid: Map<String, PublicKey> = emptyMap()

    @Volatile
    private var cachedDefaultKey: PublicKey? = null

    suspend fun verifyRs256(idToken: String) {
        val segments = idToken.split('.')
        if (segments.size != 3 || segments.any { it.isBlank() }) {
            throw ChatGptAuthException("ID Token 格式无效，缺少 JWS 签名段")
        }
        val headerJson = runCatching {
            String(ChatGptOAuthCrypto.base64UrlDecode(segments[0]), Charsets.UTF_8)
        }.getOrElse { e ->
            throw ChatGptAuthException("无法解码 ID Token 头部", cause = e)
        }
        val headerObj = runCatching {
            json.parseToJsonElement(headerJson).jsonObject
        }.getOrElse { e ->
            throw ChatGptAuthException("ID Token 头部不是合法 JSON", cause = e)
        }

        val alg = headerObj["alg"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (!alg.equals("RS256", ignoreCase = true)) {
            throw ChatGptAuthException("不支持的 ID Token 签名算法：$alg")
        }
        val kid = headerObj["kid"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        val publicKey = resolvePublicKey(kid, forceRefresh = false)
            ?: resolvePublicKey(kid, forceRefresh = true)
            ?: throw ChatGptAuthException("JWKS 中未找到匹配的 RSA 验签公钥${kid?.let { " (kid=$it)" }.orEmpty()}")

        val signingInput = "${segments[0]}.${segments[1]}".toByteArray(Charsets.US_ASCII)
        val signatureBytes = runCatching {
            ChatGptOAuthCrypto.base64UrlDecode(segments[2])
        }.getOrElse { e ->
            throw ChatGptAuthException("ID Token 签名段 Base64URL 解码失败", cause = e)
        }

        val verified = runCatching {
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(publicKey)
            verifier.update(signingInput)
            verifier.verify(signatureBytes)
        }.getOrDefault(false)

        if (!verified) {
            throw ChatGptAuthException("ID Token RS256 签名校验失败")
        }
    }

    private suspend fun resolvePublicKey(kid: String?, forceRefresh: Boolean): PublicKey? {
        if (!forceRefresh) {
            val hit = if (kid != null) cachedKeysByKid[kid] else cachedDefaultKey
            if (hit != null) return hit
        }
        return cacheMutex.withLock {
            if (!forceRefresh) {
                val hit = if (kid != null) cachedKeysByKid[kid] else cachedDefaultKey
                if (hit != null) return@withLock hit
            }
            val jwksUri = jwksUriProvider()
            val response = httpClient.get(jwksUri)
            if (response.statusCode !in 200..299) {
                throw ChatGptAuthException("获取 OpenAI JWKS 验签公钥失败 (HTTP ${response.statusCode})")
            }
            val parsed = parseRsaKeysFromJwks(response.body)
            cachedKeysByKid = parsed.first
            cachedDefaultKey = parsed.second
            if (kid != null) parsed.first[kid] else parsed.second
        }
    }

    internal fun parseRsaKeysFromJwks(rawJson: String): Pair<Map<String, PublicKey>, PublicKey?> {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return emptyMap<String, PublicKey>() to null
        val keysArray = root["keys"] as? JsonArray ?: return emptyMap<String, PublicKey>() to null
        val byKid = LinkedHashMap<String, PublicKey>()
        var firstKey: PublicKey? = null
        val keyFactory = KeyFactory.getInstance("RSA")

        for (element in keysArray) {
            val obj = element as? JsonObject ?: continue
            val kty = obj["kty"]?.jsonPrimitive?.contentOrNull
            if (!kty.equals("RSA", ignoreCase = true)) continue
            val use = obj["use"]?.jsonPrimitive?.contentOrNull
            if (!use.isNullOrBlank() && !use.equals("sig", ignoreCase = true)) continue
            val nRaw = obj["n"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val eRaw = obj["e"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue

            val publicKey = runCatching {
                val modulus = BigInteger(1, ChatGptOAuthCrypto.base64UrlDecode(nRaw))
                val exponent = BigInteger(1, ChatGptOAuthCrypto.base64UrlDecode(eRaw))
                keyFactory.generatePublic(RSAPublicKeySpec(modulus, exponent))
            }.getOrNull() ?: continue

            if (firstKey == null) firstKey = publicKey
            val kid = obj["kid"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            if (kid != null) {
                byKid[kid] = publicKey
            }
        }
        return byKid to firstKey
    }
}

/**
 * 持久化存储抽象：分离永久设备/客户端标识（退出登录时保留）与会话令牌（退出登录时清除）。
 */
interface ChatGptAuthStore {
    suspend fun getExtAgentHostId(): String?
    suspend fun saveExtAgentHostId(hostId: String)
    suspend fun getIssuedClientId(): String?
    suspend fun saveIssuedClientId(clientId: String)
    suspend fun getSession(): ChatGptOAuthSession?
    suspend fun saveSession(session: ChatGptOAuthSession)
    suspend fun clearSession()
}

internal object ChatGptSessionSerializer {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(session: ChatGptOAuthSession): String {
        val obj = buildJsonObject {
            put("access_token", JsonPrimitive(session.accessToken))
            session.refreshToken?.let { put("refresh_token", JsonPrimitive(it)) }
            session.idToken?.let { put("id_token", JsonPrimitive(it)) }
            put("expires_at_millis", JsonPrimitive(session.expiresAtMillis))
            put(
                "granted_scopes",
                buildJsonArray {
                    session.grantedScopes.forEach { add(JsonPrimitive(it)) }
                },
            )
            session.profile?.let { profile ->
                put(
                    "profile",
                    buildJsonObject {
                        put("sub", JsonPrimitive(profile.subject))
                        profile.name?.let { put("name", JsonPrimitive(it)) }
                        profile.email?.let { put("email", JsonPrimitive(it)) }
                        profile.picture?.let { put("picture", JsonPrimitive(it)) }
                    },
                )
            }
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    fun decode(raw: String): ChatGptOAuthSession? {
        if (raw.isBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            val accessToken = root["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return null
            val refreshToken = root["refresh_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val idToken = root["id_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val expiresAtMillis = root["expires_at_millis"]?.jsonPrimitive?.longOrNull ?: 0L
            val grantedScopes = root["granted_scopes"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?.toSet()
                .orEmpty()
            val profileObj = root["profile"] as? JsonObject
            val profile = profileObj?.get("sub")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { sub ->
                ChatGptUserProfile(
                    subject = sub,
                    name = profileObj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                    email = profileObj["email"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                    picture = profileObj["picture"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                )
            }
            ChatGptOAuthSession(
                accessToken = accessToken,
                refreshToken = refreshToken,
                idToken = idToken,
                expiresAtMillis = expiresAtMillis,
                grantedScopes = grantedScopes,
                profile = profile,
            )
        }.getOrNull()
    }
}

/**
 * 基于 [SecureKeyStorage]（Tink AES-256-GCM + Android KeyStore）的加密存储实现。
 */
class SecureChatGptAuthStore : ChatGptAuthStore {

    override suspend fun getExtAgentHostId(): String? = withContext(Dispatchers.IO) {
        SecureKeyStorage.getKey(KEY_EXT_AGENT_HOST_ID)?.takeIf { it.isNotBlank() }
    }

    override suspend fun saveExtAgentHostId(hostId: String) = withContext(Dispatchers.IO) {
        SecureKeyStorage.putKey(KEY_EXT_AGENT_HOST_ID, hostId)
    }

    override suspend fun getIssuedClientId(): String? = withContext(Dispatchers.IO) {
        SecureKeyStorage.getKey(KEY_ISSUED_CLIENT_ID)?.takeIf { it.isNotBlank() }
    }

    override suspend fun saveIssuedClientId(clientId: String) = withContext(Dispatchers.IO) {
        SecureKeyStorage.putKey(KEY_ISSUED_CLIENT_ID, clientId)
    }

    override suspend fun getSession(): ChatGptOAuthSession? = withContext(Dispatchers.IO) {
        val raw = SecureKeyStorage.getKey(KEY_SESSION_JSON) ?: return@withContext null
        ChatGptSessionSerializer.decode(raw)
    }

    override suspend fun saveSession(session: ChatGptOAuthSession) = withContext(Dispatchers.IO) {
        SecureKeyStorage.putKey(KEY_SESSION_JSON, ChatGptSessionSerializer.encode(session))
    }

    override suspend fun clearSession() = withContext(Dispatchers.IO) {
        SecureKeyStorage.removeKey(KEY_SESSION_JSON)
    }

    companion object {
        internal const val KEY_EXT_AGENT_HOST_ID = "chatgpt_oauth_ext_agent_host_id"
        internal const val KEY_ISSUED_CLIENT_ID = "chatgpt_oauth_issued_client_id"
        internal const val KEY_SESSION_JSON = "chatgpt_oauth_session_json"
    }
}
