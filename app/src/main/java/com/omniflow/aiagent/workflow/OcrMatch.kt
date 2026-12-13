package com.omniflow.aiagent.workflow

import kotlin.math.abs

/** A recognised text line and its box in screen pixels. */
data class TextBox(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    fun contains(x: Int, y: Int) = x in left..right && y in top..bottom
}

/**
 * Pure matching on OCR lines (no accessibility tree available). A "card" is approximated as the lines
 * within [bandPx] above/below the anchor line.
 */
object OcrMatch {

    fun find(
        boxes: List<TextBox>,
        keywords: List<String>,
        dates: List<String>,
        times: List<String>,
        button: String?,
        excludes: List<String>,
        bandPx: Int = 260
    ): TextBox? {
        val hasCard = keywords.isNotEmpty() || dates.isNotEmpty() || times.isNotEmpty()
        if (!hasCard) {
            if (button.isNullOrBlank()) return null
            return boxes.filter { !TextMatch.isExcluded(listOf(it.text), excludes) }
                .map { it to TextMatch.buttonScore(it.text, button) }
                .filter { it.second >= 2 && it.first.text.length <= 30 }
                .maxWithOrNull(compareBy<Pair<TextBox, Int>> { it.second }.thenBy { -it.first.text.length })
                ?.first
        }
        val anchors = boxes.filter { b ->
            (keywords.isNotEmpty() && keywords.any { TextMatch.containsLoose(b.text, it) }) ||
                (keywords.isEmpty() && (dates.any { TextMatch.containsDate(b.text, it) } ||
                    times.any { TextMatch.containsToken(TextMatch.spaces(b.text), it) }))
        }
        for (a in anchors) {
            val band = boxes.filter { abs(it.centerY - a.centerY) <= bandPx }
            val bandText = band.joinToString(" | ") { it.text }
            val ok = keywords.all { TextMatch.containsLoose(bandText, it) } &&
                (dates.isEmpty() || dates.any { TextMatch.containsDate(bandText, it) }) &&
                (times.isEmpty() || times.any { TextMatch.containsToken(TextMatch.spaces(bandText), it) }) &&
                !TextMatch.isExcluded(band.map { it.text }, excludes)
            if (!ok) continue
            if (!button.isNullOrBlank()) {
                return band.map { it to TextMatch.buttonScore(it.text, button) }.filter { it.second >= 2 && it.first.text.length <= 30 }
                    .maxByOrNull { it.second }?.first ?: continue
            }
            return a
        }
        return null
    }

    /** Line nearest to a point (for labelling a tap on a screen without accessibility text). */
    fun nearest(boxes: List<TextBox>, x: Int, y: Int, maxDistancePx: Int = 160): TextBox? =
        boxes.firstOrNull { it.contains(x, y) }
            ?: boxes.minByOrNull { abs(it.centerX - x) + abs(it.centerY - y) }
                ?.takeIf { abs(it.centerX - x) + abs(it.centerY - y) <= maxDistancePx }
}
