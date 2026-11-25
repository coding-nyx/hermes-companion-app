package app.hermes.companion.domain

/** One-line plain text for conversation rows: markdown markers and code fences never show as symbols. */
object MessagePreview {
    private val fence = Regex("```[^\\n]*\\n?")
    private val image = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val link = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    /** Line-start headings, and ones a server already flattened into a single line. */
    private val heading = Regex("(?m)(^|\\s)#{1,6}\\s+")
    private val quote = Regex("(?m)^\\s{0,3}>\\s?")
    private val bullet = Regex("(?m)^\\s*(?:[-*+]|\\d+[.)])\\s+")
    private val emphasis = Regex("(\\*\\*|__|~~|\\*|_)(?=\\S)(.+?)(?<=\\S)\\1")
    private val think = Regex("<think>[\\s\\S]*?(?:</think>|$)")

    fun plain(raw: String, limit: Int = 160): String {
        var text = think.replace(raw, " ")
        text = fence.replace(text, " ")
        text = image.replace(text) { it.groupValues[1] }
        text = link.replace(text) { it.groupValues[1] }
        text = heading.replace(text) { it.groupValues[1] }
        text = quote.replace(text, "")
        text = bullet.replace(text, "")
        text = emphasis.replace(text) { it.groupValues[2] }
        text = text.replace("`", "").replace(Regex("\\s+"), " ").trim()
        return if (text.length <= limit) text else text.take(limit - 1).trimEnd() + "…"
    }
}
