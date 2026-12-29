package com.auto.autoclick

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

class CrosshairView(context: Context) : View(context) {

    enum class Mode {
        EDITING,
        LOCKED,
        RUNNING
    }

    var mode: Mode = Mode.EDITING
        set(value) {
            if (field != value) {
                field = value
                applyModeColors()
                invalidate()
            }
        }

    var label: String? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        color = Color.argb(180, 0, 0, 0)
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = Color.WHITE
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 10.5f * density
        typeface = Typeface.DEFAULT_BOLD
    }

    init {
        contentDescription = context.getString(R.string.overlay_crosshair_description)
        applyModeColors()
    }

    private fun applyModeColors() {
        val accent = when (mode) {
            Mode.EDITING -> Color.rgb(0, 188, 212)   // Bright cyan while placing
            Mode.LOCKED -> Color.rgb(76, 175, 80)    // Green when locked
            Mode.RUNNING -> Color.rgb(244, 67, 54)   // Red while armed/clicking
        }
        val fillAlpha = when (mode) {
            Mode.EDITING -> 48
            Mode.LOCKED -> 28
            Mode.RUNNING -> 40
        }
        ringPaint.color = accent
        dotPaint.color = accent
        badgeFillPaint.color = accent
        fillPaint.color = Color.argb(fillAlpha, Color.red(accent), Color.green(accent), Color.blue(accent))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val hasBadge = !label.isNullOrBlank()
        val inset = if (hasBadge) 8f * density else 6f * density
        val outerRadius = (minOf(width, height) / 2f) - inset
        if (outerRadius <= 0f) return

        val innerGap = 5f * density
        val tickEnd = outerRadius + (4f * density)

        // Subtle fill so the marker is easy to grab while placing
        canvas.drawCircle(cx, cy, outerRadius, fillPaint)

        // Dark halo behind lines and circle for contrast on light and dark backgrounds
        canvas.drawCircle(cx, cy, outerRadius, haloPaint)
        drawCrossTicks(canvas, cx, cy, innerGap, tickEnd, haloPaint)

        // Colored reticle
        canvas.drawCircle(cx, cy, outerRadius, ringPaint)
        drawCrossTicks(canvas, cx, cy, innerGap, tickEnd, ringPaint)

        // Center point dot (exact tap coordinate)
        canvas.drawCircle(cx, cy, 3.2f * density, haloPaint)
        canvas.drawCircle(cx, cy, 2.5f * density, dotPaint)

        // Optional numeric label badge (1 / 2 / 3) in upper-right corner without shifting center dot.
        val badgeLabel = label?.takeIf { it.isNotBlank() }
        if (badgeLabel != null) {
            val badgeRadius = 8.5f * density
            val badgeCx = width - badgeRadius - (1.5f * density)
            val badgeCy = badgeRadius + (1.5f * density)
            canvas.drawCircle(badgeCx, badgeCy, badgeRadius, badgeFillPaint)
            canvas.drawCircle(badgeCx, badgeCy, badgeRadius, badgeBorderPaint)
            val baseline = badgeCy - ((badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f)
            canvas.drawText(badgeLabel, badgeCx, baseline, badgeTextPaint)
        }
    }

    private fun drawCrossTicks(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        startOffset: Float,
        endOffset: Float,
        paint: Paint
    ) {
        canvas.drawLine(cx - endOffset, cy, cx - startOffset, cy, paint)
        canvas.drawLine(cx + startOffset, cy, cx + endOffset, cy, paint)
        canvas.drawLine(cx, cy - endOffset, cx, cy - startOffset, paint)
        canvas.drawLine(cx, cy + startOffset, cx, cy + endOffset, paint)
    }
}
