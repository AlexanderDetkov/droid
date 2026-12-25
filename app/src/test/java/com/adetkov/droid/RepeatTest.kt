package com.adetkov.droid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class RepeatTest {
    private val la = ZoneId.of("America/Los_Angeles")
    private val ny = ZoneId.of("America/New_York")
    private val day = """{"days":[1,2,3,4,5,6,7],"time":"09:00"}"""

    private fun at(s: String, zone: ZoneId = la) = LocalDateTime.parse(s).atZone(zone).toInstant().toEpochMilli()
    private fun rule(s: String) = Repeat.of(JSONObject(s))!!

    /** The next after one due [last] that went off [now]. */
    private fun next(rule: String, last: String, now: String = last) = rule(rule).next(at(last), at(now), la)

    @Test fun aDailyOneComesAtTheSameTimeTheNextDay() {
        assertEquals(at("2026-12-25T09:00"), next(day, "2026-12-24T09:00"))
        assertEquals("a little late", at("2026-12-25T09:00"), next(day, "2026-12-24T09:00", "2026-12-24T09:07"))
        assertEquals("an alarm a moment early isn't followed by another", at("2026-12-25T09:00"), next(day, "2026-12-24T09:00", "2026-12-24T08:59:59"))
    }

    @Test fun theClockChangeKeepsItsTime() {
        assertEquals(at("2027-03-14T09:00"), next(day, "2027-03-13T09:00"))  // 23 hours later
        assertEquals(23 * 3_600_000L, next(day, "2027-03-13T09:00") - at("2027-03-13T09:00"))
        assertEquals(25 * 3_600_000L, next(day, "2026-10-31T09:00") - at("2026-10-31T09:00"))
        val gap = """{"days":[1,2,3,4,5,6,7],"time":"02:30"}"""  // 2:30 doesn't exist on March 14: 3:30 that day, then 2:30 again
        assertEquals(at("2027-03-14T03:30"), next(gap, "2027-03-13T02:30"))
        assertEquals(at("2027-03-15T02:30"), next(gap, "2027-03-14T03:30"))
        val twice = """{"days":[1,2,3,4,5,6,7],"time":"01:30"}"""  // 1:30 comes twice on Nov 1: once is enough
        val first = next(twice, "2026-10-31T01:30")
        assertEquals(at("2026-11-02T01:30"), rule(twice).next(first, first, la))
    }

    @Test fun onlyItsDays() {
        val weekdays = """{"days":[1,2,3,4,5],"time":"08:30"}"""
        assertEquals(at("2026-12-28T08:30"), next(weekdays, "2026-12-25T08:30"))  // Friday, then Monday
        val monThu = """{"days":[1,4],"time":"18:00"}"""
        assertEquals(at("2026-12-24T18:00"), next(monThu, "2026-12-21T18:00"))
        assertEquals(at("2026-12-28T18:00"), next(monThu, "2026-12-24T18:00"))
        assertEquals(at("2026-12-31T18:00"), next("""{"days":[4],"time":"18:00"}""", "2026-12-24T18:00"))
    }

    @Test fun whatThePhoneMissedWhileOffComesOnce() {
        assertEquals(at("2026-12-28T09:00"), next(day, "2026-12-24T09:00", "2026-12-27T13:00"))
        assertEquals(at("2026-12-24T19:00"), next("""{"minutes":120}""", "2026-12-24T09:00", "2026-12-24T18:10"))
    }

    @Test fun anIntervalKeepsItsPace() {
        assertEquals(at("2026-12-24T11:00"), next("""{"minutes":120}""", "2026-12-24T09:00", "2026-12-24T09:04"))
        assertEquals(at("2026-12-24T09:15"), next("""{"minutes":15}""", "2026-12-24T09:00"))
    }

    @Test fun aNewTimeZoneMovesItToItsTimeThere() {
        val o = JSONObject().put("id", "a").put("at", at("2026-12-25T09:00")).put("repeat", JSONObject(day)).put("zone", la.id)
        val moved = Later.inZone(o, at("2026-12-24T20:00"), ny)
        assertEquals(at("2026-12-25T09:00", ny), moved.getLong("at"))
        assertEquals(ny.id, moved.getString("zone"))
        assertEquals("the same zone: as it was", o, Later.inZone(o, at("2026-12-24T20:00"), la))
        assertEquals("due already: it goes off first", o, Later.inZone(o, at("2026-12-25T09:01"), ny))
        val interval = JSONObject().put("at", at("2026-12-24T21:00")).put("repeat", JSONObject("""{"minutes":120}""")).put("zone", la.id)
        assertEquals("an interval has no time of day", interval, Later.inZone(interval, at("2026-12-24T20:00"), ny))
    }

    @Test fun theClockPutBackBringsItBackToItsNextTime() {
        // set for Saturday 9:00, and the clock goes back to Thursday evening: Friday's comes first
        val o = JSONObject().put("id", "a").put("at", at("2026-12-26T09:00")).put("repeat", JSONObject(day)).put("zone", la.id)
        assertEquals(at("2026-12-25T09:00"), Later.inZone(o, at("2026-12-24T20:00"), la).getLong("at"))
        val interval = JSONObject().put("at", at("2026-12-25T09:00")).put("repeat", JSONObject("""{"minutes":120}""")).put("zone", la.id)
        assertEquals(at("2026-12-24T22:00"), Later.inZone(interval, at("2026-12-24T20:00"), la).getLong("at"))
        val once = JSONObject().put("at", at("2026-12-26T09:00")).put("zone", la.id)
        assertEquals("one set once keeps its time", once, Later.inZone(once, at("2026-12-24T20:00"), la))
    }

    @Test fun theSameWakeUpSetAgainIsTheSame() {
        fun w(text: String, at: String, repeat: String? = day) = JSONObject().put("conv", "c").put("text", text).put("at", at(at))
            .apply { if (repeat != null) put("repeat", JSONObject(repeat)) }
        assertEquals(true, Later.sameWake(w("x", "2026-12-25T09:00"), w("x", "2026-12-26T09:00")))
        assertEquals("other words", false, Later.sameWake(w("x", "2026-12-25T09:00"), w("y", "2026-12-25T09:00")))
        assertEquals("another rule", false, Later.sameWake(w("x", "2026-12-25T09:00"), w("x", "2026-12-25T09:00", """{"minutes":60}""")))
        assertEquals("once, at the same time", true, Later.sameWake(w("x", "2026-12-25T09:00", null), w("x", "2026-12-25T09:00", null)))
        assertEquals("once, at another time", false, Later.sameWake(w("x", "2026-12-25T09:00", null), w("x", "2026-12-25T10:00", null)))
        assertEquals("another chat", false, Later.sameWake(w("x", "2026-12-25T09:00"), w("x", "2026-12-25T09:00").put("conv", "d")))
    }

    @Test fun whatGoesOffStaysOnlyIfItRepeats() {
        val once = JSONObject().put("id", "a").put("at", at("2026-12-24T09:00")).put("text", "x")
        assertNull(Later.nextOf(once, at("2026-12-24T09:00"), la))
        val kept = Later.nextOf(JSONObject(once.toString()).put("repeat", JSONObject(day)), at("2026-12-24T09:00"), la)!!
        assertEquals(at("2026-12-25T09:00"), kept.getLong("at"))
        assertEquals("a", kept.getString("id"))
        assertEquals("x", kept.getString("text"))
    }

    @Test fun whatMakesNoSenseIsNoRepeat() {
        assertNull(Repeat.of(null))
        for (s in listOf("{}", """{"minutes":0}""", """{"days":[],"time":"09:00"}""", """{"days":[8],"time":"09:00"}""", """{"days":[1],"time":"25:00"}"""))
            assertNull(s, Repeat.of(JSONObject(s)))
    }

    @Test fun nothingRepeatsMoreOftenThanEvery15Minutes() {
        assertEquals(15, rule("""{"minutes":1}""").minutes)
        assertEquals(20, rule("""{"minutes":20}""").minutes)
    }

    @Test fun theAgentReadsItInEnglish() {
        assertEquals("every day at 09:00", rule(day).forAgent())
        assertEquals("every weekday at 08:30", rule("""{"days":[1,2,3,4,5],"time":"08:30"}""").forAgent())
        assertEquals("every Mon, Thu at 18:00", rule("""{"days":[4,1],"time":"18:00"}""").forAgent())
        assertEquals("every 90 minutes", rule("""{"minutes":90}""").forAgent())
    }
}
