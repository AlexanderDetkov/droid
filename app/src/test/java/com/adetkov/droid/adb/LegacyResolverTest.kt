package com.adetkov.droid.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Android 11-13 resolveService queue: one resolve in flight for the whole process, deduped, retried, watched. */
class LegacyResolverTest {
    private class Start(val item: String, val resolve: (String) -> Unit, val fail: (Int) -> Unit)
    private class Task(val at: Long, val seq: Int, val run: () -> Unit)

    private var now = 0L
    private var seq = 0
    private val tasks = ArrayList<Task>()
    private val log = ArrayList<String>()
    private val starts = ArrayList<Start>()

    /** Items starting with "refuse" fail to start (as NsdManager's IllegalArgumentException does). */
    private val resolver = LegacyResolver<String, String>(
        start = { item, onResolved, onFailed ->
            starts += Start(item, onResolved, onFailed)
            !item.startsWith("refuse")
        },
        schedule = { delayMs, task -> tasks += Task(now + delayMs, seq++, task) },
        log = { log += it },
    )

    /** Runs the earliest scheduled task in virtual time; returns how long it waited. */
    private fun runNext(): Long {
        val t = tasks.minWithOrNull(compareBy<Task> { it.at }.thenBy { it.seq }) ?: error("nothing scheduled")
        tasks.remove(t)
        val waited = t.at - now
        now = t.at
        t.run()
        return waited
    }

    private fun items() = starts.map { it.item }

    @Test fun oneResolveAtATimeAndDuplicatesShareIt() {
        val a = ArrayList<String>()
        val b = ArrayList<String>()
        resolver.request("owner1", "CONNECT|phone", "phone") { a += it }
        resolver.request("owner2", "CONNECT|phone", "phone") { b += it }  // same service, another owner: shared
        resolver.request("owner1", "CONNECT|other", "other") { }
        assertTrue("nothing starts synchronously in the callback", starts.isEmpty())
        assertEquals(0L, runNext())
        assertEquals(listOf("phone"), items())
        starts[0].resolve("phone@host")
        assertEquals(listOf("phone@host"), a)
        assertEquals(listOf("phone@host"), b)
        assertEquals(LegacyResolver.ADVANCE_MS, runNext())
        assertEquals(listOf("phone", "other"), items())
    }

    @Test fun aWaiterThatThrowsDoesNotStallTheQueue() {
        val got = ArrayList<String>()
        resolver.request("bad", "CONNECT|x", "x") { throw IllegalStateException("boom") }
        resolver.request("good", "CONNECT|y", "y") { got += it }
        runNext()
        starts[0].resolve("x@host")
        assertTrue(log.any { "threw" in it })
        assertEquals(LegacyResolver.ADVANCE_MS, runNext())
        assertEquals(listOf("x", "y"), items())
        starts[1].resolve("y@host")
        assertEquals(listOf("y@host"), got)
    }

    @Test fun failedResolvesAreRetriedThreeTimesThenGivenUp() {
        val got = ArrayList<String>()
        resolver.request("owner", "CONNECT|phone", "phone") { got += it }
        runNext()  // try 1
        assertEquals(listOf("phone"), items())
        for ((i, delay) in listOf(300L, 600L, 900L).withIndex()) {
            starts.last().fail(3)
            assertEquals("retry ${i + 1} delay", delay, runNext())
            assertEquals(i + 2, starts.size)  // a fresh attempt
        }
        starts.last().fail(3)  // 4th failure: retries used up
        assertTrue("given up", log.any { "giving up after 3 retries" in it })
        assertTrue("no further attempt scheduled", tasks.none { t -> t.at <= now + LegacyResolver.RETRY_MS })
        assertTrue(got.isEmpty())
    }

    @Test fun aRefusedStartCountsAsAFailureAndIsRetried() {
        resolver.request("owner", "CONNECT|refuse-me", "refuse-me") { }
        runNext()  // pump: start refused synchronously
        assertEquals(listOf("refuse-me"), items())
        assertEquals(LegacyResolver.RETRY_MS, runNext())  // pump for retry 1
        assertEquals(listOf("refuse-me", "refuse-me"), items())
        assertTrue(log.any { "was refused" in it })
    }

