package com.tarkovdrops.auto.webview

import com.tarkovdrops.auto.data.TargetGame
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal fun GqlDropCampaign.isActiveAt(now: Long): Boolean =
    status == "ACTIVE" && (startAtMs == null || startAtMs <= now) &&
        (endAtMs == null || now < endAtMs)

internal data class ParticipantRule(val gameKey: String, val logins: List<String>, val unrestricted: Boolean,
    val campaignId: String? = null, val scopeKey: String = "", val watchable: Boolean = false,
    val active: Boolean = false)
internal data class SeenCampaign(val campaign: GqlDropCampaign, val observedAtMs: Long, val accessAtMs: Long)
internal data class SeenParticipantRule(val rule: ParticipantRule, val observedAtMs: Long)

/** Route by campaign ID and explicitly displayed participating channel lists, never title wording. */
internal object CampaignRouting {
    fun active(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long): List<GqlDropCampaign> =
        campaigns.filter { it.isActiveAt(now) && it.hasWatchableDrops && matches(it.gameKey, target) }.distinctBy { it.id }

    fun pendingWatch(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long): List<GqlDropCampaign> =
        active(campaigns, target, now).filter { it.watchProgress != WatchProgress.COMPLETE }

    /** Reconcile positive page evidence by exact ID; unbound DOM evidence remains unknown progress.
        This is not a reward claim and never infers completion from title or same-game grouping. */
    fun pendingPageGames(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
                         rules: List<ParticipantRule>, completedIds: Set<String>): Set<String> {
        val settled = settledCampaigns(campaigns, completedIds)
        val pending = pendingWatch(settled, target, now).map { it.gameKey }.toMutableSet()
        for (game in listOf("eft", "arena")) {
            if (validRows(settled, target, now, game, rules).any { !it.unrestricted && it.campaignId !in completedIds }) pending.add(game)
        }
        for (rule in rules.filter { it.unrestricted }) {
            if (!matches(rule.gameKey, target) || !rule.watchable || !rule.active || rule.scopeKey.isBlank() || rule.campaignId in completedIds) continue
            val known = settled.singleOrNull { it.id == rule.campaignId }
            // Unbound general row is independent unknown progress, not an invented ID.
            if (known == null || (known.isActiveAt(now) && known.watchProgress != WatchProgress.COMPLETE &&
                    (known.hasWatchableDrops || known.watchableDropCount == null))) pending.add(rule.gameKey)
        }
        return pending
    }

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
            val oldAccessFresh = old != null && now - old.accessAtMs in 0..900_000L
            val retainAccess = oldAccessFresh && (c.channelAccess == ChannelAccess.UNKNOWN ||
                (old!!.campaign.channelAccess == ChannelAccess.RESTRICTED &&
                    (c.channelAccess == ChannelAccess.ALL || c.allowedChannelLogins.isEmpty())))
            val next = if (old != null) {
                val merged = TwitchGqlClient.mergeCampaign(old.campaign, c)
                if (retainAccess) merged else merged.copy(channelAccess = c.channelAccess, allowedChannelLogins = c.allowedChannelLogins)
            } else c
            byId[c.id] = SeenCampaign(next, now, if (retainAccess) old!!.accessAtMs else if (c.channelAccess != ChannelAccess.UNKNOWN) now else 0L)
        }
        return byId.values.toList()
    }

    fun freshPageRules(seen: List<SeenParticipantRule>, now: Long): List<ParticipantRule> =
        seen.filter { now - it.observedAtMs in 0..900_000L }.map { it.rule }

    /** Per-scan row keys are not stable across WebViews. Only a real campaign ID can
        replace or preserve another row through a partial scan. Do not union stale unbound names. */
    fun retainPageRules(previous: List<SeenParticipantRule>, fresh: List<ParticipantRule>,
                        complete: Boolean, now: Long): List<SeenParticipantRule> {
        val observed = fresh.map { SeenParticipantRule(it.copy(scopeKey = "scan:$now:" + it.scopeKey), now) }
        if (complete) return observed
        val freshIds = fresh.mapNotNull { r -> r.campaignId?.let { r.gameKey to it } }.toSet()
        val retained = previous.filter { entry ->
            now - entry.observedAtMs in 0..900_000L &&
                (entry.rule.campaignId?.let { (entry.rule.gameKey to it) !in freshIds } ?: fresh.isEmpty())
        }
        return retained + observed
    }

    fun settledCampaigns(campaigns: List<GqlDropCampaign>, completedIds: Set<String>): List<GqlDropCampaign> =
        campaigns.map { if (it.id in completedIds) it.copy(watchProgress = WatchProgress.COMPLETE) else it }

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
            val scope = obj.optString("scopeKey", "")
            if (scope.isBlank() || obj.optBoolean("watchable", false) != true || obj.optBoolean("active", false) != true) return@mapNotNull null
            ParticipantRule(game, logins, open, obj.optString("campaignId", "").takeIf { it.isNotBlank() }, scope, true, true)
        }
    }

    /** Don't report all-done on one visible card if known overlapping watch rewards are still missing. */
    fun blocksCompletion(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
                         visibleTotal: Int, targetFound: Boolean, rules: List<ParticipantRule> = emptyList(),
                         completedIds: Set<String> = emptySet()): Boolean {
        val settled = settledCampaigns(campaigns, completedIds)
        val active = active(settled, target, now).filterNot { it.id in completedIds }
        val restricted = active.filter { it.channelAccess == ChannelAccess.RESTRICTED }
        // A distinct active named row absent from the catalog is unknown progress, not proof of completion.
        for (game in listOf("eft", "arena")) {
            if (validRows(settled, target, now, game, rules).any { row ->
                    !row.unrestricted && row.campaignId !in completedIds && (if (row.campaignId != null) active.none { it.id == row.campaignId }
                    else restricted.count { it.gameKey == game && row.logins.all { login -> login in it.allowedChannelLogins } } != 1)
                }) return true
        }
        if (restricted.any { it.watchProgress == WatchProgress.PENDING }) return true
        if (!targetFound || active.size < 2 || restricted.none { it.watchProgress != WatchProgress.COMPLETE }) return false
        val expected = active.mapNotNull { it.watchableDropCount }
        return expected.size == active.size && expected.sum() > visibleTotal
    }

    /** Only exact scoped named instruction links may be selected for an additional campaign.
        Unbound rows retain their scope; they never become an invented campaign ID. */
    private fun conflictsFinished(rule: ParticipantRule, campaigns: List<GqlDropCampaign>, now: Long): Boolean {
        val restricted = campaigns.filter { it.gameKey == rule.gameKey && it.channelAccess == ChannelAccess.RESTRICTED }
        // A genuinely different explicit campaign ID must not inherit an older campaign's completion.
        val relevant = restricted.filter { c -> if (rule.campaignId != null) c.id == rule.campaignId
            else rule.logins.isNotEmpty() && rule.logins.all { it in c.allowedChannelLogins } }
        return relevant.isNotEmpty() && relevant.none { it.isActiveAt(now) && (it.hasWatchableDrops || it.watchableDropCount == null) && it.watchProgress != WatchProgress.COMPLETE }
    }

    private fun validRows(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
                          gameKey: String, rules: List<ParticipantRule>): List<ParticipantRule> {
        if (!matches(gameKey, target)) return emptyList()
        val sameGame = campaigns.filter { it.gameKey == gameKey }
        val clean = rules.filter { it.gameKey == gameKey && it.scopeKey.isNotBlank() && it.watchable && it.active }
            .groupBy { it.scopeKey }.values.mapNotNull { group -> group.distinct().singleOrNull() }
        val nonconflicting = clean.filter { rule ->
            rule.campaignId == null || clean.filter { it.campaignId == rule.campaignId }
                .map { it.unrestricted to it.logins.toSet() }.distinct().size == 1
        }
        return nonconflicting.filter { rule ->
            val id = rule.campaignId
            if (id != null) {
                val known = sameGame.singleOrNull { it.id == id }
                if (known == null) !rule.unrestricted && !conflictsFinished(rule, sameGame, now)
                else known.isActiveAt(now) && (known.hasWatchableDrops || known.watchableDropCount == null) && known.watchProgress != WatchProgress.COMPLETE &&
                    (!rule.unrestricted || known.channelAccess == ChannelAccess.ALL)
            } else {
                // No inferred ID, no union with an unrelated campaign. Ambiguous rows that overlap a
                // known completed/paid restriction cannot reintroduce it as a pending named route.
                !rule.unrestricted && rule.logins.isNotEmpty() && !conflictsFinished(rule, sameGame, now)
            }
        }
    }

    data class PlaybackScope(val namedLogins: Set<String>, val namedPending: Boolean, val independentGeneral: Boolean,
                             val confirmedNamedLogins: Set<String> = emptySet()) {
        fun named(login: String): Boolean = login.lowercase(Locale.ROOT) in namedLogins
        fun confirmedNamed(login: String): Boolean = login.lowercase(Locale.ROOT) in confirmedNamedLogins
        fun allowsGeneralFallback(anyNamedPending: Boolean): Boolean = !namedPending && !anyNamedPending && independentGeneral
        fun allowsChannel(login: String, anyNamedPending: Boolean): Boolean =
            named(login) || allowsGeneralFallback(anyNamedPending)
    }

    fun playbackScope(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
                      gameKey: String, rules: List<ParticipantRule>, pageComplete: Boolean = false): PlaybackScope {
        if (!matches(gameKey, target)) return PlaybackScope(emptySet(), false, false)
        val pending = active(campaigns, target, now).filter { it.gameKey == gameKey && it.watchProgress != WatchProgress.COMPLETE }
        val rows = validRows(campaigns, target, now, gameKey, rules)
        val named = rows.filter { !it.unrestricted }.flatMap { it.logins }.toSet()
        val confirmed = rows.filter { !it.unrestricted && it.campaignId != null }.flatMap { rule ->
            val known = pending.singleOrNull { it.id == rule.campaignId }
            if (known?.channelAccess == ChannelAccess.RESTRICTED) rule.logins.filter { it in known.allowedChannelLogins } else emptyList()
        }.toSet()
        val ambiguousNamed = rules.any { rule -> rule.gameKey == gameKey && rule.scopeKey.isNotBlank() && rule.watchable && rule.active &&
            !rule.unrestricted && rule.logins.isNotEmpty() &&
            (campaigns.singleOrNull { it.id == rule.campaignId }?.let {
                it.isActiveAt(now) && (it.hasWatchableDrops || it.watchableDropCount == null) && it.watchProgress != WatchProgress.COMPLETE
            } ?: !conflictsFinished(rule, campaigns, now)) }
        val unresolvedRestricted = campaigns.any { it.gameKey == gameKey && it.isActiveAt(now) && !it.hasWatchableDrops &&
            it.watchableDropCount == null && it.channelAccess == ChannelAccess.RESTRICTED && it.watchProgress != WatchProgress.COMPLETE }
        val explicitNamed = named.isNotEmpty() || ambiguousNamed || unresolvedRestricted || pending.any { it.channelAccess == ChannelAccess.RESTRICTED }
        // General-only must have independent open campaign + explicit category instruction + complete current page.
        // A linked unknown or a partial/empty scanner response never proves no named campaign exists.
        val openRows = rules.filter { it.gameKey == gameKey && it.scopeKey.isNotBlank() && it.watchable && it.active && it.unrestricted &&
            rules.filter { other -> other.scopeKey == it.scopeKey }.distinct().size == 1 &&
            (it.campaignId == null || campaigns.none { c -> c.id == it.campaignId } ||
                pending.any { c -> c.id == it.campaignId && c.channelAccess != ChannelAccess.RESTRICTED }) }
        val unknown = pending.filter { it.channelAccess == ChannelAccess.UNKNOWN }
        // Enabled empty ACL remains UNKNOWN; an independent, complete page can prove general
        // access when the exact ID matches, or there is one unambiguous general-only row.
        val unresolved = unknown.any { c ->
            openRows.none { it.campaignId == c.id } &&
                !(unknown.size == 1 && pending.size == 1 && openRows.size == 1 && openRows[0].campaignId == null && !explicitNamed)
        } || pending.any { it.channelAccess == ChannelAccess.RESTRICTED && it.allowedChannelLogins.isEmpty() }
        return PlaybackScope(named, explicitNamed, pageComplete && openRows.isNotEmpty() && !unresolved, confirmed)
    }

    fun chooseGameForCandidate(login: String, detected: String, orderedScopes: List<Pair<String, PlaybackScope>>): String? {
        if (detected == "eft" || detected == "arena")
            return orderedScopes.firstOrNull { (game, scope) -> game == detected && scope.allowsChannel(login, scope.namedPending) }?.first
        return orderedScopes.firstOrNull { (_, scope) -> scope.named(login) }?.first
            ?: orderedScopes.firstOrNull { (_, scope) -> scope.allowsGeneralFallback(scope.namedPending) }?.first
    }

    fun shouldSwitchAfterRefresh(current: String, previousEligible: List<String>, candidates: List<String>,
                                 retainCurrentNamedEvidence: Boolean = false): Boolean =
        !retainCurrentNamedEvidence && candidates.isNotEmpty() && current != candidates.first() &&
            (current !in candidates || previousEligible.firstOrNull() != candidates.first())

    data class PendingInventory(val idsByGame: Map<String, Set<String>>, val complete: Boolean, val progressCount: Int)
    fun pendingInventory(page: JSONObject?, target: TargetGame): PendingInventory {
        if (page==null || page.optBoolean("loggedOut",false)) return PendingInventory(emptyMap(),false,0)
        val ids=linkedMapOf<String,MutableSet<String>>()
        val arr=page.optJSONArray("pendingCampaignIds")
        if(arr!=null) for(i in 0 until arr.length()) {
            val row=arr.optJSONObject(i)?:continue
            val game=row.optString("gameKey");val id=row.optString("id")
            if(matches(game,target)&&id.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) ids.getOrPut(game){linkedSetOf()}.add(id)
        }
        val progress=page.optInt("inProgressDropCount",0)
        val complete=page.optBoolean("pageLoaded",false)&&page.optBoolean("targetFound",false)&&progress>0&&ids.isNotEmpty()&&page.optInt("unresolvedPendingCampaigns",-1)==0
        return PendingInventory(ids,complete,progress)
    }

    fun coversExactPending(campaigns: List<GqlDropCampaign>, game: String, ids: Set<String>, now: Long): Boolean =
        ids.isNotEmpty() && ids.all { id -> campaigns.any { it.id==id && it.gameKey==game && it.isActiveAt(now) &&
            it.hasWatchableDrops && it.watchProgress!=WatchProgress.COMPLETE } }

    fun isEmptyLoadedPage(page: JSONObject?): Boolean = page != null && page.optString("readyState") == "complete" &&
        !page.optBoolean("loggedOut",false) && page.optInt("mainTextLength",-1) in 0..34 &&
        (page.optJSONArray("participantRules")?.length() ?: 0)==0 && (page.optJSONArray("gqlCampaigns")?.length() ?: 0)==0

    fun settledScanStep(containers: Int, bottom: Boolean, observed: Boolean, expanded: Boolean, rowCount: Int): Boolean =
        observed && !expanded && ((containers > 0 && bottom) || (containers == 0 && rowCount > 0))

    /** The same-day completed-ID fast path cannot discard an unbound/new page row. */
    fun canSkipColdInventory(currentIds: Set<String>, savedIds: Set<String>, campaigns: List<GqlDropCampaign>,
                             target: TargetGame, now: Long, rules: List<ParticipantRule>, pageComplete: Boolean): Boolean {
        if (!pageComplete || currentIds.isEmpty() || savedIds.isEmpty() || currentIds.any { it !in savedIds }) return false
        val settled=settledCampaigns(campaigns,savedIds)
        val unresolvedNamed=listOf("eft","arena").any { game -> validRows(settled,target,now,game,rules)
            .any { !it.unrestricted && it.campaignId !in savedIds } }
        val unresolvedOpen=rules.any { it.unrestricted && it.watchable && it.active && it.scopeKey.isNotBlank() &&
            matches(it.gameKey,target) && it.campaignId !in savedIds }
        return !unresolvedNamed && !unresolvedOpen
    }

    enum class ColdInventoryEvidence { PENDING, NO_PENDING, UNKNOWN }
    fun coldInventoryEvidence(page: JSONObject?): ColdInventoryEvidence {
        if (page == null || page.optBoolean("loggedOut",false) || !page.optBoolean("targetFound",false)) return ColdInventoryEvidence.UNKNOWN
        val count=page.optInt("inProgressDropCount",-1)
        if (count>0 || page.optBoolean("eftInProgress",false) || page.optBoolean("arenaInProgress",false)) return ColdInventoryEvidence.PENDING
        if (page.optBoolean("pageLoaded",false) && count==0) return ColdInventoryEvidence.NO_PENDING
        return ColdInventoryEvidence.UNKNOWN
    }

    /** Even an explicitly non-watchable target record is only a partial catalogue observation
        until the official target page traversal has resolved all participating rows. */
    fun hasActiveTargetCatalog(campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long): Boolean =
        campaigns.any { it.isActiveAt(now) && matches(it.gameKey, target) }

    fun quickRetryUsedAfterPage(used: Boolean, complete: Boolean): Boolean = used && !complete

    /** Startup cannot conclude "no drops" from incomplete target evidence; paid-only complete is inactive. */
    fun needsStartupRetry(active: Boolean, pageComplete: Boolean, unknownTarget: Boolean,
                          inventoryPending: Boolean, lookupFailed: Boolean): Boolean =
        !active && (inventoryPending || (!pageComplete && (unknownTarget || lookupFailed)))

    /** Scan completion is about the official page traversal and resolved scoped evidence,
        never inventory progress, a game/title mention, or an unknown GQL campaign. */
    fun scanCanComplete(traversed: Boolean, exactPage: Boolean, loggedOut: Boolean, unresolved: Boolean,
                        scanError: Boolean, positiveRows: Int, nonWatchRows: Int): Boolean =
        traversed && exactPage && !loggedOut && !unresolved && !scanError && (positiveRows > 0 || nonWatchRows > 0)


    fun preferredChannels(
        campaigns: List<GqlDropCampaign>, target: TargetGame, now: Long,
        gameKey: String, userPreference: List<String> = emptyList(), rules: List<ParticipantRule> = emptyList()
    ): List<String> {
        val rows = validRows(campaigns, target, now, gameKey, rules).filter { !it.unrestricted }
        val names = rows.flatMap { it.logins }.distinct()
        val preference = userPreference.map { it.lowercase(Locale.ROOT) }
        // Coverage is scored by independent scoped named rows; same-ID duplicated rows count once.
        val uniqueRows = rows.groupBy { it.campaignId ?: it.scopeKey }.values.mapNotNull { xs ->
            xs.map { it.logins.toSet() }.distinct().singleOrNull()
        }
        return names.sortedWith(compareByDescending<String> { login -> uniqueRows.count { login in it } }
            .thenBy { login -> rows.filter { login in it.logins }.mapNotNull { row ->
                campaigns.firstOrNull { it.id == row.campaignId }?.endAtMs }.minOrNull() ?: Long.MAX_VALUE }
            .thenBy { login -> preference.indexOf(login).let { if (it < 0) Int.MAX_VALUE else it } }
            .thenBy { it })
    }
}
