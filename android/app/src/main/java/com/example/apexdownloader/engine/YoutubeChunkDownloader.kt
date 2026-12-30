package com.example.apexdownloader.engine

import android.content.Context
import android.media.MediaScannerConnection
import com.example.apexdownloader.data.DownloadItem
import com.example.apexdownloader.data.DownloadRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder

/**
 * Standalone bounded Range chunk downloader for YouTube googlevideo.com streams.
 * Uses 1 MB bounded Range chunks (512 KB on Cloudflare proxy fallback, stepping down to 256 KB on retry)
 * so YouTube does not reject or stall open-ended GET requests.
 */
object YoutubeChunkDownloader {

    private data class ChunkResult(
        val code: Int,
        val bytesWritten: Long,
        val contentRange: String,
        val contentLength: Long
    )

    private fun buildRequest(url: String, start: Long, end: Long): Request {
        val lower = url.lowercase()
        val ua = when {
            lower.contains("c=android") ->
                "com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip"
            lower.contains("c=ios") ->
                "com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)"
            else ->
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        }
        val rb = Request.Builder().url(url)
            .header("User-Agent", ua)
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Range", "bytes=$start-$end")
        if (!lower.contains("c=ios") && !lower.contains("c=android")) {
            rb.header("Referer", "https://www.youtube.com/")
        }
        return rb.build()
    }

