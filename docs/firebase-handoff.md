# Firebase work — handoff for the next agent

Written 2026-12-25 at the end of the auth-restoration session; progress section updated 2026-12-26. Read this, then
`docs/auth-restoration-findings.md` for the networking background. CLAUDE.md is partly stale
(toolchain is AGP 8.13.2 / Gradle 8.13 / Kotlin 2.3.21; Room past v1; Ember TV UI; the "remove the
Firebase plugins to compile" advice no longer applies).

## Goal (from the user)

1. **Remote Config**: add it and decide what goes into it.
2. **Basic errors in logs**: errors that are swallowed today should show up somewhere visible
   (Crashlytics non-fatals / logs / breadcrumbs).
3. **Connect Firebase** properly: Analytics etc. are wired as dependencies but effectively unused.
4. **Performance insights**: Firebase Performance Monitoring.

## Progress (updated 2026-12-26)

Parts 1-2 are committed on `fixes` (not pushed). **Part 4 (Performance) is done but not committed yet**: see below.

| Commit | What |
|---|---|
| `edf59de` | Auth fix (app-gateway headers, cookies, Anubis); see `docs/auth-restoration-findings.md` |
| `0b68122` | Firebase plugins that hook into AGP 8; version 2.3.2 (47) |
| `f5a8af6` | **Part 1 (goal 3) done**: BoM 35.3.0, non-ktx modules, `utils/Telemetry.kt`, Analytics events |
| `e636e6f` | **Part 2 (goal 2) done**: network failures and silent spots reported as non-fatals |
| (uncommitted) | **Part 4 (goal 4) done**: `firebase-perf` SDK + custom traces, no perf-plugin |

Verified on emulator `Television_720p` and in the Crashlytics console: non-fatals arrive grouped by
throw site, with keys `build_type`, `device_type`, `error_type`, `logged_in`, `network`,
`provider_host`, `version_code`, plus `screen …` breadcrumbs. The «Главная» crash arrives too.
Not yet exercised: `search` / `login` / `play_start` events, the Anubis and login non-fatals, the
TV player error path, and Analytics DebugView in the console.

### What exists now (reuse it)

- **`utils/Telemetry.kt` is the only place that calls Firebase.** Add new Firebase calls there.
  - `init` / `refreshState`: tags, set as Crashlytics keys and Analytics user properties.
  - `event`, `screen`.
  - `breadcrumb`.
  - `nonFatal` strips query strings from messages and from the cause chain.
  - `nonFatalHostOnly` also strips URL paths: use it for CDN/stream URLs, which carry tokens in the path.
  - URL helpers: `sanitizeUrl`, `pathOf`, `hostOf`.
  - `isOffline()` can ping, so never call it on the main thread.
  - Reports keep the original stack trace, so issues group by where the error was thrown.
  - `trace(name, attrs) { span -> … }` times a block (outcome `ok`/`error`, early `return`
    counts as ok); `startTrace(name, attrs)` + `span.stop(outcome)` for callback-ended spans.
    Every trace gets `device_type` + `build_type`; callers get at most 2 more attributes
    (Perf allows 5 custom, `outcome` takes one). `span.metric(name, value)` for counts.
- **Performance traces in place** (part 4): `film_page` (`lookup` id/link), `film_list`
  (`source` slider/filter, metric `items`), `search` (`kind` quick/page, `items`),
  `stream_request` (`kind` movie/episode), `stream_decode` (`streams`), `tv_home_load`
  (`items`), `tv_player_first_frame` (`quality`; ends `error` on player error, `abandoned`
  when the player is released first). The SDK also records app start (`_as`) and screen traces.
- **No perf-plugin, on purpose.** Its bytecode instrumentation also rewrote ExoPlayer's
  `DefaultHttpDataSource`, `DownloadController`, Glide and the update check (checked with
  `dexdump`), so tokenized CDN stream URLs would have been sent. The user chose to drop
  automatic network tracing; if per-endpoint site numbers are wanted later, add manual
  `HttpMetric`s with sanitized URLs in `BaseModel`.
- **`firebase-perf` 23.0.2 forces AndroidX up**: appcompat 1.4 → 1.7.1, activity → 1.8,
  fragment → 1.5.4, core → 1.13. Only fallout found: `PlayerActivity.dispatchKeyEvent` now
  takes a non-null `KeyEvent`. TV flows checked on the emulator; the mobile UI was not.
  It also pulls in `firebase-config` 24.0.2 transitively (useful for part 3).
- **`app/src/debug/AndroidManifest.xml`** turns on `firebase_performance_logcat_enabled`:
  `adb logcat | grep FirebasePerformance` shows each trace in debug builds.
- **`ExceptionHelper.catchException`** reports network errors on `Dispatchers.IO`. It skips them
  when offline, and skips `EMPTY`/`EMPTY_SEARCH`, which come from the site's 404/401 "nothing here" answers.
- **compileSdk is `"android-36.1"`.** The BoM 35 libraries need at least 34; android-34 isn't installed and
  android-36.1 is. targetSdk is still 33.
- **Debug builds also report to Firebase**, tagged `build_type=debug` (the user chose this).

### Next (goals 1 and 4), then follow-ups

1. **Remote Config (part 3).**
   - New `objects/RemoteSettings` with an XML file of built-in defaults.
   - `fetchAndActivate` at startup: 12 h minimum interval in release, 0 in debug. Values take effect
     on the next launch, because `SettingsData.init` runs before the fetch finishes. Optionally a
     real-time listener for the headers.
   - Parameters:
     - `default_provider`: applies only when no `ownProvider` pref is set.
     - `app_headers` (JSON).
     - `default_user_agent`.
     - `anubis_solver_enabled`, `tmdb_enabled`.
     - Optionally update info to replace the Gist. The user leans toward keeping the Gist as a fallback.
   - A bad remote value must fall back to the built-in default.
   - **Found 2026-12-26:** `ownProvider` / `userAgent` are `EditTextPreference`s with an
     `android:defaultValue`, so opening Settings once saves the built-in default; a saved value
     is not proof of a user choice. Treat it as user-set only if it differs from the built-in
     default and from the last remote default applied (store e.g. `rcAppliedProvider`).
   - **Found 2026-12-26:** `PlayerWebViewClient` puts `APP_HEADERS` values into JS
     (`xhr.setRequestHeader('…','…')`). Remote header names/values need a strict character
     check (token names, printable ASCII, no quotes/backslashes) or the set falls back.
   - Firebase MCP: registered by the user for project `/Users/yurii`, and it needs nvm's
     node on PATH (`-e PATH=…` in `claude mcp add`); not connected as of 2026-12-26.
2. **Performance Monitoring (part 4): done**, see above. Still to check: the `search` traces,
   data in the console's Performance dashboard (can take hours), the mobile UI after the
   AndroidX bump, and (later) the TV player first-frame time on real hardware (the emulator
   took ~30 s).
3. **Follow-ups.**
   - The first `screen_view` at launch is dropped: it fires in `onCreate`, before the activity is in the foreground.
   - The ~40 remaining catch blocks that only call `printStackTrace()`.
   - No `play_start` event for the mobile WebView player, deliberately: loading the page isn't playback.

### Gotchas found this session

- **Generated config path:** google-services 4.6.0 writes it to
  `app/build/generated/res/process{Debug,Release}GoogleServices/values/values.xml`.
- **Testing a dead mirror:** with the app stopped, edit `ownProvider` in
  `shared_prefs/com.paxti.hdrezkaapp_preferences.xml` via `adb shell run-as com.paxti.hdrezkaapp`.
  The normal value is `https://hdrezka.ag`. Restore it afterwards.
- **Upload timing:** non-fatals upload on the next app launch and take a few minutes to show in the
  console. In the issue list, remove the "Event type = Crashes" filter to see them.
- **Analytics debug logging:**
  - `adb shell setprop debug.firebase.analytics.app com.paxti.hdrezkaapp`
  - `adb shell setprop log.tag.FA VERBOSE`

## Firebase: what was wrong and what's fixed

- Project: **`videoclient-55b05`** ("videoClient"), Android app "Video client",
  package `com.paxti.hdrezkaapp`, **Spark (free) plan**. Console:
  `https://console.firebase.google.com/project/videoclient-55b05/`
- `app/google-services.json` is now the **real** file (gitignored, never commit it). The old dummy
  (`project_id: dummy-project`) is backed up in the previous session's scratchpad only.
- **Root cause of "Crashlytics never worked":** `com.google.gms:google-services:4.3.10` does not hook
  into AGP 8, so generated `google_app_id`/`project_id` resources never reached the APK →
  `FirebaseApp` failed to initialize → Crashlytics threw (hence the committed "TEMP guard" in
  `ExceptionHelper`, introduced in `ed150a4`). Fixed by bumping in root `build.gradle`:
  - `com.google.gms:google-services` → **4.4.2**
  - `com.google.firebase:firebase-crashlytics-gradle` → **3.0.2**
- Verified on the emulator: logcat shows `Initializing Firebase Crashlytics 18.2.4`, settings
  fetched; Crashlytics dashboard switched from "waiting for a crash" to live. A real crash (below)
  was reproduced; check the console to confirm it arrived before relying on the pipeline.

### Gotchas

- **After changing `google-services.json` you must `./gradlew clean`**: Gradle kept the stale
  generated values otherwise. Verify with
  `grep project_id app/build/generated/res/processReleaseGoogleServices/values/values.xml` (path since google-services 4.6.0; `processDebugGoogleServices` for debug) and
  `aapt2 dump resources <apk> | grep -c "string/google_app_id"`.
- Firebase deps: `platform('com.google.firebase:firebase-bom:29.0.0')` (2021, old) with
  `firebase-crashlytics-ktx` + `firebase-analytics-ktx`. Expect to **bump the BoM** for Remote
  Config / Perf. Note newer BoMs dropped the `-ktx` artifacts (KTX APIs moved into the main
  modules), so imports like `com.google.firebase.crashlytics.ktx.crashlytics` will change; check
  current Firebase docs (Context7 / web) rather than memory.
- Toolchain: compile/target SDK **33**, minSdk 26, `minifyEnabled false` (R8 planned in
  `docs/tv-performance-plan.md`; if R8 lands, Crashlytics mapping upload matters).
  `buildConfig true` is on (`BuildConfig.VERSION_NAME`, `TMDB_READ_ACCESS_TOKEN`).
- Release builds are signed with the debug key. Same APK for phone + TV.
- **Performance plugin** (`com.google.firebase.firebase-perf`) instruments bytecode at build time.
  Check it is compatible with AGP 8.13 and Kotlin 2.3 before adding. Network auto-tracing covers
  OkHttp/HttpURLConnection; this app's site traffic is **Jsoup** (HttpURLConnection underneath,
  probably auto-traced, verify) and ExoPlayer for streams.

