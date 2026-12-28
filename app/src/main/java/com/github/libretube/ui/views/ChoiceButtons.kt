package com.github.libretube.ui.views

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.LinearLayout
import androidx.core.content.withStyledAttributes
import androidx.core.view.isVisible
import com.github.libretube.R
import com.github.libretube.databinding.ChoiceButtonsBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * fork: picks one of a few options with connected buttons. It has the same functions as
 * [DropdownMenu], so it can take its place in a layout. The first option means "none of these".
 * The buttons show it with the next ones, a button for more opens the whole list.
 */
class ChoiceButtons(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val binding = ChoiceButtonsBinding.inflate(LayoutInflater.from(context), this)
    private val buttons = listOf(binding.choice1, binding.choice2, binding.choice3)

    /** What the buttons say instead of the full text of an item, in the order of [items] */
    var shortItems: List<String>? = null
        set(value) {
            field = value
            showButtons()
        }

    var items: List<String> = emptyList()
        set(value) {
            field = value
            showButtons()
        }

    var selectedItemPosition = 0
        set(value) {
            field = value
            showButtons()
        }

    fun setSelection(item: String) {
        val index = items.indexOf(item)
        if (index != -1) selectedItemPosition = index
    }

    fun getSelectionIfNotFirst() = items.getOrNull(selectedItemPosition)?.takeIf { selectedItemPosition != 0 }

    init {
        orientation = VERTICAL
        context.withStyledAttributes(attrs, R.styleable.DropdownMenu) {
            binding.choiceTitle.text = getString(R.styleable.DropdownMenu_hint)
            binding.choiceTitle.setCompoundDrawablesRelativeWithIntrinsicBounds(
                getDrawable(R.styleable.DropdownMenu_icon), null, null, null
            )
        }
        binding.choiceMore.setOnClickListener { showAll() }
    }

    private fun showAll() {
        MaterialAlertDialogBuilder(context)
            .setTitle(binding.choiceTitle.text)
            .setSingleChoiceItems(items.toTypedArray(), selectedItemPosition) { dialog, index ->
                selectedItemPosition = index
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showButtons() {
        val positions = visibleChoices(shortItems ?: items, selectedItemPosition, buttons.size)
        buttons.forEachIndexed { index, button -> button.show(positions.getOrNull(index)) }
        binding.choiceMore.isVisible = items.size > positions.size
    }

    private fun MaterialButton.show(position: Int?) {
        isVisible = position != null
        if (position == null) return

        text = shortItems?.getOrNull(position) ?: items[position]
        isChecked = position == selectedItemPosition
        setOnClickListener { selectedItemPosition = position }
    }

    companion object {
        /**
         * The first options that differ in the first line of their label, with the selected one in
         * the last place when it isn't among them.
         */
        fun visibleChoices(labels: List<String>, selected: Int, room: Int): List<Int> {
            val first = labels.indices.distinctBy { labels[it].substringBefore('\n') }.take(room)
            return if (selected in first || selected !in labels.indices) first else first.dropLast(1) + selected
        }
    }
}
