package com.github.libretube.ui.preferences

import android.content.Context
import android.util.AttributeSet
import androidx.preference.EditTextPreference
import com.github.libretube.ui.base.BasePreferenceFragment

/**
 * [EditTextPreference] whose input is hidden while typing.
 * The actual functionality is done in [BasePreferenceFragment].
 */
class PasswordPreference(context: Context, attributeSet: AttributeSet?) : EditTextPreference(context, attributeSet)
