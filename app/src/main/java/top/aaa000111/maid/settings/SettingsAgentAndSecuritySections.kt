package top.aaa000111.maid.settings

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import top.aaa000111.maid.R
import top.aaa000111.maid.androidtool.AndroidPrivilege
import top.aaa000111.maid.shizuku.ShizukuAvailability

@Composable
internal fun PrivilegeManagementContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onRequestPrivilege: (AndroidPrivilege) -> Unit,
    onCaptureTestScreenshot: () -> Unit,
) {
    val overview = uiState.privilegeOverview
    val shizuku = overview.shizukuStatus
    val isAnyRequesting = uiState.requestingPrivilege != null

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        top.aaa000111.maid.location.LocationPermissionCard()

        // 顶部综合权限概览卡片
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
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_shield),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier
                                .padding(8.dp)
                                .size(20.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_privileges_overview_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(
                                R.string.settings_privileges_overview_unlocked,
                                uiState.unlockedToolSetCount,
                                uiState.totalToolSetCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                if (overview.availablePrivileges.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_privileges_overview_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        overview.availablePrivileges.forEach { privilege ->
                            FilterChip(
                                selected = true,
                                onClick = {},
                                label = { Text(privilege.name) },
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

        // 1. Shizuku 卡片
        val shizukuDetail = when (shizuku.availability) {
            ShizukuAvailability.READY -> if (shizuku.serverInfo?.isRoot == true) {
                "已连接（Root 模式，UID=${shizuku.serverInfo.uid}）"
            } else {
                "已连接（ADB Shell 模式，UID=${shizuku.serverInfo?.uid ?: 2000}）"
            }

            ShizukuAvailability.PERMISSION_REQUIRED -> "Shizuku 服务运行中，点击申请授权"
            ShizukuAvailability.STOPPED_OR_DISCONNECTED -> "已安装 Shizuku，但后台服务尚未启动"
            ShizukuAvailability.NOT_INSTALLED -> "未检测到 Shizuku 应用"
        }
        val shizukuActionText = when (shizuku.availability) {
            ShizukuAvailability.READY -> stringResource(R.string.settings_priv_shizuku_action_recheck)
            ShizukuAvailability.STOPPED_OR_DISCONNECTED -> stringResource(R.string.settings_priv_shizuku_action_open)
            else -> stringResource(R.string.settings_priv_shizuku_action_request)
        }
        PrivilegeActionCard(
            title = stringResource(R.string.settings_priv_shizuku_title),
            description = stringResource(R.string.settings_priv_shizuku_desc),
            statusDetail = shizukuDetail,
            badgeText = when {
                shizuku.isReady -> stringResource(R.string.settings_priv_status_granted)
                shizuku.isBinderAlive -> stringResource(R.string.settings_priv_status_pending)
                else -> stringResource(R.string.settings_priv_status_inactive)
            },
            isGranted = shizuku.isReady,
            actionText = shizukuActionText,
            isLoading = uiState.requestingPrivilege == AndroidPrivilege.SHIZUKU,
            enabled = !isAnyRequesting,
            onActionClick = { onRequestPrivilege(AndroidPrivilege.SHIZUKU) },
        )

        // 2. Dhizuku 卡片
        val dhizukuDetail = when {
            overview.dhizukuGranted -> "已授权，Owner: ${overview.dhizukuOwnerComponent ?: "已绑定"}"
            overview.dhizukuInstalledOrActive -> "已激活 Owner (${overview.dhizukuOwnerComponent ?: "未知"})，点击申请权限"
            else -> "未安装 Dhizuku 或尚未激活 Device/Profile Owner"
        }
        PrivilegeActionCard(
            title = stringResource(R.string.settings_priv_dhizuku_title),
            description = stringResource(R.string.settings_priv_dhizuku_desc),
            statusDetail = dhizukuDetail,
            badgeText = when {
                overview.dhizukuGranted -> stringResource(R.string.settings_priv_status_granted)
                overview.dhizukuInstalledOrActive -> stringResource(R.string.settings_priv_status_pending)
                else -> stringResource(R.string.settings_priv_status_inactive)
            },
            isGranted = overview.dhizukuGranted,
            actionText = stringResource(
                if (overview.dhizukuGranted) {
                    R.string.settings_priv_dhizuku_action_recheck
                } else {
                    R.string.settings_priv_dhizuku_action_request
                },
            ),
            isLoading = uiState.requestingPrivilege == AndroidPrivilege.DHIZUKU,
            enabled = !isAnyRequesting,
            onActionClick = { onRequestPrivilege(AndroidPrivilege.DHIZUKU) },
        )

        // 3. 无障碍服务卡片
        val accessibilityGranted = overview.accessibilityConnected || overview.accessibilityEnabled
        val accessibilityDetail = when {
            overview.accessibilityConnected -> "Maid 无障碍服务已连接并运行中"
            overview.accessibilityEnabled -> "系统已启用无障碍开关，等待服务实例绑定"
            else -> "需要在系统「无障碍」设置中开启「Maid 无障碍服务」"
        }
        PrivilegeActionCard(
            title = stringResource(R.string.settings_priv_accessibility_title),
            description = stringResource(R.string.settings_priv_accessibility_desc),
            statusDetail = accessibilityDetail,
            badgeText = if (accessibilityGranted) {
                stringResource(R.string.settings_priv_status_granted)
            } else {
                stringResource(R.string.settings_priv_status_inactive)
            },
            isGranted = accessibilityGranted,
            actionText = stringResource(
                if (accessibilityGranted) {
                    R.string.settings_priv_accessibility_action_recheck
                } else {
                    R.string.settings_priv_accessibility_action_open
                },
            ),
            isLoading = uiState.requestingPrivilege == AndroidPrivilege.ACCESSIBILITY,
            enabled = !isAnyRequesting,
            onActionClick = { onRequestPrivilege(AndroidPrivilege.ACCESSIBILITY) },
        )

        // 4. Root (su / KernelSU / APatch / Magisk) 卡片
        val rootManager = overview.detectedRootManager
        val rootDetail = when {
            overview.rootAvailable -> if (rootManager != null) {
                "已通过 ${rootManager.displayName} (su) 验证 UID=0 Root 权限"
            } else {
                "已通过 su 验证 UID=0 Root 权限"
            }

            rootManager != null && rootManager.requiresManualWhitelistGrant ->
                "检测到 ${rootManager.displayName}（白名单机制，不会自动弹窗），请前往其「超级用户」为 Maid 开启权限"

            uiState.hasCheckedRoot && !overview.suBinaryVisible ->
                "当前进程不可见 su（若使用 KernelSU / APatch，请在管理器「超级用户」中手动授权）"

            uiState.hasCheckedRoot ->
                "未检测到可用 su 或 Root 授权被拒绝"

            rootManager != null ->
                "检测到 ${rootManager.displayName}，点击按钮检测或申请 Root 权限"

            else ->
                "点击按钮将执行 su -c id 以申请或检测 Root 权限"
        }
        val rootBadge = when {
            overview.rootAvailable -> stringResource(R.string.settings_priv_status_granted)
            rootManager != null && rootManager.requiresManualWhitelistGrant ->
                stringResource(R.string.settings_priv_status_pending)

            uiState.hasCheckedRoot -> stringResource(R.string.settings_priv_status_inactive)
            else -> stringResource(R.string.settings_priv_status_unchecked)
        }
        val rootActionText = if (overview.rootAvailable) {
            stringResource(R.string.settings_priv_shizuku_action_recheck)
        } else {
            stringResource(R.string.settings_priv_root_action_request)
        }
        PrivilegeActionCard(
            title = stringResource(R.string.settings_priv_root_title),
            description = stringResource(R.string.settings_priv_root_desc),
            statusDetail = rootDetail,
            badgeText = rootBadge,
            isGranted = overview.rootAvailable,
            actionText = rootActionText,
            isLoading = uiState.requestingPrivilege == AndroidPrivilege.ROOT,
            enabled = !isAnyRequesting,
            onActionClick = { onRequestPrivilege(AndroidPrivilege.ROOT) },
        )

        // 5. 所有文件访问权限 (MANAGE_EXTERNAL_STORAGE) 卡片
        PrivilegeActionCard(
            title = stringResource(R.string.settings_priv_file_management_title),
            description = stringResource(R.string.settings_priv_file_management_desc),
            statusDetail = if (overview.fileManagementGranted) {
                "已授予所有文件访问权限，可直接调用 file_management 工具集管理外部存储文件"
            } else {
                "未授予所有文件访问权限，点击前往系统设置开启"
            },
            badgeText = stringResource(
                if (overview.fileManagementGranted) {
                    R.string.settings_priv_status_granted
                } else {
                    R.string.settings_priv_status_inactive
                },
            ),
            isGranted = overview.fileManagementGranted,
            actionText = stringResource(
                if (overview.fileManagementGranted) {
                    R.string.settings_priv_file_management_action_recheck
                } else {
                    R.string.settings_priv_file_management_action_open
                },
            ),
            isLoading = uiState.requestingPrivilege == AndroidPrivilege.FILE_MANAGEMENT,
            enabled = !isAnyRequesting,
            onActionClick = { onRequestPrivilege(AndroidPrivilege.FILE_MANAGEMENT) },
        )

        // 6. 应用使用情况访问权限 (PACKAGE_USAGE_STATS) 卡片
        PrivilegeActionCard(
            title = stringResource(R.string.settings_priv_usage_stats_title),
            description = stringResource(R.string.settings_priv_usage_stats_desc),
            statusDetail = if (overview.usageStatsGranted) {
                "已授予使用情况访问权限，可直接调用 usage_stats 工具集查询前台与活跃应用"
            } else {
                "未授予使用情况访问权限，点击前往系统「有权访问使用情况的应用」开启"
            },
            badgeText = stringResource(
                if (overview.usageStatsGranted) {
                    R.string.settings_priv_status_granted
                } else {
                    R.string.settings_priv_status_inactive
                },
            ),
            isGranted = overview.usageStatsGranted,
            actionText = stringResource(
                if (overview.usageStatsGranted) {
                    R.string.settings_priv_usage_stats_action_recheck
                } else {
                    R.string.settings_priv_usage_stats_action_open
                },
            ),
            isLoading = uiState.requestingPrivilege == AndroidPrivilege.USAGE_STATS,
            enabled = !isAnyRequesting,
            onActionClick = { onRequestPrivilege(AndroidPrivilege.USAGE_STATS) },
        )

        // 7. 修改系统设置权限 (WRITE_SETTINGS) 卡片
        PrivilegeActionCard(
            title = stringResource(R.string.settings_priv_write_settings_title),
            description = stringResource(R.string.settings_priv_write_settings_desc),
            statusDetail = if (overview.writeSettingsGranted) {
                "已授予修改系统设置权限，可直接调用 system_settings 工具集调节亮度和息屏超时"
            } else {
                "未授予修改系统设置权限，点击前往系统设置开启"
            },
            badgeText = stringResource(
                if (overview.writeSettingsGranted) {
                    R.string.settings_priv_status_granted
                } else {
                    R.string.settings_priv_status_inactive
                },
            ),
            isGranted = overview.writeSettingsGranted,
            actionText = stringResource(
                if (overview.writeSettingsGranted) {
                    R.string.settings_priv_write_settings_action_recheck
                } else {
                    R.string.settings_priv_write_settings_action_open
                },
            ),
            isLoading = uiState.requestingPrivilege == AndroidPrivilege.WRITE_SETTINGS,
            enabled = !isAnyRequesting,
            onActionClick = { onRequestPrivilege(AndroidPrivilege.WRITE_SETTINGS) },
        )

        // 8. 悬浮窗权限 (SYSTEM_ALERT_WINDOW) 卡片
        PrivilegeActionCard(
            title = stringResource(R.string.settings_priv_overlay_title),
            description = stringResource(R.string.settings_priv_overlay_desc),
            statusDetail = if (overview.overlayGranted) {
                "已授予悬浮窗权限（显示在其他应用上层）"
            } else {
                "未授予悬浮窗权限，点击前往系统设置开启"
            },
            badgeText = stringResource(
                if (overview.overlayGranted) {
                    R.string.settings_priv_status_granted
                } else {
                    R.string.settings_priv_status_inactive
                },
            ),
            isGranted = overview.overlayGranted,
            actionText = stringResource(
                if (overview.overlayGranted) {
                    R.string.settings_priv_overlay_action_recheck
                } else {
                    R.string.settings_priv_overlay_action_open
                },
            ),
            isLoading = uiState.requestingPrivilege == AndroidPrivilege.SYSTEM_ALERT_WINDOW,
            enabled = !isAnyRequesting,
            onActionClick = { onRequestPrivilege(AndroidPrivilege.SYSTEM_ALERT_WINDOW) },
        )

        // 9. 截图能力测试卡片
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
                    text = stringResource(R.string.settings_priv_screenshot_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.settings_priv_screenshot_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val shot = uiState.lastScreenshotResult
                val shotError = uiState.lastScreenshotError
                if (shot != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.settings_priv_screenshot_success,
                                shot.backend,
                                shot.width,
                                shot.height,
                                (shot.byteSize / 1024L).coerceAtLeast(1L),
                                shot.filePath,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                } else if (!shotError.isNullOrBlank()) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = shotError,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                OutlinedButton(
                    onClick = onCaptureTestScreenshot,
                    enabled = !uiState.isCapturingScreenshot,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (uiState.isCapturingScreenshot) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.settings_priv_screenshot_testing))
                    } else {
                        Text(stringResource(R.string.settings_priv_screenshot_action))
                    }
                }
            }
        }
    }
}

