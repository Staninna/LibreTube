package com.github.libretube.ui.views

import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewOutlineProvider
import com.github.libretube.R
import com.github.libretube.extensions.dpToPx
import com.github.libretube.helpers.ThemeHelper
import com.google.android.material.color.MaterialColors
import com.google.android.material.R as MaterialR

/**
 * fork: rounds the player on its way to the small player, so that it ends as a floating pill.
 *
 * @param container what the small player is drawn on
 */
class MiniPlayerPill(private val container: View) {
    private val pageColor = (container.background as? ColorDrawable)?.color
    private val pillColor =
        ThemeHelper.getThemeColor(container.context, MaterialR.attr.colorSurfaceContainerHighest)
    private var shownProgress = 0f

    /** @param progress 0 for the open player, 1 for the small one */
    fun update(progress: Float) {
        if (progress == shownProgress) return
        shownProgress = progress

        container.round(PILL_CORNER_DP * progress)
        // the video leaves this layout for fullscreen, so it can't be kept
        (container.parent as View).findViewById<View>(R.id.player)?.round(VIDEO_CORNER_DP * progress)

        if (pageColor != null) {
            container.setBackgroundColor(MaterialColors.layer(pageColor, pillColor, progress))
        }
    }

    private fun View.round(radiusDp: Float) {
        val radius = radiusDp.dpToPx().toFloat()
        clipToOutline = radius > 0
        outlineProvider = if (radius == 0f) ViewOutlineProvider.BACKGROUND else object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    companion object {
        private const val PILL_CORNER_DP = 32f
        private const val VIDEO_CORNER_DP = 16f
    }
}
