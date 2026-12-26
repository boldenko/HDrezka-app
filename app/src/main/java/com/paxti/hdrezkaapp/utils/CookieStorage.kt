package com.paxti.hdrezkaapp.utils

import android.webkit.CookieManager

object CookieStorage {
    /** Value of cookie [cookieName] stored for [siteName], or null if absent. Matches the name exactly. */
    fun getCookie(siteName: String?, cookieName: String?): String? {
        if (siteName == null || cookieName == null) return null
        val cookies: String = CookieManager.getInstance().getCookie(siteName) ?: return null
        for (pair in cookies.split(";")) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            if (pair.substring(0, idx).trim() == cookieName) {
                return pair.substring(idx + 1).trim()
            }
        }
        return null
    }
}
