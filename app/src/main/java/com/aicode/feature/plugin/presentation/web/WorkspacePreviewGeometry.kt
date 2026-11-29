package com.aicode.feature.plugin.presentation.web

import kotlin.math.min

/** Fit an ordinary phone viewport into an overview tile without changing page layout. */
internal data class WorkspacePreviewGeometry(
    val width: Int,
    val height: Int,
    val scale: Float,
    val left: Float,
    val top: Float
) {
    companion object {
        fun fit(viewportWidth: Int, viewportHeight: Int, tileWidth: Int, tileHeight: Int): WorkspacePreviewGeometry {
            val width = viewportWidth.coerceAtLeast(1)
            val height = viewportHeight.coerceAtLeast(1)
            val targetWidth = tileWidth.coerceAtLeast(1)
            val targetHeight = tileHeight.coerceAtLeast(1)
            val scale = min(targetWidth.toFloat() / width, targetHeight.toFloat() / height).coerceAtMost(1f)
            return WorkspacePreviewGeometry(width, height, scale,
                (targetWidth - width * scale) / 2f, (targetHeight - height * scale) / 2f)
        }
    }
}
