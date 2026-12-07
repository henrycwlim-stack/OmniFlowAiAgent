package com.omniflow.aiagent.workflow

/** One visible text on screen, as seen by the screen checker. */
data class ScreenTextNode(val text: String, val top: Int, val inScrollable: Boolean)

/**
 * Pure (Android-free) logic deciding which texts identify a screen and whether the current screen matches.
 */
object ScreenCheck {
    private val TIME = Regex("\\d{1,2}[:.]\\d{2}")

    /** Texts that stay the same from day to day: no dates, times, counters or long sentences. */
    fun isStableText(raw: String): Boolean {
        val t = raw.trim()
        if (t.length !in 2..30) return false
        if (DateRuleResolver.looksLikeDate(t) || TIME.containsMatchIn(t)) return false
        val digits = t.count { it.isDigit() }
        return digits.toFloat() / t.length < 0.3f && t.any { it.isLetter() }
    }

    /**
     * Up to [max] candidate texts for a screen: fixed (non-scrolling) texts top to bottom first,
     * topped up with list texts only if the fixed part has fewer than 3.
     */
    fun candidates(nodes: List<ScreenTextNode>, max: Int = 15): List<String> {
        val fixed = nodes.filter { !it.inScrollable && isStableText(it.text) }
            .sortedBy { it.top }.map { it.text.trim() }.distinct()
        val result = fixed.take(max).toMutableList()
        if (result.size < 3) {
            nodes.filter { it.inScrollable && isStableText(it.text) }.sortedBy { it.top }
                .map { it.text.trim() }.distinct().filter { it !in result }
                .take(3 - result.size).forEach { result.add(it) }
        }
        return result
    }

    /**
     * For each recorded screen, keeps the texts that tell it apart from the other recorded screens
     * (a bottom-navigation label present on every screen identifies nothing). Max 5 per screen.
     */
    fun chooseDistinctAnchors(candidatesPerStep: List<List<String>>, max: Int = 5): List<List<String>> {
        val distinctScreens = candidatesPerStep.filter { it.isNotEmpty() }.map { it.toSet() }.distinct()
        val freq = HashMap<String, Int>()
        distinctScreens.forEach { s -> s.forEach { t -> freq[t] = (freq[t] ?: 0) + 1 } }
        return candidatesPerStep.map { cands ->
            if (cands.isEmpty()) return@map emptyList()
            if (distinctScreens.size < 2) return@map cands.take(max)
            // Texts found on this screen only are the real identifiers (e.g. "Class Schedule").
            val unique = cands.filter { (freq[it] ?: 0) == 1 }
            val chosen = unique.take(max).toMutableList()
            if (chosen.size < 2) {
                // Top up with the rarest shared texts, never ones present on every recorded screen.
                cands.filter { it !in chosen && (freq[it] ?: 0) < distinctScreens.size }
                    .sortedBy { freq[it] ?: 0 }
                    .take(2 - chosen.size)
                    .forEach { chosen.add(it) }
            }
            chosen.ifEmpty { cands.take(3) }
        }
    }

    fun missing(expected: ScreenFingerprint, screenTexts: List<String>): List<String> {
        val joined = TextMatch.spaces(screenTexts.joinToString(" | "))
        return expected.anchorTexts.filter { !TextMatch.containsToken(joined, TextMatch.spaces(it)) }
    }

    /** At least half of the anchor texts must be visible (falls back to the window class when no texts). */
    fun matches(expected: ScreenFingerprint, screenTexts: List<String>, windowClass: String?): Boolean {
        val n = expected.anchorTexts.size
        if (n == 0) return expected.windowClass == null || windowClass == null || expected.windowClass == windowClass
        val found = n - missing(expected, screenTexts).size
        return found >= (n + 1) / 2
    }
}
