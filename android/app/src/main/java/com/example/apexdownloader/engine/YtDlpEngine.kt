package com.example.apexdownloader.engine

import android.app.NotificationManager
import android.content.Context
import android.media.MediaScannerConnection
import android.util.Log
import com.example.apexdownloader.data.DownloadItem
import com.example.apexdownloader.data.DownloadRepository
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device yt-dlp + FFmpeg engine powered by youtubedl-android.
 * Downloads directly using the phone's own IP with zero Cloudflare proxy limits.
 */
object YtDlpEngine {
    private const val TAG = "YtDlpEngine"
    private const val PREFS_NAME = "hk_ytdlp_prefs"
    private const val KEY_LAST_UPDATE_MS = "last_ytdlp_update_ms"
    private const val UPDATE_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12 hours

    @Volatile
    private var appContext: Context? = null

    private val isInitialized = AtomicBoolean(false)
    private val isUpdating = AtomicBoolean(false)
    private val initLock = Any()
    private val updateLock = Any()

    // Matches yt-dlp progress speed strings such as "at  2.34MiB/s" or "at 450.2KiB/s"
    private val speedRegex = Regex("""at\s+([0-9.]+\s*[KMGTP]?i?B/s)""", RegexOption.IGNORE_CASE)
    private val sizeRegex = Regex("""of\s+~?\s*([0-9.]+)\s*([KMGTP]?i?B)""", RegexOption.IGNORE_CASE)

    fun initAsync(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        CoroutineScope(Dispatchers.IO).launch {
            try {
                File(ctx.noBackupFilesDir, "hk_cookies").listFiles()?.forEach { it.delete() }
            } catch (_: Throwable) {}
            if (ensureInitialized(ctx)) {
                updateIfNeeded(ctx, force = false)
            }
        }
    }

