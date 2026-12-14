package com.fetchy.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * A see-through activity that shows the "Choose quality" popup over whatever app you're in.
 * Reached two ways: Share -> Fetchy from any app, or the floating download button.
 */
class GrabLinkActivity : ComponentActivity() {

    private var candidate by mutableStateOf<MediaCandidate?>(null)
    private var triedClipboard = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT))?.let {
            candidate = MediaCandidate(it, guessFileName(it), null)
        }

        setContent {
            FetchyTheme {
                candidate?.let { c ->
                    QualityDialog(
                        candidate = c,
                        engine = fetchy.engine,
                        userAgent = DEFAULT_UA,
                        cookies = null,
                        onPick = { option ->
                            startPickedDownload(fetchy, c, option, DEFAULT_UA, null)
                            Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
                            finish()
                        },
                        onDismiss = { finish() },
                        onOpenInBrowser = { url ->
                            startActivity(
                                Intent(this, MainActivity::class.java).putExtra("open_in_browser", url)
                            )
                            finish()
                        },
                    )
                }
            }
        }
    }

    // Android only lets an app read the clipboard while it has focus, so this happens here, not in the service.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || candidate != null || triedClipboard) return
        triedClipboard = true

        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copied = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        val url = extractUrl(copied)
        if (url != null) {
            candidate = MediaCandidate(url, guessFileName(url), null)
        } else {
            Toast.makeText(
                this,
                "No video link found. In the app tap Share → Fetchy, or copy the link and tap this button again.",
                Toast.LENGTH_LONG,
            ).show()
            finish()
        }
    }
}
