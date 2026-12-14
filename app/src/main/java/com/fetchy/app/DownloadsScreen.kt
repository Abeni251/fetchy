package com.fetchy.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun DownloadsScreen(
    items: List<DownloadItem>,
    prefillUrl: String?,
    onPrefillConsumed: () -> Unit,
    onAdd: (String) -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onDelete: (String) -> Unit,
    onOpen: (DownloadItem) -> Unit,
) {
    var showDialog by remember { mutableStateOf(false) }
    var urlText by remember { mutableStateOf("") }

    LaunchedEffect(prefillUrl) {
        if (prefillUrl != null) {
            urlText = prefillUrl
            showDialog = true
            onPrefillConsumed()
        }
    }

    Box(Modifier.fillMaxSize()) {
        if (items.isEmpty()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("No downloads yet", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Tap + to paste a direct link, share a link to Fetchy from another app, " +
                        "or use the Browser tab to find videos on a page.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(items, key = { it.id }) { item ->
                    DownloadCard(item, onPause, onResume, onDelete, onOpen)
                }
            }
        }

        FloatingActionButton(
            onClick = { showDialog = true },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
        ) { Icon(Icons.Default.Add, contentDescription = "Add download") }
    }

    if (showDialog) {
        val valid = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).matches(urlText.trim())
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text("Add download") },
            text = {
                OutlinedTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    label = { Text("Direct file URL") },
                    placeholder = { Text("https://example.com/video.mp4") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = valid,
                    onClick = {
                        onAdd(urlText.trim())
                        urlText = ""
                        showDialog = false
                    },
                ) { Text("Download") }
            },
            dismissButton = { TextButton(onClick = { showDialog = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun DownloadCard(
    item: DownloadItem,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onDelete: (String) -> Unit,
    onOpen: (DownloadItem) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(
                item.fileName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))

            when {
                item.status == Status.COMPLETED -> Unit
                item.totalBytes > 0 || item.ytdlp -> LinearProgressIndicator(
                    progress = { item.progress },
                    modifier = Modifier.fillMaxWidth(),
                )
                item.status == Status.DOWNLOADING || item.status == Status.QUEUED ->
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            Spacer(Modifier.height(6.dp))
            Text(
                statusLine(item),
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status == Status.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                when (item.status) {
                    Status.DOWNLOADING, Status.QUEUED -> IconButton(onClick = { onPause(item.id) }) {
                        Icon(Icons.Default.Pause, contentDescription = "Pause")
                    }
                    Status.PAUSED, Status.FAILED -> IconButton(onClick = { onResume(item.id) }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Resume")
                    }
                    Status.COMPLETED -> IconButton(onClick = { onOpen(item) }) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open")
                    }
                }
                IconButton(onClick = { onDelete(item.id) }) {
                    Icon(Icons.Default.Delete, contentDescription = "Remove from list")
                }
            }
        }
    }
}

private fun statusLine(i: DownloadItem): String = when (i.status) {
    Status.QUEUED -> "Queued"
    Status.DOWNLOADING -> when {
        i.ytdlp -> if (i.percent >= 100f) "Merging & saving…" else buildString {
            append("${i.percent.toInt()}%")
            if (i.totalBytes > 0) append(" of ${formatBytes(i.totalBytes)}")
            if (i.speedBps > 0) append(" · ${formatBytes(i.speedBps)}/s")
            if (i.etaSec > 0) append(" · ${formatEta(i.etaSec)} left")
        }
        i.hlsUrl != null && i.segmentsTotal > 0 && i.segmentsDone >= i.segmentsTotal -> "Joining parts & saving…"
        i.hlsUrl == null && i.totalBytes > 0 && i.downloadedBytes >= i.totalBytes -> "Saving to Downloads…"
        else -> buildString {
            if (i.hlsUrl != null && i.segmentsTotal > 0) {
                append("Part ${i.segmentsDone}/${i.segmentsTotal} · ${formatBytes(i.downloadedBytes)}")
            } else {
                append("${formatBytes(i.downloadedBytes)} / ${formatBytes(i.totalBytes)}")
            }
            if (i.speedBps > 0) {
                append(" · ${formatBytes(i.speedBps)}/s")
                if (i.totalBytes > i.downloadedBytes) {
                    append(" · ${formatEta((i.totalBytes - i.downloadedBytes) / i.speedBps)} left")
                }
            }
        }
    }
    Status.PAUSED ->
        if (i.ytdlp) "Paused · ${i.percent.toInt()}%"
        else "Paused · ${formatBytes(i.downloadedBytes)} / ${formatBytes(i.totalBytes)}"
    Status.COMPLETED -> "Completed · ${formatBytes(i.totalBytes)} · saved in Downloads/Fetchy"
    Status.FAILED -> "Failed: ${i.error ?: "unknown error"}"
}
