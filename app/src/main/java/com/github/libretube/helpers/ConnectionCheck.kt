package com.github.libretube.helpers

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** fork: tells a lost connection from a video that fails. */
object ConnectionCheck {
    private const val PROBE_URL = "https://www.youtube.com/generate_204"

    private val client by lazy {
        OkHttpClient.Builder()
            .useAppNetwork()
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Whether YouTube answers at all. Wi-Fi can be connected while there is no internet behind it,
     * so having a network says too little. Any answer counts, also a refusal.
     */
    suspend fun canReachYouTube(context: Context): Boolean {
        if (!NetworkHelper.isNetworkAvailable(context)) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(Request.Builder().url(PROBE_URL).head().build()).execute().close()
            }.isSuccess
        }
    }
}
