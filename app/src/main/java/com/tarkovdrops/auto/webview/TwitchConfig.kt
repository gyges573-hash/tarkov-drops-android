package com.tarkovdrops.auto.webview

import android.webkit.CookieManager

object TwitchConfig {
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    const val TWITCH_BASE_URL = "https://www.twitch.tv"
    const val TWITCH_LOGIN_URL = "https://www.twitch.tv/login"
    const val TWITCH_INVENTORY_URL = "https://www.twitch.tv/drops/inventory"
    const val TWITCH_CAMPAIGNS_URL = "https://www.twitch.tv/drops/campaigns"
    const val TWITCH_CONNECTIONS_URL = "https://www.twitch.tv/settings/connections"
    const val BSG_PROFILE_URL = "https://profile.tarkov.com/profile"

    // Twitch canonical DropsEnabled tag ID
    private const val DROPS_TAG_QUERY = "?tl=c2542d6d-cd10-4532-919b-3d19f30a768b"

    const val TARKOV_DROPS_DIRECTORY_URL =
        "https://www.twitch.tv/directory/category/escape-from-tarkov$DROPS_TAG_QUERY"

    const val TARKOV_DIRECTORY_FALLBACK_URL =
        "https://www.twitch.tv/directory/category/escape-from-tarkov"

    const val ARENA_DROPS_DIRECTORY_URL =
        "https://www.twitch.tv/directory/category/escape-from-tarkov-arena$DROPS_TAG_QUERY"

    const val ARENA_DIRECTORY_FALLBACK_URL =
        "https://www.twitch.tv/directory/category/escape-from-tarkov-arena"

    fun channelUrl(login: String): String =
        "$TWITCH_BASE_URL/${login.trim().lowercase()}"

    private fun combinedTwitchCookies(): String {
        val cm = CookieManager.getInstance()
        val www = cm.getCookie(TWITCH_BASE_URL) ?: ""
        val mobile = cm.getCookie("https://m.twitch.tv") ?: ""
        return "$www; $mobile"
    }

    fun isLoggedIn(): Boolean {
        val cookies = combinedTwitchCookies()
        return cookies.split(";").any { part ->
            val trimmed = part.trim()
            trimmed.startsWith("auth-token=") && trimmed.length > "auth-token=".length + 5
        }
    }

    fun loggedInUsername(): String? {
        val cookies = combinedTwitchCookies()
        return cookies.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("login=") || it.startsWith("name=") }
            ?.substringAfter("=")
            ?.takeIf { it.isNotBlank() }
    }
}
