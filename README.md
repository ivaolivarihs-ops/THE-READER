# THE READER

A modern, minimalist, black-themed **Manhwa, PDF, and EPUB Reader** built with an iOS-inspired interface, seamless vertical scrolling, smooth auto-scroll, pinch/button zoom, and persistent reading progress.

## Features

- **Minimalist Dark UI**: Pure black reading canvas with translucent glass HUD controls.
- **PDF & EPUB Support**: Import local `.pdf` and `.epub` files via drag-and-drop or file picker, plus built-in sample titles.
- **Seamless Vertical Scrolling**: Continuous manhwa-first layout with lazy-loaded PDF pages (`pdf.js`) and in-memory EPUB extraction (`JSZip`).
- **Smooth Auto-Scroll**: Adjustable speed (`15–450 px/s`), instant pause/resume (`Space`), and automatic pause on manual interaction.
- **Zoom Controls**: Pinch-to-zoom, `Ctrl/Cmd + Wheel`, and `+` / `-` / `100%` reset controls.
- **Persistent Progress**: Automatically saves reading position, zoom level, and imported files in IndexedDB.

## Project Structure

```text
.
├── .github/
│   └── workflows/
│       └── build-apk.yml   # Automated Android APK build & GitHub Release workflow
├── www/
│   └── index.html          # Self-contained THE READER web app
├── capacitor.config.json   # Capacitor Android wrapper configuration
├── package.json            # Capacitor dependencies
└── .gitignore
```

## Automated Android APK Builds (GitHub Actions)

Every push to `main` or manual **Actions → Build Android APK → Run workflow** automatically compiles `THE-READER.apk` and uploads it as a downloadable workflow artifact.

### Publishing a Versioned Release

Push a version tag (or pass `release_tag` in `workflow_dispatch`):

```bash
git tag v1.0.0
git push origin v1.0.0
```

GitHub Actions will attach `THE-READER.apk` directly to the new **GitHub Release**.

### Release Signing (Optional for Production)

Without signing secrets, the workflow builds an installable **debug APK** (`THE-READER.apk`). For production release signing, add these **Repository Secrets** in **Settings → Secrets and variables → Actions**:

- `ANDROID_KEYSTORE_BASE64`: Base64-encoded `.jks` / `.keystore` file
- `ANDROID_KEYSTORE_PASSWORD`: Keystore password
- `ANDROID_KEY_ALIAS`: Key alias
- `ANDROID_KEY_PASSWORD`: Key password

## Downloading & Installing on Android

1. Open your repository on GitHub and go to **Releases** (for stable builds) or **Actions → Build Android APK** (for the latest `main` build).
2. Download **`THE-READER.apk`** (unzip the artifact archive if downloaded from Actions).
3. Tap the APK on your Android device and allow **Install unknown apps** if prompted.
4. To update later, download and install the newer `THE-READER.apk` over the existing app (using the same signing key preserves app data).

## Local Build (Optional)

Requires Node.js 20+, Java 17, and Android SDK:

```bash
npm install
npx cap add android
npx cap sync android
cd android && ./gradlew assembleDebug
```
