package top.aaa000111.maid.settings

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import top.aaa000111.maid.R
import top.aaa000111.maid.androidtool.AndroidPrivilege
import top.aaa000111.maid.provider.ChatGptAuthStatus
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.ModelProviderTarget
import top.aaa000111.maid.provider.ModelReasoningEffort
import top.aaa000111.maid.provider.ModelRole
import top.aaa000111.maid.tinymodel.TinyModelBackendPreference
import top.aaa000111.maid.tinymodel.TinyModelOption

enum class SettingsDestination {
    HOME,
    LLM_KEYS,
    CHATGPT_AUTH,
    MODEL_CONFIG,
    TINY_MODEL,
    SEARCH_SETTINGS,
    AGENT_STEPS,
    PERSONA,
    PRIVILEGES,
    MODEL_SAFETY,
    CLEAR_DATA,
    ACKNOWLEDGEMENTS,
}

data class SettingsNavigationActions(
    val onNavigateBack: () -> Unit = {},
    val onOpenLlmKeys: () -> Unit = {},
    val onOpenChatGptAuth: () -> Unit = {},
    val onOpenModelConfig: () -> Unit = {},
    val onOpenTinyModel: () -> Unit = {},
    val onOpenSearchSettings: () -> Unit = {},
    val onOpenAgentSteps: () -> Unit = {},
    val onOpenPersona: () -> Unit = {},
    val onOpenPrivileges: () -> Unit = {},
    val onOpenModelSafety: () -> Unit = {},
    val onOpenClearData: () -> Unit = {},
    val onOpenAcknowledgements: () -> Unit = {},
)

data class SettingsLlmAndAuthActions(
    val onSelectProvider: (LlmProvider) -> Unit = {},
    val onInputChanged: (String) -> Unit = {},
    val onCustomBaseUrlChanged: (String) -> Unit = {},
    val onSelectCustomProfile: (String) -> Unit = {},
    val onStartAddCustomProfile: () -> Unit = {},
    val onCustomProfileNameChanged: (String) -> Unit = {},
    val onDeleteCustomProfile: () -> Unit = {},
    val onSaveApiKey: () -> Unit = {},
    val onClearApiKey: () -> Unit = {},
    val onStartChatGptSignIn: (Boolean) -> Unit = {},
    val onCancelChatGptSignIn: () -> Unit = {},
    val onRefreshChatGptToken: () -> Unit = {},
    val onSignOutChatGpt: () -> Unit = {},
)

data class SettingsModelActions(
    val onSelectModelProvider: (ModelRole, ModelProviderTarget?) -> Unit = { _, _ -> },
    val onSelectModelId: (ModelRole, String) -> Unit = { _, _ -> },
    val onSelectImageGenProvider: (ModelProviderTarget?) -> Unit = {},
    val onImageGenModelIdChanged: (String) -> Unit = {},
    val onSelectReasoningEffort: (ModelRole, ModelReasoningEffort) -> Unit = { _, _ -> },
    val onLoadProviderModels: (LlmProvider, String?) -> Unit = { _, _ -> },
    val onRefreshProviderModels: (LlmProvider, String?) -> Unit = { _, _ -> },
    val onSaveModelConfigs: () -> Unit = {},
    val onSaveModelGroup: (String) -> Unit = {},
    val onCreateModelGroup: () -> Unit = {},
    val onActivateModelGroup: (String) -> Unit = {},
    val onClearAllModelConfigs: () -> Unit = {},
    val onRefreshTinyModels: () -> Unit = {},
    val onSelectTinyModel: (TinyModelOption) -> Unit = {},
    val onSelectTinyModelBackend: (TinyModelBackendPreference) -> Unit = {},
    val onImportTinyModel: (String) -> Unit = {},
    val onDeleteImportedTinyModel: (TinyModelOption) -> Unit = {},
    val onPreloadTinyModel: () -> Unit = {},
    val onUnloadTinyModel: () -> Unit = {},
)

data class SettingsAgentAndPersonaActions(
    val onToggleVoiceCleanup: (Boolean) -> Unit = {},
    val onToggleCrossChatMemory: (Boolean) -> Unit = {},
    val onSelectModelOutputDisplayMode: (ModelOutputDisplayMode) -> Unit = {},
    val onChatStepInputChanged: (String) -> Unit = {},
    val onPlannerStepInputChanged: (String) -> Unit = {},
    val onPlannerCheckpointInputChanged: (String) -> Unit = {},
    val onDeviceActionStepInputChanged: (String) -> Unit = {},
    val onSaveAgentStepConfigs: () -> Unit = {},
    val onResetAgentStepConfigs: () -> Unit = {},
    val onRefreshPersonaPresets: () -> Unit = {},
    val onSelectPersonaPreset: (PersonaPreset) -> Unit = {},
    val onAddPersonaPreset: (String, String) -> Unit = { _, _ -> },
    val onDeletePersonaPreset: (PersonaPreset) -> Unit = {},
    val onPersonaTextChanged: (String) -> Unit = {},
    val onSavePersona: () -> Unit = {},
    val onClearPersona: () -> Unit = {},
)

