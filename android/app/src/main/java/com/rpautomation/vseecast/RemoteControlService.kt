// VseeCast — presses buttons on this device for a viewer who has the PIN.
// It never reads or records the screen; it only acts when a viewer sends a button, tap or text.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class RemoteControlService : AccessibilityService() {

    companion object {
        @Volatile var instance: RemoteControlService? = null
            private set
    }

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun press(k: String): String? {
        val action = when (k) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "up", "down", "left", "right", "ok" -> {
                if (Build.VERSION.SDK_INT < 33) return "Arrow buttons need Android 13 or newer on the shared device."
                when (k) {
                    "up" -> GLOBAL_ACTION_DPAD_UP
                    "down" -> GLOBAL_ACTION_DPAD_DOWN
                    "left" -> GLOBAL_ACTION_DPAD_LEFT
                    "right" -> GLOBAL_ACTION_DPAD_RIGHT
                    else -> GLOBAL_ACTION_DPAD_CENTER
                }
            }
            else -> return "Unknown button"
        }
        return if (performGlobalAction(action)) null else "The box refused that button."
    }

    /** [x], [y] are fractions of the 16:9 shared picture. */
    fun tap(x: Float, y: Float): String? {
        val size = Point()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(size)
        // The picture is letterboxed when this screen isn't 16:9.
        val scale = minOf(16f / size.x, 9f / size.y)
        val px = size.x / 2f + (x - 0.5f) * 16f / scale
        val py = size.y / 2f + (y - 0.5f) * 9f / scale
        if (px < 0 || py < 0 || px >= size.x || py >= size.y) return null
        val stroke = GestureDescription.StrokeDescription(Path().apply { moveTo(px, py) }, 0, 60)
        return if (dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)) null
        else "The box refused that tap."
    }

    fun type(s: String): String? {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null || !node.isEditable) return "Select a text box on the box first."
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        }
        return if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) null
        else "That app didn't accept the text."
    }
}
