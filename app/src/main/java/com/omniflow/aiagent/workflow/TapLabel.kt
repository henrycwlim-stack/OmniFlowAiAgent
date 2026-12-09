package com.omniflow.aiagent.workflow

/**
 * Pure logic: from the texts of the element the user tapped, pick the label to search for on replay
 * (e.g. an event card's title) and its time (e.g. "8am").
 */
object TapLabel {
    private val TIME = Regex("^\\d{1,2}([:.]\\d{2})?\\s?([ap]\\.?m\\.?)?$", RegexOption.IGNORE_CASE)
    private val SPLIT = Regex("\\s*(\\n|,\\s|\\s\\|\\s|\\s{2,})\\s*")

    /** Words that describe state or decoration, never what to tap. */
    private val GENERIC = setOf(
        "free", "intensity", "intensity:", "recommended", "payment required", "full", "booked", "sold out",
        "view all", "all", "new", "open", "closed", "available", "more", "details", "see more"
    )

    data class Result(val label: String, val time: String?, val allTexts: List<String>)

    fun isTimeText(t: String): Boolean {
        val s = t.trim()
        return s.isNotEmpty() && TIME.matches(s) && (s.contains(':') || s.contains('.') || s.lowercase().endsWith("m"))
    }

    /** Splits merged accessibility descriptions ("8am, 9am, Jumping Fitness, ...") into parts. */
    fun explode(texts: List<String>): List<String> =
        texts.flatMap { t -> if (t.length > 60) t.split(SPLIT) else listOf(t) }
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun pick(cardTexts: List<String>, tappedText: String?): Result {
        val parts = explode(cardTexts + listOfNotNull(tappedText))
        val time = parts.firstOrNull { isTimeText(it) }
        val candidates = parts.filter { t ->
            t.length in 2..60 && t.count { it.isLetter() } >= 2 &&
                !DateRuleResolver.looksLikeDate(t) && !isTimeText(t) &&
                t.lowercase().trim(':', ' ') !in GENERIC && t.lowercase() !in GENERIC
        }
        val label = when {
            candidates.size == 1 -> candidates[0]
            candidates.isNotEmpty() -> candidates.maxByOrNull { score(it) }!!
            // Only dates/times/statuses: keep what was tapped (e.g. the date tab "Tue, Jan 5").
            else -> tappedText?.trim()?.takeIf { it.isNotEmpty() } ?: parts.firstOrNull().orEmpty()
        }
        // A tapped date tab keeps its date as the label, not a time.
        val keptTime = if (DateRuleResolver.looksLikeDate(label)) null else time
        return Result(label, keptTime, parts)
    }

    /** Titles: many letters, no comma (addresses), not overly long. First wins on ties (titles come first). */
    private fun score(t: String): Int {
        var s = t.count { it.isLetter() }
        if (t.contains(',')) s -= 12
        if (t.length > 45) s -= 10
        if (t.startsWith("(") || t.endsWith(":")) s -= 8
        return s
    }
}
