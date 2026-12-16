package com.github.libretube.util

import com.github.libretube.helpers.NetworkProxy
import com.github.libretube.helpers.useAppNetwork
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.IOException

class NewPipeDownloaderImpl : Downloader() {
    private val client = OkHttpClient.Builder()
        .useAppNetwork()
        .build()

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val requestBuilder = okhttp3.Request.Builder()
            .method(httpMethod, dataToSend?.toRequestBody())
            .url(url)
            .addHeader("User-Agent", USER_AGENT)

        for ((headerKey, headerValues) in headers) {
            requestBuilder.removeHeader(headerKey)
            for (headerValue in headerValues) {
                requestBuilder.addHeader(headerKey, headerValue)
            }
        }
        val response = executeWithRotation(requestBuilder.build())

        return when (response.code) {
            429 -> {
                response.close()
                throw ReCaptchaException("reCaptcha Challenge requested", url)
            }

            else -> {
                val responseBodyToReturn = response.body.string()
                Response(
                    response.code,
                    response.message,
                    response.headers.toMultimap(),
                    responseBodyToReturn,
                    response.request.url.toString()
                )
            }
        }
    }

    /**
     * Runs the request, and when the way out fails takes the next one from the proxy list and
     * tries again: when YouTube limits the IP (HTTP 429), or the proxy doesn't answer or refuses
     * its login.
     */
    private fun executeWithRotation(request: okhttp3.Request): okhttp3.Response {
        var attempts = 0
        while (true) {
            val used = NetworkProxy.currentRoute()
            val canRetry = attempts++ < NetworkProxy.proxies().size
            val response = try {
                client.newCall(request).execute()
            } catch (e: IOException) {
                if (canRetry && NetworkProxy.reportProxyDown(used)) continue
                throw e
            }
            val retry = when (response.code) {
                407 -> canRetry && NetworkProxy.reportProxyDown(used)
                429 -> canRetry && NetworkProxy.reportBlocked(used)
                else -> false
            }
            if (!retry) return response
            response.close()
        }
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:135.0) Gecko/20100101 Firefox/135.0"
    }
}