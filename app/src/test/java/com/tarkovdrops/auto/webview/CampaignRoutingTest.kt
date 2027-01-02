package com.tarkovdrops.auto.webview

import com.tarkovdrops.auto.data.TargetGame
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class CampaignRoutingTest {
    private val now = Instant.parse("2027-01-02T06:00:00Z").toEpochMilli()
    private fun campaign(id: String, access: ChannelAccess, logins: List<String> = emptyList(),
                         game: String = "eft", progress: WatchProgress = WatchProgress.UNKNOWN,
                         end: Long = now + 3600000, start: Long = now - 3600000) =
        GqlDropCampaign(id, game, "Escape from Tarkov", "Same title", "ACTIVE", start, end,
            channelAccess = access, allowedChannelLogins = logins, watchProgress = progress)

    @Test fun parsesBothSameTitleCampaignsAndDifferentParticipatingChannels() {
        val json = """[{"data":{"currentUser":{"dropCampaigns":[
          {"id":"daily","name":"Winter reward","status":"ACTIVE","game":{"slug":"escape-from-tarkov"},"allow":{"isEnabled":false},"timeBasedDrops":[{"requiredMinutesWatched":30}]},
          {"id":"extra","name":"Winter reward","status":"ACTIVE","game":{"slug":"escape-from-tarkov"},"allow":{"isEnabled":true,"channels":[{"name":"FutureCreator"},{"login":"OtherEventHost"}]},"timeBasedDrops":[{"requiredMinutesWatched":60},{"requiredMinutesWatched":120},{"requiredMinutesWatched":0}]}
        ]}}}]"""
        val res = TwitchGqlClient.parseDashboardResponse(json, TargetGame.BOTH, now)
        assertEquals(setOf("daily", "extra"), res.campaigns.map { it.id }.toSet())
        val extra = res.campaigns.first { it.id == "extra" }
        assertEquals(ChannelAccess.RESTRICTED, extra.channelAccess)
        assertEquals(listOf("futurecreator", "othereventhost"), extra.allowedChannelLogins)
        assertEquals(2, extra.watchableDropCount)
        assertEquals(listOf("futurecreator", "othereventhost"), CampaignRouting.preferredChannels(res.campaigns, TargetGame.BOTH, now, "eft"))
    }

    @Test fun choosesMaximumCoverageAcrossThreeCampaigns() {
        val list = listOf(campaign("a", ChannelAccess.RESTRICTED, listOf("early", "both")),
            campaign("b", ChannelAccess.RESTRICTED, listOf("both", "late")), campaign("c", ChannelAccess.ALL))
        assertEquals("both", CampaignRouting.preferredChannels(list, TargetGame.BOTH, now, "eft", listOf("early" )).first())
    }

    @Test fun excludesCompletedExpiredUpcomingAndOtherGame() {
        val list = listOf(campaign("done", ChannelAccess.RESTRICTED, listOf("done"), progress = WatchProgress.COMPLETE),
            campaign("expired", ChannelAccess.RESTRICTED, listOf("old"), end = now),
            campaign("future", ChannelAccess.RESTRICTED, listOf("future"), start = now+1),
            campaign("arena", ChannelAccess.RESTRICTED, listOf("arena"), game="arena"),
            campaign("ok", ChannelAccess.RESTRICTED, listOf("valid")))
        assertEquals(listOf("valid"), CampaignRouting.preferredChannels(list, TargetGame.EFT_ONLY, now, "eft"))
        assertTrue(CampaignRouting.preferredChannels(list, TargetGame.EFT_ONLY, now, "arena").isEmpty())
    }

    @Test fun unidentifiedPageRulesCanRankWithoutChangingIds() {
        val rules = CampaignRouting.parseRules(JSONArray("""[
          {"gameKey":"eft","logins":["FutureCreator","Shared"],"unrestricted":false},
          {"gameKey":"eft","logins":["Shared","Other"],"unrestricted":false},
          {"gameKey":"eft","logins":[],"unrestricted":true},
          {"gameKey":"arena","logins":["Foreign"],"unrestricted":false},
          {"gameKey":"eft","logins":["../bad","x/evil"],"unrestricted":false}
        ]"""), TargetGame.EFT_ONLY)
        val campaigns = listOf(campaign("unknown", ChannelAccess.UNKNOWN))
        assertEquals(3, rules.size)
        assertEquals("shared", CampaignRouting.preferredChannels(campaigns, TargetGame.EFT_ONLY, now, "eft", rules=rules).first())
        assertEquals(listOf("unknown"), CampaignRouting.active(campaigns, TargetGame.EFT_ONLY, now).map { it.id })
    }

    @Test fun pageDetailEnrichesByIdAndDoesNotEraseKnownCampaigns() {
        val list = listOf(campaign("a", ChannelAccess.UNKNOWN), campaign("b", ChannelAccess.ALL))
        val page = JSONArray("""[{"id":"a","name":"Same title","game":{"slug":"escape-from-tarkov"},"allow":{"isEnabled":true,"channels":[{"login":"later"}]},"timeBasedDrops":[{"requiredMinutesWatched":60,"self":{"currentMinutesWatched":20,"isClaimed":false}}]}]""")
        val merged = CampaignRouting.merge(list, TwitchGqlClient.parsePageCampaigns(page, TargetGame.BOTH, now))
        assertEquals(setOf("a","b"), merged.map { it.id }.toSet())
        assertEquals(WatchProgress.PENDING, merged.first().watchProgress)
        assertEquals(listOf("later"), CampaignRouting.preferredChannels(merged, TargetGame.BOTH, now, "eft"))
    }

    @Test fun missingMalformedAndDisabledAccessAreNotGuessed() {
        assertEquals(ChannelAccess.UNKNOWN, TwitchGqlClient.parseChannelAccess(JSONObject()).first)
        assertEquals(ChannelAccess.UNKNOWN, TwitchGqlClient.parseChannelAccess(JSONObject("""{"allow":{"isEnabled":true}}""")).first)
        assertEquals(ChannelAccess.ALL, TwitchGqlClient.parseChannelAccess(JSONObject("""{"allow":{"isEnabled":false,"channels":[{"name":"ignore"}]}}""")).first)
        val (access, logins) = TwitchGqlClient.parseChannelAccess(JSONObject("""{"allow":{"isEnabled":true,"channels":[{"id":"123"},{"name":"bad/path"}]}}"""))
        assertEquals(ChannelAccess.RESTRICTED, access)
        assertTrue(logins.isEmpty())
    }

    @Test fun subOnlyAndNoEvidenceDoNotRoute() {
        val unknown = campaign("u", ChannelAccess.UNKNOWN)
        val sub = campaign("s", ChannelAccess.RESTRICTED, listOf("notwatchable")).copy(hasWatchableDrops=false)
        assertTrue(CampaignRouting.preferredChannels(listOf(unknown, sub), TargetGame.BOTH, now, "eft").isEmpty())
        assertTrue(CampaignRouting.needsPage(listOf(unknown), TargetGame.BOTH, now))
    }
    @Test fun partialRefreshRetainsDistinctIdsButExpiresOldEvidence() {
        val before = listOf(SeenCampaign(campaign("a", ChannelAccess.ALL), now, now),
            SeenCampaign(campaign("b", ChannelAccess.RESTRICTED, listOf("newhost")), now, now))
        val partial = CampaignRouting.retainPartial(before, listOf(campaign("a", ChannelAccess.UNKNOWN)), TargetGame.BOTH, now+1000)
        assertEquals(setOf("a","b"), partial.map { it.campaign.id }.toSet())
        assertEquals(listOf("newhost"), CampaignRouting.preferredChannels(partial.map { it.campaign }, TargetGame.BOTH, now+1000, "eft"))
        val later = CampaignRouting.retainPartial(partial, listOf(campaign("a", ChannelAccess.UNKNOWN)), TargetGame.BOTH, now+901000)
        assertEquals(listOf("a"), later.map { it.campaign.id })
        assertEquals(ChannelAccess.UNKNOWN, later.first().campaign.channelAccess)
    }
    @Test fun overlappingCampaignsPreventFalseCompletionFromOneVisibleCard() {
        val regular = campaign("regular", ChannelAccess.ALL).copy(watchableDropCount=10)
        val extra = campaign("extra", ChannelAccess.RESTRICTED, listOf("nextcreator")).copy(watchableDropCount=5)
        assertTrue(CampaignRouting.blocksCompletion(listOf(regular,extra), TargetGame.BOTH, now, 10, true))
        assertFalse(CampaignRouting.blocksCompletion(listOf(regular,extra), TargetGame.BOTH, now, 15, true))
        assertFalse(CampaignRouting.blocksCompletion(listOf(regular,extra.copy(watchProgress=WatchProgress.COMPLETE)), TargetGame.BOTH, now, 10, true))
        assertTrue(CampaignRouting.blocksCompletion(listOf(regular,extra.copy(watchProgress=WatchProgress.PENDING)), TargetGame.BOTH, now, 15, false))
        assertFalse(CampaignRouting.blocksCompletion(listOf(regular,extra.copy(watchableDropCount=null)), TargetGame.BOTH, now, 10, true))
    }

    @Test fun partialDirectUnrestrictedListStillUsesAllCampaignPageParticipants() {
        val general = campaign("general", ChannelAccess.ALL)
        val subOnly = campaign("subscription", ChannelAccess.ALL).copy(hasWatchableDrops=false, watchableDropCount=0)
        val rules = listOf(ParticipantRule("eft", listOf("futurehost", "sharedhost"), false),
            ParticipantRule("eft", listOf("sharedhost", "anotherhost"), false),
            ParticipantRule("eft", emptyList(), true))
        assertEquals("sharedhost", CampaignRouting.preferredChannels(listOf(general,subOnly), TargetGame.BOTH, now, "eft",
            listOf("ordinary"), rules).first())
    }

    @Test fun knownRestrictedPlusUnseenPageCampaignRanksOverlap() {
        val known = campaign("existing", ChannelAccess.RESTRICTED, listOf("earlier", "shared"))
        val rules = listOf(ParticipantRule("eft", listOf("earlier", "shared"), false),
            ParticipantRule("eft", listOf("shared", "later"), false))
        assertEquals("shared", CampaignRouting.preferredChannels(listOf(known), TargetGame.BOTH, now, "eft",
            listOf("earlier"), rules).first())
    }

    @Test fun completedOrNonWatchableKnownParticipantListsAreNotReintroduced() {
        val done = campaign("done", ChannelAccess.RESTRICTED, listOf("finished"), progress=WatchProgress.COMPLETE)
        val sub = campaign("sub", ChannelAccess.RESTRICTED, listOf("subscriber")).copy(hasWatchableDrops=false)
        val rules = listOf(ParticipantRule("eft", listOf("finished"), false),
            ParticipantRule("eft", listOf("subscriber"), false), ParticipantRule("eft", listOf("newhost"), false),
            ParticipantRule("arena", listOf("othergame"), false))
        assertEquals(listOf("newhost"), CampaignRouting.preferredChannels(listOf(done,sub), TargetGame.EFT_ONLY, now, "eft", rules=rules))
    }
    @Test fun partialPageCannotEraseConfirmedOtherGameOrDates() {
        val direct = JSONObject("""{"active":true,"eftActive":true,"arenaActive":true,"eftTitle":"A","arenaTitle":"B","endTimeTexts":["one","two"],"totalCampaigns":4}""")
        val page = JSONObject("""{"active":true,"eftActive":true,"arenaActive":false,"eftTitle":"C","endTimeTexts":["three"],"totalCampaigns":1}""")
        val merged = CampaignRouting.mergePageCheck(direct,page)!!
        assertTrue(merged.optBoolean("eftActive")); assertTrue(merged.optBoolean("arenaActive"))
        assertEquals(4,merged.optInt("totalCampaigns")); assertEquals(3,merged.optJSONArray("endTimeTexts")!!.length())
        assertTrue(CampaignRouting.mergePageCheck(direct,JSONObject("""{"loggedOut":true}"""))!!.optBoolean("loggedOut"))
        assertSame(direct,CampaignRouting.mergePageCheck(direct,null))
    }
}
