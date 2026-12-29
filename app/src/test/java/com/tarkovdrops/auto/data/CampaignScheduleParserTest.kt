package com.tarkovdrops.auto.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class CampaignScheduleParserTest {

    private val kst: TimeZone = TimeZone.getTimeZone("GMT+09:00")

    private fun kstMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        val c = Calendar.getInstance(kst)
        c.clear()
        c.set(year, month - 1, day, hour, minute, 0)
        return c.timeInMillis
    }

    @Test
    fun parsesKoreanInventoryEndDate() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        val parsed = CampaignScheduleParser.parseEndTimestampMs(
            "종료 날짜: 12월 29일 (화) 오후 11:59 GMT+9",
            nowMs = now,
            defaultTz = kst
        )
        assertNotNull(parsed)
        assertEquals(kstMillis(2026, 12, 29, 23, 59), parsed)
    }

    @Test
    fun parsesKoreanCampaignRangeAndHandlesYearRollover() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        val parsed = CampaignScheduleParser.parseEndTimestampMs(
            "12월 28일 (월) 오전 12:00 ~ 1월 5일 (화) 오후 11:59 GMT+9",
            nowMs = now,
            defaultTz = kst
        )
        assertNotNull(parsed)
        assertEquals(kstMillis(2027, 1, 5, 23, 59), parsed)
    }

    @Test
    fun picksEarliestFutureEndAcrossDay2AndSubReward() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        val earliest = CampaignScheduleParser.findEarliestFutureEndMs(
            listOf(
                "12월 28일 (월) 오전 12:00 ~ 1월 5일 (화) 오후 11:59 GMT+9",
                "12월 29일 (화) 오전 12:00 ~ 12월 29일 (화) 오후 11:59 GMT+9",
                "종료 날짜: 12월 28일 (월) 오후 11:59 GMT+9" // already past
            ),
            nowMs = now,
            defaultTz = kst
        )
        assertEquals(kstMillis(2026, 12, 29, 23, 59), earliest)
    }

    @Test
    fun parsesEnglishEndDate() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        val parsed = CampaignScheduleParser.parseEndTimestampMs(
            "Ends Dec 29, 11:59 PM GMT+9",
            nowMs = now,
            defaultTz = kst
        )
        assertEquals(kstMillis(2026, 12, 29, 23, 59), parsed)
    }

    @Test
    fun parsesKorean24HourEndDate() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        val parsed = CampaignScheduleParser.parseEndTimestampMs(
            "종료 날짜: 12월 29일 (화) 23:59 GMT+9",
            nowMs = now,
            defaultTz = kst
        )
        assertEquals(kstMillis(2026, 12, 29, 23, 59), parsed)
    }

    @Test
    fun parsesIso8601UtcTimestampFromTwitchGql() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        // 2026-12-29T14:59:00Z == 2026-12-29 23:59 KST
        val parsed = CampaignScheduleParser.parseEndTimestampMs(
            "2026-12-29T14:59:00Z",
            nowMs = now,
            defaultTz = kst
        )
        assertEquals(kstMillis(2026, 12, 29, 23, 59), parsed)
    }

    @Test
    fun parsesKoreanDashRangeFromCampaignsPage() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        val parsed = CampaignScheduleParser.parseEndTimestampMs(
            "12월 28일 (월) 오전 12:00 - 12월 29일 (화) 오후 11:59 GMT+9",
            nowMs = now,
            defaultTz = kst
        )
        assertEquals(kstMillis(2026, 12, 29, 23, 59), parsed)
    }

    @Test
    fun earlyJanuaryDoesNotPushExpiredDecemberDateIntoNextYear() {
        val now = kstMillis(2027, 1, 6, 10, 0)
        val parsed = CampaignScheduleParser.parseEndTimestampMs(
            "Ends Dec 28, 11:59 PM GMT+9",
            nowMs = now,
            defaultTz = kst
        )
        assertEquals(kstMillis(2026, 12, 28, 23, 59), parsed)
        assertNull(
            CampaignScheduleParser.findEarliestFutureEndMs(
                listOf("Ends Dec 28, 11:59 PM GMT+9"),
                nowMs = now,
                defaultTz = kst
            )
        )
    }

    @Test
    fun honorsExplicitYearInEnglishAndKoreanDates() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        val en = CampaignScheduleParser.parseEndTimestampMs(
            "Jan 5, 2027 11:59 PM GMT+9",
            nowMs = now,
            defaultTz = kst
        )
        val ko = CampaignScheduleParser.parseEndTimestampMs(
            "2027년 1월 5일 오후 11:59 GMT+9",
            nowMs = now,
            defaultTz = kst
        )
        assertEquals(kstMillis(2027, 1, 5, 23, 59), en)
        assertEquals(kstMillis(2027, 1, 5, 23, 59), ko)
    }

    @Test
    fun returnsNullForInvalidText() {
        val now = kstMillis(2026, 12, 29, 16, 30)
        assertNull(CampaignScheduleParser.parseEndTimestampMs("진행 중인 드롭스 없음", now, kst))
    }
}
