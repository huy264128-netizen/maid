package top.aaa000111.maid.settings

import android.content.res.Configuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import top.aaa000111.maid.androidtool.AndroidPrivilege
import top.aaa000111.maid.androidtool.PrivilegeOverview
import top.aaa000111.maid.androidtool.ScreenCaptureResult
import top.aaa000111.maid.provider.LlmModelOption
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.ModelProviderTarget
import top.aaa000111.maid.provider.ModelRole
import top.aaa000111.maid.provider.RoleModelSelection
import top.aaa000111.maid.search.ProotSearXngPhase
import top.aaa000111.maid.search.ProotSearXngStatus
import top.aaa000111.maid.search.SearchEngineAvailability
import top.aaa000111.maid.search.SearchEngineCategory
import top.aaa000111.maid.search.SearchSettingsConfig
import top.aaa000111.maid.shizuku.ShizukuServerInfo
import top.aaa000111.maid.shizuku.ShizukuStatus
import top.aaa000111.maid.tinymodel.TinyModelCatalog
import top.aaa000111.maid.tinymodel.TinyModelOption
import top.aaa000111.maid.tinymodel.TinyModelSelection
import top.aaa000111.maid.tinymodel.TinyModelSourceType
import top.aaa000111.maid.tinymodel.TinyModelState
import top.aaa000111.maid.ui.theme.MaidTheme

