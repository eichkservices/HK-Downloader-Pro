package com.example.apexdownloader.engine

import android.webkit.CookieManager
import android.webkit.WebStorage

/**
 * Local, on-device session helper backed strictly by Android's sandboxed CookieManager.
 *
 * Security guarantees:
 * - Never intercepts, logs, or stores passwords or form inputs.
 * - Never transmits session cookies to any external/remote server.
 * - Allows full user control via [clearAllSessions].
 */
object WebViewSessionManager {

    data class PlatformAuth(
        val id: String,
        val label: String,
        val loginUrl: String,
        val cookieOrigin: String,
        val authCookieKeys: List<String>
    )

    val supportedPlatforms = listOf(
        PlatformAuth(
            id = "youtube",
            label = "YouTube",
            loginUrl = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F",
            cookieOrigin = "https://www.youtube.com",
            authCookieKeys = listOf("LOGIN_INFO", "SAPISID", "__Secure-3PSID", "SID")
        ),
        PlatformAuth(
            id = "instagram",
            label = "Instagram",
            loginUrl = "https://www.instagram.com/accounts/login/",
            cookieOrigin = "https://www.instagram.com",
            authCookieKeys = listOf("sessionid")
        ),
        PlatformAuth(
            id = "facebook",
            label = "Facebook",
            loginUrl = "https://m.facebook.com/login/",
            cookieOrigin = "https://www.facebook.com",
            authCookieKeys = listOf("c_user", "xs")
        ),
        PlatformAuth(
            id = "tiktok",
            label = "TikTok",
            loginUrl = "https://www.tiktok.com/login",
            cookieOrigin = "https://www.tiktok.com",
            authCookieKeys = listOf("sessionid", "sid_tt")
        ),
        PlatformAuth(
            id = "twitter",
            label = "X / Twitter",
            loginUrl = "https://x.com/i/flow/login",
            cookieOrigin = "https://x.com",
            authCookieKeys = listOf("auth_token")
        )
    )

    fun getCookiesForUrl(url: String): String? {
        return try {
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun isPlatformSignedIn(platform: PlatformAuth): Boolean {
        val raw = getCookiesForUrl(platform.cookieOrigin) ?: return false
        val pairs = raw.split(";").map { it.trim() }
        return platform.authCookieKeys.any { key ->
            pairs.any { it.startsWith("$key=") && it.substringAfter("=").isNotBlank() }
        }
    }

    fun getSignedInStatusMap(): Map<String, Boolean> {
        return supportedPlatforms.associate { it.id to isPlatformSignedIn(it) }
    }

    fun flush() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {}
    }

    fun clearAllSessions(onDone: () -> Unit = {}) {
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies {
                cm.flush()
                try {
                    WebStorage.getInstance().deleteAllData()
                } catch (_: Exception) {}
                onDone()
            }
        } catch (_: Exception) {
            onDone()
        }
    }
}
