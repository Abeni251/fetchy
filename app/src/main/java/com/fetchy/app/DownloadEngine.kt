package com.fetchy.app

import android.content.Context
import kotlinx.coroutines.CancellationException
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
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLongArray

/** An error retrying won't fix (404, server dropped Range support, etc.). */
class FatalDownloadException(message: String) : Exception(message)

/**
 * IDM-style engine: probes the server, splits the file into byte ranges, downloads the ranges in
 * parallel into one pre-allocated file, retries on network errors and can resume after pause/restart.
 */
class DownloadEngine(private val app: Context, private val repo: DownloadRepository) {

    private companion object {
        const val MAX_CONNECTIONS = 8
        const val MIN_PART_BYTES = 2L * 1024 * 1024
        const val MAX_RETRIES = 5
        const val MAX_SIMULTANEOUS_DOWNLOADS = 3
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
        repo.remove(id)
    }

    // ---------------------------------------------------------------- core

    private suspend fun run(id: String) = coroutineScope {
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
        val handle = currentCoroutineContext().job.invokeOnCompletion { if (it != null) call.cancel() }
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

    private fun Request.Builder.applyHeaders(item: DownloadItem): Request.Builder = apply {
        header("User-Agent", item.userAgent ?: DEFAULT_UA)
        header("Accept-Encoding", "identity") // gzip would break byte-range math
        item.referer?.let { header("Referer", it) }
        item.cookies?.let { header("Cookie", it) }
    }
}
