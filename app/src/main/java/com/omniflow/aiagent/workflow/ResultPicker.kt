package com.omniflow.aiagent.workflow

/** One result card as seen on screen (pure data, no Android types). */
data class CardInfo(
    val texts: List<String>, val left: Int, val top: Int, val right: Int, val bottom: Int,
    /** Contains a text field (e.g. the search box showing "detox yoga outram"): never a result. */
    val hasInput: Boolean = false
) {
    fun contains(o: CardInfo) = left <= o.left && top <= o.top && right >= o.right && bottom >= o.bottom && this != o
}

/** Pure: picks the first result card (top to bottom) that is available, i.e. shows none of the exclude labels. */
object ResultPicker {

    /**
     * @return index into [cards] of the first qualifying card, or -1.
     * Cards with fewer than 2 texts (tabs, chips, buttons) are not results; a card inside another card is ignored.
     */
    fun pickFirst(
        cards: List<CardInfo>,
        keywords: List<String>,
        dates: List<String>,
        times: List<String>,
        excludes: List<String>,
        /** 2 for tappable cards; 3 when guessing cards from list children (so "Monday, 21 December · 1 event found" headers are skipped). */
        minTexts: Int = 2
    ): Int {
        val results = cards.withIndex()
            .filter { (_, c) -> c.texts.size >= minTexts && !c.hasInput }
            .filter { (_, c) -> cards.none { other -> other.texts.size >= minTexts && other.contains(c) } }
            .sortedWith(compareBy({ it.value.top }, { it.value.left }))
        for ((i, c) in results) {
            val text = c.texts.joinToString(" | ")
            if (!keywords.all { TextMatch.containsLoose(text, it) }) continue
            if (dates.isNotEmpty() && dates.none { TextMatch.containsDate(text, it) }) continue
            if (times.isNotEmpty() && times.none { TextMatch.containsToken(TextMatch.spaces(text), it) }) continue
            if (TextMatch.isExcluded(c.texts, excludes)) continue
            return i
        }
        return -1
    }
}
