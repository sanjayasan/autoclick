package com.auto.autoclick

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/**
 * ScrollView capped at [maxHeightPx] so the floating overlay stays compact
 * and never covers both panes in Android split-screen mode.
 */
class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ScrollView(context, attrs, defStyleAttr) {

    var maxHeightPx: Int = 0
        set(value) {
            val sanitized = value.coerceAtLeast(0)
            if (field != sanitized) {
                field = sanitized
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val effectiveHeightSpec = if (maxHeightPx > 0) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val cappedHeight = if (mode == MeasureSpec.UNSPECIFIED) {
                maxHeightPx
            } else {
                minOf(size, maxHeightPx)
            }
            MeasureSpec.makeMeasureSpec(cappedHeight, MeasureSpec.AT_MOST)
        } else {
            heightMeasureSpec
        }
        super.onMeasure(widthMeasureSpec, effectiveHeightSpec)
    }
}
