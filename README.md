# Dream UI (`com.dream.ui`)

Ultra-light (**~84 KB** release APK), headless `.mtz` theme applier and persistent background guard for Android 8.0–16 (MIUI / HyperOS & Shizuku-compatible devices).

No launcher icon, no bloated UI, and zero AndroidX core overhead — triggered only when you **Open with** or **Share** a `.mtz` file, plus a **Keep applying** Quick Settings tile.

## Features
- **Headless `.mtz` Applier (`ApplyActivity` + `ThemeApplier`)**
  - Handles `ACTION_VIEW` (`.mtz` / `.MTZ` by URI path or MIME) and `ACTION_SEND` / `ACTION_SEND_MULTIPLE` (`*/*` share sheets).
  - Copies `.mtz` safely while the URI read grant is active (with Shizuku fallback for restricted `file://` URIs) and deduplicates rapid/duplicate intents per `.mtz` SHA-256 hash.
  - Pushes the `.mtz` to `/storage/emulated/0/MIUI/theme/` via Shizuku (`cp` with stdin `cat` streaming fallback) and hands off once to `com.android.thememanager` (`ApplyThemeForScreenshot` when present, explicit `ACTION_VIEW` component match, or Themes launch fallback — never looping back to a second chooser).
- **Persistent Background Guard (`GuardService`)**
  - Sticky `:guard` `specialUse` foreground service intercepting `miui.intent.action.CHECK_THEME_UPDATE` and `miui.intent.action.CHECK_TIME_UP` at priority `1000`.
  - Uses Shizuku to grant `POST_NOTIFICATIONS`, whitelist Doze (`dumpsys deviceidle`), allow background/autostart appops, and cancel ThemeManager periodic reset jobs (`128`, `32`, `513`).
- **Quick Settings Tile (`GuardTileService`)**
  - **Keep applying** tile in Android Quick Settings toggles `GuardService` ON/OFF and requests/applies Shizuku permissions cleanly (`Guard + Shizuku` / `Guard only` / `Off`).
- **Boot Persistence (`BootReceiver`)**
  - Direct-boot safe preference storage (`createDeviceProtectedStorageContext`) that restores `GuardService` on reboot when enabled and re-applies Shizuku suppression.
- **Zero-Dependency `MtzProvider`**
  - Custom 57-line read-only `ContentProvider` replacing `androidx.core.content.FileProvider`.

## Project Structure
```text
app/src/main/
├── AndroidManifest.xml
├── java/com/dream/ui/
│   ├── ApplyActivity.kt      # Invisible VIEW / SEND trampoline
│   ├── BootReceiver.kt       # Boot restore + Shizuku suppression
│   ├── DreamApp.kt           # Notification channel + hidden-API exemption
│   ├── GuardService.kt       # Sticky :guard broadcast-intercept service
│   ├── GuardTileService.kt   # Quick Settings "Keep applying" tile
│   ├── LogUtil.kt            # Append-only logger (Android/data/com.dream.ui/files/logs.txt)
│   ├── MtzProvider.kt        # Read-only .mtz ContentProvider
│   ├── ShizukuShell.kt       # Shizuku 13.1.5 shell + stdin/stdout streaming
│   └── ThemeApplier.kt       # Push, deduplicate & ThemeManager hand-off
└── res/
    ├── drawable/ic_qs_brush.xml
    ├── mipmap-*/ic_launcher*.png
    └── values/strings.xml
```

## Setup & Usage
1. Install the APK (`Dream UI` has no home-screen/app-drawer icon by design).
2. Pull down Quick Settings → Edit tiles → add **Keep applying**, then tap it once to enable the guard and grant Shizuku permission (if Shizuku is running).
3. Tap or **Share** any `.mtz` file → select **Dream UI** (choose **Always** in Android's *Open with* dialog to make Dream UI the default `.mtz` opener).

## Build from Source
Requirements: JDK 17+, Android SDK (`compileSdk 36`, `minSdk 26`).

```bash
./gradlew assembleRelease
```

Output: `app/build/outputs/apk/release/app-release.apk`
