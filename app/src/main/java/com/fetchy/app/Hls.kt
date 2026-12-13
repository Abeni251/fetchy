package com.fetchy.app

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A selectable quality inside an HLS "master" playlist. */
class HlsVariant(
    val url: String,
    val bandwidth: Long,
    val width: Int,
    val height: Int,
    val separateAudio: Boolean,
)

class HlsKey(val uri: String, val iv: ByteArray?)

class HlsSegment(val url: String, val key: HlsKey?, val seq: Long)

/** A parsed media playlist. [problem] is set when the stream can't be downloaded (live, DRM, ...). */
class HlsMedia(
    val segments: List<HlsSegment>,
    val initUrl: String?,
    val durationSec: Double,
    val problem: String?,
)

private const val DRM_MESSAGE = "This stream uses DRM protection and can't be downloaded."

private val ATTR = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")

private fun attrs(line: String): Map<String, String> =
    ATTR.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim().trim('"') }

fun resolveUrl(base: String, ref: String): String =
    base.toHttpUrlOrNull()?.resolve(ref)?.toString() ?: ref

fun isMasterPlaylist(text: String): Boolean = text.contains("#EXT-X-STREAM-INF")

fun hexToBytes(hex: String): ByteArray {
    val h = hex.trim().removePrefix("0x").removePrefix("0X").padStart(32, '0')
    return ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

fun qualityLabel(height: Int): String = when {
    height >= 2160 -> "4K · ${height}p"
    height >= 1440 -> "2K · ${height}p"
    else -> "${height}p"
}

fun parseMasterPlaylist(text: String, baseUrl: String): List<HlsVariant> {
    val lines = text.lines().map { it.trim() }
    val audioGroupsWithOwnFile = lines
        .filter { it.startsWith("#EXT-X-MEDIA:") }
        .map { attrs(it) }
        .filter { it["TYPE"] == "AUDIO" && !it["URI"].isNullOrEmpty() }
        .mapNotNull { it["GROUP-ID"] }
        .toSet()

    val out = mutableListOf<HlsVariant>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        if (line.startsWith("#EXT-X-STREAM-INF:")) {
            val a = attrs(line)
            var j = i + 1
            while (j < lines.size && (lines[j].isEmpty() || lines[j].startsWith("#"))) j++
            if (j < lines.size) {
                val size = a["RESOLUTION"]?.split('x')
                val width = size?.getOrNull(0)?.toIntOrNull() ?: 0
                val height = size?.getOrNull(1)?.toIntOrNull() ?: 0
                val bandwidth = a["BANDWIDTH"]?.toLongOrNull() ?: a["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: 0L
                val separate = a["AUDIO"]?.let { it in audioGroupsWithOwnFile } ?: false
                out += HlsVariant(resolveUrl(baseUrl, lines[j]), bandwidth, width, height, separate)
                i = j
            }
        }
        i++
    }
    return out
}

fun parseMediaPlaylist(text: String, baseUrl: String): HlsMedia {
    var mediaSequence = 0L
    var key: HlsKey? = null
    var initUrl: String? = null
    var pendingDuration = 0.0
    var totalDuration = 0.0
    var ended = false
    var problem: String? = null
    val segments = mutableListOf<HlsSegment>()

    for (raw in text.lines()) {
        val line = raw.trim()
        when {
            line.isEmpty() -> Unit
            line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
            line.startsWith("#EXT-X-KEY:") -> {
                val a = attrs(line)
                val method = a["METHOD"]
                if (method == null || method == "NONE") {
                    key = null
                } else if (method == "AES-128") {
                    val format = a["KEYFORMAT"]
                    if (format != null && format != "identity") {
                        problem = DRM_MESSAGE
                    } else {
                        key = HlsKey(resolveUrl(baseUrl, a["URI"] ?: ""), a["IV"]?.let { hexToBytes(it) })
                    }
                } else {
                    problem = DRM_MESSAGE
                }
            }
            line.startsWith("#EXT-X-MAP:") -> initUrl = attrs(line)["URI"]?.let { resolveUrl(baseUrl, it) }
            line.startsWith("#EXT-X-BYTERANGE") -> problem = "Byte-range streams aren't supported yet."
            line.startsWith("#EXTINF:") ->
                pendingDuration = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
            line.startsWith("#EXT-X-ENDLIST") -> ended = true
            line.startsWith("#") -> Unit
            else -> {
                segments += HlsSegment(resolveUrl(baseUrl, line), key, mediaSequence + segments.size)
                totalDuration += pendingDuration
                pendingDuration = 0.0
            }
        }
    }
    if (problem == null && !ended) problem = "Live streams can't be downloaded."
    return HlsMedia(segments, initUrl, totalDuration, problem)
}
