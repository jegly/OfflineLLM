package com.jegly.offlineLLM.utils

// Fenced blocks (closed, or still open while streaming) and inline code spans.
private val CODE = Regex("```.*?(?:```|\\z)|`[^`\\n]+`", RegexOption.DOT_MATCHES_ALL)
private val BLOCK_MATH = Regex("""\$\$(.+?)\$\$""", RegexOption.DOT_MATCHES_ALL)

// The usual rule for telling math from money: no space just inside either dollar sign, and
// no digit after the closing one. "$5 and $10" stays as it is.
private val INLINE_MATH = Regex("""(?<![\\$])\$(?=\S)([^$\n]+?)(?<=[^\s\\])\$(?![\d$])""")

/** Shows LaTeX math as code, leaving dollar signs inside code alone. */
fun preprocessForMath(text: String): String {
    if ('$' !in text) return text
    val out = StringBuilder(text.length + 16)
    var end = 0
    for (code in CODE.findAll(text)) {
        out.append(mathToCode(text.substring(end, code.range.first)))
        out.append(code.value)
        end = code.range.last + 1
    }
    return out.append(mathToCode(text.substring(end))).toString()
}

private fun mathToCode(text: String): String {
    val withBlocks = BLOCK_MATH.replace(text) { "```math\n${it.groupValues[1].trim()}\n```" }
    return INLINE_MATH.replace(withBlocks) { "`${it.groupValues[1]}`" }
}

private val FENCE_LINE = Regex("(?m)^\\s*```.*$")
private val LINE_PREFIX = Regex("(?m)^\\s{0,3}(?:#{1,6}\\s+|>\\s?|[-*+]\\s+)")
private val RULE = Regex("(?m)^\\s*(?:[-*_]\\s*){3,}$")
private val LINK = Regex("!?\\[([^\\]]*)]\\([^)]*\\)")
private val EMPHASIS = Regex("(\\*{1,3}|_{2,3}|~~)(?=\\S)(.+?)(?<=\\S)\\1")

/** Removes markdown syntax a speech engine would read out loud. */
fun markdownToSpeech(text: String): String =
    text.replace(FENCE_LINE, "")
        .replace(RULE, "")
        .replace(LINE_PREFIX, "")
        .replace(LINK, "$1")
        .replace(EMPHASIS, "$2")
        .replace("`", "")
        .trim()

/** Splits [text] into parts of at most [maxLength], at sentence ends or spaces where possible. */
fun splitForSpeech(text: String, maxLength: Int): List<String> {
    val parts = mutableListOf<String>()
    var rest = text.trim()
    while (rest.length > maxLength) {
        val window = rest.substring(0, maxLength)
        val sentence = window.indexOfLast { it in ".!?\n。！？" }
        val space = window.lastIndexOf(' ')
        var cut = when {
            sentence >= maxLength / 2 -> sentence + 1
            space > 0 -> space
            else -> maxLength
        }
        if (cut > 1 && rest[cut - 1].isHighSurrogate()) cut--
        parts += rest.substring(0, cut).trim()
        rest = rest.substring(cut).trim()
    }
    if (rest.isNotEmpty()) parts += rest
    return parts.filter { it.isNotEmpty() }
}
