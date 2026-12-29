package dev.droidcue.app.ui

import dev.droidcue.app.data.Trigger
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class LocalCalendarDate(val year: Int, val month: Int, val day: Int)

data class QuickDateOption(
    val key: String,
    val label: String,
    val dateUtcMillis: Long,
)

data class OnceSelection(
    /** Material3 DatePicker UTC-midnight millis representing the selected local calendar date. */
    val dateUtcMillis: Long,
    val hour: Int,
    val minute: Int,
)

data class TriggerPickerState(
    val kind: String,
    val hour: Int,
    val minute: Int,
    val onceDateUtcMillis: Long?,
    val intervalMinutes: Int,
)

data class TriggerBuildResult(
    val trigger: Trigger?,
    val error: String?,
)

/**
 * Pure picker state/validation for the automation trigger sheet (no Android framework calls).
 *
 * The sheet only exposes [TriggerPickerState] through date/time pickers; these helpers own the
 * defaults, echo of existing triggers, once-time future validation and HH:mm formatting so the
 * behavior can be unit tested without Compose.
 */
object TriggerPickerPolicy {
    const val KIND_NONE = "none"
    const val KIND_DAILY = "daily"
    const val KIND_WORKDAYS = "workdays"
    const val KIND_ONCE = "once"
    const val KIND_INTERVAL = "interval"

    const val DEFAULT_HOUR = 22
    const val DEFAULT_MINUTE = 30
    const val DEFAULT_INTERVAL_MINUTES = 60
    const val MIN_INTERVAL_MINUTES = 5
    const val MAX_INTERVAL_MINUTES = 1440
    private const val DEFAULT_ONCE_OFFSET_MS = 60L * 60L * 1000L

    const val ERROR_ONCE_NOT_FUTURE = "所选时间需晚于当前时间，请重新选择"
    const val ERROR_INVALID_TIME = "时间无效，请重新选择"
    const val ERROR_SELECT_DATE = "请选择有效的日期"

    fun parseTime(text: String?): Pair<Int, Int>? {
        val parts = text?.trim().orEmpty().split(":")
        if (parts.size != 2) return null
        val hour = parts[0].trim().toIntOrNull()?.takeIf { it in 0..23 } ?: return null
        val minute = parts[1].trim().toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        return hour to minute
    }

    fun formatTime(hour: Int, minute: Int): String =
        String.format(Locale.ROOT, "%02d:%02d", hour, minute)

