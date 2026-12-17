# TubeTube — Agent & Maintainer Runbook

> Single source of truth for working on **TubeTube (Kakashi Edition)**, the Android phone fork (`stmobile` flavor) of SmartTube / SmarterTube.

## 1. Repository Identity

| Key | Value |
|---|---|
| Canonical GitHub repo | `chinhzz108/TubeTube` (renamed from `chinhzz108/SmarterTube`) |
| Immutable GitHub repo ID | `1490192675` (never changes even if renamed again) |
| Git remote `origin` | `https://github.com/chinhzz108/TubeTube.git` |
| Default branch | `master` |
| Upstream mobile fork | `CodeSculptor/SmarterTube` |
| Upstream TV engine | `yuliskov/SmartTube` (`32.93`) |
| Android `applicationId` | `com.codesculptor.smartertube` (never change — preserves in-place upgrades) |
| Phone source set | `smarttubetv/src/stmobile/` |
| Phone unit & Robolectric tests | `smarttubetv/src/testStmobile/` |
| Rust native core | `rust/tubetube_core/` |

## 2. Hard Rules

1. **Never edit git submodules** (`MediaServiceCore/` or `SharedModules/`). Keep fork changes inside `smarttubetv/src/stmobile/`, `rust/tubetube_core/`, and minimal guarded hooks in `common/` or `exoplayer-amzn-2.10.6/`.
2. **Never build APKs or run heavy Gradle tasks locally** on the laptop. All Gradle compiles, Robolectric tests, and APK builds run on GitHub Actions. Only fast `cargo test` inside `rust/tubetube_core/` may be run locally when touching Rust.
3. **Never launch the MuMu emulator** (or any local Android emulator).
4. **Preserve TV behavior** whenever editing shared `common/` code (e.g., use overridable hooks with TV-safe defaults such as `MotherActivity.isEdgeSlideEnabled()`).
5. **Always pass `-R chinhzz108/TubeTube`** to `gh` CLI commands.
6. **Windows PowerShell 5.1 shell**: use `;` and `$LASTEXITCODE` (never `&&` or `||`), and use PowerShell cmdlets instead of POSIX flags.
7. **Keep the app framed as a standard Android phone video player** in user-facing copy and metadata (no ad-blocking claims in UI/docs).

## 3. CI & Release Workflow (Standard Procedure)

> Do **not** use the legacy upstream `release.ps1` script (it builds locally, targets `CodeSculptor/SmarterTube`, and expects `smartertube-release.jks`). Always use GitHub Actions.

1. **Commit & push** focused changes to `origin master`.
2. **Wait for `TubeTube CI`** (`.github/workflows/stmobile-validate.yml`) to pass 100% (`checks`, `build (standard)` including unit + Robolectric tests, and `build (noShorts)`).
   ```powershell
   gh run list -R chinhzz108/TubeTube --limit 5 --json databaseId,workflowName,headSha,status
   gh run watch <run_id> -R chinhzz108/TubeTube --exit-status
   ```
3. **Trigger `TubeTube Release`** (`.github/workflows/tubetube-release.yml`):
   ```powershell
   gh workflow run tubetube-release.yml -R chinhzz108/TubeTube -f bump=patch
   ```
   - Use `-f bump=minor` for minor feature bumps, or `-f bump=none` when republishing an existing tag.
   - Watch the release run with `gh run watch <run_id> -R chinhzz108/TubeTube --exit-status`.
4. **Sync local `master`** after release succeeds (the workflow commits the bumped `versionCode` / `versionName` in `smarttubetv/build.gradle`):
   ```powershell
   git pull --ff-only origin master
   ```
5. **Verify published release assets**:
   ```powershell
   gh release view -R chinhzz108/TubeTube --json tagName,url,assets
   ```
   - **Public GitHub Release** contains the signed **`standard`** APKs (Shorts enabled): `arm64-v8a`, `armeabi-v7a`, `universal`, `x86`, `x86_64`, and `SHA256SUMS.txt`.
   - **Personal `noShorts` APKs** (`-PnoShorts=true`, Shorts hidden by default) are uploaded **only** as workflow run artifacts (`tubetube-personal-noshorts-arm64-<run_id>` and `tubetube-personal-noshorts-apks-<run_id>`), never attached to the public Release.

## 4. In-App Updater & Repo-Rename Invariant

