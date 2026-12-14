package com.fetchy.app

import android.content.Context
import android.net.Uri
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** An error retrying won't fix (404, DRM, server dropped Range support, etc.). */
class FatalDownloadException(message: String) : Exception(message)

/**
 * IDM-style engine.
 *  - Plain files: probes the server, splits the file into byte ranges, downloads them in parallel,
 *    retries on network errors and resumes after pause/restart.
 *  - HLS streams (.m3u8): lists the available qualities, then downloads the chosen quality's segments in
 *    parallel (AES-128 supported) and joins them into one file.
 */
@OptIn(InternalCoroutinesApi::class)
class DownloadEngine(private val app: Context, private val repo: DownloadRepository) {

    private companion object {
        const val MAX_CONNECTIONS = 8
        const val MIN_PART_BYTES = 2L * 1024 * 1024
        const val MAX_RETRIES = 5
        const val MAX_SIMULTANEOUS_DOWNLOADS = 3
        const val HLS_PARALLEL_SEGMENTS = 6
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val gate = Semaphore(MAX_SIMULTANEOUS_DOWNLOADS)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val workDir: File
        get() = File(app.getExternalFilesDir(null) ?: app.filesDir, "downloads").also { it.mkdirs() }

    private fun partFile(id: String) = File(workDir, "$id.part")

    // ---------------------------------------------------------------- public API

    fun enqueue(
        url: String,
        fileName: String? = null,
        referer: String? = null,
        userAgent: String? = null,
        cookies: String? = null,
    ): String {
        val id = UUID.randomUUID().toString()
        repo.add(
            DownloadItem(
                id = id,
                url = url.trim(),
                fileName = sanitizeFileName(fileName ?: guessFileName(url)),
                referer = referer,
                userAgent = userAgent,
                cookies = cookies,
            )
        )
        start(id)
        return id
    }

    /** Queues one quality of an HLS stream. [baseName] has no extension; it is added when the file is saved. */
    fun enqueueHls(
        playlistUrl: String,
        baseName: String,
        referer: String? = null,
        userAgent: String? = null,
        cookies: String? = null,
    ): String {
        val id = UUID.randomUUID().toString()
        repo.add(
            DownloadItem(
                id = id,
                url = playlistUrl,
                hlsUrl = playlistUrl,
                fileName = sanitizeFileName(baseName) + ".ts",
                referer = referer,
                userAgent = userAgent,
                cookies = cookies,
            )
        )
        start(id)
        return id
    }

    /** Starts a new download or resumes a paused/failed one. */
    fun start(id: String) {
        if (jobs[id]?.isActive == true) return
        repo.update(id) { it.copy(status = Status.QUEUED, error = null) }
        DownloadService.start(app)
        jobs[id] = scope.launch {
            try {
                gate.withPermit { run(id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                repo.update(id) {
                    it.copy(status = Status.FAILED, error = e.message ?: e.javaClass.simpleName, speedBps = 0)
                }
            }
        }
    }

    fun pause(id: String) {
        jobs.remove(id)?.cancel()
        repo.update(id) { if (it.status == Status.COMPLETED) it else it.copy(status = Status.PAUSED, speedBps = 0) }
    }

    fun pauseAll() {
        repo.items.value
            .filter { it.status == Status.DOWNLOADING || it.status == Status.QUEUED }
            .forEach { pause(it.id) }
    }

    /** Removes the entry and its partial data. A finished file in Downloads/Fetchy is left untouched. */
    fun delete(id: String) {
        jobs.remove(id)?.cancel()
        partFile(id).delete()
        File(workDir, id).deleteRecursively()
        repo.remove(id)
    }

    /**
     * Looks at a link and lists what can be downloaded from it: every quality of an HLS stream,
     * or the single file with its size. Throws with a readable message if it can't be downloaded.
     */
    suspend fun probeQualities(
        url: String,
        referer: String?,
        userAgent: String?,
        cookies: String?,
    ): List<QualityOption> = withContext(Dispatchers.IO) {
        val item = DownloadItem(
            id = "probe", url = url, fileName = guessFileName(url),
            referer = referer, userAgent = userAgent, cookies = cookies,
        )
        // Page links (YouTube, Facebook, TikTok, ...) go to yt-dlp; plain file / .m3u8 links skip it.
        var siteError: String? = null
        if (!looksLikeMedia(url)) {
            try {
                return@withContext ytdlOptions(url, referer, cookies)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                siteError = friendlyYtdlError(e)
            }
        }
        try {
            directOptions(url, item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw FatalDownloadException(siteError ?: e.message ?: "Couldn't read this link")
        }
    }

    private suspend fun directOptions(url: String, item: DownloadItem): List<QualityOption> = withContext(Dispatchers.IO) {
        if (url.substringBefore('?').lowercase(Locale.ROOT).endsWith(".m3u8")) {
            return@withContext hlsOptions(url, item)
        }
        val info = probe(item)
        if (info.mimeType?.contains("mpegurl", ignoreCase = true) == true) {
            return@withContext hlsOptions(url, item)
        }
        val size = if (info.totalBytes > 0) formatBytes(info.totalBytes) else "Unknown size"
        listOf(QualityOption("Original file", "$size · ${info.fileName}", url, isHls = false))
    }

    // ---------------------------------------------------------------- yt-dlp (site links)

    @Volatile
    private var ytdlReady = false
    private val ytdlLock = Any()

    /** First use unpacks the bundled Python + yt-dlp + ffmpeg; afterwards yt-dlp self-updates at most once a day. */
    private fun ensureYtdl() {
        if (ytdlReady) return
        synchronized(ytdlLock) {
            if (ytdlReady) return
            try {
                YoutubeDL.getInstance().init(app)
                FFmpeg.getInstance().init(app)
            } catch (e: YoutubeDLException) {
                throw FatalDownloadException("The video engine failed to start: ${e.message}")
            }
            ytdlReady = true
            val prefs = app.getSharedPreferences("fetchy", Context.MODE_PRIVATE)
            if (System.currentTimeMillis() - prefs.getLong("ytdl_updated", 0L) > 24L * 3600 * 1000) {
                // Sites change constantly, so a stale yt-dlp is the #1 reason downloads break.
                runCatching { YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.NIGHTLY) }
                    .onSuccess { prefs.edit().putLong("ytdl_updated", System.currentTimeMillis()).apply() }
            }
        }
    }

    /** yt-dlp wants a Netscape cookie file; the in-app browser gives us a "a=b; c=d" header. */
    private fun writeCookieFile(url: String, header: String?, file: File): File? {
        if (header.isNullOrBlank()) return null
        val host = Uri.parse(url).host ?: return null
        val labels = host.split('.')
        val domain = "." + labels.takeLast(2).joinToString(".")
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        for (pair in header.split(';')) {
            val i = pair.indexOf('=')
            if (i <= 0) continue
            sb.append("$domain\tTRUE\t/\tFALSE\t0\t${pair.substring(0, i).trim()}\t${pair.substring(i + 1).trim()}\n")
        }
        file.writeText(sb.toString())
        return file
    }

    private fun friendlyYtdlError(e: Throwable): String {
        val raw = (e.message ?: e.javaClass.simpleName)
        val line = raw.lines().lastOrNull { it.contains("ERROR:") } ?: raw.lines().lastOrNull { it.isNotBlank() } ?: raw
        val msg = line.substringAfter("ERROR:").trim().replace(Regex("^\\[[^\\]]+\\][^:]*:\\s*"), "")
        return when {
            msg.contains("Unsupported URL", true) ->
                "No video was found at this link. Open the page in the Browser tab and tap the download button when the video is playing."
            msg.contains("sign in", true) || msg.contains("log in", true) || msg.contains("login", true) ||
                msg.contains("cookies", true) || msg.contains("age", true) && msg.contains("confirm", true) ->
                "This video needs you to be signed in. Sign in to the site in the Browser tab, then try again.\n\n$msg"
            msg.contains("private", true) -> "This video is private."
            msg.contains("drm", true) -> "This video is DRM-protected and can't be downloaded."
            else -> msg.take(300).ifBlank { "Couldn't read this link" }
        }
    }

    private fun ytdlOptions(url: String, referer: String?, cookies: String?): List<QualityOption> {
        ensureYtdl()
        val cookieFile = writeCookieFile(url, cookies, File(app.filesDir, "probe.cookies.txt"))
        try {
            val request = YoutubeDLRequest(url).addOption("--no-playlist").addOption("--no-warnings")
            referer?.let { request.addOption("--referer", it) }
            cookieFile?.let { request.addOption("--cookies", it.absolutePath) }
            return buildYtdlOptions(url, YoutubeDL.getInstance().getInfo(request))
        } finally {
            cookieFile?.delete()
        }
    }

    private fun buildYtdlOptions(url: String, info: VideoInfo): List<QualityOption> {
        val title = info.title ?: info.fulltitle ?: "video"
        val formats = info.formats.orEmpty()

        fun sizeOf(f: VideoFormat): Long = when {
            f.fileSize > 0 -> f.fileSize
            f.fileSizeApproximate > 0 -> f.fileSizeApproximate
            f.tbr > 0 && info.duration > 0 -> f.tbr * 125L * info.duration
            else -> 0L
        }

        val videos = formats.filter { it.height > 0 && it.vcodec != "none" }
        val audios = formats.filter { it.vcodec == "none" && it.acodec != "none" }
        val audioSize = audios.maxOfOrNull { sizeOf(it) } ?: 0L
        val out = mutableListOf<QualityOption>()

        for (h in videos.map { it.height }.distinct().sortedDescending().take(8)) {
            val best = videos.filter { it.height == h }.maxByOrNull { sizeOf(it) } ?: continue
            val size = sizeOf(best) + if (best.acodec == "none") audioSize else 0L
            val details = mutableListOf<String>()
            best.ext?.takeIf { it.isNotBlank() }?.let { details += "mp4" }
            if (best.fps > 30) details += "${best.fps} fps"
            details += if (size > 0) "~" + formatBytes(size) else "size unknown"
            out += QualityOption(
                label = qualityLabel(h),
                detail = details.joinToString(" · "),
                url = url,
                isHls = false,
                ytArgs = listOf(
                    "-f", "bv*[height<=$h]+ba/b[height<=$h]/b",
                    "-S", "res,vcodec:h264,acodec:m4a",
                    "--merge-output-format", "mp4",
                ),
                title = title,
            )
        }

        if (out.isEmpty()) {
            val size = if (info.fileSize > 0) info.fileSize else info.fileSizeApproximate
            out += QualityOption(
                label = "Best available",
                detail = if (size > 0) "~" + formatBytes(size) else "size unknown",
                url = url,
                isHls = false,
                ytArgs = listOf("-f", "bv*+ba/b", "--merge-output-format", "mp4"),
                title = title,
            )
        }

        out += QualityOption(
            label = "Audio only · MP3",
            detail = if (audioSize > 0) "~" + formatBytes(audioSize) else "best audio, converted to MP3",
            url = url,
            isHls = false,
            ytArgs = listOf("-f", "ba/b", "-x", "--audio-format", "mp3", "--audio-quality", "0"),
            title = title,
        )
        return out
    }

    fun enqueueYtdl(
        pageUrl: String,
        title: String,
        args: List<String>,
        referer: String? = null,
        userAgent: String? = null,
        cookies: String? = null,
    ): String {
        val id = UUID.randomUUID().toString()
        val ext = if (args.contains("--audio-format")) ".mp3" else ".mp4"
        repo.add(
            DownloadItem(
                id = id,
                url = pageUrl,
                fileName = sanitizeFileName(title) + ext,
                referer = referer,
                userAgent = userAgent,
                cookies = cookies,
                ytdlp = true,
                ytArgs = args,
            )
        )
        start(id)
        return id
    }

    private fun parseSize(value: String, unit: String): Long {
        val mult = when (unit.uppercase(Locale.ROOT)) {
            "K" -> 1024.0
            "M" -> 1024.0 * 1024
            "G" -> 1024.0 * 1024 * 1024
            else -> 1.0
        }
        return ((value.toDoubleOrNull() ?: 0.0) * mult).toLong()
    }

    private val speedRegex = Regex("""at\s+([\d.]+)\s*([KMG]?)i?B/s""")
    private val sizeRegex = Regex("""of\s+~?\s*([\d.]+)\s*([KMG]?)i?B""")

    private suspend fun runYtdl(id: String) = coroutineScope {
        val item = repo.get(id) ?: return@coroutineScope
        ensureYtdl()
        repo.update(id) { it.copy(status = Status.DOWNLOADING, error = null, speedBps = 0) }

        val dir = File(workDir, id).also { it.mkdirs() }
        val cookieFile = writeCookieFile(item.url, item.cookies, File(app.filesDir, "$id.cookies.txt"))

        val request = YoutubeDLRequest(item.url)
            .addOption("--no-playlist")
            .addOption("--no-warnings")
            .addOption("--windows-filenames")
            .addOption("-o", "${dir.absolutePath}/%(title).100s.%(ext)s")
            .addOption("--retries", 10)
            .addOption("--fragment-retries", 10)
            .addOption("--concurrent-fragments", 4)
        request.addCommands(item.ytArgs)
        item.referer?.let { request.addOption("--referer", it) }
        cookieFile?.let { request.addOption("--cookies", it.absolutePath) }

        // Pausing destroys the yt-dlp process the moment cancellation starts.
        val handle = currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) {
            if (it != null) YoutubeDL.getInstance().destroyProcessById(id)
        }
        try {
            YoutubeDL.getInstance().execute(request, id) { progress, eta, line ->
                val speed = speedRegex.find(line)?.let { parseSize(it.groupValues[1], it.groupValues[2]) }
                val total = sizeRegex.find(line)?.let { parseSize(it.groupValues[1], it.groupValues[2]) }
                repo.update(id, persist = false) {
                    it.copy(
                        percent = progress.coerceAtLeast(0f),
                        etaSec = eta,
                        speedBps = speed ?: it.speedBps,
                        totalBytes = if (total != null && total > 0) total else it.totalBytes,
                    )
                }
            }
        } catch (e: YoutubeDL.CanceledException) {
            throw CancellationException("paused")
        } catch (e: YoutubeDLException) {
            throw FatalDownloadException(friendlyYtdlError(e))
        } finally {
            handle.dispose()
            cookieFile?.delete()
        }
        currentCoroutineContext().ensureActive()

        val result = dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.contains(".part-") }
            ?.maxByOrNull { it.length() }
            ?: throw IOException("The download finished but no file was produced")

        val name = result.name
        val size = result.length()
        val mime = guessMime(name)
        val uri = exportToDownloads(app, result, name, mime)
        dir.deleteRecursively()
        repo.update(id) {
            it.copy(
                status = Status.COMPLETED, savedUri = uri.toString(), mimeType = mime, fileName = name,
                totalBytes = size, percent = 100f, speedBps = 0, etaSec = -1, error = null,
            )
        }
    }

    // ---------------------------------------------------------------- dispatch

    private suspend fun run(id: String) {
        val first = repo.get(id) ?: return
        when {
            first.ytdlp -> runYtdl(id)
            first.hlsUrl != null -> runHls(id)
            else -> runFile(id)
        }
    }

    // ---------------------------------------------------------------- plain files

    private suspend fun runFile(id: String) = coroutineScope {
        var item = repo.get(id) ?: return@coroutineScope
        repo.update(id) { it.copy(status = Status.DOWNLOADING, error = null, speedBps = 0) }

        val file = partFile(id)

        if (item.parts.isEmpty()) {
            item = probe(item)
            repo.update(id) { item }
        } else if (item.downloadedBytes > 0 && (!item.acceptsRanges || !file.exists())) {
            // Can't resume (server has no Range support or the partial file is gone): start over.
            item = item.copy(parts = item.parts.map { it.copy(downloaded = 0) })
            repo.update(id) { item }
        }

        val current = item
        RandomAccessFile(file, "rw").use { raf ->
            if (current.totalBytes > 0 && raf.length() != current.totalBytes) raf.setLength(current.totalBytes)
        }

        val parts = current.parts
        val counters = AtomicLongArray(LongArray(parts.size) { parts[it].downloaded })

        fun snapshot(): List<Part> = parts.mapIndexed { i, p -> p.copy(downloaded = counters.get(i)) }
        fun totalDone(): Long {
            var sum = 0L
            for (i in 0 until counters.length()) sum += counters.get(i)
            return sum
        }

        // Pushes progress + speed to the UI twice a second; persists to disk every few seconds.
        val ticker = launch {
            var lastBytes = totalDone()
            var lastTime = System.nanoTime()
            var lastPersist = lastTime
            var speed = 0L
            while (isActive) {
                delay(500)
                val now = System.nanoTime()
                val bytes = totalDone()
                val instant = (bytes - lastBytes) * 1_000_000_000L / (now - lastTime).coerceAtLeast(1)
                speed = if (speed == 0L) instant else (speed * 0.6 + instant * 0.4).toLong()
                lastBytes = bytes
                lastTime = now
                val persist = now - lastPersist > 3_000_000_000L
                if (persist) lastPersist = now
                val snap = snapshot()
                repo.update(id, persist) { it.copy(parts = snap, speedBps = speed) }
            }
        }

        try {
            parts.filter { !it.isDone }
                .map { part -> async { downloadPart(current, part, file, counters) } }
                .awaitAll()
        } finally {
            ticker.cancel()
            withContext(NonCancellable) {
                val snap = snapshot()
                repo.update(id) { it.copy(parts = snap, speedBps = 0) }
            }
        }

        // ---- finished all ranges
        var done = repo.get(id) ?: return@coroutineScope
        if (done.totalBytes <= 0) {
            val got = counters.get(0)
            done = done.copy(totalBytes = got, parts = listOf(Part(0, 0, got - 1, got)))
        }
        if (done.parts.any { !it.isDone }) throw IOException("Download incomplete")

        val mime = done.mimeType ?: guessMime(done.fileName)
        val uri = exportToDownloads(app, file, done.fileName, mime)
        repo.update(id) {
            done.copy(status = Status.COMPLETED, savedUri = uri.toString(), mimeType = mime, speedBps = 0, error = null)
        }
    }

    /** Asks for bytes 0-0 to learn the size, Range support, real file name and content type in one request. */
    private fun probe(item: DownloadItem): DownloadItem {
        val request = Request.Builder().url(item.url).applyHeaders(item).header("Range", "bytes=0-0").build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw FatalDownloadException("Server answered HTTP ${resp.code}")

            val contentType = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
            if (contentType == "text/html") {
                throw FatalDownloadException(
                    "That link is a web page, not a file. Open it in the Browser tab to find the media."
                )
            }

            val total: Long
            val ranges: Boolean
            if (resp.code == 206) {
                total = resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
                ranges = total > 0
            } else {
                total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                ranges = false
            }

            var name = fileNameFromContentDisposition(resp.header("Content-Disposition")) ?: item.fileName
            if (!name.contains('.')) extensionFor(contentType)?.let { name = "$name.$it" }

            val parts = when {
                ranges -> splitParts(total)
                total > 0 -> listOf(Part(0, 0, total - 1))
                else -> listOf(Part(0, 0, -1))
            }
            return item.copy(
                fileName = name,
                totalBytes = total,
                acceptsRanges = ranges,
                parts = parts,
                mimeType = contentType?.takeIf { it != "application/octet-stream" },
                status = Status.DOWNLOADING,
            )
        }
    }

