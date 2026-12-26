package dev.mirutime.tester

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RatingValidationTest {

    private fun assertValid(raw: String, expectedScore: Float, expectedDisplay: String? = null) {
        val check = checkRating(raw)
        assertIs<RatingCheck.Ok>(check, "expected valid rating for '$raw', got $check")
        assertTrue(abs(check.score - expectedScore) < 0.001f, "'$raw': score ${check.score} != $expectedScore")
        if (expectedDisplay != null) assertEquals(expectedDisplay, check.display, "'$raw' display")
    }

    private fun assertInvalid(raw: String, messagePart: String? = null) {
        val check = checkRating(raw)
        assertIs<RatingCheck.Invalid>(check, "expected invalid rating for '$raw', got $check")
        assertTrue(check.errors.isNotEmpty(), "'$raw': no error message")
        if (messagePart != null) {
            assertTrue(
                check.errors.any { it.contains(messagePart, ignoreCase = true) },
                "'$raw': errors ${check.errors} do not contain '$messagePart'",
            )
        }
    }

    @Test
    fun validRatings() {
        assertValid("4.5", 4.5f, "4.5")
        assertValid("4,6", 4.6f, "4.6")
        assertValid("Rating: 8.7/10", 8.7f / 10f * 5f)
        assertValid("rating: 9,5/10", 9.5f / 10f * 5f)
        assertValid("Rating:\u00A08.7/10", 8.7f / 10f * 5f)
        assertValid("8,7\u00A0/10", 8.7f / 10f * 5f)
    }

    @Test
    fun rankIsRejected() {
        // Rank guard must produce the badge hint, not a generic parse error.
        assertInvalid("Rank: 3", "topRightBadge")
        assertInvalid("Rating: 9.5/10 (RANK 3)", "topRightBadge")
    }

    @Test
    fun invalidRatings() {
        assertInvalid("7", "Rating:")
        assertInvalid("8.7/10/2")
        assertInvalid("9/0", "scale")
        assertInvalid("12/10", "exceeds scale")
        assertInvalid("", "empty")
        assertInvalid("abc")
        assertInvalid("-2", "non-negative")
        assertInvalid("NaN")
    }

    @Test
    fun badgeDetailMarksOverlongText() {
        val atLimit = "x".repeat(40)
        assertEquals(atLimit, badgeDetail(atLimit))

        val over = "y".repeat(41)
        assertEquals("$over (41 chars — app truncates to 40)", badgeDetail(over))
    }
}
