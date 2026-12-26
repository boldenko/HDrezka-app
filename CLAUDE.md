# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

Unofficial Android client for the HDrezka streaming site. A **single-codebase, dual-UI** app: it ships both a phone/tablet UI and an **Android TV (Leanback)** UI in the same APK and picks one at runtime. There is no backend/API — the app **scrapes the HDrezka website's HTML and AJAX endpoints** with Jsoup.

- Gradle module: `:app` only (root project name is `OnlineFilmsTracker`).
- Package / `applicationId`: `com.paxti.hdrezkaapp`.
- Language: Kotlin. UI is XML layouts + ViewBinding (no Compose).

## Build & run

```bash
./gradlew assembleDebug          # build debug APK
./gradlew installDebug           # build + install on connected device/emulator
./gradlew test                   # JVM unit tests
./gradlew connectedAndroidTest   # instrumented tests (needs device/emulator)
./gradlew lint                   # Android lint
./gradlew clean
```

Run a single unit test: `./gradlew test --tests "com.paxti.hdrezkaapp.SomeTest.method"`.
(Note: there are currently no real tests — only the generated template stubs.)

### Build prerequisites (important)

- **`app/google-services.json` is required and gitignored** (the `google-services` and `firebase-crashlytics` plugins are applied in `app/build.gradle`). The real file for project `videoclient-55b05` is in place locally; never commit it. After replacing it, run `./gradlew clean` (stale generated values otherwise; they live in `app/build/generated/res/process{Debug,Release}GoogleServices/`).
- Release builds are signed with the **debug** signing config (`signingConfig signingConfigs.debug`) and `minifyEnabled false`.
- Toolchain: Gradle 8.13, AGP 8.13.2, Kotlin 2.3.21 (`ext.kotlin_version`, also used for `kotlin-stdlib`), `minSdk 26`, `targetSdk 33`, `compileSdk "android-36.1"` (Firebase BoM 35 needs ≥ 34; android-34 isn't installed), `buildToolsVersion 30.0.3`.
- `local.properties` may hold `tmdb.readAccessToken` (→ `BuildConfig.TMDB_READ_ACCESS_TOKEN`, empty if unset).

## Architecture

### MVP, layered by responsibility

The code is organized as classic **Model–View–Presenter**. The triad for a feature is split across packages:

- `views/viewsInterface/*View.kt` — the View contract (what the presenter calls back into).
- `presenters/*Presenter.kt` — orchestration. Runs work off the main thread with **coroutines (`GlobalScope.launch` + `withContext(Dispatchers.Main)`)**, calls Models, then pushes results to the View interface. Exceptions are funneled through `utils/ExceptionHelper.catchException(...)`.
- `models/*Model.kt` — **stateless `object` singletons that scrape and parse**. They build a Jsoup request via `BaseModel.getJsoup(...)` and turn HTML/JSON into the data classes in `objects/`.
- `objects/*.kt` — plain serializable data holders (`Film`, `Actor`, `Stream`, `Bookmark`, …). These are passed between fragments via `Bundle` serialization.

When adding a feature, follow the existing fan-out: add/extend the `*View` interface, the `*Presenter`, the `*Model`, and any `objects/` data class — don't collapse scraping logic into fragments.

### Dual UI: Mobile vs TV

`SettingsData.deviceType` (`constants/DeviceType` = `TV` | `MOBILE`) is the global switch.

- Chosen on **first launch** (`activity_device_chooser` layout) and persisted to a plain file named `uimode` via `FileManager`. Read back in `MainActivity.attachBaseContext` / `SettingsData.initDeviceType`.
- Switching device type **restarts the process** with `ProcessPhoenix.triggerRebirth`.
- Mobile UI lives in `views/fragments/` + `views/adapters/` (RecyclerView, ViewPager).
- TV UI lives in `views/tv/` and is built on **AndroidX Leanback**; the newer "Ember" home/detail screens are in `views/tv/ember/` and `views/tv/HomeRowsFragment.kt` (`grid/` card presenters, `NavigationMenu`, `player/` Leanback video). The `player/` ExoPlayer integration is TV-only.
- Layout/value variants: `res/layout-television/` and `res/values-television/` hold TV-specific resources; the default `res/layout/` etc. are mobile.
- `utils/FragmentOpener` centralizes navigation and branches on `deviceType` (e.g. toggling `NavigationMenu.isFree` on TV). Route through it rather than doing manual `FragmentTransaction`s.

`MainActivity` is the single Activity hosting all fragments for both modes; `views/tv/player/PlayerActivity` is the only other Activity.

### Networking & scraping (no API)

- `BaseModel.getJsoup(link)` is the single entry point for HTTP: sets the user-agent (`SettingsData.mobileUserAgent`, built in `updateUserAgent`), a custom `X-App-Hdrezka-App` header, 30s timeout, `ignoreContentType`.
- The site is reached through a **configurable mirror domain** `SettingsData.provider` (default `https://hdrzk.org`, override in settings) because HDrezka domains get blocked/rotated. Model endpoint paths (e.g. `/ajax/get_cdn_series`, `/engine/ajax/quick_content.php`) are concatenated onto `provider`. Parsing relies on the site's CSS selectors/markup — **scraping breaks when the site changes**, and that's the most common class of bug here.
- TLS: a custom `controllers/SocketFactory` is installed via `setDefaultSSLSocketFactory` in `MainActivity.initCreate`, and `usesCleartextTraffic="true"` + `network_security_config.xml` are set, to cope with the mirrors' certificates.
- Auth/session is cookie-based (`utils/CookieStorage`, `webkit.CookieManager`).

### Playback

- **TV:** ExoPlayer 2.15.1 with the Leanback extension (`views/tv/player/` — `PlayerFragment`, `VideoPlayerGlue`, `PlaybackActionListener`, plus `player/seek/` for storyboard thumbnail scrubbing).
- **Mobile:** a **WebView-based** player (`clients/PlayerWebViewClient`, `PlayerChromeClient`, `PlayerJsInterface`), or handing the stream to an external player depending on `SettingsData` flags.
- Stream URLs are extracted/decoded in `FilmModel` (the site obfuscates CDN links).

### Persistence

- **Room** DB `AppDatabase` (file `local_db_1`, `@Database version = 4`) with entities/DAOs in `db/` — `BookmarkEntity`/`BookmarksDAO` and `WatchLaterEntity`/`WatchLaterDAO`. Room uses **kapt** (`kapt "androidx.room:room-compiler"`); schemas export to `app/schemas`. Bumping entities requires a version bump + migration.
- **SharedPreferences** via `objects/SettingsData` (loaded once in `SettingsData.init`) — all user settings funnel through this singleton. `objects/UserData` holds the logged-in user.
- Plain files via `utils/FileManager` (the `uimode` device-type flag).

### Observability (Firebase)

- **`utils/Telemetry.kt` is the only place that calls Firebase** (Crashlytics, Analytics, Performance). Add new Firebase calls there, not at call sites. Background and status: `docs/firebase-handoff.md`.
- Errors: `ExceptionHelper.catchException` reports network failures as non-fatals (skipping offline and the site's 404/401 "nothing here"). For caught errors elsewhere use `Telemetry.nonFatal`, or `nonFatalHostOnly` for CDN/stream URLs.
- Timings: `Telemetry.trace(name, attrs) { span -> … }` or `startTrace` + `span.stop(outcome)`. Each trace is tagged `device_type`, `build_type`, `outcome`; callers can add at most 2 attributes.
- **No `perf-plugin`, on purpose**: its automatic network tracing rewrites ExoPlayer/download code and would send tokenized stream URLs. Don't add it back.
- Privacy: never send cookies, credentials, search text, or URLs with queries; stream URLs carry tokens in the path too.
- Debug builds also report to Firebase, tagged `build_type=debug`. `adb logcat | grep FirebasePerformance` shows traces in debug (enabled by `app/src/debug/AndroidManifest.xml`).

### Misc structure

- `constants/` — enums and constant sets (filters, film types, nav tabs, layout sizes).
- `utils/` — cross-cutting helpers (`ConnectionManager`, `DialogManager`, `UrlUtils`, `Highlighter`, `UnitsConverter`).
- `controllers/DownloadController` — APK self-update + media download (the app updates itself from a Dropbox/Gist URL in `version.json` / `SettingsData.UPDATE_URL`, not via Play Store).
- Deep links: `MainActivity` handles `VIEW` intents for HDrezka domains (see `AndroidManifest.xml`).

## Android TV development notes (specific to this app)

- **Declared TV-capable but not TV-required:** `AndroidManifest.xml` sets `uses-feature android.software.leanback` and `android.hardware.touchscreen` both with `required="false"`, and includes a `LEANBACK_LAUNCHER` intent-filter plus `android:banner`. Keep these — they're what lets one APK serve phones and TVs. Don't make leanback `required="true"`.
- **D-pad first, no touch on TV:** every TV-facing view must be focusable and reachable with the remote. Use Leanback presenters/`BrowseSupportFragment`-style patterns already in `views/tv/`; ensure new rows/cards get proper focus and a visible focus highlight. Test navigation with arrow keys + Enter + Back, not a mouse.
- **Reuse the existing Leanback building blocks** in `views/tv/grid/` (`AbstractCardPresenter`, `CardPresenterSelector`, `ImageCardViewPresenter`, `VideoCardViewPresenter`) instead of introducing RecyclerView UI on the TV side.
- **Overscan / 10-foot UI:** TV layouts live in `layout-television` and `values-television`; keep generous margins and large text there — content near screen edges can be cut off on TVs.
- **Player keys:** the TV player handles remote key events (play/pause/seek, the `seek/` storyboard scrubber). When touching `PlayerFragment`/`VideoPlayerGlue`, verify D-pad transport controls and the controls auto-hide (`SettingsData.isControlsOverlayAutoHide`).
- **Always branch UI changes on `SettingsData.deviceType`.** A change that only makes sense for one form factor must be guarded so it doesn't degrade the other; mobile-only paths already check `deviceType == DeviceType.MOBILE` / `!= TV`.

## Gotchas

- Heavy use of `GlobalScope` coroutines (not lifecycle-scoped) — be careful adding work that touches views after a fragment is gone; route results through the `*View` interface which the presenter already does on `Dispatchers.Main`.
- UI strings are Russian; the app targets a Russian-speaking audience (`res/values/strings.xml`).
- Scraping selectors are the fragile part — when fixing "nothing loads" bugs, first check whether the site HTML/endpoint or the `provider` mirror changed before assuming a logic bug.