@Composable
private fun PrivilegeActionCard(
    title: String,
    description: String,
    statusDetail: String,
    badgeText: String,
    isGranted: Boolean,
    actionText: String,
    isLoading: Boolean,
    enabled: Boolean,
    onActionClick: () -> Unit,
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
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (isGranted) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    contentColor = if (isGranted) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text(
                text = statusDetail,
                style = MaterialTheme.typography.bodySmall,
                color = if (isGranted) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )

            Button(
                onClick = onActionClick,
                enabled = enabled && !isLoading,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(actionText)
            }
        }
    }
}

@Composable
internal fun PersonaManagementContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onRefreshPersonaPresets: () -> Unit,
    onOpenAddPersonaDialog: () -> Unit,
    onSelectPersonaPreset: (PersonaPreset) -> Unit,
    onDeletePersonaPreset: (PersonaPreset) -> Unit,
    onPersonaTextChanged: (String) -> Unit,
    onSavePersona: () -> Unit,
    onClearPersona: () -> Unit,
) {
    val focusManager = LocalFocusManager.current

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
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_persona),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(10.dp)
                                .size(22.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_persona_intro_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.settings_persona_intro_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.settings_persona_presets_title),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilledTonalButton(
                            onClick = onOpenAddPersonaDialog,
                            enabled = !uiState.isSavingPersona,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_add),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.settings_persona_add))
                        }
                        TextButton(
                            onClick = onRefreshPersonaPresets,
                            enabled = !uiState.isScanningPersonas && !uiState.isSavingPersona,
                        ) {
                            Text(stringResource(R.string.settings_persona_presets_rescan))
                        }
                    }
                }

                when {
                    uiState.isScanningPersonas -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Text(
                                text = stringResource(R.string.settings_persona_presets_scanning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    uiState.personaPresets.isEmpty() -> {
                        Text(
                            text = stringResource(R.string.settings_persona_presets_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    else -> {
                        Text(
                            text = stringResource(
                                R.string.settings_persona_presets_count,
                                uiState.personaPresets.size,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            uiState.personaPresets.forEach { preset ->
                                val isSelected = uiState.draftSelectedPresetId == preset.id
                                FilterChip(
                                    selected = isSelected,
                                    onClick = { onSelectPersonaPreset(preset) },
                                    enabled = !uiState.isSavingPersona,
                                    label = { Text(preset.name) },
                                    leadingIcon = if (isSelected) {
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
                                    trailingIcon = if (preset.isCustom) {
                                        {
                                            IconButton(
                                                onClick = { onDeletePersonaPreset(preset) },
                                                enabled = !uiState.isSavingPersona,
                                                modifier = Modifier.size(18.dp),
                                            ) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_close),
                                                    contentDescription = stringResource(R.string.settings_persona_delete_custom),
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_persona_editor_title),
                    style = MaterialTheme.typography.titleSmall,
                )

                val selectedPreset = uiState.draftSelectedPresetId?.let { id ->
                    uiState.personaPresets.firstOrNull { it.id == id }
                }
                val statusText = when {
                    selectedPreset != null -> stringResource(
                        R.string.settings_persona_status_preset,
                        selectedPreset.name,
                    )
                    uiState.draftPersonaText.isNotBlank() -> stringResource(
                        R.string.settings_persona_status_custom,
                    )
                    else -> stringResource(R.string.settings_persona_status_default)
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )

                OutlinedTextField(
                    value = uiState.draftPersonaText,
                    onValueChange = onPersonaTextChanged,
                    enabled = !uiState.isSavingPersona,
                    label = { Text(stringResource(R.string.settings_persona_editor_label)) },
                    placeholder = {
                        Text(stringResource(R.string.settings_persona_editor_placeholder))
                    },
                    supportingText = {
                        Text(stringResource(R.string.settings_persona_editor_helper))
                    },
                    minLines = 5,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            onSavePersona()
                        },
                        enabled = !uiState.isSavingPersona,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (uiState.isSavingPersona) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(stringResource(R.string.settings_persona_save))
                    }

                    OutlinedButton(
                        onClick = {
                            focusManager.clearFocus()
                            onClearPersona()
                        },
                        enabled = !uiState.isSavingPersona &&
                            (uiState.draftPersonaText.isNotBlank() || uiState.savedPersonaConfig.isConfigured),
                    ) {
                        Text(stringResource(R.string.settings_persona_clear))
                    }
                }
            }
        }
    }
}

@Composable
internal fun AddPersonaDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, content: String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var content by rememberSaveable { mutableStateOf("") }
    val canConfirm = name.trim().isNotEmpty() && content.trim().isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_persona_add_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.settings_persona_add_name_label)) },
                    placeholder = { Text(stringResource(R.string.settings_persona_add_name_placeholder)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text(stringResource(R.string.settings_persona_add_content_label)) },
                    placeholder = { Text(stringResource(R.string.settings_persona_editor_placeholder)) },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name, content) },
                enabled = canConfirm,
            ) {
                Text(stringResource(R.string.settings_persona_add_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}

@Composable
internal fun ModelSafetyContent(
    safetyConfig: ModelSafetyConfig,
    contentPadding: PaddingValues,
    onApplySafetyLevel: (ModelSafetyLevel) -> Unit,
    onUpdateSafetyConfig: ((ModelSafetyConfig) -> ModelSafetyConfig) -> Unit,
    onResetSafetyConfig: () -> Unit,
) {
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
                    text = stringResource(R.string.settings_model_safety_intro_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.settings_model_safety_intro_desc),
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
                        text = stringResource(R.string.settings_model_safety_level_title),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (safetyConfig.safetyLevel == ModelSafetyLevel.CUSTOM) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        ) {
                            Text(
                                text = stringResource(R.string.settings_model_safety_level_custom),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        ModelSafetyLevel.STRICT to R.string.settings_model_safety_level_strict,
                        ModelSafetyLevel.BALANCED to R.string.settings_model_safety_level_balanced,
                        ModelSafetyLevel.UNRESTRICTED to R.string.settings_model_safety_level_unrestricted,
                    ).forEach { (level, labelRes) ->
                        val selected = safetyConfig.safetyLevel == level
                        FilterChip(
                            selected = selected,
                            onClick = { onApplySafetyLevel(level) },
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

                val levelDescRes = when (safetyConfig.safetyLevel) {
                    ModelSafetyLevel.STRICT -> R.string.settings_model_safety_level_strict_desc
                    ModelSafetyLevel.BALANCED -> R.string.settings_model_safety_level_balanced_desc
                    ModelSafetyLevel.UNRESTRICTED -> R.string.settings_model_safety_level_unrestricted_desc
                    ModelSafetyLevel.CUSTOM -> R.string.settings_model_safety_level_balanced_desc
                }
                if (safetyConfig.safetyLevel != ModelSafetyLevel.CUSTOM) {
                    Text(
                        text = stringResource(levelDescRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (safetyConfig.hasHighRiskEnabled) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.settings_model_safety_high_risk_warning),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp),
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_model_safety_toggles_title),
                    style = MaterialTheme.typography.titleSmall,
                )

                SafetyToggleRow(
                    title = stringResource(R.string.settings_model_safety_shell_title),
                    description = stringResource(R.string.settings_model_safety_shell_desc),
                    checked = safetyConfig.allowShellExecution,
                    onCheckedChange = { checked ->
                        onUpdateSafetyConfig { it.copy(allowShellExecution = checked) }
                    },
                )
                HorizontalDivider()
                SafetyToggleRow(
                    title = stringResource(R.string.settings_model_safety_block_dangerous_title),
                    description = stringResource(R.string.settings_model_safety_block_dangerous_desc),
                    checked = safetyConfig.blockDangerousShellCommands,
                    onCheckedChange = { checked ->
                        onUpdateSafetyConfig { it.copy(blockDangerousShellCommands = checked) }
                    },
                )
                HorizontalDivider()
                SafetyToggleRow(
                    title = stringResource(R.string.settings_model_safety_app_lifecycle_title),
                    description = stringResource(R.string.settings_model_safety_app_lifecycle_desc),
                    checked = safetyConfig.allowAppLifecycleControl,
                    onCheckedChange = { checked ->
                        onUpdateSafetyConfig { it.copy(allowAppLifecycleControl = checked) }
                    },
                )
                HorizontalDivider()
                SafetyToggleRow(
                    title = stringResource(R.string.settings_model_safety_display_title),
                    description = stringResource(R.string.settings_model_safety_display_desc),
                    checked = safetyConfig.allowDisplayModification,
                    onCheckedChange = { checked ->
                        onUpdateSafetyConfig { it.copy(allowDisplayModification = checked) }
                    },
                )
                HorizontalDivider()
                SafetyToggleRow(
                    title = stringResource(R.string.settings_model_safety_device_policy_title),
                    description = stringResource(R.string.settings_model_safety_device_policy_desc),
                    checked = safetyConfig.allowDevicePolicyControl,
                    onCheckedChange = { checked ->
                        onUpdateSafetyConfig { it.copy(allowDevicePolicyControl = checked) }
                    },
                )
                HorizontalDivider()
                SafetyToggleRow(
                    title = stringResource(R.string.settings_model_safety_root_title),
                    description = stringResource(R.string.settings_model_safety_root_desc),
                    checked = safetyConfig.allowRootOperations,
                    onCheckedChange = { checked ->
                        onUpdateSafetyConfig { it.copy(allowRootOperations = checked) }
                    },
                )
                HorizontalDivider()
                SafetyToggleRow(
                    title = stringResource(R.string.settings_model_safety_llm_api_key_title),
                    description = stringResource(R.string.settings_model_safety_llm_api_key_desc),
                    checked = safetyConfig.allowLocalLlmApiKeyAccess,
                    onCheckedChange = { checked ->
                        onUpdateSafetyConfig { it.copy(allowLocalLlmApiKeyAccess = checked) }
                    },
                )
            }
        }

        OutlinedButton(
            onClick = onResetSafetyConfig,
            enabled = safetyConfig != ModelSafetyConfig.DEFAULT,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
        ) {
            Text(stringResource(R.string.settings_model_safety_reset))
        }
    }
}

