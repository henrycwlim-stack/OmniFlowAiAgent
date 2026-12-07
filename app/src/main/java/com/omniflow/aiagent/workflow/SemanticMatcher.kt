package com.omniflow.aiagent.workflow

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.util.regex.Pattern

data class MatchCandidate(
    val cardBounds: Rect,
    val actionTargetBounds: Rect,
    val combinedCardText: String
)

/** Pure text helpers (no Android types) so they can be unit-tested on the JVM. */
object TextMatch {
    private val cache = HashMap<String, Pattern>()

    /**
     * Whole-token, case-insensitive match: "Jan 4" matches "Mon, Jan 4 |" but not "Jan 14";
     * "9:30" does not match "19:30"; "FULL" does not match "Fully".
     */
    fun containsToken(haystack: String, token: String): Boolean {
        val t = token.trim()
        if (t.isEmpty()) return false
        val p = synchronized(cache) {
            cache.getOrPut(t) {
                Pattern.compile(
                    "(?<![\\p{L}\\p{N}])" + Pattern.quote(t) + "(?![\\p{L}\\p{N}])",
                    Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
                )
            }
        }
        return p.matcher(haystack).find()
    }

    fun containsLoose(haystack: String, keyword: String): Boolean =
        keyword.isNotBlank() && haystack.contains(keyword.trim(), ignoreCase = true)

    /**
     * Status-label exclusion, evaluated per node text:
     *  - a node whose whole text equals the term (any case) is excluded  -> badge "Full", "Booked"
     *  - a single ALL-CAPS term ("FULL", "BOOKED") must appear in capitals -> "Full Body HIIT" is NOT excluded
     *  - any other term ("Session full", "SOLD OUT") matches whole-word, any case
     */
    fun isExcluded(nodeTexts: List<String>, terms: List<String>): Boolean = terms.any { raw ->
        val term = raw.trim()
        if (term.isEmpty()) return@any false
        val allCapsWord = !term.contains(' ') && term.any { it.isLetter() } && term == term.uppercase()
        nodeTexts.any { t ->
            val text = t.trim()
            when {
                text.equals(term, ignoreCase = true) -> true
                allCapsWord -> containsTokenCaseSensitive(text, term)
                else -> containsToken(text, term)
            }
        }
    }

    private fun containsTokenCaseSensitive(haystack: String, token: String): Boolean =
        Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(token) + "(?![\\p{L}\\p{N}])").containsMatchIn(haystack)

    /** 3 = exact label, 2 = whole word, 1 = substring, 0 = no match. */
    fun buttonScore(nodeText: String, keyword: String): Int {
        val text = nodeText.trim()
        val kw = keyword.trim()
        return when {
            kw.isEmpty() || text.isEmpty() -> 0
            text.equals(kw, ignoreCase = true) -> 3
            containsToken(text, kw) -> 2
            text.contains(kw, ignoreCase = true) -> 1
            else -> 0
        }
    }
}

object SemanticMatcher {

    /**
     * @param screenHeight used to stop the card walk before a parent that is basically the whole screen.
     */
    fun findBestMatch(
        root: AccessibilityNodeInfo?,
        matcher: TargetMatcher,
        screenHeight: Int = 2400
    ): MatchCandidate? {
        if (root == null) return null
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, allNodes)
        val visible = allNodes.filter { it.isVisibleToUser }

        val dateOptions = (listOfNotNull(matcher.datePattern) + matcher.alternativeDatePatterns)
            .filter { it.isNotBlank() }.distinct()
        val timeOptions = matcher.timePattern?.let { TimeAliases.expand(it) }.orEmpty()
        val hasCardCriteria = matcher.requiredKeywords.isNotEmpty() || dateOptions.isNotEmpty() || timeOptions.isNotEmpty()

        if (!hasCardCriteria) {
            // Button-only mode (e.g. MULTI_TAP_KEYWORD "Book" on a detail screen).
            matcher.buttonKeyword?.takeIf { it.isNotBlank() }?.let { kw ->
                val btn = bestButton(visible, kw, matcher.excludeKeywords) ?: return null
                val b = bounds(btn)
                return MatchCandidate(b, b, nodeText(btn))
            }
            // Recorded node without text: try its view id.
            matcher.viewIdHint?.takeIf { it.isNotBlank() }?.let { id ->
                val n = visible.firstOrNull { it.viewIdResourceName == id } ?: return null
                val b = bounds(n)
                return MatchCandidate(b, b, nodeText(n).ifEmpty { id })
            }
            return null
        }

