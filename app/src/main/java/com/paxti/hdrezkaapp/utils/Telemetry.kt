package com.paxti.hdrezkaapp.utils

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.crashlytics.CustomKeysAndValues
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.google.firebase.perf.FirebasePerformance
import com.google.firebase.perf.metrics.Trace
import com.paxti.hdrezkaapp.BuildConfig
import com.paxti.hdrezkaapp.objects.SettingsData
import com.paxti.hdrezkaapp.objects.UserData
import org.jsoup.HttpStatusException
import java.net.URI

/**
 * The only place that talks to Firebase Analytics / Crashlytics / Performance.
 *
 * Privacy rules for everything sent from here: no cookie values, no passwords or usernames,
 * no search text, and no URL with a query string (stream URLs carry tokens). Hosts and paths
 * only.
 */
object Telemetry {
    private const val TAG = "Telemetry"

    // Analytics limits: user property values ≤ 36 chars, event param string values ≤ 100.
    private const val MAX_USER_PROPERTY = 36
    private const val MAX_PARAM = 100
    // Perf limits: attribute values ≤ 100 chars, at most 5 custom attributes per trace
    // (device_type and build_type take two, so callers get three, outcome included).
    private const val MAX_TRACE_ATTRS = 5

    private var analytics: FirebaseAnalytics? = null
    private var appContext: Context? = null

    private val crashlytics: FirebaseCrashlytics?
        get() = try {
            FirebaseCrashlytics.getInstance()
        } catch (e: IllegalStateException) {
            // FirebaseApp not initialized (e.g. a build without google-services.json).
            // Telemetry must never take the app down.
            Log.w(TAG, "Crashlytics unavailable", e)
            null
        }

    fun init(context: Context) {
        appContext = context.applicationContext
        analytics = try {
            FirebaseAnalytics.getInstance(context.applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "Analytics unavailable", e)
            null
        }

        setTag("device_type", SettingsData.deviceType?.name ?: "UNSET")
        setTag("build_type", BuildConfig.BUILD_TYPE)
        crashlytics?.setCustomKey("version_code", BuildConfig.VERSION_CODE)
        refreshState()
    }

    /** Re-reads login state and provider host; call after either changes. */
    fun refreshState() {
        setTag("logged_in", (UserData.isLoggedIn == true).toString())
        setTag("provider_host", hostOf(SettingsData.provider) ?: "none")
    }

    /** Sets a Crashlytics custom key and the Analytics user property of the same name. */
    private fun setTag(name: String, value: String) {
        crashlytics?.setCustomKey(name, value)
        analytics?.setUserProperty(name, value.take(MAX_USER_PROPERTY))
    }

    fun event(name: String, vararg params: Pair<String, Any?>) {
        val a = analytics ?: return
        val bundle = Bundle()
        for ((key, value) in params) {
            when (value) {
                null -> {}
                is Int -> bundle.putLong(key, value.toLong())
                is Long -> bundle.putLong(key, value)
                is Boolean -> bundle.putString(key, value.toString())
                else -> bundle.putString(key, value.toString().take(MAX_PARAM))
            }
        }
        a.logEvent(name, bundle)
    }

    /** Manual screen tracking: the app is a single Activity, so fragments aren't seen automatically. */
    fun screen(screenClass: String) {
        event(
            FirebaseAnalytics.Event.SCREEN_VIEW,
            FirebaseAnalytics.Param.SCREEN_NAME to screenClass,
            FirebaseAnalytics.Param.SCREEN_CLASS to screenClass
        )
        crashlytics?.log("screen $screenClass")
    }

    fun hostOf(url: String?): String? = try {
        url?.let { URI(it.trim()).host }
    } catch (e: Exception) {
        null
    }

    /** `scheme://host/path`: drops the query string and fragment (stream URLs carry tokens there). */
    fun sanitizeUrl(url: String?): String {
        if (url.isNullOrEmpty()) return "none"
        return try {
            val u = URI(url.trim())
            if (u.host == null) stripQueries(url) else "${u.scheme}://${u.host}${u.rawPath ?: ""}"
        } catch (e: Exception) {
            stripQueries(url)
        }
    }

    /** Path only, with no host or query: the value for `url_path` keys. */
    fun pathOf(url: String?): String = try {
        url?.let { URI(it.trim()).rawPath }?.ifEmpty { "/" } ?: "none"
    } catch (e: Exception) {
        "invalid"
    }

    private val QUERY_IN_TEXT = Regex("""(https?://[^\s?#\]\[,;]+)[?#][^\s\]\[,;]*""")

    /** Removes query strings from every URL inside free text (exception messages often embed URLs). */
    fun stripQueries(text: String): String = QUERY_IN_TEXT.replace(text, "$1")

    private val URL_IN_TEXT = Regex("""(https?://[^/\s?#\]\[,;]+)[^\s\]\[,;]*""")

    /** Cuts every URL inside free text down to `scheme://host/…`, for URLs whose path carries a token (CDN streams). */
    fun stripPaths(text: String): String = URL_IN_TEXT.replace(text, "$1/…")

