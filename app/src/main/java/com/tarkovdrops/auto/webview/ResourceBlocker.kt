package com.tarkovdrops.auto.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-allocation-friendly HTTP resource blocker for Twitch background WebViews.
 * Blocks emotes, badges, avatars, thumbnails, fonts, extensions, and analytics
 * while strictly whitelisting Twitch video HLS, GQL, Spade watch-time, and auth hosts.
 */
object ResourceBlocker {

    private val emptyBytes = ByteArray(0)
    private val blockedCount = AtomicLong(0L)

    fun totalBlocked(): Long = blockedCount.get()
    fun resetStats() = blockedCount.set(0L)

    // Hosts strictly required for Twitch login, GQL, Drops, Spade watch-time, and HLS video
    private val criticalHostSuffixes = arrayOf(
        "gql.twitch.tv",
        "usher.ttvnw.net",
        "hls.ttvnw.net",
        "ttvnw.net",
        "spade.twitch.tv",
        "countess.twitch.tv",
        "pubsub-edge.twitch.tv",
        "hermes.twitch.tv",
        "passport.twitch.tv",
        "id.twitch.tv",
        "static.twitchcdn.net",
        "assets.twitch.tv"
    )

    // Third-party trackers, ads, extensions, Chromecast SDK, and telemetry safe to drop completely
    private val blockedHostSubstrings = arrayOf(
        "ext-twitch.tv",
        "doubleclick.net",
        "googlesyndication.com",
        "google-analytics.com",
        "googletagmanager.com",
        "scorecardresearch.com",
        "imrworldwide.com",
        "amazon-adsystem.com",
        "branch.io",
        "sentry.io",
        "cookielaw.org",
        "onetrust.com",
        "bttv.net",
        "7tv.app",
        "frankerfacez.com",
        "collector.github.com",
        "gstatic.com",
        "vod-secure.twitch.tv"
    )

    // Heavy Twitch static-cdn paths (emotes, badges, avatars, thumbnails, panels, bits)
    private val blockedCdnPathPrefixes = arrayOf(
        "/emoticons/",
        "/badges/",
        "/jtv_user_pictures/",
        "/previews-ttv/",
        "/ttv-boxart/",
        "/jtv_user_panel_images/",
        "/bits/",
        "/cheermotes/",
        "/channel-points-icons/",
        "/predictions/",
        "/custom-reward-images/",
        "/user-default-pictures-uv/"
    )

    private val blockedExtensions = arrayOf(
        ".woff", ".woff2", ".ttf", ".otf", ".eot",
        ".png", ".jpg", ".jpeg", ".webp", ".gif", ".avif", ".ico", ".svg"
    )

    fun shouldBlock(request: WebResourceRequest?, allowPreviewImages: Boolean): WebResourceResponse? {
        val uri: Uri = request?.url ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val path = uri.path?.lowercase(Locale.ROOT) ?: ""
        return if (shouldBlockHostPath(host, path, allowPreviewImages)) emptyOkResponse() else null
    }

    internal fun shouldBlockUrl(rawUrl: String, allowPreviewImages: Boolean): Boolean {
        val parsed = try {
            java.net.URI(rawUrl)
        } catch (_: Exception) {
            return false
        }
        val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
        val path = parsed.path?.lowercase(Locale.ROOT) ?: ""
        return shouldBlockHostPath(host, path, allowPreviewImages)
    }

    private fun shouldBlockHostPath(
        host: String,
        path: String,
        allowPreviewImages: Boolean
    ): Boolean {
        // 1) Block known third-party trackers, ads, extensions, and emote CDNs
        for (h in blockedHostSubstrings) {
            if (host.contains(h)) return true
        }

        // 2) Block ALL static-cdn.jtvnw.net images/emotes/avatars/previews in stealth mode
        if (host == "static-cdn.jtvnw.net") {
            if (!allowPreviewImages) return true
            for (prefix in blockedCdnPathPrefixes) {
                if (path.startsWith(prefix)) return true
            }
        }

        // 3) Allow HLS video manifests/segments & Twitch JS/API calls unconditionally
        for (critical in criticalHostSuffixes) {
            if (host == critical || host.endsWith(".$critical")) {
                if ((host == "static.twitchcdn.net" || host == "assets.twitch.tv") && isFontOrImage(path)) {
                    return true
                }
                return false
            }
        }

        // 4) Block fonts always, and block all image extensions when not in preview mode
        if (isFont(path)) return true
        if (!allowPreviewImages && isImage(path)) return true

        return false
    }

    private fun isFont(path: String): Boolean =
        path.endsWith(".woff2") || path.endsWith(".woff") ||
            path.endsWith(".ttf") || path.endsWith(".otf") || path.endsWith(".eot")

    private fun isImage(path: String): Boolean =
        path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".avif") ||
            path.endsWith(".ico") || path.endsWith(".svg")

    private fun isFontOrImage(path: String): Boolean {
        for (ext in blockedExtensions) {
            if (path.endsWith(ext)) return true
        }
        return false
    }

    private fun emptyOkResponse(): WebResourceResponse {
        blockedCount.incrementAndGet()
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            200,
            "OK",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(emptyBytes)
        )
    }
}