    private fun splitParts(total: Long): List<Part> {
        val n = (total / MIN_PART_BYTES).toInt().coerceIn(1, MAX_CONNECTIONS)
        val size = total / n
        return List(n) { i ->
            val start = i * size
            val end = if (i == n - 1) total - 1 else start + size - 1
            Part(i, start, end)
        }
    }

    private suspend fun downloadPart(item: DownloadItem, part: Part, file: File, counters: AtomicLongArray) {
        var attempt = 0
        while (true) {
            try {
                streamPart(item, part, file, counters)
                return
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive() // paused/cancelled -> stop, don't retry
                if (++attempt > MAX_RETRIES) throw e
                delay(1000L * attempt)
            }
        }
    }

    private suspend fun streamPart(item: DownloadItem, part: Part, file: File, counters: AtomicLongArray) {
        if (!item.acceptsRanges) counters.set(part.index, 0) // can't resume mid-stream: restart this part
        val already = counters.get(part.index)
        val from = part.start + already

        val request = Request.Builder().url(item.url).applyHeaders(item).apply {
            if (item.acceptsRanges) {
                header("Range", if (part.end >= 0) "bytes=$from-${part.end}" else "bytes=$from-")
            }
        }.build()

        val call = client.newCall(request)
        // Pausing cancels the coroutine; this aborts the blocking socket read immediately.
        val handle = currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) { if (it != null) call.cancel() }
        try {
            call.execute().use { resp ->
                if (item.acceptsRanges && resp.code != 206) {
                    throw FatalDownloadException("Server stopped honoring resume (HTTP ${resp.code})")
                }
                if (!resp.isSuccessful) {
                    val msg = "Server answered HTTP ${resp.code}"
                    if (resp.code in 400..499 && resp.code != 408 && resp.code != 429) {
                        throw FatalDownloadException(msg)
                    }
                    throw IOException(msg)
                }
                val body = resp.body ?: throw IOException("Empty response")
                var remaining = if (part.end >= 0) part.length - already else Long.MAX_VALUE

                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(from)
                    val buffer = ByteArray(64 * 1024)
                    val input = body.byteStream()
                    while (remaining > 0) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (n < 0) break
                        raf.write(buffer, 0, n)
                        counters.addAndGet(part.index, n.toLong())
                        remaining -= n
                    }
                }
                if (part.end >= 0 && remaining > 0) throw IOException("Connection closed early")
            }
        } finally {
            handle.dispose()
        }
    }

    // ---------------------------------------------------------------- HLS streams

    private suspend fun hlsOptions(url: String, item: DownloadItem): List<QualityOption> = coroutineScope {
        val text = fetchText(url, item)

        if (!isMasterPlaylist(text)) {
            val media = parseMediaPlaylist(text, url)
            media.problem?.let { throw FatalDownloadException(it) }
            val detail = "${media.segments.size} parts · ${formatEta(media.durationSec.toLong())}"
            return@coroutineScope listOf(QualityOption("Original quality", detail, url, isHls = true))
        }

        val variants = parseMasterPlaylist(text, url)
            .sortedWith(compareByDescending<HlsVariant> { it.height }.thenByDescending { it.bandwidth })
        if (variants.isEmpty()) throw FatalDownloadException("No downloadable qualities were found in this stream")

        variants.map { v ->
            async {
                // Reading each quality's playlist gives its real duration, so the size estimate is meaningful.
                val seconds = runCatching { parseMediaPlaylist(fetchText(v.url, item), v.url).durationSec }
                    .getOrDefault(0.0)
                val details = mutableListOf<String>()
                if (v.width > 0 && v.height > 0) details += "${v.width}×${v.height}"
                if (v.bandwidth > 0) details += String.format(Locale.US, "%.1f Mbps", v.bandwidth / 1_000_000.0)
                if (seconds > 0 && v.bandwidth > 0) details += "~" + formatBytes((v.bandwidth / 8.0 * seconds).toLong())
                if (v.separateAudio) details += "video only (audio is a separate track)"
                val label = when {
                    v.height > 0 -> qualityLabel(v.height)
                    v.bandwidth > 0 -> "${v.bandwidth / 1000} kbps"
                    else -> "Stream"
                }
                QualityOption(label, details.joinToString(" · "), v.url, isHls = true)
            }
        }.awaitAll()
    }

    private suspend fun runHls(id: String) = coroutineScope {
        val item = repo.get(id) ?: return@coroutineScope
        val playlistUrl = item.hlsUrl ?: return@coroutineScope
        repo.update(id) { it.copy(status = Status.DOWNLOADING, error = null, speedBps = 0) }

        val media = parseMediaPlaylist(fetchText(playlistUrl, item), playlistUrl)
        media.problem?.let { throw FatalDownloadException(it) }
        if (media.segments.isEmpty()) throw FatalDownloadException("This playlist has no video parts")

        val total = media.segments.size
        val dir = File(workDir, id).also { it.mkdirs() }
        val segFiles = List(total) { File(dir, "seg_$it") }
        val initFile = File(dir, "init")

        // Resume: anything already fully saved is skipped.
        val bytes = AtomicLong(0)
        val done = AtomicInteger(0)
        for (f in segFiles) if (f.exists()) {
            bytes.addAndGet(f.length())
            done.incrementAndGet()
        }
        if (initFile.exists()) bytes.addAndGet(initFile.length())

        var name = item.fileName
        if (media.initUrl != null && name.endsWith(".ts")) name = name.removeSuffix(".ts") + ".mp4"
        repo.update(id) {
            it.copy(fileName = name, segmentsTotal = total, segmentsDone = done.get(), bytesDone = bytes.get())
        }

        val keyCache = ConcurrentHashMap<String, ByteArray>()

        val ticker = launch {
            var lastBytes = bytes.get()
            var lastTime = System.nanoTime()
            var lastPersist = lastTime
            var speed = 0L
            while (isActive) {
                delay(500)
                val now = System.nanoTime()
                val b = bytes.get()
                val d = done.get()
                val instant = (b - lastBytes) * 1_000_000_000L / (now - lastTime).coerceAtLeast(1)
                speed = if (speed == 0L) instant else (speed * 0.6 + instant * 0.4).toLong()
                lastBytes = b
                lastTime = now
                val persist = now - lastPersist > 3_000_000_000L
                if (persist) lastPersist = now
                val estimate = if (d > 0) b * total / d else -1L
                repo.update(id, persist) {
                    it.copy(segmentsDone = d, bytesDone = b, totalBytes = estimate, speedBps = speed)
                }
            }
        }

        try {
            media.initUrl?.let { u ->
                if (!initFile.exists()) downloadToFile(u, item, initFile, null, bytes)
            }
            val permits = Semaphore(HLS_PARALLEL_SEGMENTS)
            segFiles.indices
                .filter { !segFiles[it].exists() }
                .map { i ->
                    async {
                        permits.withPermit {
                            val seg = media.segments[i]
                            val cipher = seg.key?.let { cipherFactory(it, seg.seq, item, keyCache) }
                            downloadToFile(seg.url, item, segFiles[i], cipher, bytes)
                            done.incrementAndGet()
                        }
                    }
                }
                .awaitAll()
        } finally {
            ticker.cancel()
            withContext(NonCancellable) {
                repo.update(id) { it.copy(segmentsDone = done.get(), bytesDone = bytes.get(), speedBps = 0) }
            }
        }

        if (segFiles.any { !it.exists() }) throw IOException("Some parts are missing")

        // ---- join the parts into one file and move it to Downloads
        val out = partFile(id)
        FileOutputStream(out).buffered(256 * 1024).use { sink ->
            if (media.initUrl != null) initFile.inputStream().use { it.copyTo(sink) }
            for (f in segFiles) f.inputStream().use { it.copyTo(sink) }
        }
        dir.deleteRecursively()
        val size = out.length()
        val mime = if (name.endsWith(".mp4")) "video/mp4" else "video/mp2t"
        val uri = exportToDownloads(app, out, name, mime)
        repo.update(id) {
            it.copy(
                status = Status.COMPLETED, savedUri = uri.toString(), mimeType = mime, fileName = name,
                totalBytes = size, bytesDone = size, speedBps = 0, error = null,
            )
        }
    }

    /** Downloads one small file (a segment) with retries; decrypts on the fly when [makeCipher] is given. */
    private suspend fun downloadToFile(
        url: String,
        item: DownloadItem,
        dest: File,
        makeCipher: (() -> Cipher)?,
        bytes: AtomicLong,
    ) {
        var attempt = 0
        while (true) {
            val tmp = File(dest.path + ".tmp")
            var written = 0L
            try {
                val call = client.newCall(Request.Builder().url(url).applyHeaders(item).build())
                val handle = currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) { if (it != null) call.cancel() }
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val msg = "Server answered HTTP ${resp.code}"
                            if (resp.code in 400..499 && resp.code != 408 && resp.code != 429) {
                                throw FatalDownloadException(msg)
                            }
                            throw IOException(msg)
                        }
                        val body = resp.body ?: throw IOException("Empty response")
                        var input: InputStream = body.byteStream()
                        if (makeCipher != null) input = CipherInputStream(input, makeCipher())
                        FileOutputStream(tmp).use { out ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                written += n
                                bytes.addAndGet(n.toLong())
                            }
                        }
                    }
                } finally {
                    handle.dispose()
                }
                if (!tmp.renameTo(dest)) throw IOException("Could not save a video part")
                return
            } catch (e: IOException) {
                bytes.addAndGet(-written)
                tmp.delete()
                currentCoroutineContext().ensureActive()
                if (++attempt > MAX_RETRIES) throw e
                delay(1000L * attempt)
            }
        }
    }

    private fun cipherFactory(
        key: HlsKey,
        sequence: Long,
        item: DownloadItem,
        cache: ConcurrentHashMap<String, ByteArray>,
    ): () -> Cipher {
        val keyBytes = cache.getOrPut(key.uri) { fetchBytes(key.uri, item) }
        if (keyBytes.size != 16) throw FatalDownloadException("This stream uses an unsupported encryption key.")
        val iv = key.iv ?: ByteArray(16).also { array ->
            var s = sequence
            for (i in 15 downTo 8) {
                array[i] = (s and 0xff).toByte()
                s = s shr 8
            }
        }
        return {
            Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
            }
        }
    }

    private fun fetchText(url: String, item: DownloadItem): String {
        val request = Request.Builder().url(url).applyHeaders(item).build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw FatalDownloadException("Server answered HTTP ${resp.code}")
            return resp.body?.string() ?: ""
        }
    }

    private fun fetchBytes(url: String, item: DownloadItem): ByteArray {
        val request = Request.Builder().url(url).applyHeaders(item).build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw FatalDownloadException("Couldn't get the decryption key (HTTP ${resp.code})")
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun Request.Builder.applyHeaders(item: DownloadItem): Request.Builder = apply {
        header("User-Agent", item.userAgent ?: DEFAULT_UA)
        header("Accept-Encoding", "identity") // gzip would break byte-range math
        item.referer?.let { header("Referer", it) }
        item.cookies?.let { header("Cookie", it) }
    }
}
