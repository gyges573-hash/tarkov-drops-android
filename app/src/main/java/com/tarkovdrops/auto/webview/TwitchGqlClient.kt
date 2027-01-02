package com.tarkovdrops.auto.webview

import com.tarkovdrops.auto.data.CampaignScheduleParser
import com.tarkovdrops.auto.data.TargetGame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

enum class ChannelAccess { UNKNOWN, ALL, RESTRICTED }
enum class WatchProgress { UNKNOWN, PENDING, COMPLETE }

data class GqlDropCampaign(
    val id: String,
    val gameKey: String, // "eft" or "arena"
    val gameName: String,
    val name: String,
    val status: String, // "ACTIVE" or "UPCOMING"
    val startAtMs: Long?,
    val endAtMs: Long?,
    val dropCount: Int = 0,
    val hasWatchableDrops: Boolean = true,
    val channelAccess: ChannelAccess = ChannelAccess.UNKNOWN,
    val allowedChannelLogins: List<String> = emptyList(),
    val watchableDropCount: Int? = null,
    val watchProgress: WatchProgress = WatchProgress.UNKNOWN
)

data class GqlCampaignFetchResult(
    val ok: Boolean,
    val authExpired: Boolean = false,
    val totalCampaignsOnTwitch: Int = 0,
    val liveChannelsChecked: Int = 0,
    val campaigns: List<GqlDropCampaign> = emptyList(),
    val diagnostic: String = ""
)

/**
 * Lightweight direct read-only Twitch GQL client for fetching official Drops campaign schedules
 * in ~100-300ms without spawning a Chromium WebView or scraping DOM accordions.
 *
 * Strategy:
 * 1) Try ViewerDropsDashboard (OAuth) for full user-scoped campaign list.
 * 2) Try live-verified DropsHighlightService_AvailableDrops on currently live EFT / Arena channels
 *    (works in ~70ms even without Client-Integrity, both with OAuth and anonymous fallback).
 */
object TwitchGqlClient {

    private const val GQL_ENDPOINT = "https://gql.twitch.tv/gql"
    // Twitch web first-party public Client-ID (same value sent by twitch.tv in every browser)
    private const val WEB_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
    private const val VIEWER_DROPS_DASHBOARD_HASH =
        "5a4da2ab3d5b47c9f9ce864e727b2cb346af1e3ea8b897fe8f704a97ff017619"
    private const val AVAILABLE_DROPS_HASH =
        "9a62a09bce5b53e26e64a671e530bc599cb6aab1e5ba3cbd5d85966d3940716f"

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val INTEGRITY_COOLDOWN_MS = 6L * 60 * 60 * 1000L

    @Volatile
    private var dashboardIntegrityBlockedUntilMs: Long = 0L

    private val probeLogins = listOf(
        "battlestategames",
        "pestily",
        "lvndmark",
        "trey24k",
        "willerz",
        "glorious_e",
        "theburntpeanut",
        "sheefgg",
        "hutchmf",
        "viibiin",
        "desmondpilak",
        "tigz",
        "hyperrattv",
        "gingy",
        "klean",
        "bakedjake",
        "deadlyslob",
        "velion",
        "nogenerals",
        "jessekazam",
        "axel_tv",
        "dylhero",
        "baddie",
        "vox_e"
    )

