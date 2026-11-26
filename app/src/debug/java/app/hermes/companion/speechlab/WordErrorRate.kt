package app.hermes.companion.speechlab

import java.util.Locale

/**
 * Normalised word error rate, so "5:30 pm" and "five thirty p.m." score the same.
 * Lowercases, maps number words to digits, splits times, hyphens and thousands separators,
 * and drops punctuation. Deliberately simple and deterministic; it only has to be fair
 * between engines scored on the same references.
 */
internal object WordErrorRate {
    data class Score(val errors: Int, val referenceWords: Int) {
        val rate: Double get() = if (referenceWords == 0) (if (errors == 0) 0.0 else 1.0) else errors.toDouble() / referenceWords
        operator fun plus(other: Score) = Score(errors + other.errors, referenceWords + other.referenceWords)
    }

    fun score(reference: String, hypothesis: String): Score {
        val ref = normalise(reference)
        val hyp = normalise(hypothesis)
        return Score(editDistance(ref, hyp), ref.size)
    }

    fun normalise(text: String): List<String> {
        val spaced = text.lowercase(Locale.ROOT)
            .replace('’', '\'')
            .replace(Regex("(?<=\\d),(?=\\d{3})"), "")   // 2,500 → 2500
            .replace(Regex("(?<=\\d):(?=\\d)"), " ")      // 5:30 → 5 30
            .replace("%", " percent ")
            .replace(Regex("[-–—/]"), " ")
            .replace("'", "")                               // don't → dont, both sides alike
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")       // p.m. → p m, then rejoined below
        val words = spaced.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return joinRuns(numbersToDigits(words))
    }

    /**
     * Rejoins what stripping split apart: letter runs ("p m" → "pm", "o t p" → "otp") and
     * digit-by-digit codes ("4 8 1 9" → "4819"). A lone "a" or "i" stays a word.
     */
    private fun joinRuns(words: List<String>): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < words.size) {
            val kind = runKind(words[i])
            var end = i
            while (kind != null && end + 1 < words.size && runKind(words[end + 1]) == kind) end++
            out += if (end > i) words.subList(i, end + 1).joinToString("") else words[i]
            i = end + 1
        }
        return out
    }

    private fun runKind(word: String): Char? = when {
        word.length != 1 -> null
        word[0].isDigit() -> 'd'
        word[0].isLetter() -> 'l'
        else -> null
    }

    private val units = mapOf("zero" to 0, "oh" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
        "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17,
        "eighteen" to 18, "nineteen" to 19)
    private val tens = mapOf("twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60,
        "seventy" to 70, "eighty" to 80, "ninety" to 90)
    private val ordinals = mapOf("first" to "1st", "second" to "2nd", "third" to "3rd", "fourth" to "4th",
        "fifth" to "5th", "sixth" to "6th", "seventh" to "7th", "eighth" to "8th", "ninth" to "9th",
        "tenth" to "10th", "eleventh" to "11th", "twelfth" to "12th", "thirteenth" to "13th",
        "fourteenth" to "14th", "fifteenth" to "15th", "twentieth" to "20th", "thirtieth" to "30th")

    /**
     * Number words to digits: "twenty five" → 25, "two thousand five hundred" → 2500, "four" → 4.
     * "oh" only counts as zero between digits ("five oh two"), never as the interjection.
     */
    private fun numbersToDigits(words: List<String>): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < words.size) {
            val word = words[i]
            val ordinal = ordinals[word]
            if (ordinal != null) { out += ordinal; i++; continue }
            val start = number(words, i)
            if (start == null || (word == "oh" && out.lastOrNull()?.all(Char::isDigit) != true)) { out += word; i++; continue }
            out += start.first.toString(); i = start.second
        }
        return out
    }

    /** Parses one cardinal starting at [from]; returns the value and the index after it. */
    private fun number(words: List<String>, from: Int): Pair<Long, Int>? {
        var i = from
        var total = 0L
        var current = 0L
        var matched = false
        while (i < words.size) {
            val word = words[i]
            when {
                word in units -> { if (matched && current % 10 != 0L && current < 100) break; current += units.getValue(word) }
                word in tens -> { if (matched && current % 100 != 0L) break; current += tens.getValue(word) }
                word == "hundred" && matched -> current *= 100
                (word == "thousand" || word == "lakh" || word == "million") && matched -> {
                    total += current * when (word) { "thousand" -> 1_000L; "lakh" -> 100_000L; else -> 1_000_000L }; current = 0
                }
                word == "and" && matched && i + 1 < words.size && (words[i + 1] in units || words[i + 1] in tens) -> Unit
                else -> break
            }
            matched = true
            i++
        }
        return if (matched) (total + current) to i else null
    }

    private fun editDistance(a: List<String>, b: List<String>): Int {
        var previous = IntArray(b.size + 1) { it }
        for (i in 1..a.size) {
            val row = IntArray(b.size + 1).also { it[0] = i }
            for (j in 1..b.size) {
                row[j] = minOf(previous[j] + 1, row[j - 1] + 1, previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            previous = row
        }
        return previous[b.size]
    }
}
