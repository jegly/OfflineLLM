package com.jegly.offlineLLM.ai

/** Turns raw model output into display text. */
object OutputCleaner {

    private val CLOSED_THOUGHTS =
        Regex("<think>.*?</think>|<\\|channel>.*?<channel\\|>", RegexOption.DOT_MATCHES_ALL)
    private val OPEN_THOUGHT = Regex("(?:<think>|<\\|channel>).*", RegexOption.DOT_MATCHES_ALL)

    // The native layer stops at these too; this catches the ones it lets through mid-token.
    private val TURN_MARKERS = listOf(
        "<turn|", "<|turn>", "<|turn_end|>", "<turn_end|>", "<start_of_turn>", "<end_of_turn>",
    )
    private val ALL_TAGS = TURN_MARKERS + listOf("<think>", "</think>", "<|channel>", "<channel|>")

    // A lone "<" at the end of a finished reply is text; "<end_of" is not.
    private const val MIN_FINAL_FRAGMENT = 4

    /**
     * @param isFinal false while streaming, when a half-received tag at the end is held back
     * @param stripThinking false shows the model's reasoning, set off from the answer
     */
    fun clean(raw: String, isFinal: Boolean, stripThinking: Boolean): String {
        if ('<' !in raw) return raw.trim()

        var text = raw
        val marker = TURN_MARKERS.map { text.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull()
        if (marker != null) text = text.substring(0, marker)

        text = text.dropLast(trailingFragmentLength(text, if (isFinal) MIN_FINAL_FRAGMENT else 1))

        text = if (stripThinking) {
            text.replace(CLOSED_THOUGHTS, "").replace(OPEN_THOUGHT, "")
        } else {
            text.replace("<think>", "*Thinking*\n\n")
                .replace("</think>", "\n\n---\n\n")
                .replace("<|channel>thought\n<channel|>", "")
                .replace("<|channel>thought", "*Thinking*\n\n")
                .replace("<channel|>", "\n\n---\n\n")
        }
        return text.trim()
    }

    /** Length of the longest tag prefix [text] ends with, or 0 if shorter than [minLength]. */
    private fun trailingFragmentLength(text: String, minLength: Int): Int {
        val start = text.lastIndexOf('<')
        if (start < 0 || text.length - start < minLength) return 0
        val tail = text.substring(start)
        val isFragment = ALL_TAGS.any { it.length > tail.length && it.startsWith(tail, ignoreCase = true) }
        return if (isFragment) tail.length else 0
    }
}
