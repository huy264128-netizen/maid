package top.aaa000111.maid.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import top.aaa000111.maid.R
import top.aaa000111.maid.search.ProotSearXngPhase
import java.util.Locale

private enum class ClearDataConfirmTarget {
    CHAT_ONLY,
    API_KEYS_ONLY,
    CHATGPT_ONLY,
    ROOTFS_ONLY,
    SELECTED,
}

@Composable
internal fun ClearDataContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onClearChatRecordsData: () -> Unit,
    onClearAllApiKeysData: () -> Unit,
    onClearChatGptSessionData: () -> Unit = {},
    onResetRootfsData: () -> Unit = {},
    onImportRootfsArchive: (String) -> Unit = {},
    onClearCustomRootfsArchive: () -> Unit = {},
    onClearSelectedData: (Boolean, Boolean, Boolean, Boolean) -> Unit,
) {
    var clearChatChecked by rememberSaveable { mutableStateOf(true) }
    var clearApiKeysChecked by rememberSaveable { mutableStateOf(false) }
    var clearChatGptChecked by rememberSaveable { mutableStateOf(false) }
    var resetRootfsChecked by rememberSaveable { mutableStateOf(false) }
    var confirmTarget by remember { mutableStateOf<ClearDataConfirmTarget?>(null) }

    val rootfsArchivePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            onImportRootfsArchive(uri.toString())
        }
    }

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
                    text = stringResource(R.string.settings_clear_data_intro_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.settings_clear_data_intro_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        // 1. 单独清除聊天记录卡片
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
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(
                        checked = clearChatChecked,
                        onCheckedChange = { clearChatChecked = it },
                        enabled = !uiState.isBusy,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_clear_data_option_chat_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.settings_clear_data_option_chat_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedButton(
                    onClick = { confirmTarget = ClearDataConfirmTarget.CHAT_ONLY },
                    enabled = !uiState.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_clear_data_action_chat_only))
                }
            }
        }

        // 2. 单独清除 API Key 卡片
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
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(
                        checked = clearApiKeysChecked,
                        onCheckedChange = { clearApiKeysChecked = it },
                        enabled = !uiState.isBusy,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_clear_data_option_api_keys_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.settings_clear_data_option_api_keys_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedButton(
                    onClick = { confirmTarget = ClearDataConfirmTarget.API_KEYS_ONLY },
                    enabled = !uiState.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_clear_data_action_api_keys_only))
                }
            }
        }

        // 3. 单独清除 Sign in with ChatGPT 会话卡片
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
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(
                        checked = clearChatGptChecked,
                        onCheckedChange = { clearChatGptChecked = it },
                        enabled = !uiState.isBusy,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_clear_data_option_chatgpt_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.settings_clear_data_option_chatgpt_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedButton(
                    onClick = { confirmTarget = ClearDataConfirmTarget.CHATGPT_ONLY },
                    enabled = !uiState.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_clear_data_action_chatgpt_only))
                }
            }
        }

        // 4. PRoot Rootfs 初始化源设置与重置卡片
        val rootfsStatus = uiState.rootfsArchiveStatus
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
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(
                        checked = resetRootfsChecked,
                        onCheckedChange = { resetRootfsChecked = it },
                        enabled = !uiState.isBusy,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_clear_data_option_rootfs_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.settings_clear_data_option_rootfs_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (rootfsStatus.activeSourceLabel.isNotBlank()) {
                            Text(
                                text = stringResource(
                                    R.string.settings_clear_data_rootfs_status_source,
                                    rootfsStatus.activeSourceLabel,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (rootfsStatus.hasCustomArchive) {
                            Text(
                                text = stringResource(
                                    R.string.settings_clear_data_rootfs_status_custom,
                                    rootfsStatus.customArchiveName ?: "custom_rootfs.tar.gz",
                                    (rootfsStatus.customArchiveByteSize / 1024L).coerceAtLeast(1L),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val bundledPath = rootfsStatus.bundledAssetPath
                        Text(
                            text = if (rootfsStatus.hasBundledAssetArchive && !bundledPath.isNullOrBlank()) {
                                stringResource(
                                    R.string.settings_clear_data_rootfs_status_bundled,
                                    bundledPath,
                                )
                            } else {
                                stringResource(R.string.settings_clear_data_rootfs_status_no_bundled)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                FilledTonalButton(
                    onClick = {
                        rootfsArchivePickerLauncher.launch(
                            arrayOf(
                                "application/gzip",
                                "application/x-gzip",
                                "application/x-gtar",
                                "application/x-tar",
                                "application/x-compressed-tar",
                                "application/octet-stream",
                                "*/*",
                            ),
                        )
                    },
                    enabled = !uiState.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_attach_file),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_clear_data_action_import_rootfs))
                }

                if (rootfsStatus.hasCustomArchive) {
                    TextButton(
                        onClick = onClearCustomRootfsArchive,
                        enabled = !uiState.isBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.settings_clear_data_action_clear_custom_rootfs))
                    }
                }

                OutlinedButton(
                    onClick = { confirmTarget = ClearDataConfirmTarget.ROOTFS_ONLY },
                    enabled = !uiState.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_clear_data_action_rootfs_only))
                }
            }
        }

        // 5. 按勾选批量清除 / 重置按钮
        Button(
            onClick = { confirmTarget = ClearDataConfirmTarget.SELECTED },
            enabled = !uiState.isBusy && (clearChatChecked || clearApiKeysChecked || clearChatGptChecked || resetRootfsChecked),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 12.dp),
        ) {
            if (uiState.isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onError,
                )
                Spacer(modifier = Modifier.width(8.dp))
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_delete),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(stringResource(R.string.settings_clear_data_action_selected))
        }
    }

    val activeTarget = confirmTarget
    if (activeTarget != null) {
        val messageRes = when (activeTarget) {
            ClearDataConfirmTarget.CHAT_ONLY -> R.string.settings_clear_data_confirm_chat_only
            ClearDataConfirmTarget.API_KEYS_ONLY -> R.string.settings_clear_data_confirm_api_keys_only
            ClearDataConfirmTarget.CHATGPT_ONLY -> R.string.settings_clear_data_confirm_chatgpt_only
            ClearDataConfirmTarget.ROOTFS_ONLY -> R.string.settings_clear_data_confirm_rootfs_only
            ClearDataConfirmTarget.SELECTED -> when {
                listOf(clearChatChecked, clearApiKeysChecked, clearChatGptChecked, resetRootfsChecked).count { it } > 1 ->
                    R.string.settings_clear_data_confirm_both
                clearChatChecked -> R.string.settings_clear_data_confirm_chat_only
                clearApiKeysChecked -> R.string.settings_clear_data_confirm_api_keys_only
                clearChatGptChecked -> R.string.settings_clear_data_confirm_chatgpt_only
                else -> R.string.settings_clear_data_confirm_rootfs_only
            }
        }
        AlertDialog(
            onDismissRequest = { confirmTarget = null },
            title = { Text(stringResource(R.string.settings_clear_data_confirm_dialog_title)) },
            text = { Text(stringResource(messageRes)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmTarget = null
                        when (activeTarget) {
                            ClearDataConfirmTarget.CHAT_ONLY -> onClearChatRecordsData()
                            ClearDataConfirmTarget.API_KEYS_ONLY -> onClearAllApiKeysData()
                            ClearDataConfirmTarget.CHATGPT_ONLY -> onClearChatGptSessionData()
                            ClearDataConfirmTarget.ROOTFS_ONLY -> onResetRootfsData()
                            ClearDataConfirmTarget.SELECTED -> onClearSelectedData(
                                clearChatChecked,
                                clearApiKeysChecked,
                                clearChatGptChecked,
                                resetRootfsChecked,
                            )
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.settings_clear_data_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmTarget = null }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            },
        )
    }
}

