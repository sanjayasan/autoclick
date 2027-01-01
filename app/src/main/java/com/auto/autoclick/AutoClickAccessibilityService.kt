package com.auto.autoclick

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Accessibility service host managing shared timing/network/gesture engines and
 * enforcing at most ONE active floating overlay controller at a time.
 */
class AutoClickAccessibilityService : AccessibilityService(), OverlayHost {

    private var _windowManager: WindowManager? = null
    private var _serviceScope: CoroutineScope? = null

    override val serviceContext: Context
        get() = this

    override val windowManager: WindowManager
        get() = _windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager).also {
            _windowManager = it
        }

    override val scope: CoroutineScope
        get() = _serviceScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also {
            _serviceScope = it
        }

    override val ntpClient: NtpTimeClient = NtpTimeClient()
    override val mainHandler: Handler
        get() = Companion.mainHandler
    override val ownPackageName: String
        get() = packageName

    private val gestureInFlight = AtomicBoolean(false)
    private var activeController: BaseOverlayController? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        _windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        _serviceScope?.cancel()
        _serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        activeService = this
        _isServiceConnected.value = true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        activeController?.onConfigurationChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        activeController?.handleAccessibilityEvent(event)
    }

    override fun onInterrupt() {
        activeController?.stopRun(interrupted = true)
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
        _serviceScope?.cancel()
        _serviceScope = null
        if (activeService === this) {
            activeService = null
        }
        _isServiceConnected.value = false
        _activeOverlay.value = null
        _windowManager = null
    }

    private fun createController(kind: OverlayKind): BaseOverlayController {
        return when (kind) {
            OverlayKind.BASIC -> BasicOverlayController(this)
            OverlayKind.SPLIT -> SplitOverlayController(this)
        }
    }

    private fun showOverlay(kind: OverlayKind): Boolean {
        val current = activeController
        if (current?.kind == kind) {
            _activeOverlay.value = kind
            return true
        }
        if (current != null) {
            hideOverlay()
        }

        val controller = createController(kind)
        val shown = controller.show()
        if (shown) {
            activeController = controller
            _activeOverlay.value = kind
        }
        return shown
    }

    private fun hideOverlay() {
        val current = activeController
        activeController = null
        current?.hide()
        _activeOverlay.value = null
    }

    // ---- OverlayHost implementation ----

    override fun getInteractiveWindows(): List<AccessibilityWindowInfo> {
        return runCatching { windows }.getOrNull().orEmpty()
    }

    override fun dispatchTap(
        x: Float,
        y: Float,
        strokeDurationMs: Long,
        onResult: ((elapsedMs: Long, completed: Boolean) -> Unit)?
    ): Boolean {
        if (!gestureInFlight.compareAndSet(false, true)) {
            return false
        }
        val path = Path().apply {
            moveTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, strokeDurationMs)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val dispatched = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        val elapsed = SystemClock.elapsedRealtime()
                        gestureInFlight.set(false)
                        onResult?.invoke(elapsed, true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        val elapsed = SystemClock.elapsedRealtime()
                        gestureInFlight.set(false)
                        onResult?.invoke(elapsed, false)
                    }
                },
                mainHandler
            )
        } catch (_: IllegalStateException) {
            false
        }

        if (!dispatched) {
            gestureInFlight.set(false)
        }
        return dispatched
    }

    override suspend fun awaitGestureIdle(maxWaitMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + maxWaitMs
        while (gestureInFlight.get() && SystemClock.elapsedRealtime() < deadline) {
            delay(GESTURE_POLL_MS)
        }
    }

    override fun performGlobalBack(): Boolean {
        return runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }.getOrDefault(false)
    }

    override fun requestClose(kind: OverlayKind) {
        if (activeController?.kind == kind) {
            hideOverlay()
        }
    }

    override fun getSharedPrefs(name: String): SharedPreferences {
        return getSharedPreferences(name, MODE_PRIVATE)
    }

    override fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    override fun getRealScreenSize(): Pair<Int, Int> {
        val wm = _windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)
            ?: return resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val point = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(point)
            point.x to point.y
        }
    }

    override fun getDisplayMetrics(): DisplayMetrics = resources.displayMetrics

    companion object {
        private const val GESTURE_POLL_MS = 10L

        private val mainHandler = Handler(Looper.getMainLooper())

        private val _isServiceConnected = MutableStateFlow(false)
        val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

        private val _activeOverlay = MutableStateFlow<OverlayKind?>(null)
        val activeOverlay: StateFlow<OverlayKind?> = _activeOverlay.asStateFlow()

        @Volatile
        private var activeService: AutoClickAccessibilityService? = null

        fun showOverlay(kind: OverlayKind): Boolean {
            val service = activeService ?: return false
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post { showOverlay(kind) }
                return true
            }
            return service.showOverlay(kind)
        }

        fun hideOverlay(): Boolean {
            val service = activeService ?: return false
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post { hideOverlay() }
                return true
            }
            service.hideOverlay()
            return true
        }

        fun toggleOverlay(kind: OverlayKind): Boolean {
            return if (_activeOverlay.value == kind) {
                hideOverlay()
            } else {
                showOverlay(kind)
            }
        }
    }
}
