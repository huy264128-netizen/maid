package top.aaa000111.maid.skill

data class ParsedSkillFrontmatter(
    val name: String,
    val description: String,
    val triggers: List<String> = emptyList(),
    val negativeTriggers: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val applicableAgents: Set<String> = emptySet(),
    val requiredPrivileges: Set<String> = emptySet(),
)

data class SkillDescriptor(
    val id: String,
    val name: String,
    val description: String,
    val versionHash: String,
    val source: String,
    val triggers: List<String> = emptyList(),
    val negativeTriggers: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val applicableAgents: Set<String> = emptySet(),
    val requiredPrivileges: Set<String> = emptySet(),
)

/** 元数据快照在任务开始时固定；支持文件也从同一版本读取。 */
class SkillExecutionContext(catalog: Map<String, SkillDescriptor>) {
    val catalog: Map<String, SkillDescriptor> = java.util.Collections.unmodifiableMap(LinkedHashMap(catalog))
}

internal fun normalizeSkillAgentType(raw: String): String = when (raw.trim().uppercase().replace('-', '_')) {
    "DEVICE_ACTION", "DEVICE" -> "DEVICE"
    "PROOT_LINUX", "PROOT", "LINUX" -> "LINUX"
    "BROWSER_USE", "BROWSER" -> "BROWSER"
    else -> raw.trim().uppercase().replace('-', '_')
}

object SkillFrontmatter {
    private val LIST_KEY_ALIASES = mapOf(
        "triggers" to "triggers",
        "negative_triggers" to "negative_triggers",
        "negativetriggers" to "negative_triggers",
        "tags" to "tags",
        "agents" to "agents",
        "applicable_agents" to "agents",
        "applicableagents" to "agents",
        "requires" to "requires",
        "required_privileges" to "requires",
        "requiredprivileges" to "requires",
    )

    fun parse(text: String): Pair<String, String> =
        parseMetadata(text).let { it.name to it.description }

    fun parseMetadata(text: String): ParsedSkillFrontmatter {
        val lines = text.removePrefix("\uFEFF").replace("\r\n", "\n").lines()
        require(lines.firstOrNull() == "---") { "SKILL.md requires frontmatter" }
        val end = lines.drop(1).indexOf("---") + 1
        require(end > 1 && lines.drop(end + 1).any { it.isNotBlank() }) { "Skill body is empty" }

        val scalars = linkedMapOf<String, String>()
        val lists = linkedMapOf<String, MutableList<String>>()
        var activeListKey: String? = null

        for (rawLine in lines.subList(1, end)) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            if (trimmed.startsWith("- ")) {
                val listKey = activeListKey ?: throw IllegalArgumentException("Unsupported frontmatter")
                val item = unquote(trimmed.removePrefix("- ").trim())
                if (item.isNotEmpty()) {
                    lists.getOrPut(listKey) { mutableListOf() }.add(item)
                }
                continue
            }

            val separator = rawLine.indexOf(':')
            require(separator > 0) { "Unsupported frontmatter" }
            val rawKey = rawLine.substring(0, separator).trim().lowercase()
            val rawValue = rawLine.substring(separator + 1).trim()
            val canonicalListKey = LIST_KEY_ALIASES[rawKey]

            if (canonicalListKey != null) {
                val target = lists.getOrPut(canonicalListKey) { mutableListOf() }
                when {
                    rawValue.isEmpty() -> {
                        activeListKey = canonicalListKey
                    }
                    rawValue.startsWith("[") && rawValue.endsWith("]") -> {
                        activeListKey = null
                        parseInlineList(rawValue).forEach { target.add(it) }
                    }
                    else -> {
                        activeListKey = null
                        val single = unquote(rawValue)
                        if (single.isNotEmpty()) target.add(single)
                    }
                }
            } else {
                activeListKey = null
                scalars[rawKey] = unquote(rawValue)
            }
        }

        val name = scalars["name"].orEmpty()
        val description = scalars["description"].orEmpty()
        require(name.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}"))) { "Invalid skill name" }
        require(
            description.isNotBlank() &&
                description.length <= 512 &&
                description !in listOf("|", ">", "|-", ">-", "|+", ">+"),
        ) {
            "Use a single-line skill description (1..512 chars)"
        }

        val triggers = sanitizeList(lists["triggers"], maxItems = 32, maxLength = 128)
        val negativeTriggers = sanitizeList(lists["negative_triggers"], maxItems = 32, maxLength = 128)
        val tags = sanitizeList(lists["tags"], maxItems = 32, maxLength = 64).map { it.lowercase() }.distinct()
        val applicableAgents = sanitizeList(lists["agents"], maxItems = 16, maxLength = 64)
            .map(::normalizeSkillAgentType)
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())
        val requiredPrivileges = sanitizeList(lists["requires"], maxItems = 16, maxLength = 64)
            .map { it.uppercase().replace('-', '_') }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())

        return ParsedSkillFrontmatter(
            name = name,
            description = description,
            triggers = triggers,
            negativeTriggers = negativeTriggers,
            tags = tags,
            applicableAgents = applicableAgents,
            requiredPrivileges = requiredPrivileges,
        )
    }

    private fun parseInlineList(raw: String): List<String> {
        val inner = raw.substring(1, raw.length - 1).trim()
        if (inner.isEmpty()) return emptyList()
        val items = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        for (ch in inner) {
            when {
                quote != null -> {
                    if (ch == quote) quote = null else current.append(ch)
                }
                ch == '"' || ch == '\'' -> quote = ch
                ch == ',' -> {
                    val value = current.toString().trim()
                    if (value.isNotEmpty()) items.add(value)
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        require(quote == null) { "Unterminated quote in frontmatter list" }
        val tail = current.toString().trim()
        if (tail.isNotEmpty()) items.add(tail)
        return items
    }

    private fun unquote(value: String): String {
        if (value.length >= 2 && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length - 1).trim()
        }
        return value.trim()
    }

    private fun sanitizeList(values: List<String>?, maxItems: Int, maxLength: Int): List<String> {
        if (values.isNullOrEmpty()) return emptyList()
        val cleaned = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(cleaned.size <= maxItems) { "Too many frontmatter list entries" }
        cleaned.forEach { require(it.length <= maxLength) { "Frontmatter list entry too long" } }
        return cleaned
    }
}
