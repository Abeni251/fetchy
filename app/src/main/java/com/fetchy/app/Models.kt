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
) {
    val downloadedBytes: Long get() = parts.sumOf { it.downloaded }
    val progress: Float
        get() = if (totalBytes > 0) (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
}
