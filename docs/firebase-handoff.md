# Firebase work — handoff for the next agent

Written 2026-12-25 at the end of the auth-restoration session. Read this, then
`docs/auth-restoration-findings.md` for the networking background. CLAUDE.md is partly stale
(toolchain is AGP 8.13.2 / Gradle 8.13 / Kotlin 2.3.21; Room past v1; Ember TV UI; the "remove the
Firebase plugins to compile" advice no longer applies).

## Goal (from the user)

1. **Remote Config**: add it and decide what goes into it.
2. **Basic errors in logs**: errors that are swallowed today should show up somewhere visible
   (Crashlytics non-fatals / logs / breadcrumbs).
3. **Connect Firebase** properly: Analytics etc. are wired as dependencies but effectively unused.
4. **Performance insights**: Firebase Performance Monitoring.

## State of the repo right now (all uncommitted, branch `fixes`)

The user hasn't yet decided how to commit. Two logical groups are mixed in the working tree:

- **Auth fix** (verified on emulator; see `docs/auth-restoration-findings.md`): `SettingsData`
  (`APP_HEADERS`), `BaseModel` (`persistCookies`, headers), `UserModel`, `UserData`,
  `CookieStorage`, `AnubisSolver`, `PlayerWebViewClient`, `FilmFragment`.
- **Firebase fix**: root `build.gradle` (plugin bumps below), `ExceptionHelper.kt` (TEMP guard
  removed). Plus `app/build.gradle` + `app/release/output-metadata.json` (version bump to 2.3.2 /
  47, user's own change from before the session).

Ask the user before committing; don't fold the groups into one commit.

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

## Current error handling (task 2 context)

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
