package com.fetchy.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import kotlin.math.hypot

/**
 * Shows a draggable download button on top of video apps and browsers.
 *
 * Privacy: the service only listens for "window changed" events (which app is open). It reads the screen
 * only at the moment you tap the button, and only to look for a video link.
 */
class FetchyAccessibilityService : AccessibilityService() {

    private companion object {
        val VIDEO_APPS = setOf(
            "com.google.android.youtube", "com.facebook.katana", "com.facebook.lite",
            "com.instagram.android", "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
            "com.twitter.android", "com.reddit.frontpage", "com.vimeo.android.videoapp",
            "org.telegram.messenger", "com.snapchat.android", "com.dailymotion.dailymotion",
            "tv.twitch.android.app", "com.pinterest", "com.linkedin.android",
        )
        val BROWSERS = setOf(
            "com.android.chrome", "com.sec.android.app.sbrowser", "org.mozilla.firefox",
            "com.brave.browser", "com.microsoft.emmx", "com.opera.browser", "com.opera.mini.native",
            "com.kiwibrowser.browser", "com.duckduckgo.mobile.android", "com.vivaldi.browser",
        )
        val OVERLAY_PACKAGES = setOf(
            "com.samsung.android.app.cocktailbarservice", "com.samsung.android.dynamicspot",
            "com.samsung.android.app.taskedge", "com.samsung.android.app.routines",
            "com.samsung.android.rubin.app", "com.google.android.googlequicksearchbox",
        )
        // Screens where a download button makes no sense.
        val NEVER_SHOW = setOf(
            "com.android.settings", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.google.android.packageinstaller",
            "com.android.packageinstaller",
        )
        val URL_LIKE = Regex("""^(https?://)?([\w-]+\.)+[a-z]{2,}/\S{3,}$""", RegexOption.IGNORE_CASE)
    }

    private val main = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var bubble: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var currentPkg: String? = null
    private var hiddenForThisApp = false

    private val prefs get() = getSharedPreferences("fetchy", Context.MODE_PRIVATE)

    override fun onServiceConnected() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return

        // The button's own window fires events too. Treating those as "app changed" made it hide and
        // reappear in a loop (blinking). Only real Fetchy screens count as leaving the video app.
        if (pkg == packageName) {
            if (event.className?.toString()?.startsWith("$packageName.") == true) {
                currentPkg = pkg
                hideBubble()
            }
            return
        }

        // Notification shade, keyboards, Samsung edge panels and system pop-ups don't change which app you're in.
        if (pkg == "com.android.systemui" || pkg == "android" || pkg in OVERLAY_PACKAGES || pkg in keyboardPackages()) return

        if (pkg != currentPkg) {
            currentPkg = pkg
            hiddenForThisApp = false
        }
        val everywhere = prefs.getBoolean("bubble_all_apps", true)
        val eligible = pkg != packageName && pkg !in NEVER_SHOW && pkg !in homePackages() &&
            (everywhere || pkg in VIDEO_APPS || pkg in BROWSERS)
        if (eligible && !hiddenForThisApp) showBubble() else hideBubble()
    }

    /** The home screen / launcher app(s): no video there, so no button. */
    private fun homePackages(): Set<String> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager.queryIntentActivities(home, 0).map { it.activityInfo.packageName }.toSet()
    }

    override fun onInterrupt() = hideBubble()

    override fun onUnbind(intent: Intent?): Boolean {
        hideBubble()
        return super.onUnbind(intent)
    }

    private fun keyboardPackages(): Set<String> {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        return imm.enabledInputMethodList.map { it.packageName }.toSet()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- bubble

    private fun showBubble() {
        if (bubble != null) return
        val wm = windowManager ?: return
        val size = dp(52)
        val metrics = resources.displayMetrics

        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("bubble_x", metrics.widthPixels - size - dp(8))
            y = prefs.getInt("bubble_y", (metrics.heightPixels * 0.4f).toInt())
        }

        val view = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1E88E5"))
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(6).toFloat()
            contentDescription = "Download video"
            addView(
                ImageView(context).apply { setImageResource(R.drawable.ic_bubble_download) },
                FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER),
            )
        }
        attachTouchHandling(view, lp)

        try {
            wm.addView(view, lp)
            bubble = view
            params = lp
        } catch (e: Exception) {
            // Overlay not allowed right now; try again on the next window change.
        }
    }

    private fun hideBubble() {
        val view = bubble ?: return
        runCatching { windowManager?.removeView(view) }
        bubble = null
        params = null
    }

    /** Drag to move, tap to download, press and hold to hide the button until you switch apps. */
    private fun attachTouchHandling(view: View, lp: WindowManager.LayoutParams) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressed = false

        val longPress = Runnable {
            longPressed = true
            hiddenForThisApp = true
            hideBubble()
            Toast.makeText(this, "Download button hidden until you switch apps", Toast.LENGTH_SHORT).show()
        }

        view.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    longPressed = false
                    main.postDelayed(longPress, 700)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!moved && hypot(dx, dy) > slop) {
                        moved = true
                        main.removeCallbacks(longPress)
                    }
                    if (moved) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        runCatching { windowManager?.updateViewLayout(v, lp) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (moved) {
                        prefs.edit().putInt("bubble_x", lp.x).putInt("bubble_y", lp.y).apply()
                    } else if (!longPressed) {
                        onBubbleTapped()
                    }
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longPress)
            }
            true
        }
    }

    // ---------------------------------------------------------------- tap

    private fun onBubbleTapped() {
        val link = findLinkOnScreen()
        val intent = Intent(this, GrabLinkActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        if (link != null) intent.putExtra(Intent.EXTRA_TEXT, link)
        startActivity(intent)
    }

    /**
     * Looks through the visible screen for a full video link (browser address bars show one while
     * editing; some apps show links in posts). Most video apps hide their links, in which case this
     * returns null and the popup falls back to the copied link.
     */
    private fun findLinkOnScreen(): String? {
        val root = rootInActiveWindow ?: return null
        val found = mutableListOf<String>()
        var visited = 0

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (visited++ > 800 || depth > 30) return
            for (raw in listOf(node.text, node.contentDescription)) {
                val text = raw?.toString()?.trim() ?: continue
                if (text.length in 12..2000 && !text.contains(' ') && URL_LIKE.matches(text)) found += text
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)

        val best = found.sortedWith(
            compareByDescending<String> { it.startsWith("http", ignoreCase = true) }.thenByDescending { it.length }
        ).firstOrNull() ?: return null
        return if (best.startsWith("http", ignoreCase = true)) best else "https://$best"
    }
}
