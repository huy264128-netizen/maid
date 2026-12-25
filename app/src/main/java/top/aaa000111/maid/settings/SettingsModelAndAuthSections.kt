package top.aaa000111.maid.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import top.aaa000111.maid.R
import top.aaa000111.maid.provider.ChatGptAuthStatus
import top.aaa000111.maid.provider.ImageGenModelSelection
import top.aaa000111.maid.provider.LlmKeyRepository
import top.aaa000111.maid.provider.LlmModelOption
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.ModelProviderTarget
import top.aaa000111.maid.provider.ModelReasoningEffort
import top.aaa000111.maid.provider.ModelRole
import top.aaa000111.maid.provider.RoleModelSelection
import top.aaa000111.maid.provider.availableReasoningEfforts
import top.aaa000111.maid.provider.isSameModelSelection
import top.aaa000111.maid.tinymodel.TinyModelBackendPreference
import top.aaa000111.maid.tinymodel.TinyModelOption
import top.aaa000111.maid.tinymodel.TinyModelSourceType
import top.aaa000111.maid.tinymodel.TinyModelState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LlmKeyManagementContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onSelectProvider: (LlmProvider) -> Unit,
    onInputChanged: (String) -> Unit,
    onCustomBaseUrlChanged: (String) -> Unit,
    onSelectCustomProfile: (String) -> Unit = {},
    onStartAddCustomProfile: () -> Unit = {},
    onCustomProfileNameChanged: (String) -> Unit = {},
    onDeleteCustomProfile: () -> Unit = {},
    onSaveApiKey: () -> Unit,
    onClearApiKey: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var providerMenuExpanded by remember { mutableStateOf(false) }
    var isKeyVisible by rememberSaveable { mutableStateOf(false) }
    var showClearConfirmDialog by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_key),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .padding(10.dp)
                                .size(22.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_llm_card_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.settings_llm_card_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                ExposedDropdownMenuBox(
                    expanded = providerMenuExpanded,
                    onExpandedChange = {
                        if (!uiState.isBusy) {
                            providerMenuExpanded = !providerMenuExpanded
                        }
                    },
                ) {
                    OutlinedTextField(
                        value = stringResource(uiState.selectedProvider.displayNameRes),
                        onValueChange = {},
                        readOnly = true,
                        enabled = !uiState.isBusy,
                        label = { Text(stringResource(R.string.settings_llm_provider_label)) },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(
                                expanded = providerMenuExpanded,
                            )
                        },
                        colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                        modifier = Modifier
                            .menuAnchor(
                                type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                enabled = !uiState.isBusy,
                            )
                            .fillMaxWidth(),
                    )

                    ExposedDropdownMenu(
                        expanded = providerMenuExpanded,
                        onDismissRequest = { providerMenuExpanded = false },
                    ) {
                        LlmProvider.apiKeyProviders.forEach { provider ->
                            val isConfigured = if (provider == LlmProvider.CUSTOM) {
                                uiState.customProfileStoredKeys.values.any { !it.isNullOrBlank() } ||
                                    !uiState.storedKeys[LlmProvider.CUSTOM].isNullOrBlank()
                            } else {
                                !uiState.storedKeys[provider].isNullOrBlank()
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(provider.displayNameRes)) },
                                trailingIcon = if (isConfigured) {
                                    {
                                        Text(
                                            text = stringResource(
                                                R.string.settings_llm_provider_configured_badge,
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    providerMenuExpanded = false
                                    onSelectProvider(provider)
                                },
                            )
                        }
                    }
                }

                KeyStatusBanner(
                    hasStoredKey = uiState.hasStoredKeyForSelected,
                    storedKey = uiState.currentStoredKey,
                )

                if (uiState.selectedProvider == LlmProvider.CUSTOM) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.settings_llm_custom_profiles_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            uiState.customProfiles.forEach { profile ->
                                val isSelected = profile.normalizedId == uiState.selectedCustomProfileId
                                val hasProfileKey = !uiState.customProfileStoredKeys[profile.normalizedId].isNullOrBlank()
                                FilterChip(
                                    selected = isSelected,
                                    onClick = { onSelectCustomProfile(profile.normalizedId) },
                                    enabled = !uiState.isBusy,
                                    label = { Text(profile.normalizedName) },
                                    leadingIcon = if (hasProfileKey) {
                                        {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_check),
                                                contentDescription = null,
                                                modifier = Modifier.size(FilterChipDefaults.IconSize),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                )
                            }
                            AssistChip(
                                onClick = onStartAddCustomProfile,
                                enabled = !uiState.isBusy,
                                label = { Text(stringResource(R.string.settings_llm_custom_profile_add)) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_add),
                                        contentDescription = null,
                                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                                    )
                                },
                            )
                        }
                    }

                    OutlinedTextField(
                        value = uiState.customProfileNameInput,
                        onValueChange = onCustomProfileNameChanged,
                        enabled = !uiState.isBusy,
                        singleLine = true,
                        label = { Text(stringResource(R.string.settings_llm_custom_profile_name_label)) },
                        placeholder = { Text(stringResource(R.string.settings_llm_custom_profile_name_placeholder)) },
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = uiState.customBaseUrlInput,
                        onValueChange = onCustomBaseUrlChanged,
                        enabled = !uiState.isBusy,
                        singleLine = true,
                        label = { Text(stringResource(R.string.settings_llm_custom_base_url_label)) },
                        placeholder = { Text(stringResource(R.string.settings_llm_custom_base_url_placeholder)) },
                        supportingText = {
                            Text(stringResource(R.string.settings_llm_custom_base_url_helper))
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (uiState.canDeleteSelectedCustomProfile) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = onDeleteCustomProfile,
                                enabled = !uiState.isBusy,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.settings_llm_custom_profile_delete),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = uiState.inputText,
                    onValueChange = onInputChanged,
                    enabled = !uiState.isBusy,
                    singleLine = true,
                    isError = uiState.inputErrorRes != null,
                    label = { Text(stringResource(R.string.settings_llm_key_label)) },
                    placeholder = { Text(uiState.selectedProvider.keyHint) },
                    supportingText = {
                        val errorRes = uiState.inputErrorRes
                        if (errorRes != null) {
                            Text(stringResource(errorRes))
                        } else {
                            Text(
                                stringResource(
                                    R.string.settings_llm_key_helper,
                                    uiState.selectedProvider.keyHint,
                                ),
                            )
                        }
                    },
                    visualTransformation = if (isKeyVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { isKeyVisible = !isKeyVisible }) {
                            Icon(
                                painter = painterResource(
                                    if (isKeyVisible) {
                                        R.drawable.ic_visibility_off
                                    } else {
                                        R.drawable.ic_visibility
                                    },
                                ),
                                contentDescription = stringResource(
                                    if (isKeyVisible) {
                                        R.string.settings_llm_key_hide
                                    } else {
                                        R.string.settings_llm_key_show
                                    },
                                ),
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            focusManager.clearFocus()
                            onSaveApiKey()
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = { showClearConfirmDialog = true },
                        enabled = !uiState.isBusy && uiState.hasStoredKeyForSelected,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.settings_llm_clear))
                    }

                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            onSaveApiKey()
                        },
                        enabled = !uiState.isBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.settings_llm_save))
                    }
                }

                HorizontalDivider()

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.settings_llm_configured_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (uiState.configuredApiKeyProviders.isEmpty()) {
                        Text(
                            text = stringResource(R.string.settings_llm_configured_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            uiState.configuredApiKeyProviders.forEach { provider ->
                                val isSelected = provider == uiState.selectedProvider
                                FilterChip(
                                    selected = isSelected,
                                    onClick = { onSelectProvider(provider) },
                                    label = { Text(stringResource(provider.displayNameRes)) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_check),
                                            contentDescription = null,
                                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirmDialog) {
        val providerName = stringResource(uiState.selectedProvider.displayNameRes)
        AlertDialog(
            onDismissRequest = { showClearConfirmDialog = false },
            title = { Text(stringResource(R.string.settings_llm_clear_dialog_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.settings_llm_clear_dialog_message,
                        providerName,
                    ),
                )
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirmDialog = false
                        onClearApiKey()
                    },
                ) {
                    Text(
                        text = stringResource(R.string.settings_llm_clear_dialog_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
        )
    }
}

@Composable
private fun KeyStatusBanner(
    hasStoredKey: Boolean,
    storedKey: String?,
) {
    val containerColor = if (hasStoredKey) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val contentColor = if (hasStoredKey) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (hasStoredKey) {
                Icon(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                text = if (hasStoredKey) {
                    stringResource(
                        R.string.settings_llm_status_configured,
                        LlmKeyRepository.maskKey(storedKey),
                    )
                } else {
                    stringResource(R.string.settings_llm_status_unconfigured)
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
internal fun ChatGptAuthContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onStartSignIn: (Boolean) -> Unit,
    onCancelSignIn: () -> Unit,
    onRefreshToken: () -> Unit,
    onSignOut: () -> Unit,
    onOpenModelConfig: () -> Unit,
) {
    val authState = uiState.chatGptAuthState
    var showSignOutDialog by rememberSaveable { mutableStateOf(false) }

    val statusText = when (authState.status) {
        ChatGptAuthStatus.SIGNED_OUT -> stringResource(R.string.settings_chatgpt_status_signed_out)
        ChatGptAuthStatus.SIGNING_IN -> stringResource(R.string.settings_chatgpt_status_signing_in)
        ChatGptAuthStatus.SIGNED_IN_READY -> stringResource(R.string.settings_chatgpt_status_ready)
        ChatGptAuthStatus.SIGNED_IN_WITHOUT_PLAN_SCOPE -> stringResource(R.string.settings_chatgpt_status_no_scope)
        ChatGptAuthStatus.SESSION_EXPIRED -> stringResource(R.string.settings_chatgpt_status_expired)
    }

    val statusContainerColor = when (authState.status) {
        ChatGptAuthStatus.SIGNED_IN_READY -> MaterialTheme.colorScheme.secondaryContainer
        ChatGptAuthStatus.SIGNING_IN -> MaterialTheme.colorScheme.tertiaryContainer
        ChatGptAuthStatus.SIGNED_IN_WITHOUT_PLAN_SCOPE,
        ChatGptAuthStatus.SESSION_EXPIRED -> MaterialTheme.colorScheme.errorContainer
        ChatGptAuthStatus.SIGNED_OUT -> MaterialTheme.colorScheme.surfaceContainerHighest
    }

    val statusContentColor = when (authState.status) {
        ChatGptAuthStatus.SIGNED_IN_READY -> MaterialTheme.colorScheme.onSecondaryContainer
        ChatGptAuthStatus.SIGNING_IN -> MaterialTheme.colorScheme.onTertiaryContainer
        ChatGptAuthStatus.SIGNED_IN_WITHOUT_PLAN_SCOPE,
        ChatGptAuthStatus.SESSION_EXPIRED -> MaterialTheme.colorScheme.onErrorContainer
        ChatGptAuthStatus.SIGNED_OUT -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_persona),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .padding(10.dp)
                                .size(22.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_chatgpt_card_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.settings_chatgpt_card_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = statusContainerColor,
                    contentColor = statusContentColor,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when (authState.status) {
                            ChatGptAuthStatus.SIGNING_IN -> {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = statusContentColor,
                                )
                            }
                            ChatGptAuthStatus.SIGNED_IN_READY -> {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            else -> Unit
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                if (!authState.lastError.isNullOrBlank()) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = authState.lastError,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }

                authState.profile?.let { profile ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(
                                R.string.settings_chatgpt_account_label,
                                profile.displayLabel,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (authState.grantedScopes.isNotEmpty()) {
                            Text(
                                text = stringResource(
                                    R.string.settings_chatgpt_scopes_label,
                                    authState.grantedScopes.sorted().joinToString(", "),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                authState.issuedClientId?.takeIf { it.isNotBlank() }?.let { clientId ->
                    Text(
                        text = stringResource(R.string.settings_chatgpt_client_id_label, clientId),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                when (authState.status) {
                    ChatGptAuthStatus.SIGNING_IN -> {
                        OutlinedButton(
                            onClick = onCancelSignIn,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.settings_chatgpt_action_cancel))
                        }
                    }

                    ChatGptAuthStatus.SIGNED_OUT -> {
                        Button(
                            onClick = { onStartSignIn(false) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.settings_chatgpt_action_continue))
                        }
                    }

                    ChatGptAuthStatus.SESSION_EXPIRED -> {
                        Button(
                            onClick = { onStartSignIn(false) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.settings_chatgpt_action_relogin))
                        }
                    }

                    ChatGptAuthStatus.SIGNED_IN_WITHOUT_PLAN_SCOPE -> {
                        Button(
                            onClick = { onStartSignIn(true) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.settings_chatgpt_action_reconsent))
                        }
                        OutlinedButton(
                            onClick = { showSignOutDialog = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.settings_chatgpt_action_sign_out))
                        }
                    }

                    ChatGptAuthStatus.SIGNED_IN_READY -> {
                        Button(
                            onClick = onOpenModelConfig,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_build),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.settings_chatgpt_action_open_models))
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            FilledTonalButton(
                                onClick = onRefreshToken,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.settings_chatgpt_action_refresh))
                            }
                            OutlinedButton(
                                onClick = { showSignOutDialog = true },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.settings_chatgpt_action_sign_out))
                            }
                        }
                    }
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.settings_chatgpt_security_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showSignOutDialog = false },
            title = { Text(stringResource(R.string.settings_chatgpt_sign_out_dialog_title)) },
            text = { Text(stringResource(R.string.settings_chatgpt_sign_out_dialog_message)) },
            dismissButton = {
                TextButton(onClick = { showSignOutDialog = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSignOutDialog = false
                        onSignOut()
                    },
                ) {
                    Text(
                        text = stringResource(R.string.settings_chatgpt_sign_out_dialog_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
        )
    }
}

@Composable
internal fun ModelSelectionContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onOpenLlmKeys: () -> Unit,
    onOpenChatGptAuth: () -> Unit,
    onSelectModelProvider: (ModelRole, ModelProviderTarget?) -> Unit,
    onSelectModelId: (ModelRole, String) -> Unit,
    onSelectImageGenProvider: (ModelProviderTarget?) -> Unit = {},
    onImageGenModelIdChanged: (String) -> Unit = {},
    onSelectReasoningEffort: (ModelRole, ModelReasoningEffort) -> Unit = { _, _ -> },
    onRefreshProviderModels: (LlmProvider, String?) -> Unit,
    onLoadProviderModels: (LlmProvider, String?) -> Unit = { _, _ -> },
    onSaveModelConfigs: () -> Unit,
    onSaveModelGroup: (String) -> Unit = {},
    onCreateModelGroup: () -> Unit = {},
    onActivateModelGroup: (String) -> Unit = {},
    onClearAllModelConfigs: () -> Unit,
) {
    val configuredTargets = uiState.configuredModelTargets
    val hasAnyDraftOrSaved = uiState.draftModelConfigs.values.any { it.provider != null } ||
        uiState.modelGroups.groups.any { group -> group.selections.values.any { it.isComplete } } ||
        uiState.savedModelConfigs.values.any { it.provider != null }
    var confirmClearGroups by rememberSaveable { mutableStateOf(false) }
    var newGroupName by rememberSaveable(uiState.isCreatingModelGroup) { mutableStateOf("") }
    val trimmedGroupName = newGroupName.trim()
    val duplicateGroupName = trimmedGroupName.isNotEmpty() && uiState.modelGroups.groups.any {
        it.name.equals(trimmedGroupName, ignoreCase = true)
    }

    if (confirmClearGroups) {
        AlertDialog(
            onDismissRequest = { confirmClearGroups = false },
            title = { Text(stringResource(R.string.settings_model_clear_all)) },
            text = { Text(stringResource(R.string.model_group_clear_confirmation)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearGroups = false
                    onClearAllModelConfigs()
                }) { Text(stringResource(R.string.settings_model_clear_all)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearGroups = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    val draftTargets = uiState.draftModelConfigs.values.mapNotNull { selection ->
        selection.provider?.let { it to selection.normalizedCustomProviderId }
    }.distinct()
    LaunchedEffect(uiState.modelGroups.activeId, draftTargets, configuredTargets) {
        draftTargets.forEach { (provider, customId) ->
            val key = ModelProviderTarget.providerCacheKey(provider, customId)
            if (configuredTargets.any { it.cacheKey == key }) {
                onLoadProviderModels(provider, customId)
            }
        }
    }

    if (configuredTargets.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_key),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .padding(14.dp)
                                .size(28.dp),
                        )
                    }
                    Text(
                        text = stringResource(R.string.settings_model_no_provider_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.settings_model_no_provider_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(
                        onClick = onOpenLlmKeys,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_key),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.settings_model_no_provider_action))
                    }
                    FilledTonalButton(
                        onClick = onOpenChatGptAuth,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_persona),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.settings_model_no_provider_chatgpt_action))
                    }
                    if (hasAnyDraftOrSaved) {
                        OutlinedButton(
                            onClick = { confirmClearGroups = true },
                            enabled = !uiState.isSavingModels,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.settings_model_clear_invalid_configs))
                        }
                    }
                }
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.settings_model_config_header_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(12.dp),
            )
        }

        if (!uiState.chatGptAuthState.isPlanUsageReady) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.settings_model_chatgpt_promo_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onOpenChatGptAuth) {
                        Text(stringResource(R.string.settings_model_chatgpt_promo_action))
                    }
                }
            }
        }

        ModelGroupSettings(
            groups = uiState.modelGroups,
            enabled = !uiState.isSavingModels,
            onActivate = onActivateModelGroup,
            onCreate = onCreateModelGroup,
            creating = uiState.isCreatingModelGroup,
            name = newGroupName,
            duplicateName = duplicateGroupName,
            onNameChange = { newGroupName = it },
        )

        ModelRole.entries.forEach { role ->
            val selection = uiState.draftModelConfigs[role] ?: RoleModelSelection()
            val selectedProvider = selection.provider
            val cacheKey = selection.providerCacheKey
            val providerModels = cacheKey?.let { uiState.remoteModelsByProvider[it] }.orEmpty()
            val isLoadingModels = cacheKey != null && cacheKey in uiState.loadingModelProviders
            val fetchError = cacheKey?.let { uiState.modelFetchErrors[it] }
            ModelRoleConfigCard(
                role = role,
                selection = selection,
                configuredTargets = configuredTargets,
                providerModels = providerModels,
                isLoadingModels = isLoadingModels,
                fetchError = fetchError,
                isSaving = uiState.isSavingModels,
                onSelectProvider = { target -> onSelectModelProvider(role, target) },
                onSelectModelId = { modelId -> onSelectModelId(role, modelId) },
                onSelectReasoningEffort = { effort -> onSelectReasoningEffort(role, effort) },
                onRefreshModels = {
                    selectedProvider?.let { provider ->
                        onRefreshProviderModels(provider, selection.normalizedCustomProviderId)
                    }
                },
            )
        }

        val usesDirectMultimodal = isSameModelSelection(
            uiState.draftModelConfigs[ModelRole.MAIN],
            uiState.draftModelConfigs[ModelRole.VISION],
        )
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = if (usesDirectMultimodal) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            contentColor = if (usesDirectMultimodal) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(
                    if (usesDirectMultimodal) {
                        R.string.settings_model_vision_direct_active_hint
                    } else {
                        R.string.settings_model_vision_routing_hint
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(12.dp),
            )
        }

        ImageGenModelConfigCard(
            selection = uiState.draftImageGenModelSelection,
            configuredTargets = configuredTargets.filter {
                it.provider in setOf(LlmProvider.OPENAI, LlmProvider.GEMINI, LlmProvider.XAI, LlmProvider.OPENROUTER, LlmProvider.CUSTOM)
            },
            enabled = !uiState.isSavingModels,
            onSelectProvider = onSelectImageGenProvider,
            onModelIdChanged = onImageGenModelIdChanged,
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = { confirmClearGroups = true },
                enabled = !uiState.isSavingModels && hasAnyDraftOrSaved,
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.settings_model_clear_all))
            }

            Button(
                onClick = {
                    if (uiState.isCreatingModelGroup) onSaveModelGroup(trimmedGroupName)
                    else onSaveModelConfigs()
                },
                enabled = !uiState.isSavingModels && (!uiState.isCreatingModelGroup ||
                    (trimmedGroupName.isNotEmpty() && !duplicateGroupName)),
                modifier = Modifier.weight(1f),
            ) {
                if (uiState.isSavingModels) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(stringResource(R.string.settings_model_save))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImageGenModelConfigCard(
    selection: ImageGenModelSelection,
    configuredTargets: List<ModelProviderTarget>,
    enabled: Boolean,
    onSelectProvider: (ModelProviderTarget?) -> Unit,
    onModelIdChanged: (String) -> Unit,
) {
    var providerMenuExpanded by remember { mutableStateOf(false) }
    val selectedTarget = configuredTargets.firstOrNull {
        it.provider == selection.provider && it.customProviderId == selection.normalizedCustomProviderId
    }
    val providerLabel = when {
        selectedTarget == null -> ""
        selectedTarget.provider == LlmProvider.CUSTOM ->
            "${stringResource(LlmProvider.CUSTOM.displayNameRes)} · ${selectedTarget.customDisplayName.orEmpty()}"
        else -> stringResource(selectedTarget.provider.displayNameRes)
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_image_gen_model_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.settings_image_gen_model_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ExposedDropdownMenuBox(
                expanded = providerMenuExpanded,
                onExpandedChange = { if (enabled) providerMenuExpanded = it },
            ) {
                OutlinedTextField(
                    value = providerLabel,
                    onValueChange = {},
                    readOnly = true,
                    enabled = enabled && configuredTargets.isNotEmpty(),
                    label = { Text(stringResource(R.string.settings_image_gen_provider_label)) },
                    placeholder = { Text(stringResource(R.string.settings_model_provider_placeholder)) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = providerMenuExpanded) },
                    modifier = Modifier
                        .menuAnchor(
                            type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                            enabled = enabled && configuredTargets.isNotEmpty(),
                        )
                        .fillMaxWidth(),
                )
                ExposedDropdownMenu(
                    expanded = providerMenuExpanded,
                    onDismissRequest = { providerMenuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.settings_image_gen_provider_none)) },
                        onClick = {
                            providerMenuExpanded = false
                            onSelectProvider(null)
                        },
                    )
                    configuredTargets.forEach { target ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (target.provider == LlmProvider.CUSTOM) {
                                        "${stringResource(target.provider.displayNameRes)} · ${target.customDisplayName.orEmpty()}"
                                    } else {
                                        stringResource(target.provider.displayNameRes)
                                    },
                                )
                            },
                            onClick = {
                                providerMenuExpanded = false
                                onSelectProvider(target)
                            },
                        )
                    }
                }
            }
            OutlinedTextField(
                value = selection.modelId,
                onValueChange = onModelIdChanged,
                enabled = enabled && selection.provider != null,
                label = { Text(stringResource(R.string.settings_image_gen_model_id_label)) },
                placeholder = { Text(stringResource(R.string.settings_image_gen_model_id_placeholder)) },
                supportingText = { Text(stringResource(R.string.settings_image_gen_model_id_help)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelRoleConfigCard(
    role: ModelRole,
    selection: RoleModelSelection,
    configuredTargets: List<ModelProviderTarget>,
    providerModels: List<LlmModelOption>,
    isLoadingModels: Boolean,
    fetchError: String?,
    isSaving: Boolean,
    onSelectProvider: (ModelProviderTarget?) -> Unit,
    onSelectModelId: (String) -> Unit,
    onSelectReasoningEffort: (ModelReasoningEffort) -> Unit,
    onRefreshModels: () -> Unit,
) {
    var providerMenuExpanded by remember { mutableStateOf(false) }
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var reasoningMenuExpanded by remember { mutableStateOf(false) }
    val reasoningOptions = selection.availableReasoningEfforts()
    val canSelectReasoning = !isSaving && reasoningOptions.size > 1

    val selectedProvider = selection.provider
    val selectedTarget = remember(selection.providerCacheKey, configuredTargets) {
        val cacheKey = selection.providerCacheKey ?: return@remember null
        configuredTargets.firstOrNull { it.cacheKey == cacheKey }
    }
    val selectedProviderDisplayText = when {
        selectedProvider == null -> ""
        selectedProvider == LlmProvider.CUSTOM && !selectedTarget?.customDisplayName.isNullOrBlank() ->
            "${stringResource(LlmProvider.CUSTOM.displayNameRes)} · ${selectedTarget.customDisplayName}"
        else -> stringResource(selectedProvider.displayNameRes)
    }

    val isModelEnabled = selectedProvider != null &&
        !isSaving &&
        !isLoadingModels &&
        providerModels.isNotEmpty()
    val selectedOption = providerModels.firstOrNull { it.modelId == selection.modelId }
    val selectedMetadataSummary = (selectedOption?.metadata ?: selection.modelMetadata)?.formatCompactSummary()

    LaunchedEffect(selectedProvider, isLoadingModels, providerModels) {
        if (selectedProvider == null || isLoadingModels || providerModels.isEmpty()) {
            modelMenuExpanded = false
        }
    }

    val badgeText = when {
        selection.isComplete -> stringResource(
            R.string.settings_model_status_configured,
            selectedOption?.displayName ?: selection.normalizedModelId.orEmpty(),
        )
        selection.hasPartialInput -> stringResource(R.string.settings_model_status_incomplete)
        else -> stringResource(R.string.settings_model_status_unconfigured)
    }

    val badgeContainerColor = when {
        selection.isComplete -> MaterialTheme.colorScheme.secondaryContainer
        selection.hasPartialInput -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val badgeContentColor = when {
        selection.isComplete -> MaterialTheme.colorScheme.onSecondaryContainer
        selection.hasPartialInput -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(role.titleRes),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = badgeContainerColor,
                    contentColor = badgeContentColor,
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Text(
                text = stringResource(role.descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            ExposedDropdownMenuBox(
                expanded = providerMenuExpanded && !isSaving,
                onExpandedChange = {
                    if (!isSaving) {
                        providerMenuExpanded = !providerMenuExpanded
                    }
                },
            ) {
                OutlinedTextField(
                    value = selectedProviderDisplayText,
                    onValueChange = {},
                    readOnly = true,
                    enabled = !isSaving,
                    label = { Text(stringResource(R.string.settings_model_provider_label)) },
                    placeholder = { Text(stringResource(R.string.settings_model_provider_placeholder)) },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(
                            expanded = providerMenuExpanded && !isSaving,
                        )
                    },
                    colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                    modifier = Modifier
                        .menuAnchor(
                            type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                            enabled = !isSaving,
                        )
                        .fillMaxWidth(),
                )

                ExposedDropdownMenu(
                    expanded = providerMenuExpanded && !isSaving,
                    onDismissRequest = { providerMenuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(R.string.settings_model_provider_clear),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        onClick = {
                            providerMenuExpanded = false
                            modelMenuExpanded = false
                            onSelectProvider(null)
                        },
                    )
                    configuredTargets.forEach { target ->
                        val providerBadge = if (target.provider.usesApiKey) {
                            stringResource(R.string.settings_llm_provider_configured_badge)
                        } else {
                            stringResource(R.string.settings_model_provider_badge_oauth)
                        }
                        val targetLabel = if (target.provider == LlmProvider.CUSTOM && !target.customDisplayName.isNullOrBlank()) {
                            "${stringResource(LlmProvider.CUSTOM.displayNameRes)} · ${target.customDisplayName}"
                        } else {
                            stringResource(target.provider.displayNameRes)
                        }
                        DropdownMenuItem(
                            text = { Text(targetLabel) },
                            trailingIcon = {
                                Text(
                                    text = providerBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            },
                            onClick = {
                                providerMenuExpanded = false
                                onSelectProvider(target)
                            },
                        )
                    }
                }
            }

            ExposedDropdownMenuBox(
                expanded = modelMenuExpanded && isModelEnabled,
                onExpandedChange = {
                    if (isModelEnabled) {
                        modelMenuExpanded = !modelMenuExpanded
                    }
                },
            ) {
                OutlinedTextField(
                    value = selectedOption?.displayName ?: selection.modelId.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    enabled = isModelEnabled,
                    label = { Text(stringResource(R.string.settings_model_model_label)) },
                    placeholder = {
                        Text(
                            stringResource(
                                when {
                                    selectedProvider == null ->
                                        R.string.settings_model_model_placeholder_need_provider
                                    isLoadingModels ->
                                        R.string.settings_model_model_placeholder_loading
                                    providerModels.isEmpty() ->
                                        R.string.settings_model_model_placeholder_unavailable
                                    else ->
                                        R.string.settings_model_model_placeholder_select
                                },
                            ),
                        )
                    },
                    supportingText = if (!selectedMetadataSummary.isNullOrBlank()) {
                        {
                            Text(
                                text = selectedMetadataSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else {
                        null
                    },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(
                            expanded = modelMenuExpanded && isModelEnabled,
                        )
                    },
                    colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                    modifier = Modifier
                        .menuAnchor(
                            type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                            enabled = isModelEnabled,
                        )
                        .fillMaxWidth(),
                )

                if (isModelEnabled) {
                    ExposedDropdownMenu(
                        expanded = modelMenuExpanded,
                        onDismissRequest = { modelMenuExpanded = false },
                    ) {
                        providerModels.forEach { option ->
                            val metadataSummary = option.metadata.formatCompactSummary()
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(option.displayName)
                                        if (option.displayName != option.modelId) {
                                            Text(
                                                text = option.modelId,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (!metadataSummary.isNullOrBlank()) {
                                            Text(
                                                text = metadataSummary,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    modelMenuExpanded = false
                                    onSelectModelId(option.modelId)
                                },
                            )
                        }
                    }
                }
            }

            ExposedDropdownMenuBox(
                expanded = reasoningMenuExpanded && canSelectReasoning,
                onExpandedChange = {
                    if (canSelectReasoning) reasoningMenuExpanded = !reasoningMenuExpanded
                },
            ) {
                OutlinedTextField(
                    value = if (selection.reasoningEffort != ModelReasoningEffort.DEFAULT &&
                        selection.reasoningEffort in reasoningOptions
                    ) stringResource(selection.reasoningEffort.titleRes) else "",
                    onValueChange = {},
                    readOnly = true,
                    enabled = canSelectReasoning,
                    label = { Text(stringResource(R.string.settings_reasoning_label)) },
                    placeholder = { Text(stringResource(R.string.settings_reasoning_default)) },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(
                            expanded = reasoningMenuExpanded && canSelectReasoning,
                        )
                    },
                    colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                    modifier = Modifier
                        .menuAnchor(
                            type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                            enabled = canSelectReasoning,
                        )
                        .fillMaxWidth(),
                )
                ExposedDropdownMenu(
                    expanded = reasoningMenuExpanded && canSelectReasoning,
                    onDismissRequest = { reasoningMenuExpanded = false },
                ) {
                    reasoningOptions.forEach { effort ->
                        DropdownMenuItem(
                            text = { Text(stringResource(effort.titleRes)) },
                            onClick = {
                                reasoningMenuExpanded = false
                                onSelectReasoningEffort(effort)
                            },
                        )
                    }
                }
            }
            Text(
                text = stringResource(
                    if (reasoningOptions.size > 1) R.string.settings_reasoning_hint
                    else R.string.settings_reasoning_unavailable,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (selectedProvider != null) {
                when {
                    isLoadingModels -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Text(
                                text = stringResource(
                                    R.string.settings_model_loading_hint,
                                    selectedProviderDisplayText,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    !fetchError.isNullOrBlank() -> {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = fetchError,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = onRefreshModels) {
                                    Text(stringResource(R.string.settings_model_refresh_models))
                                }
                            }
                        }
                    }

                    selectedTarget == null -> {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (selectedProvider.usesApiKey) {
                                    stringResource(R.string.settings_model_missing_key_hint)
                                } else {
                                    stringResource(R.string.settings_chatgpt_status_expired)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    else -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.settings_model_loaded_count,
                                    providerModels.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = onRefreshModels) {
                                Text(stringResource(R.string.settings_model_refresh_models))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TinyModelSelectionContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onRefreshTinyModels: () -> Unit,
    onSelectTinyModel: (TinyModelOption) -> Unit,
    onSelectTinyModelBackend: (TinyModelBackendPreference) -> Unit,
    onImportTinyModel: (String) -> Unit,
    onDeleteImportedTinyModel: (TinyModelOption) -> Unit,
    onPreloadTinyModel: () -> Unit,
    onUnloadTinyModel: () -> Unit,
) {
    val tinyModelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            onImportTinyModel(uri.toString())
        }
    }
    var pendingDeleteOption by remember { mutableStateOf<TinyModelOption?>(null) }

    val selectedOption = uiState.selectedTinyModelOption
    val runtimeState = uiState.tinyModelRuntimeState
    val isRuntimeBusy = runtimeState is TinyModelState.Preparing ||
        runtimeState is TinyModelState.Loading ||
        runtimeState is TinyModelState.Busy

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_tiny_model_intro_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.settings_tiny_model_intro_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_tiny_model_list_title),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (uiState.isScanningTinyModels || uiState.isImportingTinyModel) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }

                if (uiState.tinyModelOptions.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_tiny_model_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    uiState.tinyModelOptions.forEachIndexed { index, option ->
                        if (index > 0) {
                            HorizontalDivider()
                        }
                        val isSelected = selectedOption?.optionKey == option.optionKey
                        TinyModelOptionRow(
                            option = option,
                            selected = isSelected,
                            enabled = !isRuntimeBusy && !uiState.isImportingTinyModel,
                            onSelect = { onSelectTinyModel(option) },
                            onRequestDelete = if (option.sourceType == TinyModelSourceType.IMPORTED_LOCAL) {
                                { pendingDeleteOption = option }
                            } else {
                                null
                            },
                        )
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = { tinyModelPickerLauncher.launch(arrayOf("*/*")) },
                        enabled = !uiState.isImportingTinyModel && !isRuntimeBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = stringResource(
                                if (uiState.isImportingTinyModel) {
                                    R.string.settings_tiny_model_importing
                                } else {
                                    R.string.settings_tiny_model_import_action
                                },
                            ),
                        )
                    }
                    OutlinedButton(
                        onClick = onRefreshTinyModels,
                        enabled = !uiState.isScanningTinyModels && !uiState.isImportingTinyModel,
                    ) {
                        Text(stringResource(R.string.settings_tiny_model_rescan))
                    }
                }
            }
        }

        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_tiny_model_backend_title),
                    style = MaterialTheme.typography.titleSmall,
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        TinyModelBackendPreference.AUTO to R.string.settings_tiny_model_backend_auto,
                        TinyModelBackendPreference.CPU to R.string.settings_tiny_model_backend_cpu,
                        TinyModelBackendPreference.GPU to R.string.settings_tiny_model_backend_gpu,
                    ).forEach { (pref, labelRes) ->
                        val selected = uiState.tinyModelSelection.backendPreference == pref
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectTinyModelBackend(pref) },
                            enabled = !isRuntimeBusy,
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

                Text(
                    text = stringResource(R.string.settings_tiny_model_backend_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        ElevatedCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_tiny_model_runtime_title),
                    style = MaterialTheme.typography.titleSmall,
                )

                val stateLabel = when (runtimeState) {
                    TinyModelState.Uninitialized -> stringResource(R.string.settings_tiny_model_state_uninitialized)
                    is TinyModelState.ModelMissing -> stringResource(
                        R.string.settings_tiny_model_state_missing,
                        runtimeState.spec.fileName,
                    )
                    is TinyModelState.Preparing -> {
                        val progress = if (runtimeState.totalBytes > 0L) {
                            "${formatByteSize(runtimeState.bytesCopied)} / ${formatByteSize(runtimeState.totalBytes)}"
                        } else {
                            formatByteSize(runtimeState.bytesCopied)
                        }
                        stringResource(R.string.settings_tiny_model_state_preparing, progress)
                    }
                    is TinyModelState.Loading -> stringResource(
                        R.string.settings_tiny_model_state_loading,
                        runtimeState.backend.name,
                    )
                    is TinyModelState.Ready -> stringResource(
                        R.string.settings_tiny_model_state_ready,
                        runtimeState.activeBackend.name,
                    )
                    is TinyModelState.Busy -> stringResource(
                        R.string.settings_tiny_model_state_busy,
                        runtimeState.activeBackend.name,
                    )
                    is TinyModelState.Error -> stringResource(
                        R.string.settings_tiny_model_state_error,
                        runtimeState.message,
                    )
                    TinyModelState.Closed -> stringResource(R.string.settings_tiny_model_state_closed)
                }

                Text(
                    text = stateLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (runtimeState is TinyModelState.Error || runtimeState is TinyModelState.ModelMissing) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onPreloadTinyModel,
                        enabled = !isRuntimeBusy && uiState.tinyModelOptions.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.settings_tiny_model_action_preload))
                    }
                    OutlinedButton(
                        onClick = onUnloadTinyModel,
                        enabled = runtimeState is TinyModelState.Ready || runtimeState is TinyModelState.Error,
                    ) {
                        Text(stringResource(R.string.settings_tiny_model_action_unload))
                    }
                }
            }
        }
    }

    val toDelete = pendingDeleteOption
    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteOption = null },
            title = { Text(stringResource(R.string.settings_tiny_model_delete_imported)) },
            text = { Text(toDelete.spec.displayName) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteOption = null
                        onDeleteImportedTinyModel(toDelete)
                    },
                ) {
                    Text(stringResource(R.string.settings_clear_data_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteOption = null }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            },
        )
    }
}

