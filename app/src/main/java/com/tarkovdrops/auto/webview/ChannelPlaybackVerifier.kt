package com.tarkovdrops.auto.webview

import java.net.URI
import java.util.Locale

/** Pure observation state; never controls playback, watch credit, or campaign eligibility. */
internal class ChannelPlaybackVerifier {
    data class Ticket(val attempt: Long, val page: Long, val expected: String?)
    enum class State { STALE, MISMATCH, CONNECTING, AMBIGUOUS, FIRST_SAMPLE, STALLED, PLAYING }
    data class Sample(
        val jsUrl: String?,
        val ownerLogin: String?,
        val mediaId: String?,
        val currentTime: Double,
        val readyState: Int,
        val paused: Boolean,
        val ad: Boolean
    )
    data class Observation(val state: State, val confirmedChannel: Boolean, val landingMatches: Boolean, val observedLogin: String?,
                           val statusReliable: Boolean = false)

    private var attempt = 0L
    private var page = 0L
    private var expected: String? = null
    private var committed = false
    private var lastMedia: String? = null
    private var lastTime = Double.NaN

    @Synchronized
    fun begin(login: String?): Ticket {
        attempt++
        expected = normalizeLogin(login)
        pageStarted()
        return ticket()
    }

    @Synchronized
    fun pageStarted() {
        page++
        committed = false
        resetMedia()
    }

    @Synchronized
    fun pageCommitted(url: String?, currentUrl: String?) {
        val current = channelLogin(currentUrl)
        if (expected == null || current != expected) {
            committed = false
            resetMedia()
        } else if (channelLogin(url) == expected) {
            committed = true
        }
        // An obsolete finish callback for a different URL cannot erase the current committed page.
    }

    @Synchronized
    fun ticket() = Ticket(attempt, page, expected)

    @Synchronized
    fun inspect(probeTicket: Ticket, nativeUrl: String?, sample: Sample): Observation {
        if (probeTicket != ticket() || expected == null) return Observation(State.STALE, false, false, null)
        val native = channelLogin(nativeUrl)
        val js = channelLogin(sample.jsUrl)
        val owner = normalizeLogin(sample.ownerLogin)
        val observed = listOfNotNull(native, js, owner).firstOrNull { it != expected }
        if (observed != null) {
            resetMedia()
            return Observation(State.MISMATCH, false, false, observed)
        }
        val landing = native == expected && js == expected
        if (!landing || !committed) {
            resetMedia()
            return Observation(State.CONNECTING, false, landing, js ?: native)
        }
        if (sample.ad || owner != expected || sample.mediaId.isNullOrBlank() || !sample.currentTime.isFinite()) {
            resetMedia()
            return Observation(State.AMBIGUOUS, true, true, expected, owner == expected && !sample.ad)
        }
        val same = lastMedia == sample.mediaId
        val previous = lastTime
        lastMedia = sample.mediaId
        lastTime = sample.currentTime
        val state = when {
            sample.paused || sample.readyState < 2 -> State.STALLED
            !same || !previous.isFinite() || sample.currentTime < previous -> State.FIRST_SAMPLE
            sample.currentTime - previous > 0.2 -> State.PLAYING
            else -> State.STALLED
        }
        // A paused/buffering sample cannot be the first of two advancing ready samples.
        if (sample.paused || sample.readyState < 2) resetMedia()
        return Observation(state, true, true, expected, true)
    }

    private fun resetMedia() { lastMedia = null; lastTime = Double.NaN }

    companion object {
        fun disqualifiesStatus(offline: Boolean, targetGame: Boolean, ad: Boolean, reliable: Boolean, playerError: String): Boolean =
            offline || (!ad && !targetGame) || (reliable && playerError.isNotBlank())

        fun unconfirmedExpired(since: Long, now: Long): Boolean = since > 0L && now - since >= 180_000L

        private val loginPattern = Regex("^[a-z0-9_]{2,30}$")
        private val reserved = setOf("directory", "downloads", "drops", "inventory", "login", "logout", "settings",
            "signup", "search", "videos", "following", "prime", "bits", "subscriptions", "wallet", "turbo", "dashboard")
        fun normalizeLogin(login: String?): String? =
            login?.trim()?.lowercase(Locale.ROOT)?.takeIf { loginPattern.matches(it) && it !in reserved }

        fun channelLogin(url: String?): String? {
            if (url.isNullOrBlank()) return null
            return try {
                val uri = URI(url)
                if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("https", "http") ||
                    uri.host?.lowercase(Locale.ROOT) !in setOf("twitch.tv", "www.twitch.tv", "m.twitch.tv") ||
                    uri.userInfo != null) return null
                val path = uri.rawPath.orEmpty().trimEnd('/')
                if (!path.startsWith('/') || path.drop(1).contains('/')) return null
                normalizeLogin(path.drop(1))
            } catch (_: Exception) { null }
        }
    }
}
