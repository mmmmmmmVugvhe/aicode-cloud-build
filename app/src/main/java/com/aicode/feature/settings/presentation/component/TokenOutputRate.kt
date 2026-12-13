package com.aicode.feature.settings.presentation.component

internal fun calculateOutputTokensPerSecond(
    outputTokens: Int,
    durationMillis: Int?,
    status: String
): Double? {
    if (status != "success" || outputTokens <= 0 || durationMillis == null || durationMillis <= 0) return null
    return (outputTokens * 1000.0 / durationMillis).takeIf { it.isFinite() }
}
