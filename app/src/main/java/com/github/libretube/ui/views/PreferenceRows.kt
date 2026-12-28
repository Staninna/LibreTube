package com.github.libretube.ui.views

import android.annotation.SuppressLint
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter

/** fork: shows the settings of each category as one block of connected rows */
@SuppressLint("RestrictedApi")
fun PreferenceFragmentCompat.preferenceRows() = GroupedRowsDecoration { position, count ->
    // the list has another adapter for a moment while the fragment closes
    val adapter = listView.adapter as? PreferenceGroupAdapter
    val isRow = { index: Int -> index in 0 until count && adapter?.getItem(index) !is PreferenceCategory }

    when {
        !isRow(position) -> null
        !isRow(position - 1) -> if (isRow(position + 1)) RowPlace.FIRST else RowPlace.SINGLE
        !isRow(position + 1) -> RowPlace.LAST
        else -> RowPlace.MIDDLE
    }
}
