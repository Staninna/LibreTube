package com.github.libretube.ui.preferences

import android.content.Context
import android.util.AttributeSet
import androidx.preference.EditTextPreference
import com.github.libretube.ui.base.BasePreferenceFragment

/**
 * [EditTextPreference] for text over several lines, such as a list.
 * The actual functionality is done in [BasePreferenceFragment].
 */
class MultiLinePreference(context: Context, attributeSet: AttributeSet?) : EditTextPreference(context, attributeSet)