data class SettingsSystemActions(
    val onRefreshPrivileges: () -> Unit = {},
    val onRequestPrivilege: (AndroidPrivilege) -> Unit = {},
    val onCaptureTestScreenshot: () -> Unit = {},
    val onApplySafetyLevel: (ModelSafetyLevel) -> Unit = {},
    val onUpdateSafetyConfig: ((ModelSafetyConfig) -> ModelSafetyConfig) -> Unit = {},
    val onResetSafetyConfig: () -> Unit = {},
    val onRefreshProotSearxngStatus: () -> Unit = {},
    val onPrepareSearch: () -> Unit = {},
    val onProbeAllSearchEngines: () -> Unit = {},
    val onClearChatRecordsData: () -> Unit = {},
    val onClearAllApiKeysData: () -> Unit = {},
    val onClearChatGptSessionData: () -> Unit = {},
    val onResetRootfsData: () -> Unit = {},
    val onImportRootfsArchive: (String) -> Unit = {},
    val onClearCustomRootfsArchive: () -> Unit = {},
    val onClearSelectedData: (Boolean, Boolean, Boolean, Boolean) -> Unit = { _, _, _, _ -> },
)

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onNavigateBack: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val voiceCleanupEnabled by viewModel.voiceCleanupEnabled.collectAsStateWithLifecycle(initialValue = false)
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var currentDestination by rememberSaveable { mutableStateOf(SettingsDestination.HOME) }

    LaunchedEffect(viewModel, resources) {
        viewModel.snackbarMessages.collect { messageRes ->
            snackbarHostState.showSnackbar(resources.getString(messageRes))
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.statusMessages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(viewModel, context) {
        viewModel.externalAuthUrls.collect { authUrl ->
            val uri = authUrl.toUri()
            val launched = runCatching {
                CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .build()
                    .launchUrl(context, uri)
            }.isSuccess || runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri))
            }.isSuccess
            if (!launched) {
                viewModel.onChatGptBrowserLaunchFailed()
            }
        }
    }

    val checkRootOnResume by rememberUpdatedState(uiState.hasCheckedRoot)

    DisposableEffect(lifecycleOwner, currentDestination) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPrivileges(checkRoot = checkRootOnResume)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val handleBackFromDestination = {
        when (currentDestination) {
            SettingsDestination.MODEL_CONFIG -> viewModel.resetDraftModelConfigsToSaved()
            SettingsDestination.AGENT_STEPS -> viewModel.resetDraftAgentStepsToSaved()
            SettingsDestination.PERSONA -> viewModel.resetDraftPersonaToSaved()
            else -> Unit
        }
        currentDestination = SettingsDestination.HOME
    }

    BackHandler(enabled = currentDestination != SettingsDestination.HOME) {
        handleBackFromDestination()
    }

    val navigationActions = SettingsNavigationActions(
        onNavigateBack = {
            if (currentDestination == SettingsDestination.HOME) {
                onNavigateBack()
            } else {
                handleBackFromDestination()
            }
        },
        onOpenLlmKeys = { currentDestination = SettingsDestination.LLM_KEYS },
        onOpenChatGptAuth = { currentDestination = SettingsDestination.CHATGPT_AUTH },
        onOpenModelConfig = {
            viewModel.resetDraftModelConfigsToSaved()
            currentDestination = SettingsDestination.MODEL_CONFIG
        },
        onOpenTinyModel = {
            viewModel.refreshTinyModels()
            currentDestination = SettingsDestination.TINY_MODEL
        },
        onOpenSearchSettings = {
            viewModel.refreshProotSearxngStatus()
            currentDestination = SettingsDestination.SEARCH_SETTINGS
        },
        onOpenAgentSteps = {
            viewModel.resetDraftAgentStepsToSaved()
            currentDestination = SettingsDestination.AGENT_STEPS
        },
        onOpenPersona = {
            viewModel.resetDraftPersonaToSaved()
            viewModel.refreshPersonaPresets()
            currentDestination = SettingsDestination.PERSONA
        },
        onOpenPrivileges = {
            viewModel.refreshPrivileges(checkRoot = false)
            currentDestination = SettingsDestination.PRIVILEGES
        },
        onOpenModelSafety = { currentDestination = SettingsDestination.MODEL_SAFETY },
        onOpenClearData = {
            viewModel.refreshRootfsArchiveStatus()
            currentDestination = SettingsDestination.CLEAR_DATA
        },
        onOpenAcknowledgements = { currentDestination = SettingsDestination.ACKNOWLEDGEMENTS },
    )

    val llmAndAuthActions = SettingsLlmAndAuthActions(
        onSelectProvider = viewModel::selectProvider,
        onInputChanged = viewModel::onInputChanged,
        onCustomBaseUrlChanged = viewModel::onCustomBaseUrlChanged,
        onSelectCustomProfile = viewModel::selectCustomProfile,
        onStartAddCustomProfile = viewModel::startAddCustomProfile,
        onCustomProfileNameChanged = viewModel::onCustomProfileNameChanged,
        onDeleteCustomProfile = viewModel::deleteSelectedCustomProfile,
        onSaveApiKey = viewModel::saveApiKey,
        onClearApiKey = viewModel::clearApiKey,
        onStartChatGptSignIn = viewModel::startChatGptSignIn,
        onCancelChatGptSignIn = viewModel::cancelChatGptSignIn,
        onRefreshChatGptToken = viewModel::refreshChatGptToken,
        onSignOutChatGpt = viewModel::signOutChatGpt,
    )

    val modelActions = SettingsModelActions(
        onSelectModelProvider = viewModel::onSelectModelProvider,
        onSelectModelId = viewModel::onSelectModelId,
        onSelectImageGenProvider = viewModel::onSelectImageGenProvider,
        onImageGenModelIdChanged = viewModel::onImageGenModelIdChanged,
        onSelectReasoningEffort = viewModel::onSelectReasoningEffort,
        onLoadProviderModels = { provider, customId ->
            viewModel.fetchModelsForProvider(provider, customId, forceRefresh = false)
        },
        onRefreshProviderModels = { provider, customId ->
            viewModel.fetchModelsForProvider(provider, customId, forceRefresh = true)
        },
        onSaveModelConfigs = { viewModel.saveModelConfigs() },
        onSaveModelGroup = { viewModel.saveModelConfigs(it) },
        onCreateModelGroup = viewModel::beginNewModelGroup,
        onActivateModelGroup = viewModel::activateModelGroup,
        onClearAllModelConfigs = viewModel::clearAllModelConfigs,
        onRefreshTinyModels = viewModel::refreshTinyModels,
        onSelectTinyModel = viewModel::selectTinyModel,
        onSelectTinyModelBackend = viewModel::selectTinyModelBackend,
        onImportTinyModel = viewModel::importTinyModel,
        onDeleteImportedTinyModel = viewModel::deleteImportedTinyModel,
        onPreloadTinyModel = viewModel::preloadTinyModel,
        onUnloadTinyModel = viewModel::unloadTinyModel,
    )

    val agentAndPersonaActions = SettingsAgentAndPersonaActions(
        onToggleVoiceCleanup = viewModel::setVoiceCleanupEnabled,
        onToggleCrossChatMemory = viewModel::setCrossChatMemoryEnabled,
        onSelectModelOutputDisplayMode = viewModel::setModelOutputDisplayMode,
        onChatStepInputChanged = viewModel::onChatStepInputChanged,
        onPlannerStepInputChanged = viewModel::onPlannerStepInputChanged,
        onPlannerCheckpointInputChanged = viewModel::onPlannerCheckpointInputChanged,
        onDeviceActionStepInputChanged = viewModel::onDeviceActionStepInputChanged,
        onSaveAgentStepConfigs = viewModel::saveAgentStepConfigs,
        onResetAgentStepConfigs = viewModel::resetAgentStepConfigs,
        onRefreshPersonaPresets = viewModel::refreshPersonaPresets,
        onSelectPersonaPreset = viewModel::onSelectPersonaPreset,
        onAddPersonaPreset = viewModel::addCustomPersona,
        onDeletePersonaPreset = viewModel::deleteCustomPersona,
        onPersonaTextChanged = viewModel::onPersonaTextChanged,
        onSavePersona = viewModel::savePersona,
        onClearPersona = viewModel::clearPersona,
    )

    val systemActions = SettingsSystemActions(
        onRefreshPrivileges = { viewModel.refreshPrivileges(checkRoot = true) },
        onRequestPrivilege = viewModel::requestPrivilege,
        onCaptureTestScreenshot = viewModel::captureTestScreenshot,
        onApplySafetyLevel = viewModel::applySafetyLevel,
        onUpdateSafetyConfig = viewModel::updateSafetyConfig,
        onResetSafetyConfig = viewModel::resetSafetyConfig,
        onRefreshProotSearxngStatus = viewModel::refreshProotSearxngStatus,
        onPrepareSearch = viewModel::prepareSearch,
        onProbeAllSearchEngines = viewModel::probeAllSearchEngines,
        onClearChatRecordsData = viewModel::clearChatRecordsData,
        onClearAllApiKeysData = viewModel::clearAllApiKeysData,
        onClearChatGptSessionData = viewModel::clearChatGptSessionData,
        onResetRootfsData = viewModel::resetRootfsData,
        onImportRootfsArchive = viewModel::importCustomRootfsArchive,
        onClearCustomRootfsArchive = viewModel::clearCustomRootfsArchive,
        onClearSelectedData = viewModel::clearSelectedData,
    )

    SettingsScreenContent(
        currentDestination = currentDestination,
        uiState = uiState,
        snackbarHostState = snackbarHostState,
        voiceCleanupEnabled = voiceCleanupEnabled,
        navigationActions = navigationActions,
        llmAndAuthActions = llmAndAuthActions,
        modelActions = modelActions,
        agentAndPersonaActions = agentAndPersonaActions,
        systemActions = systemActions,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreenContent(
    currentDestination: SettingsDestination,
    uiState: SettingsUiState,
    snackbarHostState: SnackbarHostState,
    voiceCleanupEnabled: Boolean = false,
    navigationActions: SettingsNavigationActions = SettingsNavigationActions(),
    llmAndAuthActions: SettingsLlmAndAuthActions = SettingsLlmAndAuthActions(),
    modelActions: SettingsModelActions = SettingsModelActions(),
    agentAndPersonaActions: SettingsAgentAndPersonaActions = SettingsAgentAndPersonaActions(),
    systemActions: SettingsSystemActions = SettingsSystemActions(),
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    var showAddPersonaDialog by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = when (currentDestination) {
                            SettingsDestination.HOME -> stringResource(R.string.settings_title)
                            SettingsDestination.LLM_KEYS -> stringResource(R.string.settings_llm_entry_title)
                            SettingsDestination.CHATGPT_AUTH -> stringResource(R.string.settings_chatgpt_title)
                            SettingsDestination.MODEL_CONFIG -> stringResource(R.string.settings_model_config_title)
                            SettingsDestination.TINY_MODEL -> stringResource(R.string.settings_tiny_model_title)
                            SettingsDestination.SEARCH_SETTINGS -> stringResource(R.string.settings_search_title)
                            SettingsDestination.AGENT_STEPS -> stringResource(R.string.settings_agent_steps_title)
                            SettingsDestination.PERSONA -> stringResource(R.string.settings_persona_title)
                            SettingsDestination.PRIVILEGES -> stringResource(R.string.settings_privileges_title)
                            SettingsDestination.MODEL_SAFETY -> stringResource(R.string.settings_model_safety_title)
                            SettingsDestination.CLEAR_DATA -> stringResource(R.string.settings_clear_data_title)
                            SettingsDestination.ACKNOWLEDGEMENTS -> stringResource(R.string.settings_acknowledgements_title)
                        },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = navigationActions.onNavigateBack) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_back),
                            contentDescription = stringResource(R.string.settings_navigate_back),
                        )
                    }
                },
                actions = {
                    if (currentDestination == SettingsDestination.PRIVILEGES) {
                        TextButton(onClick = systemActions.onRefreshPrivileges) {
                            Text(stringResource(R.string.settings_privileges_refresh))
                        }
                    } else if (currentDestination == SettingsDestination.TINY_MODEL) {
                        TextButton(
                            onClick = modelActions.onRefreshTinyModels,
                            enabled = !uiState.isScanningTinyModels && !uiState.isImportingTinyModel,
                        ) {
                            Text(stringResource(R.string.settings_tiny_model_rescan))
                        }
                    } else if (currentDestination == SettingsDestination.SEARCH_SETTINGS) {
                        TextButton(onClick = systemActions.onRefreshProotSearxngStatus) {
                            Text(stringResource(R.string.settings_search_proot_action_refresh))
                        }
                    } else if (currentDestination == SettingsDestination.PERSONA) {
                        IconButton(
                            onClick = { showAddPersonaDialog = true },
                            enabled = !uiState.isSavingPersona,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_add),
                                contentDescription = stringResource(R.string.settings_persona_add),
                            )
                        }
                        TextButton(
                            onClick = agentAndPersonaActions.onRefreshPersonaPresets,
                            enabled = !uiState.isScanningPersonas,
                        ) {
                            Text(stringResource(R.string.settings_persona_presets_rescan))
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        AnimatedContent(
            targetState = currentDestination,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "settings_destination",
        ) { destination ->
            when (destination) {
                SettingsDestination.HOME -> {
                    SettingsHomeList(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        navigationActions = navigationActions,
                        voiceCleanupEnabled = voiceCleanupEnabled,
                        onToggleVoiceCleanup = agentAndPersonaActions.onToggleVoiceCleanup,
                        onToggleCrossChatMemory = agentAndPersonaActions.onToggleCrossChatMemory,
                        onSelectModelOutputDisplayMode = agentAndPersonaActions.onSelectModelOutputDisplayMode,
                    )
                }

                SettingsDestination.LLM_KEYS -> {
                    LlmKeyManagementContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onSelectProvider = llmAndAuthActions.onSelectProvider,
                        onInputChanged = llmAndAuthActions.onInputChanged,
                        onCustomBaseUrlChanged = llmAndAuthActions.onCustomBaseUrlChanged,
                        onSelectCustomProfile = llmAndAuthActions.onSelectCustomProfile,
                        onStartAddCustomProfile = llmAndAuthActions.onStartAddCustomProfile,
                        onCustomProfileNameChanged = llmAndAuthActions.onCustomProfileNameChanged,
                        onDeleteCustomProfile = llmAndAuthActions.onDeleteCustomProfile,
                        onSaveApiKey = llmAndAuthActions.onSaveApiKey,
                        onClearApiKey = llmAndAuthActions.onClearApiKey,
                    )
                }

                SettingsDestination.CHATGPT_AUTH -> {
                    ChatGptAuthContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onStartSignIn = llmAndAuthActions.onStartChatGptSignIn,
                        onCancelSignIn = llmAndAuthActions.onCancelChatGptSignIn,
                        onRefreshToken = llmAndAuthActions.onRefreshChatGptToken,
                        onSignOut = llmAndAuthActions.onSignOutChatGpt,
                        onOpenModelConfig = navigationActions.onOpenModelConfig,
                    )
                }

                SettingsDestination.MODEL_CONFIG -> {
                    ModelSelectionContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onOpenLlmKeys = navigationActions.onOpenLlmKeys,
                        onOpenChatGptAuth = navigationActions.onOpenChatGptAuth,
                        onSelectModelProvider = modelActions.onSelectModelProvider,
                        onSelectModelId = modelActions.onSelectModelId,
                        onSelectImageGenProvider = modelActions.onSelectImageGenProvider,
                        onImageGenModelIdChanged = modelActions.onImageGenModelIdChanged,
                        onSelectReasoningEffort = modelActions.onSelectReasoningEffort,
                        onRefreshProviderModels = modelActions.onRefreshProviderModels,
                        onLoadProviderModels = modelActions.onLoadProviderModels,
                        onSaveModelConfigs = modelActions.onSaveModelConfigs,
                        onSaveModelGroup = modelActions.onSaveModelGroup,
                        onCreateModelGroup = modelActions.onCreateModelGroup,
                        onActivateModelGroup = modelActions.onActivateModelGroup,
                        onClearAllModelConfigs = modelActions.onClearAllModelConfigs,
                    )
                }

                SettingsDestination.TINY_MODEL -> {
                    TinyModelSelectionContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onRefreshTinyModels = modelActions.onRefreshTinyModels,
                        onSelectTinyModel = modelActions.onSelectTinyModel,
                        onSelectTinyModelBackend = modelActions.onSelectTinyModelBackend,
                        onImportTinyModel = modelActions.onImportTinyModel,
                        onDeleteImportedTinyModel = modelActions.onDeleteImportedTinyModel,
                        onPreloadTinyModel = modelActions.onPreloadTinyModel,
                        onUnloadTinyModel = modelActions.onUnloadTinyModel,
                    )
                }

                SettingsDestination.SEARCH_SETTINGS -> {
                    SearchSettingsContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onPrepareSearch = systemActions.onPrepareSearch,
                        onProbeAllSearchEngines = systemActions.onProbeAllSearchEngines,
                    )
                }

                SettingsDestination.AGENT_STEPS -> {
                    AgentStepsContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onChatStepInputChanged = agentAndPersonaActions.onChatStepInputChanged,
                        onPlannerStepInputChanged = agentAndPersonaActions.onPlannerStepInputChanged,
                        onPlannerCheckpointInputChanged = agentAndPersonaActions.onPlannerCheckpointInputChanged,
                        onDeviceActionStepInputChanged = agentAndPersonaActions.onDeviceActionStepInputChanged,
                        onToggleCrossChatMemory = agentAndPersonaActions.onToggleCrossChatMemory,
                        onSaveAgentStepConfigs = agentAndPersonaActions.onSaveAgentStepConfigs,
                        onResetAgentStepConfigs = agentAndPersonaActions.onResetAgentStepConfigs,
                    )
                }

                SettingsDestination.PERSONA -> {
                    PersonaManagementContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onRefreshPersonaPresets = agentAndPersonaActions.onRefreshPersonaPresets,
                        onOpenAddPersonaDialog = { showAddPersonaDialog = true },
                        onSelectPersonaPreset = agentAndPersonaActions.onSelectPersonaPreset,
                        onDeletePersonaPreset = agentAndPersonaActions.onDeletePersonaPreset,
                        onPersonaTextChanged = agentAndPersonaActions.onPersonaTextChanged,
                        onSavePersona = agentAndPersonaActions.onSavePersona,
                        onClearPersona = agentAndPersonaActions.onClearPersona,
                    )
                }

                SettingsDestination.PRIVILEGES -> {
                    PrivilegeManagementContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onRequestPrivilege = systemActions.onRequestPrivilege,
                        onCaptureTestScreenshot = systemActions.onCaptureTestScreenshot,
                    )
                }

                SettingsDestination.MODEL_SAFETY -> {
                    ModelSafetyContent(
                        safetyConfig = uiState.safetyConfig,
                        contentPadding = innerPadding,
                        onApplySafetyLevel = systemActions.onApplySafetyLevel,
                        onUpdateSafetyConfig = systemActions.onUpdateSafetyConfig,
                        onResetSafetyConfig = systemActions.onResetSafetyConfig,
                    )
                }

                SettingsDestination.CLEAR_DATA -> {
                    ClearDataContent(
                        uiState = uiState,
                        contentPadding = innerPadding,
                        onClearChatRecordsData = systemActions.onClearChatRecordsData,
                        onClearAllApiKeysData = systemActions.onClearAllApiKeysData,
                        onClearChatGptSessionData = systemActions.onClearChatGptSessionData,
                        onResetRootfsData = systemActions.onResetRootfsData,
                        onImportRootfsArchive = systemActions.onImportRootfsArchive,
                        onClearCustomRootfsArchive = systemActions.onClearCustomRootfsArchive,
                        onClearSelectedData = systemActions.onClearSelectedData,
                    )
                }

                SettingsDestination.ACKNOWLEDGEMENTS -> {
                    AcknowledgementsContent(
                        contentPadding = innerPadding,
                    )
                }
            }
        }
    }

    if (showAddPersonaDialog) {
        AddPersonaDialog(
            onDismiss = { showAddPersonaDialog = false },
            onConfirm = { name, content ->
                showAddPersonaDialog = false
                agentAndPersonaActions.onAddPersonaPreset(name, content)
            },
        )
    }
}

