package com.auto.autoclick

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class AutoClickAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Phase 1 stub — no event handling implemented yet.
    }

    override fun onInterrupt() {
        // Phase 1 stub — no active actions to interrupt yet.
    }
}
