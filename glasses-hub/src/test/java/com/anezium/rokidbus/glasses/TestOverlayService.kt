package com.anezium.rokidbus.glasses

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class OverlayService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
}
