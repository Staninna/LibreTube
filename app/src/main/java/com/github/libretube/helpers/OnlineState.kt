package com.github.libretube.helpers

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.core.content.getSystemService
import androidx.core.os.postDelayed
import androidx.lifecycle.LiveData
import com.github.libretube.LibreTubeApp

/** fork: whether the phone has a connection, kept up to date while a screen looks at it. */
object OnlineState : LiveData<Boolean>() {
    /** Changing from Wi-Fi to mobile data leaves the phone without a network for a moment. */
    private const val OFFLINE_DELAY_MS = 1_500L

    private val handler = Handler(Looper.getMainLooper())
    private val connectivityManager
        get() = LibreTubeApp.instance.getSystemService<ConnectivityManager>()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = check()
        override fun onLost(network: Network) = check()
    }

    private fun check() {
        handler.removeCallbacksAndMessages(null)
        val delay = if (isAvailable()) 0L else OFFLINE_DELAY_MS
        handler.postDelayed(delay) { update() }
    }

    private fun isAvailable() = NetworkHelper.isNetworkAvailable(LibreTubeApp.instance)

    private fun update() {
        val isOnline = isAvailable()
        if (value != isOnline) value = isOnline
    }

    override fun onActive() {
        update()
        connectivityManager?.registerDefaultNetworkCallback(callback, handler)
    }

    override fun onInactive() {
        connectivityManager?.unregisterNetworkCallback(callback)
        handler.removeCallbacksAndMessages(null)
    }
}
