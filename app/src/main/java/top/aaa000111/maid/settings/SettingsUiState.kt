package top.aaa000111.maid.settings

import androidx.annotation.StringRes
import top.aaa000111.maid.androidtool.AndroidPrivilege
import top.aaa000111.maid.androidtool.PrivilegeOverview
import top.aaa000111.maid.androidtool.ScreenCaptureResult
import top.aaa000111.maid.proot.RootfsArchiveStatus
import top.aaa000111.maid.provider.ChatGptAuthState
import top.aaa000111.maid.provider.CustomProviderProfile
import top.aaa000111.maid.provider.ImageGenModelSelection
import top.aaa000111.maid.provider.LlmModelOption
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.ModelConfigRepository
import top.aaa000111.maid.provider.ModelGroups
import top.aaa000111.maid.provider.ModelProviderTarget
import top.aaa000111.maid.provider.ModelRole
import top.aaa000111.maid.provider.ProviderAvailability
import top.aaa000111.maid.provider.RoleModelSelection
import top.aaa000111.maid.search.ProotSearXngStatus
import top.aaa000111.maid.search.SearchEngineAvailability
import top.aaa000111.maid.search.SearchSettingsConfig
import top.aaa000111.maid.tinymodel.TinyModelConfig
import top.aaa000111.maid.tinymodel.TinyModelConfigRepository
import top.aaa000111.maid.tinymodel.TinyModelOption
import top.aaa000111.maid.tinymodel.TinyModelSelection
import top.aaa000111.maid.tinymodel.TinyModelState

