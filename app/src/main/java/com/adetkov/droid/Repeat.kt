package com.adetkov.droid

import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/**
 * How something set for later repeats, as `droid later every ...` gives it: at [time] on the phone's clock on [days], or
 * (with no [time]) every [minutes]. Each next one is worked out as the last goes off, so 9:00 stays 9:00 through a clock
 * change or in another time zone (AlarmManager's own repeats drift).
 */
data class Repeat(val days: Set<DayOfWeek>, val time: LocalTime?, val minutes: Int) {
    /** The first after [now], for one that was due [last]: any missed meanwhile (the phone was off) are skipped. */
    fun next(last: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val after = maxOf(last, now)
        if (time == null) {
            val step = minutes * 60_000L
            return last + ((after - last) / step + 1) * step
        }
        return generateSequence(Instant.ofEpochMilli(after).atZone(zone).toLocalDate()) { it.plusDays(1) }
            .filter { it.dayOfWeek in days }.map { it.atTime(time).atZone(zone).toInstant().toEpochMilli() }.first { it > after }
    }

    /** For the agent, the same in any language: "every day at 09:00", "every Mon, Thu at 18:00", "every 90 minutes". */
    fun forAgent(): String = "every " + when {
        time == null -> "$minutes minutes"
        else -> (if (days.size == 7) "day" else if (days == WEEKDAYS) "weekday"
            else days.joinToString { it.getDisplayName(TextStyle.SHORT, Locale.US) }) + " at $time"
    }

    companion object {
        val WEEKDAYS: Set<DayOfWeek> = (DayOfWeek.entries - DayOfWeek.SATURDAY - DayOfWeek.SUNDAY).toSet()

        /** Minutes apart at the least, as `droid` says: Android holds a sleeping phone's alarms back, and each is a turn. */
        const val SHORTEST = 15

        /**
         * What the `droid` command wrote ({"days": [1, 4], "time": "18:00"} or {"minutes": 120}); null for none, or one
         * that makes no sense. One more often than [SHORTEST] (not by `droid`, which refuses it) comes every [SHORTEST].
         */
        fun of(o: JSONObject?): Repeat? {
            if (o == null) return null
            val time = o.optString("time").takeIf { it.isNotEmpty() }?.let { runCatching { LocalTime.parse(it) }.getOrNull() ?: return null }
            val days = o.optJSONArray("days")?.let { a -> (0 until a.length()).map { a.optInt(it) } }.orEmpty().filter { it in 1..7 }
            val minutes = o.optInt("minutes")
            if (if (time != null) days.isEmpty() else minutes < 1) return null
            return Repeat(days.sorted().map { DayOfWeek.of(it) }.toSet(), time, if (time != null) 0 else maxOf(minutes, SHORTEST))
        }
    }
}
