# Fetchy - download manager for Android

Multi-connection (up to 8 parallel ranges) downloads with pause/resume, retries, a foreground-service
notification, and an in-app browser that detects media files on pages.

## Build the APK
1. Install Android Studio (Ladybug or newer) and open this folder.
2. Let Gradle sync (it downloads the SDK pieces it needs).
3. Build > Build Bundle(s) / APK(s) > Build APK(s).
   Output: app/build/outputs/apk/debug/app-debug.apk
   Or from a terminal: ./gradlew assembleDebug (after Studio has generated the wrapper).
4. Copy the APK to your phone and install it (allow "install unknown apps" for your file manager).

## Use
- Downloads tab: tap + and paste a direct file URL, or share a link to Fetchy from any app.
- Browser tab: browse; a "N found" button appears when video/audio files are detected. Tap one to download.

## Limits
- Direct file links and plain <video src> / .mp4-style URLs only.
- No HLS/DASH (.m3u8/.mpd) streams, blob: URLs, DRM content, or sites like YouTube.
- Finished files are saved to Downloads/Fetchy. Requires Android 10+.
- Only download content you have the right to download.
