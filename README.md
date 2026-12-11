<div align="center">
  <img src="app/src/main/res/drawable/ic_mmusic_foreground.png" alt="MohiMusic Icon" width="110" />

  <h1>MohiMusic</h1>

  <p>
    <strong>A modern, smooth Android Hi-Fi Audio &amp; HD Music Video Player — built for Indian &amp; global music lovers, with zero sign-in required.</strong>
  </p>

  <p>
    <a href="../../releases/latest/download/MohiMusic-latest.apk">
      <img src="https://img.shields.io/badge/Download_APK-MohiMusic--latest.apk-7C6BFF?style=for-the-badge&logo=android&logoColor=white" alt="Download MohiMusic APK" />
    </a>
    <a href="../../releases">
      <img src="https://img.shields.io/badge/GitHub-Releases-181717?style=for-the-badge&logo=github&logoColor=white" alt="GitHub Releases" />
    </a>
    <a href="../../actions">
      <img src="https://img.shields.io/badge/Auto_Build-GitHub_Actions-2088FF?style=for-the-badge&logo=githubactions&logoColor=white" alt="GitHub Actions" />
    </a>
  </p>

  <p>
    <img src="https://img.shields.io/badge/Platform-Android%206.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 6.0+" />
    <img src="https://img.shields.io/badge/Kotlin-2.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
    <img src="https://img.shields.io/badge/UI-Jetpack%20Compose%20M3-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose" />
    <img src="https://img.shields.io/badge/Media-Media3%20ExoPlayer-00BCD4?style=flat-square" alt="Media3 ExoPlayer" />
  </p>
</div>

---

## About MohiMusic

**MohiMusic** is a fast, privacy-first music and 4K/HD music video player for Android crafted with **Kotlin**, **Jetpack Compose (Material 3)**, and **Media3 ExoPlayer**. Designed for effortless daily listening, it delivers instant 320 kbps Hi-Fi audio, smooth HD/4K music video playback, offline downloads (**FLAC Lossless**, **WAV**, **AAC**, **Opus**, and **Video up to 4K 2160p**), synced lyrics, and a studio-grade 5-band equalizer — completely free of sign-in walls or account setup.

---

## Direct APK Download

- **Direct APK Link (Latest Build):** [Download MohiMusic-latest.apk](../../releases/latest/download/MohiMusic-latest.apk)
- **All Builds & Release Notes:** [View GitHub Releases](../../releases)
- **Build Workflow Status:** [View GitHub Actions](../../actions)

### How to Install on Android

1. Tap **[Download MohiMusic-latest.apk](../../releases/latest/download/MohiMusic-latest.apk)** above.
2. Open the downloaded `.apk` file on your Android phone.
3. If prompted, allow installation from your browser or file manager, then tap **Install**.
4. Open **MohiMusic** and start playing immediately — no login or signup needed.

---

## Screenshots

<div align="center">
  <table>
    <tr>
      <td align="center"><strong>Home &amp; Indian Discovery</strong></td>
      <td align="center"><strong>Hi-Fi Audio Player</strong></td>
      <td align="center"><strong>HD Video &amp; Audio Lab EQ</strong></td>
    </tr>
    <tr>
      <td><img src="src/assets/images/mohimusic_home_clean_1796966607554.jpg" alt="MohiMusic Home Screen" width="240" /></td>
      <td><img src="src/assets/images/mohimusic_player_clean_1796966606604.jpg" alt="MohiMusic Now Playing Screen" width="240" /></td>
      <td><img src="src/assets/images/mohimusic_video_eq_1796966577230.jpg" alt="MohiMusic Video Player and Equalizer" width="240" /></td>
    </tr>
  </table>
</div>

---

## Key Features

- **Hi-Fi Audio & HD Music Videos**: Stream full-length high-bitrate audio (up to 320 kbps AAC) and switch seamlessly between **Audio**, **HD Video**, and **Synced Lyrics** without interrupting playback.
- **Offline Downloads (FLAC, WAV, AAC, Opus & 4K Video)**: Download any song in **FLAC Lossless (`.flac`)**, **WAV Studio PCM (`.wav`)**, **Hi-Fi AAC 320 kbps (`.m4a`)**, **Opus Hi-Res (`.webm`)**, **160 kbps**, or **96 kbps** — and download music videos up to **4K Ultra HD (2160p)**, **2K (1440p)**, **1080p**, **720p**, or **480p** directly into your Library **Downloads** tab and device `Music/MohiMusic` / `Movies/MohiMusic` folders.
- **India First + Multi-Country Discovery**: Curated Indian home feed (**Bollywood**, **Telugu & Tamil**, **Punjabi & Desi Beats**, and **Indian Music Videos**) by default, with a built-in country picker to add US, UK, Korea, Japan, Pakistan, Latin, and more anytime.
- **Audio Lab & 5-Band Equalizer**: Fine-tune 60 Hz – 14 kHz frequency bands, enable **Bass Boost**, or choose instant presets (*Mornye Hi-Fi*, *Bass Boost*, *Vocal Clarity*, *Acoustic*, *Electronic*, *Late Night*).
- **AutoMix & Background Playback**: Smooth crossfade transitions between tracks, full background media service controls, playback speed selector, and built-in sleep timer.
- **Synced Lyrics & Quote Sharing**: Live time-synced scrolling lyrics with tap-to-seek and one-tap lyric quote sharing.
- **Zero Sign-In & Local Library**: Save favorites, downloads, custom playlists, and browse your listening & search history privately on-device with Room database storage.
- **Adaptive Themes**: Choose between **Mornye Dark**, **AMOLED Black**, and **Mornye Light** across phones, foldables, and tablets.

---

## Tech Stack

- **Language**: Kotlin + Coroutines & Flow
- **UI**: Jetpack Compose, Material Design 3, Navigation Compose, Coil
- **Playback**: AndroidX Media3 (`ExoPlayer`, HLS, `MediaSessionService`, OkHttp DataSource)
- **Offline Encoding & Muxing**: Android `MediaCodec`, `MediaMuxer`, and RFC 9639 FLAC / RIFF WAV encoders
- **Networking**: Ktor Client (OkHttp engine) + Kotlinx Serialization
- **Storage**: Room Database (Favorites, Playlists, Offline Downloads, Listening & Search History)

---

## Build From Source

```bash
./gradlew :app:assembleDebug
```

The generated APK will be located at:

```text
app/build/outputs/apk/debug/app-debug.apk
```
