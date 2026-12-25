package top.aaa000111.maid.skill

import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.reflect.tools
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.aaa000111.maid.learning.TaskExecutionContext
import top.aaa000111.maid.prompt.PromptResources

private const val MAX_AUTO_ACTIVATED_SKILLS = 2
private const val MAX_RECOMMENDED_SKILLS = 3

internal suspend fun withTaskSkills(registry: ToolRegistry): ToolRegistry {
    val task = currentCoroutineContext()[TaskExecutionContext] ?: return registry
    return registry + ToolRegistry {
        tools(SkillToolSet(task.recorder.skillRepository, task.skillContext))
    }
}

internal suspend fun taskSkillGuidance(
    intentQuery: String = "",
    agentType: String? = null,
    availablePrivileges: Set<String>? = null,
    includeCatalog: Boolean = false,
    autoActivateExplicit: Boolean = true,
): String {
    val task = currentCoroutineContext()[TaskExecutionContext] ?: return ""
    val effectiveAgentType = agentType?.takeIf { it.isNotBlank() } ?: task.agentType
    val normalizedPrivileges = availablePrivileges?.mapTo(HashSet()) { it.trim().uppercase().replace('-', '_') }

    val matches = if (intentQuery.isNotBlank()) {
        SkillResolver.matchIntent(
            context = task.skillContext,
            intentQuery = intentQuery,
            agentType = effectiveAgentType,
            availablePrivileges = normalizedPrivileges,
            limit = MAX_AUTO_ACTIVATED_SKILLS + MAX_RECOMMENDED_SKILLS,
        )
    } else {
        emptyList()
    }

    val sections = mutableListOf(SkillToolSet.PROMPT_GUIDANCE.trim())

    val explicitMatches = if (autoActivateExplicit) {
        matches.filter { it.confidence == MatchConfidence.EXPLICIT }.take(MAX_AUTO_ACTIVATED_SKILLS)
    } else {
        emptyList()
    }

    val activatedIds = linkedSetOf<String>()
    if (explicitMatches.isNotEmpty()) {
        val activatedBlocks = mutableListOf<String>()
        for (match in explicitMatches) {
            val descriptor = match.descriptor
            val content = runCatching {
                task.recorder.skillRepository.read(descriptor.id, descriptor.versionHash, "SKILL.md")
            }.getOrNull() ?: continue
            task.recordSkill(descriptor, "SKILL.md", activationMode = "AUTO_EXPLICIT")
            activatedIds += descriptor.id
            val missing = resolveMissingPrivileges(descriptor, normalizedPrivileges)
            val missingAttr = if (missing.isEmpty()) "" else """ missing_privileges="${missing.joinToString(",")}""""
            activatedBlocks += """<activated_skill id="${descriptor.id}" version="${descriptor.versionHash}"$missingAttr>
$content
</activated_skill>"""
        }
        if (activatedBlocks.isNotEmpty()) {
            sections += PromptResources.read("skill/activated_intro.md").trim() + "\n" +
                activatedBlocks.joinToString("\n\n")
        }
    }

    val recommendedMatches = matches
        .filter { it.descriptor.id !in activatedIds }
        .take(MAX_RECOMMENDED_SKILLS)
    if (recommendedMatches.isNotEmpty()) {
        recommendedMatches.forEach { task.markRecommendedSkill(it.descriptor.id) }
        val recommendedJson = buildJsonArray {
            recommendedMatches.forEach { match ->
                val descriptor = match.descriptor
                val missing = resolveMissingPrivileges(descriptor, normalizedPrivileges)
                add(buildJsonObject {
                    put("id", descriptor.id)
                    put("description", descriptor.description)
                    put("confidence", match.confidence.name)
                    put("matchedReasons", JsonArray(match.matchedReasons.map { JsonPrimitive(it) }))
                    if (missing.isNotEmpty()) {
                        put("missingPrivileges", JsonArray(missing.map { JsonPrimitive(it) }))
                    }
                })
            }
        }
        sections += PromptResources.read("skill/recommended_intro.md").trim() +
            "\nrecommended_skills: $recommendedJson"
    }

    if (includeCatalog) {
        val skills = SkillResolver.resolve(task.skillContext)
        val catalog = buildJsonArray {
            skills.forEach { skill ->
                add(buildJsonObject {
                    put("id", skill.id)
                    put("description", skill.description)
                })
            }
        }
        sections += "skill_catalog: $catalog"
    }

    return "\n" + sections.joinToString("\n\n") + "\n"
}

private fun resolveMissingPrivileges(
    descriptor: SkillDescriptor,
    availablePrivileges: Set<String>?,
): List<String> {
    if (availablePrivileges == null || descriptor.requiredPrivileges.isEmpty()) return emptyList()
    // 与 AndroidToolSet 保持一致：requiredPrivileges 满足任意一项即视为可用。
    return if (descriptor.requiredPrivileges.any { it in availablePrivileges }) {
        emptyList()
    } else {
        descriptor.requiredPrivileges.sorted()
    }
}
