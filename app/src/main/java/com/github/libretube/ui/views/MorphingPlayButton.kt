package com.github.libretube.ui.views

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.content.withStyledAttributes
import com.github.libretube.R
import com.github.libretube.helpers.ThemeHelper
import com.google.android.material.button.MaterialButton
import com.google.android.material.shape.MaterialShapeDrawable

/**
 * fork: the play button of the video and of the small players. It is round while it says play, and
 * its corners spring to a rounded square while it says pause.
 */
@SuppressLint("RestrictedApi")
class MorphingPlayButton(context: Context, attrs: AttributeSet?) : AppCompatImageButton(context, attrs) {
    init {
        val shape = MaterialShapeDrawable(shapeByState(context, R.style.ForkPlayButtonShape))
        shape.setCornerSpringForce(cornerSpring(context))
        context.withStyledAttributes(attrs, R.styleable.RowLayout) {
            shape.fillColor = getColorStateList(R.styleable.RowLayout_rowColor)
        }
        val ripple = ThemeHelper.getThemeColor(context, androidx.appcompat.R.attr.colorControlHighlight)
        background = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
    }

    override fun setImageResource(resId: Int) {
        super.setImageResource(resId)
        isActivated = resId == R.drawable.ic_pause
        contentDescription = context.getString(if (isActivated) R.string.pause else R.string.tooltip_play)
    }
}

/** fork: the same for the large play button of the audio player */
class MorphingPlayMaterialButton(context: Context, attrs: AttributeSet?) : MaterialButton(context, attrs) {
    override fun setIconResource(iconResourceId: Int) {
        super.setIconResource(iconResourceId)
        isActivated = iconResourceId == R.drawable.ic_pause
        contentDescription = context.getString(if (isActivated) R.string.pause else R.string.tooltip_play)
    }
}