data class SettingsUiState(
    val selectedProvider: LlmProvider = LlmProvider.OPENAI,
    val inputText: String = "",
    @param:StringRes val inputErrorRes: Int? = null,
    val customBaseUrlInput: String = "",
    val savedCustomBaseUrl: String = "",
    val customProfiles: List<CustomProviderProfile> = listOf(
        CustomProviderProfile(
            id = CustomProviderProfile.DEFAULT_ID,
            name = ModelConfigRepository.DEFAULT_CUSTOM_PROFILE_NAME,
        ),
    ),
    val selectedCustomProfileId: String = CustomProviderProfile.DEFAULT_ID,
    val customProfileNameInput: String = ModelConfigRepository.DEFAULT_CUSTOM_PROFILE_NAME,
    val customProfileStoredKeys: Map<String, String?> = emptyMap(),
    val storedKeys: Map<LlmProvider, String?> = emptyMap(),
    val providerAvailability: Map<LlmProvider, ProviderAvailability> = emptyMap(),
    val chatGptAuthState: ChatGptAuthState = ChatGptAuthState(),
    val isBusy: Boolean = false,
    val isLoaded: Boolean = false,
    val modelGroups: ModelGroups = ModelGroups(),
    val isCreatingModelGroup: Boolean = false,
    val savedModelConfigs: Map<ModelRole, RoleModelSelection> = emptyMap(),
    val draftModelConfigs: Map<ModelRole, RoleModelSelection> = emptyMap(),
    val remoteModelsByProvider: Map<String, List<LlmModelOption>> = emptyMap(),
    val loadingModelProviders: Set<String> = emptySet(),
    val modelFetchErrors: Map<String, String> = emptyMap(),
    val isSavingModels: Boolean = false,
    val imageGenModelSelection: ImageGenModelSelection = ImageGenModelSelection(),
    val draftImageGenModelSelection: ImageGenModelSelection = ImageGenModelSelection(),
    val personaPresets: List<PersonaPreset> = emptyList(),
    val isScanningPersonas: Boolean = false,
    val savedPersonaConfig: PersonaConfig = PersonaConfig(),
    val draftSelectedPresetId: String? = null,
    val draftPersonaText: String = "",
    val isSavingPersona: Boolean = false,
    val privilegeOverview: PrivilegeOverview = PrivilegeOverview(),
    val unlockedToolSetCount: Int = 0,
    val totalToolSetCount: Int = 10,
    val requestingPrivilege: AndroidPrivilege? = null,
    val hasCheckedRoot: Boolean = false,
    val isCapturingScreenshot: Boolean = false,
    val lastScreenshotResult: ScreenCaptureResult? = null,
    val lastScreenshotError: String? = null,
    val safetyConfig: ModelSafetyConfig = ModelSafetyConfig.DEFAULT,
    val savedAgentStepConfig: AgentStepConfig = AgentStepConfig.DEFAULT,
    val draftChatStepInput: String = AgentStepConfig.DEFAULT_CHAT_MAX_ITERATIONS.toString(),
    val draftPlannerStepInput: String = AgentStepConfig.DEFAULT_PLANNER_MAX_ITERATIONS_PER_CHECKPOINT.toString(),
    val draftPlannerCheckpointInput: String = AgentStepConfig.DEFAULT_PLANNER_MAX_CHECKPOINTS.toString(),
    val draftDeviceActionStepInput: String = AgentStepConfig.DEFAULT_DEVICE_ACTION_MAX_ITERATIONS.toString(),
    val isSavingAgentSteps: Boolean = false,
    val rootfsArchiveStatus: RootfsArchiveStatus = RootfsArchiveStatus(),
    val tinyModelOptions: List<TinyModelOption> = emptyList(),
    val tinyModelSelection: TinyModelSelection = TinyModelSelection(),
    val tinyModelRuntimeState: TinyModelState = TinyModelState.Uninitialized,
    val isScanningTinyModels: Boolean = false,
    val isImportingTinyModel: Boolean = false,
    val searchSettingsConfig: SearchSettingsConfig = SearchSettingsConfig(),
    val prootSearxngStatus: ProotSearXngStatus = ProotSearXngStatus(),
    val engineAvailabilityList: List<SearchEngineAvailability> = emptyList(),
    val isProbingSearchEngines: Boolean = false,
) {
    val searxngBaseUrl: String
        get() = searchSettingsConfig.searxngBaseUrl

    val currentStoredKey: String?
        get() = if (selectedProvider == LlmProvider.CUSTOM) {
            customProfileStoredKeys[selectedCustomProfileId]
                ?: if (selectedCustomProfileId == CustomProviderProfile.DEFAULT_ID) {
                    storedKeys[LlmProvider.CUSTOM]
                } else {
                    null
                }
        } else {
            storedKeys[selectedProvider]
        }

    val hasStoredKeyForSelected: Boolean
        get() = !currentStoredKey.isNullOrBlank()

    val canDeleteSelectedCustomProfile: Boolean
        get() = selectedProvider == LlmProvider.CUSTOM &&
            selectedCustomProfileId != CustomProviderProfile.DEFAULT_ID &&
            customProfiles.any { it.normalizedId == selectedCustomProfileId }

    /** 仅包含在「API Key 管理」中已保存密钥的服务商 */
    val configuredApiKeyProviders: List<LlmProvider>
        get() = LlmProvider.apiKeyProviders.filter { provider ->
            if (provider == LlmProvider.CUSTOM) {
                customProfileStoredKeys.values.any { !it.isNullOrBlank() } ||
                    !storedKeys[LlmProvider.CUSTOM].isNullOrBlank()
            } else {
                !storedKeys[provider].isNullOrBlank()
            }
        }

    /** 「模型选择」界面中所有已就绪的具体服务商目标（展开全部已配置的自定义端点档案 + 内置与 OAuth 服务商） */
    val configuredModelTargets: List<ModelProviderTarget>
        get() = buildList {
            LlmProvider.modelSelectionProviders.forEach { provider ->
                if (provider == LlmProvider.CUSTOM) {
                    customProfiles.forEach { profile ->
                        val profileKey = customProfileStoredKeys[profile.normalizedId]
                            ?: if (profile.normalizedId == CustomProviderProfile.DEFAULT_ID) {
                                storedKeys[LlmProvider.CUSTOM]
                            } else {
                                null
                            }
                        if (!profileKey.isNullOrBlank()) {
                            add(
                                ModelProviderTarget(
                                    provider = LlmProvider.CUSTOM,
                                    customProviderId = profile.normalizedId,
                                    customDisplayName = profile.normalizedName,
                                ),
                            )
                        }
                    }
                } else {
                    val isReady = providerAvailability[provider]?.isReady ?: run {
                        if (provider.usesApiKey) {
                            !storedKeys[provider].isNullOrBlank()
                        } else {
                            provider == LlmProvider.CHATGPT && chatGptAuthState.isPlanUsageReady
                        }
                    }
                    if (isReady) {
                        add(ModelProviderTarget(provider = provider))
                    }
                }
            }
        }

    /** 「模型选择」界面中所有已就绪的服务商枚举列表 */
    val configuredModelProviders: List<LlmProvider>
        get() = configuredModelTargets.map { it.provider }.distinct()

    val configuredProviders: List<LlmProvider>
        get() = configuredModelProviders

    val configuredModelCount: Int
        get() = ModelRole.entries.count { savedModelConfigs[it]?.isComplete == true }

    val selectedTinyModelOption: TinyModelOption?
        get() = TinyModelConfigRepository.resolveSelectedOption(
            selection = tinyModelSelection,
            availableOptions = tinyModelOptions,
        )

    val effectiveTinyModelConfig: TinyModelConfig
        get() = TinyModelConfigRepository.resolveEffectiveConfig(
            selection = tinyModelSelection,
            availableOptions = tinyModelOptions,
        )
}

