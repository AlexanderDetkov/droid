package com.adetkov.droid.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.ArrayDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Scheduler behind [Discovery]'s Android 11-13 resolveService path, shared by the whole process: older NsdManager
 * allows only one resolve at a time, whoever asks (pairing's discoveries and the helper's each have their own
 * [Discovery]). One request is in flight at a time; found services with the same key share it; a failed or refused
 * request is tried again up to [MAX_RETRIES] times; a watchdog ([WATCHDOG_MS]) frees the slot when a callback never
 * comes; and the next request starts a moment later ([ADVANCE_MS]) on the scheduler's thread, never synchronously
 * inside NsdManager's callback. Its state is plain Kotlin, so the JVM tests exercise the queue directly.
 *
 * [start] begins resolving [item] and returns false if it could not be started (NsdManager threw
 * IllegalArgumentException); it calls onResolved or onFailed at most once. [schedule] runs its task after the given
 * delay, never inline.
 */
internal class LegacyResolver<T, R>(
    private val start: (item: T, onResolved: (R) -> Unit, onFailed: (Int) -> Unit) -> Boolean,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private var active: Active<T, R>? = null
    /** Finished requests whose results are being delivered, so a [cancel] during delivery is honoured. */
    private val delivering = ArrayList<Active<T, R>>()
    private var nextId = 0L
    private var pumpPending = false
    private val queue = ArrayDeque<String>()
    private val waiting = HashMap<String, Pending<T, R>>()

    private class Active<T, R>(val id: Long, val key: String, val item: T, val attempt: Int, val owners: LinkedHashMap<Any, (R) -> Unit>)
    private class Pending<T, R>(val key: String, var item: T, var attempt: Int, val owners: LinkedHashMap<Any, (R) -> Unit>)

    /**
     * Asks for [item] to be resolved under [key]; [deliver] gets its resolution (once the resolve is done), or never if
     * [owner] cancels first. A service with the same [key] already waiting or in flight is shared, not resolved twice.
     * [isActive] is checked under the lock before anything is queued or joined, so a caller racing with its own
     * [cancel] (the owner's `stopped` flag set before cancel) can never leave a dead owner holding the slot.
     */
    fun request(owner: Any, key: String, item: T, isActive: () -> Boolean = { true }, deliver: (R) -> Unit) {
        synchronized(lock) {
            if (!isActive()) {
                log("request for $key ignored: owner is no longer active")
                return
            }
            val a = active
            if (a != null && a.key == key) {
                val added = a.owners.putIfAbsent(owner, deliver) == null
                log("resolve of $key already in flight: ${if (added) "joined" else "already waiting for this owner"}")
                return
            }
            val p = waiting[key]
            if (p != null) {
                p.owners[owner] = deliver
                p.item = item
                log("resolve of $key already queued (${p.owners.size} waiting)")
                return
            }
            waiting[key] = Pending(key, item, 0, linkedMapOf(owner to deliver))
            queue.addLast(key)
            if (active == null) schedulePumpLocked(0)
        }
    }

    /**
     * Removes [owner] from everything pending, in flight or being delivered: its callback is skipped unless it is
     * already running, and its requests stop holding others up. An abandoned resolve keeps the slot until its callback
     * or watchdog arrives, so the next resolveService is not refused as already active.
     */
    fun cancel(owner: Any) {
        synchronized(lock) {
            val it = waiting.entries.iterator()
            while (it.hasNext()) {
                val p = it.next().value
                p.owners.remove(owner)
                if (p.owners.isEmpty()) it.remove()
            }
            delivering.forEach { it.owners.remove(owner) }
            val a = active ?: return
            a.owners.remove(owner)
            if (a.owners.isEmpty()) {
                // Nobody wants this resolution any more, but NsdManager is still resolving it: keep the slot until its
                // callback or watchdog arrives, or a new resolveService right away is refused as already active.
                log("resolve of ${a.key} abandoned (no waiting owners)")
            }
        }
    }

    private fun hasWaitingLocked() = queue.any { waiting[it]?.owners?.isNotEmpty() == true }

    private fun schedulePumpLocked(delayMs: Long) {
        if (pumpPending) return
        pumpPending = true
        schedule(delayMs) { pump() }
    }

    private fun pump() {
        var job: Active<T, R>? = null
        synchronized(lock) {
            pumpPending = false
            if (active != null) return
            var next: Pending<T, R>? = null
            while (queue.isNotEmpty()) {
                val p = waiting.remove(queue.removeFirst())
                if (p != null && p.owners.isNotEmpty()) { next = p; break }
            }
            val p = next ?: return
            val a = Active(++nextId, p.key, p.item, p.attempt, LinkedHashMap(p.owners))
            active = a
            schedule(WATCHDOG_MS) { onWatchdog(a.id) }
            job = a
        }
        val j = job ?: return
        log("resolve start ${j.key} (try ${j.attempt + 1})")
        val started = try {
            start(j.item, { resolved -> onResolved(j.id, resolved) }, { code -> onFailed(j.id, code) })
        } catch (e: Exception) {
            log("resolve of ${j.key} threw: $e")
            false
        }
        // NsdManager refused to start it: no callback will come, so it counts as a failure.
        if (!started) onFailed(j.id, START_REFUSED)
    }

    private fun onResolved(id: Long, result: R) {
        val a: Active<T, R>
        val entries: List<Pair<Any, (R) -> Unit>>
        synchronized(lock) {
            val cur = active
            if (cur == null || cur.id != id) { log("late resolve ignored"); return }
            active = null  // released first: a waiter that throws can't stall the queue
            delivering += cur
            a = cur
            entries = cur.owners.map { it.key to it.value }
        }
        log("resolve done ${a.key} (${entries.size} waiting)")
        try {
            for ((owner, deliver) in entries) {
                // Re-checked per owner: a cancel() that raced with this delivery removes the owner and skips its callback.
                if (!synchronized(lock) { a in delivering && a.owners.containsKey(owner) }) continue
                try { deliver(result) } catch (e: Exception) { log("waiter for ${a.key} threw: $e") }
            }
        } finally {
            synchronized(lock) {
                delivering.remove(a)
                if (hasWaitingLocked()) schedulePumpLocked(ADVANCE_MS)
            }
        }
    }

    /** NsdManager's resolve of request [id] failed with [errorCode] ([START_REFUSED] when it wouldn't start it): retry or give up. */
    private fun onFailed(id: Long, errorCode: Int) {
        synchronized(lock) {
            val a = active
            if (a == null || a.id != id) { log("late resolve failure ignored (code $errorCode)"); return }
            active = null
            requeueLocked(a, if (errorCode == START_REFUSED) "was refused" else "failed (code $errorCode)")
        }
    }

    private fun onWatchdog(id: Long) {
        synchronized(lock) {
            val a = active
            if (a == null || a.id != id) return
            active = null
            requeueLocked(a, "timed out after $WATCHDOG_MS ms")
        }
    }

    /** Tries the failed request again (at the back of the queue, keeping everyone still waiting), or gives up once retries run out. */
    private fun requeueLocked(a: Active<T, R>, why: String) {
        if (a.attempt < MAX_RETRIES && a.owners.isNotEmpty()) {
            val attempt = a.attempt + 1
            val existing = waiting[a.key]
            if (existing != null) {
                existing.item = a.item
                existing.attempt = maxOf(existing.attempt, attempt)
                a.owners.forEach { (owner, deliver) -> existing.owners.putIfAbsent(owner, deliver) }
            } else {
                waiting[a.key] = Pending(a.key, a.item, attempt, LinkedHashMap(a.owners))
                queue.addLast(a.key)
            }
            val delay = RETRY_MS * attempt
            log("resolve of ${a.key} $why; retry $attempt/$MAX_RETRIES in $delay ms")
            schedulePumpLocked(delay)
        } else {
            log("resolve of ${a.key} $why; giving up after ${a.attempt} retries")
            if (hasWaitingLocked()) schedulePumpLocked(ADVANCE_MS)
        }
    }

    companion object {
        /** How many times a request is tried again after its first attempt failed or timed out. */
        const val MAX_RETRIES = 3
        /** Backoff before a retry: [RETRY_MS] times the retry number (~300, 600, 900 ms). */
        const val RETRY_MS = 300L
        /** A resolve that hasn't called back in this long is abandoned and tried again. */
        const val WATCHDOG_MS = 5_000L
        /** A moment before the next request starts, on the scheduler's thread. */
        const val ADVANCE_MS = 150L
        /** [onFailed]'s code when NsdManager refused to start the resolve at all. */
        const val START_REFUSED = -1
    }
}

