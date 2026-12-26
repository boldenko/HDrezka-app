package com.paxti.hdrezkaapp.utils

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.paxti.hdrezkaapp.BuildConfig
import com.paxti.hdrezkaapp.objects.SettingsData
import com.paxti.hdrezkaapp.objects.UserData
import java.net.URI

/**
 * The only place that talks to Firebase Analytics / Crashlytics.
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

    private var analytics: FirebaseAnalytics? = null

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
}