    fun updateIfNeeded(context: Context? = appContext, force: Boolean = false): String {
        val ctx = context?.applicationContext ?: appContext ?: return "No context"
        if (!ensureInitialized(ctx)) return "Engine not initialized"

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_UPDATE_MS, 0L)
        val now = System.currentTimeMillis()
        if (!force && last > 0L && (now - last) < UPDATE_INTERVAL_MS) {
            return "Up to date (checked recently)"
        }
        if (!isUpdating.compareAndSet(false, true)) {
            return "Update already in progress"
        }
        return synchronized(updateLock) {
            try {
                try {
                    Log.i(TAG, "Updating yt-dlp via STABLE channel (force=$force)...")
                    val status = YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel._STABLE)
                    val ver = try { YoutubeDL.getInstance().version(ctx) ?: "unknown" } catch (_: Throwable) { "unknown" }
                    prefs.edit().putLong(KEY_LAST_UPDATE_MS, System.currentTimeMillis()).apply()
                    Log.i(TAG, "yt-dlp STABLE update result: $status, version=$ver")
                    return@synchronized "yt-dlp $status ($ver)"
                } catch (e: Throwable) {
                    Log.w(TAG, "youtubedl-android update failed (${e.message}), trying direct GitHub release...")
                }

                val targetFile = File(ctx.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")
                val tmpFile = File(targetFile.parentFile, "yt-dlp.new")
                targetFile.parentFile?.mkdirs()

                val req = Request.Builder()
                    .url("https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp")
                    .header("User-Agent", "HK-Downloader-Pro-Android")
                    .build()
                NetworkClient.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw Exception("HTTP ${resp.code} downloading latest yt-dlp")
                    }
                    val body = resp.body ?: throw Exception("Empty yt-dlp release body")
                    FileOutputStream(tmpFile).use { out ->
                        body.byteStream().copyTo(out)
                    }
                }
                if (tmpFile.length() < 1_000_000L) {
                    tmpFile.delete()
                    throw Exception("Downloaded yt-dlp file too small (${tmpFile.length()} bytes)")
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                targetFile.setReadable(true, true)
                targetFile.setExecutable(true, true)

                val ver = try { YoutubeDL.getInstance().version(ctx) ?: "latest" } catch (_: Throwable) { "latest" }
                prefs.edit().putLong(KEY_LAST_UPDATE_MS, System.currentTimeMillis()).apply()
                Log.i(TAG, "Direct GitHub yt-dlp update succeeded! bytes=${targetFile.length()} version=$ver")
                "Updated yt-dlp directly ($ver)"
            } catch (e: Throwable) {
                Log.e(TAG, "Direct GitHub yt-dlp update failed: ${e.message}")
                "Update failed: ${e.message}"
            } finally {
                isUpdating.set(false)
            }
        }
    }

    fun ensureInitialized(context: Context? = appContext): Boolean {
        val ctx = context?.applicationContext ?: appContext ?: return false
        appContext = ctx
        if (isInitialized.get()) return true
        synchronized(initLock) {
            if (isInitialized.get()) return true
            return try {
                YoutubeDL.getInstance().init(ctx)
                try {
                    FFmpeg.getInstance().init(ctx)
                } catch (ffErr: Throwable) {
                    Log.w(TAG, "FFmpeg init failed (will still run single-file formats): ${ffErr.message}")
                }
                isInitialized.set(true)
                val ver = try { YoutubeDL.getInstance().version(ctx) ?: "unknown" } catch (_: Throwable) { "unknown" }
                Log.i(TAG, "yt-dlp + FFmpeg initialized on device (version=$ver)")
                true
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to initialize youtubedl-android: ${e.message}", e)
                false
            }
        }
    }

    fun cancel(processId: String) {
        try {
            if (isInitialized.get()) {
                YoutubeDL.getInstance().destroyProcessById(processId)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "cancel($processId) failed: ${e.message}")
        }
    }

    fun isAvailable(): Boolean = ensureInitialized(appContext)

    fun resolveFormats(url: String, context: Context? = appContext): ResolveOutcome {
        val ctx = context?.applicationContext ?: appContext
            ?: return ResolveOutcome.NotApplicable
        if (!ensureInitialized(ctx)) {
            return ResolveOutcome.Failed("On-device yt-dlp engine is still initializing")
        }

        return resolveFormatsInternal(url, ctx, allowAutoUpdate = true)
    }

    private fun resolveFormatsInternal(url: String, ctx: Context, allowAutoUpdate: Boolean): ResolveOutcome {
        val cookieFile = WebViewSessionManager.exportTempNetscapeCookiesForUrl(ctx, url)
        return try {
            val request = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--no-update")
                addOption("--no-check-certificates")
                addOption("--no-write-subs")
                addOption("--no-write-thumbnail")
                addOption("--socket-timeout", "10")
                if (cookieFile != null && cookieFile.exists()) {
                    addOption("--cookies", cookieFile.absolutePath)
                }
            }
            val info = YoutubeDL.getInstance().getInfo(request)
            val title = info.title?.takeIf { it.isNotBlank() } ?: "Video"
            val thumbnail = info.thumbnail ?: VideoResolver.extractYoutubeThumbnail(url)
            val rawFormats = info.formats.orEmpty()

            val formats = mutableListOf<VideoFormat>()
            val addedHeights = mutableSetOf<Int>()

            // Find best audio size estimate for muxed size calculation
            val bestAudioBytes = rawFormats
                .filter { (it.vcodec == "none" || it.vcodec.isNullOrEmpty()) && !it.acodec.isNullOrEmpty() && it.acodec != "none" }
                .maxOfOrNull { f ->
                    when {
                        f.fileSize > 0L -> f.fileSize
                        f.fileSizeApproximate > 0L -> f.fileSizeApproximate
                        else -> 0L
                    }
                } ?: 0L

            val candidateHeights = listOf(2160, 1440, 1080, 720, 480, 360)
            for (h in candidateHeights) {
                val matchingVideo = rawFormats.filter { f ->
                    f.height == h && !f.vcodec.isNullOrEmpty() && f.vcodec != "none"
                }
                if (matchingVideo.isNotEmpty() && addedHeights.add(h)) {
                    val best = matchingVideo.maxByOrNull { f ->
                        when {
                            f.ext == "mp4" -> 2
                            else -> 1
                        } * 1_000_000_000L + maxOf(f.fileSize, f.fileSizeApproximate, 0L)
                    }
                    val vSize = best?.let { maxOf(it.fileSize, it.fileSizeApproximate, 0L) } ?: 0L
                    val hasEmbeddedAudio = best?.let { !it.acodec.isNullOrEmpty() && it.acodec != "none" } == true
                    val estSize = when {
                        vSize > 0L && hasEmbeddedAudio -> vSize
                        vSize > 0L -> vSize + bestAudioBytes
                        else -> null
                    }
                    val label = when (h) {
                        2160 -> "2160p 4K (MP4)"
                        1440 -> "1440p 2K (MP4)"
                        1080 -> "1080p Full HD (MP4)"
                        720 -> "720p HD (MP4)"
                        480 -> "480p SD (MP4)"
                        else -> "${h}p Standard (MP4)"
                    }
                    val selector = "bestvideo[height<=$h][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$h]+bestaudio/best[height<=$h][ext=mp4]/best[height<=$h]"
                    formats.add(
                        VideoFormat(
                            formatId = "ytdlp|$selector",
                            note = label,
                            ext = "mp4",
                            sizeBytes = estSize
                        )
                    )
                }
            }

            // Always include a safe universal Best Video fallback if specific heights weren't reported
            if (formats.isEmpty()) {
                formats.add(
                    VideoFormat(
                        formatId = "ytdlp|bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/best",
                        note = "Best Quality Video (MP4)",
                        ext = "mp4",
                        sizeBytes = if (info.fileSize > 0L) info.fileSize else null
                    )
                )
            }

            // Add Audio Only (MP3) option
            formats.add(
                VideoFormat(
                    formatId = "ytdlp|audio_mp3",
                    note = "Audio Only (MP3)",
                    ext = "mp3",
                    sizeBytes = if (bestAudioBytes > 0L) bestAudioBytes else null
                )
            )

            ResolveOutcome.Success(title = title, thumbnail = thumbnail, formats = formats)
        } catch (e: YoutubeDLException) {
            val raw = e.message ?: "yt-dlp failed to analyze link"
            Log.w(TAG, "resolveFormats failed for $url: $raw")
            if (allowAutoUpdate && (raw.contains("403") || raw.contains("Signature", ignoreCase = true) || raw.contains("unable to extract", ignoreCase = true))) {
                updateIfNeeded(ctx, force = true)
                return resolveFormatsInternal(url, ctx, allowAutoUpdate = false)
            }
            ResolveOutcome.Failed(cleanErrorMessage(raw))
        } catch (e: Throwable) {
            val msg = cleanErrorMessage(e.message ?: "yt-dlp error")
            Log.w(TAG, "resolveFormats error for $url: $msg")
            ResolveOutcome.Failed(msg)
        } finally {
            try { cookieFile?.delete() } catch (_: Throwable) {}
        }
    }

    suspend fun downloadVideo(
        context: Context,
        repository: DownloadRepository,
        item: DownloadItem,
        formatSelector: String,
        destFile: File,
        onProgress: suspend (DownloadItem) -> Unit,
        allowAutoUpdate: Boolean = true
    ) {
        val ctx = context.applicationContext
        if (!ensureInitialized(ctx)) {
            throw Exception("On-device yt-dlp engine failed to initialize")
        }

        currentCoroutineContext().ensureActive()
        if (repository.isDeleted(item.id) || repository.isPaused(item.id)) {
            throw CancellationException("Download ${item.id} paused or deleted")
        }

        val safeId = item.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val workDir = File(ctx.cacheDir, "hk_ytdlp/$safeId")
        val tempDir = File(workDir, "tmp")
        // Keep existing workDir on pause/retry so yt-dlp --continue resumes right where it left off!
        tempDir.mkdirs()

        val isAudio = formatSelector == "audio_mp3" ||
            destFile.name.endsWith(".mp3", ignoreCase = true) ||
            destFile.name.endsWith(".m4a", ignoreCase = true)

        val outputTemplate = File(workDir, "output.%(ext)s").absolutePath
        val cookieFile = WebViewSessionManager.exportTempNetscapeCookiesForUrl(ctx, item.url)

        val request = YoutubeDLRequest(item.url).apply {
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--no-update")
            addOption("--no-check-certificates")
            addOption("--no-mtime")
            addOption("--newline")
            addOption("--continue")
            addOption("--http-chunk-size", "10M")
            addOption("--buffer-size", "16K")
            addOption("--concurrent-fragments", "8")
            addOption("--socket-timeout", "15")
            addOption("--retries", "15")
            addOption("--fragment-retries", "15")
            addOption("--retry-sleep", "http:exp=1:8")
            addOption("-P", "temp:${tempDir.absolutePath}")
            addOption("-o", outputTemplate)
            if (cookieFile != null && cookieFile.exists()) {
                addOption("--cookies", cookieFile.absolutePath)
            }
            if (isAudio) {
                addOption("-f", "bestaudio/best")
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "0")
            } else {
                val sel = if (formatSelector.isBlank() || formatSelector == "best") {
                    "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best[ext=mp4]/best"
                } else {
                    formatSelector
                }
                addOption("-f", sel)
                addOption("--merge-output-format", "mp4")
            }
        }

        val notifManager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val notifId = DownloadNotifications.notificationIdFor(item.id)
        DownloadNotifications.ensureChannel(ctx)

        var lastProgressEmit = 0L
        var lastNotifEmit = 0L
        var lastTotalBytes = item.totalSize
        var lastDownloadedBytes = item.downloadedSize
        var trackIndex = 0 // 0 = before first destination, 1 = video/single, 2 = audio
        var currentTrackIsAudio = isAudio
        var highestPct = if (item.downloadedSize > 0L) item.progress.coerceIn(0f, 96f) else 0f
        var finishedSuccessfully = false

        val startState = item.copy(
            status = "downloading",
            progress = highestPct,
            downloadedSize = lastDownloadedBytes,
            speed = if (lastDownloadedBytes > 0L) "Resuming..." else "Connecting...",
            localPath = destFile.absolutePath
        )
        repository.addOrUpdateDownload(startState)
        onProgress(startState)

        try {
            YoutubeDL.getInstance().execute(request, item.id) { progress, etaInSeconds, line ->
                // Track which stream yt-dlp is currently downloading so the progress bar
                // moves smoothly: Video (0% -> 80%) -> Audio (80% -> 96%) -> Merge (97% -> 99%)
                if (line.contains("Destination:", ignoreCase = true) || line.contains("already been downloaded", ignoreCase = true)) {
                    val lower = line.lowercase()
                    if (lower.contains(".f") && (lower.contains(".m4a") || lower.contains(".webm") || lower.contains(".opus") || lower.contains(".aac"))) {
                        if (trackIndex == 1 && !isAudio) {
                            trackIndex = 2
                            currentTrackIsAudio = true
                        } else if (trackIndex == 0) {
                            trackIndex = 1
                            currentTrackIsAudio = isAudio
                        }
                    } else if (trackIndex == 0) {
                        trackIndex = 1
                    } else if (trackIndex == 1 && !isAudio && lower.contains("destination:")) {
                        trackIndex = 2
                        currentTrackIsAudio = true
                    }
                }

                val isMerging = line.contains("[Merger]", ignoreCase = true) ||
                    line.contains("[ExtractAudio]", ignoreCase = true) ||
                    line.contains("Merging formats", ignoreCase = true)

                val now = System.currentTimeMillis()
                if (!isMerging && now - lastProgressEmit < 250L && progress < 100f) return@execute
                lastProgressEmit = now

                val parsedSpeed = speedRegex.find(line)?.groupValues?.get(1)
                val sizeMatch = sizeRegex.find(line)
                if (sizeMatch != null) {
                    val est = parseSizeToBytes(sizeMatch.groupValues[1], sizeMatch.groupValues[2])
                    if (est > 0L && (trackIndex <= 1 || isAudio)) {
                        lastTotalBytes = est
                    }
                }

                val trackRawPct = if (progress >= 0f) progress.coerceIn(0f, 100f) else 0f
                val overallPct = when {
                    isMerging -> maxOf(highestPct, 97f)
                    isAudio -> (trackRawPct * 0.96f).coerceIn(0f, 96f)
                    trackIndex >= 2 -> (80f + trackRawPct * 0.16f).coerceIn(80f, 96f)
                    else -> (trackRawPct * 0.80f).coerceIn(0f, 80f)
                }
                highestPct = maxOf(highestPct, overallPct)

                val downloaded = if (lastTotalBytes > 0L && highestPct > 0f) {
                    ((highestPct / 100f) * lastTotalBytes).toLong().coerceAtLeast(lastDownloadedBytes)
                } else lastDownloadedBytes
                lastDownloadedBytes = downloaded

                val phasePrefix = when {
                    isMerging -> "Merging video & audio..."
                    trackIndex >= 2 -> "Audio"
                    trackIndex == 1 && !isAudio -> "Video"
                    else -> "Downloading"
                }
                val speedLabel = when {
                    isMerging -> phasePrefix
                    !parsedSpeed.isNullOrBlank() -> "$phasePrefix • $parsedSpeed"
                    else -> "$phasePrefix..."
                }
                val etaLabel = when {
                    isMerging -> "Almost done"
                    etaInSeconds > 0L -> formatEta(etaInSeconds)
                    else -> "--"
                }

                val upd = item.copy(
                    status = "downloading",
                    progress = highestPct,
                    totalSize = lastTotalBytes,
                    downloadedSize = downloaded,
                    speed = speedLabel,
                    eta = etaLabel,
                    localPath = destFile.absolutePath
                )
                repository.addOrUpdateDownload(upd)

                // Keep Android notification bar strictly in sync (throttled to 700ms so IPC stays light)
                if (isMerging || now - lastNotifEmit >= 700L) {
                    lastNotifEmit = now
                    try {
                        notifManager?.notify(
                            notifId,
                            DownloadNotifications.buildProgressNotification(
                                context = ctx,
                                downloadId = item.id,
                                title = item.title.ifEmpty { item.filename },
                                progressPercent = highestPct.toInt(),
                                statusText = if (etaLabel != "--" && !isMerging) "$speedLabel • $etaLabel" else speedLabel,
                                indeterminate = isMerging
                            )
                        )
                    } catch (_: Throwable) {}
                }
            }

            currentCoroutineContext().ensureActive()
            if (repository.isDeleted(item.id) || repository.isPaused(item.id)) {
                throw CancellationException("Download ${item.id} paused or deleted")
            }

            // Find the produced output file in workDir
            val produced = workDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("output.") && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.length() }
                ?: throw Exception("yt-dlp finished without creating an output file")

            if (destFile.exists()) destFile.delete()
            destFile.parentFile?.mkdirs()
            if (!produced.renameTo(destFile)) {
                produced.copyTo(destFile, overwrite = true)
            }

            val finalSize = destFile.length()
            finishedSuccessfully = true
            try {
                MediaScannerConnection.scanFile(
                    ctx,
                    arrayOf(destFile.absolutePath),
                    arrayOf(if (isAudio) "audio/mpeg" else "video/mp4")
                ) { _, _ -> }
            } catch (_: Throwable) {}

            val finished = item.copy(
                status = "completed",
                progress = 100f,
                totalSize = finalSize,
                downloadedSize = finalSize,
                speed = "Saved to Downloads",
                eta = "0s",
                localPath = destFile.absolutePath
            )
            repository.addOrUpdateDownload(finished)
            onProgress(finished)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: YoutubeDL.CanceledException) {
            throw CancellationException("Download ${item.id} canceled")
        } catch (e: YoutubeDLException) {
            if (repository.isDeleted(item.id) || repository.isPaused(item.id)) {
                throw CancellationException("Download ${item.id} paused or deleted")
            }
            val raw = e.message ?: "yt-dlp download failed"
            Log.e(TAG, "downloadVideo failed for ${item.url}: $raw")
            if (allowAutoUpdate && (raw.contains("403") || raw.contains("Forbidden", ignoreCase = true) || raw.contains("Signature", ignoreCase = true))) {
                val updState = item.copy(
                    status = "downloading",
                    progress = highestPct,
                    downloadedSize = lastDownloadedBytes,
                    speed = "Updating yt-dlp engine...",
                    localPath = destFile.absolutePath
                )
                repository.addOrUpdateDownload(updState)
                onProgress(updState)
                updateIfNeeded(ctx, force = true)
                downloadVideo(
                    context = context,
                    repository = repository,
                    item = updState,
                    formatSelector = formatSelector,
                    destFile = destFile,
                    onProgress = onProgress,
                    allowAutoUpdate = false
                )
                return
            }
            throw Exception(cleanErrorMessage(raw))
        } finally {
            try {
                cookieFile?.delete()
            } catch (_: Throwable) {}
            // Only remove workDir after completion so paused/failed downloads resume from the last byte!
            if (finishedSuccessfully) {
                try {
                    if (workDir.exists()) workDir.deleteRecursively()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun parseSizeToBytes(numStr: String, unit: String): Long {
        val value = numStr.toDoubleOrNull() ?: return 0L
        val mult = when (unit.uppercase()) {
            "KIB" -> 1024.0
            "MIB" -> 1024.0 * 1024.0
            "GIB" -> 1024.0 * 1024.0 * 1024.0
            "KB" -> 1000.0
            "MB" -> 1000.0 * 1000.0
            "GB" -> 1000.0 * 1000.0 * 1000.0
            else -> 1.0
        }
        return (value * mult).toLong()
    }

    private fun formatEta(seconds: Long): String {
        if (seconds <= 0L) return "--"
        val m = seconds / 60L
        val s = seconds % 60L
        return if (m > 0L) "${m}m ${s}s ETA" else "${s}s ETA"
    }

    private fun cleanErrorMessage(raw: String): String {
        val lower = raw.lowercase()
        return when {
            lower.contains("confirm you") && lower.contains("not a bot") ->
                "YouTube asked to verify you're not a bot for this video. Try opening it in Settings → Connected Accounts or try a different link."
            lower.contains("private video") ->
                "This video is private and cannot be downloaded."
            lower.contains("video unavailable") ->
                "This video is unavailable or region-restricted."
            lower.contains("age") && lower.contains("sign in") ->
                "This video is age-restricted and requires sign-in."
            else -> {
                raw.lines()
                    .firstOrNull { it.contains("ERROR:", ignoreCase = true) }
                    ?.substringAfter("ERROR:", raw)
                    ?.trim()
                    ?.take(180)
                    ?: raw.trim().take(180)
            }
        }
    }
}