    fun clampInterval(minutes: Int): Int =
        minutes.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES)

    /** UTC midnight millis used by Material3 DatePicker for a local calendar date (month 1..12). */
    fun utcDateMillis(year: Int, month: Int, day: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(year, month - 1, day, 0, 0, 0)
        return cal.timeInMillis
    }

    fun localDateFromUtcMillis(utcMillis: Long): LocalCalendarDate {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = utcMillis }
        return LocalCalendarDate(
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            day = cal.get(Calendar.DAY_OF_MONTH),
        )
    }

    fun formatDate(utcMillis: Long): String {
        val date = localDateFromUtcMillis(utcMillis)
        return String.format(Locale.ROOT, "%04d-%02d-%02d", date.year, date.month, date.day)
    }

    /** Localized-by-UI short weekday label derived from the UTC-midnight calendar date. */
    fun weekdayLabel(utcMillis: Long): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = utcMillis }
        return when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "周一"
            Calendar.TUESDAY -> "周二"
            Calendar.WEDNESDAY -> "周三"
            Calendar.THURSDAY -> "周四"
            Calendar.FRIDAY -> "周五"
            Calendar.SATURDAY -> "周六"
            else -> "周日"
        }
    }

    /** UTC-midnight millis for the local calendar date [offsetDays] away from [nowMillis]. */
    fun offsetLocalDateUtcMillis(
        nowMillis: Long,
        offsetDays: Int,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMillis
            // Noon avoids DST transitions that happen at midnight.
            set(Calendar.HOUR_OF_DAY, 12)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, offsetDays)
        }
        return utcDateMillis(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )
    }

    /** Strictly next week's Monday in the local timezone (Monday + 7 days, Sunday + 1 day). */
    fun nextMondayUtcMillis(
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
        val dayOfWeek = cal.get(Calendar.DAY_OF_WEEK)
        val daysUntilNextMonday = ((Calendar.MONDAY - dayOfWeek + 7) % 7).let { if (it == 0) 7 else it }
        return offsetLocalDateUtcMillis(nowMillis, daysUntilNextMonday, timeZone)
    }

    /** Quick date chips: today, tomorrow, day after tomorrow, and next Monday. */
    fun quickDateChoices(
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<QuickDateOption> = listOf(
        QuickDateOption("today", "今天", offsetLocalDateUtcMillis(nowMillis, 0, timeZone)),
        QuickDateOption("tomorrow", "明天", offsetLocalDateUtcMillis(nowMillis, 1, timeZone)),
        QuickDateOption("day_after_tomorrow", "后天", offsetLocalDateUtcMillis(nowMillis, 2, timeZone)),
        QuickDateOption("next_monday", "下周一", nextMondayUtcMillis(nowMillis, timeZone)),
    )

    /** Quick time presets shown in the time picker dialog. */
    val QUICK_TIMES: List<Pair<Int, Int>> = listOf(8 to 0, 12 to 0, 18 to 0, 21 to 0)

    /** Shift a calendar month by [deltaMonths], normalizing across year boundaries. */
    fun shiftMonth(year: Int, month: Int, deltaMonths: Int): Pair<Int, Int> {
        val total = year * 12 + (month - 1) + deltaMonths
        return Math.floorDiv(total, 12) to (Math.floorMod(total, 12) + 1)
    }

    /** Number of date-picker month pages: the current month plus 239 future months (20 years). */
    const val DATE_PICKER_MONTH_PAGES = 240

    /** Absolute month index (`year * 12 + month - 1`) for date-picker page math. */
    fun monthIndex(year: Int, month: Int): Int = year * 12 + (month - 1)

    /** Picker page for [targetMonthIndex]; page 0 is the current month and past months clamp to 0. */
    fun datePickerPageForMonth(todayMonthIndex: Int, targetMonthIndex: Int): Int =
        (targetMonthIndex - todayMonthIndex).coerceIn(0, DATE_PICKER_MONTH_PAGES - 1)

    /** (year, month) shown on [page] of the date picker, relative to [todayMonthIndex]. */
    fun monthForDatePickerPage(todayMonthIndex: Int, page: Int): Pair<Int, Int> {
        val monthIndex = todayMonthIndex + page.coerceIn(0, DATE_PICKER_MONTH_PAGES - 1)
        return Math.floorDiv(monthIndex, 12) to (Math.floorMod(monthIndex, 12) + 1)
    }

    /**
     * Monday-first day numbers for a month grid, with null placeholders for leading/trailing
     * blanks. Rows are complete weeks so the grid can be rendered as [days].chunked(7).
     */
    fun monthGridDays(year: Int, month: Int): List<Int?> {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month - 1, 1, 0, 0, 0)
        }
        val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        val leadingBlanks = (cal.get(Calendar.DAY_OF_WEEK) - Calendar.MONDAY + 7) % 7
        val cellCount = ((leadingBlanks + daysInMonth + 6) / 7) * 7
        return List(cellCount) { index ->
            val day = index - leadingBlanks + 1
            day.takeIf { it in 1..daysInMonth }
        }
    }

    fun formatOnceSummary(onceDateUtcMillis: Long?, hour: Int, minute: Int): String {
        val date = onceDateUtcMillis?.let(::formatDate) ?: "--"
        return "$date ${formatTime(hour, minute)}"
    }

    /** Default one-time selection: local now + 1 hour, truncated to the minute (always in the future). */
    fun defaultOnceSelection(
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): OnceSelection {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMillis + DEFAULT_ONCE_OFFSET_MS
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return OnceSelection(
            dateUtcMillis = utcDateMillis(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
            ),
            hour = cal.get(Calendar.HOUR_OF_DAY),
            minute = cal.get(Calendar.MINUTE),
        )
    }

    /** Echo an existing trigger's values; new triggers keep the original 22:30 / future-once defaults. */
    fun stateFromTrigger(
        trigger: Trigger,
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): TriggerPickerState {
        val kind = when {
            trigger.type == "none" -> KIND_NONE
            trigger.kind == KIND_DAILY -> KIND_DAILY
            trigger.kind == KIND_WORKDAYS -> KIND_WORKDAYS
            trigger.kind == KIND_ONCE -> KIND_ONCE
            trigger.kind == KIND_INTERVAL -> KIND_INTERVAL
            else -> KIND_NONE
        }
        val interval = clampInterval(trigger.intervalMinutes ?: DEFAULT_INTERVAL_MINUTES)
        val defaultOnce = defaultOnceSelection(nowMillis, timeZone)
        if (kind == KIND_ONCE) {
            val at = trigger.atMillis
            if (at != null) {
                val cal = Calendar.getInstance(timeZone).apply { timeInMillis = at }
                return TriggerPickerState(
                    kind = kind,
                    hour = cal.get(Calendar.HOUR_OF_DAY),
                    minute = cal.get(Calendar.MINUTE),
                    onceDateUtcMillis = utcDateMillis(
                        cal.get(Calendar.YEAR),
                        cal.get(Calendar.MONTH) + 1,
                        cal.get(Calendar.DAY_OF_MONTH),
                    ),
                    intervalMinutes = interval,
                )
            }
            return TriggerPickerState(
                kind = kind,
                hour = defaultOnce.hour,
                minute = defaultOnce.minute,
                onceDateUtcMillis = defaultOnce.dateUtcMillis,
                intervalMinutes = interval,
            )
        }
        val parsed = parseTime(trigger.time)
        return TriggerPickerState(
            kind = kind,
            hour = parsed?.first ?: DEFAULT_HOUR,
            minute = parsed?.second ?: DEFAULT_MINUTE,
            onceDateUtcMillis = defaultOnce.dateUtcMillis,
            intervalMinutes = interval,
        )
    }

    /**
     * Keep the current once date/time when it is still in the future; otherwise fall back to the
     * default future selection (used when switching to or opening the once picker).
     */
    fun ensureFutureOnceSelection(
        onceDateUtcMillis: Long?,
        hour: Int,
        minute: Int,
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): OnceSelection {
        if (resolveOnceAtMillis(onceDateUtcMillis, hour, minute, nowMillis, timeZone) != null) {
            return OnceSelection(onceDateUtcMillis!!, hour, minute)
        }
        return defaultOnceSelection(nowMillis, timeZone)
    }

    /** Local epoch millis for the selected date/time only when it is strictly later than [nowMillis]. */
    fun resolveOnceAtMillis(
        onceDateUtcMillis: Long?,
        hour: Int,
        minute: Int,
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long? {
        if (onceDateUtcMillis == null) return null
        if (hour !in 0..23 || minute !in 0..59) return null
        val date = localDateFromUtcMillis(onceDateUtcMillis)
        val cal = Calendar.getInstance(timeZone)
        cal.clear()
        cal.set(date.year, date.month - 1, date.day, hour, minute, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (cal.get(Calendar.YEAR) != date.year ||
            cal.get(Calendar.MONTH) != date.month - 1 ||
            cal.get(Calendar.DAY_OF_MONTH) != date.day ||
            cal.get(Calendar.HOUR_OF_DAY) != hour ||
            cal.get(Calendar.MINUTE) != minute
        ) {
            return null
        }
        return cal.timeInMillis.takeIf { it > nowMillis }
    }

    /** Material3 DatePicker guard: only today or later local calendar dates are selectable. */
    fun isDateSelectable(
        utcDateMillis: Long,
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Boolean {
        val today = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
        val todayUtc = utcDateMillis(
            today.get(Calendar.YEAR),
            today.get(Calendar.MONTH) + 1,
            today.get(Calendar.DAY_OF_MONTH),
        )
        return utcDateMillis >= todayUtc
    }

    fun buildTrigger(
        state: TriggerPickerState,
        nowMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): TriggerBuildResult = when (state.kind) {
        KIND_DAILY, KIND_WORKDAYS -> {
            if (state.hour !in 0..23 || state.minute !in 0..59) {
                TriggerBuildResult(null, ERROR_INVALID_TIME)
            } else {
                TriggerBuildResult(
                    Trigger(
                        type = "schedule",
                        kind = state.kind,
                        time = formatTime(state.hour, state.minute),
                    ),
                    null,
                )
            }
        }
        KIND_ONCE -> {
            if (state.onceDateUtcMillis == null) {
                TriggerBuildResult(null, ERROR_SELECT_DATE)
            } else if (state.hour !in 0..23 || state.minute !in 0..59) {
                TriggerBuildResult(null, ERROR_INVALID_TIME)
            } else {
                val at = resolveOnceAtMillis(
                    state.onceDateUtcMillis,
                    state.hour,
                    state.minute,
                    nowMillis,
                    timeZone,
                )
                if (at == null) {
                    TriggerBuildResult(null, ERROR_ONCE_NOT_FUTURE)
                } else {
                    TriggerBuildResult(
                        Trigger(type = "schedule", kind = KIND_ONCE, atMillis = at),
                        null,
                    )
                }
            }
        }
        KIND_INTERVAL -> TriggerBuildResult(
            Trigger(
                type = "schedule",
                kind = KIND_INTERVAL,
                intervalMinutes = clampInterval(state.intervalMinutes),
            ),
            null,
        )
        else -> TriggerBuildResult(Trigger(type = "none"), null)
    }
}
