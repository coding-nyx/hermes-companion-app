package app.hermes.companion.domain

/**
 * Text processing utilities for real-time speech synthesis and conversational voice streaming.
 */
object VoiceTextFilter {
    private val codeFence = Regex("```[\\s\\S]*?```")
    private val inlineCode = Regex("`[^`]*`")
    private val markdownLink = Regex("\\[([^\\]]+)\\]\\([^)]+\\)")
    private val bareUrl = Regex("https?://\\S+")
    private val listMarker = Regex("(?m)^[ \\t]*(?:[-*\\u2022]|\\d{1,3}[.)])[ \\t]+")
    private val emphasis = Regex("[*#~]+")
    private val wordEdgeUnderscore = Regex("(?<![A-Za-z0-9])_+|_+(?![A-Za-z0-9])")
    private val innerUnderscore = Regex("(?<=[A-Za-z0-9])_+(?=[A-Za-z0-9])")
    private val spacedDash = Regex("\\s*(?:\\u2014|\\u2013|\\s-\\s|--)\\s*")
    private val numberRange = Regex("(?<=\\d)\\s*\\u2013\\s*(?=\\d)")
    private val parenthetical = Regex("\\s*\\(([^()]*)\\)")
    private val strayBrackets = Regex("[\\[\\]{}<>]")
    private val emoji = Regex("[\\u2300-\\u23FF\\u2600-\\u27BF\\u2B00-\\u2BFF\\uFE0F\\u200D]|[\\x{1F000}-\\x{1FAFF}]")
    private val doubledPunctuation = Regex("\\s*,(?:\\s*,)+")
    private val commaBeforeStop = Regex("\\s*,\\s*(?=[.!?:;])")
    private val commaAtLineStart = Regex("(?m)^\\s*,\\s*")
    private val spacesBeforePunctuation = Regex("[ \\t]+(?=[,.!?:;])")
    private val blankRuns = Regex("[ \\t]*\\n[ \\t\\n]*")

    /**
     * Turn model text into something a speaker would say: no markdown, code, links or symbols read out, and the
     * dashes and brackets that text engines pause on inconsistently become plain commas. Idempotent, so it is safe
     * to run again on each clause. Underscores inside identifiers become spaces rather than being deleted.
     */
    fun cleanForSpeech(raw: String): String {
        var text = raw
            .replace(codeFence, " code snippet. ")
            .replace(inlineCode, " ")
            .replace(markdownLink, "$1")
            .replace(bareUrl, "link")
            .replace(listMarker, "")
            .replace(emoji, "")
            .replace(emphasis, "")
            .replace(wordEdgeUnderscore, "")
            .replace(innerUnderscore, " ")
            .replace(numberRange, " to ")
            .replace(spacedDash, ", ")
            .replace(parenthetical) { ", ${it.groupValues[1].trim()}," }
            .replace("->", " to ")
            .replace("\u2192", " to ")
            .replace(strayBrackets, "")
            .replace("&", " and ")
            .replace(Regex("(?<=\\d)%"), " percent")
        text = text
            .replace(doubledPunctuation, ",")
            .replace(commaBeforeStop, "")
            .replace(commaAtLineStart, "")
            .replace(spacesBeforePunctuation, "")
            .replace(blankRuns, "\n")
            .replace(Regex("[ \\t]{2,}"), " ")
        return text.trim().trimEnd(',').trim()
    }

    /**
     * Splits streaming text into completed clauses and remaining pending buffer.
     * Cuts on natural boundaries: '?', '!', '\n', ':', and '.' followed by whitespace.
     */
    fun extractNextClause(buffer: String): Pair<String, String>? {
        if (buffer.isBlank()) return null

        var cutIdx = -1
        for (i in buffer.indices) {
            val ch = buffer[i]
            if (ch == '?' || ch == '!' || ch == '\n' || ch == ':') {
                cutIdx = i + 1
                break
            } else if (ch == '.' && (i + 1 < buffer.length && buffer[i + 1].isWhitespace())) {
                cutIdx = i + 1
                break
            }
        }

        if (cutIdx > 0) {
            val clause = buffer.substring(0, cutIdx).trim()
            val remaining = buffer.substring(cutIdx)
            return Pair(clause, remaining)
        }

        return null
    }
}
