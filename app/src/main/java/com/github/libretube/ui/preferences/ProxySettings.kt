package com.github.libretube.ui.preferences

import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.github.libretube.R
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.helpers.NetworkProxy
import com.github.libretube.ui.base.BasePreferenceFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProxySettings : BasePreferenceFragment() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.proxy_settings, rootKey)

        val notSet = getString(R.string.proxy_not_set)
        listOf(PreferenceKeys.PROXY_HOST, PreferenceKeys.PROXY_PORT, PreferenceKeys.PROXY_USERNAME)
            .forEach { key ->
                findPreference<EditTextPreference>(key)?.summaryProvider =
                    Preference.SummaryProvider<EditTextPreference> { it.text?.ifBlank { null } ?: notSet }
            }
        findPreference<EditTextPreference>(PreferenceKeys.PROXY_PASSWORD)?.summaryProvider =
            Preference.SummaryProvider<EditTextPreference> {
                if (it.text.isNullOrEmpty()) notSet else getString(R.string.proxy_password_set)
            }

        findPreference<EditTextPreference>(PreferenceKeys.PROXY_PORT)
            ?.setOnPreferenceChangeListener { _, newValue ->
                val valid = (newValue as String).trim().toIntOrNull() in 1..65535
                if (!valid) Toast.makeText(context, R.string.invalid_input, Toast.LENGTH_LONG).show()
                valid
            }

        findPreference<SwitchPreferenceCompat>(PreferenceKeys.PROXY_ENABLED)
            ?.setOnPreferenceChangeListener { _, _ ->
                // read the other settings after the switch has been saved
                view?.post(::warnIfIncomplete)
                true
            }

        val test = findPreference<Preference>(PreferenceKeys.PROXY_TEST)
        test?.setOnPreferenceClickListener {
            test.isEnabled = false
            test.summary = getString(R.string.proxy_testing)
            val proxyOn = NetworkProxy.current() != null
            lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) { NetworkProxy.test() }
                test.isEnabled = true
                test.summary = when {
                    error != null -> getString(R.string.proxy_test_failed, error)
                    proxyOn -> getString(R.string.proxy_test_ok)
                    else -> getString(R.string.proxy_test_direct)
                }
            }
            true
        }
    }

    private fun warnIfIncomplete() {
        val enabled = findPreference<SwitchPreferenceCompat>(PreferenceKeys.PROXY_ENABLED)?.isChecked
        if (enabled == true && NetworkProxy.current() == null) {
            Toast.makeText(context, R.string.proxy_incomplete, Toast.LENGTH_LONG).show()
        }
    }
}
