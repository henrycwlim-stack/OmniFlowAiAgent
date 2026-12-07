package com.omniflow.aiagent.workflow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ResolvedTargetDate(
    val localDate: LocalDate,
    val isAllowedWeekday: Boolean,
    val candidateFormats: List<String>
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

        val formats = if (rule.mode == DateRuleMode.STATIC_TEXT && !rule.staticDateText.isNullOrBlank()) {
            listOf(rule.staticDateText.trim())
        } else {
            DATE_FORMATS.map { targetDate.format(it) }.distinct()
        }

        return ResolvedTargetDate(targetDate, weekdayAllowed, formats)
    }
}

object TimeAliases {
    private val INPUT_FORMATS = listOf("H:mm", "HH:mm", "h:mm a", "h:mma", "H.mm")
        .map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }
    private val OUTPUT_FORMATS = listOf("HH:mm", "H:mm", "h:mm a", "h:mma")
        .map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }

    /** "19:30" -> ["19:30", "7:30 PM", "7:30PM"] so 12h and 24h screens both match. Unparseable input is kept as-is. */
    fun expand(raw: String): List<String> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val parsed = INPUT_FORMATS.firstNotNullOfOrNull { f ->
            runCatching { LocalTime.parse(text.uppercase(Locale.ENGLISH), f) }.getOrNull()
        } ?: return listOf(text)
        return (listOf(text) + OUTPUT_FORMATS.map { parsed.format(it) }).distinct()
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
