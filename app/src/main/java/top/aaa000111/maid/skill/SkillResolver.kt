package top.aaa000111.maid.skill

enum class MatchConfidence { EXPLICIT, HIGH, MEDIUM }

data class SkillMatch(
    val descriptor: SkillDescriptor,
    val score: Double,
    val confidence: MatchConfidence,
    val matchedReasons: List<String>,
)

/** 确定性检索与中英双语意图路由；不把完整技能正文无条件塞入提示词。 */
object SkillResolver {
    private const val EXPLICIT_SCORE = 1.0
    private const val HIGH_THRESHOLD = 0.65
    private const val MEDIUM_THRESHOLD = 0.30

    private val ASCII_TOKEN_REGEX = Regex("[a-z0-9][a-z0-9_.-]*")
    private val CJK_RUN_REGEX = Regex("[\\u4E00-\\u9FFF]+")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val STOP_FEATURES = setOf(
        "a", "an", "the", "is", "are", "to", "of", "in", "on", "for", "with", "and", "or",
        "my", "me", "please", "help", "can", "you", "this", "that", "it",
        "帮我", "一下", "请问", "一个", "这个", "那个", "我的", "你的", "可以", "怎么", "什么",
    )

    fun resolve(context: SkillExecutionContext, query: String = "", limit: Int = 20): List<SkillDescriptor> {
        val trimmed = query.trim()
        val maxResults = limit.coerceIn(1, 50)
        if (trimmed.isEmpty()) {
            return context.catalog.values.sortedBy { it.id }.take(maxResults)
        }

        val lowercaseQuery = trimmed.lowercase()
        val rawTerms = lowercaseQuery.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        val queryFeatures = extractFeatures(lowercaseQuery)

        return context.catalog.values.map { skill ->
            val searchable = buildString {
                append(skill.id).append(' ')
                append(skill.name).append(' ')
                append(skill.description).append(' ')
                skill.triggers.forEach { append(it).append(' ') }
                skill.tags.forEach { append(it).append(' ') }
            }.lowercase()
            val skillFeatures = extractFeatures(searchable)
            val score = when {
                lowercaseQuery == skill.id -> Int.MAX_VALUE
                else -> {
                    val termHits = rawTerms.count { searchable.contains(it) }
                    val featureHits = queryFeatures.count { it in skillFeatures }
                    termHits * 3 + featureHits
                }
            }
            skill to score
        }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<SkillDescriptor, Int>> { it.second }.thenBy { it.first.id })
            .take(maxResults)
            .map { it.first }
    }

    fun matchIntent(
        context: SkillExecutionContext,
        intentQuery: String,
        agentType: String? = null,
        availablePrivileges: Set<String>? = null,
        limit: Int = 5,
    ): List<SkillMatch> {
        val trimmed = intentQuery.trim()
        if (trimmed.isEmpty() || context.catalog.isEmpty()) return emptyList()

        val normalizedQuery = trimmed.lowercase()
        val compactQuery = normalizedQuery.replace(WHITESPACE_REGEX, "")
        val queryFeatures = extractFeatures(normalizedQuery)
        val normalizedAgent = agentType?.takeIf { it.isNotBlank() }?.let(::normalizeSkillAgentType)
        val normalizedPrivileges = availablePrivileges?.mapTo(HashSet()) { it.trim().uppercase().replace('-', '_') }

        return context.catalog.values.mapNotNull { skill ->
            scoreSkill(
                skill = skill,
                trimmedQuery = trimmed,
                normalizedQuery = normalizedQuery,
                compactQuery = compactQuery,
                queryFeatures = queryFeatures,
                normalizedAgent = normalizedAgent,
                normalizedPrivileges = normalizedPrivileges,
            )
        }.sortedWith(
            compareBy<SkillMatch> { it.confidence.ordinal }
                .thenByDescending { it.score }
                .thenBy { it.descriptor.id },
        ).take(limit.coerceIn(1, 20))
    }

    private fun scoreSkill(
        skill: SkillDescriptor,
        trimmedQuery: String,
        normalizedQuery: String,
        compactQuery: String,
        queryFeatures: Set<String>,
        normalizedAgent: String?,
        normalizedPrivileges: Set<String>?,
    ): SkillMatch? {
        if (isExplicitInvocation(trimmedQuery, skill.id)) {
            return SkillMatch(
                descriptor = skill,
                score = EXPLICIT_SCORE,
                confidence = MatchConfidence.EXPLICIT,
                matchedReasons = listOf("explicit:${skill.id}"),
            )
        }

        if (isSuppressedByNegativeTriggers(skill.negativeTriggers, normalizedQuery, compactQuery, queryFeatures)) {
            return null
        }

        var score = 0.0
        val reasons = mutableListOf<String>()

        if (containsBareSkillId(normalizedQuery, skill.id)) {
            score += 0.75
            reasons += "id:${skill.id}"
        }

        val triggerHits = matchTriggers(skill.triggers, normalizedQuery, compactQuery, queryFeatures)
        if (triggerHits.isNotEmpty()) {
            val bestTrigger = triggerHits.maxBy { it.second }
            val multiTriggerBonus = if (triggerHits.size >= 2) 0.08 else 0.0
            score += (bestTrigger.second + multiTriggerBonus).coerceAtMost(0.70)
            reasons += "trigger:${bestTrigger.first}"
        }

        val matchedTags = matchTags(skill.tags, normalizedQuery, queryFeatures)
        if (matchedTags.isNotEmpty()) {
            score += (matchedTags.size * 0.18).coerceAtMost(0.36)
            matchedTags.take(2).forEach { reasons += "tag:$it" }
        }

        val descFeatures = extractFeatures("${skill.name} ${skill.description}")
        val matchedDesc = queryFeatures.intersect(descFeatures)
        if (matchedDesc.isNotEmpty()) {
            score += matchedDesc.size.coerceAtMost(4) * 0.085
            if (matchedDesc.size >= 2) {
                reasons += "description"
            }
        }

        if (score <= 0.0) return null

        if (normalizedAgent != null && skill.applicableAgents.isNotEmpty()) {
            if (normalizedAgent in skill.applicableAgents) {
                score += 0.10
                reasons += "agent:$normalizedAgent"
            } else {
                score *= 0.65
            }
        }

        if (normalizedPrivileges != null && skill.requiredPrivileges.isNotEmpty()) {
            val satisfied = skill.requiredPrivileges.any { it in normalizedPrivileges }
            if (!satisfied) {
                score *= 0.85
            }
        }

        val clampedScore = score.coerceIn(0.0, 0.99)
        val confidence = when {
            clampedScore >= HIGH_THRESHOLD -> MatchConfidence.HIGH
            clampedScore >= MEDIUM_THRESHOLD -> MatchConfidence.MEDIUM
            else -> return null
        }

        return SkillMatch(
            descriptor = skill,
            score = clampedScore,
            confidence = confidence,
            matchedReasons = reasons.distinct(),
        )
    }

    internal fun isExplicitInvocation(query: String, skillId: String): Boolean {
        val trimmed = query.trim()
        if (trimmed.equals(skillId, ignoreCase = true)) return true

        val escaped = Regex.escape(skillId)
        val explicitPatterns = listOf(
            Regex("""(?:^|[\s(\[（【,;，；])[@/$]$escaped(?=$|[\s)\]）】.,;!?，。；！？:：])""", RegexOption.IGNORE_CASE),
            Regex("""(?:使用|用|启用|调用|按照|按)\s*["'`「『]?$escaped["'`」』]?\s*技能""", RegexOption.IGNORE_CASE),
            Regex("""(?:^|[\s(\[（【,;，；])$escaped\s*技能""", RegexOption.IGNORE_CASE),
            Regex("""(?:技能|skill)\s*[:：]?\s*["'`「『]?$escaped["'`」』]?(?=$|[\s)\]）】.,;!?，。；！？])""", RegexOption.IGNORE_CASE),
            Regex("""(?:use|using|apply|follow)\s+(?:the\s+)?skill\s+["'`]?$escaped["'`]?(?=$|[\s)\]）】.,;!?])""", RegexOption.IGNORE_CASE),
        )
        return explicitPatterns.any { it.containsMatchIn(trimmed) }
    }

    private fun containsBareSkillId(normalizedQuery: String, skillId: String): Boolean {
        val escaped = Regex.escape(skillId.lowercase())
        val regex = Regex("""(?:^|[^a-z0-9_-])$escaped(?=$|[^a-z0-9_-])""")
        return regex.containsMatchIn(normalizedQuery)
    }

    private fun isSuppressedByNegativeTriggers(
        negativeTriggers: List<String>,
        normalizedQuery: String,
        compactQuery: String,
        queryFeatures: Set<String>,
    ): Boolean {
        for (negative in negativeTriggers) {
            val normalizedNeg = negative.trim().lowercase()
            if (normalizedNeg.isEmpty()) continue
            val compactNeg = normalizedNeg.replace(WHITESPACE_REGEX, "")
            if (containsPhrase(normalizedQuery, compactQuery, normalizedNeg, compactNeg)) {
                return true
            }
            val negFeatures = extractFeatures(normalizedNeg)
            if (negFeatures.size >= 2) {
                val overlap = queryFeatures.intersect(negFeatures).size.toDouble() / negFeatures.size
                if (overlap >= 0.75) return true
            }
        }
        return false
    }

    private fun matchTriggers(
        triggers: List<String>,
        normalizedQuery: String,
        compactQuery: String,
        queryFeatures: Set<String>,
    ): List<Pair<String, Double>> {
        val hits = mutableListOf<Pair<String, Double>>()
        for (trigger in triggers) {
            val normalizedTrigger = trigger.trim().lowercase()
            if (normalizedTrigger.isEmpty()) continue
            val compactTrigger = normalizedTrigger.replace(WHITESPACE_REGEX, "")
            if (containsPhrase(normalizedQuery, compactQuery, normalizedTrigger, compactTrigger)) {
                hits += trigger to 0.62
                continue
            }
            val triggerFeatures = extractFeatures(normalizedTrigger)
            if (triggerFeatures.isEmpty()) continue
            val matchedCount = triggerFeatures.count { it in queryFeatures }
            val coverage = matchedCount.toDouble() / triggerFeatures.size
            val minRequiredMatches = if (triggerFeatures.size == 1) 1 else 2
            if (matchedCount >= minRequiredMatches && coverage >= 0.5) {
                hits += trigger to (0.35 + 0.25 * coverage)
            }
        }
        return hits
    }

    private fun matchTags(
        tags: List<String>,
        normalizedQuery: String,
        queryFeatures: Set<String>,
    ): List<String> {
        val matched = mutableListOf<String>()
        for (tag in tags) {
            val normalizedTag = tag.trim().lowercase()
            if (normalizedTag.isEmpty()) continue
            val isAscii = normalizedTag.all { it.code < 128 }
            val hit = if (isAscii) {
                val escaped = Regex.escape(normalizedTag)
                Regex("""(?:^|[^a-z0-9_-])$escaped(?=$|[^a-z0-9_-])""").containsMatchIn(normalizedQuery)
            } else {
                normalizedQuery.contains(normalizedTag) ||
                    extractFeatures(normalizedTag).let { features ->
                        features.isNotEmpty() && features.all { it in queryFeatures }
                    }
            }
            if (hit) matched += tag
        }
        return matched
    }

    private fun containsPhrase(
        normalizedQuery: String,
        compactQuery: String,
        normalizedPhrase: String,
        compactPhrase: String,
    ): Boolean {
        val hasCjk = CJK_RUN_REGEX.containsMatchIn(normalizedPhrase)
        if (hasCjk) {
            if (normalizedQuery.contains(normalizedPhrase)) return true
            return compactPhrase.length >= 2 && compactQuery.contains(compactPhrase)
        }
        val escaped = Regex.escape(normalizedPhrase)
        return Regex("""(?:^|[^a-z0-9_-])$escaped(?=$|[^a-z0-9_-])""").containsMatchIn(normalizedQuery)
    }

    internal fun extractFeatures(text: String): Set<String> {
        val lower = text.lowercase()
        val features = LinkedHashSet<String>()

        ASCII_TOKEN_REGEX.findAll(lower).forEach { match ->
            val token = match.value
            if (token.length >= 2 && token !in STOP_FEATURES) {
                features += token
            }
            if (token.contains('-') || token.contains('_') || token.contains('.')) {
                token.split('-', '_', '.').forEach { part ->
                    if (part.length >= 2 && part !in STOP_FEATURES) {
                        features += part
                    }
                }
            }
        }

        CJK_RUN_REGEX.findAll(lower).forEach { match ->
            val run = match.value
            if (run.length >= 2) {
                for (index in 0 until run.length - 1) {
                    val bigram = run.substring(index, index + 2)
                    if (bigram !in STOP_FEATURES) {
                        features += bigram
                    }
                }
            }
        }

        return features
    }
}
