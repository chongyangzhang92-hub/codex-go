// Copyright 2027 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

private val pressScale = object : FloatPropertyCompat<View>("skydivePress") {
    override fun getValue(view: View) = view.scaleX
    override fun setValue(view: View, value: Float) {
        view.scaleX = value
        view.scaleY = value
    }
}

/** Use drawable state so touch, keyboard and accessibility clicks keep the same handlers. */
internal fun View.skyPressMotion() {
    if (foreground != null) return
    val target = this
    val state = object : ColorDrawable(Color.TRANSPARENT), View.OnAttachStateChangeListener {
        private var pressed = false
        private var motion: SpringAnimation? = null
        override fun isStateful() = true

        override fun onStateChange(stateSet: IntArray): Boolean {
            val next = android.R.attr.state_pressed in stateSet && android.R.attr.state_enabled in stateSet
            if (pressed == next) return false
            pressed = next
            if (!target.isShown || !ValueAnimator.areAnimatorsEnabled()) {
                reset()
                return false
            }
            val spring = motion ?: SpringAnimation(target, pressScale, 1f).apply {
                spring.stiffness = 780f
                spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                setMinimumVisibleChange(0.002f)
            }.also { motion = it }
            spring.animateToFinalPosition(if (next) 0.94f else 1f)
            return false
        }

        private fun reset() {
            motion?.cancel()
            pressScale.setValue(target, 1f)
        }
        override fun onViewDetachedFromWindow(v: View) {
            pressed = false
            reset()
        }
        override fun onViewAttachedToWindow(v: View) = Unit
    }
    foreground = state
    addOnAttachStateChangeListener(state)
}
