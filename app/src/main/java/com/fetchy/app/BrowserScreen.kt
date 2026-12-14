package com.fetchy.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONArray
import org.json.JSONTokener

data class MediaCandidate(
    val url: String,
    val name: String,
    val referer: String?,
    val title: String? = null,
)

private const val SCAN_JS = """
(function () {
  var found = [];
  document.querySelectorAll('video, video source, audio, audio source').forEach(function (e) {
    var s = e.currentSrc || e.src;
    if (s && s.indexOf('blob:') !== 0) found.push(s);
  });
  return JSON.stringify(found);
})();
"""

/**
 * Owns the WebView so it survives tab switches. Finds downloadable media two ways:
 *  1. watches every network request the page makes for media-looking URLs
 *  2. scans <video>/<audio> elements in the DOM after the page loads (and on demand)
 */
class BrowserController(context: Context) {

    val webView = WebView(context)
    val media = mutableStateListOf<MediaCandidate>()

    var pageUrl by mutableStateOf("")
        private set
    var loadProgress by mutableIntStateOf(0)
        private set

    /** Set by the host; called when the page itself triggers a file download (attachment links). */
    var onDirectDownload: ((MediaCandidate) -> Unit)? = null

    @Volatile
    private var currentPage = ""
    private val main = Handler(Looper.getMainLooper())

    init {
        configure()
        load("https://duckduckgo.com")
    }

    fun load(input: String) {
        val text = input.trim()
        if (text.isEmpty()) return
        val target = when {
            text.startsWith("http://", true) || text.startsWith("https://", true) -> text
            !text.contains(' ') && text.contains('.') -> "https://$text"
            else -> "https://duckduckgo.com/?q=" + Uri.encode(text)
        }
        webView.loadUrl(target)
    }

    fun rescan() {
        webView.evaluateJavascript(SCAN_JS) { raw ->
            if (raw == null || raw == "null") return@evaluateJavascript
            runCatching {
                val decoded = JSONTokener(raw).nextValue() as? String ?: return@runCatching
                val urls = JSONArray(decoded)
                for (i in 0 until urls.length()) addMedia(urls.getString(i), currentPage)
            }
        }
    }

    private fun addMedia(url: String, referer: String?, name: String? = null) {
        if (!url.startsWith("http", ignoreCase = true)) return
        if (media.size >= 50 || media.any { it.url == url }) return
        media.add(
            MediaCandidate(
                url = url,
                name = name ?: guessFileName(url),
                referer = referer?.takeIf { it.isNotBlank() },
                title = webView.title?.takeIf { it.isNotBlank() },
            )
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure() {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                loadProgress = newProgress
            }
        }

        webView.webViewClient = object : WebViewClient() {
            // Runs on a background thread for every sub-resource the page requests.
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (request.method == "GET" && looksLikeMedia(url)) {
                    val referer = currentPage
                    main.post { addMedia(url, referer) }
                }
                return null
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                currentPage = url
                pageUrl = url
                media.clear()
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageUrl = url
                rescan()
            }
        }

        webView.setDownloadListener { url, _, contentDisposition, _, _ ->
            if (url.startsWith("http", ignoreCase = true)) {
                val name = fileNameFromContentDisposition(contentDisposition) ?: guessFileName(url)
                onDirectDownload?.invoke(MediaCandidate(url, name, currentPage))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(controller: BrowserController, onDownload: (MediaCandidate) -> Unit) {
    var showSheet by remember { mutableStateOf(false) }
    var address by remember(controller.pageUrl) { mutableStateOf(controller.pageUrl) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                singleLine = true,
                modifier = Modifier.weight(1f),
                placeholder = { Text("Search or enter address") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { controller.load(address) }),
            )
            IconButton(onClick = {
                val page = controller.pageUrl
                if (page.startsWith("http")) {
                    onDownload(MediaCandidate(page, guessFileName(page), page, controller.webView.title))
                }
            }) {
                Icon(Icons.Default.Download, contentDescription = "Download video from this page")
            }
            IconButton(onClick = { controller.rescan() }) {
                Icon(Icons.Default.Refresh, contentDescription = "Scan page for media")
            }
        }

        if (controller.loadProgress in 1..99) {
            LinearProgressIndicator(progress = { controller.loadProgress / 100f }, modifier = Modifier.fillMaxWidth())
        }

        Box(Modifier.weight(1f)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = {
                    (controller.webView.parent as? ViewGroup)?.removeView(controller.webView)
                    controller.webView
                },
            )
            if (controller.media.isNotEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = { showSheet = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp),
                    icon = { Icon(Icons.Default.Download, contentDescription = null) },
                    text = { Text("${controller.media.size} found") },
                )
            }
        }
    }

    if (showSheet) {
        ModalBottomSheet(onDismissRequest = { showSheet = false }) {
            LazyColumn {
                items(controller.media.toList()) { candidate ->
                    ListItem(
                        headlineContent = {
                            val isStream = candidate.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                            Text(
                                if (isStream) "Video stream · ${candidate.title ?: candidate.name}" else candidate.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        supportingContent = { Text(candidate.url, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingContent = {
                            IconButton(onClick = {
                                onDownload(candidate)
                                showSheet = false
                            }) { Icon(Icons.Default.Download, contentDescription = "Download") }
                        },
                    )
                }
            }
        }
    }
}
