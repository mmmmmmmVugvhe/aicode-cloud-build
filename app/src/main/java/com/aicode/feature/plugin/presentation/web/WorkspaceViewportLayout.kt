package com.aicode.feature.plugin.presentation.web

import android.content.Context
import android.view.View
import android.view.MotionEvent
import android.widget.FrameLayout

/** Overview uses a normal mobile viewport; focused mode keeps native touch and IME coordinates. */
internal class WorkspaceViewportLayout(context: Context) : FrameLayout(context) {
    private var preview = false
    private var placement: WorkspacePreviewGeometry? = null

    init {
        clipChildren = true
        clipToPadding = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    fun preview(enabled: Boolean) {
        if (preview == enabled) return
        preview = enabled
        requestLayout()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec).coerceAtLeast(1)
        val height = MeasureSpec.getSize(heightSpec).coerceAtLeast(1)
        setMeasuredDimension(width, height)
        val metrics = resources.displayMetrics
        val logicalWidth = if (preview) metrics.widthPixels else width
        val logicalHeight = if (preview)
            rootView.height.takeIf { it > 0 }?.coerceAtLeast(logicalWidth) ?: metrics.heightPixels.coerceAtLeast(logicalWidth)
            else height
        placement = if (preview) WorkspacePreviewGeometry.fit(logicalWidth, logicalHeight, width, height)
            else WorkspacePreviewGeometry(width, height, 1f, 0f, 0f)
        val geometry = placement ?: return
        for (index in 0 until childCount) {
            getChildAt(index).measure(MeasureSpec.makeMeasureSpec(geometry.width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(geometry.height, MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val geometry = placement ?: return
        for (index in 0 until childCount) position(getChildAt(index), geometry)
    }

    private fun position(child: View, geometry: WorkspacePreviewGeometry) {
        child.layout(0, 0, geometry.width, geometry.height)
        child.pivotX = 0f
        child.pivotY = 0f
        child.scaleX = geometry.scale
        child.scaleY = geometry.scale
        child.translationX = geometry.left
        child.translationY = geometry.top
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return try {
            // ViewGroup applies the inverse child scale to touch coordinates automatically.
            super.dispatchTouchEvent(event)
        } finally {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
                parent?.requestDisallowInterceptTouchEvent(false)
        }
    }
}
