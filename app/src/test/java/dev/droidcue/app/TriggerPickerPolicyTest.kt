package dev.droidcue.app

import dev.droidcue.app.data.Trigger
import dev.droidcue.app.ui.TriggerPickerPolicy
import dev.droidcue.app.ui.TriggerPickerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class TriggerPickerPolicyTest {
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    private fun utcMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(utc).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun newTriggerDefaultsDailyAndWorkdaysTo2230() {
        val now = utcMillis(2026, 12, 29, 10, 0)
        val daily = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "daily"),
            now,
            utc,
        )
        assertEquals("daily", daily.kind)
        assertEquals(22, daily.hour)
        assertEquals(30, daily.minute)
        assertEquals("22:30", TriggerPickerPolicy.formatTime(daily.hour, daily.minute))

        val workdays = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "workdays"),
            now,
            utc,
        )
        assertEquals("workdays", workdays.kind)
        assertEquals(22, workdays.hour)
        assertEquals(30, workdays.minute)

        val none = TriggerPickerPolicy.stateFromTrigger(Trigger(), now, utc)
        assertEquals("none", none.kind)
        assertEquals(22, none.hour)
        assertEquals(30, none.minute)
    }

    @Test
    fun newOnceTriggerDefaultsToAFutureTime() {
        val now = utcMillis(2026, 12, 29, 23, 30)
        val state = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "once"),
            now,
            utc,
        )
        assertEquals("once", state.kind)
        val resolved = TriggerPickerPolicy.resolveOnceAtMillis(
            state.onceDateUtcMillis,
            state.hour,
            state.minute,
            now,
            utc,
        )
        assertNotNull("new once default must be in the future", resolved)
        assertEquals(utcMillis(2026, 12, 30, 0, 30), resolved)
        assertEquals("2026-12-30", TriggerPickerPolicy.formatDate(state.onceDateUtcMillis!!))
    }

    @Test
    fun existingTriggerValuesAreEchoed() {
        val now = utcMillis(2026, 12, 29, 10, 0)
        val daily = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "daily", time = "08:05"),
            now,
            utc,
        )
        assertEquals(8, daily.hour)
        assertEquals(5, daily.minute)
        assertEquals("08:05", TriggerPickerPolicy.formatTime(daily.hour, daily.minute))

        val workdays = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "workdays", time = "23:59"),
            now,
            utc,
        )
        assertEquals(23, workdays.hour)
        assertEquals(59, workdays.minute)

        val at = utcMillis(2026, 12, 30, 9, 45)
        val once = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "once", atMillis = at),
            now,
            utc,
        )
        assertEquals("once", once.kind)
        assertEquals(9, once.hour)
        assertEquals(45, once.minute)
        assertEquals(TriggerPickerPolicy.utcDateMillis(2026, 12, 30), once.onceDateUtcMillis)
        assertEquals("2026-12-30 09:45", TriggerPickerPolicy.formatOnceSummary(once.onceDateUtcMillis, once.hour, once.minute))

        val interval = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "interval", intervalMinutes = 90),
            now,
            utc,
        )
        assertEquals("interval", interval.kind)
        assertEquals(90, interval.intervalMinutes)
    }

    @Test
    fun onceTimeInThePastIsRejected() {
        val now = utcMillis(2026, 12, 29, 10, 0)
        val yesterday = TriggerPickerPolicy.utcDateMillis(2026, 12, 28)
        val pastDay = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("once", 23, 0, yesterday, 60),
            now,
            utc,
        )
        assertNull(pastDay.trigger)
        assertEquals(TriggerPickerPolicy.ERROR_ONCE_NOT_FUTURE, pastDay.error)

        val todayPastTime = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("once", 9, 59, TriggerPickerPolicy.utcDateMillis(2026, 12, 29), 60),
            now,
            utc,
        )
        assertNull(todayPastTime.trigger)
        assertEquals(TriggerPickerPolicy.ERROR_ONCE_NOT_FUTURE, todayPastTime.error)

        // Must be strictly later than now, not equal.
        val equalNow = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("once", 10, 0, TriggerPickerPolicy.utcDateMillis(2026, 12, 29), 60),
            now,
            utc,
        )
        assertNull(equalNow.trigger)
        assertEquals(TriggerPickerPolicy.ERROR_ONCE_NOT_FUTURE, equalNow.error)
    }

    @Test
    fun onceBuildProducesExpectedTriggerMillis() {
        val now = utcMillis(2026, 12, 29, 10, 0)
        val date = TriggerPickerPolicy.utcDateMillis(2026, 12, 30)
        val result = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("once", 21, 5, date, 60),
            now,
            utc,
        )
        assertNull(result.error)
        val trigger = result.trigger
        assertNotNull(trigger)
        assertEquals("schedule", trigger!!.type)
        assertEquals("once", trigger.kind)
        assertEquals(utcMillis(2026, 12, 30, 21, 5), trigger.atMillis)
        assertNull(trigger.time)
    }

    @Test
    fun scheduleTriggersUseZeroPadded24HourTime() {
        val now = utcMillis(2026, 12, 29, 10, 0)
        val daily = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("daily", 7, 5, null, 60),
            now,
            utc,
        )
        assertEquals(
            Trigger(type = "schedule", kind = "daily", time = "07:05"),
            daily.trigger,
        )
        val workdays = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("workdays", 0, 0, null, 60),
            now,
            utc,
        )
        assertEquals(
            Trigger(type = "schedule", kind = "workdays", time = "00:00"),
            workdays.trigger,
        )
        val none = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("none", 22, 30, null, 60),
            now,
            utc,
        )
        assertEquals(Trigger(type = "none"), none.trigger)
    }

    @Test
    fun formattingOutputsExpectedStrings() {
        assertEquals("05:07", TriggerPickerPolicy.formatTime(5, 7))
        assertEquals("22:30", TriggerPickerPolicy.formatTime(22, 30))
        val date = TriggerPickerPolicy.utcDateMillis(2026, 1, 2)
        assertEquals("2026-01-02", TriggerPickerPolicy.formatDate(date))
        assertEquals("2026-01-02 05:07", TriggerPickerPolicy.formatOnceSummary(date, 5, 7))
        assertEquals(22 to 30, TriggerPickerPolicy.parseTime("22:30"))
        assertNull(TriggerPickerPolicy.parseTime("24:00"))
        assertNull(TriggerPickerPolicy.parseTime("22:60"))
        assertNull(TriggerPickerPolicy.parseTime("abc"))
    }

    @Test
    fun intervalIsClampedToFiveThrough1440Minutes() {
        val now = utcMillis(2026, 12, 29, 10, 0)
        assertEquals(5, TriggerPickerPolicy.MIN_INTERVAL_MINUTES)
        assertEquals(1440, TriggerPickerPolicy.MAX_INTERVAL_MINUTES)
        assertEquals(5, TriggerPickerPolicy.clampInterval(4))
        assertEquals(1440, TriggerPickerPolicy.clampInterval(1441))
        assertEquals(5, TriggerPickerPolicy.clampInterval(5))
        assertEquals(1440, TriggerPickerPolicy.clampInterval(1440))
        assertEquals(60, TriggerPickerPolicy.clampInterval(60))

        val low = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "interval", intervalMinutes = 1),
            now,
            utc,
        )
        assertEquals(5, low.intervalMinutes)
        val high = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("interval", 22, 30, null, 9999),
            now,
            utc,
        )
        assertEquals(
            Trigger(type = "schedule", kind = "interval", intervalMinutes = 1440),
            high.trigger,
        )
        val defaultInterval = TriggerPickerPolicy.stateFromTrigger(
            Trigger(type = "schedule", kind = "interval"),
            now,
            utc,
        )
        assertEquals(60, defaultInterval.intervalMinutes)
    }

    @Test
    fun ensureFutureOnceSelectionKeepsFutureAndReplacesPast() {
        val now = utcMillis(2026, 12, 29, 10, 0)
        val today = TriggerPickerPolicy.utcDateMillis(2026, 12, 29)
        val kept = TriggerPickerPolicy.ensureFutureOnceSelection(today, 12, 0, now, utc)
        assertEquals(12, kept.hour)
        assertEquals(0, kept.minute)
        assertEquals(today, kept.dateUtcMillis)

        val replaced = TriggerPickerPolicy.ensureFutureOnceSelection(today, 9, 0, now, utc)
        val replacedAt = TriggerPickerPolicy.resolveOnceAtMillis(
            replaced.dateUtcMillis,
            replaced.hour,
            replaced.minute,
            now,
            utc,
        )
        assertNotNull(replacedAt)
        assertEquals(utcMillis(2026, 12, 29, 11, 0), replacedAt)
    }

    @Test
    fun datePickerSelectableDatesStartTodayLocal() {
        val now = utcMillis(2026, 12, 29, 10, 0)
        assertFalse(TriggerPickerPolicy.isDateSelectable(TriggerPickerPolicy.utcDateMillis(2026, 12, 28), now, utc))
        assertTrue(TriggerPickerPolicy.isDateSelectable(TriggerPickerPolicy.utcDateMillis(2026, 12, 29), now, utc))
        assertTrue(TriggerPickerPolicy.isDateSelectable(TriggerPickerPolicy.utcDateMillis(2026, 12, 30), now, utc))
    }

    @Test
    fun quickDatesHandleMonthAndYearRollover() {
        // 2026-12-31 23:30 in GMT+08:00 (2026-12-31 15:30 UTC), a Thursday.
        val plus8 = TimeZone.getTimeZone("GMT+08:00")
        val now = utcMillis(2026, 12, 31, 15, 30)
        val choices = TriggerPickerPolicy.quickDateChoices(now, plus8)
        assertEquals(listOf("今天", "明天", "后天", "下周一"), choices.map { it.label })
        assertEquals(listOf("today", "tomorrow", "day_after_tomorrow", "next_monday"), choices.map { it.key })
        assertEquals("2026-12-31", TriggerPickerPolicy.formatDate(choices[0].dateUtcMillis))
        assertEquals("2027-01-01", TriggerPickerPolicy.formatDate(choices[1].dateUtcMillis))
        assertEquals("2027-01-02", TriggerPickerPolicy.formatDate(choices[2].dateUtcMillis))
        assertEquals("2027-01-04", TriggerPickerPolicy.formatDate(choices[3].dateUtcMillis))

        val leapDay = utcMillis(2028, 2, 28, 12, 0)
        val leapChoices = TriggerPickerPolicy.quickDateChoices(leapDay, utc)
        assertEquals("2028-02-28", TriggerPickerPolicy.formatDate(leapChoices[0].dateUtcMillis))
        assertEquals("2028-02-29", TriggerPickerPolicy.formatDate(leapChoices[1].dateUtcMillis))
        assertEquals("2028-03-01", TriggerPickerPolicy.formatDate(leapChoices[2].dateUtcMillis))
    }

    @Test
    fun quickDatesRespectLocalTimezoneAcrossUtcDayBoundary() {
        val plus8 = TimeZone.getTimeZone("GMT+08:00")
        // 2026-12-31 18:00 UTC is already 2027-01-01 02:00 in GMT+08:00.
        val now = utcMillis(2026, 12, 31, 18, 0)
        val localChoices = TriggerPickerPolicy.quickDateChoices(now, plus8)
        assertEquals("2027-01-01", TriggerPickerPolicy.formatDate(localChoices[0].dateUtcMillis))
        assertEquals("2027-01-02", TriggerPickerPolicy.formatDate(localChoices[1].dateUtcMillis))
        assertEquals("2027-01-03", TriggerPickerPolicy.formatDate(localChoices[2].dateUtcMillis))

        val utcChoices = TriggerPickerPolicy.quickDateChoices(now, utc)
        assertEquals("2026-12-31", TriggerPickerPolicy.formatDate(utcChoices[0].dateUtcMillis))
        assertEquals("2027-01-01", TriggerPickerPolicy.formatDate(utcChoices[1].dateUtcMillis))
        assertEquals("2027-01-02", TriggerPickerPolicy.formatDate(utcChoices[2].dateUtcMillis))
    }

    @Test
    fun nextMondayIsStrictlyNextWeeksMonday() {
        // 2027-01-04 is a Monday; 2027-01-03 is Sunday; 2026-12-28 is Monday.
        assertEquals(
            "2027-01-04",
            TriggerPickerPolicy.formatDate(TriggerPickerPolicy.nextMondayUtcMillis(utcMillis(2026, 12, 28, 10, 0), utc)),
        )
        assertEquals(
            "2027-01-04",
            TriggerPickerPolicy.formatDate(TriggerPickerPolicy.nextMondayUtcMillis(utcMillis(2027, 1, 3, 10, 0), utc)),
        )
        assertEquals(
            "2027-01-04",
            TriggerPickerPolicy.formatDate(TriggerPickerPolicy.nextMondayUtcMillis(utcMillis(2027, 1, 2, 10, 0), utc)),
        )
        assertEquals(
            "2027-01-04",
            TriggerPickerPolicy.formatDate(TriggerPickerPolicy.nextMondayUtcMillis(utcMillis(2026, 12, 29, 10, 0), utc)),
        )
    }

    @Test
    fun weekdayLabelsMatchCalendarDays() {
        assertEquals("周二", TriggerPickerPolicy.weekdayLabel(TriggerPickerPolicy.utcDateMillis(2026, 12, 29)))
        assertEquals("周四", TriggerPickerPolicy.weekdayLabel(TriggerPickerPolicy.utcDateMillis(2026, 12, 31)))
        assertEquals("周一", TriggerPickerPolicy.weekdayLabel(TriggerPickerPolicy.utcDateMillis(2027, 1, 4)))
        assertEquals("周日", TriggerPickerPolicy.weekdayLabel(TriggerPickerPolicy.utcDateMillis(2027, 1, 3)))
    }

    @Test
    fun monthGridStartsOnMondayAndHandlesLeadingBlanksAndLeapYears() {
        // 2026-06-01 is a Monday, so the grid starts on day 1 with 30 days and no leading blanks.
        val june = TriggerPickerPolicy.monthGridDays(2026, 6)
        assertEquals(35, june.size)
        assertEquals(1, june.first())
        assertEquals(30, june[29])
        assertNull(june[30])

        // 2026-12-01 is a Tuesday, so Monday is blank and the month needs 5 weeks (35 cells).
        val december = TriggerPickerPolicy.monthGridDays(2026, 12)
        assertEquals(35, december.size)
        assertNull(december.first())
        assertEquals(1, december[1])
        assertEquals(31, december[31])
        assertNull(december[32])

        // 2028 is a leap year: February has 29 days.
        val february = TriggerPickerPolicy.monthGridDays(2028, 2)
        assertEquals(29, february.count { it != null })
        assertEquals(29, february.filterNotNull().maxOrNull())
        assertTrue(29 in february.filterNotNull())
    }

    @Test
    fun datePickerPagesMapToMonthsWithYearRolloverAndClamping() {
        val todayMonthIndex = TriggerPickerPolicy.monthIndex(2026, 12)
        // Page 0 is the current month.
        assertEquals(2026 to 12, TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, 0))
        // Cross-year forward: Dec 2026 -> Jan 2027 -> Dec 2027.
        assertEquals(2027 to 1, TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, 1))
        assertEquals(2027 to 12, TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, 12))
        // Negative pages clamp to the current month.
        assertEquals(2026 to 12, TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, -5))
        // Pages past the last page clamp to the final month (20 years of pages).
        val lastPage = TriggerPickerPolicy.DATE_PICKER_MONTH_PAGES - 1
        assertEquals(2046 to 11, TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, lastPage))
        assertEquals(
            TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, lastPage),
            TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, lastPage + 99),
        )

        // Month -> page mapping clamps past months to 0 and distant months to the last page.
        assertEquals(0, TriggerPickerPolicy.datePickerPageForMonth(todayMonthIndex, TriggerPickerPolicy.monthIndex(2025, 6)))
        assertEquals(1, TriggerPickerPolicy.datePickerPageForMonth(todayMonthIndex, TriggerPickerPolicy.monthIndex(2027, 1)))
        assertEquals(lastPage, TriggerPickerPolicy.datePickerPageForMonth(todayMonthIndex, TriggerPickerPolicy.monthIndex(2060, 1)))
        val page = TriggerPickerPolicy.datePickerPageForMonth(todayMonthIndex, TriggerPickerPolicy.monthIndex(2031, 3))
        assertEquals(2031 to 3, TriggerPickerPolicy.monthForDatePickerPage(todayMonthIndex, page))
    }

    @Test
    fun shiftMonthRollsOverYearsInBothDirections() {
        assertEquals(2027 to 1, TriggerPickerPolicy.shiftMonth(2026, 12, 1))
        assertEquals(2026 to 12, TriggerPickerPolicy.shiftMonth(2027, 1, -1))
        assertEquals(2028 to 3, TriggerPickerPolicy.shiftMonth(2027, 12, 3))
        assertEquals(2026 to 10, TriggerPickerPolicy.shiftMonth(2027, 1, -3))
    }

    @Test
    fun quickDateSelectionStillRequiresFutureOnceTime() {
        val now = utcMillis(2026, 12, 29, 23, 30)
        val choices = TriggerPickerPolicy.quickDateChoices(now, utc)
        val todayAt2230 = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("once", 22, 30, choices[0].dateUtcMillis, 60),
            now,
            utc,
        )
        assertNull(todayAt2230.trigger)
        assertEquals(TriggerPickerPolicy.ERROR_ONCE_NOT_FUTURE, todayAt2230.error)

        val tomorrowAt2230 = TriggerPickerPolicy.buildTrigger(
            TriggerPickerState("once", 22, 30, choices[1].dateUtcMillis, 60),
            now,
            utc,
        )
        assertNull(tomorrowAt2230.error)
        assertEquals(utcMillis(2026, 12, 30, 22, 30), tomorrowAt2230.trigger?.atMillis)
    }
}