## Error handling before part 2 (historical; superseded by `e636e6f`)

- `utils/ExceptionHelper.catchException(e, view)` is the funnel presenters use. It calls
  `Firebase.crashlytics.recordException(e)` **only for non-network exceptions**: it skips
  `IllegalArgumentException`, `UnknownHostException`, `SocketTimeoutException`,
  `ConnectException`, `HttpStatusException`, `SocketException`, `SSLException`, `IOException`.
  So the whole class of "site changed / 403 / gateway / Anubis" failures (the most common bug
  class here per CLAUDE.md) is **invisible** in Crashlytics. That's exactly what hid the auth
  breakage.
- Many places catch and `printStackTrace()` / `Log.w` only (e.g. `UserModel.login` now logs and
  throws `HttpStatusException`; `AnubisSolver` logs; `BaseModel.resolveProvider` logs).
- Ideas (confirm with user): record network failures as non-fatals with custom keys (`provider`,
  HTTP status, URL path *without query*, whether body was an Anubis challenge), use
  `Crashlytics.log()` breadcrumbs for request flow, set custom keys `deviceType` (TV/MOBILE) and
  logged-in state. **Never** log cookie values, passwords, or full URLs with query strings
  (stream URLs carry tokens).

## Remote Config candidates (task 1 context)

