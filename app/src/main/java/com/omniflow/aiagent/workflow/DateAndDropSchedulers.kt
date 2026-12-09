package com.omniflow.aiagent.workflow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ResolvedTargetDate(
    val localDate: LocalDate,
    val isAllowedWeekday: Boolean,
    val candidateFormats: List<String>,
    /** Weekday + day-number only ("Tue 5"), for date strips that show the month elsewhere. */
    val weakFormats: List<String> = emptyList()
)

object DateRuleResolver {

    /** Formats tried against on-screen labels. The first is used as the primary datePattern / preview. */
    private val DATE_FORMATS = listOf(
        "EEE, MMM d",    // Mon, Jan 4
        "EEEE, d MMMM",  // Monday, 4 January
        "EEE, d MMM",    // Mon, 4 Jan
        "dd MMM yyyy",   // 04 Jan 2027
        "EEE d MMM",     // Mon 4 Jan
        "d MMM",         // 4 Jan
        "MMM d"          // Jan 4
    ).map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }

    private val WEAK_FORMATS = listOf("EEE d", "EEEE d", "d EEE", "EEE dd", "dd EEE")
        .map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }

    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val WEEKDAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
    private val WORD = Regex("[A-Za-z]+")
    private val NUMBER = Regex("\\d+")
    private val NUMERIC_DATE = Regex("(?<!\\d)\\d{1,2}[/-]\\d{1,2}([/-]\\d{2,4})?(?!\\d)")
    private val FILLER_WORDS = setOf("today", "tomorrow", "st", "nd", "rd", "th")

    fun resolve(
        rule: DynamicDateRule,
        zoneId: ZoneId = ZoneId.systemDefault(),
        baseDate: LocalDate = LocalDate.now(zoneId)
    ): ResolvedTargetDate {
        val earliest = baseDate.plusDays(rule.daysAheadOffset.toLong())
        val targetDate = when (rule.mode) {
            DateRuleMode.STATIC_TEXT, DateRuleMode.ROLLING_DAYS_AHEAD -> earliest
            DateRuleMode.NEXT_WEEKDAY_MATCH ->
                if (rule.allowedWeekdays.isEmpty()) earliest
                else (0L..6L).map { earliest.plusDays(it) }.first { it.dayOfWeek in rule.allowedWeekdays }
        }

        val weekdayAllowed = rule.mode == DateRuleMode.STATIC_TEXT ||
            rule.allowedWeekdays.isEmpty() ||
            targetDate.dayOfWeek in rule.allowedWeekdays

        val isStatic = rule.mode == DateRuleMode.STATIC_TEXT && !rule.staticDateText.isNullOrBlank()
        val formats = if (isStatic) listOf(rule.staticDateText!!.trim())
        else DATE_FORMATS.map { targetDate.format(it) }.distinct()
        val weak = if (isStatic) emptyList() else WEAK_FORMATS.map { targetDate.format(it) }.distinct()

        return ResolvedTargetDate(targetDate, weekdayAllowed, formats, weak)
    }

    private fun monthOf(word: String): Int? {
        val w = word.lowercase(Locale.ENGLISH)
        if (w.length < 3) return null
        val i = MONTHS.indexOf(w.take(3))
        // "mar"/"may" etc. must be the month word itself or its full name, not e.g. "market"
        return if (i >= 0 && Month.of(i + 1).getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH)
                .lowercase(Locale.ENGLISH).startsWith(w) || (i >= 0 && w == "sept")) i + 1 else null
    }

    private fun weekdayOf(word: String): DayOfWeek? {
        val w = word.lowercase(Locale.ENGLISH)
        if (w.length < 3) return null
        val i = WEEKDAYS.indexOf(w.take(3))
        if (i < 0) return null
        val d = DayOfWeek.of(i + 1)
        return if (d.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH).lowercase(Locale.ENGLISH).startsWith(w) ||
            w in setOf("tues", "thur", "thurs")) d else null
    }

    /**
     * True when a keyword is essentially a date label ("Mon, Jan 4", "Tue 5", "04 Jan 2027", "5/1"),
     * i.e. only weekday/month words, numbers and punctuation remain. "Sun 10K run" is not a date.
     */
    fun looksLikeDate(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (NUMERIC_DATE.containsMatchIn(t) && t.replace(NUMERIC_DATE, "").none { it.isLetter() }) return true
        if (!NUMBER.containsMatchIn(t)) return false
        val words = WORD.findAll(t).map { it.value }.toList()
        val hasDateWord = words.any { monthOf(it) != null || weekdayOf(it) != null }
        val otherLetters = words.filter { monthOf(it) == null && weekdayOf(it) == null && it.lowercase(Locale.ENGLISH) !in FILLER_WORDS }
            .sumOf { it.length }
        return hasDateWord && otherLetters == 0
    }

    /**
     * Days from [today] to the date a recorded label refers to: "Mon, Jan 4" on Dec 7 -> 28.
     * Labels without a month ("Tue 5") resolve to the next date with that weekday and day number.
     * Returns null when the label is not a date.
     */
    fun inferOffsetDays(label: String, today: LocalDate = LocalDate.now()): Int? {
        if (!looksLikeDate(label)) return null
        val words = WORD.findAll(label).map { it.value }.toList()
        val month = words.firstNotNullOfOrNull { monthOf(it) }
        val weekday = words.firstNotNullOfOrNull { weekdayOf(it) }
        val numbers = NUMBER.findAll(label).map { it.value.toInt() }.toList()
        val year = numbers.firstOrNull { it in 2000..2100 }
        val day = numbers.firstOrNull { it in 1..31 }

        val candidate: LocalDate? = when {
            month != null && day != null -> {
                val years = if (year != null) listOf(year) else listOf(today.year, today.year + 1)
                years.mapNotNull { y -> runCatching { LocalDate.of(y, month, day) }.getOrNull() }
                    .filter { weekday == null || it.dayOfWeek == weekday }
                    .filter { !it.isBefore(today) }
                    .minOrNull()
            }
            weekday != null && day != null ->
                (0L..400L).map { today.plusDays(it) }.firstOrNull { it.dayOfMonth == day && it.dayOfWeek == weekday }
            else -> null
        }
        return candidate?.let { java.time.temporal.ChronoUnit.DAYS.between(today, it).toInt() }
    }
}

