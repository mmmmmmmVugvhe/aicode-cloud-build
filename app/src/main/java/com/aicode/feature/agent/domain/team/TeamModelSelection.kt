package com.aicode.feature.agent.domain.team

/** All roles stay on the opted-in provider; an unavailable candidate inherits the root. */
object TeamModelSelection {
    fun worker(models: List<String>, inherited: String, tier: String): String {
        val preferences = when (tier) {
            "light" -> listOf("glm-5-3-flash", "deepseek-v4-1-flash", "glm-5-3")
            "strong" -> return inherited
            else -> listOf("glm-5-3", "qwen-4-0-plus", "deepseek-v4-1-flash")
        }
        return preferences.firstNotNullOfOrNull { wanted -> models.firstOrNull { it.equals(wanted, ignoreCase = true) } }
            ?: inherited
    }
}
