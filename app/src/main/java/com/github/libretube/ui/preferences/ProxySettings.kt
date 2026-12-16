package com.github.libretube.ui.preferences

import android.os.Bundle
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import com.github.libretube.R
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.helpers.NetworkProxy
import com.github.libretube.helpers.ProxyEntry
import com.github.libretube.helpers.ProxyRotation
import com.github.libretube.ui.base.BasePreferenceFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProxySettings : BasePreferenceFragment() {

    private val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    requireContext().contentResolver.openInputStream(uri)?.use {
                        it.bufferedReader().readText()
                    }
                }.getOrNull()
            }
            when {
                text == null -> toast(R.string.proxy_import_failed)
                ProxyEntry.parseList(text).isEmpty() -> toast(R.string.proxy_import_none)
                else -> offerImport(text)
            }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.proxy_settings, rootKey)

        findPreference<EditTextPreference>(PreferenceKeys.PROXY_LIST)?.summaryProvider =
            Preference.SummaryProvider<EditTextPreference> { listSummary(it.text.orEmpty()) }

        // pick the way out again once the changed setting is saved
        listOf(PreferenceKeys.PROXY_ENABLED, PreferenceKeys.PROXY_LIST, PreferenceKeys.PROXY_DIRECT_RETRY)
            .forEach { key ->
                findPreference<Preference>(key)?.setOnPreferenceChangeListener { _, _ ->
                    view?.post {
                        NetworkProxy.refresh()
                        updateStatus()
                    }
                    true
                }
            }

        findPreference<Preference>(PreferenceKeys.PROXY_IMPORT)?.setOnPreferenceClickListener {
            importFile.launch("text/*")
            true
        }

        findPreference<Preference>(PreferenceKeys.PROXY_RESET)?.setOnPreferenceClickListener {
            NetworkProxy.resetBlocks()
            updateStatus()
            true
        }

        val test = findPreference<Preference>(PreferenceKeys.PROXY_TEST)
        test?.setOnPreferenceClickListener {
            test.isEnabled = false
            test.summary = getString(R.string.proxy_testing)
            lifecycleScope.launch {
                val results = checkAll()
                test.isEnabled = true
                test.summary = getString(R.string.proxy_test_summary)
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.proxy_test)
                    .setMessage(results + "\n\n" + getString(R.string.proxy_test_note))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            true
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun toast(message: Int) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    /** Asks whether the file replaces the list or adds to it; an empty list is just filled. */
    private fun offerImport(text: String) {
        val listPref = findPreference<EditTextPreference>(PreferenceKeys.PROXY_LIST) ?: return
        val current = listPref.text.orEmpty()
        val imported = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        fun save(value: String) {
            if (listPref.callChangeListener(value)) listPref.text = value
        }
        if (ProxyEntry.parseList(current).isEmpty()) {
            save(imported)
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.proxy_import)
            .setMessage(listSummary(text))
            .setPositiveButton(R.string.proxy_import_replace) { _, _ -> save(imported) }
            .setNeutralButton(R.string.proxy_import_add) { _, _ -> save(current.trimEnd() + "\n" + imported) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun listSummary(text: String): String {
        val count = ProxyEntry.parseList(text).size
        val invalid = ProxyEntry.countInvalid(text)
        val parts = mutableListOf(
            if (count == 0) getString(R.string.proxy_list_empty)
            else resources.getQuantityString(R.plurals.proxy_list_count, count, count)
        )
        if (invalid > 0) parts += resources.getQuantityString(R.plurals.proxy_list_invalid, invalid, invalid)
        return parts.joinToString(", ")
    }

    private fun describe(key: String) =
        if (key == ProxyRotation.DIRECT) getString(R.string.proxy_own_ip) else key

    private fun updateStatus() {
        val status = NetworkProxy.status()
        val proxies = NetworkProxy.proxies()
        val now = if (status.current == ProxyRotation.DIRECT) {
            getString(R.string.proxy_status_direct)
        } else {
            val index = proxies.indexOfFirst { it.key == status.current } + 1
            getString(R.string.proxy_status_proxy, index, proxies.size, status.current)
        }
        val lines = mutableListOf(now)
        status.blocked[ProxyRotation.DIRECT]?.let { until ->
            lines += getString(R.string.proxy_status_blocked, time(until), getString(R.string.proxy_own_ip))
        }
        // one line per proxy would not fit: group them by when they are free again
        val blockedProxies = status.blocked.filterKeys { it != ProxyRotation.DIRECT }
        if (blockedProxies.isNotEmpty()) {
            val soonest = blockedProxies.values.min()
            lines += resources.getQuantityString(
                R.plurals.proxy_status_proxies_blocked, proxies.size,
                blockedProxies.size, proxies.size, time(soonest)
            )
        }
        findPreference<Preference>(PreferenceKeys.PROXY_STATUS)?.summary =
            lines.joinToString("\n")
    }

    private fun time(millis: Long) = DateUtils.formatDateTime(
        requireContext(), millis, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL
    )

    /** Checks the own IP and every proxy at the same time; one line each. */
    private suspend fun checkAll(): String = withContext(Dispatchers.IO) {
        val ways = listOf<ProxyEntry?>(null) + NetworkProxy.proxies()
        ways.map { entry -> async { entry to NetworkProxy.test(entry) } }
            .awaitAll()
            .joinToString("\n") { (entry, result) ->
                val name = entry?.key ?: getString(R.string.proxy_status_direct)
                when (result) {
                    NetworkProxy.CheckResult.Works -> getString(R.string.proxy_test_works, name)
                    is NetworkProxy.CheckResult.Blocked ->
                        getString(R.string.proxy_test_blocked, name, result.reason)
                    is NetworkProxy.CheckResult.Failed ->
                        getString(R.string.proxy_test_failed, name, result.error)
                }
            }
    }
}
