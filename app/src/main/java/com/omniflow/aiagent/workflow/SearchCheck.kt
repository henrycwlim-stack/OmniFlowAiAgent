package com.omniflow.aiagent.workflow

/**
 * Did a search actually show its results? Some apps (e.g. Healthy 365 Events) sometimes keep showing the default
 * "Today" list after a search. Pure logic so it can be tested off-device.
 */
object SearchCheck {
    enum class Verdict { OK, NO_RESULTS, WRONG_LIST }

    private val STOP = setOf("the", "and", "or", "of", "in", "at", "on", "for", "to", "a", "an", "by", "with", "@")
    /** Day tabs of the default list: "Today", "Tomorrow", "Tue, Dec 15", "Sat Dec 19". */
    private val DAY_TAB = Regex("""^(today|tomorrow|(mon|tue|wed|thu|fri|sat|sun),?\s+([a-z]{3}\s+\d{1,2}|\d{1,2}\s+[a-z]{3}))$""", RegexOption.IGNORE_CASE)
    /** Shown on real search results: "1 event found", "9 events found". */
    private val COUNT_FOUND = Regex("""\b\d+\s+(events?|results?|sessions?)\s+found\b""", RegexOption.IGNORE_CASE)
    /** Only on the default Events list (Healthy 365). */
    private val DEFAULT_ONLY = listOf("Enter Partner Code")

    /** The app's default list (row of day tabs, partner-code link) rather than search results. */
    fun isDefaultList(texts: List<String>): Boolean {
        val tabs = texts.count { DAY_TAB.matches(TextMatch.spaces(it)) }
        if (tabs >= 3) return true
        val found = texts.any { COUNT_FOUND.containsMatchIn(it) }
        return !found && texts.any { t -> DEFAULT_ONLY.any { TextMatch.containsToken(t, it) } }
    }

    private val NO_RESULTS = Regex("""\b(no|0)\s+(events?|results?|sessions?|classes|activities)(\s+found)?\b""", RegexOption.IGNORE_CASE)

    /** Search words worth checking ("detox yoga outram" -> detox, yoga, outram). */
    fun words(query: String): List<String> =
        query.split(Regex("""[^\p{L}\p{N}]+""")).map { it.trim() }.filter { it.length >= 2 && it.lowercase() !in STOP }.distinct()

    /** Screen texts that belong to the results (drops the search box's own text). */
    fun resultTexts(screen: List<String>, boxTexts: List<String>, query: String): List<String> {
        val drop = (boxTexts + query).map { TextMatch.spaces(it).lowercase() }.toSet()
        return screen.map { TextMatch.spaces(it) }.filter { it.isNotEmpty() && it.lowercase() !in drop }
    }

    /**
     * @param before result texts just before the search was submitted (the default list), or null if unknown.
     * @param after result texts after the search settled.
     * @param mustShow optional texts a correct result list always shows (set in the editor).
     */
    fun verdict(query: String, before: List<String>?, after: List<String>, mustShow: List<String> = emptyList()): Pair<Verdict, String?> {
        if (after.any { NO_RESULTS.containsMatchIn(it) }) return Verdict.NO_RESULTS to "the app says no results"
        if (isDefaultList(after)) return Verdict.WRONG_LIST to "the app shows its default day-tab list, not the search results"
        val joined = after.joinToString(" \n ")
        mustShow.firstOrNull { it.isNotBlank() && !TextMatch.containsLoose(joined, it) }?.let {
            return Verdict.WRONG_LIST to "results don't show '$it'"
        }
        if (before != null && before.size >= 2 && before.toSet() == after.toSet()) {
            return Verdict.WRONG_LIST to "the list didn't change after the search"
        }
        val missing = words(query).filter { !TextMatch.containsLoose(joined, it) }
        if (after.size >= 3 && missing.isNotEmpty()) {
            return Verdict.WRONG_LIST to "no result mentions '${missing.joinToString(" ")}'"
        }
        return Verdict.OK to null
    }
}