@Composable
internal fun AgentStepsContent(
    uiState: SettingsUiState,
    contentPadding: PaddingValues,
    onChatStepInputChanged: (String) -> Unit,
    onPlannerStepInputChanged: (String) -> Unit,
    onPlannerCheckpointInputChanged: (String) -> Unit,
    onDeviceActionStepInputChanged: (String) -> Unit,
    onToggleCrossChatMemory: (Boolean) -> Unit,
    onSaveAgentStepConfigs: () -> Unit,
    onResetAgentStepConfigs: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val chatParsed = uiState.draftChatStepInput.toIntOrNull()
    val plannerStepParsed = uiState.draftPlannerStepInput.toIntOrNull()
    val plannerCheckpointParsed = uiState.draftPlannerCheckpointInput.toIntOrNull()
    val deviceParsed = uiState.draftDeviceActionStepInput.toIntOrNull()

    val isChatValid = chatParsed != null && chatParsed >= AgentStepConfig.MIN_AGENT_ITERATIONS
    val isPlannerStepValid = plannerStepParsed != null &&
        plannerStepParsed >= AgentStepConfig.MIN_AGENT_ITERATIONS
    val isPlannerCheckpointValid = plannerCheckpointParsed != null &&
        plannerCheckpointParsed >= AgentStepConfig.MIN_CHECKPOINTS
    val isDeviceValid = deviceParsed != null && deviceParsed >= AgentStepConfig.MIN_AGENT_ITERATIONS

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_agent_steps_intro_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = stringResource(R.string.settings_agent_steps_intro_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SafetyToggleRow(
                    title = stringResource(R.string.settings_cross_chat_memory_title),
                    description = stringResource(R.string.settings_cross_chat_memory_desc),
                    checked = uiState.savedAgentStepConfig.enableCrossChatMemory,
                    onCheckedChange = onToggleCrossChatMemory,
                )
                HorizontalDivider()
                AgentStepFieldEditor(
                    title = stringResource(R.string.settings_agent_steps_chat_title),
                    description = stringResource(R.string.settings_agent_steps_chat_desc),
                    estimateText = chatParsed?.let {
                        stringResource(
                            R.string.settings_agent_steps_chat_estimate,
                            AgentStepConfig.estimateChatToolCalls(it),
                        )
                    },
                    valueText = uiState.draftChatStepInput,
                    isValid = isChatValid,
                    min = AgentStepConfig.MIN_AGENT_ITERATIONS,
                    stepDelta = 8,
                    presets = listOf(32, 64, 128, 256, 1000),
                    enabled = !uiState.isSavingAgentSteps,
                    onValueChange = onChatStepInputChanged,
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
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_agent_steps_planner_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                AgentStepFieldEditor(
                    title = stringResource(R.string.settings_agent_steps_planner_step_label),
                    description = stringResource(R.string.settings_agent_steps_planner_step_desc),
                    estimateText = plannerStepParsed?.let {
                        stringResource(
                            R.string.settings_agent_steps_planner_step_estimate,
                            AgentStepConfig.estimatePlannerToolCallsPerCheckpoint(it),
                        )
                    },
                    valueText = uiState.draftPlannerStepInput,
                    isValid = isPlannerStepValid,
                    min = AgentStepConfig.MIN_AGENT_ITERATIONS,
                    stepDelta = 8,
                    presets = listOf(32, 64, 128, 256, 1000),
                    enabled = !uiState.isSavingAgentSteps,
                    onValueChange = onPlannerStepInputChanged,
                )
                HorizontalDivider()
                AgentStepFieldEditor(
                    title = stringResource(R.string.settings_agent_steps_planner_checkpoint_label),
                    description = stringResource(R.string.settings_agent_steps_planner_checkpoint_desc),
                    estimateText = null,
                    valueText = uiState.draftPlannerCheckpointInput,
                    isValid = isPlannerCheckpointValid,
                    min = AgentStepConfig.MIN_CHECKPOINTS,
                    stepDelta = 2,
                    presets = listOf(8, 16, 32, 64, 200),
                    enabled = !uiState.isSavingAgentSteps,
                    onValueChange = onPlannerCheckpointInputChanged,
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AgentStepFieldEditor(
                    title = stringResource(R.string.settings_agent_steps_device_title),
                    description = stringResource(R.string.settings_agent_steps_device_desc),
                    estimateText = deviceParsed?.let {
                        stringResource(
                            R.string.settings_agent_steps_device_estimate,
                            AgentStepConfig.estimateDeviceActionToolCalls(it),
                        )
                    },
                    valueText = uiState.draftDeviceActionStepInput,
                    isValid = isDeviceValid,
                    min = AgentStepConfig.MIN_AGENT_ITERATIONS,
                    stepDelta = 12,
                    presets = listOf(48, 96, 160, 300, 1000),
                    enabled = !uiState.isSavingAgentSteps,
                    onValueChange = onDeviceActionStepInputChanged,
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = {
                    focusManager.clearFocus()
                    onResetAgentStepConfigs()
                },
                enabled = !uiState.isSavingAgentSteps,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.settings_agent_steps_reset))
            }
            Button(
                onClick = {
                    focusManager.clearFocus()
                    onSaveAgentStepConfigs()
                },
                enabled = !uiState.isSavingAgentSteps &&
                    isChatValid &&
                    isPlannerStepValid &&
                    isPlannerCheckpointValid &&
                    isDeviceValid,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.settings_agent_steps_save))
            }
        }
    }
}

