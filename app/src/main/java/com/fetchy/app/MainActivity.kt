package com.fetchy.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    private var incomingUrl by mutableStateOf<String?>(null)

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        handleIntent(intent)

        setContent {
            FetchyTheme {
                Surface {
                    FetchyRoot(
                        incomingUrl = incomingUrl,
                        onIncomingHandled = { incomingUrl = null },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
        incomingUrl = text?.let { Regex("https?://\\S+").find(it)?.value }
    }
}

@Composable
fun FetchyTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
fun FetchyRoot(incomingUrl: String?, onIncomingHandled: () -> Unit) {
    val context = LocalContext.current
    val app = context.fetchy
    val items by app.repo.items.collectAsStateWithLifecycle()
    val browser = remember { BrowserController(context) }
    var tab by rememberSaveable { mutableStateOf(0) }

    LaunchedEffect(incomingUrl) { if (incomingUrl != null) tab = 0 }

    val startFromBrowser: (MediaCandidate) -> Unit = { candidate ->
        app.engine.enqueue(
            url = candidate.url,
            fileName = candidate.name,
            referer = candidate.referer,
            userAgent = browser.webView.settings.userAgentString,
            cookies = CookieManager.getInstance().getCookie(candidate.url),
        )
        Toast.makeText(context, "Download started", Toast.LENGTH_SHORT).show()
    }
    SideEffect { browser.onDirectDownload = startFromBrowser }

    // Every normal download goes through the quality picker first.
    var pending by remember { mutableStateOf<MediaCandidate?>(null) }
    pending?.let { candidate ->
        val userAgent = browser.webView.settings.userAgentString
        val cookie = CookieManager.getInstance().getCookie(candidate.url)
        QualityDialog(
            candidate = candidate,
            engine = app.engine,
            userAgent = userAgent,
            cookies = cookie,
            onPick = { option ->
                if (option.ytArgs != null) {
                    app.engine.enqueueYtdl(
                        option.url, option.title ?: candidate.name, option.ytArgs,
                        candidate.referer, userAgent, cookie,
                    )
                } else if (option.isHls) {
                    val base = candidate.title ?: candidate.name.substringBeforeLast('.')
                    app.engine.enqueueHls(option.url, "$base ${option.label}", candidate.referer, userAgent, cookie)
                } else {
                    app.engine.enqueue(option.url, candidate.name, candidate.referer, userAgent, cookie)
                }
                pending = null
                Toast.makeText(context, "Download started", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { pending = null },
        )
    }

    // In the browser tab, Back walks page history first, then returns to Downloads.
    BackHandler(enabled = tab == 1) {
        if (browser.webView.canGoBack()) browser.webView.goBack() else tab = 0
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Default.Download, contentDescription = null) },
                    label = { Text("Downloads") },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Default.Language, contentDescription = null) },
                    label = { Text("Browser") },
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            if (tab == 0) {
                DownloadsScreen(
                    items = items,
                    prefillUrl = incomingUrl,
                    onPrefillConsumed = onIncomingHandled,
                    onAdd = { url -> pending = MediaCandidate(url, guessFileName(url), null) },
                    onPause = app.engine::pause,
                    onResume = app.engine::start,
                    onDelete = app.engine::delete,
                    onOpen = { openFile(context, it) },
                )
            } else {
                BrowserScreen(controller = browser, onDownload = { pending = it })
            }
        }
    }
}

private fun openFile(context: Context, item: DownloadItem) {
    val uri = item.savedUri?.let(Uri::parse) ?: return
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, item.mimeType ?: guessMime(item.fileName))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app can open this file", Toast.LENGTH_SHORT).show()
    }
}