    suspend fun fetchDropsCampaigns(
        targetGame: TargetGame,
        oauthToken: String? = TwitchConfig.authToken(),
        extraLogins: List<String> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
        requiredCampaignIds: Set<String> = emptySet()
    ): GqlCampaignFetchResult = withContext(Dispatchers.IO) {
        val diagNotes = mutableListOf<String>()
        val combined = linkedMapOf<String, GqlDropCampaign>()
        var dashboardOk = false
        var dashboardTotal = 0

        // 1) Try ViewerDropsDashboard with OAuth (skip for 6h if Kasada integrity rejected it recently)
        if (!oauthToken.isNullOrBlank() && nowMs >= dashboardIntegrityBlockedUntilMs) {
            val persistedBody = JSONArray().put(
                JSONObject().apply {
                    put("operationName", "ViewerDropsDashboard")
                    put("variables", JSONObject().put("fetchRewardCampaigns", false))
                    put(
                        "extensions",
                        JSONObject().put(
                            "persistedQuery",
                            JSONObject()
                                .put("version", 1)
                                .put("sha256Hash", VIEWER_DROPS_DASHBOARD_HASH)
                        )
                    )
                }
            ).toString()

            val (code1, body1) = postGql(persistedBody, oauthToken)
            if (code1 == 401) {
                return@withContext GqlCampaignFetchResult(
                    ok = false,
                    authExpired = true,
                    diagnostic = "dash:http401"
                )
            }
            if (body1 != null && code1 in 200..299) {
                val parsed = parseDashboardResponse(body1, targetGame, nowMs)
                if (parsed.ok) {
                    dashboardOk = true
                    dashboardTotal = parsed.totalCampaignsOnTwitch
                    for (c in parsed.campaigns) combined[c.id] = c
                    if (combined.isNotEmpty() && requiredCampaignIds.all { it in combined }) {
                        return@withContext parsed.copy(diagnostic = "dashboard(${parsed.totalCampaignsOnTwitch})")
                    }
                } else {
                    if (parsed.diagnostic.contains("integrity", ignoreCase = true)) {
                        dashboardIntegrityBlockedUntilMs = nowMs + INTEGRITY_COOLDOWN_MS
                    }
                    diagNotes.add("dash:${parsed.diagnostic.ifBlank { "empty" }}")
                }
            } else {
                diagNotes.add("dash:http$code1")
            }
        }

        // 2) Live-verified path (~70ms, no Client-Integrity needed!):
        //    Batch-probe live EFT / Arena channel IDs -> query DropsHighlightService_AvailableDrops
        val candidateLogins = (extraLogins + probeLogins)
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.matches(Regex("^[a-z0-9_]{2,30}$")) }
            .distinct()
            .take(24)

        val liveTargets = fetchLiveTargetChannelIds(candidateLogins, targetGame)
        if (liveTargets.isNotEmpty()) {
            val sampleIds = selectBalancedSampleIds(liveTargets, targetGame, maxCount = 4)
            val dropsBatch = JSONArray()
            for (cid in sampleIds) {
                dropsBatch.put(
                    JSONObject().apply {
                        put("operationName", "DropsHighlightService_AvailableDrops")
                        put("variables", JSONObject().put("channelID", cid))
                        put(
                            "extensions",
                            JSONObject().put(
                                "persistedQuery",
                                JSONObject()
                                    .put("version", 1)
                                    .put("sha256Hash", AVAILABLE_DROPS_HASH)
                            )
                        )
                    }
                )
            }

            // Try with OAuth first (includes viewer-eligible daily campaigns), then anonymous fallback
            val attempts = buildList {
                if (!oauthToken.isNullOrBlank()) add(oauthToken)
                add(null)
            }
            var anyAvailableDropsOk = false
            for (tok in attempts) {
                val (code2, body2) = postGql(dropsBatch.toString(), tok)
                if (body2 != null && code2 in 200..299) {
                    val parsed = parseAvailableDropsBatchResponse(body2, targetGame, nowMs)
                    if (parsed.ok) {
                        anyAvailableDropsOk = true
                        for (c in parsed.campaigns) {
                            combined[c.id] = combined[c.id]?.let { mergeCampaign(it,c) } ?: c
                        }
                        if (combined.isNotEmpty() && requiredCampaignIds.all { it in combined }) break
                    }
                } else {
                    diagNotes.add("avail(${if (tok != null) "auth" else "anon"}):http$code2")
                }
            }

            if (combined.isNotEmpty() || anyAvailableDropsOk) {
                val sorted = combined.values.sortedWith(
                    compareBy<GqlDropCampaign>({ it.endAtMs ?: Long.MAX_VALUE }, { it.name })
                )
                return@withContext GqlCampaignFetchResult(
                    ok = true,
                    totalCampaignsOnTwitch = maxOf(dashboardTotal, sorted.size),
                    liveChannelsChecked = sampleIds.size,
                    campaigns = sorted,
                    diagnostic = "live(${sampleIds.size})->${sorted.size}"
                )
            }
        } else {
            diagNotes.add("live:0")
        }

