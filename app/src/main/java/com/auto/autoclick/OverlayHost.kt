package com.auto.autoclick

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CoroutineScope

enum class OverlayKind {
    BASIC,
    SPLIT
}

/**
 * Service capabilities exposed to modular overlay panel controllers.
 * Adding a future scenario mode only requires adding an [OverlayKind] entry,
 * subclassing [BaseOverlayController], and registering it in [AutoClickAccessibilityService].
 */
interface OverlayHost {
    val serviceContext: Context
    val windowManager: WindowManager
    val scope: CoroutineScope
    val ntpClient: NtpTimeClient
    val mainHandler: Handler
    val ownPackageName: String

    fun getInteractiveWindows(): List<AccessibilityWindowInfo>
    fun dispatchTap(
        x: Float,
        y: Float,
        strokeDurationMs: Long,
        onResult: ((elapsedMs: Long, completed: Boolean) -> Unit)? = null
    ): Boolean
    suspend fun awaitGestureIdle(maxWaitMs: Long)
    fun performGlobalBack(): Boolean
    fun requestClose(kind: OverlayKind)
    fun getSharedPrefs(name: String): SharedPreferences
    fun dpToPx(dp: Int): Int
    fun getRealScreenSize(): Pair<Int, Int>
    fun getDisplayMetrics(): DisplayMetrics
}
