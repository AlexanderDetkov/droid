package com.adetkov.droid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.Locale

class ComingUpTest {
    init { English.use() }

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) =
        Calendar.getInstance().apply { clear(); set(y, mo - 1, d, h, mi) }.timeInMillis

    @Test fun whenReadsAsAPersonSaysIt() {
        val was = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val now = at(2026, 11, 29, 13, 5)  // a Sunday
            assertEquals("today 5:30 PM", whenText(at(2026, 11, 29, 17, 30), false, now))
            assertEquals("tomorrow 9:00 AM", whenText(at(2026, 11, 30, 9, 0), false, now))
            assertEquals("Fri 10:00 AM", whenText(at(2026, 12, 4, 10, 0), false, now))
            assertEquals("Dec 20, 10:00 AM", whenText(at(2026, 12, 20, 10, 0), false, now))
            assertEquals("Jan 2, 2027, 8:15 AM", whenText(at(2027, 1, 2, 8, 15), false, now))
            assertEquals("tomorrow 0:30", whenText(at(2026, 11, 30, 0, 30), true, now))
            assertEquals("tomorrow 12:30 AM", whenText(at(2026, 11, 30, 0, 30), false, at(2026, 11, 29, 23, 50)))
            assertEquals("I'll check back Mon 9:00 AM", comingText(Later.Pending("i", "c", at(2026, 11, 30, 9, 0), "x", note = false), false, at(2026, 11, 28, 9, 0)))
            assertEquals("A reminder today 5:30 PM", comingText(Later.Pending("i", "c", at(2026, 11, 29, 17, 30), "x", note = true), false, now))
        } finally { Locale.setDefault(was) }
    }

    @Test fun aRepeatSaysHowItRepeats() {
        val was = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            fun text(repeat: String, note: Boolean = false, is24: Boolean = false) =
                comingText(Later.Pending("i", "c", at(2026, 11, 30, 9, 0), "x", note, Repeat.of(JSONObject(repeat))), is24, at(2026, 11, 30, 8, 0)).replace('\u00a0', ' ')
            assertEquals("I'll check back every day at 9:00 AM", text("""{"days":[1,2,3,4,5,6,7],"time":"09:00"}"""))
            assertEquals("A reminder every day at 21:30", text("""{"days":[1,2,3,4,5,6,7],"time":"21:30"}""", note = true, is24 = true))
            assertEquals("I'll check back every weekday at 8:30 AM", text("""{"days":[1,2,3,4,5],"time":"08:30"}"""))
            assertEquals("I'll check back every Mon, Thu at 6:00 PM", text("""{"days":[1,4],"time":"18:00"}"""))
            assertEquals("I'll check back every hour · today 9:00 AM", text("""{"minutes":60}"""))
            assertEquals("I'll check back every 2 hours · today 9:00 AM", text("""{"minutes":120}"""))
            assertEquals("I'll check back every 90 minutes · today 9:00 AM", text("""{"minutes":90}"""))
        } finally { Locale.setDefault(was) }
    }
}
