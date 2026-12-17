# TubeTube (Kakashi Edition)

**A fast, minimalist, touch-first video player designed for Android phones.**

TubeTube is an Android mobile video player built for comfortable one-handed phone use — focused purely on smooth video playback, responsive swipe physics, clean dark UI styling, and distraction-free browsing.

---

### Key Features

- **Kakashi Dark Aesthetic & Custom Play Icon**: deep Obsidian ANBU Night theme (`#0B0F15`), Chidori electric-cyan highlights (`#38BDF8`), Mangekyō crimson accents (`#E63946`), and a custom Kakashi Play launcher icon.
- **No Sidebar Clutter — Ergonomic Bottom Navigation**: streamlined 5-tab Bottom Navigation Bar (supports tap, tap-to-top scroll, and horizontal swipe) paired with a scrollable quick-filter pill strip.
- **Native System Bar Support**: keeps your phone's status bar and Android navigation bar visible during normal browsing and portrait viewing, hiding them automatically only in fullscreen playback.
- **YouTube-Grade Live Translucent Drag-to-Minimize**: drag down smoothly from the video or title bar to reveal the Home feed live behind the shrinking GPU `TextureView` video and dock directly into the Mini-Player.
- **Fluid Gesture Controls**:
  - Landscape swipes: left edge for brightness, right edge for volume, center swipe-down to exit fullscreen, horizontal swipe anywhere to seek with live delta HUD, and press-and-hold for **2x speed**.
  - Portrait & Mini-Player: swipe up to enter fullscreen, tap/swipe up on Mini-Player to expand, swipe left/right on Mini-Player to dismiss, drag down on bottom sheets to close.
- **Video Organization & Discovery**: Search with filters and voice input, Subscriptions, YouTube-style Channel pages (Home / Videos / Shorts / Live / Playlists with a collapsible header and sort chips), History, Library/Playlists, Picture-in-Picture (PiP), Gaming Sidebar / Freeform floating-window support, Offline saved-video playback, and optional Shorts visibility toggle (**Settings → Hide Shorts**).
- **In-App Updates**: signed GitHub Releases with one-tap update checking inside **Settings → About TubeTube → Check for updates**.

---

## Download (Android Phones)

Download the latest signed APK from [**GitHub Releases →**](https://github.com/chinhzz108/TubeTube/releases):

| File | Best for |
|---|---|
| `TubeTube-v*-arm64-v8a.apk` | Most modern Android phones (64-bit, smallest download — recommended) |
| `TubeTube-v*-universal.apk` | Universal build supporting all CPU architectures |
| `TubeTube-v*-armeabi-v7a.apk` | Older 32-bit Android phones |
| `TubeTube-v*-x86_64.apk` | Android x86_64 emulators / Chromebooks |
| `TubeTube-v*-x86.apk` | Android x86 emulators |

### Auto-Updates

- **Built-in updater**: Open **Settings → Check for updates** (or **Settings → About TubeTube → Check for updates**) inside the app to check, download, and install newer releases in place.
  - *Note:* If upgrading from `v1.0.30` or earlier, install **`v1.0.31+`** manually once because the repository moved from `chinhzz108/SmarterTube` to `chinhzz108/TubeTube`.
- **Obtainium**: Add `https://github.com/chinhzz108/TubeTube` in [Obtainium](https://github.com/ImranR98/Obtainium) to track and install new releases automatically.

### Verify SHA-256 Checksum

Each release ships with `SHA256SUMS.txt` so you can verify integrity after downloading:

```bash
# Linux/macOS
sha256sum -c SHA256SUMS.txt --ignore-missing

# Windows (PowerShell)
Get-FileHash TubeTube-*.apk -Algorithm SHA256
```

---

## Building from Source

Requires **JDK 17** and **Android SDK** (`compileSdk 34`).

```bash
# Run phone flavor unit tests & build Debug APKs
./gradlew :smarttubetv:testStmobileDebugUnitTest :smarttubetv:assembleStmobileDebug

# Build signed Release APKs (requires keystore.properties + release .jks at repo root)
./gradlew :smarttubetv:assembleStmobileRelease

# Optional: build a personal release APK with Shorts hidden by default
./gradlew :smarttubetv:assembleStmobileRelease -PnoShorts=true
```

- Phone-specific code and resources live under `smarttubetv/src/stmobile/`.
- Phone unit tests live under `smarttubetv/src/testStmobile/`.
- CI, release procedure, and fork conventions are documented in [AGENTS.md](AGENTS.md) and [docs/](docs/).

---

## License & Privacy

- Licensed under the [MIT License](LICENSE).
- Privacy details are documented in [PRIVACY.md](PRIVACY.md).
- Issue reports & feedback: https://github.com/chinhzz108/TubeTube/issues
