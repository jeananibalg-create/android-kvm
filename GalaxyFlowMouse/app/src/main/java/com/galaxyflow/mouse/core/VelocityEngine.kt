package com.galaxyflow.mouse.core

import kotlin.math.abs
import kotlin.math.pow

class VelocityEngine(private val baseSensitivity: Float = 1.0f) {
    fun applyCurve(dx: Float, dy: Float, dpiScale: Float = 1.0f): Pair<Float, Float> {
        val speed = kotlin.math.sqrt(dx * dx + dy * dy)
        val gain = if (speed > 2f) (speed / 2f).pow(0.18f).coerceAtMost(2.4f) else 1.0f
        val factor = baseSensitivity * gain * dpiScale
        return Pair(dx * factor, dy * factor)
    }

    fun isDeadzone(dx: Float, dy: Float): Boolean = abs(dx) < 0.05f && abs(dy) < 0.05f
}
