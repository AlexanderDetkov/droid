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

/**
 * This phone's own Wireless debugging services, found by mDNS as adb finds them: "_adb-tls-pairing._tcp" while
 * Settings shows a pairing code, "_adb-tls-connect._tcp" while Wireless debugging is on. Other devices on the same
 * Wi-Fi advertise the same names, so only services at one of this phone's own addresses count.
 *
 * Android 14+ resolves a found service with registerServiceInfoCallback; Android 11-13 resolve it with the older
 * resolveService, one at a time (older NsdManager allows only one at once), and need a Wi-Fi multicast lock to hear
 * mDNS at all.
 */
class Discovery(ctx: Context, private val type: String, private val onLost: () -> Unit = {}, private val onPort: (Int) -> Unit) {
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
    /** Android 11-13: found services waiting their turn to be resolved; guarded by [resolves]. */
    private val resolves = Any()
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {}
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "discovery of $type failed: $errorCode") }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        override fun onServiceLost(info: NsdServiceInfo) {
            val gone = legacy && synchronized(mineNames) { mineNames.remove(info.serviceName) }
            if (gone && !stopped) onLost()
        }
        override fun onServiceFound(info: NsdServiceInfo) {
            if (stopped) return
            if (legacy) queueResolve(info) else api34?.found(info)
        }
    }

    fun start() {
        // Before Android 13 apps need a multicast lock to receive mDNS packets (the manifest asks for the permission).
        if (Build.VERSION.SDK_INT <= 32) acquireMulticastLock()
        if (!legacy) api34 = Api34()
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            stopped = true
            releaseMulticastLock()
            throw e
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        try { nsd.stopServiceDiscovery(listener) } catch (_: IllegalArgumentException) {}
        api34?.stop()
        api34 = null
        synchronized(mineNames) { mineNames.clear() }
        synchronized(resolves) {
            pending.clear()
            resolving = false
        }
        releaseMulticastLock()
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

    // -- Android 11-13: resolveService, one at a time -----------------------------------------------------------

    private fun queueResolve(found: NsdServiceInfo) {
        synchronized(resolves) {
            if (stopped) return
            pending.addLast(found)
            if (resolving) return
            resolving = true
        }
        nextResolve()
    }

    @Suppress("DEPRECATION")  // NsdManager.resolveService and NsdServiceInfo.host are the Android 11/12 API
    private fun nextResolve() {
        var info: NsdServiceInfo? = null
        synchronized(resolves) {
            if (stopped) {
                pending.clear()
                resolving = false
            } else {
                info = pending.pollFirst()
                if (info == null) resolving = false
            }
        }
        val service = info ?: return
        try {
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "resolve of ${serviceInfo.serviceName} failed: $errorCode")
                    nextResolve()
                }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host
                    val mine = host != null && host in localAddresses()
                    if (mine) synchronized(mineNames) { mineNames += serviceInfo.serviceName }
                    Log.i(TAG, "$type ${serviceInfo.serviceName} port=${serviceInfo.port} mine=$mine")
                    if (mine && serviceInfo.port > 0 && !stopped) onPort(serviceInfo.port)
                    nextResolve()
                }
            })
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "resolve failed", e)
            nextResolve()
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
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                override fun onServiceLost() { if (mine && !stopped) onLost() }  // (Wireless debugging turned off, say)
                override fun onServiceInfoCallbackUnregistered() {}
                override fun onServiceUpdated(s: NsdServiceInfo) {
                    mine = s.hostAddresses.any { it in localAddresses() }
                    Log.i(TAG, "$type ${s.serviceName} port=${s.port} mine=$mine")
                    if (mine && s.port > 0 && !stopped) onPort(s.port)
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

        private fun localAddresses(): Set<InetAddress> =
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { it.inetAddresses.toList() }.toSet()

        /** The first port of [type] this phone advertises within [timeoutMs], or null. */
        fun find(ctx: Context, type: String, timeoutMs: Long): Int? {
            val found = java.util.concurrent.ArrayBlockingQueue<Int>(4)
            val d = Discovery(ctx, type) { found.offer(it) }
            d.start()
            try {
                return found.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } finally {
                d.stop()
            }
        }
    }
}
