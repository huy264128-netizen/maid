package top.aaa000111.maid.androidtool

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import top.aaa000111.maid.settings.ModelSafetyRepository
import top.aaa000111.maid.shizuku.ShizukuManager

/**
 * 通用 Shell 命令执行工具集：通过 Shizuku 或 Root 权限执行命令并返回完整标准输出、错误与退出码。
 *
 * 支持权限：`SHIZUKU`、`ROOT`（持有其中之一即可加载）。
 */
@Suppress("unused")
class ShellToolSet : AndroidToolSet() {

    override val name: String = "shell"

    override fun requiredPrivileges(): Set<AndroidPrivilege> = setOf(
        AndroidPrivilege.SHIZUKU,
        AndroidPrivilege.ROOT,
    )

    @Tool
    @LLMDescription("Execute a single shell command using Shizuku or Root and return exit code, stdout, and stderr.")
    suspend fun executeShell(
        @LLMDescription("Shell command string to run via /system/bin/sh -c.") command: String,
        @LLMDescription("Optional working directory path.") workingDir: String? = null,
        @LLMDescription("Command timeout in milliseconds (default 15000).") timeoutMs: Long = 15_000L,
        @LLMDescription("Prefer su (root) when available instead of Shizuku (default false).") preferRoot: Boolean = false,
    ): String {
        val safetyConfig = ModelSafetyRepository.getSafetyConfigOrDefault()
        val argsJson = buildJsonObject {
            put("command", JsonPrimitive(command))
            put("preferRoot", JsonPrimitive(preferRoot))
        }.toString()
        safetyConfig.evaluateToolCall("executeShell", argsJson)?.let { blockedReason ->
            return blockedReason
        }

        val safeTimeout = timeoutMs.coerceIn(500L, 120_000L)
        val rootAllowed = safetyConfig.allowRootOperations
        val shizukuReady = PrivilegeBackend.isShizukuReady()
        val shizukuIsRoot = shizukuReady && PrivilegeBackend.isRootShizukuReady()

        val useRootFirst = preferRoot && rootAllowed && PrivilegeBackend.isRootAvailable()
        val backend = when {
            useRootFirst -> "root"
            shizukuReady && (!shizukuIsRoot || rootAllowed) -> "shizuku"
            rootAllowed && PrivilegeBackend.isRootAvailable() -> "root"
            shizukuIsRoot -> {
                return "Blocked by Model Safety Policy (${safetyConfig.safetyLevel.name}): " +
                    "Shizuku is currently running as UID 0 (Root), and Root operations are disabled in Settings -> 模型安全性."
            }
            PrivilegeBackend.isRootAvailable() -> {
                return "Blocked by Model Safety Policy (${safetyConfig.safetyLevel.name}): " +
                    "Shizuku is unavailable and Root fallback is disabled in Settings -> 模型安全性."
            }
            else -> return "No available privilege (Shizuku / Root) to execute shell command"
        }

        val result = if (backend == "root") {
            PrivilegeBackend.execRootShell(command, workingDir, safeTimeout)
        } else {
            ShizukuManager.execShell(command, workingDir = workingDir, timeoutMillis = safeTimeout)
        }
        return PrivilegeBackend.formatShellResult(result, backend)
    }
}
