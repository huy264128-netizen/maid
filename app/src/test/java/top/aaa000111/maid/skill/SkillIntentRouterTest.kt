package top.aaa000111.maid.skill

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.aaa000111.maid.learning.TaskEvidenceRepository
import top.aaa000111.maid.learning.TaskRecorder
import java.nio.file.Files

class SkillIntentRouterTest {
    @get:Rule val temporary = TemporaryFolder()

    private val skillsRoot get() = temporary.root.toPath().resolve("skills")
    private val tasksRoot get() = temporary.root.toPath().resolve("tasks")

    private fun bundledStyleAppDownloadSkill() = mapOf(
        "SKILL.md" to """
            ---
            name: android-app-download
            description: 下载 Android App、查找官方 APK 或交付安装包时使用。涵盖 Web 搜索、来源查证、版本和 ABI 选择、下载验证与会话附件交付。
            triggers:
              - 下载应用
              - 下载软件
              - 下载 安装包
              - 下载 APK
              - 找 安装包
              - 找 官方 APK
              - download apk
              - download android app
            negative_triggers:
              - 写一个 Android App
              - 编译 APK
              - 打包 APK
              - 反编译 APK
            tags: [android, apk, download, installer]
            agents: [CHAT, PLANNER, RESEARCH, BROWSER, LINUX]
            ---

            # 下载 Android App
            ANDROID_APP_DOWNLOAD_BODY
        """.trimIndent(),
    )

    private fun bundledStyleVerificationSkill() = mapOf(
        "SKILL.md" to """
            ---
            name: task-verification
            description: 任务结果验证与失败排查，适用于设备操作、文件处理和多步任务的完成检查。
            triggers:
              - 检查任务结果
              - 检查 成功
              - 验证结果
              - 确认是否成功
              - 排查 失败
              - 核对 结果
              - verify task result
              - troubleshoot failure
            negative_triggers:
              - 写单元测试
              - 写一段验证代码
            tags: [verification, troubleshooting, checklist]
            agents: [CHAT, PLANNER, DEVICE, LINUX, RESEARCH, BROWSER]
            ---

            # 任务结果验证
            TASK_VERIFICATION_BODY
        """.trimIndent(),
    )

    private fun privilegedDeviceSkill() = mapOf(
        "SKILL.md" to """
            ---
            name: adb-shell-audit
            description: 通过 Shell 审计应用权限与后台服务状态。
            triggers:
              - 审计 应用权限
              - shell audit
            tags: [shell, audit]
            agents: [DEVICE]
            requires: [SHIZUKU, ROOT]
            ---

            # Shell 审计
            ADB_SHELL_AUDIT_BODY
        """.trimIndent(),
    )

    @Test fun frontmatterParsesStructuredListsAndPersistsInIndex() = runBlocking {
        val repository = SkillRepository(skillsRoot)
        val installed = repository.install(privilegedDeviceSkill())

        assertEquals(listOf("审计 应用权限", "shell audit"), installed.triggers)
        assertEquals(listOf("shell", "audit"), installed.tags)
        assertEquals(setOf("DEVICE"), installed.applicableAgents)
        assertEquals(setOf("SHIZUKU", "ROOT"), installed.requiredPrivileges)

        val reopened = SkillRepository(skillsRoot).snapshot().catalog.getValue("adb-shell-audit")
        assertEquals(installed, reopened)
    }

    @Test fun legacyActiveIndexWithoutMetadataFieldsStillLoadsCleanly() = runBlocking {
        val repository = SkillRepository(skillsRoot)
        val installed = repository.install(
            mapOf("SKILL.md" to "---\nname: legacy-skill\ndescription: Legacy single line\n---\nlegacy body"),
        )
        // 模拟旧版 active.json（不含新字段）
        Files.writeString(
            skillsRoot.resolve("active.json"),
            """{"legacy-skill":{"name":"legacy-skill","description":"Legacy single line","versionHash":"${installed.versionHash}","source":"local"}}""",
        )

        val reopened = SkillRepository(skillsRoot).snapshot().catalog.getValue("legacy-skill")
        assertEquals("legacy-skill", reopened.id)
        assertTrue(reopened.triggers.isEmpty())
        assertTrue(reopened.negativeTriggers.isEmpty())
        assertTrue(reopened.tags.isEmpty())
        assertTrue(reopened.applicableAgents.isEmpty())
        assertTrue(reopened.requiredPrivileges.isEmpty())
    }