    @Test fun aWatchdogFreesTheSlotForTheNextRequest() {
        val got = ArrayList<String>()
        resolver.request("owner", "CONNECT|a", "a") { got += it }
        resolver.request("owner", "CONNECT|b", "b") { got += it }
        runNext()  // starts a; its watchdog is set for WATCHDOG_MS
        assertEquals(listOf("a"), items())
        assertTrue("watchdog scheduled", tasks.any { it.at == LegacyResolver.WATCHDOG_MS })
        assertEquals(LegacyResolver.WATCHDOG_MS, runNext())  // a never answers: abandoned, retried later; b was waiting
        assertEquals(LegacyResolver.RETRY_MS, runNext())  // pump: b next (a is at the back)
        assertEquals(listOf("a", "b"), items())
        starts[1].resolve("b@host")
        assertEquals(listOf("b@host"), got)
        assertEquals(LegacyResolver.ADVANCE_MS, runNext())  // a's retry
        assertEquals(listOf("a", "b", "a"), items())
    }

    @Test fun aLateCallbackIsIgnored() {
        val got = ArrayList<String>()
        resolver.request("owner", "CONNECT|a", "a") { got += it }
        runNext()  // a, try 1
        assertEquals(LegacyResolver.WATCHDOG_MS, runNext())  // watchdog abandons it
        // the abandoned callback finally arrives
        starts[0].resolve("a@late")
        assertTrue(got.isEmpty())
        assertTrue(log.any { "late resolve ignored" in it })
        // and the retry scheduled after the watchdog still runs
        assertEquals(LegacyResolver.RETRY_MS, runNext())
        assertEquals(listOf("a", "a"), items())
    }

    @Test fun cancelRemovesOnlyThatOwnersPlace() {
        val gotA = ArrayList<String>()
        val gotB = ArrayList<String>()
        resolver.request("a", "CONNECT|x", "x") { gotA += it }
        resolver.request("b", "CONNECT|x", "x") { gotB += it }
        resolver.request("b", "CONNECT|y", "y") { gotB += it }
        resolver.cancel("a")
        runNext()  // x starts (b still waits for it)
        assertEquals(listOf("x"), items())
        starts[0].resolve("x@host")
        assertTrue("a got nothing after cancel", gotA.isEmpty())
        assertEquals(listOf("x@host"), gotB)
        assertEquals(LegacyResolver.ADVANCE_MS, runNext())
        assertEquals(listOf("x", "y"), items())
    }

    @Test fun cancellingTheOnlyOwnerKeepsTheSlotUntilItAnswers() {
        resolver.request("a", "CONNECT|x", "x") { }
        resolver.request("b", "CONNECT|y", "y") { }
        runNext()  // x starts
        assertEquals(listOf("x"), items())
        resolver.cancel("a")
        // NsdManager is still resolving x: the slot stays taken until its watchdog (or callback), so y is not refused.
        assertEquals(LegacyResolver.WATCHDOG_MS, runNext())
        assertEquals(listOf("x"), items())
        assertEquals(LegacyResolver.ADVANCE_MS, runNext())
        assertEquals(listOf("x", "y"), items())
        // a late result for x is ignored and does not disturb y
        starts[0].resolve("x@late")
        assertTrue(log.any { "late resolve ignored" in it })
    }

    @Test fun cancellingTheOnlyOwnerStillReleasesOnTheCallback() {
        resolver.request("a", "CONNECT|x", "x") { }
        resolver.request("b", "CONNECT|y", "y") { }
        runNext()  // x starts
        resolver.cancel("a")
        starts[0].resolve("x@cancelled")  // nobody is waiting for it, but the slot is now free
        assertEquals(LegacyResolver.ADVANCE_MS, runNext())
        assertEquals(listOf("x", "y"), items())
    }

    @Test fun anOwnerCancelledDuringDeliveryGetsNoCallback() {
        val gotA = ArrayList<String>()
        val gotB = ArrayList<String>()
        resolver.request("a", "CONNECT|x", "x") { gotA += it; resolver.cancel("b") }
        resolver.request("b", "CONNECT|x", "x") { gotB += it }
        runNext()
        starts[0].resolve("x@host")
        assertEquals(listOf("x@host"), gotA)
        assertTrue("b was cancelled during a's delivery", gotB.isEmpty())
    }

    @Test fun aRequestFromAnInactiveOwnerIsIgnored() {
        resolver.request("stopped", "CONNECT|x", "x", { false }) { }
        assertTrue("nothing queued", tasks.isEmpty())
        assertTrue("nothing started", starts.isEmpty())
    }
}