private data class AcknowledgementEntry(
    val title: String,
    val subtitle: String,
    val url: String,
)

private val MODEL_ACKNOWLEDGEMENTS: List<AcknowledgementEntry> = listOf(
    AcknowledgementEntry(
        title = "s3nh / LFM2.5-350M-abliterated",
        subtitle = "内置端侧 TinyModel 模型来源（LFM2.5-350M-abliterated，转换用于 LiteRT-LM 本地推理）",
        url = "https://huggingface.co/s3nh/LFM2.5-350M-abliterated",
    ),
    AcknowledgementEntry(
        title = "Liquid AI · LFM2.5",
        subtitle = "面向端侧设备优化的高效混合架构开源基础语言模型系列",
        url = "https://huggingface.co/LiquidAI",
    ),
)

private val PROJECT_ACKNOWLEDGEMENTS: List<AcknowledgementEntry> = listOf(
    AcknowledgementEntry(
        title = "Google AI Edge · LiteRT-LM",
        subtitle = "Android 端侧大语言模型高性能推理运行时",
        url = "https://github.com/google-ai-edge/LiteRT-LM",
    ),
    AcknowledgementEntry(
        title = "JetBrains · Koog",
        subtitle = "Kotlin 多智能体编排与工具调用框架",
        url = "https://github.com/JetBrains/koog",
    ),
    AcknowledgementEntry(
        title = "PRoot / Termux",
        subtitle = "免 Root 用户态 Linux 容器环境运行支持",
        url = "https://github.com/termux/proot",
    ),
    AcknowledgementEntry(
        title = "Shizuku / Dhizuku",
        subtitle = "Android 高权限系统 API 与设备管理能力桥接框架",
        url = "https://github.com/RikkaApps/Shizuku",
    ),
)

