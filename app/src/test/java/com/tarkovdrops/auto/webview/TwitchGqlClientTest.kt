package com.tarkovdrops.auto.webview

import com.tarkovdrops.auto.data.TargetGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class TwitchGqlClientTest {

    @Test
    fun parsesActiveAndUpcomingTarkovAndArenaCampaignsAndSkipsExpired() {
        val nowMs = Instant.parse("2026-12-29T08:00:00Z").toEpochMilli()
        val json = """
            [{
              "data": {
                "currentUser": {
                  "dropCampaigns": [
                    {
                      "id": "other-1",
                      "name": "Apex Drops",
                      "status": "ACTIVE",
                      "startAt": "2026-12-28T00:00:00Z",
                      "endAt": "2026-12-30T00:00:00Z",
                      "game": { "id": "1", "slug": "apex-legends", "displayName": "Apex Legends" }
                    },
                    {
                      "id": "eft-sub",
                      "name": "Winter 26/27 Sub Reward",
                      "status": "ACTIVE",
                      "startAt": "2026-12-27T15:00:00Z",
                      "endAt": "2027-01-05T14:59:00Z",
                      "game": { "id": "491931", "slug": "escape-from-tarkov", "displayName": "Escape from Tarkov" }
                    },
                    {
                      "id": "eft-day2",
                      "name": "Winter Drops 26/27 day 2",
                      "status": "ACTIVE",
                      "startAt": "2026-12-28T15:00:00Z",
                      "endAt": "2026-12-29T14:59:00Z",
                      "game": { "id": "491931", "slug": "escape-from-tarkov", "displayName": "Escape from Tarkov" }
                    },
                    {
                      "id": "eft-day1-expired",
                      "name": "Winter Drops 26/27 day 1",
                      "status": "EXPIRED",
                      "startAt": "2026-12-27T15:00:00Z",
                      "endAt": "2026-12-28T14:59:00Z",
                      "game": { "id": "491931", "slug": "escape-from-tarkov", "displayName": "Escape from Tarkov" }
                    },
                    {
                      "id": "arena-1",
                      "name": "Arena Winter Drops",
                      "status": "UPCOMING",
                      "startAt": "2027-01-05T15:00:00Z",
                      "endAt": "2027-01-06T14:59:00Z",
                      "game": { "id": "380978759", "slug": "escape-from-tarkov-arena", "displayName": "Escape from Tarkov: Arena" }
                    }
                  ]
                }
              }
            }]
        """.trimIndent()

        val result = TwitchGqlClient.parseDashboardResponse(json, TargetGame.BOTH, nowMs)
        assertTrue(result.ok)
        assertFalse(result.authExpired)
        assertEquals(5, result.totalCampaignsOnTwitch)
        assertEquals(3, result.campaigns.size)
        assertEquals("Winter Drops 26/27 day 2", result.campaigns[0].name)
        assertEquals("eft", result.campaigns[0].gameKey)
        assertEquals("Winter 26/27 Sub Reward", result.campaigns[1].name)
        assertFalse(result.campaigns[1].hasWatchableDrops)
        assertEquals(null, result.campaigns[1].watchableDropCount)
        assertTrue(CampaignRouting.active(result.campaigns, TargetGame.BOTH, nowMs).isEmpty())
        assertEquals("Arena Winter Drops", result.campaigns[2].name)
        assertEquals("arena", result.campaigns[2].gameKey)
        assertEquals("UPCOMING", result.campaigns[2].status)
    }

    @Test
    fun parsesLiveAvailableDropsBatchResponse() {
        val nowMs = Instant.parse("2026-12-29T08:00:00Z").toEpochMilli()
        val json = """
            [{
              "data": {
                "channel": {
                  "id": "106013742",
                  "viewerDropCampaigns": [
                    {
                      "id": "a4acf14d",
                      "name": "Winter 26/27 Sub Reward",
                      "game": { "id": "491931", "name": "Escape from Tarkov" },
                      "endAt": "2027-01-05T14:59:59.999Z",
                      "timeBasedDrops": [
                        { "id": "d1", "name": "Subscription Drops", "requiredMinutesWatched": 0, "startAt": "2026-12-27T15:00:00Z", "endAt": "2027-01-05T14:59:59.999Z" },
                        { "id": "d2", "name": "Quest Drops", "requiredMinutesWatched": 15, "startAt": "2026-12-27T15:00:00Z", "endAt": "2027-01-05T14:59:59.999Z" }
                      ]
                    },
                    {
                      "id": "sub-only-camp",
                      "name": "Pure Sub Only",
                      "game": { "id": "491931", "name": "Escape from Tarkov" },
                      "endAt": "2027-01-05T14:59:59.999Z",
                      "timeBasedDrops": [
                        { "id": "d3", "name": "Sub Only", "requiredMinutesWatched": 0, "startAt": "2026-12-27T15:00:00Z", "endAt": "2027-01-05T14:59:59.999Z" }
                      ]
                    }
                  ]
                }
              }
            }]
        """.trimIndent()

        val result = TwitchGqlClient.parseAvailableDropsBatchResponse(json, TargetGame.BOTH, nowMs)
        assertTrue(result.ok)
        assertEquals(2, result.campaigns.size)
        val watchable = result.campaigns.first { it.id == "a4acf14d" }
        assertTrue(watchable.hasWatchableDrops)
        assertEquals(2, watchable.dropCount)
        assertNotNull(watchable.startAtMs)
        assertNotNull(watchable.endAtMs)
        val subOnly = result.campaigns.first { it.id == "sub-only-camp" }
        assertFalse(subOnly.hasWatchableDrops)
    }

    @Test
    fun balancesEftAndArenaChannelsWhenSamplingBoth() {
        val liveTargets = listOf(
            "eft1" to "eft",
            "eft2" to "eft",
            "eft3" to "eft",
            "eft4" to "eft",
            "arena1" to "arena",
            "arena2" to "arena"
        )
        val sampled = TwitchGqlClient.selectBalancedSampleIds(liveTargets, TargetGame.BOTH, maxCount = 4)
        assertEquals(listOf("eft1", "eft2", "arena1", "arena2"), sampled)
    }

    @Test
    fun parsesLiveChannelBatchAndPrioritizesDistinctGames() {
        val json = """
            [{
              "data": {
                "u0": { "id": "106013742", "stream": { "id": "1", "game": { "slug": "escape-from-tarkov", "displayName": "Escape from Tarkov" } } },
                "u1": { "id": "999", "stream": null },
                "u2": { "id": "222", "stream": { "id": "2", "game": { "slug": "escape-from-tarkov-arena", "displayName": "Escape from Tarkov: Arena" } } }
              }
            }]
        """.trimIndent()

        val channels = TwitchGqlClient.parseLiveChannelsBatch(json, TargetGame.BOTH)
        assertEquals(2, channels.size)
        assertEquals("106013742" to "eft", channels[0])
        assertEquals("222" to "arena", channels[1])
    }

    @Test
    fun detectsExpiredAuthWhenCurrentUserIsNull() {
        val json = """[{"data":{"currentUser":null}}]"""
        val result = TwitchGqlClient.parseDashboardResponse(json, TargetGame.BOTH)
        assertFalse(result.ok)
        assertTrue(result.authExpired)
    }
    @Test fun threeConcurrentCampaignsSameTitleAndMixedSubscriptionReward() {
        // Public example IDs only in this fixture; production routes by actual fetched data and explicit rows.
        val now = Instant.parse("2027-01-03T00:00:00Z").toEpochMilli()
        val day="866e604b-c43b-4213-9a9f-3f0290502aa0"; val named="a93e191c-b866-427c-8b15-845c82a2501f"; val sub="a4acf14d-9ecc-4689-abee-b3eb9601c99e"
        fun camp(id: String, name: String, rewards: List<org.json.JSONObject>) = org.json.JSONObject().put("id",id).put("name",name)
            .put("status","ACTIVE").put("game",org.json.JSONObject().put("slug","escape-from-tarkov"))
            .put("timeBasedDrops",org.json.JSONArray(rewards))
        fun reward(m: Int,subs: Int=0,done: Boolean=false) = org.json.JSONObject().put("requiredMinutesWatched",m).put("requiredSubs",subs)
            .put("self",org.json.JSONObject().put("currentMinutesWatched",if(done)m else 0).put("isClaimed",done))
        val raw=org.json.JSONArray(listOf(camp(day,"Winter Drops day 7",(1..10).map { reward(30*it) }),
            camp(named,"Winter Drops day 7",(1..5).map { reward(60*it) }),camp(sub,"Winter 26/27 Sub Reward",listOf(reward(15),reward(15,5)))))
        val campaigns=TwitchGqlClient.parsePageCampaigns(raw,TargetGame.EFT_ONLY,now)
        assertEquals(setOf(day,named,sub),campaigns.map{it.id}.toSet())
        assertEquals(listOf(10,5,1),campaigns.map{it.watchableDropCount})
        val mixedDone=TwitchGqlClient.parsePageCampaigns(org.json.JSONArray(listOf(camp(sub,"Winter 26/27 Sub Reward",listOf(reward(15,done=true),reward(15,5))))),TargetGame.EFT_ONLY,now).single()
        assertEquals(WatchProgress.COMPLETE,mixedDone.watchProgress)
        assertTrue(CampaignRouting.pendingWatch(listOf(mixedDone),TargetGame.EFT_ONLY,now).isEmpty())
        val rows=listOf(ParticipantRule("eft",emptyList(),true,day,"general",true,true),ParticipantRule("eft",listOf("battlestategames","huntpremier"),false,named,"named",true,true))
        val scope=CampaignRouting.playbackScope(campaigns,TargetGame.EFT_ONLY,now,"eft",rows,true)
        assertEquals(setOf("battlestategames","huntpremier"),scope.namedLogins);assertFalse(scope.allowsGeneralFallback(true))
        assertEquals(setOf("eft"),CampaignRouting.pendingPageGames(campaigns,TargetGame.EFT_ONLY,now,rows,setOf()))
        assertTrue(CampaignRouting.pendingPageGames(campaigns,TargetGame.EFT_ONLY,now,rows,setOf(day,named,sub)).isEmpty())
        val unknown=TwitchGqlClient.parsePageCampaigns(org.json.JSONArray(listOf(camp(sub,"Unknown reward",listOf(org.json.JSONObject().put("id","missing"))))),TargetGame.EFT_ONLY,now).single()
        assertFalse(unknown.hasWatchableDrops);assertEquals(null,unknown.watchableDropCount)
    }

    @Test fun exactPerChannelCoverageAndExplicitManualFallback() {
        val now=Instant.parse("2027-01-03T00:00:00Z").toEpochMilli()
        val raw="""[{"data":{"channel":{"id":"100","viewerDropCampaigns":[{"id":"general","name":"Daily","status":"ACTIVE","game":{"slug":"escape-from-tarkov"},"timeBasedDrops":[{"requiredMinutesWatched":30}]},{"id":"named","name":"Extra","status":"ACTIVE","game":{"slug":"escape-from-tarkov"},"timeBasedDrops":[{"requiredMinutesWatched":60}]},{"id":"paid","name":"Paid","status":"ACTIVE","game":{"slug":"escape-from-tarkov"},"timeBasedDrops":[{"requiredMinutesWatched":30,"requiredSubs":5}]}]}}}]"""
        assertEquals(setOf("general","named"),TwitchGqlClient.verifiedCampaignResponse(raw,"100",TargetGame.EFT_ONLY,"eft",setOf("general","named"),now)?.map{it.id}?.toSet())
        assertEquals(null,TwitchGqlClient.verifiedCampaignResponse(raw,"101",TargetGame.EFT_ONLY,"eft",setOf("general","named"),now))
        assertEquals(null,TwitchGqlClient.verifiedCampaignResponse(raw,"100",TargetGame.EFT_ONLY,"eft",setOf("general","missing"),now))
        assertEquals(null,TwitchGqlClient.verifiedCampaignResponse(raw,"100",TargetGame.EFT_ONLY,"eft",setOf("paid"),now))
        assertEquals(setOf("general","named"),TwitchGqlClient.verifiedManualCampaignResponse(raw,"100",TargetGame.EFT_ONLY,"eft",now)?.map{it.id}?.toSet())
        assertEquals(null,TwitchGqlClient.verifiedManualCampaignResponse(raw,"101",TargetGame.EFT_ONLY,"eft",now))
        val omittedId=raw.replace("\"id\":\"100\",", "")
        assertEquals(setOf("general","named"),TwitchGqlClient.verifiedManualCampaignResponse(omittedId,"100",TargetGame.EFT_ONLY,"eft",now)?.map{it.id}?.toSet())
    }

}
