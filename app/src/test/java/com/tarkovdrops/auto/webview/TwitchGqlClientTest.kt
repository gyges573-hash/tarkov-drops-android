package com.tarkovdrops.auto.webview

import com.tarkovdrops.auto.data.TargetGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        // Sorted by earliest endAtMs first
        assertEquals("Winter Drops 26/27 day 2", result.campaigns[0].name)
        assertEquals("eft", result.campaigns[0].gameKey)
        assertEquals("Winter 26/27 Sub Reward", result.campaigns[1].name)
        assertEquals("Arena Winter Drops", result.campaigns[2].name)
        assertEquals("arena", result.campaigns[2].gameKey)
        assertEquals("UPCOMING", result.campaigns[2].status)
    }

    @Test
    fun detectsExpiredAuthWhenCurrentUserIsNull() {
        val json = """[{"data":{"currentUser":null}}]"""
        val result = TwitchGqlClient.parseDashboardResponse(json, TargetGame.BOTH)
        assertFalse(result.ok)
        assertTrue(result.authExpired)
    }
}
