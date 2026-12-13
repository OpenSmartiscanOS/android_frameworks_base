package org.smartiscan.systemui

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Minimal damped spring (mass 1) with the semantics of the A11 KeyguardSmartisan copy of DynamicAnimation's
 * SpringAnimation: stiffness, damping ratio, a "minimum visible change" that sets the rest thresholds
 * (value 0.75 x change, velocity 62.5 x value threshold), the value is pushed to [apply] every frame and
 * [onEnd] runs once the spring came to rest. No androidx; stepped by [KeyguardPinView].
 */
internal class PinSpring(
    var stiffness: Float,
    var dampingRatio: Float,
    minVisibleChange: Float,
    private val apply: (Float) -> Unit,
) {
    var value = 0f
    var velocity = 0f
    var target = 0f
    var running = false
    var onEnd: (() -> Unit)? = null

    private val valueThreshold = minVisibleChange * 0.75f
    private val velocityThreshold = valueThreshold * 62.5f

    fun animateTo(finalPosition: Float) {
        target = finalPosition
        running = true
    }

    fun reset() {
        value = 0f
        velocity = 0f
        target = 0f
        running = false
        onEnd = null
    }

    /** Advance [dt] seconds; returns true when the spring came to rest in this step. */
    fun step(dt: Float): Boolean {
        val damping = 2f * dampingRatio * sqrt(stiffness)
        var left = dt
        while (left > 0f) {
            val h = min(SUB_STEP, left)
            val a = -stiffness * (value - target) - damping * velocity
            velocity += a * h
            value += velocity * h
            left -= h
        }
        if (abs(value - target) < valueThreshold && abs(velocity) < velocityThreshold) {
            value = target
            velocity = 0f
            running = false
            apply(value)
            return true
        }
        apply(value)
        return false
    }

    private companion object {
        const val SUB_STEP = 1f / 480f
    }
}