@Preview(showBackground = true, name = "Settings Home - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Settings Home - Dark")
@Composable
private fun SettingsHomePreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.HOME,
            uiState = SettingsUiState(
                selectedProvider = LlmProvider.OPENAI,
                storedKeys = mapOf(
                    LlmProvider.OPENAI to "sk-proj-1234567890abcdef",
                    LlmProvider.DEEPSEEK to "sk-deepseek-99998888",
                ),
                savedModelConfigs = mapOf(
                    ModelRole.FAST_CHEAP to RoleModelSelection(LlmProvider.OPENAI, "gpt-4o-mini"),
                    ModelRole.COMPLEX_PLANNING to RoleModelSelection(LlmProvider.OPENAI, "gpt-5"),
                ),
                isLoaded = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "LLM Keys - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "LLM Keys - Dark")
@Composable
private fun LlmKeysScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.LLM_KEYS,
            uiState = SettingsUiState(
                selectedProvider = LlmProvider.OPENAI,
                inputText = "sk-proj-1234567890abcdef",
                storedKeys = mapOf(
                    LlmProvider.OPENAI to "sk-proj-1234567890abcdef",
                    LlmProvider.DEEPSEEK to "sk-deepseek-99998888",
                ),
                isLoaded = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "Model Selection - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Model Selection - Dark")
@Composable
private fun ModelSelectionScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.MODEL_CONFIG,
            uiState = SettingsUiState(
                storedKeys = mapOf(
                    LlmProvider.OPENAI to "sk-proj-1234567890abcdef",
                    LlmProvider.ANTHROPIC to "sk-ant-example",
                    LlmProvider.GEMINI to "AIzaSyExampleKey",
                ),
                remoteModelsByProvider = mapOf(
                    ModelProviderTarget.providerCacheKey(LlmProvider.OPENAI) to listOf(
                        LlmModelOption(LlmProvider.OPENAI, "gpt-4o-mini"),
                        LlmModelOption(LlmProvider.OPENAI, "gpt-5"),
                    ),
                    ModelProviderTarget.providerCacheKey(LlmProvider.GEMINI) to listOf(
                        LlmModelOption(LlmProvider.GEMINI, "gemini-2.5-flash", "Gemini 2.5 Flash"),
                    ),
                ),
                loadingModelProviders = setOf(ModelProviderTarget.providerCacheKey(LlmProvider.ANTHROPIC)),
                draftModelConfigs = mapOf(
                    ModelRole.FAST_CHEAP to RoleModelSelection(LlmProvider.OPENAI, "gpt-4o-mini"),
                    ModelRole.COMPLEX_PLANNING to RoleModelSelection(LlmProvider.ANTHROPIC, null),
                    ModelRole.FAST_VISION to RoleModelSelection(LlmProvider.GEMINI, "gemini-2.5-flash"),
                    ModelRole.COMPLEX_VISION to RoleModelSelection(),
                ),
                isLoaded = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "Model Selection Empty - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Model Selection Empty - Dark")
@Composable
private fun ModelSelectionEmptyScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.MODEL_CONFIG,
            uiState = SettingsUiState(
                storedKeys = emptyMap(),
                isLoaded = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "Persona - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Persona - Dark")
@Composable
private fun PersonaScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.PERSONA,
            uiState = SettingsUiState(
                isLoaded = true,
                personaPresets = listOf(
                    PersonaPreset(
                        id = "gentle_maid.md",
                        name = "gentle_maid",
                        assetPath = "persona/gentle_maid.md",
                        content = "你是一位温柔体贴、说话轻声细语的女仆助手。",
                    ),
                    PersonaPreset(
                        id = "concise_partner.txt",
                        name = "concise_partner",
                        assetPath = "persona/concise_partner.txt",
                        content = "语气干练直接，性格冷静可靠。",
                    ),
                ),
                draftSelectedPresetId = "gentle_maid.md",
                draftPersonaText = "你是一位温柔体贴、说话轻声细语的女仆助手。",
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "Privileges - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Privileges - Dark")
@Composable
private fun PrivilegesScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.PRIVILEGES,
            uiState = SettingsUiState(
                isLoaded = true,
                unlockedToolSetCount = 5,
                totalToolSetCount = 10,
                privilegeOverview = PrivilegeOverview(
                    shizukuStatus = ShizukuStatus(
                        isManagerInstalled = true,
                        isBinderAlive = true,
                        permissionGranted = true,
                        serverInfo = ShizukuServerInfo(
                            uid = 2000,
                            apiVersion = 13,
                            latestSupportedVersion = 13,
                            seLinuxContext = "u:r:shell:s0",
                            isPreV11 = false,
                        ),
                    ),
                    accessibilityConnected = true,
                    accessibilityEnabled = true,
                    availablePrivileges = setOf(
                        AndroidPrivilege.SHIZUKU,
                        AndroidPrivilege.ACCESSIBILITY,
                    ),
                ),
                lastScreenshotResult = ScreenCaptureResult(
                    filePath = "cache/screenshots/shot_1.jpg",
                    mimeType = "image/jpeg",
                    width = 720,
                    height = 1280,
                    byteSize = 184_320L,
                    backend = "accessibility",
                ),
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "Model Safety - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Model Safety - Dark")
@Composable
private fun ModelSafetyScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.MODEL_SAFETY,
            uiState = SettingsUiState(
                safetyConfig = ModelSafetyConfig.BALANCED,
                isLoaded = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "Agent Steps - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Agent Steps - Dark")
@Composable
private fun AgentStepsScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.AGENT_STEPS,
            uiState = SettingsUiState(
                savedAgentStepConfig = AgentStepConfig.DEFAULT,
                isLoaded = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "TinyModel Selection - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "TinyModel Selection - Dark")
@Composable
private fun TinyModelSelectionScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.TINY_MODEL,
            uiState = SettingsUiState(
                isLoaded = true,
                tinyModelOptions = listOf(
                    TinyModelOption(
                        spec = TinyModelCatalog.LFM2_5_350M_ABLITERATED_INT4,
                        sourceType = TinyModelSourceType.BUNDLED_ASSET,
                        sourceLocation = "assets/models/LFM2.5-350M-abliterated_int4.litertlm",
                        sizeBytes = 248_500_000L,
                        isExtracted = true,
                    ),
                ),
                tinyModelSelection = TinyModelSelection(
                    selectedModelId = TinyModelCatalog.LFM2_5_350M_ABLITERATED_INT4.id,
                    selectedAssetPath = TinyModelCatalog.LFM2_5_350M_ABLITERATED_INT4.assetPath,
                ),
                tinyModelRuntimeState = TinyModelState.Uninitialized,
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "Acknowledgements - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Acknowledgements - Dark")
@Composable
private fun AcknowledgementsScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.ACKNOWLEDGEMENTS,
            uiState = SettingsUiState(isLoaded = true),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}

@Preview(showBackground = true, name = "Search Settings PRoot - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "Search Settings PRoot - Dark")
@Composable
private fun SearchSettingsScreenPreview() {
    MaidTheme(dynamicColor = false) {
        SettingsScreenContent(
            currentDestination = SettingsDestination.SEARCH_SETTINGS,
            uiState = SettingsUiState(
                isLoaded = true,
                searchSettingsConfig = SearchSettingsConfig(),
                prootSearxngStatus = ProotSearXngStatus(
                    isProotAvailable = true,
                    isInstalled = true,
                    isRunning = false,
                    port = 8888,
                    phase = ProotSearXngPhase.IDLE,
                    message = "已安装，当前未运行（零内存占用）",
                ),
                engineAvailabilityList = listOf(
                    SearchEngineAvailability(
                        engineId = "searxng",
                        displayName = "SearXNG",
                        category = SearchEngineCategory.GENERAL_WEB,
                        available = false,
                        latencyMs = 0L,
                        reason = "当前未启动",
                    ),
                    SearchEngineAvailability(
                        engineId = "duckduckgo",
                        displayName = "DuckDuckGo",
                        category = SearchEngineCategory.GENERAL_WEB,
                        available = true,
                        latencyMs = 210L,
                        reason = "OK",
                    ),
                    SearchEngineAvailability(
                        engineId = "arxiv",
                        displayName = "arXiv",
                        category = SearchEngineCategory.ACADEMIC,
                        available = true,
                        latencyMs = 145L,
                        reason = "OK",
                    ),
                ),
            ),
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}
