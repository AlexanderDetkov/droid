package com.adetkov.droid

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.ZoneId
import java.util.UUID

/**
 * What the agent set for later: a wake-up (`droid later WHEN MESSAGE`: at that time its message goes to the chat as from
 * the agent itself, starting a turn), or a notification (`droid notify --at`). Kept in files/later.json so they outlive
 * the app's process and a restart of the phone (the app puts them back when it starts); one whose time passed while
 * the phone was off goes off at once. One that repeats ([Repeat]) stays, under the same id, set for its next time as
 * each goes off, until it's cancelled or its chat is deleted.
 */
object Later {
    private fun file(ctx: Context) = File(ctx.filesDir, "later.json")

    /**
     * Something set for later in chat [conv]: at [at] (its next time, if it has a [repeat]), the agent's own message
     * [text], or (with [note]) a notification titled [text].
     */
    data class Pending(val id: String, val conv: String, val at: Long, val text: String, val note: Boolean, val repeat: Repeat? = null) {
        /** When, for the agent: "Fri 2026-12-04 10:00", or "every day at 10:00". */
        fun forAgent() = repeat?.forAgent() ?: agentTime(at)

        /** The lines it may take on screen: a repeat ends with its time, which one line would cut ("every weekday at 8:3..."). */
        val lines get() = if (repeat != null) 2 else 1
    }

    /** What is set for later, soonest first, as the app shows it (the chat's line, home's Coming up). */
    val pending = kotlinx.coroutines.flow.MutableStateFlow<List<Pending>>(emptyList())