    @Test fun bilingualIntentRoutingMatchesChineseAndEnglishAndSuppressesNoise() = runBlocking {
        val repository = SkillRepository(skillsRoot)
        repository.install(bundledStyleAppDownloadSkill())
        repository.install(bundledStyleVerificationSkill())
        val context = repository.snapshot()

        val downloadMatches = SkillResolver.matchIntent(
            context = context,
            intentQuery = "帮我找一下 F-Droid 官方安装包并下载",
            agentType = "CHAT",
        )
        assertEquals("android-app-download", downloadMatches.first().descriptor.id)
        assertEquals(MatchConfidence.HIGH, downloadMatches.first().confidence)

        val englishDownloadMatches = SkillResolver.matchIntent(
            context = context,
            intentQuery = "Please help me download apk for Signal",
            agentType = "PLANNER",
        )
        assertEquals("android-app-download", englishDownloadMatches.first().descriptor.id)

        val verificationMatches = SkillResolver.matchIntent(
            context = context,
            intentQuery = "检查刚才的操作是不是真的成功了",
            agentType = "CHAT",
        )
        assertEquals("task-verification", verificationMatches.first().descriptor.id)

        // negative_triggers 抑制误触发
        val negativeMatches = SkillResolver.matchIntent(
            context = context,
            intentQuery = "帮我写一个 Android App 并打包 APK",
            agentType = "CHAT",
        )
        assertTrue(negativeMatches.none { it.descriptor.id == "android-app-download" })

        // 无关闲聊与普通任务不应触发任何技能推荐
        assertTrue(SkillResolver.matchIntent(context, "你好", agentType = "CHAT").isEmpty())
        assertTrue(SkillResolver.matchIntent(context, "今天北京天气怎么样", agentType = "CHAT").isEmpty())
        assertTrue(SkillResolver.matchIntent(context, "帮我把明天早上八点的闹钟打开", agentType = "CHAT").isEmpty())
    }

    @Test fun explicitInvocationAutoPreloadsBodyAndRecordsAutoExplicitEvidence() = runBlocking {
        val repository = SkillRepository(skillsRoot)
        repository.install(bundledStyleVerificationSkill())
        val evidenceRepo = TaskEvidenceRepository(tasksRoot)
        val recorder = TaskRecorder(evidenceRepo, repository)

        val guidance = recorder.run("session-explicit") {
            taskSkillGuidance(
                intentQuery = "使用 task-verification 技能检查刚才的结果",
                agentType = "CHAT",
            )
        }

        assertTrue(guidance.contains("<activated_skill id=\"task-verification\""))
        assertTrue(guidance.contains("TASK_VERIFICATION_BODY"))
        assertFalse(guidance.contains("recommended_skills:"))

        val recorded = evidenceRepo.list().single().skills.single()
        assertEquals("task-verification", recorded.skillId)
        assertEquals("SKILL.md", recorded.filePath)
        assertEquals("AUTO_EXPLICIT", recorded.activationMode)
    }

    @Test fun slashAndAtInvocationPreloadWithoutFalsePositivesOnBareWords() = runBlocking {
        val repository = SkillRepository(skillsRoot)
        repository.install(bundledStyleAppDownloadSkill())
        val context = repository.snapshot()

        assertEquals(
            MatchConfidence.EXPLICIT,
            SkillResolver.matchIntent(context, "@android-app-download 帮我下 Telegram").first().confidence,
        )
        assertEquals(
            MatchConfidence.EXPLICIT,
            SkillResolver.matchIntent(context, "/android-app-download Signal").first().confidence,
        )

        repository.install(
            mapOf("SKILL.md" to "---\nname: example\ndescription: Example procedure\n---\nSECRET_BODY"),
        )
        val updatedContext = repository.snapshot()
        val bareMention = SkillResolver.matchIntent(updatedContext, "Use example")
        assertEquals("example", bareMention.first().descriptor.id)
        assertEquals(MatchConfidence.HIGH, bareMention.first().confidence)
    }

