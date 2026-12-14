package com.fetchy.app

import kotlinx.serialization.Serializable

enum class Status { QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED }

/** One byte-range segment of a file. [end] is inclusive; -1 means "unknown length". */
@Serializable
data class Part(
    val index: Int,
    val start: Long,
    val end: Long,
    val downloaded: Long = 0L,
) {
    val length: Long get() = if (end < 0) -1L else end - start + 1
    val isDone: Boolean get() = end >= 0 && downloaded >= length
}

@Serializable
data class DownloadItem(
    val id: String,
    val url: String,
    val fileName: String,
    val referer: String? = null,
    val userAgent: String? = null,
    val cookies: String? = null,
    val totalBytes: Long = -1L,
    val acceptsRanges: Boolean = false,
    val parts: List<Part> = emptyList(),
    val status: Status = Status.QUEUED,
    val error: String? = null,
    val speedBps: Long = 0L,
    val savedUri: String? = null,
    val mimeType: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    // HLS (streaming playlist) downloads: set when the item is a stream rather than a single file.
    val hlsUrl: String? = null,
    val segmentsTotal: Int = 0,
    val segmentsDone: Int = 0,
    val bytesDone: Long = 0L,
    // yt-dlp downloads (page links from YouTube, Facebook, TikTok, ...).
    val ytdlp: Boolean = false,
    val ytArgs: List<String> = emptyList(),
    val percent: Float = 0f,
    val etaSec: Long = -1L,
) {
    val downloadedBytes: Long
        get() = when {
            ytdlp -> if (totalBytes > 0) (totalBytes * percent / 100f).toLong() else 0L
            hlsUrl != null -> bytesDone
            else -> parts.sumOf { it.downloaded }
        }

    val progress: Float
        get() = when {
            ytdlp -> (percent / 100f).coerceIn(0f, 1f)
            hlsUrl != null ->
                if (segmentsTotal > 0) (segmentsDone.toFloat() / segmentsTotal).coerceIn(0f, 1f) else 0f
            totalBytes > 0 -> (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
            else -> 0f
        }
}

/** One row in the "Choose quality" list. */
data class QualityOption(
    val label: String,
    val detail: String,
    val url: String,
    val isHls: Boolean,
    val ytArgs: List<String>? = null,
    val title: String? = null,
)