@Composable
private fun AgentStepFieldEditor(
    title: String,
    description: String,
    estimateText: String?,
    valueText: String,
    isValid: Boolean,
    min: Int,
    stepDelta: Int,
    presets: List<Int>,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
) {
    val currentInt = valueText.toIntOrNull() ?: min
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!estimateText.isNullOrBlank()) {
            Text(
                text = estimateText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilledTonalButton(
                onClick = {
                    val next = (currentInt - stepDelta).coerceAtLeast(min)
                    onValueChange(next.toString())
                },
                enabled = enabled && currentInt > min,
            ) {
                Text("-$stepDelta")
            }
            OutlinedTextField(
                value = valueText,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                isError = !isValid,
                supportingText = {
                    Text(stringResource(R.string.settings_agent_steps_range_hint, min))
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                ),
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(
                onClick = {
                    val next = (currentInt.toLong() + stepDelta)
                        .coerceAtMost(Int.MAX_VALUE.toLong())
                        .toInt()
                    onValueChange(next.toString())
                },
                enabled = enabled && currentInt < Int.MAX_VALUE,
            ) {
                Text("+$stepDelta")
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            presets.forEach { preset ->
                FilterChip(
                    selected = valueText.toIntOrNull() == preset,
                    onClick = { onValueChange(preset.toString()) },
                    enabled = enabled,
                    label = { Text(preset.toString()) },
                )
            }
        }
    }
}

@Composable
internal fun SafetyToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
