package com.github.libretube.cast

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import com.github.libretube.R
import com.github.libretube.databinding.DialogCastDevicesBinding
import com.github.libretube.databinding.ItemCastDeviceBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Lists the Chromecasts and DLNA TVs on the Wi-Fi network; picking one casts to it. */
class CastDevicesDialog : DialogFragment() {
    private var discovery: CastDiscovery? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val binding = DialogCastDevicesBinding.inflate(layoutInflater)
        val discovery = CastDiscovery(requireContext()).also { discovery = it }

        lifecycleScope.launch {
            discovery.devices.collect { devices ->
                binding.castDevices.removeAllViews()
                for (device in devices) {
                    known[device.id] = device
                    val row = ItemCastDeviceBinding.inflate(LayoutInflater.from(context), binding.castDevices, false)
                    row.castDeviceName.text = device.name
                    row.castDeviceKind.text = when (device) {
                        is CastDevice.Chromecast -> device.model ?: getString(R.string.cast_kind_chromecast)
                        is CastDevice.Dlna -> getString(R.string.cast_kind_dlna)
                    }
                    row.root.setOnClickListener {
                        setFragmentResult(REQUEST_KEY, Bundle().apply { putString(DEVICE_ID, device.id) })
                        dismiss()
                    }
                    binding.castDevices.addView(row.root)
                }
                if (devices.isNotEmpty()) binding.castStatus.text = getString(R.string.cast_searching)
            }
        }
        lifecycleScope.launch {
            delay(8_000)
            if (discovery.devices.value.isEmpty()) binding.castStatus.text = getString(R.string.cast_none_found)
        }
        discovery.start()

        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.cast_to)
            .setView(binding.root)
            .setNegativeButton(R.string.cancel, null)
            .create()
    }

    override fun onDestroy() {
        discovery?.stop()
        discovery = null
        super.onDestroy()
    }

    companion object {
        const val REQUEST_KEY = "cast_device_request"
        const val DEVICE_ID = "cast_device_id"

        /** Devices found during this run of the app, by ID. */
        val known = ConcurrentHashMap<String, CastDevice>()
    }
}
