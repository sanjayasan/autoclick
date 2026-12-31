package com.auto.autoclick

import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.roundToInt

enum class TargetState {
    NONE,
    EDITING,
    LOCKED
}

enum class TargetSlot(val label: String?, val prefKey: String) {
    SINGLE(null, "single"),
    PROBE("P", "probe"),
    T1("1", "t1"),
    T2("2", "t2"),
    T3("3", "t3")
}

data class TargetCoordinates(
    val rawX: Float,
    val rawY: Float
)

/**
 * Centralized overlay manager for draggable target crosshair pins.
 *
 * Keeps locked/armed/running markers strictly pass-through
 * ([WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE] | [WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE])
 * so `dispatchGesture()` taps reach the underlying app.
 */
class TargetMarkerOverlay(
    private val host: OverlayHost,
    slots: List<TargetSlot>,
    private val onEditingStarted: (TargetSlot) -> Unit,
    private val onLocked: (TargetSlot, restorePanel: Boolean) -> Unit,
    private val onUpdated: (TargetSlot) -> Unit
) {

    private class MarkerState(
        val slot: TargetSlot,
        var view: CrosshairView? = null,
        var params: WindowManager.LayoutParams? = null,
        var state: TargetState = TargetState.NONE,
        var hasCoordinates: Boolean = false,
        var rawX: Float = 0f,
        var rawY: Float = 0f
    )

    private val markers: Map<TargetSlot, MarkerState> = slots.associateWith { MarkerState(it) }
    private var activeEditingSlot: TargetSlot? = null
    private var pinsVisible: Boolean = true
    private var restorePanelCallbackPending: Boolean = false

    fun getActiveEditingSlot(): TargetSlot? = activeEditingSlot

    fun getState(slot: TargetSlot): TargetState = markers[slot]?.state ?: TargetState.NONE

    fun getCoordinates(slot: TargetSlot): TargetCoordinates? {
        val marker = markers[slot] ?: return null
        if (!marker.hasCoordinates) return null
        return TargetCoordinates(marker.rawX, marker.rawY)
    }

    fun getLockedCoordinates(slot: TargetSlot): TargetCoordinates? {
        val marker = markers[slot] ?: return null
        if (!marker.hasCoordinates || marker.state != TargetState.LOCKED) return null
        return TargetCoordinates(marker.rawX, marker.rawY)
    }

    fun arePinsVisible(): Boolean = pinsVisible

    fun setPinsVisible(visible: Boolean) {
        pinsVisible = visible
        updateVisibilities()
    }

    fun togglePlacement(slot: TargetSlot) {
        val marker = markers[slot] ?: return
        if (marker.state == TargetState.EDITING) {
            lock(slot, restorePanel = true)
        } else {
            showOrEdit(slot)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showOrEdit(slot: TargetSlot) {
        val marker = markers[slot] ?: return
        val wm = host.windowManager

        val previousEditing = activeEditingSlot
        if (previousEditing != null && previousEditing != slot) {
            lock(previousEditing, restorePanel = false)
        } else if (previousEditing == null) {
            restorePanelCallbackPending = true
        }

        val sizePx = host.dpToPx(CROSSHAIR_SIZE_DP)
        val halfSize = sizePx / 2
        val (screenW, screenH) = host.getRealScreenSize()

        val defaultYOffset = when (slot) {
            TargetSlot.SINGLE -> 0f
            TargetSlot.PROBE -> host.dpToPx(64).toFloat()
            TargetSlot.T1 -> -host.dpToPx(64).toFloat()
            TargetSlot.T2 -> 0f
            TargetSlot.T3 -> host.dpToPx(64).toFloat()
        }
        val initialCenterX = if (marker.hasCoordinates) marker.rawX else (screenW / 2f)
        val initialCenterY = if (marker.hasCoordinates) marker.rawY else ((screenH / 2f) + defaultYOffset)
        val clampedCenterX = initialCenterX.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        val clampedCenterY = initialCenterY.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
        val targetX = (clampedCenterX - halfSize).roundToInt()
            .coerceIn(-halfSize, (screenW - halfSize).coerceAtLeast(-halfSize))
        val targetY = (clampedCenterY - halfSize).roundToInt()
            .coerceIn(-halfSize, (screenH - halfSize).coerceAtLeast(-halfSize))

        val existingView = marker.view
        val existingParams = marker.params
        if (existingView != null && existingParams != null) {
            existingParams.flags = CROSSHAIR_EDITING_FLAGS
            existingParams.x = targetX
            existingParams.y = targetY
            existingView.label = slot.label
            existingView.mode = CrosshairView.Mode.EDITING
            existingView.visibility = View.VISIBLE
            runCatching { wm.updateViewLayout(existingView, existingParams) }
        } else {
            val view = createCrosshairView(slot, CrosshairView.Mode.EDITING)
            val params = createCrosshairParams(sizePx, targetX, targetY, CROSSHAIR_EDITING_FLAGS)
            installTouchListener(marker, view, wm, params)
            val added = runCatching { wm.addView(view, params) }.isSuccess
            if (!added) return
            marker.view = view
            marker.params = params
        }

        marker.state = TargetState.EDITING
        marker.hasCoordinates = true
        marker.rawX = clampedCenterX
        marker.rawY = clampedCenterY
        activeEditingSlot = slot

        updateVisibilities()
        onEditingStarted(slot)
        onUpdated(slot)

        marker.view?.post {
            if (marker.view != null) {
                syncCenterFromScreen(marker)
                onUpdated(slot)
            }
        }
    }

    /**
     * Restores persisted coordinates as a locked, pass-through marker without entering edit mode.
     */
    fun restoreLocked(slot: TargetSlot, rawX: Float, rawY: Float) {
        val marker = markers[slot] ?: return
        val wm = host.windowManager

        val sizePx = host.dpToPx(CROSSHAIR_SIZE_DP)
        val halfSize = sizePx / 2
        val (screenW, screenH) = host.getRealScreenSize()

        val clampedCenterX = rawX.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        val clampedCenterY = rawY.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
        val targetX = (clampedCenterX - halfSize).roundToInt()
            .coerceIn(-halfSize, (screenW - halfSize).coerceAtLeast(-halfSize))
        val targetY = (clampedCenterY - halfSize).roundToInt()
            .coerceIn(-halfSize, (screenH - halfSize).coerceAtLeast(-halfSize))

        val existingView = marker.view
        val existingParams = marker.params
        if (existingView != null && existingParams != null) {
            existingParams.flags = CROSSHAIR_PASSTHROUGH_FLAGS
            existingParams.x = targetX
            existingParams.y = targetY
            existingView.label = slot.label
            existingView.mode = CrosshairView.Mode.LOCKED
            runCatching { wm.updateViewLayout(existingView, existingParams) }
        } else {
            val view = createCrosshairView(slot, CrosshairView.Mode.LOCKED)
            val params = createCrosshairParams(sizePx, targetX, targetY, CROSSHAIR_PASSTHROUGH_FLAGS)
            installTouchListener(marker, view, wm, params)
            val added = runCatching { wm.addView(view, params) }.isSuccess
            if (!added) return
            marker.view = view
            marker.params = params
        }

        marker.state = TargetState.LOCKED
        marker.hasCoordinates = true
        marker.rawX = clampedCenterX
        marker.rawY = clampedCenterY
        updateVisibilities()
    }

    fun lock(slot: TargetSlot, restorePanel: Boolean) {
        val marker = markers[slot] ?: return
        val view = marker.view ?: return
        syncCenterFromScreen(marker)
        marker.hasCoordinates = true
        marker.state = TargetState.LOCKED
        view.mode = CrosshairView.Mode.LOCKED
        setPassThrough(marker, true)
        if (activeEditingSlot == slot) {
            activeEditingSlot = null
        }
        updateVisibilities()
        onUpdated(slot)

        val shouldRestore = restorePanel && restorePanelCallbackPending
        if (restorePanel) {
            restorePanelCallbackPending = false
        }
        onLocked(slot, shouldRestore)
    }

    fun setAllRunning(running: Boolean) {
        markers.values.forEach { marker ->
            val view = marker.view ?: return@forEach
            if (marker.state == TargetState.LOCKED) {
                view.mode = if (running) CrosshairView.Mode.RUNNING else CrosshairView.Mode.LOCKED
                setPassThrough(marker, true)
            }
        }
    }

    fun resetPendingRestore() {
        restorePanelCallbackPending = false
    }

    fun updateVisibilities() {
        markers.values.forEach { marker ->
            val view = marker.view ?: return@forEach
            val shouldShow = when (marker.state) {
                TargetState.NONE -> false
                TargetState.EDITING -> true
                TargetState.LOCKED -> pinsVisible
            }
            view.visibility = if (shouldShow) View.VISIBLE else View.GONE
            if (marker.state != TargetState.EDITING) {
                setPassThrough(marker, true)
            }
        }
    }

    fun clearSlot(slot: TargetSlot) {
        val marker = markers[slot] ?: return
        val wm = host.windowManager
        val view = marker.view
        if (view != null) {
            runCatching { wm.removeView(view) }
        }
        marker.view = null
        marker.params = null
        marker.state = TargetState.NONE
        marker.hasCoordinates = false
        marker.rawX = 0f
        marker.rawY = 0f
        if (activeEditingSlot == slot) {
            activeEditingSlot = null
        }
        onUpdated(slot)
    }

    fun removeAll() {
        val wm = host.windowManager
        markers.values.forEach { marker ->
            val view = marker.view
            if (view != null) {
                runCatching { wm.removeView(view) }
            }
            marker.view = null
            marker.params = null
            marker.state = TargetState.NONE
            marker.hasCoordinates = false
            marker.rawX = 0f
            marker.rawY = 0f
        }
        activeEditingSlot = null
        restorePanelCallbackPending = false
    }

    private fun createCrosshairView(slot: TargetSlot, mode: CrosshairView.Mode): CrosshairView {
        return CrosshairView(host.serviceContext).apply {
            label = slot.label
            this.mode = mode
        }
    }

    private fun createCrosshairParams(
        sizePx: Int,
        targetX: Int,
        targetY: Int,
        flags: Int
    ): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = targetX
            y = targetY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installTouchListener(
        marker: MarkerState,
        view: CrosshairView,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        val touchSlop = ViewConfiguration.get(host.serviceContext).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        view.setOnTouchListener { v, event ->
            if (marker.state != TargetState.EDITING) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (screenW, screenH) = host.getRealScreenSize()
                        val halfW = v.width / 2
                        val halfH = v.height / 2
                        params.x = (initialX + dx.roundToInt())
                            .coerceIn(-halfW, (screenW - halfW).coerceAtLeast(-halfW))
                        params.y = (initialY + dy.roundToInt())
                            .coerceIn(-halfH, (screenH - halfH).coerceAtLeast(-halfH))
                        if (marker.view === v) {
                            runCatching { wm.updateViewLayout(v, params) }
                            syncCenterFromScreen(marker)
                            onUpdated(marker.slot)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        syncCenterFromScreen(marker)
                        onUpdated(marker.slot)
                    } else {
                        v.performClick()
                        lock(marker.slot, restorePanel = true)
                    }
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }

                else -> false
            }
        }
    }

    private fun setPassThrough(marker: MarkerState, passThrough: Boolean) {
        val view = marker.view ?: return
        val params = marker.params ?: return
        val targetFlags = if (passThrough) CROSSHAIR_PASSTHROUGH_FLAGS else CROSSHAIR_EDITING_FLAGS
        if (params.flags != targetFlags) {
            params.flags = targetFlags
            runCatching { host.windowManager.updateViewLayout(view, params) }
        }
    }

    private fun syncCenterFromScreen(marker: MarkerState) {
        val view = marker.view ?: return
        val params = marker.params ?: return
        val (screenW, screenH) = host.getRealScreenSize()
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val width = if (view.width > 0) view.width else params.width
        val height = if (view.height > 0) view.height else params.height
        val rawCenterX = loc[0] + (width / 2f)
        val rawCenterY = loc[1] + (height / 2f)
        marker.rawX = rawCenterX.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        marker.rawY = rawCenterY.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
    }

    companion object {
        private const val CROSSHAIR_SIZE_DP = 56

        private const val CROSSHAIR_EDITING_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        private const val CROSSHAIR_PASSTHROUGH_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    }
}
