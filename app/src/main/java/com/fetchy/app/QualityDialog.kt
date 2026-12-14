package com.fetchy.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

/** Starts the download for whichever quality row was tapped. */
fun startPickedDownload(
    app: FetchyApplication,
    candidate: MediaCandidate,
    option: QualityOption,
    userAgent: String?,
    cookies: String?,
) {
    when {
        option.ytArgs != null -> app.engine.enqueueYtdl(
            option.url, option.title ?: candidate.name, option.ytArgs, candidate.referer, userAgent, cookies,
        )
        option.isHls -> {
            val base = candidate.title ?: candidate.name.substringBeforeLast('.')
            app.engine.enqueueHls(option.url, "$base ${option.label}", candidate.referer, userAgent, cookies)
        }
        else -> app.engine.enqueue(option.url, candidate.name, candidate.referer, userAgent, cookies)
    }
}

/** Looks at the link, then lists every quality it offers (like IDM's "Download File Info" list). */
@Composable
fun QualityDialog(
    candidate: MediaCandidate,
    engine: DownloadEngine,
    userAgent: String?,
    cookies: String?,
    onPick: (QualityOption) -> Unit,
    onDismiss: () -> Unit,
    onOpenInBrowser: ((String) -> Unit)? = null,
) {
    var options by remember(candidate) { mutableStateOf<List<QualityOption>?>(null) }
    var error by remember(candidate) { mutableStateOf<String?>(null) }

    LaunchedEffect(candidate) {
        try {
            options = engine.probeQualities(candidate.url, candidate.referer, userAgent, cookies)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Couldn't read this link"
        }
    }

    val loaded = options
    val failure = error

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose quality") },
        text = {
            when {
                failure != null -> Text(failure, color = MaterialTheme.colorScheme.error)
                loaded == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Spacer(Modifier.width(16.dp))
                    Text("Checking available qualities…")
                }
                else -> LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(loaded) { option ->
                        ListItem(
                            modifier = Modifier.clickable { onPick(option) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(option.label) },
                            supportingContent = { Text(option.detail) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            // Random websites often hide their video from yt-dlp; the in-app browser can catch it as it loads.
            if (failure != null && onOpenInBrowser != null && candidate.url.startsWith("http")) {
                TextButton(onClick = { onOpenInBrowser(candidate.url) }) { Text("Find video in browser") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