/** One Android 11-13 resolve request: the NsdManager it runs on and the service found. */
private class ResolveJob(val nsd: NsdManager, val info: NsdServiceInfo)

/**
 * This phone's own Wireless debugging services, found by mDNS as adb finds them: "_adb-tls-pairing._tcp" while
 * Settings shows a pairing code, "_adb-tls-connect._tcp" while Wireless debugging is on. Other devices on the same
 * Wi-Fi advertise the same names.
 *
 * Android 14+ resolves a found service with registerServiceInfoCallback; Android 11-13 resolve it with the older
 * resolveService, one at a time for the whole app (a single [LegacyResolver] queue, since older NsdManager allows only
 * one at once), and need a Wi-Fi multicast lock to hear mDNS at all.
 *
 * [onPort] gets every resolved service with a port: [local] is true when its host is one of this phone's own
 * addresses, false when it resolved at another address, and null when no host was reported (older Android may
 * resolve without one). Both the Android 14+ and the Android 11-13 path report services this way, so callers try
 * local ones first and treat non-local or hostless ones as deferred fallbacks. [onLost] only reports a local one's
 * loss (that's what says Wireless debugging is off).
 */
class Discovery(ctx: Context, private val type: String, private val onLost: () -> Unit = {}, private val onPort: (port: Int, local: Boolean?) -> Unit) {
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    private val wifi = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    // NsdManager still delivers callbacks ("unregistered") after stop(), so the executor can never be shut down.
    private val executor = java.util.concurrent.Executor { it.run() }
    private val legacy = Build.VERSION.SDK_INT < 34
    @Volatile private var stopped = false
    /** Android 14+'s ServiceInfoCallback path, in a class of its own so Android 11/12 never load it. */
    private var api34: Api34? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    /** Android 11-13: the services that resolved at one of this phone's addresses; their loss is reported through [onLost]. */
    private val mineNames = HashSet<String>()
    /** Retries of a refused discoverServices (guarded by [retries]). */
    private val retries = Any()
    private var discoveryRetries = 0

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) { synchronized(retries) { discoveryRetries = 0 } }
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "discovery of $type failed: ${codeName(errorCode)}")
            retryDiscovery()
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "stopping discovery of $type failed: ${codeName(errorCode)}") }
        override fun onServiceLost(info: NsdServiceInfo) {
            val gone = legacy && synchronized(mineNames) { mineNames.remove(info.serviceName) }
            Log.i(TAG, "$type ${info.serviceName} lost (mine=$gone)")
            if (gone && !stopped) onLost()
        }
        override fun onServiceFound(info: NsdServiceInfo) {
            if (stopped) return
            Log.i(TAG, "found $type ${info.serviceName}")
            // (isActive: stop() sets stopped before cancel(); the check under the resolver's lock closes that race)
            if (legacy) legacyResolver.request(this@Discovery, key(info), ResolveJob(nsd, info), { !stopped }) { resolved -> handleResolved(resolved) }
            else api34?.found(info)
        }
    }

    fun start() {
        // Before Android 13 apps need a multicast lock to receive mDNS packets (the manifest asks for the permission).
        if (Build.VERSION.SDK_INT <= 32) acquireMulticastLock()
        if (!legacy) api34 = Api34()
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            Log.i(TAG, "discovery of $type started")
        } catch (e: IllegalArgumentException) {
            // NsdManager refuses a type whose previous listener is still stopping (and some builds throw instead of
            // reporting through onStartDiscoveryFailed): retry on the scheduler's thread rather than failing the caller.
            Log.w(TAG, "discovery of $type could not start yet: $e")
            retryDiscovery()
        } catch (e: Exception) {
            stopped = true
            releaseMulticastLock()
            Log.w(TAG, "discovery of $type could not start: $e")
            throw e
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        if (legacy) legacyResolver.cancel(this)
        try { nsd.stopServiceDiscovery(listener) } catch (_: IllegalArgumentException) {} catch (e: Exception) { Log.w(TAG, "stopping discovery of $type: $e") }
        api34?.stop()
        api34 = null
        synchronized(mineNames) { mineNames.clear() }
        releaseMulticastLock()
    }

    /**
     * Just after a stop (or while another listener of the same type is still stopping), NsdManager refuses to start
     * the same type again (FAILURE_ALREADY_ACTIVE): try again shortly, a few times, on the scheduler's thread.
     */
    private fun retryDiscovery() {
        val attempt = synchronized(retries) {
            if (stopped || discoveryRetries >= MAX_DISCOVERY_RETRIES) 0 else ++discoveryRetries
        }
        if (attempt == 0) return
        schedule(DISCOVERY_RETRY_MS * attempt) {
            if (stopped) return@schedule
            try {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
                Log.i(TAG, "discovery of $type retry $attempt asked")
            } catch (e: Exception) {
                Log.w(TAG, "discovery of $type retry $attempt threw: $e")
                retryDiscovery()  // (NsdManager usually says so through onStartDiscoveryFailed instead)
            }
        }
    }

    private fun acquireMulticastLock() {
        try {
            val lock = wifi?.createMulticastLock("droid-nsd") ?: return
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
        } catch (e: RuntimeException) {  // (no CHANGE_WIFI_MULTICAST_STATE permission, say)
            Log.w(TAG, "multicast lock: $e")
        }
    }

    private fun releaseMulticastLock() {
        val lock = multicastLock ?: return
        multicastLock = null
        try { lock.release() } catch (_: RuntimeException) {}
    }

    // -- Android 11-13: a resolved service -------------------------------------------------------------------------

    private fun key(info: NsdServiceInfo) = "$type|${info.serviceName}"

    @Suppress("DEPRECATION")  // NsdServiceInfo.host is the Android 11/12 way to get the address
    private fun handleResolved(info: NsdServiceInfo) {
        if (stopped) return
        val host: InetAddress? = runCatching { info.host }.getOrNull()
        val addrs = localAddresses()
        val local: Boolean? = host?.let { isLocal(it, addrs) }
        val mine = local == true
        // Only local matches are remembered for onServiceLost: another device's service going is not Wireless debugging going off.
        if (mine) synchronized(mineNames) { mineNames += info.serviceName }
        val port = info.port
        Log.i(TAG, "$type ${info.serviceName} resolved: host=$host port=$port mine=$mine local=${addrs.size}")
        if (port > 0) {
            try { onPort(port, local) } catch (e: Exception) { Log.w(TAG, "$type $port: onPort threw: $e") }
        }
    }

    // -- Android 14+: registerServiceInfoCallback ----------------------------------------------------------------

    /** Loaded only on API 34+: NsdManager.ServiceInfoCallback and NsdServiceInfo.getHostAddresses exist there. */
    @android.annotation.TargetApi(34)
    private inner class Api34 {
        private val callbacks = ArrayList<NsdManager.ServiceInfoCallback>()

        fun found(info: NsdServiceInfo) {
            val cb = object : NsdManager.ServiceInfoCallback {
                @Volatile var mine = false
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { Log.w(TAG, "callback for $type ${info.serviceName} failed: ${codeName(errorCode)}") }
                override fun onServiceLost() { if (mine && !stopped) onLost() }  // (Wireless debugging turned off, say)
                override fun onServiceInfoCallbackUnregistered() {}
                override fun onServiceUpdated(s: NsdServiceInfo) {
                    val addrs = localAddresses()
                    val hosts = runCatching { s.hostAddresses.toList() }.getOrDefault(emptyList())
                    val local: Boolean? = if (hosts.isEmpty()) null else hosts.any { isLocal(it, addrs) }
                    mine = local == true
                    Log.i(TAG, "$type ${s.serviceName} resolved: hosts=$hosts port=${s.port} mine=$mine local=${addrs.size}")
                    if (s.port > 0 && !stopped) {
                        try { onPort(s.port, local) } catch (e: Exception) { Log.w(TAG, "$type ${s.port}: onPort threw: $e") }
                    }
                }
            }
            synchronized(callbacks) { callbacks += cb }
            try { nsd.registerServiceInfoCallback(info, executor, cb) } catch (e: IllegalArgumentException) { Log.w(TAG, "resolve failed", e) }
        }

        fun stop() {
            synchronized(callbacks) {
                callbacks.forEach { try { nsd.unregisterServiceInfoCallback(it) } catch (_: IllegalArgumentException) {} }
                callbacks.clear()
            }
        }
    }

    companion object {
        const val PAIRING = "_adb-tls-pairing._tcp"
        const val CONNECT = "_adb-tls-connect._tcp"
        private const val TAG = "DroidAdb"
        private const val MAX_DISCOVERY_RETRIES = 3
        private const val DISCOVERY_RETRY_MS = 500L

        /** FAILURE_ALREADY_ACTIVE means a listener or resolve of ours is still active; the retries wait for it. */
        private fun codeName(code: Int) = if (code == NsdManager.FAILURE_ALREADY_ACTIVE) "$code (FAILURE_ALREADY_ACTIVE)" else code.toString()

        private val scheduler: ScheduledExecutorService by lazy {
            ScheduledThreadPoolExecutor(1) { r -> Thread(r, "droid-nsd-resolve").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
        }

        private fun schedule(delayMs: Long, task: () -> Unit) {
            try { scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS) } catch (e: Exception) { Log.w(TAG, "schedule: $e") }
        }

        /** One for the whole process: older NsdManager allows one resolveService at a time, whoever asks. */
        @Suppress("DEPRECATION")  // NsdManager.resolveService and ResolveListener are the Android 11/12 API
        private val legacyResolver: LegacyResolver<ResolveJob, NsdServiceInfo> by lazy {
            LegacyResolver(
                start = { job, onResolved, onFailed ->
                    try {
                        job.nsd.resolveService(job.info, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                                Log.w(TAG, "resolve of ${serviceInfo.serviceName} failed: ${codeName(errorCode)}")
                                onFailed(errorCode)
                            }
                            override fun onServiceResolved(serviceInfo: NsdServiceInfo) = onResolved(serviceInfo)
                        })
                        true
                    } catch (e: IllegalArgumentException) {
                        Log.w(TAG, "resolveService of ${job.info.serviceName} threw: $e")
                        false
                    }
                },
                schedule = { delayMs, task -> schedule(delayMs, task) },
                log = { message -> Log.i(TAG, message) },
            )
        }

        private fun localAddresses(): Set<InetAddress> = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { it.inetAddresses.toList() }.toSet()
        } catch (e: Exception) {
            Log.w(TAG, "local addresses: $e")
            emptySet()
        }

        /** Whether [host] is one of this phone's addresses; IPv6 scope ids can differ, so the bare address bytes count too. */
        private fun isLocal(host: InetAddress, addrs: Set<InetAddress>) =
            host in addrs || addrs.any { it.address.contentEquals(host.address) }

        /** The first port of [type] this phone advertises within [timeoutMs], or null. */
        fun find(ctx: Context, type: String, timeoutMs: Long): Int? {
            val found = java.util.concurrent.ArrayBlockingQueue<Int>(4)
            val d = Discovery(ctx, type) { port, _ -> found.offer(port) }
            d.start()
            try {
                return found.poll(timeoutMs, TimeUnit.MILLISECONDS)
            } finally {
                d.stop()
            }
        }
    }
}
