# XDrop

Android app for downloading X (Twitter) media at full original quality.

## Features

- **Media quality**: Images (`name=orig`), videos (highest bitrate MP4), and GIFs.
- **Supported links**: Single post links, user profile links (`/media` with `/statuses` fallback), direct `pbs.twimg.com` / `video.twimg.com` URLs, and `t.co` short links.
- **Batch & concatenated links**: Paste multiple links at once, including URLs pasted back-to-back without spaces or newlines.
- **Floating overlay window**: Resizable, edge-stashable floating window (`FloatingPipService`) with instant clipboard paste-and-download, automatic open on Home press, and Quick Settings tile (`PipTileService`).
- **Configurable save location**: Choose default routing (`Pictures/XDrop` & `Movies/XDrop` for user links, `Download/` for others) or custom folder path via Gallery 2-column thumbnail picker, SAF folder picker, or direct path input.
- **On-device GIF conversion**: Optional pure-Kotlin `.mp4` → `.gif` (GIF89a) converter with toggle in settings and graceful `.mp4` fallback.
- **X session integration**: Built-in WebView login (`XLoginActivity`) syncing cookies automatically for age-restricted or protected media.

## Requirements & Build

- Android SDK (`compileSdk 35`, `minSdk 26`, `targetSdk 35`)
- JDK 17+ / Gradle 8.8
- Create `local.properties` with `sdk.dir=/path/to/android-sdk` (excluded by `.gitignore`).

```bash
gradle testDebugUnitTest assembleDebug
```
