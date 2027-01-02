package com.tarkovdrops.auto.webview

import com.tarkovdrops.auto.data.TargetGame
import org.junit.Assert.*
import org.junit.Test

class ChannelPlaybackVerifierTest {
    private val a = "https://www.twitch.tv/futurehost"
    private val b = "https://www.twitch.tv/otherhost"
    private fun sample(time: Double, url: String = a, owner: String? = "futurehost",
                       media: String? = "document:1", ad: Boolean = false, paused: Boolean = false,
                       ready: Int = 4) =
        ChannelPlaybackVerifier.Sample(url, owner, media, time, ready, paused, ad)
    private fun ChannelPlaybackVerifier.check(s: ChannelPlaybackVerifier.Sample, native: String = a) = inspect(ticket(), native, s)

    @Test fun routeMustBeSingleLegitimateChannelPath() {
        assertEquals("futurehost", ChannelPlaybackVerifier.channelLogin("https://m.twitch.tv/FutureHost/?ref=x"))
        assertNull(ChannelPlaybackVerifier.channelLogin("https://twitch.tv/futurehost/videos"))
        assertNull(ChannelPlaybackVerifier.channelLogin("https://twitch.tv.evil.example/futurehost"))
        assertNull(ChannelPlaybackVerifier.channelLogin("https://www.twitch.tv/directory"))
        assertNull(ChannelPlaybackVerifier.channelLogin("https://www.twitch.tv/%66uturehost"))
        assertNull(ChannelPlaybackVerifier.channelLogin("https://user@www.twitch.tv/futurehost"))
    }

    @Test fun firstSampleNeverLabelsWatchingAndAdvancingSecondDoes() {
        val v = ChannelPlaybackVerifier()
        v.begin("FutureHost"); v.pageStarted(); v.pageCommitted(a, a)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(2.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.PLAYING, v.check(sample(3.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.STALLED, v.check(sample(3.0)).state)
    }

    @Test fun rejectsOldNativeOrJsUrlAndWrongOwnHeader() {
        val v = ChannelPlaybackVerifier()
        v.begin("futurehost"); v.pageStarted(); v.pageCommitted(a, a)
        assertEquals(ChannelPlaybackVerifier.State.MISMATCH, v.check(sample(2.0, url = b)).state)
        assertEquals(ChannelPlaybackVerifier.State.MISMATCH, v.check(sample(8.0), native = b).state)
        assertEquals(ChannelPlaybackVerifier.State.MISMATCH, v.check(sample(9.0, owner = "otherhost")).state)
        assertFalse(v.check(sample(9.0, owner = "otherhost")).confirmedChannel)
    }

    @Test fun callbacksFromOldAttemptOrPageAreRejected() {
        val v = ChannelPlaybackVerifier()
        v.begin("futurehost"); v.pageStarted(); val old = v.ticket()
        v.begin("otherhost"); v.pageStarted(); v.pageCommitted(b, b)
        assertEquals(ChannelPlaybackVerifier.State.STALE, v.inspect(old, a, sample(10.0)).state)
        val onB = v.ticket(); v.pageStarted()
        assertEquals(ChannelPlaybackVerifier.State.STALE, v.inspect(onB, b, sample(10.0, b, "otherhost")).state)
    }

    @Test fun explicitCommitRequiredAndLateFinishCannotUncommitCurrentPage() {
        val v = ChannelPlaybackVerifier(); v.begin("futurehost"); v.pageStarted()
        val first = v.check(sample(2.0))
        assertTrue(first.landingMatches)
        assertFalse(first.confirmedChannel)
        assertEquals(ChannelPlaybackVerifier.State.CONNECTING, first.state)
        v.pageCommitted(a, a); v.pageCommitted(b, a)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(2.0)).state)
    }