    private fun publish(list: List<JSONObject>) {
        pending.value = list.map { o ->
            val note = o.optString("note").takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it) }.getOrNull() ?: JSONObject() }
            Pending(o.optString("id"), o.optString("conv"), o.optLong("at"),
                note?.let { n -> n.optString("title").ifEmpty { n.optString("text") } } ?: o.optString("text"), note != null,
                Repeat.of(o.optJSONObject("repeat")))
        }.sortedBy { it.at }
    }

    /** What is set; a file that can't be read is kept aside (see [keepAside]) before the next save replaces it. */
    private fun load(ctx: Context): MutableList<JSONObject> {
        val f = file(ctx)
        if (!f.exists()) return mutableListOf()
        return try { JSONArray(f.readText()).let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.toMutableList() } }
        catch (_: Exception) { keepAside(f); mutableListOf() }
    }

    private fun save(ctx: Context, list: List<JSONObject>) {
        publish(list)
        // The alarms are set (or cancelled) all the same: only a restart of the phone goes by the file.
        try { writeWhole(file(ctx), JSONArray(list).toString()) } catch (e: IOException) { Log.w("Droid", "later: ${e.message}") }
    }

    /** Sets [w] for later. Off the main thread (see [allowExact]). */
    fun schedule(ctx: Context, w: Wake) {
        allowExact(ctx)
        synchronized(this) {
            w.note?.let { dropNote(ctx, w.conv, JSONObject(it).optString("id")) }  // a notification set again replaces the one set before
            val o = JSONObject().put("id", UUID.randomUUID().toString()).put("conv", w.conv).put("at", w.at).put("text", w.text)
            if (w.note != null) o.put("note", w.note)
            if (w.repeat != null) o.put("repeat", w.repeat).put("zone", ZoneId.systemDefault().id)
            // The same wake-up set again (an agent setting its repeat again as it wakes, say) replaces it: else each would go off.
            val same = load(ctx).filter { sameWake(it, o) }
            same.forEach { ctx.getSystemService(AlarmManager::class.java).cancel(intent(ctx, it.optString("id"))) }
            // kept only if Android takes the alarm (it won't past 500 of an app's); else the agent hears so
            if (arm(ctx, o)) save(ctx, load(ctx) - same.toSet() + o)
            else (ctx.applicationContext as DroidApp).runner.tell(w.conv, "Android refused the alarm for what you set for " +
                (Repeat.of(w.repeat)?.forAgent() ?: agentTime(w.at)) + " (\u201c${w.text.take(80)}\u201d), so it won't happen.")
        }
    }

    /** Whether [a] and [b] are the same wake-up: in the same chat, with the same words, repeating alike, or at the same time if once. */
    internal fun sameWake(a: JSONObject, b: JSONObject): Boolean {
        if (a.has("note") || b.has("note") || a.optString("conv") != b.optString("conv") || a.optString("text") != b.optString("text")) return false
        val r = Repeat.of(a.optJSONObject("repeat"))
        return r == Repeat.of(b.optJSONObject("repeat")) && (r != null || a.optLong("at") == b.optLong("at"))
    }

    /** Takes away a notification set for later in chat [conv] under [noteId] (taken away, or set again). */
    @Synchronized
    fun dropNote(ctx: Context, conv: String, noteId: String) {
        val list = load(ctx)
        val gone = list.filter { it.optString("conv") == conv && it.has("note") && JSONObject(it.optString("note")).optString("id") == noteId }
        if (gone.isEmpty()) return
        gone.forEach { ctx.getSystemService(AlarmManager::class.java).cancel(intent(ctx, it.optString("id"))) }
        save(ctx, list - gone.toSet())
    }

    /** Takes away everything set for later in chat [conv] (it was deleted). */
    @Synchronized
    fun dropChat(ctx: Context, conv: String) {
        val list = load(ctx)
        val gone = list.filter { it.optString("conv") == conv }
        if (gone.isEmpty()) return
        gone.forEach { ctx.getSystemService(AlarmManager::class.java).cancel(intent(ctx, it.optString("id"))) }
        save(ctx, list - gone.toSet())
    }

    private fun intent(ctx: Context, id: String) = PendingIntent.getBroadcast(ctx, 0,
        Intent(ctx, LaterReceiver::class.java).setData("droid://later/$id".toUri()).putExtra("id", id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /**
     * The owner cancels [id] (from the chat's Coming up): its alarm and its entry go. Returns what it was, or null if it
     * went off or was taken away meanwhile.
     */
    @Synchronized
    fun cancel(ctx: Context, id: String): Pending? {
        val list = load(ctx)
        val o = list.firstOrNull { it.optString("id") == id } ?: return null
        val was = pending.value.firstOrNull { it.id == id }
        ctx.getSystemService(AlarmManager::class.java).cancel(intent(ctx, id))
        save(ctx, list - o)
        return was
    }

    /** Chat [conv]'s agent takes back what it set for later whose id is or starts with [id] (`droid later --cancel`). */
    @Synchronized
    fun cancelFor(ctx: Context, conv: String, id: String): Pending? {
        val o = load(ctx).firstOrNull { it.optString("conv") == conv && it.optString("id").startsWith(id) } ?: return null
        return cancel(ctx, o.optString("id"))
    }

    /**
     * Sets every kept wake-up again (after the app or the phone started, or the clock or time zone changed). Off the
     * main thread (see [allowExact]).
     */
    fun restore(ctx: Context) {
        if (synchronized(this) { load(ctx).also(::publish).isEmpty() }) return
        allowExact(ctx)
        synchronized(this) {
            val was = load(ctx)
            val list = was.map { inZone(it) }
            if (list != was) save(ctx, list)
            list.forEach { arm(ctx, it) }  // (one Android won't take doesn't stop the rest)
        }
    }

    /**
     * [o] by the phone's clock and time zone now: one that repeats at a time of day moves to that time here (9:00 stays
     * 9:00 where the owner landed), and a repeat set further off than its next time (the clock was put back) comes back
     * to it. One already due stays, to go off at once.
     */
    internal fun inZone(o: JSONObject, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): JSONObject {
        val r = Repeat.of(o.optJSONObject("repeat")) ?: return o
        val at = o.optLong("at")
        val next = r.next(now, now, zone)
        if (at <= now || at <= next && (r.time == null || o.optString("zone") == zone.id)) return o
        return JSONObject(o.toString()).put("at", next).put("zone", zone.id)
    }

    /** What stays of [o] once it went off: itself at its next time if it repeats, else null. */
    internal fun nextOf(o: JSONObject, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): JSONObject? {
        val r = Repeat.of(o.optJSONObject("repeat")) ?: return null
        return JSONObject(o.toString()).put("at", r.next(o.optLong("at"), now, zone)).put("zone", zone.id)
    }

    /** [id] went off: takes it out, or sets its next time if it repeats, and returns it; null if it is gone. */
    @Synchronized
    fun take(ctx: Context, id: String): Wake? {
        val list = load(ctx)
        val o = list.firstOrNull { it.optString("id") == id } ?: return null
        val live = (ctx.applicationContext as DroidApp).store.get(o.optString("conv")) != null
        save(ctx, list - o + listOfNotNull(nextOf(o)?.takeIf { live && arm(ctx, it) }))
        return Wake(o.optString("conv"), o.optLong("at"), o.optString("text"), o.optString("note").ifEmpty { null }, o.optJSONObject("repeat"))
    }

    /** Sets [o]'s alarm; false if Android won't (too many of the app's, or exact alarms taken away meanwhile). */
    private fun arm(ctx: Context, o: JSONObject): Boolean {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = intent(ctx, o.optString("id"))
        val at = o.optLong("at").coerceAtLeast(System.currentTimeMillis() + 1000)
        // Exact when Droid may set exact alarms (see allowExact); otherwise Android may delay it a little.
        return try {
            if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            true
        } catch (e: RuntimeException) { android.util.Log.w("Droid", "later: ${e.message}"); false }
    }

    @Volatile private var hasExact = false

    /**
     * Grants Droid exact alarms through `appops` (as root or the shell user) when a wake-up needs them, until it has
     * them: a try that failed (Droid's helper not up yet, at boot) is made again with the next wake-up. Outside the lock
     * and off the main thread: without root it may start Droid's helper, which takes a while, and a wake-up going off
     * meanwhile (on the main thread) must not wait for that.
     */
    private fun allowExact(ctx: Context) {
        if (hasExact) return
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (!am.canScheduleExactAlarms()) {
            try { (ctx.applicationContext as DroidApp).host.exec("appops set ${ctx.packageName} SCHEDULE_EXACT_ALARM allow").run { outputStream.close(); waitFor() } }
            catch (e: Exception) { Log.w("Droid", "exact alarms: ${e.message}") }
        }
        hasExact = am.canScheduleExactAlarms()
    }
}

/** Something the agent set went off: its notification is posted, or its message goes to its chat (not a deleted one). */
class LaterReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val w = Later.take(ctx, intent.getStringExtra("id") ?: return) ?: return
        val app = ctx.applicationContext as DroidApp
        if (app.store.get(w.conv) == null) return
        if (w.note != null) {
            val o = JSONObject(w.note)
            // the last one, if it's still there, goes first: updated in its place, this one would make no sound
            if (w.repeat != null) Notify.cancel(ctx, w.conv, o.optString("id"))
            Notify.post(ctx, w.conv, o)
        } else {
            startTask(ctx, w.conv, w.text, wake = true)
            app.store.saveNow()  // it's out of later.json already: the chat must have it on disk at once
        }
    }
}
