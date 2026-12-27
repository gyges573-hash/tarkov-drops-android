package com.tarkovdrops.auto.webview

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourceBlockerTest {

    @Test
    fun criticalTwitchUrlsAreNeverBlocked() {
        val mustAllow = listOf(
            "https://www.twitch.tv/pestily",
            "https://gql.twitch.tv/gql",
            "https://usher.ttvnw.net/api/channel/hls/pestily.m3u8",
            "https://video-weaver.icn01.hls.ttvnw.net/v1/playlist/abc.m3u8",
            "https://video-edge-abc.icn01.abs.hls.ttvnw.net/v1/segment/123.ts",
            "https://spade.twitch.tv/track",
            "https://countess.twitch.tv/ping.gif",
            "https://passport.twitch.tv/login",
            "https://id.twitch.tv/oauth2/authorize",
            "https://static.twitchcdn.net/assets/core-abc123.js",
            "https://assets.twitch.tv/assets/app-xyz.js"
        )
        for (url in mustAllow) {
            assertFalse("Critical URL must NOT be blocked: $url", ResourceBlocker.shouldBlockUrl(url, allowPreviewImages = false))
        }
    }

    @Test
    fun junkEmotesFontsExtensionsTrackersAreBlocked() {
        val mustBlock = listOf(
            "https://static-cdn.jtvnw.net/emoticons/v2/12345/default/dark/1.0",
            "https://static-cdn.jtvnw.net/badges/v1/abcdef/1",
            "https://static-cdn.jtvnw.net/jtv_user_pictures/avatar.png",
            "https://static-cdn.jtvnw.net/previews-ttv/live_user_pestily-440x248.jpg",
            "https://assets.twitch.tv/assets/Roobert-Regular.woff2",
            "https://assets.twitch.tv/assets/favicon-32.png",
            "https://abc123.ext-twitch.tv/ext/panel.html",
            "https://sb.scorecardresearch.com/b?c1=2",
            "https://www.google-analytics.com/collect",
            "https://cdn.7tv.app/emote/123/1x.webp",
            "https://www.gstatic.com/cv/js/sender/v1/cast_sender.js",
            "https://vod-secure.twitch.tv/thumb/thumb0-320x180.jpg",
            "https://static-cdn.jtvnw.net/anything-random/banner.jpg"
        )
        for (url in mustBlock) {
            assertTrue("Junk URL SHOULD be blocked: $url", ResourceBlocker.shouldBlockUrl(url, allowPreviewImages = false))
        }
    }
}
