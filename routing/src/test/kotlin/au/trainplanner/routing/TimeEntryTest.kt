package au.trainplanner.routing

import kotlin.test.Test
import kotlin.test.assertEquals

class TimeEntryTest {
    /** Types [keys] one at a time into an empty box, tidying after each, like the app does. */
    private fun typeIn(keys: String) = keys.fold("") { prev, k -> timeEntry(prev, prev + k) }

    @Test
    fun `the time box takes digits and adds the colon`() {
        assertEquals("0", typeIn("0"))
        assertEquals("08:", typeIn("08"))
        assertEquals("08:30", typeIn("0830"))
        assertEquals("08:30", typeIn("08305"), "a fifth digit is ignored")
        assertEquals("17:45", typeIn("1a7:4b5"), "letters and the user's own colon are dropped")
        assertEquals("09:", typeIn("9"), "9 can only mean 09")
        assertEquals("21:5", typeIn("2415"), "24 isn't an hour, so the 4 is ignored")
        assertEquals("12:5", typeIn("1275"), "minutes can't start with 7")
        assertEquals("08:30", timeEntry("", "8:30"), "pasted time")
    }

    @Test
    fun `deleting doesn't put the colon back`() {
        assertEquals("08", timeEntry("08:", "08"))
        assertEquals("0", timeEntry("08", "0"))
        assertEquals("08:3", timeEntry("08:30", "08:3"))
        assertEquals("08:", timeEntry("08:3", "08:"))
    }

    @Test
    fun `only a finished time counts`() {
        assertEquals(8 * 3600 + 30 * 60, enteredTime("08:30"))
        assertEquals(null, enteredTime("08:3"))
        assertEquals(null, enteredTime("08:"))
        assertEquals(null, enteredTime("8:30"))
        assertEquals(null, enteredTime("24:00"))
        assertEquals(86_340, enteredTime("23:59"))
    }
}
