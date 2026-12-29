package com.tarkovdrops.auto.service

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class AutoWakeSchedulerTest {

    private val kst: TimeZone = TimeZone.getTimeZone("GMT+09:00")

    private fun kstTime(day: Int, hour: Int, min: Int, sec: Int = 0): Long {
        val c = Calendar.getInstance(kst)
        c.clear()
        c.set(2026, Calendar.DECEMBER, day, hour, min, sec)
        return c.timeInMillis
    }

    @Test
    fun alignsTo01And31SlotsAcrossHoursAndMidnight() {
        // 00:00:00 -> 00:01:00
        assertEquals(kstTime(29, 0, 1), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 0), kst))
        // 00:01:00 -> 00:31:00
        assertEquals(kstTime(29, 0, 31), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 1), kst))
        // 00:30:00 -> 00:31:00
        assertEquals(kstTime(29, 0, 31), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 30), kst))
        // 00:31:00 -> 01:01:00
        assertEquals(kstTime(29, 1, 1), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 31), kst))
        // 17:10:00 -> 17:31:00
        assertEquals(kstTime(29, 17, 31), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 17, 10), kst))
        // 23:31:00 -> next day 00:01:00
        assertEquals(kstTime(30, 0, 1), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 23, 31), kst))
        // 23:59:50 -> 00:01:00 (still >20s away)
        assertEquals(kstTime(30, 0, 1), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 23, 59, 50), kst))
        // 00:00:50 -> skips 00:01:00 (<20s away) -> 00:31:00
        assertEquals(kstTime(29, 0, 31), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 0, 50), kst))
    }
}
