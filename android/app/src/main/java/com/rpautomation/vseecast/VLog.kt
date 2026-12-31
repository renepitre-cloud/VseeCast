// VseeCast — small in-memory log the debug panel shows to your PC.
// This is VseeCast's own activity only, not the whole system log (a normal
// app can't read that without system permissions).
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object VLog {
    private const val TAG = "VseeCast"
    private const val MAX = 400
    private val lines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(message: String) {
        val line = "${clock.format(Date())}  $message"
        if (lines.size >= MAX) lines.pollFirst()
        lines.addLast(line)
        Log.i(TAG, message)
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() = lines.clear()
}
