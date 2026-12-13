package com.omniflow.aiagent.workflow

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.util.regex.Pattern

data class MatchCandidate(
    val cardBounds: Rect,
    val actionTargetBounds: Rect,
    val combinedCardText: String,
    /** The tappable element itself, when known: lets replay click it directly (instant) instead of injecting a touch. */
    val actionNode: AccessibilityNodeInfo? = null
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
        keyword.isNotBlank() && spaces(haystack).contains(spaces(keyword), ignoreCase = true)

    private val SPACES = Regex("[\\s|]+")
    private val DATE_SEPARATORS = Regex("[\\s|,.\\-]+")

    /** Collapses whitespace, line breaks and the " | " node joiner: "Tue\n5" and "Tue | 5" -> "Tue 5". */
    fun spaces(s: String): String = s.replace(SPACES, " ").trim()

    /** Date comparison form: also drops commas/dots/dashes, so "Mon, Jan 4" == "Mon | Jan 4" == "Mon Jan 4". */
    fun dateForm(s: String): String = s.replace(DATE_SEPARATORS, " ").trim()

    fun containsDate(haystack: String, date: String): Boolean = containsToken(dateForm(haystack), dateForm(date))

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
        val strongDates = (listOfNotNull(matcher.datePattern) + matcher.alternativeDatePatterns)
            .filter { it.isNotBlank() }.distinct()
        if (matcher.anyAvailable) return findAnyAvailable(root, matcher, strongDates, screenHeight)

        // Fast path: ask the app for the nodes containing the most specific text (one call, done inside the app)
        // instead of walking the whole screen. Falls through to the full walk when it finds nothing usable.
        fastMatch(root, matcher, strongDates, screenHeight)?.let { return it }

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, allNodes)
        val visible = allNodes.filter { it.isVisibleToUser }
        // Full dates first; weekday+day ("Tue 5") only if no full date matches anywhere.
        return match(visible, matcher, strongDates, screenHeight)
            ?: matcher.weakDatePatterns.filter { it.isNotBlank() }.distinct().takeIf { it.isNotEmpty() && strongDates.isNotEmpty() }
                ?.let { match(visible, matcher, it, screenHeight) }
    }

    /**
     * First result card in the main (largest vertical) list without an exclude label. Cards are the tappable
     * elements with at least 2 texts; if the app marks nothing tappable, the list's direct children are used.
     */
    private fun findAnyAvailable(
        root: AccessibilityNodeInfo,
        matcher: TargetMatcher,
        strongDates: List<String>,
        screenHeight: Int
    ): MatchCandidate? {
        val all = mutableListOf<AccessibilityNodeInfo>().also { collectNodes(root, it) }.filter { it.isVisibleToUser }
        val rootArea = bounds(root).let { it.width().toLong() * it.height() }.coerceAtLeast(1L)
        val list = all.filter { it.isScrollable }
            .filter { n -> bounds(n).let { it.height() >= it.width() * 0.5f } }
            .maxByOrNull { n -> bounds(n).let { it.width().toLong() * it.height() } }
        val scope = list ?: root
        val inScope = mutableListOf<AccessibilityNodeInfo>().also { collectNodes(scope, it) }.filter { it.isVisibleToUser && it != scope }

        fun textsOf(n: AccessibilityNodeInfo): List<String> =
            mutableListOf<AccessibilityNodeInfo>().also { collectNodes(n, it) }
                .filter { it.isVisibleToUser }.map { nodeText(it) }.filter { it.isNotEmpty() }.distinct()

        var nodes = inScope.filter { n ->
            n.isClickable && bounds(n).let { r -> r.width() > 0 && r.height() > 0 && r.width().toLong() * r.height() < rootArea * 6 / 10 }
        }
        var minTexts = 2
        if (nodes.isEmpty() && list != null) {
            nodes = (0 until list.childCount).mapNotNull { list.getChild(it) }.filter { it.isVisibleToUser }
            minTexts = 3
        }

        fun hasInput(n: AccessibilityNodeInfo) = mutableListOf<AccessibilityNodeInfo>().also { collectNodes(n, it) }.any { it.isEditable }
        val infos = nodes.map { n -> bounds(n).let { r -> CardInfo(textsOf(n), r.left, r.top, r.right, r.bottom, hasInput(n)) } }
        val times = matcher.timePattern?.let { TimeAliases.expand(it) }.orEmpty()
        var idx = ResultPicker.pickFirst(infos, matcher.requiredKeywords, strongDates, times, matcher.excludeKeywords, minTexts)
        if (idx < 0 && strongDates.isNotEmpty() && matcher.weakDatePatterns.isNotEmpty()) {
            idx = ResultPicker.pickFirst(infos, matcher.requiredKeywords, matcher.weakDatePatterns, times, matcher.excludeKeywords, minTexts)
        }
        if (idx < 0) return null
        val node = nodes[idx]
        val b = bounds(node)
        val texts = infos[idx].texts.joinToString(" | ")
        if (!matcher.buttonKeyword.isNullOrBlank()) {
            val cardNodes = mutableListOf<AccessibilityNodeInfo>().also { collectNodes(node, it) }.filter { it.isVisibleToUser }
            val btn = bestButton(cardNodes, matcher.buttonKeyword, emptyList()) ?: return null
            return MatchCandidate(b, bounds(btn), texts, clickableWithin(btn, node))
        }
        // Tap the card's title (the matched text), not its middle: floating buttons such as "Map View" often
        // cover the lower part of the bottom card. Without a title, tap the card's upper part.
        val cardNodes = mutableListOf<AccessibilityNodeInfo>().also { collectNodes(node, it) }.filter { it.isVisibleToUser }
        val title = matcher.requiredKeywords.firstOrNull()?.let { kw ->
            cardNodes.filter { nodeText(it).isNotEmpty() && TextMatch.containsLoose(nodeText(it), kw) }
                .minByOrNull { nodeText(it).length }
        }
        val tap = title?.let { bounds(it) } ?: Rect(b.left, b.top, b.right, b.top + maxOf(1, b.height() * 2 / 5))
        return MatchCandidate(b, tap, texts, node.takeIf { it.isClickable })
    }

    private fun fastMatch(
        root: AccessibilityNodeInfo,
        matcher: TargetMatcher,
        strongDates: List<String>,
        screenHeight: Int
    ): MatchCandidate? {
        val timeOptions = matcher.timePattern?.let { TimeAliases.expand(it) }.orEmpty()
        val queries = when {
            matcher.requiredKeywords.isNotEmpty() -> listOf(matcher.requiredKeywords.first())
            strongDates.isNotEmpty() -> strongDates.take(3)
            timeOptions.isEmpty() && !matcher.buttonKeyword.isNullOrBlank() -> listOf(matcher.buttonKeyword)
            else -> return null
        }
        for (q in queries) {
            val found = try { root.findAccessibilityNodeInfosByText(q.trim()) } catch (e: Exception) { null }
                ?.filter { it.isVisibleToUser }.orEmpty()
            if (found.isEmpty()) continue
            if (matcher.requiredKeywords.isEmpty() && strongDates.isEmpty() && timeOptions.isEmpty()) {
                val btn = bestButton(found, q, matcher.excludeKeywords) ?: continue
                val b = bounds(btn)
                return MatchCandidate(b, b, nodeText(btn), clickableWithin(btn, btn.parent ?: btn) ?: btn.parent?.takeIf { it.isClickable })
            }
            evaluateAnchors(found, matcher, if (matcher.requiredKeywords.isEmpty()) listOf(q) else strongDates, timeOptions, screenHeight)
                ?.let { return it }
        }
        return null
    }

    private fun match(
        visible: List<AccessibilityNodeInfo>,
        matcher: TargetMatcher,
        dateOptions: List<String>,
        screenHeight: Int
    ): MatchCandidate? {
        val timeOptions = matcher.timePattern?.let { TimeAliases.expand(it) }.orEmpty()
        val hasCardCriteria = matcher.requiredKeywords.isNotEmpty() || dateOptions.isNotEmpty() || timeOptions.isNotEmpty()

        if (!hasCardCriteria) {
            // Button-only mode (e.g. MULTI_TAP_KEYWORD "Book" on a detail screen).
            matcher.buttonKeyword?.takeIf { it.isNotBlank() }?.let { kw ->
                val btn = bestButton(visible, kw, matcher.excludeKeywords) ?: return null
                val b = bounds(btn)
                return MatchCandidate(b, b, nodeText(btn), clickableWithin(btn, btn.parent ?: btn) ?: btn.parent?.takeIf { it.isClickable })
            }
            // Recorded node without text: try its view id.
            matcher.viewIdHint?.takeIf { it.isNotBlank() }?.let { id ->
                val n = visible.firstOrNull { it.viewIdResourceName == id } ?: return null
                val b = bounds(n)
                return MatchCandidate(b, b, nodeText(n).ifEmpty { id })
            }
            return null
        }

        fun isAnchorText(t: String): Boolean = t.isNotEmpty() && (
            matcher.requiredKeywords.any { TextMatch.containsLoose(t, it) } ||
                (matcher.requiredKeywords.isEmpty() && (
                    dateOptions.any { TextMatch.containsDate(t, it) } ||
                        timeOptions.any { TextMatch.containsToken(TextMatch.spaces(t), it) }))
            )

        // Anchors: single nodes whose own text matches, plus small groups (e.g. a date tab that shows
        // "Tue" and "5" as two separate texts) whose combined short text matches.
        val singleAnchors = visible.filter { isAnchorText(nodeText(it)) }
        val groupAnchors = visible.filter { n ->
            (n.isClickable || n.childCount in 2..6) && n !in singleAnchors &&
                groupText(n)?.let { isAnchorText(it) } == true
        }
        val anchors = (singleAnchors + groupAnchors)
            .sortedByDescending { it.viewIdResourceName != null && it.viewIdResourceName == matcher.viewIdHint }

        return evaluateAnchors(anchors, matcher, dateOptions, timeOptions, screenHeight)
    }

    /** Checks each anchor's card against keywords, date, time and exclusions; returns the first that passes. */
    private fun evaluateAnchors(
        anchors: List<AccessibilityNodeInfo>,
        matcher: TargetMatcher,
        dateOptions: List<String>,
        timeOptions: List<String>,
        screenHeight: Int
    ): MatchCandidate? {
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
            val dateOk = dateOptions.isEmpty() || dateOptions.any { TextMatch.containsDate(cardText, it) }
            val timeOk = timeOptions.isEmpty() || timeOptions.any { TextMatch.containsToken(TextMatch.spaces(cardText), it) }
            val excluded = TextMatch.isExcluded(cardTexts, matcher.excludeKeywords)
            if (!(keywordsOk && dateOk && timeOk) || excluded) continue

            if (!matcher.buttonKeyword.isNullOrBlank()) {
                // A configured button must exist inside this card; never fall back to tapping the card itself.
                val btn = bestButton(cardNodes, matcher.buttonKeyword, emptyList()) ?: continue
                return MatchCandidate(cardBounds, bounds(btn), cardText, clickableWithin(btn, card))
            }
            val clickable = clickableWithin(anchor, card)
            // Tap the matched text itself (it sits inside the tappable card), not the card's middle,
            // which a floating button may cover.
            return MatchCandidate(cardBounds, bounds(anchor), cardText, clickable)
        }
        return null
    }

    /** Combined text of a small subtree (<= 60 chars, depth <= 3), or null if it is bigger than a tab/chip. */
    private fun groupText(node: AccessibilityNodeInfo): String? {
        val parts = mutableListOf<String>()
        var length = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (n == null || depth > 3) return true
            val t = nodeText(n)
            if (t.isNotEmpty()) {
                parts.add(t)
                length += t.length + 1
                if (length > 60) return false
            }
            for (i in 0 until n.childCount) if (!walk(n.getChild(i), depth + 1)) return false
            return true
        }
        if (!walk(node, 0) || parts.size < 2) return null
        return parts.joinToString(" ")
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
        // Whole-word, button-sized labels only: "Book" matches "Book Now" but never "...get booked quickly...".
        .filter { it.third >= 2 && it.second.length <= 30 }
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
