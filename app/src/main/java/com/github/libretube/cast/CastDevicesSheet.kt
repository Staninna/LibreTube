package com.github.libretube.cast

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import com.github.libretube.R
import com.github.libretube.databinding.ItemCastDeviceBinding
import com.github.libretube.databinding.SheetCastDevicesBinding
import com.github.libretube.ui.sheets.ExpandedBottomSheet
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.shape.ShapeAppearanceModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Lists the Chromecasts and DLNA TVs on the Wi-Fi network; picking one casts to it. */
class CastDevicesSheet : ExpandedBottomSheet(R.layout.sheet_cast_devices) {
    private var discovery: CastDiscovery? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = SheetCastDevicesBinding.bind(view)
        val discovery = CastDiscovery(requireContext()).also { discovery = it }

        viewLifecycleOwner.lifecycleScope.launch {
            discovery.devices.collect { devices -> showDevices(binding, devices) }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            delay(8_000)
            if (discovery.devices.value.isNotEmpty()) return@launch
            // it keeps looking: a TV that was just switched on still shows up
            binding.castSearching.isVisible = false
            binding.castNoneIcon.isVisible = true
            binding.castSearchingMore.isVisible = true
            binding.castStatus.text = getString(R.string.cast_none_found)
        }
        discovery.start()
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.skipCollapsed = true
        expand()
    }

    private fun showDevices(binding: SheetCastDevicesBinding, devices: List<CastDevice>) {
        if (devices.isEmpty()) return
        binding.castEmpty.isVisible = false
        binding.castDevices.isVisible = true
        binding.castSearchingMore.isVisible = true

        binding.castDevices.removeAllViews()
        devices.forEachIndexed { index, device ->
            known[device.id] = device
            val row = ItemCastDeviceBinding.inflate(layoutInflater, binding.castDevices, false)
            row.castDeviceName.text = device.name
            when (device) {
                is CastDevice.Chromecast -> {
                    row.castDeviceIcon.setImageResource(R.drawable.ic_cast)
                    row.castDeviceKind.text = device.model ?: getString(R.string.cast_kind_chromecast)
                }
                is CastDevice.Dlna -> {
                    row.castDeviceIcon.setImageResource(R.drawable.ic_tv)
                    row.castDeviceKind.text = getString(R.string.cast_kind_dlna)
                }
            }
            row.root.shapeAppearanceModel = groupShape(index == 0, index == devices.lastIndex)
            row.root.setOnClickListener {
                setFragmentResult(REQUEST_KEY, Bundle().apply { putString(DEVICE_ID, device.id) })
                dismiss()
            }
            binding.castDevices.addView(row.root)
        }
    }

    /** Rounds the outside of the list more than the edges between its rows. */
    private fun groupShape(first: Boolean, last: Boolean): ShapeAppearanceModel {
        val density = resources.displayMetrics.density
        val top = density * if (first) OUTER_CORNER_DP else INNER_CORNER_DP
        val bottom = density * if (last) OUTER_CORNER_DP else INNER_CORNER_DP
        return ShapeAppearanceModel.builder()
            .setTopLeftCornerSize(top)
            .setTopRightCornerSize(top)
            .setBottomLeftCornerSize(bottom)
            .setBottomRightCornerSize(bottom)
            .build()
    }

    override fun onDestroyView() {
        discovery?.stop()
        discovery = null
        super.onDestroyView()
    }

    companion object {
        const val REQUEST_KEY = "cast_device_request"
        const val DEVICE_ID = "cast_device_id"
        private const val OUTER_CORNER_DP = 24
        private const val INNER_CORNER_DP = 4

        /** Devices found during this run of the app, by ID. */
        val known = ConcurrentHashMap<String, CastDevice>()
    }
}
