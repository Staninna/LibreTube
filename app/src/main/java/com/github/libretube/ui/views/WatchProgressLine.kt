package com.github.libretube.ui.views

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.util.AttributeSet
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * fork: how far a video was watched, as a wavy line that stands still. The indicator bends its line
 * over the first half second but only draws that while the wave moves, so a still one stayed flat.
 */
class WatchProgressLine(context: Context, attrs: AttributeSet? = null) :
    LinearProgressIndicator(context, attrs) {

    private var bendingUntil = 0L

    override fun setProgressCompat(progress: Int, animated: Boolean) {
        super.setProgressCompat(progress, animated)
        bendingUntil = 0L
    }

    @Synchronized
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        if (bendingUntil == 0L) bendingUntil = now + BENDING_MS
        if (now < bendingUntil) postInvalidateOnAnimation()
    }

    private companion object {
        const val BENDING_MS = 700L
    }
}