    /**
     * True when the device has no network, so a failure is expected and not worth reporting.
     * Can run a ping (see [ConnectionManager.isInternetAvailable]): never call on the main thread.
     */
    fun isOffline(): Boolean {
        val ctx = appContext ?: return false
        return try {
            !ConnectionManager.isInternetAvailable(ctx)
        } catch (e: Exception) {
            false
        }
    }

    /** A step in the request flow, attached to the next crash/non-fatal report. */
    fun breadcrumb(message: String) {
        crashlytics?.log(stripQueries(message))
    }

    /**
     * Records [e] as a non-fatal. The report gets a cleaned copy of the exception: same class
     * name and stack trace, so Crashlytics groups it by where it was thrown, but with query
     * strings removed from the message. [keys] attach to this report only.
     */
    fun nonFatal(e: Throwable, vararg keys: Pair<String, Any?>) = record(e, false, keys)

    /** Like [nonFatal], but URLs in messages keep only their host: use for stream/CDN failures. */
    fun nonFatalHostOnly(e: Throwable, vararg keys: Pair<String, Any?>) = record(e, true, keys)

    private fun record(e: Throwable, hostOnly: Boolean, keys: Array<out Pair<String, Any?>>) {
        val clean: (String) -> String = if (hostOnly) ::stripPaths else ::stripQueries
        val c = crashlytics ?: return
        val builder = CustomKeysAndValues.Builder()
        for ((key, value) in keys) {
            when (value) {
                null -> {}
                is Boolean -> builder.putBoolean(key, value)
                is Int -> builder.putInt(key, value)
                is Long -> builder.putLong(key, value)
                else -> builder.putString(key, clean(value.toString()))
            }
        }
        c.recordException(SanitizedException.of(e, clean), builder.build())
    }

    /**
     * Stand-in for an exception whose message may carry URLs with tokens. Its message starts with
     * the original class name (shown as the issue subtitle), and it keeps the original stack
     * trace, so issues are grouped by where the original was thrown. The cause chain is
     * cleaned the same way.
     */
    private class SanitizedException(message: String, cause: Throwable?) : Exception(message, cause) {
        companion object {
            fun of(e: Throwable, clean: (String) -> String, depth: Int = 0): Throwable {
                val msg = e.message
                // Nothing to clean: report the original, untouched.
                val causeClean = e.cause?.takeIf { depth < 5 }?.let { of(it, clean, depth + 1) }
                if ((msg == null || clean(msg) == msg) && causeClean === e.cause && e !is HttpStatusException) {
                    return e
                }
                val text = buildString {
                    append(e.javaClass.name)
                    if (e is HttpStatusException) append(" ").append(e.statusCode).append(" ").append(pathOf(e.url))
                    if (msg != null) append(": ").append(clean(msg))
                }
                return SanitizedException(text, causeClean).also { it.stackTrace = e.stackTrace }
            }
        }
    }

    // ---- Performance Monitoring ----

    /**
     * A running custom trace. Every call is safe when Perf is unavailable (null trace), so
     * timing code never changes app behaviour. Attribute values follow the privacy rules
     * above: no URLs, titles or search text.
     */
    class Span internal constructor(private val trace: Trace?) {
        private var stopped = false

        fun attr(key: String, value: Any?) {
            if (value == null) return
            try {
                if ((trace?.attributes?.size ?: MAX_TRACE_ATTRS) < MAX_TRACE_ATTRS || trace?.getAttribute(key) != null) {
                    trace?.putAttribute(key, value.toString().take(MAX_PARAM))
                }
            } catch (e: Exception) {
                Log.w(TAG, "trace attribute $key", e)
            }
        }

        fun metric(name: String, value: Long) {
            try {
                trace?.putMetric(name, value)
            } catch (e: Exception) {
                Log.w(TAG, "trace metric $name", e)
            }
        }

        /** Stops the trace once; later calls do nothing. [outcome] is e.g. ok / error / abandoned. */
        fun stop(outcome: String) {
            if (stopped) return
            stopped = true
            attr("outcome", outcome)
            try {
                trace?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "trace stop", e)
            }
        }
    }

    /** Starts a custom trace for spans that end in a callback (e.g. the player); stop it with [Span.stop]. */
    fun startTrace(name: String, vararg attrs: Pair<String, Any?>): Span {
        val trace = try {
            FirebasePerformance.getInstance().newTrace(name).also { t ->
                t.putAttribute("device_type", SettingsData.deviceType?.name ?: "UNSET")
                t.putAttribute("build_type", BuildConfig.BUILD_TYPE)
                t.start()
            }
        } catch (e: Exception) {
            // FirebaseApp not initialized, or Perf missing: run untimed.
            Log.w(TAG, "Performance unavailable", e)
            null
        }
        return Span(trace).also { span -> for ((k, v) in attrs) span.attr(k, v) }
    }

    /** Times [block] as custom trace [name]; `outcome` is ok, or error when it throws (the exception is rethrown). */
    inline fun <T> trace(name: String, vararg attrs: Pair<String, Any?>, block: (Span) -> T): T {
        val span = startTrace(name, *attrs)
        // Track failure rather than success: a non-local `return` from [block] must count as ok.
        var failed = false
        try {
            return block(span)
        } catch (e: Throwable) {
            failed = true
            throw e
        } finally {
            span.stop(if (failed) "error" else "ok")
        }
    }
}
