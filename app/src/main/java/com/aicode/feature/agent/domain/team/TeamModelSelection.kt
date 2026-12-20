package com.aicode.feature.agent.domain.team

/** All roles stay on the opted-in provider; an unavailable candidate inherits the root. */
object TeamModelSelection {
    private val datedDeepseekFlashId = Regex("deepseek-v4-1-flash-[0-9]{4}")

    fun worker(models: List<String>, inherited: String, tier: String): String {
        val preferences = when (tier) {
            "light" -> listOf("deepseek-v4-1-flash", "glm-5-3-flash", "glm-5-3")
            "strong" -> return inherited
            else -> listOf("glm-5-3", "qwen-4-0-plus", "deepseek-v4-1-flash")
        }
        return preferences.firstNotNullOfOrNull { wanted ->
            models.firstOrNull { it.equals(wanted, ignoreCase = true) }
                ?: models.firstOrNull { matchesAlias(it, wanted) }
        } ?: inherited
    }

    private fun matchesAlias(model: String, wanted: String): Boolean {
        val unprefixed = model.lowercase().removePrefix("sn-")
        return unprefixed == wanted ||
            (wanted == "deepseek-v4-1-flash" && datedDeepseekFlashId.matches(unprefixed))
    }
}
