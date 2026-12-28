package top.aaa000111.maid.runtime

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import ai.koog.prompt.executor.model.PromptExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import top.aaa000111.maid.asr.Asr
import top.aaa000111.maid.learning.LearningRuntime
import top.aaa000111.maid.agent.ChatModelBinding
import top.aaa000111.maid.memory.DreamOptions
import top.aaa000111.maid.memory.DreamSchedule
import top.aaa000111.maid.memory.KoogDreamLlmDriver
import top.aaa000111.maid.memory.LyraMemoryRuntime
import top.aaa000111.maid.security.SecureKeyStorage
import top.aaa000111.maid.provider.ChatGptAuthRepository
import top.aaa000111.maid.provider.CustomProviderProfile
import top.aaa000111.maid.provider.LlmKeyRepository
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.LlmProviderRegistry
import top.aaa000111.maid.provider.withReasoning
import top.aaa000111.maid.provider.ModelConfigRepository
import top.aaa000111.maid.provider.ModelRole
import top.aaa000111.maid.provider.ProviderAvailability
import top.aaa000111.maid.provider.RoleModelSelection
import top.aaa000111.maid.settings.AgentStepConfigRepository
import top.aaa000111.maid.settings.ModelSafetyRepository
import top.aaa000111.maid.settings.PersonaRepository
import top.aaa000111.maid.shizuku.ShizukuManager
import top.aaa000111.maid.shizuku.ShizukuStatus
import top.aaa000111.maid.agent.DeviceActionAgent
import top.aaa000111.maid.agent.ImageGenAgentManager
import top.aaa000111.maid.agent.ProotLinuxAgentLifecycleManager
import top.aaa000111.maid.agent.VisionToolSet
import top.aaa000111.maid.androidtool.PrivilegeManager
import top.aaa000111.maid.chat.ChatBackgroundRuntime
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.ChatSessionRepository
import top.aaa000111.maid.proot.ProotVtfxTerminalManager
import top.aaa000111.maid.proot.TermuxProotRuntime
import top.aaa000111.maid.search.KtorSearchHttpClient
import top.aaa000111.maid.search.ProotSearXngManager
import top.aaa000111.maid.search.SearchConfigRepository
import top.aaa000111.maid.search.SearchEngineRouter
import top.aaa000111.maid.search.SearchHttpClient
import top.aaa000111.maid.search.WebPageFetcher
import top.aaa000111.maid.tinymodel.TinyModel
import top.aaa000111.maid.tinymodel.TinyModelConfig
import top.aaa000111.maid.tinymodel.TinyModelConfigRepository
import top.aaa000111.maid.tinymodel.TinyModelFileStore
import top.aaa000111.maid.tinymodel.TinyModelLocalBridge
import java.io.File
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * 附带服务商与模型标识的运行态执行器缓存条目，便于按服务商精确失效并校验角色一致性。
 */
internal data class CachedRoleExecutor(
    val provider: LlmProvider,
    val customProviderId: String?,
    val modelId: String,
    val executor: PromptExecutor,
)

/**
 * 应用启动时的静态环境与构建信息。
 */
