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

    private fun row(vararg names: String, id: String? = null, game: String = "eft", key: String = names.joinToString("/")) =
        ParticipantRule(game, names.toList(), names.isEmpty(), id, key.ifBlank { "general" }, true, true)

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
        assertEquals(listOf("futurecreator", "othereventhost"), CampaignRouting.preferredChannels(res.campaigns, TargetGame.BOTH, now, "eft", rules=listOf(row("futurecreator","othereventhost",id="extra"))))
    }

    @Test fun choosesMaximumCoverageAcrossThreeCampaigns() {
        val list = listOf(campaign("a", ChannelAccess.RESTRICTED, listOf("early", "both")),
            campaign("b", ChannelAccess.RESTRICTED, listOf("both", "late")), campaign("c", ChannelAccess.ALL))
        assertEquals("both", CampaignRouting.preferredChannels(list, TargetGame.BOTH, now, "eft", listOf("early" ), listOf(row("early","both",id="a"),row("both","late",id="b"))).first())
    }

    @Test fun excludesCompletedExpiredUpcomingAndOtherGame() {
        val list = listOf(campaign("done", ChannelAccess.RESTRICTED, listOf("done"), progress = WatchProgress.COMPLETE),
            campaign("expired", ChannelAccess.RESTRICTED, listOf("old"), end = now),
            campaign("future", ChannelAccess.RESTRICTED, listOf("future"), start = now+1),
            campaign("arena", ChannelAccess.RESTRICTED, listOf("arena"), game="arena"),
            campaign("ok", ChannelAccess.RESTRICTED, listOf("valid")))
        assertEquals(listOf("valid"), CampaignRouting.preferredChannels(list, TargetGame.EFT_ONLY, now, "eft", rules=listOf(row("done",id="done"), row("old",id="expired"), row("future",id="future"),row("valid",id="ok"))))
        assertTrue(CampaignRouting.preferredChannels(list, TargetGame.EFT_ONLY, now, "arena").isEmpty())
    }

    @Test fun unidentifiedPageRulesCanRankWithoutChangingIds() {
        val rules = CampaignRouting.parseRules(JSONArray("""[
          {"gameKey":"eft","logins":["FutureCreator","Shared"],"unrestricted":false,"scopeKey":"row1","watchable":true,"active":true},
          {"gameKey":"eft","logins":["Shared","Other"],"unrestricted":false,"scopeKey":"row2","watchable":true,"active":true},
          {"gameKey":"eft","logins":[],"unrestricted":true,"scopeKey":"row3","watchable":true,"active":true},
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
        assertEquals(listOf("later"), CampaignRouting.preferredChannels(merged, TargetGame.BOTH, now, "eft", rules=listOf(row("later",id="a"))))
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
        val sub = campaign("s", ChannelAccess.RESTRICTED, listOf("notwatchable")).copy(hasWatchableDrops=false,watchableDropCount=0)
        assertTrue(CampaignRouting.preferredChannels(listOf(unknown, sub), TargetGame.BOTH, now, "eft").isEmpty())
        assertTrue(CampaignRouting.needsPage(listOf(unknown), TargetGame.BOTH, now))
    }
    @Test fun partialRefreshRetainsDistinctIdsButExpiresOldEvidence() {
        val before = listOf(SeenCampaign(campaign("a", ChannelAccess.ALL), now, now),
            SeenCampaign(campaign("b", ChannelAccess.RESTRICTED, listOf("newhost")), now, now))
        val partial = CampaignRouting.retainPartial(before, listOf(campaign("a", ChannelAccess.UNKNOWN)), TargetGame.BOTH, now+1000)
        assertEquals(setOf("a","b"), partial.map { it.campaign.id }.toSet())
        assertEquals(listOf("newhost"), CampaignRouting.preferredChannels(partial.map { it.campaign }, TargetGame.BOTH, now+1000, "eft", rules=listOf(row("newhost",id="b"))))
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
        val rules = listOf(row("futurehost","sharedhost"),
            row("sharedhost","anotherhost"),
            row())
        assertEquals("sharedhost", CampaignRouting.preferredChannels(listOf(general,subOnly), TargetGame.BOTH, now, "eft",
            listOf("ordinary"), rules).first())
    }

    @Test fun knownRestrictedPlusUnseenPageCampaignRanksOverlap() {
        val known = campaign("existing", ChannelAccess.RESTRICTED, listOf("earlier", "shared"))
        val rules = listOf(row("earlier","shared",id="existing"),
            row("shared","later"))
        assertEquals("shared", CampaignRouting.preferredChannels(listOf(known), TargetGame.BOTH, now, "eft",
            listOf("earlier"), rules).first())
    }

    @Test fun completedOrNonWatchableKnownParticipantListsAreNotReintroduced() {
        val done = campaign("done", ChannelAccess.RESTRICTED, listOf("finished"), progress=WatchProgress.COMPLETE)
        val sub = campaign("sub", ChannelAccess.RESTRICTED, listOf("subscriber")).copy(hasWatchableDrops=false,watchableDropCount=0)
        val rules = listOf(row("finished",id="done"),
            row("subscriber",id="sub"), row("newhost"),
            row("othergame",game="arena"))
        assertEquals(listOf("newhost"), CampaignRouting.preferredChannels(listOf(done,sub), TargetGame.EFT_ONLY, now, "eft", rules=rules))
    }
    @Test fun explicitAdditionalOnlyExcludesUnlistedGqlNamesAndGeneral() {
        val list=listOf(campaign("general",ChannelAccess.ALL),campaign("named",ChannelAccess.RESTRICTED,listOf("battlestategames","huntpremier","unlisted")))
        val rows=listOf(row(id="general"),row("battlestategames","huntpremier",id="named"))
        val scope=CampaignRouting.playbackScope(list,TargetGame.EFT_ONLY,now,"eft",rows,true)
        assertEquals(setOf("battlestategames","huntpremier"),scope.namedLogins)
        assertTrue(scope.confirmedNamed("huntpremier"))
        assertFalse(scope.named("unlisted")); assertFalse(scope.allowsGeneralFallback(true))
        assertFalse(scope.allowsChannel("ordinary",true))
    }
    @Test fun futureNamesAndExactScopeDoNotInventCampaignId() {
        val list=listOf(campaign("general",ChannelAccess.ALL),campaign("named",ChannelAccess.RESTRICTED,listOf("oldhost")))
        val scope=CampaignRouting.playbackScope(list,TargetGame.EFT_ONLY,now,"eft",listOf(row("futurehost","anotherfuture")),false)
        assertTrue(scope.named("futurehost")); assertFalse(scope.confirmedNamed("futurehost")); assertFalse(scope.named("oldhost"))
    }
    @Test fun missingScopePaidInactiveAndConflictingSameIdNeverBecomeCandidates() {
        val named=campaign("n",ChannelAccess.RESTRICTED,listOf("a1","b2"));val paid=campaign("p",ChannelAccess.RESTRICTED,listOf("paidhost")).copy(hasWatchableDrops=false,watchableDropCount=0)
        val rows=listOf(row("a1",id="n",key="one"),row("b2",id="n",key="two"), row("paidhost",id="p"),
            ParticipantRule("eft",listOf("unscoped"),false),row("inactive").copy(active=false))
        assertTrue(CampaignRouting.preferredChannels(listOf(named,paid),TargetGame.EFT_ONLY,now,"eft",rules=rows).isEmpty())
    }
    @Test fun generalOnlyAfterCompleteTrustedScanAndNamedFinished() {
        val list=listOf(campaign("general",ChannelAccess.ALL),campaign("named",ChannelAccess.RESTRICTED,listOf("oldhost"),progress=WatchProgress.COMPLETE))
        val rows=listOf(row(id="general"),row("oldhost",id="named"))
        val partial=CampaignRouting.playbackScope(list,TargetGame.EFT_ONLY,now,"eft",rows,false)
        val full=CampaignRouting.playbackScope(list,TargetGame.EFT_ONLY,now,"eft",rows,true)
        assertFalse(partial.allowsGeneralFallback(false)); assertFalse(full.namedPending); assertTrue(full.allowsGeneralFallback(false))
        assertFalse(CampaignRouting.playbackScope(list,TargetGame.EFT_ONLY,now,"eft",emptyList(),true).allowsGeneralFallback(false))
    }
    @Test fun emptyGqlAclIsUnknownAndPartialMergeDoesNotBroaden() {
        assertEquals(ChannelAccess.UNKNOWN,TwitchGqlClient.parseChannelAccess(JSONObject("""{"allow":{"isEnabled":true,"channels":[]}}""")).first)
        val old=campaign("n",ChannelAccess.RESTRICTED,listOf("visible")); val fresh=old.copy(channelAccess=ChannelAccess.UNKNOWN,allowedChannelLogins=emptyList())
        assertEquals(old.allowedChannelLogins,TwitchGqlClient.mergeCampaign(old,fresh).allowedChannelLogins)
        assertTrue(CampaignRouting.playbackScope(listOf(old),TargetGame.EFT_ONLY,now,"eft",emptyList(),false).namedPending)
        assertTrue(CampaignRouting.preferredChannels(listOf(old),TargetGame.EFT_ONLY,now,"eft").isEmpty())
    }
    @Test fun finishedUnboundSubsetDoesNotKeepNamedWaitForever() {
        val list=listOf(campaign("general",ChannelAccess.ALL),campaign("done",ChannelAccess.RESTRICTED,listOf("visible","hidden"),progress=WatchProgress.COMPLETE))
        val scope=CampaignRouting.playbackScope(list,TargetGame.EFT_ONLY,now,"eft",listOf(row(id="general"),row("visible")),true)
        assertFalse(scope.namedPending); assertTrue(scope.allowsGeneralFallback(false))
    }
    @Test fun sameIdDuplicateMergeNeverBroadensRestriction() {
        val restricted=campaign("n",ChannelAccess.RESTRICTED,listOf("visible"))
        val broader=restricted.copy(channelAccess=ChannelAccess.ALL,allowedChannelLogins=emptyList())
        assertEquals(ChannelAccess.RESTRICTED,TwitchGqlClient.mergeCampaign(restricted,broader).channelAccess)
        val hidden=restricted.copy(allowedChannelLogins=emptyList())
        assertEquals(listOf("visible"),TwitchGqlClient.mergeCampaign(restricted,hidden).allowedChannelLogins)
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

    @Test fun completeNamedPageDoesNotRequireCatalogAndUnknownGeneralNeedsProof() {
        val scope = CampaignRouting.playbackScope(emptyList(), TargetGame.EFT_ONLY, now, "eft", listOf(row(id="general")), true)
        assertTrue(scope.allowsGeneralFallback(false))
        val unknown=campaign("general",ChannelAccess.UNKNOWN)
        assertTrue(CampaignRouting.playbackScope(listOf(unknown),TargetGame.BOTH,now,"eft",listOf(row(id="general")),true).allowsGeneralFallback(false))
        assertFalse(CampaignRouting.playbackScope(listOf(unknown,campaign("unresolved",ChannelAccess.UNKNOWN)),TargetGame.BOTH,now,"eft",listOf(row(id="general")),true).allowsGeneralFallback(false))
        assertFalse(CampaignRouting.playbackScope(listOf(unknown),TargetGame.BOTH,now,"eft",listOf(row(id="general")),false).allowsGeneralFallback(false))
    }

    @Test fun namedOnlyPerGameAndNoGqlUnlistedFallback() {
        val campaigns=listOf(campaign("eftGeneral",ChannelAccess.ALL),campaign("arenaNamed",ChannelAccess.RESTRICTED,listOf("explicit","unlisted"),game="arena"))
        val rules=listOf(row(id="eftGeneral"),row("explicit",id="arenaNamed",game="arena"))
        val eft=CampaignRouting.playbackScope(campaigns,TargetGame.BOTH,now,"eft",rules,true)
        val arena=CampaignRouting.playbackScope(campaigns,TargetGame.BOTH,now,"arena",rules,true)
        assertTrue(eft.allowsGeneralFallback(eft.namedPending));assertFalse(arena.allowsGeneralFallback(arena.namedPending))
        assertFalse(arena.allowsChannel("unlisted",arena.namedPending))
        assertTrue(CampaignRouting.preferredChannels(campaigns,TargetGame.BOTH,now,"arena").isEmpty())
    }

    @Test fun newExplicitIdMayShareAnOlderCampaignChannel() {
        val done=campaign("done",ChannelAccess.RESTRICTED,listOf("shared","unlisted"),progress=WatchProgress.COMPLETE)
        val rules=listOf(row("shared",id="newId"))
        assertEquals(listOf("shared"),CampaignRouting.preferredChannels(listOf(done),TargetGame.EFT_ONLY,now,"eft",rules=rules))
        assertTrue(CampaignRouting.blocksCompletion(listOf(done),TargetGame.EFT_ONLY,now,1,true,rules))
    }

    @Test fun partialProgressAndAccessDoNotResurrectCompletedCampaign() {
        val old=campaign("n",ChannelAccess.RESTRICTED,listOf("shown"),progress=WatchProgress.COMPLETE)
        val partial=old.copy(channelAccess=ChannelAccess.ALL,allowedChannelLogins=emptyList(),watchProgress=WatchProgress.UNKNOWN)
        val seen=CampaignRouting.retainPartial(listOf(SeenCampaign(old,now,now)),listOf(partial),TargetGame.BOTH,now+100)
        assertEquals(WatchProgress.COMPLETE,seen.single().campaign.watchProgress)
        assertEquals(listOf("shown"),seen.single().campaign.allowedChannelLogins)
        assertEquals(now,seen.single().accessAtMs)
        assertEquals("ACTIVE",TwitchGqlClient.mergeCampaign(old.copy(status="UPCOMING"),old).status)
    }

    @Test fun deadlineBreaksEqualCoverageAndUserPreferenceTies() {
        val a=campaign("later",ChannelAccess.RESTRICTED,listOf("latehost"),end=now+2000)
        val b=campaign("earlier",ChannelAccess.RESTRICTED,listOf("soonhost"),end=now+1000)
        val rules=listOf(row("latehost",id="later"),row("soonhost",id="earlier"))
        assertEquals("soonhost",CampaignRouting.preferredChannels(listOf(a,b),TargetGame.EFT_ONLY,now,"eft",listOf("latehost"),rules).first())
    }

    @Test fun domOnlyPendingPreventsFalseAllDone() {
        val general=campaign("general",ChannelAccess.ALL).copy(watchableDropCount=2)
        assertTrue(CampaignRouting.blocksCompletion(listOf(general),TargetGame.EFT_ONLY,now,2,true,listOf(row("newhost",id="new"))))
        assertFalse(CampaignRouting.blocksCompletion(listOf(general),TargetGame.EFT_ONLY,now,2,true,listOf(row(id="general"))))
    }

    @Test fun arenaNamedCandidateIsNotMistakenForEftDuringAd() {
        val general=CampaignRouting.PlaybackScope(emptySet(),false,true)
        val named=CampaignRouting.PlaybackScope(setOf("arena_host"),true,false)
        val scopes=listOf("eft" to general,"arena" to named)
        assertEquals("arena",CampaignRouting.chooseGameForCandidate("arena_host","unknown",scopes))
        assertEquals("arena",CampaignRouting.chooseGameForCandidate("arena_host","arena",scopes))
        assertNull(CampaignRouting.chooseGameForCandidate("ordinary","arena",scopes))
        assertEquals("eft",CampaignRouting.chooseGameForCandidate("ordinary","unknown",scopes))
    }

    @Test fun refreshComparisonDoesNotPreemptEligibleCurrentChannelOnUnchangedRanking() {
        assertFalse(CampaignRouting.shouldSwitchAfterRefresh("c3",listOf("c2","c3"),listOf("c2","c3")))
        assertTrue(CampaignRouting.shouldSwitchAfterRefresh("c3",listOf("c2","c3"),listOf("new","c3")))
        assertFalse(CampaignRouting.shouldSwitchAfterRefresh("c3",listOf("c2","c3"),emptyList()))
        assertTrue(CampaignRouting.shouldSwitchAfterRefresh("c3",listOf("c2","c3"),listOf("c2")))
    }

    @Test fun blankOrUnobservedScanNeverCountsAsComplete() {
        assertFalse(CampaignRouting.settledScanStep(0,true,true,false,0))
        assertFalse(CampaignRouting.settledScanStep(1,true,false,false,2))
        assertFalse(CampaignRouting.settledScanStep(1,true,true,true,2))
        assertTrue(CampaignRouting.settledScanStep(0,false,true,false,1))
        assertTrue(CampaignRouting.settledScanStep(1,true,true,false,2))
    }

    @Test fun explicitInventoryCompletionSettlesOnlyTheExactCampaignId() {
        val named=campaign("named",ChannelAccess.RESTRICTED,listOf("host"),progress=WatchProgress.PENDING)
        val other=campaign("other",ChannelAccess.RESTRICTED,listOf("otherhost"),progress=WatchProgress.PENDING)
        val rules=listOf(row("host",id="named"))
        assertFalse(CampaignRouting.blocksCompletion(listOf(named),TargetGame.BOTH,now,1,true,rules,setOf("named")))
        assertTrue(CampaignRouting.blocksCompletion(listOf(named,other),TargetGame.BOTH,now,1,true,rules,setOf("named")))
        assertFalse(CampaignRouting.blocksCompletion(emptyList(),TargetGame.BOTH,now,1,true,rules,setOf("named")))
        assertTrue(CampaignRouting.blocksCompletion(emptyList(),TargetGame.BOTH,now,1,true,rules,setOf("wrongId")))
    }
    @Test fun partialPageKeepsIndependentStableRowsWithoutExtendingTheirEvidence() {
        val original=CampaignRouting.retainPageRules(emptyList(),listOf(row("first",id="one"),row("second",id="two")),true,now)
        val partial=CampaignRouting.retainPageRules(original,listOf(row("third",id="three")),false,now+100)
        assertEquals(setOf("first","second","third"),CampaignRouting.freshPageRules(partial,now+100).flatMap { it.logins }.toSet())
        val replaced=CampaignRouting.retainPageRules(partial,listOf(row("newfirst",id="one")),false,now+200)
        assertEquals(setOf("newfirst","second","third"),CampaignRouting.freshPageRules(replaced,now+200).flatMap { it.logins }.toSet())
        assertEquals(setOf("newfirst","third"),CampaignRouting.freshPageRules(replaced,now+900001).flatMap { it.logins }.toSet())
        assertEquals(listOf("only"),CampaignRouting.retainPageRules(replaced,listOf(row("only",id="four")),true,now+300).flatMap { it.rule.logins })
    }

    @Test fun freshUnboundScopeNeverInheritsAnotherWebViewsNames() {
        val prior=CampaignRouting.retainPageRules(emptyList(),listOf(row("oldhost",key="row:1")),true,now)
        val empty=CampaignRouting.retainPageRules(prior,emptyList(),false,now+100)
        assertEquals(listOf("oldhost"),CampaignRouting.freshPageRules(empty,now+100).flatMap { it.logins })
        assertTrue(CampaignRouting.freshPageRules(empty,now+900001).isEmpty())
        val next=CampaignRouting.retainPageRules(prior,listOf(row("newhost",key="row:1")),false,now+200)
        assertEquals(listOf("newhost"),CampaignRouting.freshPageRules(next,now+200).flatMap { it.logins })
        assertFalse(CampaignRouting.shouldSwitchAfterRefresh("oldhost",listOf("oldhost"),listOf("newhost"),true))
        assertTrue(CampaignRouting.shouldSwitchAfterRefresh("oldhost",listOf("oldhost"),listOf("newhost"),false))
    }

    @Test fun exactInventoryCompletionSettlesUnboundSubsetWithoutCompletingNewCampaign() {
        val named=campaign("named",ChannelAccess.RESTRICTED,listOf("hosta","hostb"))
        val open=campaign("general",ChannelAccess.ALL)
        val rows=listOf(row("hosta"),row(id="general"))
        val settled=CampaignRouting.settledCampaigns(listOf(named,open),setOf("named"))
        assertEquals(WatchProgress.COMPLETE,settled.first().watchProgress)
        assertFalse(CampaignRouting.blocksCompletion(listOf(named,open),TargetGame.EFT_ONLY,now,1,true,rows,setOf("named")))
        assertTrue(CampaignRouting.playbackScope(settled,TargetGame.EFT_ONLY,now,"eft",rows,true).allowsGeneralFallback(false))
        assertTrue(CampaignRouting.blocksCompletion(listOf(named,open),TargetGame.EFT_ONLY,now,1,true,rows+row("newhost"),setOf("named")))
        assertTrue(CampaignRouting.blocksCompletion(listOf(named,open),TargetGame.EFT_ONLY,now,1,true,rows+row("hosta",id="new",key="new-row"),setOf("named")))
    }

    @Test fun missingGqlDropsDoNotMarkSubscriptionActiveButScopedWatchRuleCanRecover() {
        val missing=campaign("sub",ChannelAccess.UNKNOWN).copy(hasWatchableDrops=false,watchableDropCount=null)
        val paid=campaign("paid",ChannelAccess.RESTRICTED,listOf("paidhost")).copy(hasWatchableDrops=false,watchableDropCount=0)
        val named=campaign("extra",ChannelAccess.UNKNOWN).copy(hasWatchableDrops=false,watchableDropCount=null)
        assertTrue(CampaignRouting.active(listOf(missing,paid,named),TargetGame.EFT_ONLY,now).isEmpty())
        val rows=listOf(row("visiblehost",id="extra"),row("paidhost",id="paid"))
        val scope=CampaignRouting.playbackScope(listOf(missing,paid,named),TargetGame.EFT_ONLY,now,"eft",rows,false)
        assertEquals(setOf("visiblehost"),scope.namedLogins)
        assertTrue(scope.namedPending);assertFalse(scope.confirmedNamed("visiblehost"));assertFalse(scope.allowsGeneralFallback(true))
    }
    @Test fun incompleteNamedScopeNeverAuthorizesGeneralOrUnlistedAcl() {
        val general=campaign("general",ChannelAccess.ALL)
        val unseen=campaign("extra",ChannelAccess.RESTRICTED,listOf("unlistedhost")).copy(hasWatchableDrops=false,watchableDropCount=null)
        val rows=listOf(row(id="general"))
        val scope=CampaignRouting.playbackScope(listOf(general,unseen),TargetGame.EFT_ONLY,now,"eft",rows,true)
        assertTrue(scope.namedPending);assertFalse(scope.named("unlistedhost"));assertFalse(scope.allowsGeneralFallback(true))
    }

    @Test fun scopedPositiveRowsAndResolvedPaidOnlyCanCompleteWithoutInventoryOrTitle() {
        assertTrue(CampaignRouting.scanCanComplete(true,true,false,false,false,2,0))
        assertTrue(CampaignRouting.scanCanComplete(true,true,false,false,false,0,1))
        assertFalse(CampaignRouting.scanCanComplete(true,true,false,false,false,0,0))
        assertFalse(CampaignRouting.scanCanComplete(true,true,false,true,false,0,0))
        assertFalse(CampaignRouting.scanCanComplete(true,true,false,true,false,2,0))
        assertFalse(CampaignRouting.scanCanComplete(false,true,false,false,false,2,0))
        assertFalse(CampaignRouting.scanCanComplete(true,true,false,false,true,2,0))
        assertTrue(CampaignRouting.settledScanStep(0,false,true,false,1))
    }
    @Test fun unknownSubRewardAlongsideScopedGeneralAndNamedDoesNotBlockRealNamedRoute() {
        val sub=campaign("sub",ChannelAccess.UNKNOWN).copy(name="Winter 26/27 Sub Reward",hasWatchableDrops=false,watchableDropCount=null)
        val daily=campaign("daily",ChannelAccess.ALL)
        val named=campaign("extra",ChannelAccess.UNKNOWN).copy(hasWatchableDrops=false,watchableDropCount=null)
        val rows=listOf(row(id="daily"),row("visibleone","visibletwo",id="extra"))
        assertEquals(listOf("daily"),CampaignRouting.active(listOf(sub,daily,named),TargetGame.EFT_ONLY,now).map { it.id })
        val scope=CampaignRouting.playbackScope(listOf(sub,daily,named),TargetGame.EFT_ONLY,now,"eft",rows,true)
        assertEquals(setOf("visibleone","visibletwo"),scope.namedLogins)
        assertTrue(scope.namedPending);assertFalse(scope.allowsGeneralFallback(true));assertFalse(scope.named("unlisted"))
    }

    @Test fun incompleteStartupRetriesInsteadOfReportingNoDrops() {
        assertTrue(CampaignRouting.needsStartupRetry(false,false,true,false,false))
        assertTrue(CampaignRouting.needsStartupRetry(false,false,false,false,true))
        assertTrue(CampaignRouting.needsStartupRetry(false,true,false,true,false))
        assertFalse(CampaignRouting.needsStartupRetry(false,true,true,false,false)) // confirmed paid-only complete
        assertFalse(CampaignRouting.needsStartupRetry(true,false,true,true,true)) // real positive evidence
        assertFalse(CampaignRouting.needsStartupRetry(false,false,false,false,false)) // no target evidence
        val done=campaign("done",ChannelAccess.RESTRICTED,listOf("oldhost","hidden"),progress=WatchProgress.COMPLETE)
        assertTrue(CampaignRouting.pendingPageGames(listOf(done),TargetGame.EFT_ONLY,now,listOf(row("oldhost")),emptySet()).isEmpty())
    }

    @Test fun partialPaidOnlyTargetCatalogCannotProveInactiveButCompleteCan() {
        val paid=campaign("paid",ChannelAccess.ALL).copy(hasWatchableDrops=false,watchableDropCount=0)
        val foreign=paid.copy(gameKey="arena")
        assertTrue(CampaignRouting.hasActiveTargetCatalog(listOf(paid),TargetGame.EFT_ONLY,now))
        assertFalse(CampaignRouting.hasActiveTargetCatalog(listOf(foreign),TargetGame.EFT_ONLY,now))
        assertTrue(CampaignRouting.needsStartupRetry(false,false,true,false,false))
        assertFalse(CampaignRouting.needsStartupRetry(false,true,true,false,false))
        assertTrue(CampaignRouting.needsStartupRetry(false,false,false,false,true)) // failed page with no direct target
        assertFalse(CampaignRouting.needsStartupRetry(false,false,false,false,false)) // complete traversal no target
    }
    @Test fun unboundGeneralRowDoesNotInheritCompletedSameGameInventoryId() {
        val old=campaign("old",ChannelAccess.ALL)
        val done=setOf("old")
        assertTrue(CampaignRouting.pendingPageGames(listOf(old),TargetGame.EFT_ONLY,now,listOf(row(id="old")),done).isEmpty())
        // The anonymous row might be a brand-new same-game campaign absent from direct GQL.
        // No safe exact identity can be inferred solely from one row and one complete ID.
        assertEquals(setOf("eft"),CampaignRouting.pendingPageGames(listOf(old),TargetGame.EFT_ONLY,now,listOf(row(key="unbound-new")),done))
        assertEquals(setOf("eft"),CampaignRouting.pendingPageGames(listOf(old),TargetGame.EFT_ONLY,now,listOf(row(id="new")),done))
    }
    @Test fun quickRetryResetsOnlyAfterConfirmedCompletePage() {
        assertTrue(CampaignRouting.quickRetryUsedAfterPage(true,false))
        assertFalse(CampaignRouting.quickRetryUsedAfterPage(true,true))
        assertFalse(CampaignRouting.quickRetryUsedAfterPage(false,false)) // new failure has one quick attempt again
    }

    @Test fun sameDayFastSkipRequiresExactCompletedIdsAndNoNewUnboundRow() {
        val old=campaign("old",ChannelAccess.ALL)
        val current=setOf("old"); val saved=setOf("old")
        assertTrue(CampaignRouting.canSkipColdInventory(current,saved,listOf(old),TargetGame.EFT_ONLY,now,listOf(row(id="old")),true))
        assertFalse(CampaignRouting.canSkipColdInventory(current,saved,listOf(old),TargetGame.EFT_ONLY,now,listOf(row(key="new-unbound")),true))
        assertFalse(CampaignRouting.canSkipColdInventory(current,saved,listOf(old),TargetGame.EFT_ONLY,now,listOf(row(id="new")),true))
        assertFalse(CampaignRouting.canSkipColdInventory(current,saved,listOf(old),TargetGame.EFT_ONLY,now,listOf(row(id="old")),false))
        assertFalse(CampaignRouting.canSkipColdInventory(setOf("old","new"),saved,listOf(old),TargetGame.EFT_ONLY,now,emptyList(),true))
    }
    @Test fun coldInventoryEvidenceNeverTreatsPartialAsNoPending() {
        val unknown=CampaignRouting.ColdInventoryEvidence.UNKNOWN
        val pending=CampaignRouting.ColdInventoryEvidence.PENDING
        val done=CampaignRouting.ColdInventoryEvidence.NO_PENDING
        assertEquals(unknown,CampaignRouting.coldInventoryEvidence(null))
        assertEquals(unknown,CampaignRouting.coldInventoryEvidence(JSONObject("""{"pageLoaded":true,"targetFound":false,"inProgressDropCount":0}""")))
        assertEquals(unknown,CampaignRouting.coldInventoryEvidence(JSONObject("""{"pageLoaded":false,"targetFound":true,"inProgressDropCount":0}""")))
        assertEquals(unknown,CampaignRouting.coldInventoryEvidence(JSONObject("""{"pageLoaded":true,"targetFound":true}""")))
        assertEquals(pending,CampaignRouting.coldInventoryEvidence(JSONObject("""{"pageLoaded":false,"targetFound":true,"inProgressDropCount":2}""")))
        assertEquals(done,CampaignRouting.coldInventoryEvidence(JSONObject("""{"pageLoaded":true,"targetFound":true,"inProgressDropCount":0}""")))
    }

    @Test fun emptyLoadedCampaignPageAndExactInventoryEvidence() {
        assertTrue(CampaignRouting.isEmptyLoadedPage(JSONObject("""{"readyState":"complete","mainTextLength":0,"participantRules":[],"gqlCampaigns":[]}""")))
        assertFalse(CampaignRouting.isEmptyLoadedPage(JSONObject("""{"readyState":"loading","mainTextLength":0}""")))
        val full=CampaignRouting.pendingInventory(JSONObject("""{"pageLoaded":true,"targetFound":true,"inProgressDropCount":9,"unresolvedPendingCampaigns":0,"pendingCampaignIds":[{"id":"general","gameKey":"eft"},{"id":"named","gameKey":"eft"}]}"""),TargetGame.EFT_ONLY)
        assertTrue(full.complete);assertEquals(setOf("general","named"),full.idsByGame["eft"])
        val partial=CampaignRouting.pendingInventory(JSONObject("""{"pageLoaded":true,"targetFound":true,"inProgressDropCount":9,"unresolvedPendingCampaigns":1,"pendingCampaignIds":[{"id":"general","gameKey":"eft"}]}"""),TargetGame.EFT_ONLY)
        assertFalse(partial.complete)
    }

}
