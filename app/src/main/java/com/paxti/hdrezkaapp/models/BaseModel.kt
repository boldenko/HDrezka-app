package com.paxti.hdrezkaapp.models

import android.webkit.CookieManager
import android.util.Log
import com.paxti.hdrezkaapp.objects.SettingsData
import com.paxti.hdrezkaapp.utils.AnubisSolver
import com.paxti.hdrezkaapp.utils.Telemetry
import org.jsoup.Connection
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI

object BaseModel {
    private const val TAG = "BaseModel"

    // The configured provider value we have already resolved redirects for. Null until
    // the first probe. Guarded together with the provider it produced so a settings change
    // forces a fresh resolve.
    @Volatile
    private var resolvedFor: String? = null

    fun getJsoup(link: String?): Connection {
        var cleanLink = link?.replace(" ", "")?.replace("\n", "")

        // The provider mirror frequently 301-redirects to a live domain (e.g.
        // hdrezka.ag -> hdrezka-home.tv). GET scrapes follow that transparently, but AJAX
        // POSTs (get_stream, get_cdn_series, ...) lose their form body when Jsoup downgrades
        // a redirected POST to GET, and the Anubis clearance cookie is bound to the final
        // domain. Resolve the redirect once, pin SettingsData.provider to the live host, and
        // retarget this (already-built) link so every request hits the domain that answers.
        if (cleanLink != null) {
            val before = SettingsData.provider
            resolveProvider()
            val after = SettingsData.provider
            if (before != null && after != null && before != after && cleanLink.startsWith(before)) {
                cleanLink = after + cleanLink.substring(before.length)
            }
        }

        val connection = Jsoup.connect(cleanLink)
            .userAgent(SettingsData.mobileUserAgent)
            .ignoreContentType(true)
            //.ignoreHttpErrors(true)
            //.followRedirects(false)
            .timeout(30000)
            .headers(SettingsData.APP_HEADERS)

        // Carry any stored cookies (incl. the Anubis clearance cookie) for this host so
        // that, once a challenge has been solved, subsequent requests stay authorized.
        if (cleanLink != null) {
            val cookie = try {
                CookieManager.getInstance().getCookie(cleanLink)
            } catch (e: Exception) {
                null
            }
            if (!cookie.isNullOrEmpty()) {
                connection.header("Cookie", cookie)
            }
        }

        return connection
    }

    /**
     * Follows the provider's redirect chain once (without downloading page bodies) and pins
     * [SettingsData.provider] to the final host, so subsequent `provider + path` requests —
     * especially AJAX POSTs — target the domain that actually serves content instead of a
     * redirecting mirror. Cached per configured provider value; a no-op after the first probe
     * and whenever the provider already points at its live host. The in-memory provider is
     * updated only (the user's configured `ownProvider` pref is untouched), so it re-resolves
     * on next launch if the mirror rotates again.
     */
    private fun resolveProvider() {
        val current = SettingsData.provider ?: return
        if (resolvedFor == current) return

        try {
            var url = current
            var hops = 0
            while (hops < 5) {
                val response = Jsoup.connect(url)
                    .userAgent(SettingsData.mobileUserAgent)
                    .headers(SettingsData.APP_HEADERS)
                    .followRedirects(false)
                    .ignoreContentType(true)
                    .ignoreHttpErrors(true)
                    .timeout(30000)
                    .method(Connection.Method.GET)
                    .execute()

                if (response.statusCode() !in 300..399) break
                val location = response.header("Location")
                if (location.isNullOrEmpty()) break

                url = if (location.startsWith("http")) {
                    location
                } else {
                    val u = URI(url)
                    "${u.scheme}://${u.authority}" + if (location.startsWith("/")) location else "/$location"
                }
                hops++
            }

            val u = URI(url)
            val base = "${u.scheme}://${u.authority}"
            if (base != current) {
                Log.d(TAG, "Provider $current resolves to $base; pinning for this session")
                SettingsData.provider = base
                Telemetry.breadcrumb("provider: ${Telemetry.hostOf(current)} pinned to ${u.host}")
                Telemetry.refreshState()
            }
            // Mark the live host as resolved too, so the next call (which now reads the pinned
            // provider) short-circuits instead of probing again.
            resolvedFor = SettingsData.provider
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve provider redirect for $current", e)
            if (!Telemetry.isOffline()) {
                Telemetry.nonFatal(e, "stage" to "resolve_provider", "provider_host" to Telemetry.hostOf(current))
            }
        }
    }

    /**
     * Stores every `Set-Cookie` header of [response] in the Android [CookieManager] for the URL
     * that actually answered, then flushes to disk. The raw header is handed over as-is so the
     * cookie's own domain/path/expiry are honored (including `Max-Age=0` deletions the site sends
     * to guests), and so it is shared with the WebView player.
     */
    fun persistCookies(response: Connection.Response) {
        val setCookies = response.headers("Set-Cookie")
        if (setCookies.isEmpty()) return
        val cm = CookieManager.getInstance()
        val url = response.url().toString()
        for (header in setCookies) {
            cm.setCookie(url, header)
        }
        cm.flush()
    }

    /**
     * Executes a GET, transparently clearing an Anubis proof-of-work challenge and
     * retrying once if the site answers with the anti-bot interstitial instead of
     * real content. Use this for HTML page scrapes that can be gated by Anubis.
     */
    fun Connection.getChecked(): Document {
        var response = this.method(Connection.Method.GET).execute()
        if (AnubisSolver.isChallenge(response.body())) {
            val cookies = AnubisSolver.solve(this.request().url().toString(), response)
            if (cookies != null) {
                // Override the Cookie header deterministically (a caller may already have
                // set one) so the retry carries the freshly obtained clearance cookie.
                val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                response = this.header("Cookie", cookieHeader).method(Connection.Method.GET).execute()
            }
        }
        return response.parse()
    }
}
