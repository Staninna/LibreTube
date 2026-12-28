package com.github.libretube.ui.extensions

import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup.LayoutParams
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.github.libretube.R
import com.google.android.material.motion.MotionUtils
import com.google.android.material.R as MaterialR

private fun View.spatialSpring(): SpringForce = MotionUtils.resolveThemeSpringForce(
    context,
    MaterialR.attr.motionSpringDefaultSpatial,
    MaterialR.style.Motion_Material3_Spring_Expressive_Default_Spatial
)

/** fork: opens or closes this view with the spring of the theme, from wherever it is right now. */
fun View.revealWithSpring(show: Boolean) {
    (getTag(R.id.fork_reveal) as? SpringAnimation)?.cancel()

    val parentWidth = (parent as? View)?.width ?: 0
    // not on the screen yet, or the user turned animations off
    if (parentWidth == 0 || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
        updateLayoutParams { height = LayoutParams.WRAP_CONTENT }
        isVisible = show
        return
    }

    val from = if (isGone) 0 else height
    val to = if (show) {
        measure(
            MeasureSpec.makeMeasureSpec(parentWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        measuredHeight
    } else {
        0
    }
    updateLayoutParams { height = from }
    isVisible = true

    val animation = SpringAnimation(FloatValueHolder(from.toFloat())).setSpring(
        spatialSpring().setFinalPosition(to.toFloat())
    )
    animation.addUpdateListener { _, value, _ ->
        updateLayoutParams { height = value.toInt().coerceAtLeast(0) }
    }
    animation.addEndListener { _, canceled, _, _ ->
        if (canceled) return@addEndListener
        updateLayoutParams { height = LayoutParams.WRAP_CONTENT }
        isVisible = show
    }
    setTag(R.id.fork_reveal, animation)
    animation.start()
}

/** fork: turns this view to [degrees] with the spring of the theme. */
fun View.rotateWithSpring(degrees: Float) {
    SpringAnimation(this, SpringAnimation.ROTATION)
        .setSpring(spatialSpring().setFinalPosition(degrees))
        .start()
}
