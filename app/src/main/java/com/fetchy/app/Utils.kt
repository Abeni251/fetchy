package com.fetchy.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.util.Locale

const val DEFAULT_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/124.0.0.0 Mobile Safari/537.36"

private val MEDIA_EXTENSIONS = setOf(
    "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "3gp", "wmv", "mpg", "mpeg",
    "mp3", "m4a", "aac", "ogg", "opus", "wav", "flac", "m3u8",
)

/** First http(s) link inside shared/copied text (which often has a caption around it). */
fun extractUrl(text: String?): String? {
    if (text.isNullOrBlank()) return null
    return Regex("https?://\\S+").find(text)?.value?.trimEnd('.', ',', ')', ']', '"', '\'', '>')
}

fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "?"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var i = 0
    while (value >= 1024 && i < units.lastIndex) {
        value /= 1024
        i++
    }
    return if (i == 0) "$bytes B" else String.format(Locale.US, "%.1f %s", value, units[i])
}

fun formatEta(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
}

fun sanitizeFileName(name: String): String {
    val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().trim('.')
    return cleaned.take(150).ifBlank { "download" }
}

fun guessFileName(url: String): String {
    val segment = runCatching { Uri.parse(url).lastPathSegment }.getOrNull()
    return sanitizeFileName(segment?.takeIf { it.isNotBlank() } ?: "download_${System.currentTimeMillis()}")
}

fun fileNameFromContentDisposition(header: String?): String? {
    if (header.isNullOrBlank()) return null
    Regex("filename\\*\\s*=\\s*[^']*''([^;]+)", RegexOption.IGNORE_CASE).find(header)?.let {
        val raw = it.groupValues[1].trim()
        return sanitizeFileName(runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw))
    }
    Regex("filename\\s*=\\s*\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(header)?.let {
        return sanitizeFileName(it.groupValues[1].trim())
    }
    return null
}

/** True when the URL path ends in a common audio/video extension. */
fun looksLikeMedia(url: String): Boolean {
    if (!url.startsWith("http", ignoreCase = true)) return false
    val path = url.substringBefore('#').substringBefore('?').lowercase(Locale.ROOT)
    return path.substringAfterLast('.', "") in MEDIA_EXTENSIONS
}

fun guessMime(fileName: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

fun extensionFor(mime: String?): String? =
    mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }

/** Copies a finished file into the public Downloads/Fetchy folder via MediaStore (no storage permission needed). */
fun exportToDownloads(context: Context, source: File, displayName: String, mime: String): Uri {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, displayName)
        put(MediaStore.Downloads.MIME_TYPE, mime)
        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Fetchy")
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: throw IOException("Could not create a file in Downloads")
    try {
        val out = resolver.openOutputStream(uri) ?: throw IOException("Could not open output file")
        out.use { sink -> source.inputStream().use { it.copyTo(sink, 256 * 1024) } }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    } catch (e: Exception) {
        resolver.delete(uri, null, null)
        throw e
    }
    source.delete()
    return uri
}