@Composable
private fun SettingsHomeList(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    navigationActions: SettingsNavigationActions,
    voiceCleanupEnabled: Boolean = false,
    onToggleVoiceCleanup: (Boolean) -> Unit = {},
    onToggleCrossChatMemory: (Boolean) -> Unit = {},
    onSelectModelOutputDisplayMode: (ModelOutputDisplayMode) -> Unit = {},
) {
    val configuredApiKeyProviders = uiState.configuredApiKeyProviders
    val configuredNames = configuredApiKeyProviders
        .map { stringResource(it.displayNameRes) }
        .joinToString("、")
    val llmSummary = if (configuredApiKeyProviders.isEmpty()) {
        stringResource(R.string.settings_llm_entry_summary_empty)
    } else {
        stringResource(
            R.string.settings_llm_entry_summary_configured,
            configuredApiKeyProviders.size,
            configuredNames,
        )
    }

    val chatGptState = uiState.chatGptAuthState
    val chatGptSummary = when (chatGptState.status) {
        ChatGptAuthStatus.SIGNED_OUT -> stringResource(R.string.settings_chatgpt_entry_summary_signed_out)
        ChatGptAuthStatus.SIGNING_IN -> stringResource(R.string.settings_chatgpt_entry_summary_signing_in)
        ChatGptAuthStatus.SIGNED_IN_READY -> stringResource(
            R.string.settings_chatgpt_entry_summary_ready,
            chatGptState.profile?.displayLabel ?: "ChatGPT",
        )
        ChatGptAuthStatus.SIGNED_IN_WITHOUT_PLAN_SCOPE -> stringResource(
            R.string.settings_chatgpt_entry_summary_no_scope,
            chatGptState.profile?.displayLabel ?: "ChatGPT",
        )
        ChatGptAuthStatus.SESSION_EXPIRED -> stringResource(R.string.settings_chatgpt_entry_summary_expired)
    }

    val activePrivilegeNames = buildList {
        val ov = uiState.privilegeOverview
        if (ov.shizukuStatus.isReady) {
            add(
                if (ov.shizukuStatus.serverInfo?.isRoot == true) "Root-Shizuku" else "Shizuku",
            )
        }
        if (ov.dhizukuGranted) add("Dhizuku")
        if (ov.accessibilityConnected || ov.accessibilityEnabled) add("无障碍")
        if (ov.rootAvailable) add("Root")
    }
    val privilegesSummary = if (activePrivilegeNames.isEmpty()) {
        stringResource(R.string.settings_privileges_entry_summary_empty)
    } else {
        stringResource(
            R.string.settings_privileges_entry_summary_active,
            activePrivilegeNames.size,
            activePrivilegeNames.joinToString("、"),
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item {
            SettingsSectionHeader(
                title = stringResource(R.string.settings_section_llm),
            )
        }

        item {
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_llm_entry_title))
                },
                supportingContent = {
                    Text(llmSummary)
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_key),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenLlmKeys),
            )
        }

        item {
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_chatgpt_entry_title))
                },
                supportingContent = {
                    Text(chatGptSummary)
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (chatGptState.isPlanUsageReady) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_persona),
                            contentDescription = null,
                            tint = if (chatGptState.isPlanUsageReady) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenChatGptAuth),
            )
        }

        item {
            val modelSummary = if (uiState.configuredModelCount == 0) {
                stringResource(R.string.settings_model_config_entry_summary_empty)
            } else {
                stringResource(
                    R.string.settings_model_config_entry_summary_configured,
                    uiState.configuredModelCount,
                    ModelRole.entries.size,
                )
            }
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_model_config_entry_title))
                },
                supportingContent = {
                    Text(modelSummary)
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_build),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenModelConfig),
            )
        }

        item {
            val selectedTiny = uiState.selectedTinyModelOption
            val backendShortLabel = stringResource(
                when (uiState.tinyModelSelection.backendPreference) {
                    TinyModelBackendPreference.AUTO -> R.string.settings_tiny_model_backend_short_auto
                    TinyModelBackendPreference.CPU -> R.string.settings_tiny_model_backend_short_cpu
                    TinyModelBackendPreference.GPU -> R.string.settings_tiny_model_backend_short_gpu
                },
            )
            val tinySummary = if (selectedTiny != null) {
                stringResource(
                    R.string.settings_tiny_model_entry_summary_selected,
                    selectedTiny.spec.displayName,
                    backendShortLabel,
                )
            } else {
                stringResource(R.string.settings_tiny_model_entry_summary_empty)
            }
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_tiny_model_entry_title))
                },
                supportingContent = {
                    Text(tinySummary)
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_terminal),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenTinyModel),
            )
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        }

        item {
            SettingsSectionHeader(
                title = stringResource(R.string.settings_section_agent),
            )
        }

        item {
            val searchCfg = uiState.searchSettingsConfig
            val prootStatus = uiState.prootSearxngStatus
            val stateLabel = when {
                prootStatus.isRunning -> stringResource(R.string.settings_search_proot_status_running)
                prootStatus.isInstalled -> stringResource(R.string.settings_search_proot_status_stopped)
                else -> stringResource(R.string.settings_search_proot_status_not_installed)
            }
            val searxngSummary = stringResource(
                R.string.settings_search_entry_summary_proot,
                searchCfg.safeLocalProotPort,
                stateLabel,
            )
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_search_entry_title))
                },
                supportingContent = {
                    Text(searxngSummary)
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_settings),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenSearchSettings),
            )
        }

        item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_voice_cleanup_title)) },
                supportingContent = { Text(stringResource(R.string.settings_voice_cleanup_summary)) },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_mic),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Switch(
                        checked = voiceCleanupEnabled,
                        onCheckedChange = onToggleVoiceCleanup,
                    )
                },
            )
        }

        item {
            val crossChatMemoryEnabled = uiState.savedAgentStepConfig.enableCrossChatMemory
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_cross_chat_memory_title))
                },
                supportingContent = {
                    Text(
                        stringResource(
                            if (crossChatMemoryEnabled) {
                                R.string.settings_cross_chat_memory_summary_on
                            } else {
                                R.string.settings_cross_chat_memory_summary_off
                            },
                        ),
                    )
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_chat_session),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Switch(
                        checked = crossChatMemoryEnabled,
                        onCheckedChange = onToggleCrossChatMemory,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleCrossChatMemory(!crossChatMemoryEnabled) },
            )
        }

        item {
            val outputDisplayMode = uiState.savedAgentStepConfig.modelOutputDisplayMode
            val summaryRes = when (outputDisplayMode) {
                ModelOutputDisplayMode.SHOW_ALL -> R.string.settings_model_output_display_summary_show_all
                ModelOutputDisplayMode.LAST_ONLY -> R.string.settings_model_output_display_summary_last_only
                ModelOutputDisplayMode.HIDE -> R.string.settings_model_output_display_summary_hide
            }
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_model_output_display_title))
                },
                supportingContent = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(summaryRes))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                ModelOutputDisplayMode.SHOW_ALL to R.string.settings_model_output_display_show_all,
                                ModelOutputDisplayMode.LAST_ONLY to R.string.settings_model_output_display_last_only,
                                ModelOutputDisplayMode.HIDE to R.string.settings_model_output_display_hide,
                            ).forEach { (mode, labelRes) ->
                                val selected = outputDisplayMode == mode
                                FilterChip(
                                    selected = selected,
                                    onClick = { onSelectModelOutputDisplayMode(mode) },
                                    label = { Text(stringResource(labelRes)) },
                                    leadingIcon = if (selected) {
                                        {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_check),
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(
                                if (outputDisplayMode == ModelOutputDisplayMode.HIDE) {
                                    R.drawable.ic_visibility_off
                                } else {
                                    R.drawable.ic_visibility
                                },
                            ),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item {
            val stepConfig = uiState.savedAgentStepConfig
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_agent_steps_entry_title))
                },
                supportingContent = {
                    Text(
                        stringResource(
                            R.string.settings_agent_steps_entry_summary,
                            stepConfig.chatMaxIterations,
                            stepConfig.plannerMaxIterationsPerCheckpoint,
                            stepConfig.plannerMaxCheckpoints,
                            stepConfig.deviceActionMaxIterations,
                        ),
                    )
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_settings),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenAgentSteps),
            )
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        }

        item {
            SettingsSectionHeader(
                title = stringResource(R.string.settings_section_persona),
            )
        }

        item {
            val savedPersona = uiState.savedPersonaConfig
            val matchedPreset = savedPersona.selectedPresetId?.let { presetId ->
                uiState.personaPresets.firstOrNull { it.id == presetId }
            }
            val personaSummary = when {
                !savedPersona.isConfigured && uiState.personaPresets.isNotEmpty() -> {
                    stringResource(
                        R.string.settings_persona_entry_summary_empty_with_presets,
                        uiState.personaPresets.size,
                    )
                }
                !savedPersona.isConfigured -> {
                    stringResource(R.string.settings_persona_entry_summary_empty)
                }
                matchedPreset != null -> {
                    stringResource(R.string.settings_persona_entry_summary_preset, matchedPreset.name)
                }
                else -> {
                    val singleLine = savedPersona.personaText.replace('\n', ' ').trim()
                    val preview = if (singleLine.length > 24) "${singleLine.take(24)}…" else singleLine
                    stringResource(R.string.settings_persona_entry_summary_custom, preview)
                }
            }
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_persona_entry_title))
                },
                supportingContent = {
                    Text(personaSummary)
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_persona),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenPersona),
            )
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        }

        item {
            SettingsSectionHeader(
                title = stringResource(R.string.settings_section_privileges),
            )
        }

        item {
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_privileges_entry_title))
                },
                supportingContent = {
                    Text(privilegesSummary)
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_shield),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenPrivileges),
            )
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        }

        item {
            SettingsSectionHeader(
                title = stringResource(R.string.settings_section_security),
            )
        }

        item {
            val safetyLevelLabel = stringResource(
                when (uiState.safetyConfig.safetyLevel) {
                    ModelSafetyLevel.STRICT -> R.string.settings_model_safety_level_strict
                    ModelSafetyLevel.BALANCED -> R.string.settings_model_safety_level_balanced
                    ModelSafetyLevel.UNRESTRICTED -> R.string.settings_model_safety_level_unrestricted
                    ModelSafetyLevel.CUSTOM -> R.string.settings_model_safety_level_custom
                },
            )
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_model_safety_entry_title))
                },
                supportingContent = {
                    Text(
                        stringResource(
                            R.string.settings_model_safety_entry_summary,
                            safetyLevelLabel,
                            uiState.safetyConfig.allowedSensitiveCategoryCount,
                            SensitiveToolCategory.entries.size,
                        ),
                    )
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (uiState.safetyConfig.hasHighRiskEnabled) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_shield),
                            contentDescription = null,
                            tint = if (uiState.safetyConfig.hasHighRiskEnabled) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenModelSafety),
            )
        }

        item {
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_security_note_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.settings_llm_card_subtitle))
                },
            )
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        }

        item {
            SettingsSectionHeader(
                title = stringResource(R.string.settings_section_data_management),
            )
        }

        item {
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_clear_data_entry_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.settings_clear_data_entry_summary))
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenClearData),
            )
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        }

        item {
            SettingsSectionHeader(
                title = stringResource(R.string.settings_section_about),
            )
        }

        item {
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_acknowledgements_entry_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.settings_acknowledgements_entry_summary))
                },
                leadingContent = {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_persona),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                },
                trailingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = navigationActions.onOpenAcknowledgements),
            )
        }
    }
}

@Composable
internal fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}