@Composable
private fun TinyModelOptionRow(
    option: TinyModelOption,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    onRequestDelete: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(
            selected = selected,
            onClick = if (enabled) onSelect else null,
            enabled = enabled,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = option.spec.displayName,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = option.sourceLocation,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TinyModelBadge(
                    text = stringResource(
                        if (option.sourceType == TinyModelSourceType.BUNDLED_ASSET) {
                            R.string.settings_tiny_model_badge_bundled
                        } else {
                            R.string.settings_tiny_model_badge_imported
                        },
                    ),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                option.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
                    TinyModelBadge(
                        text = formatByteSize(bytes),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TinyModelBadge(
                    text = stringResource(
                        if (option.spec.supportsGpu) {
                            R.string.settings_tiny_model_badge_gpu
                        } else {
                            R.string.settings_tiny_model_badge_cpu
                        },
                    ),
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                TinyModelBadge(
                    text = stringResource(
                        if (option.isExtracted) {
                            R.string.settings_tiny_model_badge_extracted
                        } else {
                            R.string.settings_tiny_model_badge_pending_extract
                        },
                    ),
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
        if (onRequestDelete != null) {
            IconButton(
                onClick = onRequestDelete,
                enabled = enabled,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete),
                    contentDescription = stringResource(R.string.settings_tiny_model_delete_imported),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
internal fun TinyModelBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}
