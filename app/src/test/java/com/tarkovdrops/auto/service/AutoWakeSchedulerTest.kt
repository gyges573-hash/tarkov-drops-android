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
    fun alignsTo02And32SlotsAcrossHoursAndMidnight() {
        // 00:00:00 -> 00:02:00
        assertEquals(kstTime(29, 0, 2), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 0), kst))
        // 00:01:00 -> 00:02:00
        assertEquals(kstTime(29, 0, 2), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 1), kst))
        // 00:02:00 -> 00:32:00
        assertEquals(kstTime(29, 0, 32), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 2), kst))
        // 00:30:00 -> 00:32:00
        assertEquals(kstTime(29, 0, 32), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 30), kst))
        // 00:32:00 -> 01:02:00
        assertEquals(kstTime(29, 1, 2), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 32), kst))
        // 17:10:00 -> 17:32:00
        assertEquals(kstTime(29, 17, 32), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 17, 10), kst))
        // 23:32:00 -> next day 00:02:00
        assertEquals(kstTime(30, 0, 2), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 23, 32), kst))
        // 23:59:50 -> 00:02:00 (still >20s away)
        assertEquals(kstTime(30, 0, 2), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 23, 59, 50), kst))
        // 00:01:50 -> skips 00:02:00 (<20s away) -> 00:32:00
        assertEquals(kstTime(29, 0, 32), AutoWakeScheduler.computeNextHalfHourSlotMs(kstTime(29, 0, 1, 50), kst))
    }
}
