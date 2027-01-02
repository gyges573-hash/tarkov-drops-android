package com.tarkovdrops.auto.webview

import com.tarkovdrops.auto.data.TargetGame
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal fun GqlDropCampaign.isActiveAt(now: Long): Boolean =
    status == "ACTIVE" && (startAtMs == null || startAtMs <= now) &&
        (endAtMs == null || now < endAtMs)

internal data class ParticipantRule(val gameKey: String, val logins: List<String>, val unrestricted: Boolean)
internal data class SeenCampaign(val campaign: GqlDropCampaign, val observedAtMs: Long, val accessAtMs: Long)

/** Route by campaign ID and explicitly displayed participating channel lists, never title wording. */
internal object CampaignRouting {
    fun active(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long): List<GqlDropCampaign> =
        campaigns.filter { it.isActiveAt(now) && it.hasWatchableDrops && matches(it.gameKey, target) }.distinctBy { it.id }

    private fun matches(gameKey: String, target: TargetGame) = when (target) {
        TargetGame.EFT_ONLY -> gameKey == "eft"
        TargetGame.ARENA_ONLY -> gameKey == "arena"
        TargetGame.BOTH -> gameKey == "eft" || gameKey == "arena"
    }

    fun merge(base: List<GqlDropCampaign>, page: List<GqlDropCampaign>): List<GqlDropCampaign> {
        val out = linkedMapOf<String, GqlDropCampaign>()
        (base + page).forEach { c -> out[c.id] = out[c.id]?.let { TwitchGqlClient.mergeCampaign(it, c) } ?: c }
        return out.values.toList()
    }

