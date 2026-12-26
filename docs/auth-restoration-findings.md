# Auth restoration — findings & plan

Status as of 2026-12-26. Investigation done against the live mirror `https://hdrezka-home.tv`
using a logged-in Chrome session and replayed `curl` requests. **No cookie values are recorded
here on purpose** — they are live account credentials.

## TL;DR

- The site's login contract is **unchanged**. `dle_user_id` + `dle_password` (+ a valid Anubis
  clearance cookie) is still sufficient to be authenticated.
- What breaks the app is the **Anubis anti-bot gate**: any request without the clearance cookie —
  including the login POST — gets the "Проверяем, что вы не бот!" HTML instead of content/JSON.
- Secondary bugs: cookies are restored onto the wrong host after restart (redirecting default
  mirror), the login error payload changed shape, and `CookieStorage.getCookie` NPEs.

## Login contract (from the site's own JS, `/j/script.<n>.js`, `sof.home.bindSubmitLogin`)

```
POST {provider}/ajax/login/          (plain jQuery $.ajax, form-encoded, dataType json)
login_name=<login>&login_password=<pw>&login_not_save=0|1
→ {"success":true}                                       → site reloads the page
→ {"success":false,"message":{"email":"Введен неверный email или пароль"}}
```

**Change vs. app code:** `message` is now an **object** (field → text), not a string.
`UserModel.login` does `jsonObject.getString("message")`, which would surface raw JSON. Parse
it as: string if string, else join the object's values.

## Cookies (all `domain=.hdrezka-home.tv; path=/; HttpOnly` unless noted)

| Cookie | Role |
|---|---|
| `dle_user_id`, `dle_password` | **The auth pair.** Sufficient on their own (with Anubis). ~400 day expiry. |
| `PHPSESSID` | Session. Server re-issues it on many responses (sometimes host-only, no `domain=` — two same-named cookies can coexist). |
| `dle_user_token`, `dle_user_taken`, `device_rzk_id`, `rzk_last_refresh`, `dle_newpm` | Newer cookies. **Server mints them itself** once it sees a valid id+password; client does not need to synthesize them. |
| `techaro.lol-anubis-auth-<hash>`, `techaro.lol-anubis-cookie-verification-<hash>` | Anubis clearance. **Host-only** (`hdrezka-home.tv`, no leading dot), `Secure; SameSite=Lax`. Name now carries a suffix (`-d82da6a5` at time of writing). Clearance JWT lifetime = **30 days**. |

## Replay matrix (Anubis cookies included unless stated)

| Cookies sent | Result |
|---|---|
| Anubis only | guest |
| `dle_user_id` + `dle_password` | **authed** |
| + any of `PHPSESSID` / `dle_user_token` / `device_rzk_id` | authed |
| everything except `dle_password` | authed (session/token carry it) |
| `dle_user_token` + `device_rzk_id`, no user id | guest — server **deletes** auth cookies |
| `dle_user_id` + `dle_password`, **no Anubis** | **Anubis challenge page** |
| login POST with Anubis, dummy creds | proper JSON error (see above) |

Authed signals:
- Response header **`x-premium-user: 1`** on authed requests (absent for guest). Note: the test
  account is premium — a free account may not get this header; verify.
- HTML contains a `/logout/` link (fallback signal).

Guest responses actively send `dle_user_id=deleted; dle_password=deleted; dle_hash=deleted;
Max-Age=0`. Persisting response cookies through `CookieManager` handles that correctly, but
never treat `deleted` as a real value.

## Bugs in the app (current code)

1. **Login not Anubis-aware** — `UserModel.login` POSTs via `getJsoup(...).execute()` and parses
   the body as JSON. On a fresh install / expired clearance it receives the challenge page →
   `JSONException`. Only `FilmModel` uses `BaseModel.getChecked()`.
2. **Wrong host after restart** — default provider `https://hdrzk.org` 301s to
   `hdrezka-home.tv`. `BaseModel.resolveProvider()` pins the live host **in memory only**.
   `MainActivity.initCreate` calls `UserData.init` (which reads/restores cookies against
   `SettingsData.provider`) **before** any resolve → cookies restored onto `hdrzk.org`, requests go
   to `hdrezka-home.tv` without them. No `CookieManager.flush()` after `setCookie` either.
3. **`CookieStorage.getCookie` NPE** when the host has no cookies (`getCookie()` returns null into a
   non-null `String`), and it matches names with `contains` (`dle_user_id` vs similar names).
4. **Response cookies never persisted** except at login; per-model hand-built `Cookie` headers
   (`SearchModel`, `NewestFilmsModel`, `BookmarksModel`, `CommentsModel`, `UserModel`) override
   `getJsoup`'s header.
5. `AnubisSolver.AUTH_COOKIE` = `techaro.lol-anubis-auth` — the real name now has a hash suffix.
   Only affects a warning log (cookies are persisted wholesale), but should match by prefix.

## Fix plan

1. `UserModel.login`: warm up (GET provider home via `getChecked()` so clearance + `PHPSESSID`
   exist) → POST `/ajax/login/` → if the body is an Anubis challenge, solve and retry once →
   persist **all** response cookies into `CookieManager` for the live host → `flush()` → verify
   (header `x-premium-user` or `/logout/` link). Parse the new `message` object.