Things currently hard-coded or fetched from ad-hoc places:
- `R.string.default_provider` (`https://hdrzk.org`): mirrors rotate; remote default would help.
- The app-gateway headers `SettingsData.APP_HEADERS` (`X-Hdrezka-Android-App`,
  `X-Hdrezka-Android-App-Version`): the site renamed these once already and broke the app.
- `SettingsData.UPDATE_URL`: a GitHub Gist `app_config.json` used for self-update; Remote Config
  could replace or complement it.
- Default user agent (`R.string.default_useragent`), feature flags (e.g. Anubis solver on/off,
  TMDB enrichment on/off).
Settings in `SettingsData` are user prefs; Remote Config should supply *defaults*, not override an
explicit user choice (e.g. a user-set `ownProvider`).

## Environment notes

- Emulator AVD `Television_720p` (API 34): start with
  `~/Library/Android/sdk/emulator/emulator -avd Television_720p -no-snapshot-save -no-boot-anim`.
  The Play Store auto-updates WebView on it and kills the app mid-test; just relaunch.
- `adb` is at `~/Library/Android/sdk/platform-tools/adb` (not on PATH). Crashlytics debug logs:
  `adb shell setprop log.tag.FirebaseCrashlytics DEBUG`.
- Physical TV: `deploy-tv` skill; `tv.ip` is **not** set in `local.properties` yet (ask the user).
  The TV currently runs a build without Firebase config.
- No Firebase MCP / CLI here (no node/npx on PATH). The user is logged into the Firebase console
  in Chrome; the Claude-in-Chrome extension works for reading console pages.
- Known unrelated crash (good Crashlytics test case): TV nav drawer → «Главная» →
  `InflateException` in `lb_rows_fragment`, `NullPointerException` at
  `BaseGridView.onRtlPropertiesChanged` (Leanback `1.1.0-rc01` vs newer RecyclerView on API 34).
  Repro: open Settings from the drawer, then drawer → «Главная».

## Rules from the user / session

- User enters their own password when testing login; never type it.
- Never write the user's cookie values anywhere.
- Ask before downloads, installs of tools, and commits.