    private fun fetchChunk(
        client: OkHttpClient,
        itemId: String,
        req: Request,
        partFile: File,
        append: Boolean
    ): ChunkResult {
        val call = client.newCall(req)
        DownloadExecutor.registerCall(itemId, call)
        try {
            call.execute().use { resp ->
                val code = resp.code
                val cr = resp.header("Content-Range") ?: ""
                val cl = resp.body?.contentLength() ?: -1L
                if (code != 200 && code != 206) {
                    return ChunkResult(code, 0L, cr, cl)
                }
                val body = resp.body ?: return ChunkResult(code, 0L, cr, cl)
                var written = 0L
                val buf = ByteArray(64 * 1024)
                FileOutputStream(partFile, append).use { out ->
                    body.byteStream().use { input ->
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                            written += n
                        }
                    }
                }
                return ChunkResult(code, written, cr, cl)
            }
        } finally {
            DownloadExecutor.unregisterCall(itemId, call)
        }
    }

    private fun fmtSpeed(bps: Double): String {
        if (bps <= 0.0) return "0 KB/s"
        val mb = bps / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format("%.1f MB/s", mb) else String.format("%.0f KB/s", bps / 1024.0)
    }

    private fun fmtEta(sec: Long): String {
        if (sec <= 0L) return "--"
        val m = sec / 60L
        val s = sec % 60L
        return if (m > 0L) "${m}m ${s}s" else "${s}s"
    }

    suspend fun download(
        context: Context,
        client: OkHttpClient,
        repository: DownloadRepository,
        item: DownloadItem,
        url: String,
        destFile: File,
        isRetryAfter403: Boolean = false,
        markCompleted: Boolean = true,
        progressStart: Float = 0f,
        progressEnd: Float = 100f,
        usedProxyFallback: Boolean = false,
        onProgress: suspend (DownloadItem) -> Unit
    ) {
        val partFile = File(destFile.parentFile, destFile.name + ".part")
        var offset = if (partFile.exists()) partFile.length() else 0L
        var chunkSize = if (usedProxyFallback) 512 * 1024L else 1024 * 1024L
        val speedTracker = SpeedTracker()
        speedTracker.record(System.currentTimeMillis(), offset)

        currentCoroutineContext().ensureActive()
        if (repository.isDeleted(item.id) || repository.isPaused(item.id)) {
            throw CancellationException("Download ${item.id} paused or deleted")
        }

        val first = fetchChunk(client, item.id, buildRequest(url, offset, offset + chunkSize - 1), partFile, offset > 0L)

        if (first.code == 416 && offset > 0L) {
            partFile.delete()
            download(
                context, client, repository, item, url, destFile,
                isRetryAfter403, markCompleted, progressStart, progressEnd, usedProxyFallback, onProgress
            )
            return
        }
        if (first.code == 403) {
            if (!isRetryAfter403 && !usedProxyFallback) {
                val itag = Regex("[?&]itag=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull()
                val isAudio = destFile.name.contains(".aud.") ||
                    destFile.name.endsWith(".mp3", ignoreCase = true) ||
                    destFile.name.endsWith(".m4a", ignoreCase = true)
                val fresh = VideoResolver.resolveFreshYoutubeUrl(
                    videoUrlOrId = item.url,
                    targetItag = itag,
                    isAudioOnly = isAudio
                )
                if (!fresh.isNullOrEmpty() && fresh != url) {
                    if (offset == 0L) partFile.delete()
                    download(
                        context, client, repository, item, fresh, destFile,
                        true, markCompleted, progressStart, progressEnd, false, onProgress
                    )
                    return
                }
            }
            if (!usedProxyFallback) {
                val vidId = Regex("(?:v=|youtu\\.be/|shorts/|embed/)([a-zA-Z0-9_-]{11})").find(item.url)?.groupValues?.get(1) ?: ""
                val enc = URLEncoder.encode(url, "UTF-8")
                val proxyUrl = "https://hkdownloader.online/api/download?type=youtube&id=$vidId&url=$enc&filename=stream.mp4"
                if (offset == 0L) partFile.delete()
                download(
                    context, client, repository, item, proxyUrl, destFile,
                    true, markCompleted, progressStart, progressEnd, true, onProgress
                )
                return
            }
        }
        if (first.code != 200 && first.code != 206) {
            throw Exception("Failed with HTTP code ${first.code}")
        }

        val crMatch = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE).find(first.contentRange)
        val totalBytes = when {
            crMatch != null -> crMatch.groupValues[3].toLong()
            first.code == 200 && first.contentLength > 0L -> offset + first.contentLength
            item.totalSize > 0L && markCompleted -> item.totalSize
            else -> -1L
        }

        var totalRead = offset + first.bytesWritten
        offset = totalRead
        speedTracker.record(System.currentTimeMillis(), totalRead)

        val initRaw = if (totalBytes > 0L) (totalRead.toFloat() / totalBytes).coerceIn(0f, 1f) else 0.05f
        val initPct = (progressStart + initRaw * (progressEnd - progressStart)).coerceIn(progressStart, progressEnd)
        val initUpdate = item.copy(
            status = "downloading",
            progress = initPct,
            totalSize = if (totalBytes > 0L && markCompleted) totalBytes else item.totalSize,
            downloadedSize = totalRead,
            speed = fmtSpeed(speedTracker.currentBytesPerSecond()),
            localPath = item.localPath.ifEmpty { destFile.absolutePath }
        )
        repository.addOrUpdateDownload(initUpdate)
        onProgress(initUpdate)

        while (totalBytes > 0L && offset < totalBytes) {
            currentCoroutineContext().ensureActive()
            if (repository.isDeleted(item.id) || repository.isPaused(item.id)) {
                throw CancellationException("Download ${item.id} paused or deleted")
            }

            val end = minOf(offset + chunkSize - 1L, totalBytes - 1L)
            var ok = false
            var lastErr: Exception? = null
            for (attempt in 0 until 3) {
                val res = try {
                    fetchChunk(client, item.id, buildRequest(url, offset, end), partFile, true)
                } catch (ce: Exception) {
                    if (ce is CancellationException) throw ce
                    lastErr = ce
                    if (chunkSize > 256 * 1024L) chunkSize = 256 * 1024L
                    continue
                }
                if (res.code == 200 || res.code == 206) {
                    totalRead += res.bytesWritten
                    offset = totalRead
                    speedTracker.record(System.currentTimeMillis(), totalRead)
                    val bps = speedTracker.currentBytesPerSecond()
                    val rawPct = (totalRead.toFloat() / totalBytes).coerceIn(0f, 1f)
                    val pct = (progressStart + rawPct * (progressEnd - progressStart)).coerceIn(progressStart, progressEnd)
                    val upd = item.copy(
                        status = "downloading",
                        progress = pct,
                        totalSize = if (markCompleted) totalBytes else item.totalSize,
                        downloadedSize = totalRead,
                        speed = fmtSpeed(bps),
                        eta = if (bps > 0) fmtEta(((totalBytes - totalRead) / bps).toLong()) else "--",
                        localPath = item.localPath.ifEmpty { destFile.absolutePath }
                    )
                    repository.addOrUpdateDownload(upd)
                    onProgress(upd)
                    ok = true
                    break
                } else {
                    lastErr = Exception("Failed with HTTP code ${res.code}")
                    if (res.code == 403 && !usedProxyFallback) {
                        val vidId = Regex("(?:v=|youtu\\.be/|shorts/|embed/)([a-zA-Z0-9_-]{11})").find(item.url)?.groupValues?.get(1) ?: ""
                        val enc = URLEncoder.encode(url, "UTF-8")
                        val proxyUrl = "https://hkdownloader.online/api/download?type=youtube&id=$vidId&url=$enc&filename=stream.mp4"
                        download(
                            context, client, repository, item, proxyUrl, destFile,
                            true, markCompleted, progressStart, progressEnd, true, onProgress
                        )
                        return
                    }
                    if (chunkSize > 256 * 1024L) chunkSize = 256 * 1024L
                }
            }
            if (!ok) {
                throw lastErr ?: Exception("Chunk download failed at byte $offset")
            }
        }

        if (destFile.exists()) destFile.delete()
        if (!partFile.renameTo(destFile)) {
            partFile.copyTo(destFile, overwrite = true)
            partFile.delete()
        }

        if (markCompleted) {
            val finalSize = if (destFile.exists() && destFile.length() > 0L) destFile.length() else totalRead
            try {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(destFile.absolutePath),
                    arrayOf(if (destFile.name.endsWith(".mp3", true) || destFile.name.endsWith(".m4a", true)) "audio/mpeg" else "video/mp4")
                ) { _, _ -> }
            } catch (_: Exception) {}

            val done = item.copy(
                status = "completed",
                progress = 100f,
                totalSize = finalSize,
                downloadedSize = finalSize,
                speed = "Saved to Downloads",
                eta = "0s",
                localPath = destFile.absolutePath
            )
            repository.addOrUpdateDownload(done)
            onProgress(done)
        }
    }
}