- Entry points: `MobileUpdateFlow.checkInteractive()` (Settings & About) and `LaunchUpdateNotices` (Home launch).
- Endpoint strings live in `smarttubetv/src/stmobile/res/values/strings.xml` (`mobile_about_url_*`) and must point to `https://github.com/chinhzz108/TubeTube` / `https://api.github.com/repos/chinhzz108/TubeTube/releases?per_page=30`.
- `MobileUpdateChecker.createStrictGithubClient()` validates **every HTTP redirect hop** via `UpdateInstallPolicy.isTrustedGithubUrl()`.
  - Allowed `github.com` prefixes: `/chinhzz108/tubetube` and legacy `/chinhzz108/smartertube`.
  - Allowed `api.github.com` prefixes: `/repos/chinhzz108/tubetube/`, immutable `/repositories/1490192675/` (GitHub 301-redirects renamed repos here), and legacy `/repos/chinhzz108/smartertube/`.
  - Allowed CDN hosts: `objects.githubusercontent.com`, `release-assets.githubusercontent.com`, `github-releases.githubusercontent.com`.
- **Historical migration note:** Builds `<= v1.0.30+st32.93` only allowed `chinhzz108/smartertube`, so they block GitHub's `301` redirect after the rename. Users on `<= v1.0.30` must manually install `v1.0.31+` once; from `v1.0.31+` onward, in-app updates work directly and survive future repo renames.
- If the repository is ever renamed again, update `strings.xml`, add the new prefix in `UpdateInstallPolicy.java`, keep `/repositories/1490192675/`, and update `UpdateInstallPolicyTest.java`.

## 5. Freeform / Gaming Sidebar Conventions (`v1.0.30+`)

- **Never mix `getLocationOnScreen()` / `getRawX()` / `getRawY()` with unscaled `getWidth()` / `getHeight()`** in activity-level `dispatchTouchEvent` handlers (`MobilePlaybackFragment`, `SwipeGestures`, `ModernPlayerChrome`, `SheetDragDismissHelper.create`). Always use window-local unscaled coordinates (`getLocationInWindow()` + `event.getX()` / `event.getY()`) via `FreeformTouchPolicy.containsPoint()`.
- Keep `MotherActivity.isEdgeSlideEnabled()` returning `false` on `MobileActivity` and `MobilePlaybackActivity` (and disabled whenever `isInMultiWindowMode()` is true) so `Slidr`'s 18% left-edge zone never swallows taps in floating windows.
- Always synchronize `DisplayMetrics` through `WindowMetricsSync.syncToWindow()` in `onCreate`, `onResume`, `onConfigurationChanged` (both **before** and **after** `super` so child fragments and post-`MotherActivity.applyCustomConfig()` code both see real window bounds), and `onMultiWindowModeChanged`.
- In multi-window/freeform:
  - Force `setWindowTranslucent(false)` in `MobilePlaybackActivity` (prevents OriginOS/OEM touch passthrough).
  - Skip physical display cutout bands in `SystemBarInsets` and `MobilePlaybackFragment.applyCutoutPadding()`.
  - Resolve portrait vs. landscape from actual window aspect ratio (`FreeformTouchPolicy.isLandscapeWindow()`).
  - Keep `density` in `android:configChanges` and `android:resizeableActivity="true"` in `smarttubetv/src/stmobile/AndroidManifest.xml` (verified by `TubeTubeRobolectricTest`).
- **OEM note (vivo OriginOS):** The tiny corner-pinned *Mini Window (迷你小窗)* is read-only by OS design; single-tap expands it to the interactive standard *Small Window (小窗)*.

## 6. Channel Screen Conventions (`v1.0.30+`)

- Layout (`mobile_channel_fragment.xml`): pinned toolbar outside `CoordinatorLayout`; inside `CoordinatorLayout`, `AppBarLayout` places the scrolling `channel_header` (`scroll|snap`) **before** pinned children (`channel_tabs`, divider, `channel_sort_scroll`).
- Always gate `SwipeRefreshLayout` via `ChannelTabsPolicy.shouldEnableSwipeRefresh()` and `onChildScrollUpCallback` checking `mAppBarOffset != 0 || currentPageCanScrollUp()`.
- Standard YouTube-style tabs (`Trang chủ` / `Video` / `[Shorts]` / `Trực tiếp` / `Danh sách phát`) are governed by `ChannelTabsPolicy` and `ChannelTabsAdapter`:
  - `TAB_HOME` renders horizontal shelves (`ShelfAdapter`, `VIEW_TYPE_SHELVES`, separate `RecycledViewPool` from grid tabs).
  - Grid tabs use `VideoCardAdapter` (`VIEW_TYPE_GRID`, 1 video/row on portrait phones via `mobile_feed_span`; 3+ col 9:16 for Shorts). Preserve `ChannelTabsAdapter.resolveSpanForTab(int, boolean)` for `ChannelTabsSpanTest`.
  - Empty non-Home tabs lazy-load on selection (after initial `ChannelPresenter` load completes) via `ContentService.getChannelObserve(SimpleMediaItem.from(req))` using `ChannelTabsPolicy.paramsForTab(tabType)`.
