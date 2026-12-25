package top.aaa000111.maid.search

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * SearXNG 元搜索引擎运行模式（默认使用本机 PRoot 托管）：
 * - [DISABLED]：关闭 SearXNG，直接使用内置的 10 个轻量直连/开放接口引擎；
 * - [EXTERNAL]：连接用户指定的外部/自建 SearXNG 实例地址；
 * - [PROOT_LOCAL]：使用内置 PRoot Linux 容器按需托管的本机 SearXNG（`http://127.0.0.1:<port>`）。
 */
enum class SearxngMode(val storageKey: String) {
    DISABLED("disabled"),
    EXTERNAL("external"),
    PROOT_LOCAL("proot_local"),
    ;

    companion object {
        fun fromStorageKey(raw: String?): SearxngMode {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull {
                it.storageKey.equals(normalized, ignoreCase = true) ||
                    it.name.equals(normalized, ignoreCase = true)
            } ?: DISABLED
        }
    }
}

/**
 * 联网搜索持久化配置。
 */
data class SearchSettingsConfig(
    val searxngMode: SearxngMode = SearxngMode.PROOT_LOCAL,
    val searxngBaseUrl: String = "",
    val localProotPort: Int = DEFAULT_LOCAL_PROOT_PORT,
    val autoStartLocalProot: Boolean = true,
) {
    val normalizedExternalBaseUrl: String?
        get() = normalizeSearxngUrl(searxngBaseUrl)

    val safeLocalProotPort: Int
        get() = localProotPort.coerceIn(MIN_PORT, MAX_PORT)

    val localProotBaseUrl: String
        get() = "http://127.0.0.1:$safeLocalProotPort"

    /** 当前模式下实际生效的 SearXNG Base URL；关闭或外部模式未填有效地址时返回 `null`。 */
    val effectiveSearxngBaseUrl: String?
        get() = when (searxngMode) {
            SearxngMode.DISABLED -> null
            SearxngMode.EXTERNAL -> normalizedExternalBaseUrl
            SearxngMode.PROOT_LOCAL -> localProotBaseUrl
        }

    /** 本机 PRoot 托管配置默认开启 JSON 格式，外部实例默认走通用 HTML（如返回 JSON 也会自动识别）。 */
    val preferJsonFormat: Boolean
        get() = searxngMode == SearxngMode.PROOT_LOCAL

    /** 向后兼容旧字段名：等同于 [effectiveSearxngBaseUrl]。 */
    val normalizedSearxngBaseUrl: String?
        get() = effectiveSearxngBaseUrl

    companion object {
        const val DEFAULT_LOCAL_PROOT_PORT = 8888
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535

        fun normalizeSearxngUrl(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val candidate = if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
            return if (SearchEngine.isValidHttpUrl(candidate)) candidate else null
        }
    }
}

/**
 * 搜索配置固定为本机 SearXNG、8888 端口和自动启动，不再读取旧版可选配置。
 */
object SearchConfigRepository {
    @Volatile
    private var appContext: Context? = null

    private val _cachedConfig = MutableStateFlow(SearchSettingsConfig())
    val cachedConfig: StateFlow<SearchSettingsConfig> = _cachedConfig.asStateFlow()

    val isReady: Boolean
        get() = appContext != null

    fun init(context: Context) {
        appContext = context.applicationContext
        _cachedConfig.value = SearchSettingsConfig()
    }

    fun observeConfig(): StateFlow<SearchSettingsConfig> = cachedConfig

    suspend fun getConfig(): SearchSettingsConfig = _cachedConfig.value

    internal fun setCachedConfigForTest(config: SearchSettingsConfig) {
        _cachedConfig.value = config
    }

    internal fun resetForTest() {
        appContext = null
        _cachedConfig.value = SearchSettingsConfig()
    }
}