object TimeAliases {
    // Also covers styles like "8am", "7.15am", "12.45pm" (Healthy 365 and many SG apps)
    private val INPUT_FORMATS = listOf("H:mm", "HH:mm", "h:mm a", "h:mma", "h.mma", "h.mm a", "ha", "h a", "H.mm")
        .map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }
    private val OUTPUT_FORMATS = listOf("HH:mm", "H:mm", "h:mm a", "h:mma", "h.mma")
        .map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }
    private val HOUR_ONLY = DateTimeFormatter.ofPattern("ha", Locale.ENGLISH)

    /** "19:30" -> ["19:30", "7:30 PM", "7:30PM"] so 12h and 24h screens both match. Unparseable input is kept as-is. */
    fun expand(raw: String): List<String> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val parsed = INPUT_FORMATS.firstNotNullOfOrNull { f ->
            runCatching { LocalTime.parse(text.uppercase(Locale.ENGLISH), f) }.getOrNull()
        } ?: return listOf(text)
        val hourOnly = if (parsed.minute == 0) listOf(parsed.format(HOUR_ONLY)) else emptyList() // "8AM"
        return (listOf(text) + OUTPUT_FORMATS.map { parsed.format(it) } + hourOnly).distinct()
    }
}

object DropClockSynchronizer {

    /** Epoch millis of the next occurrence of the configured wall-clock time (tomorrow if already passed). */
    fun nextDropEpochMs(config: DropTriggerConfig, zoneId: ZoneId = ZoneId.systemDefault()): Long {
        val now = ZonedDateTime.now(zoneId)
        var target = now.withHour(config.hour24.coerceIn(0, 23))
            .withMinute(config.minute.coerceIn(0, 59))
            .withSecond(config.second.coerceIn(0, 59))
            .withNano(0)
        if (!target.isAfter(now)) target = target.plusDays(1)
        return target.toInstant().toEpochMilli()
    }

    /**
     * Coarse coroutine delay until 50 ms before the target, then a busy-wait for the final 50 ms.
     * The busy-wait runs on Dispatchers.Default so the UI thread is never blocked.
     * (Thread.onSpinWait() is avoided: it is not available on every API level this app supports.)
     */
    suspend fun awaitExactDropTime(
        config: DropTriggerConfig,
        zoneId: ZoneId = ZoneId.systemDefault(),
        onCountdownTick: (remainingMs: Long) -> Unit
    ) {
        if (!config.enabled) return
        val targetEpochMs = nextDropEpochMs(config, zoneId)

        while (true) {
            val remaining = targetEpochMs - System.currentTimeMillis()
            if (remaining <= 50L) break
            onCountdownTick(remaining)
            delay(minOf(remaining - 45L, 250L))
        }

        withContext(Dispatchers.Default) {
            while (System.currentTimeMillis() < targetEpochMs) {
                // tight spin for the last <=50 ms
            }
            ensureActive()
        }
    }
}
