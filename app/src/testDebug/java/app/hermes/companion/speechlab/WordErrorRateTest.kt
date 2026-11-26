package app.hermes.companion.speechlab

import org.junit.Assert.assertEquals
import org.junit.Test

class WordErrorRateTest {
    private fun norm(text: String) = WordErrorRate.normalise(text).joinToString(" ")

    @Test fun caseAndPunctuationDoNotCount() {
        assertEquals("no stop", norm("No, stop."))
        assertEquals(0, WordErrorRate.score("Hey knight, what's up?", "hey Knight what's up").errors)
        assertEquals("dont send that yet", norm("Don’t send that yet!"))
    }

    @Test fun spokenNumbersMatchDigits() {
        assertEquals(norm("Set a timer for 25 minutes."), norm("Set a timer for twenty five minutes"))
        assertEquals(norm("Transfer 2,500 rupees to Priya."), norm("transfer two thousand five hundred rupees to priya"))
        assertEquals(norm("Book a table for 6 people on the 14th of December."), norm("book a table for six people on the fourteenth of december"))
        assertEquals("3 minutes and 42 seconds", norm("three minutes and forty-two seconds"))
    }

    @Test fun timesAndAbbreviationsMatch() {
        assertEquals(norm("Remind me at 5:30 pm to call the bank."), norm("remind me at five thirty p.m. to call the bank"))
        assertEquals(norm("every Sunday at 2 am"), norm("every sunday at two a.m."))
    }

    @Test fun digitByDigitCodesJoin() {
        assertEquals(norm("My OTP is 4 8 1 9 2 7."), norm("My O.T.P. is four eight one nine two seven"))
        assertEquals(norm("My OTP is 4 8 1 9 2 7."), norm("my otp is 481927"))
    }

    @Test fun hyphensSplitAndLoneLettersStay() {
        assertEquals("is hub 11 still online", norm("Is hub-11 still online?"))
        assertEquals("set a timer", norm("Set a timer"))
        assertEquals("i will review it", norm("I will review it"))
    }

    @Test fun ohIsZeroOnlyAfterADigit() {
        assertEquals("oh okay", norm("Oh, okay"))
    }

    @Test fun editDistanceCountsSubstitutionsInsertionsAndDeletions() {
        assertEquals(WordErrorRate.Score(1, 4), WordErrorRate.score("open the release branch", "open the realise branch"))
        assertEquals(WordErrorRate.Score(1, 2), WordErrorRate.score("no stop", "no"))
        assertEquals(WordErrorRate.Score(2, 1), WordErrorRate.score("yes", "yes yes yes"))
        assertEquals(0.25, WordErrorRate.score("open the release branch", "open the realise branch").rate, 1e-9)
    }

    @Test fun emptyReferenceAndHypothesis() {
        assertEquals(0.0, WordErrorRate.score("", "").rate, 0.0)
        assertEquals(1.0, WordErrorRate.score("", "noise").rate, 0.0)
        assertEquals(WordErrorRate.Score(3, 3), WordErrorRate.score("continue right now", ""))
    }
}
