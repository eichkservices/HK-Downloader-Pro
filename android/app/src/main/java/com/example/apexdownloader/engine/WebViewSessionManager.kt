package com.example.apexdownloader.engine

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import java.io.File
import java.net.URI
import java.util.UUID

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

    /**
     * Exports the user's own local WebView session cookies for [targetUrl] to a short-lived
     * app-private Netscape cookies.txt file so on-device yt-dlp can honor the user's signed-in
     * session. Callers MUST delete the returned file in a `finally` block.
     *
     * Never logs or transmits cookies off-device.
     */
    fun exportTempNetscapeCookiesForUrl(context: Context, targetUrl: String): File? {
        return try {
            val host = (URI(targetUrl).host ?: return null).lowercase()
            val platform = supportedPlatforms.firstOrNull { p ->
                val pHost = (URI(p.cookieOrigin).host ?: "").removePrefix("www.").lowercase()
                host == pHost || host.endsWith(".$pHost") ||
                    (p.id == "youtube" && (host.contains("youtu.be") || host.contains("youtube.com"))) ||
                    (p.id == "twitter" && (host.contains("twitter.com") || host.contains("x.com")))
            } ?: return null

            if (!isPlatformSignedIn(platform)) return null
            val raw = getCookiesForUrl(platform.cookieOrigin) ?: return null
            val domain = "." + (URI(platform.cookieOrigin).host ?: return null).removePrefix("www.")
            val expiry = (System.currentTimeMillis() / 1000L) + 3600L * 24L * 30L

            val sb = StringBuilder("# Netscape HTTP Cookie File\n")
            for (part in raw.split(";")) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val name = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (name.isEmpty()) continue
                // domain \t includeSubdomains \t path \t secure \t expiration \t name \t value
                sb.append("$domain\tTRUE\t/\tTRUE\t$expiry\t$name\t$value\n")
            }

            // Store in noBackupFilesDir (not cacheDir) so Android's low-storage cache trimmer
            // never deletes the cookie file while yt-dlp is still running or closing.
            // Callers always delete this file in a finally block right after yt-dlp exits.
            val dir = File(context.noBackupFilesDir, "hk_cookies").apply { if (!exists()) mkdirs() }
            val file = File(dir, "ck_${UUID.randomUUID().toString().replace("-", "")}.txt")
            file.writeText(sb.toString())
            file
        } catch (_: Throwable) {
            null
        }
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
