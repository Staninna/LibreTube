package com.github.libretube.cast

import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.github.libretube.R
import com.github.libretube.databinding.SheetCastControlBinding
import com.github.libretube.ui.sheets.ExpandedBottomSheet
import com.google.android.material.slider.Slider
import kotlinx.coroutines.launch

/** Remote control for the video on the TV. */
class CastControlSheet : ExpandedBottomSheet(R.layout.sheet_cast_control) {
    private var draggingPosition = false
    private var draggingVolume = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = SheetCastControlBinding.bind(view)

        binding.castPlayPause.setOnClickListener { CastManager.togglePlay() }
        binding.castRewind.setOnClickListener { CastManager.seekBy(-SEEK_STEP_MS) }
        binding.castForward.setOnClickListener { CastManager.seekBy(SEEK_STEP_MS) }
        binding.castStop.setOnClickListener {
            CastManager.stop()
            dismiss()
        }

        binding.castPosition.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                draggingPosition = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                draggingPosition = false
                CastManager.seekTo(slider.value.toLong() * 1000)
            }
        })
        binding.castPosition.addOnChangeListener { _, value, fromUser ->
            if (fromUser) binding.castTime.text = DateUtils.formatElapsedTime(value.toLong())
        }
        binding.castVolume.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                draggingVolume = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                draggingVolume = false
                CastManager.setVolume(slider.value / 100f)
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                CastManager.session.collect { session ->
                    if (session == null) {
                        dismissAllowingStateLoss()
                        return@collect
                    }
                    binding.castDevice.text = getString(R.string.cast_casting_to, session.device.name)
                    binding.castTitle.text = session.title
                    binding.castState.text = when (session.state) {
                        RemoteState.LOADING -> getString(R.string.cast_connecting, session.device.name)
                        RemoteState.BUFFERING -> getString(R.string.cast_buffering)
                        RemoteState.PAUSED -> getString(R.string.cast_paused_on_tv)
                        RemoteState.ENDED -> getString(R.string.cast_ended)
                        else -> session.uploader
                    }
                    val playing = session.state == RemoteState.PLAYING || session.state == RemoteState.BUFFERING
                    binding.castPlayPause.setImageResource(if (playing) R.drawable.ic_pause_filled else R.drawable.ic_play_filled)
                    binding.castPlayPause.contentDescription =
                        getString(if (playing) R.string.pause else R.string.cast_play)

                    val durationS = maxOf(1, session.durationMs / 1000)
                    val positionS = (session.positionMs / 1000).coerceIn(0, durationS)
                    binding.castDuration.text = DateUtils.formatElapsedTime(durationS)
                    if (!draggingPosition) {
                        binding.castPosition.valueTo = durationS.toFloat()
                        binding.castPosition.value = positionS.toFloat()
                        binding.castTime.text = DateUtils.formatElapsedTime(positionS)
                    }
                    binding.castVolumeRow.isVisible = session.volume != null
                    if (!draggingVolume && session.volume != null) {
                        binding.castVolume.value = (session.volume * 100).toInt().coerceIn(0, 100).toFloat()
                    }
                }
            }
        }
    }

    companion object {
        private const val SEEK_STEP_MS = 10_000L
    }
}
