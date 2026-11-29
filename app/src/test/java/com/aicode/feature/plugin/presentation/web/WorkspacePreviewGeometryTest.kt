package com.aicode.feature.plugin.presentation.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePreviewGeometryTest {
    @Test fun twoColumnPreviewKeepsPhoneViewport() {
        val result = WorkspacePreviewGeometry.fit(412, 800, 194, 320)
        assertEquals(412, result.width)
        assertEquals(800, result.height)
        assertEquals(0.4f, result.scale, 0.0001f)
        assertEquals(0f, result.top, 0.0001f)
        assertTrue(result.left > 0)
    }

    @Test fun fourColumnPreviewDoesNotSqueezePageWidth() {
        val result = WorkspacePreviewGeometry.fit(412, 800, 88, 140)
        assertEquals(412, result.width)
        assertEquals(800, result.height)
        assertEquals(0.175f, result.scale, 0.0001f)
        assertTrue(result.width * result.scale <= 88)
        assertTrue(result.height * result.scale <= 140)
    }

    @Test fun portraitAndLandscapeBothFitWithoutStretching() {
        for (width in listOf(320, 412, 768, 1280)) {
            for (columns in 2..4) {
                val result = WorkspacePreviewGeometry.fit(width, 800, width / columns, 180)
                assertTrue(result.width * result.scale <= width / columns + 0.001f)
                assertTrue(result.height * result.scale <= 180.001f)
                assertTrue(result.left >= 0 && result.top >= 0)
            }
        }
    }

    @Test fun largeTileDoesNotUpscaleOrBlurPage() {
        val result = WorkspacePreviewGeometry.fit(412, 800, 1000, 1600)
        assertEquals(1f, result.scale, 0f)
        assertEquals(294f, result.left, 0f)
        assertEquals(400f, result.top, 0f)
    }

    @Test fun emptyLayoutPassHasFinitePositiveDimensions() {
        val result = WorkspacePreviewGeometry.fit(0, -1, 0, 0)
        assertEquals(1, result.width)
        assertEquals(1, result.height)
        assertEquals(1f, result.scale, 0f)
    }
}
