# XDrop

Android app for downloading X (Twitter) media at highest available quality.

## Features

- **Highest quality downloads**: Images (`name=orig`), videos (highest bitrate MP4), and GIFs.
- **Multiple link types**: Single post links, user profile links (`/media` with `/statuses` fallback), direct `pbs.twimg.com` / `video.twimg.com` URLs, and `t.co` short links.
- **Batch & concatenated links**: Paste multiple links at once, including URLs pasted together without spaces or newlines.
- **PiP & Floating input**: Native Android PiP with `RemoteAction` controls (`QuickLinkInputActivity` and `ClipboardPasteActivity`) plus an optional resizable, edge-stashable floating overlay (`FloatingPipService`) and Quick Settings tile (`PipTileService`).
- **On-device GIF conversion**: Optional pure-Kotlin `.mp4` → `.gif` (GIF89a) converter with toggle in settings and graceful `.mp4` fallback.
- **X session integration**: Built-in WebView login (`XLoginActivity`) syncing cookies automatically for age-restricted or protected media.
- **Storage routing**:
  - User profile links → `Pictures/XDrop` (images/converted `.gif`) & `Movies/XDrop` (videos/MP4-GIFs), optional `@username` subfolder.
  - Other links (posts, direct media, short links) → `Download/`.

## Requirements & Build

- Android SDK (`compileSdk 35`, `minSdk 26`, `targetSdk 35`)
- JDK 17+ / Gradle 8.8
- Create `local.properties` with `sdk.dir=/path/to/android-sdk` (excluded by `.gitignore`).

```bash
gradle testDebugUnitTest assembleDebug
```