data class AppBuildInfo(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val isDebuggable: Boolean,
    val deviceManufacturer: String,
    val deviceModel: String,
    val androidRelease: String,
    val androidSdkInt: Int,
    val appStartedAtMillis: Long = System.currentTimeMillis(),
) {
    companion object {
        fun fromContext(
            context: Context,
            appStartedAtMillis: Long = System.currentTimeMillis(),
        ): AppBuildInfo {
            val appContext = context.applicationContext
            val packageManager = appContext.packageManager
            val packageName = appContext.packageName

            val packageInfo = runCatching {
                packageManager.getPackageInfo(packageName, 0)
            }.getOrNull()

            val applicationInfo = runCatching {
                packageManager.getApplicationInfo(packageName, 0)
            }.getOrNull()

            val versionName = packageInfo?.versionName.orEmpty().ifEmpty { "unknown" }
            val versionCode = packageInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
            val isDebuggable = applicationInfo != null &&
                (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

            return AppBuildInfo(
                packageName = packageName,
                versionName = versionName,
                versionCode = versionCode,
                isDebuggable = isDebuggable,
                deviceManufacturer = Build.MANUFACTURER.orEmpty(),
                deviceModel = Build.MODEL.orEmpty(),
                androidRelease = Build.VERSION.RELEASE.orEmpty(),
                androidSdkInt = Build.VERSION.SDK_INT,
                appStartedAtMillis = appStartedAtMillis,
            )
        }
    }
}

/**
 * 应用运行时全局单例：
 * 统一初始化并持有应用级单例组件、构建信息以及两个 Koog 提示词执行器变量（普通模型与视觉模型）。
 */
object AppRuntime {
    val chatAgentManager get() = top.aaa000111.maid.agent.ChatAgentManager.default
    val deviceActionAgentManager get() = top.aaa000111.maid.agent.DeviceActionAgentManager.default
    val researchAgentManager get() = top.aaa000111.maid.agent.ResearchAgentManager.default
    val prootLinuxAgentManager get() = top.aaa000111.maid.agent.ProotLinuxAgentManager.default


    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var currentBuildInfo: AppBuildInfo = AppBuildInfo(
        packageName = "",
        versionName = "unknown",
        versionCode = 0L,
        isDebuggable = false,
        deviceManufacturer = "",
        deviceModel = "",
        androidRelease = "",
        androidSdkInt = 0,
    )

    val buildInfo: AppBuildInfo
        get() = currentBuildInfo

    @Volatile
    private var customShizukuStatus: StateFlow<ShizukuStatus>? = null

    val shizukuStatus: StateFlow<ShizukuStatus>
        get() = customShizukuStatus ?: ShizukuManager.status

    @Volatile
    private var customStoredKeysFlow: Flow<Map<LlmProvider, String?>>? = null

    val storedKeysFlow: Flow<Map<LlmProvider, String?>>
        get() = customStoredKeysFlow ?: LlmKeyRepository.observeAllApiKeys()

    private val _preferredProvider = MutableStateFlow(LlmProvider.OPENAI)
    val preferredProvider: StateFlow<LlmProvider> = _preferredProvider.asStateFlow()

    @Volatile
    private var activeMemoryRuntime: LyraMemoryRuntime? = null

    val memoryRuntime: LyraMemoryRuntime?
        get() = activeMemoryRuntime

    fun syncMemoryPolicy(enabled: Boolean) {
        activeMemoryRuntime?.setPolicy(
            recording = enabled,
            useMemory = enabled,
            dreaming = enabled,
        )
    }

    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var providerAvailabilityObserverJob: Job? = null

    @Volatile
    private var customProfileAvailabilityObserverJob: Job? = null

    private val cachedRoleExecutors = ConcurrentHashMap<ModelRole, CachedRoleExecutor>()
    private val directRoleExecutors = ConcurrentHashMap<ModelRole, PromptExecutor>()

    /** 普通模型执行器 */
    var mainExecutor: PromptExecutor?
        get() = getRoleExecutor(ModelRole.MAIN)
        set(value) = setDirectRoleExecutor(ModelRole.MAIN, value)

    /** 视觉模型执行器 */
    var visionExecutor: PromptExecutor?
        get() = getRoleExecutor(ModelRole.VISION)
        set(value) = setDirectRoleExecutor(ModelRole.VISION, value)

    private fun getRoleExecutor(role: ModelRole): PromptExecutor? {
        return cachedRoleExecutors[role]?.executor ?: directRoleExecutors[role]
    }

    private fun setDirectRoleExecutor(role: ModelRole, executor: PromptExecutor?) {
        val removed = cachedRoleExecutors.remove(role)
        if (executor == null) {
            directRoleExecutors.remove(role)
        } else {
            directRoleExecutors[role] = executor
        }
        closeCachedExecutorIfUnreferenced(removed?.executor)
    }

    internal fun cacheRoleExecutor(role: ModelRole, entry: CachedRoleExecutor) {
        directRoleExecutors.remove(role)
        val previous = cachedRoleExecutors.put(role, entry)
        if (previous != null && previous.executor !== entry.executor) {
            closeCachedExecutorIfUnreferenced(previous.executor)
        }
    }

    internal fun getCachedRoleExecutor(role: ModelRole): CachedRoleExecutor? =
        cachedRoleExecutors[role]

    fun invalidateExecutorForRole(role: ModelRole) {
        val removed = cachedRoleExecutors.remove(role)
        directRoleExecutors.remove(role)
        closeCachedExecutorIfUnreferenced(removed?.executor)
    }

    /**
     * 当某个服务商状态变为不可用（例如 ChatGPT 会话过期、API Key 被清空）时，立即淘汰绑定到该服务商的所有缓存执行器。
     */
    fun invalidateExecutorsForProvider(
        provider: LlmProvider,
        customProviderId: String? = null,
    ) {
        val normalizedCustomTarget = customProviderId?.trim()?.takeIf { it.isNotEmpty() }
        val evicted = mutableListOf<PromptExecutor>()
        val iterator = cachedRoleExecutors.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val providerMatched = entry.provider == provider
            val entryCustomId = entry.customProviderId?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (entry.provider == LlmProvider.CUSTOM) CustomProviderProfile.DEFAULT_ID else null
            val customMatched = normalizedCustomTarget == null || entryCustomId == normalizedCustomTarget
            if (providerMatched && customMatched) {
                iterator.remove()
                evicted += entry.executor
            }
        }
        evicted.distinct().forEach(::closeCachedExecutorIfUnreferenced)
    }

    fun clearAllCachedExecutors() {
        val evicted = cachedRoleExecutors.values.map { it.executor }.distinct()
        cachedRoleExecutors.clear()
        directRoleExecutors.clear()
        evicted.forEach(::closeCachedExecutorIfUnreferenced)
    }

    private fun closeCachedExecutorIfUnreferenced(executor: PromptExecutor?) {
        if (executor == null) return
        val stillCached = cachedRoleExecutors.values.any { it.executor === executor }
        val stillDirect = directRoleExecutors.values.any { it === executor }
        if (!stillCached && !stillDirect) {
            runCatching { (executor as? AutoCloseable)?.close() }
        }
    }

    @Volatile
    private var appContext: Context? = null

    private val _activeTinyModel = MutableStateFlow<TinyModel?>(null)
    val activeTinyModelFlow: StateFlow<TinyModel?> = _activeTinyModel.asStateFlow()

    /** 应用内部事务专用的端侧轻量模型（基于 LiteRT-LM） */
    var tinyModel: TinyModel?
        get() = _activeTinyModel.value
        internal set(value) {
            _activeTinyModel.value = value
        }

    @Volatile
    private var sharedTinyModelLocalBridge: TinyModelLocalBridge? = null

    /**
     * 获取或懒启动面向 PRoot Linux 的端侧 [TinyModel] 本地 HTTP 桥接服务（仅监听 `127.0.0.1`）。
     */
    fun getOrCreateTinyModelLocalBridge(): TinyModelLocalBridge {
        sharedTinyModelLocalBridge?.takeIf { it.isRunning }?.let { return it }
        return synchronized(this) {
            sharedTinyModelLocalBridge?.takeIf { it.isRunning }
                ?: TinyModelLocalBridge(tinyModelProvider = { tinyModel })
                    .ensureStarted()
                    .also { sharedTinyModelLocalBridge = it }
        }
    }

    /**
     * 生成无条件注入 PRoot Linux 默认环境的端侧小模型桥接环境变量；若桥接启动失败则安全返回空映射。
     */
    fun getTinyModelLocalBridgeEnv(): Map<String, String> {
        return runCatching {
            getOrCreateTinyModelLocalBridge().buildEnvironmentVariables()
        }.getOrDefault(emptyMap())
    }

    @Volatile
    private var sharedSearchHttpClient: SearchHttpClient? = null

    @Volatile
    private var sharedPublicPageHttpClient: SearchHttpClient? = null

    @Volatile
    private var sharedSearchEngineRouter: SearchEngineRouter? = null

    @Volatile
    private var sharedWebPageFetcher: WebPageFetcher? = null

    /** 获取或懒创建应用共享的 Ktor 搜索 HTTP 客户端（保留本地 SearXNG 回环访问能力）。 */
    fun getOrCreateSearchHttpClient(): SearchHttpClient {
        sharedSearchHttpClient?.let { return it }
        return synchronized(this) {
            sharedSearchHttpClient ?: KtorSearchHttpClient.createDefault().also {
                sharedSearchHttpClient = it
            }
        }
    }

    /** 获取或懒创建面向公网网页抓取的受限 HTTP 客户端（连接期 DNS 公网校验 + 手动逐跳重定向）。 */
    private fun getOrCreatePublicPageHttpClient(): SearchHttpClient {
        sharedPublicPageHttpClient?.let { return it }
        return synchronized(this) {
            sharedPublicPageHttpClient ?: KtorSearchHttpClient.createPublicPageClient().also {
                sharedPublicPageHttpClient = it
            }
        }
    }

    /** 获取或懒创建应用共享的多引擎搜索路由器（含 SearXNG / arXiv / GitHub / Hacker News / Wikipedia）。 */
    fun getOrCreateSearchEngineRouter(): SearchEngineRouter {
        sharedSearchEngineRouter?.let { return it }
        return synchronized(this) {
            sharedSearchEngineRouter ?: SearchEngineRouter.createDefault(
                httpClient = getOrCreateSearchHttpClient(),
                ownsHttpClient = false,
            ).also {
                sharedSearchEngineRouter = it
            }
        }
    }

    /** 获取或懒创建应用共享的网页正文抓取器。 */
    fun getOrCreateWebPageFetcher(): WebPageFetcher {
        sharedWebPageFetcher?.let { return it }
        return synchronized(this) {
            sharedWebPageFetcher ?: WebPageFetcher(
                httpClient = getOrCreatePublicPageHttpClient(),
                context = appContext,
            ).also {
                sharedWebPageFetcher = it
            }
        }
    }

    @Volatile
    private var sharedMaidLangTaskStore: MaidLangTaskStore? = null

    @Volatile
    private var sharedAlarmScheduler: AlarmScheduler? = null

    @Volatile
    private var sharedWorkScheduler: WorkScheduler? = null

    @Volatile
    private var sharedScheduledTaskExecutor: ScheduledTaskExecutor? = null

    /** 获取应用级已编译 MaidLang 任务仓库（需先调用 [init]）。 */
    fun getMaidLangTaskStore(): MaidLangTaskStore {
        sharedMaidLangTaskStore?.let { return it }
        return synchronized(this) {
            sharedMaidLangTaskStore ?: run {
                val ctx = requireNotNull(appContext) {
                    "AppRuntime must be initialized via init(context) before accessing MaidLangTaskStore"
                }
                MaidLangTaskStore(File(ctx.filesDir, MaidLangTaskStore.TASKS_DIR_NAME)).also {
                    sharedMaidLangTaskStore = it
                }
            }
        }
    }

    /** 获取应用级 [AlarmScheduler]（需先调用 [init]）。 */
    fun getAlarmScheduler(): AlarmScheduler {
        sharedAlarmScheduler?.let { return it }
        return synchronized(this) {
            sharedAlarmScheduler ?: run {
                val ctx = requireNotNull(appContext) {
                    "AppRuntime must be initialized via init(context) before accessing AlarmScheduler"
                }
                AndroidAlarmScheduler(ctx).also { sharedAlarmScheduler = it }
            }
        }
    }

    /** 获取应用级 [WorkScheduler]（需先调用 [init]）。 */
    fun getWorkScheduler(): WorkScheduler {
        sharedWorkScheduler?.let { return it }
        return synchronized(this) {
            sharedWorkScheduler ?: run {
                val ctx = requireNotNull(appContext) {
                    "AppRuntime must be initialized via init(context) before accessing WorkScheduler"
                }
                AndroidWorkScheduler(ctx).also { sharedWorkScheduler = it }
            }
        }
    }

    /** 获取应用级定时任务执行器（需先调用 [init]）。 */
    fun getScheduledTaskExecutor(): ScheduledTaskExecutor {
        sharedScheduledTaskExecutor?.let { return it }
        return synchronized(this) {
            sharedScheduledTaskExecutor ?: ScheduledTaskExecutor(
                taskStoreProvider = ::getMaidLangTaskStore,
            ).also { sharedScheduledTaskExecutor = it }
        }
    }

    internal fun createImageGenAgentManager(session: ChatSession) =
        appContext?.let { context ->
            val dispatcher = ChatBackgroundRuntime.current
            ImageGenAgentManager(session, context.cacheDir) {
                dispatcher.findSession(session.id) === session
            }
        }

    internal fun createBrowserUseAgentManager() =
        appContext?.let { top.aaa000111.maid.agent.BrowserUseAgentManager(it) }

    internal fun createVirtualDisplayAgentManager() =
        appContext?.let { top.aaa000111.maid.agent.VirtualDisplayAgentManager(it) }

    internal fun createScheduledTaskToolSet(): top.aaa000111.maid.agent.ScheduledTaskToolSet? {
        if (appContext == null) return null
        return top.aaa000111.maid.agent.ScheduledTaskToolSet(
            taskStore = getMaidLangTaskStore(),
            alarmGateway = DefaultScheduledAlarmGateway(getAlarmScheduler()),
            workGateway = DefaultScheduledWorkGateway(getWorkScheduler()),
        )
    }

    internal fun createAlarmClockToolSet(): top.aaa000111.maid.androidtool.AlarmClockToolSet? {
        return appContext?.let { top.aaa000111.maid.androidtool.AlarmClockToolSet(it) }
    }

    /** 为本轮对话读取位置上下文，不要求应用级定位监听器。 */
    suspend fun getCurrentLocationInfo(): String {
        val context = appContext ?: return ""
        return top.aaa000111.maid.location.LocationContext.getCurrentLocationInfo(context)
    }

    /** 刷新搜索配置缓存，并清空所有搜索引擎的可用性探测缓存。 */
    suspend fun syncSearchConfig() {
        if (!initialized) return
        if (SearchConfigRepository.isReady) {
            SearchConfigRepository.getConfig()
        }
        invalidateSearchAvailabilityCache()
    }

    /** 启动时准备默认搜索服务；安装失败保留错误状态，下次进程启动时重试。 */
    suspend fun prepareSearchAtStartup() {
        if (!initialized) return
        val config = SearchConfigRepository.getConfig()
        invalidateSearchAvailabilityCache()
        try {
            if (!ProotSearXngManager.isInstalledQuick()) {
                if (ProotSearXngManager.install(config.safeLocalProotPort).isFailure) return
            }
            ProotSearXngManager.start(config.safeLocalProotPort)
        } finally {
            invalidateSearchAvailabilityCache()
        }
    }

    /** 清空共享搜索路由器的全部可用性缓存（例如修改 SearXNG 实例地址或切换网络代理后）。 */
    fun invalidateSearchAvailabilityCache() {
        sharedSearchEngineRouter?.invalidateAllAvailabilityCaches()
    }

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            appContext = appCtx
            SecureKeyStorage.init(appCtx)
            ChatGptAuthRepository.init(appCtx)
            ModelConfigRepository.init(appCtx)
            TinyModelConfigRepository.init(appCtx)
            SearchConfigRepository.init(appCtx)
            ModelSafetyRepository.init(appCtx)
            AgentStepConfigRepository.init(appCtx)
            PersonaRepository.init(appCtx)
            ShizukuManager.init(appCtx)
            PrivilegeManager.init(appCtx)
            activeMemoryRuntime?.close()
            val memory = LyraMemoryRuntime.create(
                rootDir = File(appCtx.filesDir, LyraMemoryRuntime.DEFAULT_DIRECTORY_NAME),
                scope = runtimeScope,
            )
            memory.setDriver(KoogDreamLlmDriver())
            memory.configureDreaming(DreamOptions(schedule = DreamSchedule.IDLE))
            memory.setPolicy(recording = true, useMemory = true, dreaming = true)
            activeMemoryRuntime = memory
            runtimeScope.launch {
                val enabled = runCatching { AgentStepConfigRepository.isCrossChatMemoryEnabled() }
                    .getOrDefault(true)
                syncMemoryPolicy(enabled)
            }
            VisionToolSet.init(appCtx)
            DeviceActionAgent.init(appCtx)
            ChatSessionRepository.init(appCtx)
            LearningRuntime.init(appCtx)
            MaidLangNativeRegistry.init(appCtx)
            ChatBackgroundRuntime.init(appCtx)
            TermuxProotRuntime.init(appCtx)
            ProotSearXngManager.init(appCtx)
            ProotLinuxAgentLifecycleManager.init(appCtx)

            tinyModel?.close()
            tinyModel = TinyModel(appCtx, TinyModelConfig())

            currentBuildInfo = AppBuildInfo.fromContext(appCtx)
            customShizukuStatus = null
            customStoredKeysFlow = null
            startProviderAvailabilityObserverLocked()
            initialized = true
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startProviderAvailabilityObserverLocked() {
        providerAvailabilityObserverJob?.cancel()
        customProfileAvailabilityObserverJob?.cancel()
        providerAvailabilityObserverJob = runtimeScope.launch {
            LlmProviderRegistry.observeAllAvailability().collect { statuses ->
                statuses.forEach { (provider, availability) ->
                    if (!availability.isReady) {
                        if (provider == LlmProvider.CUSTOM) {
                            invalidateExecutorsForProvider(
                                provider = LlmProvider.CUSTOM,
                                customProviderId = CustomProviderProfile.DEFAULT_ID,
                            )
                        } else {
                            invalidateExecutorsForProvider(provider)
                        }
                    }
                }
            }
        }
        if (ModelConfigRepository.isReady) {
            customProfileAvailabilityObserverJob = runtimeScope.launch {
                ModelConfigRepository.observeCustomProfiles()
                    .flatMapLatest { profiles ->
                        LlmKeyRepository.observeCustomProfileApiKeys(profiles)
                    }
                    .collect { profileKeys ->
                        val activeProfileIds = profileKeys.keys
                        cachedRoleExecutors.values
                            .filter { it.provider == LlmProvider.CUSTOM }
                            .map { it.customProviderId?.trim()?.takeIf(String::isNotEmpty) ?: CustomProviderProfile.DEFAULT_ID }
                            .distinct()
                            .forEach { cachedProfileId ->
                                if (cachedProfileId !in activeProfileIds || profileKeys[cachedProfileId].isNullOrBlank()) {
                                    invalidateExecutorsForProvider(
                                        provider = LlmProvider.CUSTOM,
                                        customProviderId = cachedProfileId,
                                    )
                                }
                            }
                    }
            }
        }
    }

    internal fun initForTest(
        buildInfo: AppBuildInfo,
        shizukuStatus: StateFlow<ShizukuStatus> = MutableStateFlow(ShizukuStatus()),
        storedKeysFlow: Flow<Map<LlmProvider, String?>> = MutableStateFlow(emptyMap()),
        memoryRootPath: Path? = null,
        tinyModel: TinyModel? = null,
    ) {
        synchronized(this) {
            appContext = null
            currentBuildInfo = buildInfo
            customShizukuStatus = shizukuStatus
            customStoredKeysFlow = storedKeysFlow
            _preferredProvider.value = LlmProvider.OPENAI
            providerAvailabilityObserverJob?.cancel()
            providerAvailabilityObserverJob = null
            customProfileAvailabilityObserverJob?.cancel()
            customProfileAvailabilityObserverJob = null
            clearAllCachedExecutors()
            this.tinyModel?.close()
            this.tinyModel = tinyModel
            activeMemoryRuntime?.close()
            activeMemoryRuntime = if (memoryRootPath != null) {
                LyraMemoryRuntime.create(
                    rootDir = memoryRootPath.toFile(),
                    scope = runtimeScope,
                ).apply {
                    setPolicy(recording = true, useMemory = true, dreaming = false)
                }
            } else {
                null
            }
            VisionToolSet.resetForTest()
            DeviceActionAgent.resetForTest()
            ProotLinuxAgentLifecycleManager.resetForTest()
            ChatSessionRepository.resetForTest()
            ChatBackgroundRuntime.resetForTest()
            LearningRuntime.resetForTest()
            sharedMaidLangTaskStore = null
            sharedAlarmScheduler = null
            sharedWorkScheduler = null
            sharedScheduledTaskExecutor = null
            initialized = true
        }
    }

    internal fun resetForTest() {
        synchronized(this) {
            appContext = null
            sharedMaidLangTaskStore = null
            sharedAlarmScheduler = null
            sharedWorkScheduler = null
            sharedScheduledTaskExecutor = null
            providerAvailabilityObserverJob?.cancel()
            providerAvailabilityObserverJob = null
            customProfileAvailabilityObserverJob?.cancel()
            customProfileAvailabilityObserverJob = null
            clearAllCachedExecutors()
            tinyModel?.close()
            tinyModel = null
            runCatching { sharedTinyModelLocalBridge?.close() }
            sharedTinyModelLocalBridge = null
            Asr.release()
            ProotSearXngManager.stopImmediate()
            releaseSearchRuntimeLocked()
            SearchConfigRepository.resetForTest()
            ModelSafetyRepository.setSafetyConfigForTest(null)
            _preferredProvider.value = LlmProvider.OPENAI
            customShizukuStatus = null
            customStoredKeysFlow = null
            activeMemoryRuntime?.close()
            activeMemoryRuntime = null
            VisionToolSet.resetForTest()
            DeviceActionAgent.resetForTest()
            ProotLinuxAgentLifecycleManager.resetForTest()
            ChatSessionRepository.resetForTest()
            ChatBackgroundRuntime.resetForTest()
            LearningRuntime.resetForTest()
            ChatGptAuthRepository.resetForTest()
            LlmProviderRegistry.resetForTest()
            initialized = false
        }
    }

    fun setPreferredProvider(provider: LlmProvider) {
        _preferredProvider.value = provider
    }

    /**
     * 根据本地保存的模型配置与 [LlmProviderRegistry] 中对应服务商的适配器，刷新 Koog `PromptExecutor`。
     */
    suspend fun syncModelExecutors() {
        if (!initialized) return
        val configs = ModelConfigRepository.getAllConfigs()

        ModelRole.entries.forEach { role ->
            val selection = configs[role]?.takeIf { it.isComplete }
            val provider = selection?.provider
            val modelId = selection?.normalizedModelId
            val customProviderId = selection?.normalizedCustomProviderId
            if (provider == null || modelId == null) {
                invalidateExecutorForRole(role)
                return@forEach
            }
            val executor = LlmProviderRegistry.createExecutor(
                provider = provider,
                customProviderId = customProviderId,
            )
            if (executor != null) {
                cacheRoleExecutor(
                    role = role,
                    entry = CachedRoleExecutor(
                        provider = provider,
                        customProviderId = customProviderId,
                        modelId = modelId,
                        executor = executor,
                    ),
                )
            } else {
                invalidateExecutorForRole(role)
            }
        }
    }

    /**
     * 统一的角色模型绑定解析入口（供 `ChatAgent` 及子 Agent 共享）：
     * - 按 [preferredRoles] 顺序查找已完整配置且当前就绪的角色；
     * - 命中缓存前执行轻量就绪检查，若该服务商已失效（如 OAuth 会话过期或密钥被移除），立即淘汰缓存并平滑回退到下一个候选角色。
     */
    suspend fun resolveModelBinding(
        preferredRoles: List<ModelRole>,
        configsLoader: suspend () -> Map<ModelRole, RoleModelSelection> = {
            ModelConfigRepository.getAllConfigs()
        },
        availabilityChecker: suspend (LlmProvider, String?) -> ProviderAvailability = { provider, customId ->
            LlmProviderRegistry.checkAvailability(provider, customId)
        },
        executorCreator: suspend (LlmProvider, String?) -> PromptExecutor? = { provider, customId ->
            LlmProviderRegistry.createExecutor(provider, customId)
        },
    ): ChatModelBinding {
        val configs = configsLoader()
        val candidateRoles = preferredRoles.ifEmpty { listOf(ModelRole.MAIN) }
        var firstUnavailableReason: String? = null

        for (role in candidateRoles) {
            val selection = configs[role]?.takeIf { it.isComplete } ?: continue
            val provider = selection.provider ?: continue
            val modelId = selection.normalizedModelId ?: continue
            val customProviderId = selection.normalizedCustomProviderId

            val availability = availabilityChecker(provider, customProviderId)
            if (!availability.isReady) {
                invalidateExecutorForRole(role)
                if (firstUnavailableReason == null) {
                    firstUnavailableReason = (availability as? ProviderAvailability.Unavailable)?.reason
                        ?: "Provider ${provider.id} is unavailable"
                }
                continue
            }

            val cachedEntry = getCachedRoleExecutor(role)
            val reusableExecutor = when {
                cachedEntry != null &&
                    cachedEntry.provider == provider &&
                    cachedEntry.customProviderId == customProviderId &&
                    cachedEntry.modelId == modelId -> cachedEntry.executor
                cachedEntry == null && directRoleExecutors[role] != null -> directRoleExecutors[role]
                else -> null
            }

            val executor = reusableExecutor ?: executorCreator(provider, customProviderId)
            if (executor == null) {
                invalidateExecutorForRole(role)
                if (firstUnavailableReason == null) {
                    firstUnavailableReason = "Failed to initialize executor for provider: ${provider.id}"
                }
                continue
            }

            if (reusableExecutor == null) {
                cacheRoleExecutor(
                    role = role,
                    entry = CachedRoleExecutor(
                        provider = provider,
                        customProviderId = customProviderId,
                        modelId = modelId,
                        executor = executor,
                    ),
                )
            }

            return ChatModelBinding(
                executor = selection.withReasoning(executor),
                model = LlmProviderRegistry.resolveKoogModel(
                    provider = provider,
                    modelId = modelId,
                    metadata = selection.modelMetadata,
                ),
                provider = provider,
            )
        }

        if (firstUnavailableReason != null) {
            error(firstUnavailableReason)
        }
        error("No chat model configured for roles: ${candidateRoles.joinToString { it.name }}")
    }

    /**
     * 判断两个角色模型选择是否指向同一模型配置（服务商、自定义端点与模型 ID 均一致）。
     */
    fun isSameModelSelection(
        first: RoleModelSelection?,
        second: RoleModelSelection?,
    ): Boolean = top.aaa000111.maid.provider.isSameModelSelection(first, second)

    /**
     * 仅当普通模型（[ModelRole.MAIN]）与视觉模型（[ModelRole.VISION]）配置为同一模型时返回 `true`。
     * 即使普通模型支持多模态，只要视觉模型配置了不同模型（或未配置），均返回 `false`，避免绕过用户指定的视觉模型。
     */
    fun shouldUseDirectMultimodalVision(
        configs: Map<ModelRole, RoleModelSelection>,
    ): Boolean = isSameModelSelection(
        configs[ModelRole.MAIN],
        configs[ModelRole.VISION],
    )

    /**
     * 检查当前配置中普通模型（[ModelRole.MAIN]）与视觉模型（[ModelRole.VISION]）是否指向同一模型。
     */
    suspend fun isMainModelSameAsVisionModel(
        configsLoader: suspend () -> Map<ModelRole, RoleModelSelection> = {
            if (ModelConfigRepository.isReady) {
                ModelConfigRepository.getAllConfigs()
            } else {
                emptyMap()
            }
        },
    ): Boolean = shouldUseDirectMultimodalVision(configsLoader())

    /**
     * 统一自动多模态视觉开关：当且仅当普通模型与视觉模型配置一致时启用主模型直接多模态识图。
     */
    suspend fun shouldUseDirectMultimodalVision(
        configsLoader: suspend () -> Map<ModelRole, RoleModelSelection> = {
            if (ModelConfigRepository.isReady) {
                ModelConfigRepository.getAllConfigs()
            } else {
                emptyMap()
            }
        },
    ): Boolean = isMainModelSameAsVisionModel(configsLoader)

    /**
     * 根据已持久化的 [TinyModelConfigRepository] 配置与当前可用模型列表，刷新运行中的 [tinyModel]。
     */
    suspend fun syncTinyModel(forceReload: Boolean = false) {
        if (!initialized) return
        val ctx = appContext ?: return
        if (!TinyModelConfigRepository.isReady) return
        val selection = TinyModelConfigRepository.getSelection()
        val discovered = runCatching {
            TinyModelFileStore(ctx).discoverAvailableModels()
        }.getOrDefault(emptyList())
        val resolvedConfig = TinyModelConfigRepository.resolveEffectiveConfig(
            selection = selection,
            availableOptions = discovered,
        )
        applyTinyModelConfig(ctx, resolvedConfig, forceReload = forceReload)
    }

    private fun applyTinyModelConfig(
        context: Context,
        config: TinyModelConfig,
        forceReload: Boolean,
    ) {
        val oldToClose = synchronized(this) {
            val current = tinyModel
            if (!forceReload && current != null && current.config == config) {
                return
            }
            tinyModel = TinyModel(context, config)
            current
        }
        oldToClose?.close()
    }

    private fun releaseSearchRuntimeLocked() {
        sharedSearchEngineRouter = null
        sharedWebPageFetcher = null
        sharedSearchHttpClient?.close()
        sharedSearchHttpClient = null
        sharedPublicPageHttpClient?.close()
        sharedPublicPageHttpClient = null
    }

    fun release() {
        providerAvailabilityObserverJob?.cancel()
        providerAvailabilityObserverJob = null
        customProfileAvailabilityObserverJob?.cancel()
        customProfileAvailabilityObserverJob = null
        clearAllCachedExecutors()
        tinyModel?.close()
        tinyModel = null
        runCatching { sharedTinyModelLocalBridge?.close() }
        sharedTinyModelLocalBridge = null
        Asr.release()
        ProotSearXngManager.stopImmediate()
        synchronized(this) {
            releaseSearchRuntimeLocked()
        }
        ProotLinuxAgentLifecycleManager.default.disconnectDedicatedTerminal()
        ProotVtfxTerminalManager.release()
        TermuxProotRuntime.disconnectPersistentConnection()
        activeMemoryRuntime?.close()
        activeMemoryRuntime = null
        ShizukuManager.release()
    }
}
