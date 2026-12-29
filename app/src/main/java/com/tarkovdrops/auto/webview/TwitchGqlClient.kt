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

data class GqlDropCampaign(
    val id: String,
    val gameKey: String, // "eft" or "arena"
    val gameName: String,
    val name: String,
    val status: String, // "ACTIVE" or "UPCOMING"
    val startAtMs: Long?,
    val endAtMs: Long?
)

data class GqlCampaignFetchResult(
    val ok: Boolean,
    val authExpired: Boolean = false,
    val totalCampaignsOnTwitch: Int = 0,
    val campaigns: List<GqlDropCampaign> = emptyList(),
    val errorMessage: String? = null
)

/**
 * Lightweight direct read-only Twitch GQL client for fetching official Drops campaign schedules
 * in ~200ms without spawning a Chromium WebView or scraping DOM accordions.
 * Uses only the user's existing local Twitch OAuth cookie sent exclusively to https://gql.twitch.tv/gql.
 */
object TwitchGqlClient {

    private const val GQL_ENDPOINT = "https://gql.twitch.tv/gql"
    // Twitch web first-party public Client-ID (same value sent by twitch.tv in every browser)
    private const val WEB_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
    private const val VIEWER_DROPS_DASHBOARD_HASH =
        "5a4da2ab3d5b47c9f9ce864e727b2cb346af1e3ea8b897fe8f704a97ff017619"

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000

    suspend fun fetchDropsCampaigns(
        targetGame: TargetGame,
        oauthToken: String? = TwitchConfig.authToken(),
        nowMs: Long = System.currentTimeMillis()
    ): GqlCampaignFetchResult = withContext(Dispatchers.IO) {
        if (oauthToken.isNullOrBlank()) {
            return@withContext GqlCampaignFetchResult(
                ok = false,
                authExpired = true,
                errorMessage = "트위치 로그인 토큰 없음"
            )
        }

        // 1) Fast path: official ViewerDropsDashboard persisted query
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

        val firstResp = postGql(persistedBody, oauthToken)
        if (firstResp != null) {
            val parsed = parseDashboardResponse(firstResp, targetGame, nowMs)
            if (parsed.ok || parsed.authExpired) {
                return@withContext parsed
            }
        }

        // 2) Fallback: raw GraphQL query (resilient if Twitch ever rotates the persisted query hash)
        val rawBody = JSONObject().put(
            "query",
            "query { currentUser { dropCampaigns { id name status startAt endAt game { id slug displayName } } } }"
        ).toString()

        val secondResp = postGql(rawBody, oauthToken)
        if (secondResp != null) {
            val parsed = parseDashboardResponse(secondResp, targetGame, nowMs)
            if (parsed.ok || parsed.authExpired) {
                return@withContext parsed
            }
        }

        // 3) Fallback #2: direct EFT + Arena game activeDropCampaigns query
        val gamesBody = JSONObject().put(
            "query",
            "query { " +
                "eft: game(slug: \"escape-from-tarkov\") { id displayName slug activeDropCampaigns { id name status startAt endAt } } " +
                "arena: game(slug: \"escape-from-tarkov-arena\") { id displayName slug activeDropCampaigns { id name status startAt endAt } } " +
                "}"
        ).toString()

        val thirdResp = postGql(gamesBody, oauthToken)
        if (thirdResp != null) {
            val parsed = parseGamesActiveDropsResponse(thirdResp, targetGame, nowMs)
            if (parsed.ok) {
                return@withContext parsed
            }
        }

        GqlCampaignFetchResult(
            ok = false,
            errorMessage = "트위치 GQL 응답 지연"
        )
    }