2. Make the Anubis check/retry available to every request path (not only `FilmModel`), and
   persist `Set-Cookie` from responses centrally in `BaseModel`; drop per-model `Cookie` headers.
3. Startup: resolve the live provider before `UserData.init` restores cookies; restore onto the
   live host. Fix `CookieStorage.getCookie` null-safety + exact-name matching.
4. Optional: WebView-based login that harvests cookies — resilient to future login-form changes.

## APK finding: app gateway on `hdrzk.org` (2026-12-26)

Static analysis of upstream fork `com.falcofemoralis.hdrezkaapp` 2.2.5 (vc 45): **no Anubis code**.
Instead every request (Jsoup, WebView `loadUrl`, injected `$.ajaxSetup`) sends:

```
X-Hdrezka-Android-App: 1
X-Hdrezka-Android-App-Version: 2.2.5
```

Our app sends `X-App-Hdrezka-App: 1` (`SettingsData.APP_HEADER`) — a **different, now-unrecognized
name**. Fork default mirror is `hdrzk.org` (fallback `hdrezka.ag`); update JSON from
`https://api.hdrezka.tech/get.hdrezka_android_app_updates`. Login flow otherwise identical to ours.

curl verification (no cookies unless stated):

| Request | Result |
|---|---|
| `hdrezka-home.tv/` with any header combo | Anubis challenge — headers do **not** bypass it there |
| `hdrzk.org/` no headers, or our `X-App-Hdrezka-App` | **403**, empty (Express gateway) |
| `hdrzk.org/` with `X-Hdrezka-Android-App: 1` only | 403 |
| `hdrzk.org/` with both fork headers (version value arbitrary: 2.2.5 / 2.3.2 / 9.9.9) | **200, real HTML, no Anubis** |
| `hdrzk.org` `/films/`, `engine/ajax/search.php`, `engine/ajax/quick_content.php`, `ajax/get_cdn_series/` (fork headers) | 200 |
| `hdrzk.org/ajax/login/` (fork headers, dummy creds) | proper JSON error; cookies scoped `domain=.hdrzk.org` |
| `hdrzk.org` **film/series detail pages** (fork headers, even with PHPSESSID jar, Referer, other UAs) | **403** |

Interpretation: `hdrzk.org` is an app-only gateway keyed on the two headers (version presence
checked, value not). Detail pages 403 for a guest — **hypothesis: they require a logged-in
session** through the gateway. Unverified: needs a real login via `hdrzk.org/ajax/login/` (user
enters own password on device) and then a detail-page fetch.

Likely history: the old app worked because `hdrzk.org` honored `X-App-Hdrezka-App`; the gateway
renamed the header, our requests got 403/redirected, and the Anubis solver was added as a
workaround against `hdrezka-home.tv`.

## Fix implemented & verified (2026-12-25, emulator `Television_720p`, API 34)

Changes: `SettingsData.APP_HEADERS` (`X-Hdrezka-Android-App: 1` + `X-Hdrezka-Android-App-Version:
<versionName>`) sent from `BaseModel.getJsoup`, the redirect probe, `AnubisSolver`, the WebView
player `loadUrl` calls and its injected `$.ajaxSetup`; `UserModel.login` tolerates non-JSON /
Anubis responses, persists **all** `Set-Cookie` headers via new `BaseModel.persistCookies`
(+ `flush()`), parses the new `message` object; `CookieStorage.getCookie` null-safe + exact match.

Verified on the emulator (provider pref was `hdrezka.ag`, which behaves like `hdrzk.org`):
- Guest: home loads; film page 403 (as predicted).
- Login: `Login ok via hdrezka.ag; premium header=1`; settings shows «Выйти».
- After a process restart: still logged in; film detail page loads; grid shows account watch
  progress badges; quality list includes premium 1080p Ultra/2K/4K; episode playback works.
- **Hypothesis confirmed:** the app gateway serves detail pages only to logged-in sessions.

Unrelated pre-existing crash seen: opening «Главная» from the TV nav drawer →
`InflateException` in `lb_rows_fragment` / `NullPointerException` in
`BaseGridView.onRtlPropertiesChanged` (Leanback 1.1.0-rc01 vs newer RecyclerView on API 34).

Follow-ups: guest users can't open detail pages at all on the gateway (show a "log in" prompt
instead of a generic error?); `AnubisSolver` is now only a fallback for browser mirrors.

## Open question / next step (resolved — kept for history)

User has an APK of another HDrezka client (a fork of the original this app derives from).
Inspect it **statically** (never install/run) to answer:
- Does it avoid the Anubis challenge entirely (whitelisted User-Agent, custom header such as
  `X-App-Hdrezka-App` with a specific value, or a dedicated path/API)? If yes, mimicking that is
  simpler than solving PoW on-device.
- Does it use a mobile/JSON API instead of HTML scraping?
- Login endpoint, headers (UA, Referer), cookie persistence and auth-check approach.

## Other notes

- `/ajax/get_cdn_tiles/0/{id}/?t=<ts>` (GET) serves seek-preview storyboard tiles
  (`x-powered-by: Express`, separate service). The app does not use it; relevant if TV seek
  thumbnails break.
- Browser sends `Referer: <film page>` and `sec-fetch-*` on AJAX; the app sends no Referer —
  a likely next thing for the site to enforce.