        // Anchors: nodes carrying any primary criterion. Keywords are loose substrings (user intent),
        // dates and times are whole-token matches to avoid "Jan 4" ~ "Jan 14" style false positives.
        val anchors = visible.filter { n ->
            val t = nodeText(n)
            t.isNotEmpty() && (
                matcher.requiredKeywords.any { TextMatch.containsLoose(t, it) } ||
                    (matcher.requiredKeywords.isEmpty() && (
                        dateOptions.any { TextMatch.containsToken(t, it) } ||
                            timeOptions.any { TextMatch.containsToken(t, it) }))
                )
        }.sortedByDescending { it.viewIdResourceName != null && it.viewIdResourceName == matcher.viewIdHint }

        val seenCards = HashSet<String>()
        for (anchor in anchors) {
            val card = findEnclosingCard(anchor, screenHeight)
            val cardBounds = bounds(card)
            if (!seenCards.add(cardBounds.flattenToString())) continue

            val cardNodes = mutableListOf<AccessibilityNodeInfo>().also { collectNodes(card, it) }
                .filter { it.isVisibleToUser }
            val cardTexts = cardNodes.map { nodeText(it) }.filter { it.isNotEmpty() }
            val cardText = cardTexts.joinToString(" | ")

            val keywordsOk = matcher.requiredKeywords.all { TextMatch.containsLoose(cardText, it) }
            val dateOk = dateOptions.isEmpty() || dateOptions.any { TextMatch.containsToken(cardText, it) }
            val timeOk = timeOptions.isEmpty() || timeOptions.any { TextMatch.containsToken(cardText, it) }
            val excluded = TextMatch.isExcluded(cardTexts, matcher.excludeKeywords)
            if (!(keywordsOk && dateOk && timeOk) || excluded) continue

            val actionBounds = if (!matcher.buttonKeyword.isNullOrBlank()) {
                // A configured button must exist inside this card; never fall back to tapping the card itself.
                val btn = bestButton(cardNodes, matcher.buttonKeyword, emptyList()) ?: continue
                bounds(btn)
            } else {
                bounds(clickableWithin(anchor, card) ?: anchor)
            }
            return MatchCandidate(cardBounds, actionBounds, cardText)
        }
        return null
    }

    /** Walks up to 4 parents to the entry card, stopping before scroll containers or near-full-screen parents. */
    private fun findEnclosingCard(start: AccessibilityNodeInfo, screenHeight: Int): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo = start
        var candidate = start
        repeat(4) {
            val parent = current.parent ?: return candidate
            val rect = bounds(parent)
            if (parent.isScrollable || rect.height() > screenHeight * 0.6f) return candidate
            if (parent.isClickable || parent.childCount >= 2) candidate = parent
            current = parent
        }
        return candidate
    }

    /** Nearest clickable node from [node] up to (and including) [limit]. */
    private fun clickableWithin(node: AccessibilityNodeInfo, limit: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        var guard = 0
        while (n != null && guard++ < 6) {
            if (n.isClickable) return n
            if (n == limit) return null
            n = n.parent
        }
        return null
    }

    private fun bestButton(
        nodes: List<AccessibilityNodeInfo>,
        keyword: String,
        excludes: List<String>
    ): AccessibilityNodeInfo? = nodes
        .asSequence()
        .filter { it.isVisibleToUser && it.isEnabled }
        .map { it to nodeText(it) }
        .filter { (_, t) -> !TextMatch.isExcluded(listOf(t), excludes) }
        .map { (n, t) -> Triple(n, t, TextMatch.buttonScore(t, keyword)) }
        .filter { it.third > 0 }
        .sortedWith(
            compareByDescending<Triple<AccessibilityNodeInfo, String, Int>> { it.third }
                .thenByDescending { it.first.isClickable || it.first.parent?.isClickable == true }
                .thenBy { it.second.length }
        )
        .firstOrNull()?.first

    fun nodeText(node: AccessibilityNodeInfo): String =
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .joinToString(" ")

    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also { node.getBoundsInScreen(it) }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (node == null || depth > 40) return
        out.add(node)
        for (i in 0 until node.childCount) collectNodes(node.getChild(i), out, depth + 1)
    }
}