internal data class CustomProfilesSnapshot(
    val profiles: List<CustomProviderProfile>,
    val selectedProfileId: String,
    val profileNameInput: String,
    val customBaseUrlInput: String,
    val savedCustomBaseUrl: String,
    val profileKeys: Map<String, String?>,
)

internal data class LlmFormState(
    val selectedProvider: LlmProvider,
    val inputText: String,
    val inputErrorRes: Int?,
    val custom: CustomProfilesSnapshot,
    val storedKeys: Map<LlmProvider, String?>,
    val providerAvailability: Map<LlmProvider, ProviderAvailability>,
    val chatGptAuthState: ChatGptAuthState,
    val isBusy: Boolean,
)

internal data class ModelSectionState(
    val groups: ModelGroups,
    val isCreatingGroup: Boolean,
    val savedConfigs: Map<ModelRole, RoleModelSelection>,
    val draftConfigs: Map<ModelRole, RoleModelSelection>,
    val remoteModelsByProvider: Map<String, List<LlmModelOption>>,
    val loadingModelProviders: Set<String>,
    val modelFetchErrors: Map<String, String>,
    val isSavingModels: Boolean,
    val imageGenModelSelection: ImageGenModelSelection,
    val draftImageGenModelSelection: ImageGenModelSelection,
)

internal data class SearchSectionState(
    val config: SearchSettingsConfig = SearchSettingsConfig(),
    val prootStatus: ProotSearXngStatus = ProotSearXngStatus(),
    val engineAvailability: List<SearchEngineAvailability> = emptyList(),
    val isProbing: Boolean = false,
)

internal data class TinyModelSectionState(
    val options: List<TinyModelOption> = emptyList(),
    val selection: TinyModelSelection = TinyModelSelection(),
    val runtimeState: TinyModelState = TinyModelState.Uninitialized,
    val isScanning: Boolean = false,
    val isImporting: Boolean = false,
    val search: SearchSectionState = SearchSectionState(),
)

internal data class PrivilegeSectionState(
    val overview: PrivilegeOverview,
    val requestingPrivilege: AndroidPrivilege?,
    val hasCheckedRoot: Boolean,
    val isCapturingScreenshot: Boolean,
    val lastScreenshotResult: ScreenCaptureResult?,
    val lastScreenshotError: String?,
)

internal data class PersonaSectionState(
    val presets: List<PersonaPreset>,
    val isScanning: Boolean,
    val savedConfig: PersonaConfig,
    val draftSelectedPresetId: String?,
    val draftPersonaText: String,
    val isSaving: Boolean,
)

internal data class SecurityAndAgentStepState(
    val safetyConfig: ModelSafetyConfig,
    val savedAgentStepConfig: AgentStepConfig,
    val draftChatStepInput: String,
    val draftPlannerStepInput: String,
    val draftPlannerCheckpointInput: String,
    val draftDeviceActionStepInput: String,
    val isSavingAgentSteps: Boolean,
    val rootfsArchiveStatus: RootfsArchiveStatus = RootfsArchiveStatus(),
    val tinyModel: TinyModelSectionState = TinyModelSectionState(),
)

internal data class AgentStepDraftSnapshot(
    val chatInput: String,
    val plannerStepInput: String,
    val plannerCheckpointInput: String,
    val deviceInput: String,
    val isSaving: Boolean,
)