@Composable
internal fun AcknowledgementsContent(
    contentPadding: PaddingValues,
) {
    val uriHandler = LocalUriHandler.current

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
                    text = stringResource(R.string.settings_acknowledgements_intro_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.settings_acknowledgements_intro_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        AcknowledgementGroupCard(
            sectionTitle = stringResource(R.string.settings_acknowledgements_section_models),
            entries = MODEL_ACKNOWLEDGEMENTS,
            onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
        )

        AcknowledgementGroupCard(
            sectionTitle = stringResource(R.string.settings_acknowledgements_section_projects),
            entries = PROJECT_ACKNOWLEDGEMENTS,
            onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
            modifier = Modifier.padding(bottom = 12.dp),
        )
    }
}

@Composable
private fun AcknowledgementGroupCard(
    sectionTitle: String,
    entries: List<AcknowledgementEntry>,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    ElevatedCard(
        modifier = modifier.fillMaxWidth(),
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
                text = sectionTitle,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            entries.forEachIndexed { index, entry ->
                if (index > 0) {
                    HorizontalDivider()
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenUrl(entry.url) }
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = entry.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = entry.url,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

internal fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

@Composable
internal fun SearchSettingsContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onPrepareSearch: () -> Unit,
    onProbeAllSearchEngines: () -> Unit,
) {
    val status = uiState.prootSearxngStatus
    val busy = status.phase == ProotSearXngPhase.INSTALLING ||
        status.phase == ProotSearXngPhase.STARTING
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_search_intro_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.settings_search_intro_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (status.message.isNotBlank()) {
                    Text(
                        text = status.message,
                        color = if (status.phase == ProotSearXngPhase.ERROR) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (!busy && !status.isRunning) {
                    FilledTonalButton(onClick = onPrepareSearch) {
                        Text(stringResource(R.string.settings_search_retry))
                    }
                }
                if (status.lastLog.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.settings_search_proot_log_title),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text = status.lastLog.takeLast(1200),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_search_probe_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = onProbeAllSearchEngines,
                        enabled = !uiState.isProbingSearchEngines,
                    ) {
                        if (uiState.isProbingSearchEngines) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.settings_search_probe_running))
                        } else {
                            Text(stringResource(R.string.settings_search_probe_action))
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.settings_search_probe_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (uiState.engineAvailabilityList.isNotEmpty()) {
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        uiState.engineAvailabilityList.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "${item.displayName} · ${item.category.displayName}",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    if (!item.available && item.reason.isNotBlank()) {
                                        Text(
                                            text = item.reason,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                TinyModelBadge(
                                    text = if (item.available) {
                                        stringResource(R.string.settings_search_probe_available, item.latencyMs)
                                    } else {
                                        stringResource(R.string.settings_search_probe_unavailable)
                                    },
                                    containerColor = if (item.available) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    contentColor = if (item.available) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
