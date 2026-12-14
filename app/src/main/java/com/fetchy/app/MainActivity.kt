package com.fetchy.app

import android.Manifest
import android.content.ComponentName
import android.provider.Settings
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    private var incomingUrl by mutableStateOf<String?>(null)
    private var browserUrl by mutableStateOf<String?>(null)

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
                        browserUrl = browserUrl,
                        onBrowserUrlHandled = { browserUrl = null },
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
        intent?.getStringExtra("open_in_browser")?.let {
            browserUrl = it
            incomingUrl = null
            return
        }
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
fun FetchyRoot(
    incomingUrl: String?,
    onIncomingHandled: () -> Unit,
    browserUrl: String? = null,
    onBrowserUrlHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    val app = context.fetchy
    val items by app.repo.items.collectAsStateWithLifecycle()
    val browser = remember { BrowserController(context) }
    var tab by rememberSaveable { mutableStateOf(0) }

    LaunchedEffect(incomingUrl) { if (incomingUrl != null) tab = 0 }
    LaunchedEffect(browserUrl) {
        if (browserUrl != null) {
            tab = 1
            browser.load(browserUrl)
            onBrowserUrlHandled()
        }
    }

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
                startPickedDownload(app, candidate, option, userAgent, cookie)
                pending = null
                Toast.makeText(context, "Download started", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { pending = null },
            onOpenInBrowser = { url ->
                pending = null
                tab = 1
                browser.load(url)
            },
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
                Column {
                    FloatingButtonCard()
                    Box(Modifier.weight(1f)) {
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
                    }
                }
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

private fun isFloatingButtonEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ) ?: return false
    val me = ComponentName(context, FetchyAccessibilityService::class.java)
    return enabled.split(':').any {
        it.equals(me.flattenToString(), ignoreCase = true) || it.equals(me.flattenToShortString(), ignoreCase = true)
    }
}

/** Shown until the floating download button is switched on in Android's Accessibility settings. */
@Composable
fun FloatingButtonCard() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(isFloatingButtonEnabled(context)) }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) enabled = isFloatingButtonEnabled(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    if (enabled) {
        val prefs = remember { context.getSharedPreferences("fetchy", Context.MODE_PRIVATE) }
        var everywhere by remember { mutableStateOf(prefs.getBoolean("bubble_all_apps", true)) }
        Card(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Download button in all apps", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (everywhere) "Shown over every app. Press and hold it to hide it until you switch apps."
                        else "Shown only over video apps and browsers.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = everywhere, onCheckedChange = {
                    everywhere = it
                    prefs.edit().putBoolean("bubble_all_apps", it).apply()
                })
            }
        }
        return
    }

    Card(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("Floating download button", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "Get a download button over YouTube, Facebook, Instagram, TikTok, X and your browser. " +
                    "In Accessibility settings, open Installed apps (or Downloaded apps) \u2192 Fetchy and switch it on.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "If the switch is greyed out: open App info \u2192 \u22EE menu \u2192 Allow restricted settings, then try again.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row {
                Button(onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }) { Text("Turn on") }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }) { Text("App info") }
            }
        }
    }
}