    private fun postGql(jsonBody: String, oauthToken: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(GQL_ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Client-Id", WEB_CLIENT_ID)
                setRequestProperty("Authorization", "OAuth $oauthToken")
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
            if (code in 200..299) body else null
        } catch (_: Exception) {
            null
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
            } ?: return GqlCampaignFetchResult(ok = false, errorMessage = "응답 형식 오류")

            if (rootObj.has("errors") && !rootObj.has("data")) {
                return GqlCampaignFetchResult(ok = false, errorMessage = "GQL 쿼리 오류")
            }

            val data = rootObj.optJSONObject("data")
                ?: return GqlCampaignFetchResult(ok = false, errorMessage = "데이터 없음")

            if (data.isNull("currentUser")) {
                return GqlCampaignFetchResult(
                    ok = false,
                    authExpired = true,
                    errorMessage = "트위치 로그인 세션 만료"
                )
            }

            val currentUser = data.optJSONObject("currentUser")
                ?: return GqlCampaignFetchResult(ok = false, authExpired = true)

            val arr = currentUser.optJSONArray("dropCampaigns")
                ?: return GqlCampaignFetchResult(ok = false, errorMessage = "캠페인 목록 없음")

            val matched = mutableListOf<GqlDropCampaign>()
            val seenIds = mutableSetOf<String>()

            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val gameObj = c.optJSONObject("game")
                val gSlug = gameObj?.optString("slug", "").orEmpty()
                val gName = gameObj?.optString("displayName", "").orEmpty()
                    .ifBlank { gameObj?.optString("name", "").orEmpty() }
                val cName = c.optString("name", "").trim()
                val gKey = classifyGame(gSlug, gName, cName) ?: continue
                if (!matchesTarget(gKey, targetGame)) continue

                val status = c.optString("status", "ACTIVE").uppercase(Locale.US)
                val startMs = CampaignScheduleParser.parseIsoTimestampMs(c.optString("startAt", ""))
                val endMs = CampaignScheduleParser.parseIsoTimestampMs(c.optString("endAt", ""))

                if (status == "EXPIRED") continue
                if (endMs != null && endMs <= nowMs - 60_000L) continue

                val id = c.optString("id", "").ifBlank { "$gKey:$cName:${endMs ?: 0L}" }
                if (!seenIds.add(id)) continue

                matched.add(
                    GqlDropCampaign(
                        id = id,
                        gameKey = gKey,
                        gameName = gName.ifBlank {
                            if (gKey == "arena") "Escape from Tarkov: Arena" else "Escape from Tarkov"
                        },
                        name = cName.ifBlank { "Drops Campaign" },
                        status = if (status == "UPCOMING") "UPCOMING" else "ACTIVE",
                        startAtMs = startMs,
                        endAtMs = endMs
                    )
                )
            }

            matched.sortWith(compareBy<GqlDropCampaign>({ it.endAtMs ?: Long.MAX_VALUE }, { it.name }))

            GqlCampaignFetchResult(
                ok = true,
                totalCampaignsOnTwitch = arr.length(),
                campaigns = matched
            )
        } catch (e: Exception) {
            GqlCampaignFetchResult(ok = false, errorMessage = e.message)
        }
    }

    internal fun parseGamesActiveDropsResponse(
        rawJson: String,
        targetGame: TargetGame,
        nowMs: Long = System.currentTimeMillis()
    ): GqlCampaignFetchResult {
        return try {
            val root = JSONObject(rawJson)
            val data = root.optJSONObject("data")
                ?: return GqlCampaignFetchResult(ok = false)

            val matched = mutableListOf<GqlDropCampaign>()
            var totalSeen = 0

            fun absorbGame(field: String, gKey: String, defaultName: String) {
                if (!matchesTarget(gKey, targetGame)) return
                val gObj = data.optJSONObject(field) ?: return
                val gName = gObj.optString("displayName", defaultName).ifBlank { defaultName }
                val camps = gObj.optJSONArray("activeDropCampaigns") ?: return
                totalSeen += camps.length()
                for (i in 0 until camps.length()) {
                    val c = camps.optJSONObject(i) ?: continue
                    val status = c.optString("status", "ACTIVE").uppercase(Locale.US)
                    val startMs = CampaignScheduleParser.parseIsoTimestampMs(c.optString("startAt", ""))
                    val endMs = CampaignScheduleParser.parseIsoTimestampMs(c.optString("endAt", ""))
                    if (status == "EXPIRED") continue
                    if (endMs != null && endMs <= nowMs - 60_000L) continue
                    val cName = c.optString("name", "Drops Campaign").trim()
                    val id = c.optString("id", "").ifBlank { "$gKey:$cName:${endMs ?: 0L}" }
                    matched.add(
                        GqlDropCampaign(
                            id = id,
                            gameKey = gKey,
                            gameName = gName,
                            name = cName,
                            status = if (status == "UPCOMING") "UPCOMING" else "ACTIVE",
                            startAtMs = startMs,
                            endAtMs = endMs
                        )
                    )
                }
            }

            absorbGame("eft", "eft", "Escape from Tarkov")
            absorbGame("arena", "arena", "Escape from Tarkov: Arena")
            matched.sortWith(compareBy<GqlDropCampaign>({ it.endAtMs ?: Long.MAX_VALUE }, { it.name }))

            GqlCampaignFetchResult(
                ok = true,
                totalCampaignsOnTwitch = totalSeen,
                campaigns = matched
            )
        } catch (_: Exception) {
            GqlCampaignFetchResult(ok = false)
        }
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
