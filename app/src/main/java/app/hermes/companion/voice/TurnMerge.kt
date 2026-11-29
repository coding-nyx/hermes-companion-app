package app.hermes.companion.voice

/**
 * Spoken thoughts often arrive in pieces ("Um, I was going to ask about..." then, a second later, the question).
 * A transcript that reads as unfinished is held briefly so the continuation joins it into one turn instead of
 * Hermes answering a fragment.
 */
internal object TurnMerge {
    /** The longest a fragment waits for its continuation. */
    const val HOLD_MS = 1_500L

    private val hesitations = setOf("um", "umm", "uh", "uhh", "er", "erm", "hmm", "hm", "mm")
    /** Words a finished sentence almost never ends on. Prepositions are left out: "go on" and "log in" are complete. */
    private val continuers = setOf(
        "and", "but", "or", "because", "if", "to", "the", "a", "an", "of", "with", "which",
        "about", "my", "your", "i", "i'm", "i'd", "i'll", "also", "plus", "into", "than",
    )

    /** Words that end plenty of complete sentences ("Do it then.", "Like that."): a hint only in a longer, unpunctuated run. */
    private val weakContinuers = setOf("so", "then", "that", "like", "well", "from")

    /** Acknowledgement sounds, not the start of a thought. */
    private val backchannel = Regex("(m+h?m+|mm+[ -]?hm+|uh[ -]?huh|uh[ -]?uh|huh|hmm+)")

    /** Words that make a short utterance a command or an answer: it goes out at once, whatever it ends on. */
    private val commandWords = setOf("stop", "yes", "no", "cancel", "pause", "yeah", "nope", "okay", "ok", "sure")

    enum class Control { STOP_SPEAKING, CANCEL_TASK }

    /** A spoken control phrase on its own, matched on the single utterance and never on a merged sentence. */
    fun control(utterance: String): Control? = when (utterance.lowercase().trim().trimEnd('.', '!', '?')) {
        "stop talking", "stop speaking" -> Control.STOP_SPEAKING
        "cancel that task", "cancel the task", "cancel current task", "cancel this task" -> Control.CANCEL_TASK
        else -> null
    }

    /** True when the transcript looks cut off rather than finished. */
    fun looksIncomplete(transcript: String): Boolean {
        val text = transcript.trim()
        if (text.isEmpty() || text.endsWith("?") || text.endsWith("!")) return false
        if (text.endsWith(",") || text.endsWith("-") || text.endsWith("–") || text.endsWith("—") ||
            text.endsWith("…") || text.endsWith("...")) return true
        val words = text.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        if (words.size <= 3 && words.any { it in commandWords }) return false
        if (backchannel.matches(text.lowercase().trim().trimEnd('.', '!', ',', ' '))) return false
        if (words.last() in hesitations) return true
        // A closing full stop is the recogniser's own sign the thought ended, so what comes before it decides nothing.
        if (text.endsWith(".")) return false
        if (words.last() in continuers) return true
        if (words.size > 3 && words.last() in weakContinuers) return true
        // A speaker still hesitating ("um I was going to ask about tomorrow") has not got to the point.
        return words.any { it in hesitations }
    }

    /** Joins a held fragment and what came next into one sentence-like turn. */
    fun merge(held: String, next: String): String {
        val head = held.trim().trimEnd(',', '-', '–', '—', '…', '.').trim()
        val tail = next.trim()
        return if (head.isEmpty()) tail else if (tail.isEmpty()) head else "$head, $tail"
    }
}
