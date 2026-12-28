package com.github.libretube.ui.views

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.RippleDrawable
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import androidx.annotation.StyleRes
import androidx.core.content.withStyledAttributes
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.libretube.R
import com.github.libretube.extensions.dpToPx
import com.github.libretube.helpers.ThemeHelper
import com.google.android.material.motion.MotionUtils
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.StateListShapeAppearanceModel
import com.google.android.material.R as MaterialR

/** fork: where a row sits in a block of connected rows */
enum class RowPlace(val state: Int) {
    FIRST(android.R.attr.state_first),
    MIDDLE(android.R.attr.state_middle),
    LAST(android.R.attr.state_last),
    SINGLE(android.R.attr.state_single);

    companion object {
        fun of(index: Int, count: Int) = when {
            count <= 1 -> SINGLE
            index == 0 -> FIRST
            index == count - 1 -> LAST
            else -> MIDDLE
        }
    }
}

/** The spring that corners move with when a view's state changes. */
@SuppressLint("RestrictedApi")
internal fun cornerSpring(context: Context) = MotionUtils.resolveThemeSpringForce(
    context,
    MaterialR.attr.motionSpringFastSpatial,
    MaterialR.style.Motion_Material3_Spring_Standard_Fast_Spatial
)

/** The shape per state that [style] names as its `shapeAppearance`. */
@SuppressLint("RestrictedApi", "ResourceType")
internal fun shapeByState(context: Context, @StyleRes style: Int): StateListShapeAppearanceModel {
    lateinit var shape: StateListShapeAppearanceModel
    context.withStyledAttributes(style, intArrayOf(MaterialR.attr.shapeAppearance)) {
        shape = StateListShapeAppearanceModel.create(context, this, 0)!!
    }
    return shape
}

/** A row's shape: round at the ends of the block, and round on all corners while pressed. */
@SuppressLint("RestrictedApi")
private class RowShape(
    context: Context,
    shape: StateListShapeAppearanceModel
) : MaterialShapeDrawable(shape) {
    private var viewState = intArrayOf()

    var place = RowPlace.SINGLE
        set(value) {
            if (field == value) return
            field = value
            setState(viewState)
        }

    init {
        initializeElevationOverlay(context)
        setCornerSpringForce(cornerSpring(context))
    }

    override fun setState(stateSet: IntArray): Boolean {
        viewState = stateSet
        return super.setState(stateSet + place.state)
    }
}

/** fork: gives any row the look of a connected block, without a change to its layout or adapter */
object GroupedRows {
    fun apply(view: View, place: RowPlace, color: Int? = null) {
        val shape = (view.getTag(R.id.fork_row_shape) as? RowShape)
            // some adapters and the settings give a row its old background again when they bind it
            ?.takeIf { (view.background as? RippleDrawable)?.getDrawable(0) === it }
            ?: createBackground(view, color ?: defaultColor(view.context))
        shape.place = place
    }

    fun defaultColor(context: Context) =
        ThemeHelper.getThemeColor(context, MaterialR.attr.colorSurfaceContainer)

    private fun createBackground(view: View, color: Int): RowShape {
        val context = view.context
        val shape = RowShape(context, shapeByState(context, R.style.ForkRowShape))

        val selectedColor = ThemeHelper.getThemeColor(context, MaterialR.attr.colorPrimaryContainer)
        shape.fillColor = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_selected),
                intArrayOf(android.R.attr.state_activated),
                intArrayOf()
            ),
            intArrayOf(selectedColor, selectedColor, color)
        )
        val ripple = ThemeHelper.getThemeColor(context, androidx.appcompat.R.attr.colorControlHighlight)

        // a new background takes its own padding along, the row keeps the one of its layout
        val padding = Rect(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        view.background = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
        view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
        view.setTag(R.id.fork_row_shape, shape)
        return shape
    }
}

/**
 * fork: shows the rows of a list as connected blocks. [placeOf] gives the place of the row at a
 * position, or null for one that isn't part of a block, such as a heading.
 */
class GroupedRowsDecoration(
    private val color: Int? = null,
    private val margin: Int = 12f.dpToPx(),
    private val placeOf: (position: Int, count: Int) -> RowPlace? = RowPlace::of
) : RecyclerView.ItemDecoration() {
    private val gap = 2f.dpToPx()

    override fun getItemOffsets(out: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val position = parent.getChildAdapterPosition(view)
        val place = placeAt(position, parent)
        if (place == null) return out.setEmpty()

        GroupedRows.apply(view, place, color)
        if (parent.hasColumns()) {
            out.set(gap * 2, gap * 2, gap * 2, gap * 2)
        } else {
            out.set(margin, 0, margin, gap)
        }
    }

    private fun RecyclerView.hasColumns() = (layoutManager as? GridLayoutManager)?.run { spanCount > 1 } == true

    /** A row that was added or removed changes the place of its neighbours, which stay as they are. */
    override fun onDraw(canvas: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        for (index in 0 until parent.childCount) {
            val view = parent.getChildAt(index)
            val place = placeAt(parent.getChildAdapterPosition(view), parent) ?: continue
            GroupedRows.apply(view, place, color)
        }
    }

    private fun placeAt(position: Int, parent: RecyclerView): RowPlace? {
        if (position == RecyclerView.NO_POSITION) return null
        val place = placeOf(position, parent.adapter?.itemCount ?: 0)
        // side by side there is no block, so each one is a card
        return if (place != null && parent.hasColumns()) RowPlace.SINGLE else place
    }
}

/** fork: one row of a block that a layout puts together itself */
class RowLayout(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    init {
        context.withStyledAttributes(attrs, R.styleable.RowLayout) {
            val place = RowPlace.entries[getInt(R.styleable.RowLayout_rowPlace, RowPlace.SINGLE.ordinal)]
            val color = getColor(R.styleable.RowLayout_rowColor, GroupedRows.defaultColor(context))
            GroupedRows.apply(this@RowLayout, place, color)
        }
    }
}

/** fork: a list whose rows are one connected block */
class GroupedRecyclerView(context: Context, attrs: AttributeSet?) : RecyclerView(context, attrs) {
    init {
        context.withStyledAttributes(attrs, R.styleable.GroupedRecyclerView) {
            val color = getColor(
                R.styleable.GroupedRecyclerView_rowColor,
                GroupedRows.defaultColor(context)
            )
            addItemDecoration(GroupedRowsDecoration(color))
        }
    }
}
