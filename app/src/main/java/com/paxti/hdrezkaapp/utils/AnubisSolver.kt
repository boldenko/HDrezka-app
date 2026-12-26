package com.paxti.hdrezkaapp.utils

import android.util.Log
import android.webkit.CookieManager
import com.paxti.hdrezkaapp.objects.SettingsData
import org.json.JSONObject
import org.jsoup.Connection
import org.jsoup.Jsoup
import java.net.URI
import java.security.MessageDigest

/**
 * Handles the Anubis (https://github.com/TecharoHQ/anubis) proof-of-work anti-bot
 * gateway that the HDrezka mirrors put in front of their HTML.
 *
 * A plain Jsoup GET can't execute the challenge's JavaScript, so it receives the
 * "Проверяем, что вы не бот!" interstitial instead of the real page. This class
 * detects that page, solves the PoW natively (a trivial SHA-256 nonce search at
 * the low difficulties the site uses), hits the pass-challenge endpoint to obtain
 * the `techaro.lol-anubis-auth` clearance cookie, and persists it into the Android
 * CookieManager so every subsequent request (Jsoup and WebView) carries it.
 *
 * The client algorithm is mirrored from Anubis web/js (v1.25): the value hashed is
 * `challenge.randomData + nonce`, difficulty counts leading zero HEX nibbles, and
 * the hex digest is submitted as `response`.
 */
object AnubisSolver {
    private const val TAG = "AnubisSolver"
    private const val PASS_PATH = "/.within.website/x/cmd/anubis/api/pass-challenge"
    private const val MAX_ITERATIONS = 20_000_000L
    private const val AUTH_COOKIE = "techaro.lol-anubis-auth"

    /** True when the response body is an Anubis challenge page rather than real content. */
    fun isChallenge(html: String?): Boolean {
        return html != null && html.contains("anubis_challenge")
    }

    /**
     * Solves the challenge described by [challengeResponse] and returns the full cookie
     * map (session cookies + clearance) to replay the original request with, or null if
     * the page couldn't be solved. Also persists the cookies into the Android
     * CookieManager for the request's origin.
     *
     * @param originUrl the URL that returned the challenge (used as `redir`).
     */
    fun solve(originUrl: String, challengeResponse: Connection.Response): Map<String, String>? {
        return try {
            val doc = challengeResponse.parse()
            val challengeJson = doc.getElementById("anubis_challenge")?.data() ?: return null
            val basePrefix = doc.getElementById("anubis_base_prefix")
                ?.data()?.trim()?.removeSurrounding("\"") ?: ""

            val root = JSONObject(challengeJson)
            val difficulty = root.getJSONObject("rules").getInt("difficulty")
            val challenge = root.getJSONObject("challenge")
            val randomData = challenge.getString("randomData")
            val id = challenge.getString("id")

            val t0 = System.currentTimeMillis()
            Telemetry.breadcrumb("anubis: challenge on ${Telemetry.sanitizeUrl(originUrl)} (difficulty=$difficulty)")
            val solved = solvePow(randomData, difficulty) ?: run {
                Log.w(TAG, "PoW not found within limit (difficulty=$difficulty)")
                Telemetry.nonFatal(IllegalStateException("Anubis PoW not found within limit"),
                    "stage" to "anubis", "difficulty" to difficulty, "url_host" to Telemetry.hostOf(originUrl))
                return null
            }
            val elapsed = System.currentTimeMillis() - t0

            val uri = URI(originUrl)
            val origin = "${uri.scheme}://${uri.authority}"

            // Carry the challenge-page session cookies (PHPSESSID, cookie-verification)
            // into the pass-challenge request; Anubis binds the challenge to them.
            val sessionCookies = challengeResponse.cookies()

            val passResponse = Jsoup.connect(origin + basePrefix + PASS_PATH)
                .userAgent(SettingsData.mobileUserAgent)
                .headers(SettingsData.APP_HEADERS)
                .cookies(sessionCookies)
                .data("id", id)
                .data("response", solved.first)
                .data("nonce", solved.second.toString())
                .data("redir", originUrl)
                .data("elapsedTime", elapsed.toString())
                .method(Connection.Method.GET)
                .followRedirects(false)
                .ignoreHttpErrors(true)
                .ignoreContentType(true)
                .timeout(30000)
                .execute()

            val cookies = HashMap<String, String>()
            cookies.putAll(sessionCookies)
            cookies.putAll(passResponse.cookies())

            // The real cookie name carries a hash suffix (techaro.lol-anubis-auth-<hash>).
            if (cookies.keys.none { it.startsWith(AUTH_COOKIE) }) {
                Log.w(TAG, "pass-challenge returned no $AUTH_COOKIE cookie (status=${passResponse.statusCode()})")
                // Cookie names only, never values.
                Telemetry.nonFatal(IllegalStateException("Anubis pass-challenge returned no auth cookie"),
                    "stage" to "anubis", "http_status" to passResponse.statusCode(),
                    "url_host" to uri.host, "cookie_names" to cookies.keys.sorted().joinToString(","))
            } else {
                Telemetry.breadcrumb("anubis: cleared for ${uri.host} in ${elapsed}ms")
            }

            persistCookies(origin, cookies)
            Log.d(TAG, "Anubis cleared for $origin in ${elapsed}ms (nonce=${solved.second})")
            cookies
        } catch (e: Exception) {
            Log.w(TAG, "Failed to solve Anubis challenge for ${Telemetry.sanitizeUrl(originUrl)}", e)
            Telemetry.nonFatal(e, "stage" to "anubis", "url_host" to Telemetry.hostOf(originUrl))
            null
        }
    }

    /**
     * Finds a nonce such that hex(SHA-256(data + nonce)) starts with [difficulty]
     * zero nibbles. Returns the hex digest ("response") and the winning nonce.
     */
    private fun solvePow(data: String, difficulty: Int): Pair<String, Long>? {
        val digest = MessageDigest.getInstance("SHA-256")
        val target = "0".repeat(difficulty)
        var nonce = 0L
        while (nonce < MAX_ITERATIONS) {
            digest.reset()
            val hash = digest.digest((data + nonce).toByteArray(Charsets.UTF_8))
            val hex = toHex(hash)
            if (hex.startsWith(target)) {
                return Pair(hex, nonce)
            }
            nonce++
        }
        return null
    }

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private fun persistCookies(origin: String, cookies: Map<String, String>) {
        try {
            val cm = CookieManager.getInstance()
            for ((name, value) in cookies) {
                cm.setCookie(origin, "$name=$value; path=/")
            }
            cm.flush()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist Anubis cookies", e)
        }
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