    @Test fun recommendedSkillGuidanceReportsMissingPrivilegesAndMarksRecommendedModeOnRead() = runBlocking {
        val repository = SkillRepository(skillsRoot)
        repository.install(privilegedDeviceSkill())
        val evidenceRepo = TaskEvidenceRepository(tasksRoot)
        val recorder = TaskRecorder(evidenceRepo, repository)

        val guidanceWithoutPriv = recorder.run("session-rec-missing") {
            val guidance = taskSkillGuidance(
                intentQuery = "请帮我做一次 shell audit 审计应用权限",
                agentType = "DEVICE",
                availablePrivileges = setOf("ACCESSIBILITY"),
            )
            // 仅推荐时不应提前写入 SkillUseEvidence
            assertTrue(evidenceRepo.list().single().skills.isEmpty())

            // 模型随后调用 readSkill 时应记录为 RECOMMENDED
            val task = currentCoroutineContext()[top.aaa000111.maid.learning.TaskExecutionContext]!!
            SkillToolSet(repository, task.skillContext).readSkill("adb-shell-audit")
            guidance
        }

        assertTrue(guidanceWithoutPriv.contains("recommended_skills:"))
        assertTrue(guidanceWithoutPriv.contains("\"id\":\"adb-shell-audit\""))
        assertTrue(guidanceWithoutPriv.contains("\"missingPrivileges\":[\"ROOT\",\"SHIZUKU\"]"))
        assertFalse(guidanceWithoutPriv.contains("ADB_SHELL_AUDIT_BODY"))

        val recorded = evidenceRepo.list().single().skills.single()
        assertEquals("adb-shell-audit", recorded.skillId)
        assertEquals("RECOMMENDED", recorded.activationMode)

        // 持有任意一项声明权限（SHIZUKU）时，不再提示 missingPrivileges
        val guidanceWithPriv = recorder.run("session-rec-ok") {
            taskSkillGuidance(
                intentQuery = "请帮我做一次 shell audit 审计应用权限",
                agentType = "DEVICE",
                availablePrivileges = setOf("SHIZUKU"),
            )
        }
        assertTrue(guidanceWithPriv.contains("\"id\":\"adb-shell-audit\""))
        assertFalse(guidanceWithPriv.contains("\"missingPrivileges\":"))
    }

    @Test fun bundledAssetSkillsParseCleanlyAndMatchRealQueries() = runBlocking {
        val repository = SkillRepository(skillsRoot)
        val assetDir = java.nio.file.Paths.get("src/main/assets/skills")
        for (id in listOf("task-verification", "android-app-download")) {
            val content = Files.readString(assetDir.resolve(id).resolve("SKILL.md"))
            val descriptor = repository.install(mapOf("SKILL.md" to content), source = "bundled")
            assertEquals(id, descriptor.id)
            assertTrue("Expected triggers on bundled skill $id", descriptor.triggers.isNotEmpty())
            assertTrue("Expected agents on bundled skill $id", descriptor.applicableAgents.isNotEmpty())
        }
        val context = repository.snapshot()
        assertEquals(
            "android-app-download",
            SkillResolver.matchIntent(context, "帮我下载 F-Droid 官方 APK", agentType = "CHAT").first().descriptor.id,
        )
        assertEquals(
            "task-verification",
            SkillResolver.matchIntent(context, "帮我核对刚才的操作结果是不是成功了", agentType = "CHAT").first().descriptor.id,
        )
    }

    @Test fun agentAffinityPrioritizesMatchingAgentOverNonMatchingAgent() = runBlocking {
        val repository = SkillRepository(skillsRoot)
        repository.install(
            mapOf(
                "SKILL.md" to """
                    ---
                    name: browser-flow
                    description: 网页表单处理流程
                    triggers: [处理网页表单]
                    agents: [BROWSER]
                    ---
                    browser body
                """.trimIndent(),
            ),
        )
        repository.install(
            mapOf(
                "SKILL.md" to """
                    ---
                    name: linux-flow
                    description: 网页表单处理流程
                    triggers: [处理网页表单]
                    agents: [LINUX]
                    ---
                    linux body
                """.trimIndent(),
            ),
        )
        val context = repository.snapshot()

        val browserResult = SkillResolver.matchIntent(context, "处理网页表单", agentType = "BROWSER")
        assertEquals("browser-flow", browserResult.first().descriptor.id)

        val linuxResult = SkillResolver.matchIntent(context, "处理网页表单", agentType = "LINUX")
        assertEquals("linux-flow", linuxResult.first().descriptor.id)
    }
}
