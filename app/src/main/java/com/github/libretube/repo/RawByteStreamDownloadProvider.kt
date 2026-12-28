package com.github.libretube.repo

import android.util.Log
import com.github.libretube.db.obj.DownloadItem
import com.github.libretube.extensions.TAG
import com.github.libretube.helpers.DownloadHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import com.github.libretube.helpers.useAppNetwork
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okio.BufferedSink
import okio.source
import java.time.Duration
import kotlin.io.path.fileSize
import kotlin.math.min

/**
 * Download from RAW HTTP stream.
 */
class RawByteStreamDownloadProvider(val url: HttpUrl) : DownloadProvider {
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .useAppNetwork()
            .connectTimeout(Duration.ofMillis(DownloadHelper.DEFAULT_TIMEOUT.toLong()))
            .readTimeout(Duration.ofMillis(DownloadHelper.DEFAULT_TIMEOUT.toLong()))
            .retryOnConnectionFailure(true)
            .build()
    }

    override suspend fun downloadNextChunk(
        item: DownloadItem,
        sink: BufferedSink,
    ): DownloadProgressResult {
        // fork: the end of the last chunk may still be in memory, and would be downloaded again
        withContext(Dispatchers.IO) { sink.flush() }
        val startByteOffset = item.path.fileSize()
        val source =
            startConnection(url, startByteOffset, item.downloadSize) ?: return DownloadProgressResult.Failed

        var totalRead = 0L
        withContext(Dispatchers.IO) {
            source.use {
                val sourceByte = it.byteStream().source()
                var lastRead = 0L
                // Check if downloading is still active and read next bytes.
                while (sourceByte
                        .read(sink.buffer, DownloadHelper.DOWNLOAD_CHUNK_SIZE)
                        .also { read -> lastRead = read } != -1L
                ) {
                    sink.emit()
                    totalRead += lastRead
                }
            }
        }

        return if (startByteOffset + totalRead < item.downloadSize) {
            DownloadProgressResult.Progressed(totalRead)
        } else {
            DownloadProgressResult.DownloadComplete
        }
    }

    private suspend fun startConnection(
        url: HttpUrl,
        alreadyRead: Long,
        readLimit: Long?
    ): ResponseBody? {
        val limit = readLimit?.let {
            min(readLimit, alreadyRead + BYTES_PER_REQUEST)
        }?.toString().orEmpty()

        val request = Request.Builder()
            .url(url)
            .method("GET", null)
            .header("Range", "bytes=$alreadyRead-$limit")
            .build()

        return withContext(Dispatchers.IO) {
            // fork: a failing connection throws, so that the service can tell it from a refusal
            val response = httpClient.newCall(request).execute()
            if (response.code !in 200..299) {
                response.close()
                Log.e(TAG(), "Got HTTP ${response.code} while downloading")
                return@withContext null
            }

            return@withContext response.body
        }
    }

    companion object {
        // maximum working tested chunk size is 3MB, the 512MB value here is from NewPipe
        private const val BYTES_PER_REQUEST = 512 * 1024L
    }
}