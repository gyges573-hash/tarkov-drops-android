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

    fun preferredChannels(
        campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
        gameKey: String, userPreference: List<String> = emptyList(), rules: List<ParticipantRule> = emptyList()
    ): List<String> {
        if (!matches(gameKey, target)) return emptyList()
        val pending = restricted(campaigns, target, now).filter { it.gameKey == gameKey }
        val allPending = active(campaigns, target, now).filter { it.gameKey == gameKey && it.watchProgress != WatchProgress.COMPLETE }
        // Unidentified DOM cards are a fallback for routing only, never completion accounting.
        val page = if (active(campaigns, target, now).none { it.gameKey == gameKey } || allPending.any { it.channelAccess == ChannelAccess.UNKNOWN ||
                (it.channelAccess == ChannelAccess.RESTRICTED && it.allowedChannelLogins.isEmpty()) }) {
            rules.filter { it.gameKey == gameKey }
        } else emptyList()
        val preference = userPreference.map { it.lowercase(Locale.ROOT) }
        val channels = (pending.flatMap { it.allowedChannelLogins } + page.flatMap { it.logins }).distinct()
        fun covered(login: String, campaign: GqlDropCampaign) = when (campaign.channelAccess) {
            ChannelAccess.RESTRICTED -> login in campaign.allowedChannelLogins
            ChannelAccess.ALL -> true
            ChannelAccess.UNKNOWN -> false
        }
        return channels.sortedWith(compareByDescending<String> { login ->
            maxOf(allPending.count { covered(login, it) }, page.count { it.unrestricted || login in it.logins })
        }.thenByDescending { login -> pending.count { login in it.allowedChannelLogins } }
            .thenBy { login -> pending.filter { login in it.allowedChannelLogins }.minOfOrNull { it.endAtMs ?: Long.MAX_VALUE } ?: Long.MAX_VALUE }
            .thenBy { login -> preference.indexOf(login).let { if (it < 0) Int.MAX_VALUE else it } }
            .thenBy { it })
    }
}