        if (dashboardOk) {
            return@withContext GqlCampaignFetchResult(
                ok = true,
                totalCampaignsOnTwitch = dashboardTotal,
                campaigns = emptyList(),
                diagnostic = "dashboard($dashboardTotal)->0"
            )
        }

        GqlCampaignFetchResult(
            ok = false,
            diagnostic = diagNotes.joinToString(",").ifBlank { "network" }
        )
    }

    internal data class VerifiedInventoryRoute(val login: String, val game: String, val campaigns: List<GqlDropCampaign>, val completeCoverage: Boolean)
    internal suspend fun verifyInventoryRoutes(target: TargetGame, pending: CampaignRouting.PendingInventory,
                                               candidates: List<String>, manualLogins: Set<String>): List<VerifiedInventoryRoute> = withContext(Dispatchers.IO) {
        val token=TwitchConfig.authToken()?.takeIf { it.isNotBlank() }?:return@withContext emptyList()
        val result=mutableListOf<VerifiedInventoryRoute>()
        val manualFallback=mutableListOf<VerifiedInventoryRoute>()
        for (login in candidates.map { it.trim().lowercase(Locale.ROOT) }.filter { it.matches(Regex("[a-z0-9_]{2,30}")) }.distinct().take(6)) {
            val live=fetchLiveTargetChannelIds(listOf(login),target).singleOrNull()?:continue
            val ids=pending.idsByGame[live.second].orEmpty()
            if((!pending.complete || ids.isEmpty()) && login !in manualLogins) continue
            val body=JSONArray().put(JSONObject().put("operationName","DropsHighlightService_AvailableDrops")
                .put("variables",JSONObject().put("channelID",live.first)).put("extensions",JSONObject().put("persistedQuery",
                    JSONObject().put("version",1).put("sha256Hash",AVAILABLE_DROPS_HASH)))).toString()
            val (status,raw)=postGql(body,token)
            if(status !in 200..299 || raw==null)continue
            val stamp=System.currentTimeMillis()
            val exact=if(pending.complete && ids.isNotEmpty()) verifiedCampaignResponse(raw,live.first,target,live.second,ids,stamp) else null
            if(exact!=null) result.add(VerifiedInventoryRoute(login,live.second,exact,true))
            else if(login in manualLogins) {
                val chosen=verifiedManualCampaignResponse(raw,live.first,target,live.second,stamp)
                if(chosen!=null) manualFallback.add(VerifiedInventoryRoute(login,live.second,chosen,false))
            }
            // Full coverage takes priority; only explicitly selected channels can be partial fallback.
            if(pending.complete && result.map { it.game }.toSet().containsAll(pending.idsByGame.keys)) break
            if(!pending.complete && manualFallback.isNotEmpty()) break
        }
        result+manualFallback.filter { fallback->result.none { it.game==fallback.game } }
    }

    private fun verifiedChannelCampaigns(raw: String, channelId: String, target: TargetGame, now: Long): List<GqlDropCampaign>? {
        val response=try { when(val x=JSONTokener(raw).nextValue()) { is JSONArray->x; is JSONObject->JSONArray().put(x); else->return null } } catch (_:Exception){return null}
        if(response.length()!=1)return null
        val item=response.optJSONObject(0)?:return null
        if(item.optJSONArray("errors")?.length()?.let { it>0 }==true)return null
        val channel=item.optJSONObject("data")?.optJSONObject("channel")?:return null
        // This response belongs to exactly one request with the already resolved live channelID.
        // Some persisted query editions omit the id field; if present it must agree.
        if(channel.has("id") && !channel.isNull("id") && channel.optString("id")!=channelId)return null
        if(channel.optJSONArray("viewerDropCampaigns")==null)return null
        val parsed=parseAvailableDropsBatchResponse(raw,target,now)
        return parsed.campaigns.takeIf { parsed.ok }
    }
    internal fun verifiedCampaignResponse(raw: String, channelId: String, target: TargetGame, game: String,
                                          ids: Set<String>, now: Long): List<GqlDropCampaign>? {
        val campaigns=verifiedChannelCampaigns(raw,channelId,target,now)?:return null
        if(!CampaignRouting.coversExactPending(campaigns,game,ids,now))return null
        return campaigns.filter { it.id in ids && it.gameKey==game }
    }
    internal fun verifiedManualCampaignResponse(raw: String, channelId: String, target: TargetGame, game: String, now: Long): List<GqlDropCampaign>? {
        val campaigns=verifiedChannelCampaigns(raw,channelId,target,now)?:return null
        // This function is called ONLY for an explicitly user-selected login after live target resolution.
        // Positive exact per-channel watch eligibility is enough for deliberate manual playback,
        // never a claim that all concurrent campaigns or a named-only campaign are covered.
        return campaigns.filter { it.gameKey==game && it.isActiveAt(now) && it.hasWatchableDrops && it.watchProgress!=WatchProgress.COMPLETE }.takeIf { it.isNotEmpty() }
    }

    internal fun selectBalancedSampleIds(
        liveTargets: List<Pair<String, String>>,
        targetGame: TargetGame,
        maxCount: Int = 4
    ): List<String> {
        if (liveTargets.isEmpty() || maxCount <= 0) return emptyList()
        if (targetGame != TargetGame.BOTH) {
            return liveTargets.map { it.first }.distinct().take(maxCount)
        }
        val eftIds = liveTargets.filter { it.second == "eft" }.map { it.first }.distinct()
        val arenaIds = liveTargets.filter { it.second == "arena" }.map { it.first }.distinct()
        val picked = linkedSetOf<String>()
        picked.addAll(eftIds.take(2))
        picked.addAll(arenaIds.take(2))
        for (id in eftIds + arenaIds) {
            if (picked.size >= maxCount) break
            picked.add(id)
        }
        return picked.toList()
    }

    /**
     * Resolves live channel IDs currently streaming Escape from Tarkov / Arena in chunked 8-alias
     * GQL requests (Twitch GQL silently rejects >10 user aliases per single HTTP request).
     */
    private fun fetchLiveTargetChannelIds(
        logins: List<String>,
        targetGame: TargetGame
    ): List<Pair<String, String>> {
        if (logins.isEmpty()) return emptyList()
        val found = mutableListOf<Pair<String, String>>()
        val seenIds = mutableSetOf<String>()
        val seenGames = mutableSetOf<String>()

        for (chunk in logins.chunked(8).take(3)) {
            val sb = StringBuilder("query { ")
            chunk.forEachIndexed { idx, login ->
                sb.append("u").append(idx)
                    .append(": user(login: \"").append(login).append("\") { id stream { id game { slug displayName } } } ")
            }
            sb.append("}")
            val body = JSONArray().put(JSONObject().put("query", sb.toString())).toString()
            val (code, resp) = postGql(body, oauthToken = null)
            if (resp != null && code in 200..299) {
                for (pair in parseLiveChannelsBatch(resp, targetGame)) {
                    if (seenIds.add(pair.first)) {
                        found.add(pair)
                        seenGames.add(pair.second)
                    }
                }
            }
            val enough = when (targetGame) {
                TargetGame.EFT_ONLY -> seenGames.contains("eft") && found.size >= 2
                TargetGame.ARENA_ONLY -> seenGames.contains("arena") && found.size >= 2
                TargetGame.BOTH -> seenGames.contains("eft") && seenGames.contains("arena")
            }
            if (enough) break
        }
        return found
    }

    internal fun parseLiveChannelsBatch(
        rawJson: String,
        targetGame: TargetGame
    ): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val seenGames = mutableSetOf<String>()
        val extra = mutableListOf<Pair<String, String>>()
        try {
            val rootObj = when (val parsed = JSONTokener(rawJson).nextValue()) {
                is JSONArray -> parsed.optJSONObject(0)
                is JSONObject -> parsed
                else -> null
            } ?: return emptyList()
            val data = rootObj.optJSONObject("data") ?: return emptyList()
            val keys = data.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val user = data.optJSONObject(k) ?: continue
                val id = user.optString("id", "").trim()
                val stream = user.optJSONObject("stream") ?: continue
                val game = stream.optJSONObject("game") ?: continue
                val gKey = classifyGame(
                    game.optString("slug", ""),
                    game.optString("displayName", ""),
                    ""
                ) ?: continue
                if (!matchesTarget(gKey, targetGame)) continue
                if (id.isNotEmpty()) {
                    if (seenGames.add(gKey)) {
                        out.add(id to gKey)
                    } else {
                        extra.add(id to gKey)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out + extra
    }

    private fun postGql(jsonBody: String, oauthToken: String?): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(GQL_ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Client-Id", WEB_CLIENT_ID)
                if (!oauthToken.isNullOrBlank()) {
                    setRequestProperty("Authorization", "OAuth $oauthToken")
                }
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", TwitchConfig.DESKTOP_USER_AGENT)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(jsonBody)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            code to body
        } catch (_: Exception) {
            0 to null
        } finally {
            conn?.disconnect()
        }
    }

    internal fun parseDashboardResponse(
        rawJson: String,
        targetGame: TargetGame,
        nowMs: Long = System.currentTimeMillis()
    ): GqlCampaignFetchResult {
        return try {
            val rootObj = when (val parsed = JSONTokener(rawJson).nextValue()) {
                is JSONArray -> parsed.optJSONObject(0)
                is JSONObject -> parsed
                else -> null
            } ?: return GqlCampaignFetchResult(ok = false, diagnostic = "bad_json")

            val errMsg = rootObj.optJSONArray("errors")
                ?.optJSONObject(0)
                ?.optString("message", "")
                .orEmpty()

            val data = rootObj.optJSONObject("data")
                ?: return GqlCampaignFetchResult(ok = false, diagnostic = errMsg.ifBlank { "no_data" })

            if (data.isNull("currentUser")) {
                return GqlCampaignFetchResult(
                    ok = false,
                    authExpired = errMsg.isBlank(),
                    diagnostic = errMsg.ifBlank { "user_null" }
                )
            }

            val currentUser = data.optJSONObject("currentUser")
                ?: return GqlCampaignFetchResult(ok = false, diagnostic = "no_user")

            val arr = currentUser.optJSONArray("dropCampaigns")
                ?: return GqlCampaignFetchResult(ok = false, diagnostic = errMsg.ifBlank { "no_campaigns" })

            val matched = mutableListOf<GqlDropCampaign>()
            val seenIds = mutableSetOf<String>()

            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                parseCampaignObject(c, targetGame, nowMs)?.let { item ->
                    if (seenIds.add(item.id)) matched.add(item) else { val at = matched.indexOfFirst { it.id == item.id }; matched[at] = mergeCampaign(matched[at], item) }
                }
            }

            matched.sortWith(compareBy<GqlDropCampaign>({ it.endAtMs ?: Long.MAX_VALUE }, { it.name }))

            GqlCampaignFetchResult(
                ok = true,
                totalCampaignsOnTwitch = arr.length(),
                campaigns = matched
            )
        } catch (e: Exception) {
            GqlCampaignFetchResult(ok = false, diagnostic = e.javaClass.simpleName)
        }
    }

    internal fun parseAvailableDropsBatchResponse(
        rawJson: String,
        targetGame: TargetGame,
        nowMs: Long = System.currentTimeMillis()
    ): GqlCampaignFetchResult {
        return try {
            val arr = when (val parsed = JSONTokener(rawJson).nextValue()) {
                is JSONArray -> parsed
                is JSONObject -> JSONArray().put(parsed)
                else -> return GqlCampaignFetchResult(ok = false, diagnostic = "bad_avail_json")
            }

            val matched = mutableListOf<GqlDropCampaign>()
            val seenIds = mutableSetOf<String>()
            var channelsResponded = 0

            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val data = item.optJSONObject("data") ?: continue
                val channel = data.optJSONObject("channel") ?: continue
                channelsResponded += 1
                val camps = channel.optJSONArray("viewerDropCampaigns") ?: continue
                for (j in 0 until camps.length()) {
                    val c = camps.optJSONObject(j) ?: continue
                    parseCampaignObject(c, targetGame, nowMs)?.let { parsedCamp ->
                        if (seenIds.add(parsedCamp.id)) matched.add(parsedCamp) else { val at = matched.indexOfFirst { it.id == parsedCamp.id }; matched[at] = mergeCampaign(matched[at], parsedCamp) }
                    }
                }
            }

            if (channelsResponded == 0) {
                return GqlCampaignFetchResult(ok = false, diagnostic = "no_channel_data")
            }

            matched.sortWith(compareBy<GqlDropCampaign>({ it.endAtMs ?: Long.MAX_VALUE }, { it.name }))

            GqlCampaignFetchResult(
                ok = true,
                totalCampaignsOnTwitch = matched.size,
                liveChannelsChecked = channelsResponded,
                campaigns = matched
            )
        } catch (e: Exception) {
            GqlCampaignFetchResult(ok = false, diagnostic = e.javaClass.simpleName)
        }
    }

    private fun parseCampaignObject(
        c: JSONObject,
        targetGame: TargetGame,
        nowMs: Long
    ): GqlDropCampaign? {
        val gameObj = c.optJSONObject("game")
        val gSlug = gameObj?.optString("slug", "").orEmpty()
        val gName = gameObj?.optString("displayName", "").orEmpty()
            .ifBlank { gameObj?.optString("name", "").orEmpty() }
        val cName = c.optString("name", "").trim()
        val gKey = classifyGame(gSlug, gName, cName) ?: return null
        if (!matchesTarget(gKey, targetGame)) return null

        val status = c.optString("status", "ACTIVE").uppercase(Locale.US)
        var startMs = CampaignScheduleParser.parseIsoTimestampMs(c.optString("startAt", ""))
        var endMs = CampaignScheduleParser.parseIsoTimestampMs(c.optString("endAt", ""))

        val dropsArr = c.optJSONArray("timeBasedDrops")
        val dropCount = dropsArr?.length() ?: 0
        fun positiveSubs(d: JSONObject) = listOf("requiredSubs", "requiredSubscriptions", "requiredSubscriptionCount")
            .any { d.optInt(it, 0) > 0 }
        val details = dropsArr?.let { arr -> (0 until arr.length()).map { arr.optJSONObject(it) } }
        val watchDrops = details.orEmpty().mapNotNull { it }.filter { it.optInt("requiredMinutesWatched", 0) > 0 && !positiveSubs(it) }
        val unknownDetail = details == null || details.any { d -> d == null || (!positiveSubs(d) &&
            (!d.has("requiredMinutesWatched") || d.isNull("requiredMinutesWatched") || d.optInt("requiredMinutesWatched", -1) < 0)) }
        val hasWatchable = watchDrops.isNotEmpty()
        if (dropsArr != null) {
            for (d in watchDrops) {
                val dStart = CampaignScheduleParser.parseIsoTimestampMs(d.optString("startAt", ""))
                val dEnd = CampaignScheduleParser.parseIsoTimestampMs(d.optString("endAt", ""))
                if (dStart != null && (startMs == null || dStart < startMs)) startMs = dStart
                if (dEnd != null && (endMs == null || dEnd > endMs)) endMs = dEnd
            }
        }

        if (status == "EXPIRED") return null
        if (endMs != null && endMs <= nowMs - 60_000L) return null

        val id = c.optString("id", "").ifBlank { "$gKey:$cName:${endMs ?: 0L}" }
        val (access, allowedLogins) = parseChannelAccess(c)
        val progressStates = watchDrops.map { drop ->
            val own = drop.optJSONObject("self")
            val required = drop.optInt("requiredMinutesWatched", 0)
            val minutes = own?.optInt("currentMinutesWatched", -1) ?: -1
            when {
                own?.optBoolean("isClaimed", false) == true || minutes >= required -> WatchProgress.COMPLETE
                minutes >= 0 -> WatchProgress.PENDING
                else -> WatchProgress.UNKNOWN
            }
        }
        val progress = when {
            !unknownDetail && progressStates.isNotEmpty() && progressStates.all { it == WatchProgress.COMPLETE } -> WatchProgress.COMPLETE
            progressStates.any { it == WatchProgress.PENDING } -> WatchProgress.PENDING
            else -> WatchProgress.UNKNOWN
        }
        return GqlDropCampaign(
            id = id,
            gameKey = gKey,
            gameName = gName.ifBlank {
                if (gKey == "arena") "Escape from Tarkov: Arena" else "Escape from Tarkov"
            },
            name = cName.ifBlank { "Drops Campaign" },
            status = if (status == "UPCOMING") "UPCOMING" else "ACTIVE",
            startAtMs = startMs,
            endAtMs = endMs,
            dropCount = dropCount,
            hasWatchableDrops = hasWatchable,
            channelAccess = access,
            allowedChannelLogins = allowedLogins,
            watchableDropCount = if (unknownDetail) null else watchDrops.size,
            watchProgress = progress
        )
    }

    internal fun parseChannelAccess(c: JSONObject): Pair<ChannelAccess, List<String>> {
        val allow = c.optJSONObject("allow") ?: return ChannelAccess.UNKNOWN to emptyList()
        if (allow.opt("isEnabled") == false) return ChannelAccess.ALL to emptyList()
        val channels = allow.optJSONArray("channels") ?: return ChannelAccess.UNKNOWN to emptyList()
        if (channels.length() == 0) {
            return ChannelAccess.UNKNOWN to emptyList()
        }
        val logins = (0 until channels.length()).mapNotNull { i ->
            val ch = channels.optJSONObject(i) ?: return@mapNotNull null
            ch.optString("login", "").ifBlank { ch.optString("name", "") }
                .trim().lowercase(Locale.ROOT).takeIf { it.matches(Regex("[a-z0-9_]{2,30}")) }
        }.distinct()
        // An enabled nonempty ACL is restricted even if the response supplied IDs only.
        return ChannelAccess.RESTRICTED to logins
    }

    /** Data observed from the existing /drops/campaigns WebView, not a new API. */
    internal fun parsePageCampaigns(raw: JSONArray?, targetGame: TargetGame, nowMs: Long): List<GqlDropCampaign> {
        if (raw == null) return emptyList()
        val items = linkedMapOf<String, GqlDropCampaign>()
        for (i in 0 until raw.length()) {
            val obj = raw.optJSONObject(i) ?: continue
            if (obj.optString("id", "").isBlank()) continue
            val item = parseCampaignObject(obj, targetGame, nowMs) ?: continue
            items[item.id] = items[item.id]?.let { mergeCampaign(it, item) } ?: item
        }
        return items.values.toList()
    }

    internal fun mergeCampaign(base: GqlDropCampaign, update: GqlDropCampaign): GqlDropCampaign {
        require(base.id == update.id)
        val access = when {
            update.channelAccess == ChannelAccess.UNKNOWN -> base
            base.channelAccess == ChannelAccess.RESTRICTED && update.channelAccess == ChannelAccess.ALL -> base
            base.channelAccess == ChannelAccess.RESTRICTED && update.channelAccess == ChannelAccess.RESTRICTED && update.allowedChannelLogins.isEmpty() -> base
            else -> update
        }
        val details = if (update.watchableDropCount != null || (update.hasWatchableDrops && !base.hasWatchableDrops)) update else base
        return base.copy(
            status = update.status,
            startAtMs = update.startAtMs ?: base.startAtMs,
            endAtMs = update.endAtMs ?: base.endAtMs,
            dropCount = details.dropCount,
            hasWatchableDrops = details.hasWatchableDrops,
            channelAccess = access.channelAccess,
            allowedChannelLogins = access.allowedChannelLogins,
            watchableDropCount = details.watchableDropCount,
            watchProgress = if (update.watchProgress != WatchProgress.UNKNOWN) update.watchProgress else base.watchProgress
        )
    }

    private fun classifyGame(slug: String, gameName: String, campaignName: String): String? {
        val s = slug.lowercase(Locale.US)
        val combined = "$gameName $campaignName".lowercase(Locale.US)
        if (s.contains("escape-from-tarkov-arena") ||
            Regex("""tarkov\s*[:\-]?\s*arena|타르코프\s*[:\-]?\s*아레나""").containsMatchIn(combined)
        ) {
            return "arena"
        }
        if (s.contains("escape-from-tarkov") ||
            Regex("""escape\s*from\s*tarkov|이스케이프\s*프롬\s*타르코프|battlestate\s*games|\btarkov\b|타르코프""")
                .containsMatchIn(combined)
        ) {
            return "eft"
        }
        return null
    }

    private fun matchesTarget(gameKey: String, targetGame: TargetGame): Boolean = when (targetGame) {
        TargetGame.BOTH -> gameKey == "eft" || gameKey == "arena"
        TargetGame.EFT_ONLY -> gameKey == "eft"
        TargetGame.ARENA_ONLY -> gameKey == "arena"
    }
}