    /** An optional page scan must never erase a game already confirmed by the direct check. */
    fun mergePageCheck(direct: JSONObject?, page: JSONObject?): JSONObject? {
        if (direct == null || page?.optBoolean("loggedOut", false) == true) return page
        if (page == null) return direct
        val result = JSONObject(page.toString())
        for (game in listOf("eft", "arena")) {
            result.put(game + "Active", direct.optBoolean(game + "Active", false) || page.optBoolean(game + "Active", false))
            val titles = listOf(direct.optString(game + "Title", ""), page.optString(game + "Title", ""))
                .filter { it.isNotBlank() }.distinct()
            result.put(game + "Title", titles.joinToString(" / "))
        }
        result.put("active", direct.optBoolean("active", false) || page.optBoolean("active", false))
        result.put("totalCampaigns", maxOf(direct.optInt("totalCampaigns", 0), page.optInt("totalCampaigns", 0)))
        val dates = linkedSetOf<String>()
        for (src in listOf(direct, page)) {
            val arr = src.optJSONArray("endTimeTexts") ?: continue
            for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it.isNotBlank() }?.let { dates.add(it) }
        }
        result.put("endTimeTexts", JSONArray(dates.toList()))
        return result
    }

    /** A partial list refresh is not proof that a previously observed, still-live ID vanished. */
    fun retainPartial(previous: List<SeenCampaign>, fresh: List<GqlDropCampaign>, target: TargetGame, now: Long): List<SeenCampaign> {
        val byId = linkedMapOf<String, SeenCampaign>()
        previous.filter { now - it.observedAtMs in 0..900_000L && it.campaign.isActiveAt(now) && matches(it.campaign.gameKey, target) }
            .forEach { byId[it.campaign.id] = it }
        fresh.filter { matches(it.gameKey, target) }.forEach { c ->
            if (!c.isActiveAt(now)) { byId.remove(c.id); return@forEach }
            val old = byId[c.id]
            val retainAccess = c.channelAccess == ChannelAccess.UNKNOWN && old != null && now - old.accessAtMs in 0..900_000L
            val next = if (retainAccess && old != null) c.copy(channelAccess = old.campaign.channelAccess,
                allowedChannelLogins = old.campaign.allowedChannelLogins) else c
            byId[c.id] = SeenCampaign(next, now, if (retainAccess) old!!.accessAtMs else if (c.channelAccess != ChannelAccess.UNKNOWN) now else 0L)
        }
        return byId.values.toList()
    }

    fun restricted(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long) =
        active(campaigns, target, now).filter {
            it.channelAccess == ChannelAccess.RESTRICTED && it.watchProgress != WatchProgress.COMPLETE
        }

    fun needsPage(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long): Boolean =
        active(campaigns, target, now).any {
            it.channelAccess == ChannelAccess.UNKNOWN ||
                (it.channelAccess == ChannelAccess.RESTRICTED && it.allowedChannelLogins.isEmpty())
        }

    fun parseRules(raw: JSONArray?, target: TargetGame): List<ParticipantRule> {
        if (raw == null) return emptyList()
        return (0 until raw.length()).mapNotNull { i ->
            val obj = raw.optJSONObject(i) ?: return@mapNotNull null
            val game = obj.optString("gameKey", "")
            if (!matches(game, target)) return@mapNotNull null
            val arr = obj.optJSONArray("logins") ?: return@mapNotNull null
            val logins = (0 until arr.length()).mapNotNull { j ->
                (arr.opt(j) as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.matches(Regex("[a-z0-9_]{2,30}")) }
            }.distinct()
            val open = obj.opt("unrestricted") == true && arr.length() == 0
            if (!open && logins.isEmpty()) return@mapNotNull null
            ParticipantRule(game, logins, open)
        }
    }

    /** Don't report all-done on one visible card if known overlapping watch rewards are still missing. */
    fun blocksCompletion(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
                         visibleTotal: Int, targetFound: Boolean): Boolean {
        val active = active(campaigns, target, now)
        val restricted = active.filter { it.channelAccess == ChannelAccess.RESTRICTED }
        if (restricted.any { it.watchProgress == WatchProgress.PENDING }) return true
        if (!targetFound || active.size < 2 || restricted.none { it.watchProgress != WatchProgress.COMPLETE }) return false
        val expected = active.mapNotNull { it.watchableDropCount }
        return expected.size == active.size && expected.sum() > visibleTotal
    }

    /** Eligibility evidence, not earned progress. A named route and an open campaign are distinct. */
    data class PlaybackScope(val namedLogins: Set<String>, val namedPending: Boolean, val independentGeneral: Boolean) {
        fun named(login: String): Boolean = login.lowercase(Locale.ROOT) in namedLogins
        fun allowsGeneralFallback(anyNamedPending: Boolean): Boolean = !anyNamedPending || independentGeneral
        fun allowsChannel(login: String, anyNamedPending: Boolean): Boolean =
            named(login) || allowsGeneralFallback(anyNamedPending)
    }

    fun playbackScope(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
                      gameKey: String, rules: List<ParticipantRule>): PlaybackScope {
        if (!matches(gameKey, target)) return PlaybackScope(emptySet(), false, false)
        val pending = active(campaigns, target, now).filter { it.gameKey == gameKey && it.watchProgress != WatchProgress.COMPLETE }
        val named = preferredChannels(campaigns, target, now, gameKey, rules = rules).toSet()
        val explicitNamed = named.isNotEmpty() || pending.any { it.channelAccess == ChannelAccess.RESTRICTED }
        val openKnown = pending.any { it.channelAccess == ChannelAccess.ALL }
        val completedOpen = active(campaigns, target, now).any {
            it.gameKey == gameKey && it.channelAccess == ChannelAccess.ALL && it.watchProgress == WatchProgress.COMPLETE
        }
        // A page's explicit unrestricted instruction is independent evidence unless already explained
        // by a completed open campaign. Unknown access is never promoted to unrestricted.
        val openPage = !completedOpen && rules.any { it.gameKey == gameKey && it.unrestricted }
        return PlaybackScope(named, explicitNamed, openKnown || openPage)
    }

    fun preferredChannels(
        campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
        gameKey: String, userPreference: List<String> = emptyList(), rules: List<ParticipantRule> = emptyList()
    ): List<String> {
        if (!matches(gameKey, target)) return emptyList()
        val pending = restricted(campaigns, target, now).filter { it.gameKey == gameKey }
        val allPending = active(campaigns, target, now).filter { it.gameKey == gameKey && it.watchProgress != WatchProgress.COMPLETE }
        // Explicit page rows may describe campaigns missing from a partial direct list.
        // Do not discard them just because one unrestricted campaign is known.
        // Exact completed or non-watchable participant lists must not reintroduce a finished route.
        val known = campaigns.filter { it.gameKey == gameKey && it.isActiveAt(now) }
        val page = rules.filter { rule ->
            rule.gameKey == gameKey && !known.any { c ->
                c.channelAccess == ChannelAccess.RESTRICTED && rule.logins.isNotEmpty() &&
                    c.allowedChannelLogins.toSet() == rule.logins.toSet() &&
                    (!c.hasWatchableDrops || c.watchProgress == WatchProgress.COMPLETE)
            }
        }
        val preference = userPreference.map { it.lowercase(Locale.ROOT) }
        val channels = (pending.flatMap { it.allowedChannelLogins } + page.flatMap { it.logins }).distinct()
        fun covered(login: String, campaign: GqlDropCampaign) = when (campaign.channelAccess) {
            ChannelAccess.RESTRICTED -> login in campaign.allowedChannelLogins
            ChannelAccess.ALL -> true
            ChannelAccess.UNKNOWN -> false
        }
        // An unmatched page row contributes evidence that isn't in the GQL list.
        // Matching rows are not counted twice; page rules never affect completion state.
        val unmatchedPage = page.filter { rule -> allPending.none { c ->
            if (rule.unrestricted) c.channelAccess == ChannelAccess.ALL
            else c.channelAccess == ChannelAccess.RESTRICTED &&
                c.allowedChannelLogins.toSet() == rule.logins.toSet()
        } }
        return channels.sortedWith(compareByDescending<String> { login ->
            allPending.count { covered(login, it) } +
                unmatchedPage.count { it.unrestricted || login in it.logins }
        }.thenByDescending { login -> pending.count { login in it.allowedChannelLogins } }
            .thenBy { login -> pending.filter { login in it.allowedChannelLogins }.minOfOrNull { it.endAtMs ?: Long.MAX_VALUE } ?: Long.MAX_VALUE }
            .thenBy { login -> preference.indexOf(login).let { if (it < 0) Int.MAX_VALUE else it } }
            .thenBy { it })
    }
}
