package com.tarkovdrops.auto.data

import java.text.SimpleDateFormat
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Parses Korean and English Twitch Drops campaign end dates (from /drops/inventory and /drops/campaigns)
 * to determine the exact upcoming campaign rollover timestamp (e.g., Day 2 ending 12/29 23:59 -> wake 12/30 00:03).
 */
object CampaignScheduleParser {

    private val koreanDateRegex = Regex(
        """(\d{1,2})\s*월\s*(\d{1,2})\s*일(?:\s*\([^)]*\))?\s*(?:(오전|오후)\s*)?(\d{1,2})\s*:\s*(\d{2})"""
    )

    private val englishDateRegex = Regex(
        """(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\.?\s+(\d{1,2})(?:,?\s*\d{4})?,?\s+(\d{1,2}):(\d{2})\s*(AM|PM)""",
        RegexOption.IGNORE_CASE
    )

    private val englishMonths = mapOf(
        "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4,
        "may" to 5, "jun" to 6, "jul" to 7, "aug" to 8,
        "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12
    )

    private val gmtOffsetRegex = Regex("""GMT\s*([+-]\d{1,2})(?::?(\d{2}))?""", RegexOption.IGNORE_CASE)

    /**
     * Given raw date/campaign lines scraped from Twitch, returns the earliest future
     * campaign end timestamp in epoch millis (or null if none could be parsed).
     * For ranges like "12월 29일 오전 12:00 ~ 12월 29일 오후 11:59", takes the LAST date in each line as the end time.
     */
    fun findEarliestFutureEndMs(
        rawTexts: List<String>,
        nowMs: Long = System.currentTimeMillis(),
        defaultTz: TimeZone = TimeZone.getDefault()
    ): Long? {
        var earliest: Long? = null
        for (raw in rawTexts) {
            val endMs = parseEndTimestampMs(raw, nowMs, defaultTz) ?: continue
            if (endMs > nowMs + 60_000L) {
                if (earliest == null || endMs < earliest) {
                    earliest = endMs
                }
            }
        }
        return earliest
    }

    fun parseIsoTimestampMs(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.length < 18 || !trimmed.contains('T')) return null
        return try {
            Instant.parse(trimmed).toEpochMilli()
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    internal fun parseEndTimestampMs(
        raw: String,
        nowMs: Long = System.currentTimeMillis(),
        defaultTz: TimeZone = TimeZone.getDefault()
    ): Long? {
        if (raw.isBlank()) return null
        parseIsoTimestampMs(raw)?.let { return it }
        val tz = parseTimeZone(raw) ?: defaultTz

        val koMatches = koreanDateRegex.findAll(raw).toList()
        if (koMatches.isNotEmpty()) {
            // In ranges ("start ~ end"), the last match is the end date
            val last = koMatches.last()
            val month = last.groupValues[1].toIntOrNull() ?: return null
            val day = last.groupValues[2].toIntOrNull() ?: return null
            val ampm = last.groupValues[3]
            val hourRaw = last.groupValues[4].toIntOrNull() ?: return null
            val minute = last.groupValues[5].toIntOrNull() ?: return null
            val hour24 = when (ampm) {
                "오전" -> to24Hour(hourRaw, isPm = false)
                "오후" -> to24Hour(hourRaw, isPm = true)
                else -> hourRaw
            }
            return resolveYearAndMillis(month, day, hour24, minute, nowMs, tz)
        }

        val enMatches = englishDateRegex.findAll(raw).toList()
        if (enMatches.isNotEmpty()) {
            val last = enMatches.last()
            val monKey = last.groupValues[1].lowercase(Locale.US).take(3)
            val month = englishMonths[monKey] ?: return null
            val day = last.groupValues[2].toIntOrNull() ?: return null
            val hour12 = last.groupValues[3].toIntOrNull() ?: return null
            val minute = last.groupValues[4].toIntOrNull() ?: return null
            val isPm = last.groupValues[5].equals("PM", ignoreCase = true)
            val hour24 = to24Hour(hour12, isPm = isPm)
            return resolveYearAndMillis(month, day, hour24, minute, nowMs, tz)
        }

        return null
    }

    private fun to24Hour(hour12: Int, isPm: Boolean): Int {
        val h = hour12 % 12
        return if (isPm) h + 12 else h
    }

    private fun parseTimeZone(raw: String): TimeZone? {
        val m = gmtOffsetRegex.find(raw) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val sign = if (h >= 0) "+" else "-"
        val absH = kotlin.math.abs(h).toString().padStart(2, '0')
        val absM = min.toString().padStart(2, '0')
        return TimeZone.getTimeZone("GMT$sign$absH:$absM")
    }

    private fun resolveYearAndMillis(
        month: Int,
        day: Int,
        hour24: Int,
        minute: Int,
        nowMs: Long,
        tz: TimeZone
    ): Long? {
        if (month !in 1..12 || day !in 1..31 || hour24 !in 0..23 || minute !in 0..59) return null
        val nowCal = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        val baseYear = nowCal.get(Calendar.YEAR)

        fun buildForYear(year: Int): Long {
            val c = Calendar.getInstance(tz)
            c.clear()
            c.set(year, month - 1, day, hour24, minute, 0)
            c.set(Calendar.MILLISECOND, 0)
            return c.timeInMillis
        }

        val currentYearMs = buildForYear(baseYear)
        // Handle Dec -> Jan year rollover (e.g. today is Dec 29 and end date is Jan 5)
        val sixtyDaysMs = 60L * 24 * 60 * 60 * 1000L
        return if (currentYearMs < nowMs - sixtyDaysMs) {
            buildForYear(baseYear + 1)
        } else {
            currentYearMs
        }
    }

    fun formatShortDateTime(epochMs: Long): String {
        if (epochMs <= 0L) return "-"
        val fmt = SimpleDateFormat("M/d HH:mm", Locale.KOREA)
        return fmt.format(Date(epochMs))
    }
}