    @Test fun sameChannelReloadChangedMediaAdAndUnknownOwnerResetEvidence() {
        val v = ChannelPlaybackVerifier()
        v.begin("futurehost"); v.pageCommitted(a, a)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(2.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.PLAYING, v.check(sample(4.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.AMBIGUOUS, v.check(sample(8.0, ad = true)).state)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(9.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(10.0, media = "document:2")).state)
        assertEquals(ChannelPlaybackVerifier.State.AMBIGUOUS, v.check(sample(11.0, owner = null)).state)
        assertEquals(ChannelPlaybackVerifier.State.AMBIGUOUS, v.check(sample(12.0, media = null)).state)
        v.begin("futurehost"); v.pageCommitted(a, a)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(20.0)).state)
    }

    @Test fun ambiguousAdsAndMissingOwnerNeverAuthorizePlayerStatusErrors() {
        val v = ChannelPlaybackVerifier(); v.begin("futurehost"); v.pageCommitted(a, a)
        val ad = v.check(sample(3.0, ad = true))
        assertTrue(ad.confirmedChannel)
        assertFalse(ad.statusReliable)
        val missing = v.check(sample(5.0, owner = null))
        assertEquals(ChannelPlaybackVerifier.State.AMBIGUOUS, missing.state)
        assertFalse(missing.statusReliable)
        assertTrue(v.check(sample(7.0)).statusReliable)
    }

    @Test fun pausedBufferingAndBackwardTimeCannotBeAdvancingEvidence() {
        val v = ChannelPlaybackVerifier(); v.begin("futurehost"); v.pageCommitted(a, a)
        assertEquals(ChannelPlaybackVerifier.State.STALLED, v.check(sample(10.0, paused = true)).state)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(11.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.STALLED, v.check(sample(12.0, ready = 1)).state)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(13.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(2.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.PLAYING, v.check(sample(3.0)).state)
    }

    @Test fun directoryScanAndManualNavigationCannotAdoptPreviousCandidate() {
        val v = ChannelPlaybackVerifier(); v.begin("futurehost"); v.pageCommitted(a, a)
        val old = v.ticket()
        v.begin(null)
        assertEquals(ChannelPlaybackVerifier.State.STALE, v.inspect(old, a, sample(3.0)).state)
        assertEquals(ChannelPlaybackVerifier.State.STALE, v.check(sample(8.0)).state)
        v.begin("otherhost"); v.pageStarted(); v.pageCommitted(b,b)
        assertEquals(ChannelPlaybackVerifier.State.FIRST_SAMPLE, v.check(sample(9.0,b,"otherhost"),b).state)
        assertEquals(ChannelPlaybackVerifier.State.PLAYING, v.check(sample(10.0,b,"otherhost"),b).state)
    }

    private val now = 1_800_000_000_000L
    private fun campaign(id: String, access: ChannelAccess, names: List<String> = emptyList(),
                         progress: WatchProgress = WatchProgress.UNKNOWN, game: String = "eft") =
        GqlDropCampaign(id, game, "game", "same title", "ACTIVE", now - 1000, now + 1000,
            channelAccess = access, allowedChannelLogins = names, watchProgress = progress)

    @Test fun namedOnlyCannotFallbackToUnlistedChannel() {
        val names = listOf("futurehost", "otherhost")
        val scope = CampaignRouting.playbackScope(emptyList(), TargetGame.EFT_ONLY, now, "eft",
            listOf(ParticipantRule("eft", names, false, scopeKey="named",watchable=true,active=true)))
        assertTrue(scope.namedPending)
        assertTrue(scope.named("FutureHost"))
        assertFalse(scope.named("randomstream"))
        assertFalse(scope.allowsGeneralFallback(true))
        assertFalse(scope.allowsChannel("randomstream", true))
    }

    @Test fun independentGeneralAllowsGeneralButNeverNamedEligibility() {
        val named = campaign("extra", ChannelAccess.RESTRICTED, listOf("futurehost", "otherhost"))
        val general = campaign("daily", ChannelAccess.ALL)
        val scope = CampaignRouting.playbackScope(listOf(named, general), TargetGame.EFT_ONLY, now, "eft", listOf(ParticipantRule("eft", listOf("futurehost","otherhost"),false,"extra","named",true,true), ParticipantRule("eft", emptyList(),true,"daily","open",true,true)),true)
        assertTrue(scope.namedPending && scope.independentGeneral)
        assertFalse(scope.allowsChannel("randomstream", true))
        assertFalse(scope.named("randomstream"))
        assertTrue(scope.named("otherhost"))
    }

    @Test fun unknownOrCompletedGeneralDoesNotAuthorizeRestrictedFallback() {
        val named = campaign("extra", ChannelAccess.RESTRICTED, listOf("futurehost"))
        val general = campaign("completed", ChannelAccess.ALL, progress = WatchProgress.COMPLETE)
        val scope = CampaignRouting.playbackScope(listOf(named, general, campaign("unknown", ChannelAccess.UNKNOWN)),
            TargetGame.EFT_ONLY, now, "eft", listOf(ParticipantRule("eft", emptyList(), true)))
        assertFalse(scope.allowsGeneralFallback(true))
        assertFalse(scope.allowsChannel("randomstream", true))
    }

    @Test fun completedNamedIgnoredAndOtherGameNeverAuthorizesGeneral() {
        val done = campaign("done", ChannelAccess.RESTRICTED, listOf("oldhost"), WatchProgress.COMPLETE)
        val scope = CampaignRouting.playbackScope(listOf(done, campaign("arena", ChannelAccess.ALL, game = "arena")),
            TargetGame.BOTH, now, "eft", listOf(ParticipantRule("eft", listOf("oldhost"), false)))
        assertFalse(scope.namedPending)
        assertFalse(scope.named("oldhost"))
        assertFalse(scope.independentGeneral)
        assertFalse(scope.allowsGeneralFallback(false))
        assertFalse(scope.allowsGeneralFallback(true))
    }

    @Test fun explicitBadStatusIsNeverAdoptedAndSilentAmbiguityIsBounded() {
        assertTrue(ChannelPlaybackVerifier.disqualifiesStatus(true,true,false,false,""))
        assertTrue(ChannelPlaybackVerifier.disqualifiesStatus(false,false,false,false,""))
        assertFalse(ChannelPlaybackVerifier.disqualifiesStatus(false,false,true,false,""))
        assertTrue(ChannelPlaybackVerifier.disqualifiesStatus(false,true,false,true,"#2000"))
        assertFalse(ChannelPlaybackVerifier.disqualifiesStatus(false,true,false,false,""))
        assertFalse(ChannelPlaybackVerifier.unconfirmedExpired(1000L,180999L))
        assertTrue(ChannelPlaybackVerifier.unconfirmedExpired(1000L,181000L))
        assertFalse(ChannelPlaybackVerifier.unconfirmedExpired(0L,500000L))
    }

    @Test fun beginCountersAreAtomicUnderConcurrentCallers() {
        val verifier=ChannelPlaybackVerifier()
        val pool=java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val results=pool.invokeAll((1..200).map { java.util.concurrent.Callable { verifier.begin("host"+it).attempt } })
                .map { it.get() }
            assertEquals(200,results.toSet().size)
            assertEquals(200L,verifier.ticket().attempt)
        } finally { pool.shutdownNow() }
    }
}
