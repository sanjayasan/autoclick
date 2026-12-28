package com.auto.autoclick

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

class AutoClickAccessibilityService : AccessibilityService() {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        activeService = this
        _isServiceConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Phase 2 stub — no event handling implemented yet.
    }

    override fun onInterrupt() {
        // Phase 2 stub — no active click loop to interrupt yet.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detachService()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detachService()
        super.onDestroy()
    }

    private fun detachService() {
        hideOverlay()
        if (activeService === this) {
            activeService = null
        }
        _isServiceConnected.value = false
        windowManager = null
    }

    @SuppressLint("InflateParams")
    private fun showOverlay(): Boolean {
        if (overlayView != null) {
            _isOverlayVisible.value = true
            return true
        }
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)?.also {
            windowManager = it
        } ?: return false

        val themedContext = ContextThemeWrapper(this, R.style.Theme_AutoClick)
        val view = LayoutInflater.from(themedContext)
            .inflate(R.layout.overlay_placeholder, null, false)

        val params = WindowManager.LayoutParams(
            dpToPx(OVERLAY_WIDTH_DP),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpToPx(INITIAL_X_DP)
            y = dpToPx(INITIAL_Y_DP)
        }

        view.findViewById<MaterialButton>(R.id.overlayCloseButton).setOnClickListener {
            hideOverlay()
        }

        installDragListener(view, wm, params)

        val added = runCatching {
            wm.addView(view, params)
        }.isSuccess

        if (!added) {
            return false
        }

        overlayView = view
        overlayParams = params
        _isOverlayVisible.value = true
        return true
    }

    private fun hideOverlay() {
        val view = overlayView
        val wm = windowManager
        if (view != null && wm != null) {
            runCatching { wm.removeView(view) }
        }
        overlayView = null
        overlayParams = null
        _isOverlayVisible.value = false
    }

    private fun installDragListener(
        view: View,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        view.setOnTouchListener { v, event ->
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
                        val metrics = resources.displayMetrics
                        val maxX = (metrics.widthPixels - v.width).coerceAtLeast(0)
                        val maxY = (metrics.heightPixels - v.height).coerceAtLeast(0)
                        params.x = (initialX + dx.roundToInt()).coerceIn(0, maxX)
                        params.y = (initialY + dy.roundToInt()).coerceIn(0, maxY)
                        if (overlayView === v) {
                            runCatching { wm.updateViewLayout(v, params) }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        v.performClick()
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

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    companion object {
        private const val OVERLAY_WIDTH_DP = 220
        private const val INITIAL_X_DP = 24
        private const val INITIAL_Y_DP = 120

        private val mainHandler = Handler(Looper.getMainLooper())

        private val _isServiceConnected = MutableStateFlow(false)
        val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

        private val _isOverlayVisible = MutableStateFlow(false)
        val isOverlayVisible: StateFlow<Boolean> = _isOverlayVisible.asStateFlow()

        @Volatile
        private var activeService: AutoClickAccessibilityService? = null

        fun setOverlayVisible(visible: Boolean): Boolean {
            val service = activeService ?: return false
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post { setOverlayVisible(visible) }
                return true
            }
            return if (visible) {
                service.showOverlay()
            } else {
                service.hideOverlay()
                true
            }
        }

        fun toggleOverlay(): Boolean {
            return setOverlayVisible(!_isOverlayVisible.value)
        }
    }
}
