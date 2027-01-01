<div align="center">

<img src="assets/falcon-banner.jpg" alt="Falcon — Fast. Sharp. Turbo." width="100%" />

# Falcon

**Ultra-minimal native Android video, audio & photo downloader.**  
<sub>Pure Kotlin · Android Views · 4K Turbo Engine · Pause/Resume · Zero ads</sub>

<br />

<a href="https://github.com/RahulKartikey/Falcon/releases/latest">
  <img src="https://img.shields.io/github/v/release/RahulKartikey/Falcon?style=flat-square&color=38BDF8&label=Release" alt="Latest Release" />
</a>
<img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026--35)-090D16?style=flat-square&logo=android&logoColor=4ADE80" alt="Android 8.0+" />
<img src="https://img.shields.io/badge/Kotlin-Pure%20Views-090D16?style=flat-square&logo=kotlin&logoColor=38BDF8" alt="Pure Kotlin" />
<img src="https://img.shields.io/badge/ABI-arm64--v8a-090D16?style=flat-square&color=2563EB" alt="arm64-v8a" />
<img src="https://img.shields.io/badge/License-GPL--3.0-090D16?style=flat-square&color=1E3A8A" alt="GPL-3.0" />

<br /><br />

**[Download Latest APK (`Falcon.apk`)](https://github.com/RahulKartikey/Falcon/releases/latest)**

</div>

---

## Highlights

- **YouTube 4K Turbo Engine (8-Connection Native Kotlin)** — Multi-connection parallel chunk downloader starts **YouTube (up to 4K 2160p + Audio)**, **X/Twitter (HD MP4 & original photos)**, and **Instagram (Reels, Photos & Carousels)** in **~1–2 seconds** with zero Python/JS startup wait, using hardware **`MediaMuxer`** (`< 0.3s`) and direct native `FFmpeg` (`-c copy`) for lossless merging — with seamless `yt-dlp` fallback for Trim, Subtitles, SponsorBlock, and 1,000+ other sites.
- **Photos, Multi-Slide Carousels & Full-Screen Swipe Gallery** — Edge-to-edge swipeable photo gallery with selective save for **Instagram posts/carousels**, **X/Twitter photo sets**, **Reddit galleries**, **Pinterest pins**, and **Facebook** media, saving automatically to `Pictures/Falcon/`, `Movies/Falcon/`, and `Music/Falcon/` with WebP-to-JPEG conversion.
- **Native Instagram Stories & Highlights** — On-device WebView sign-in in the left drawer (strictly stored locally in private app storage) powers a `< 1s` native Web API fetcher supporting **both Photo & Video Stories**, Highlights, and audience-restricted Reels.
- **YouTube Playlists & Multi-Link Batch** — Fast `--flat-playlist` checklist picker, multi-URL paste batch queue, per-video sequential saving, and live `3/15` progress.
- **True Pause & Resume** — Chunk-level byte-offset Pause & Resume (plus automatic pause on Wi-Fi/5G drop) across both the Turbo Native Engine and `yt-dlp`.
- **Built-In Clip Trimmer (`Trim`), Cover Art, SponsorBlock & `CC` Subtitles** — Validated `MM:SS` clip trimming, auto-embedded MP3/M4A tags & cover art, optional YouTube sponsor skipping, and contextual subtitles.
- **Unified One-Tap Updates** — Single clean **Updates** control in the left drawer keeps both Falcon (GitHub Releases) and the background downloader core fresh automatically.
- **Flagship Minimal Craft** — Geometric Obsidian/Sapphire adaptive falcon icon, Dark/Light transparent `falcon` wordmark, rounded native bottom sheets, multi-select Recent Downloads (batch share, copy links & delete), pinch-to-zoom photo gallery, silky 1:1 velocity-tracked swipe drawer, GPU `PillProgressBar`, and async haptics.

---

## Supported Platforms

Powered by open-source [`yt-dlp`](https://github.com/yt-dlp/yt-dlp) + [`FFmpeg`](https://ffmpeg.org/) via [`youtubedl-android`](https://github.com/yausername/youtubedl-android) — works with **1,000+ public websites** including **YouTube**, **Instagram** (Reels, Posts, Carousels & Stories), **X / Twitter**, **Reddit**, **Pinterest**, **Facebook**, Threads, Vimeo, Twitch clips, SoundCloud, Bandcamp, and direct media URLs.

> **By design:** DRM-protected streaming services and private/login-only content are not supported.

---

## Build from Source

Requires **JDK 17** and **Android SDK (API 35)**:

```bash
# Primary arm64-v8a release build
gradle assembleRelease

# Optional universal multi-ABI build (arm64-v8a, armeabi-v7a, x86_64, x86)
gradle assembleRelease -Puniversal=true
```

---

## Privacy & License

- **100% on-device** — No servers, no accounts, no ads, no analytics.
- Licensed under **GNU General Public License v3.0 (GPL-3.0)**.

---

<div align="center">
<sub>Made with ♥ by <b><a href="https://github.com/RahulKartikey">Rahul Kartikey</a></b></sub>
</div>
