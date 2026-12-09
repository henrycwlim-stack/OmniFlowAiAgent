package com.omniflow.aiagent.workflow

enum class BookingResult { BOOKED, NOT_BOOKED, RETRY, NONE }

/** Pure: classifies the target app's screen texts after (or before) a booking tap. */
object BookingCheck {

    /** Returns the result and the screen text that decided it. Order: not booked → retry → booked. */
    fun classify(screenTexts: List<String>, cfg: BookingOutcomeConfig, extraSuccess: List<String> = emptyList()): Pair<BookingResult, String?> {
        val texts = screenTexts.map { TextMatch.spaces(it) }.filter { it.isNotEmpty() }
        fun firstHit(terms: List<String>): String? {
            for (term in terms) {
                val t = term.trim()
                if (t.isEmpty()) continue
                texts.firstOrNull { TextMatch.containsToken(it, t) }?.let { return it }
            }
            return null
        }
        firstHit(cfg.failTexts)?.let { return BookingResult.NOT_BOOKED to it }
        firstHit(cfg.retryTexts)?.let { return BookingResult.RETRY to it }
        firstHit(cfg.successTexts + extraSuccess)?.let { return BookingResult.BOOKED to it }
        return BookingResult.NONE to null
    }
}
