package com.adetkov.droid

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import com.adetkov.droid.adb.Adb
import com.adetkov.droid.adb.AdbKey
import com.adetkov.droid.adb.Discovery
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Where the shell user keeps Droid's Linux on phones without root (the shell user can run programs from here). */
const val SHELL_BASE = "/data/local/tmp/droid"

/**
 * Droid's access on phones without root: Android's Wireless debugging. Pairing (once, with the code Settings shows)
 * lets Droid connect to the phone's own adbd; through it Droid starts [Bridge] as the shell user, once per boot, and
 * then runs everything through the bridge. Wireless debugging needs Wi-Fi, so starting the bridge does too. Once
 * started it keeps running without Wi-Fi or Wireless debugging for as long as adbd runs, so Droid keeps USB debugging
 * on (see [launchCommand]): until the phone restarts, or the owner turns USB debugging or Developer options off.
 */
class AdbHelper(private val app: Context) {
    private val prefs = app.getSharedPreferences("adb", Context.MODE_PRIVATE)
    private val key by lazy { AdbKey.load(File(app.filesDir, "adb")) }
    private val apk get() = app.applicationInfo.sourceDir

    /** Whether Droid may search the local network (Android 17+ asks), which it needs to find Wireless debugging's ports. */
    val canDiscover: Boolean
        get() = Build.VERSION.SDK_INT < 37 || app.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    /** Paired with this phone's adbd: Droid remembers its certificate. */
    val paired: Boolean get() = prefs.contains(SERVER)

    /** Droid may switch Wireless debugging on by itself, as it must to start the helper after a restart. */
    val canToggle: Boolean
        get() = app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Grants [canToggle], run as the shell user (only it may). Some phones refuse it until a setting allows it. */
    val grantCommand get() = "pm grant ${app.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}"

    /** The port the owner typed or pasted last time ([connectManual]), tried first by [start]; null if none (or out of range). */
    private val manualPortPref: Int? get() = prefs.getInt(MANUAL, 0).takeIf { it in 1..65535 }

    private fun saved(): BridgeClient? {
        val port = prefs.getInt(PORT, 0)
        val token = prefs.getString(TOKEN, null)
        return if (port > 0 && token != null) BridgeClient(port, token) else null
    }

    /**
     * The bridge, started first if it isn't running: then this blocks for up to about a minute, and throws an
     * [IOException] that tells the user what to do (no Wi-Fi, not paired, ...). With [update] (after an app update, see
     * [HelperJob]), one running an older APK's code is replaced, but only while it runs nothing (replacing it would cut
     * its tasks off); if it can't be, it serves on until the phone restarts. [ask]: the owner asked for this (Setup's
     * Start), so Droid may turn Wireless debugging on even where Android asks first whether to allow it on this Wi-Fi.
     * [manualPort]: the Wireless debugging port the owner gave (Settings' "IP address & Port"), tried directly before
     * mDNS; without it, a port saved by an earlier [connectManual] is tried first.
     */
    @Synchronized
    fun ensure(update: Boolean = false, ask: Boolean = false, manualPort: Int? = null): BridgeClient {
        val old = saved()
        val ping = old?.ping()
        if (old == null || ping == null) return start(ask, manualPort)
        if (!update || ping.apk == apk || ping.active > 0) return old
        return try { start(ask, manualPort).also { old.quit() } } catch (_: IOException) { old }
    }

    /** Saves [port] as the manual port [start] tries first (see [connectManual]); 1..65535. */
    fun saveManualPort(port: Int) {
        if (port in 1..65535) prefs.edit { putInt(MANUAL, port) }
    }

    /** Forgets any saved manual port, so automatic starts don't keep trying a port that didn't work. */
    fun clearManualPort() {
        prefs.edit { remove(MANUAL) }
    }

    /**
     * Starts the helper through the port the owner typed or pasted from Settings (Wireless debugging's "IP address &
     * Port": "12345" or "192.168.1.5:12345"; Droid always connects to 127.0.0.1, so the address is only checked, not
     * used). Saves the port to try first on later starts; a port that doesn't start the helper falls back to mDNS, and
     * one that refuses is forgotten. Blocks and throws an [IOException] that tells the owner what to do, like [ensure].
     */
    @Synchronized
    fun connectManual(portText: String): BridgeClient {
        val port = parsePort(portText) ?: throw HelperException(R.string.setup_port_invalid)
        saveManualPort(port)
        return start(ask = true, manualPort = port)
    }

    /** Pairs with the pairing code Settings shows, the pairing service on [port] (found by [Discovery.PAIRING]). */
    fun pair(port: Int, code: String) {
        val fp = Adb.pair(key, port, code)
        prefs.edit { putString(SERVER, fp) }
        Log.i(TAG, "paired with adbd $fp")
    }

    private fun start(ask: Boolean, manualPort: Int? = null): BridgeClient {
        if (!paired) throw HelperException(R.string.setup_problem_not_paired)
        val cr = app.contentResolver
        var turnedOn = false
        var discovery: Discovery? = null
        val client = try {
            // A port the owner gave (now, or saved by an earlier connectManual): try it first, no mDNS needed.
            val manual = manualPort ?: manualPortPref
            val viaManual = if (manual == null) null else tryLaunchManual(manual)
            if (viaManual != null) viaManual else {
                if (!canDiscover) throw HelperException(R.string.setup_problem_no_local_network)
                val found = LinkedBlockingQueue<Found>()
                fun listen(): Discovery {
                    val d = Discovery(app, Discovery.CONNECT, onLost = { DevSettings.wirelessSeen = false }) { port, local ->
                        Log.i(TAG, "CONNECT port $port local=$local")
                        if (local == true) DevSettings.wirelessSeen = true
                        found.offer(Found(port, local))
                    }
                    d.start()
                    discovery = d
                    Log.i(TAG, "discovery of ${Discovery.CONNECT} started")
                    return d
                }
                fun restart(old: Discovery): Discovery {
                    Log.i(TAG, "restarting discovery of ${Discovery.CONNECT}")
                    try { old.stop() } catch (e: Exception) { Log.w(TAG, "discovery stop: $e") }
                    // (NsdManager stops a discovery asynchronously: a fresh one right away may be refused as already active)
                    try { Thread.sleep(RESTART_GAP_MS) } catch (_: InterruptedException) {}
                    return listen()
                }
                /** Waits within [totalMs]: [firstMs] on the running discovery, then (if nothing came) one fresh discovery for the rest. */
                fun await(firstMs: Long, totalMs: Long): Int? {
                    val port = awaitPort(firstMs, found, emptySet())
                    if (port != null || totalMs <= firstMs) return port
                    val old = discovery
                    if (old != null) restart(old)
                    return awaitPort(totalMs - firstMs, found, emptySet())
                }
                // (Discovery reports local, remote and hostless services on both the legacy and Android 14+ paths;
                // awaitPort below prefers local ones and defers the rest.)
                listen()
                // Whether Wireless debugging is on: what Android says, where it does, else what this phone announces (Android
                // 17 tells apps it's off whatever it is): on already, it's announced within seconds
                val said = DevSettings.read(app, DevSettings.ADB_WIFI)
                Log.i(TAG, "adb_wifi_enabled=$said canToggle=$canToggle")
                var port = when (said) {
                    true -> await(FIRST_WAIT_MS, TOTAL_WAIT_MS)
                    null -> await(ANNOUNCED_S * 1000, NULL_TOTAL_MS)
                    false -> null
                }
                if (port == null && said == true) {
                    if (!onWifi()) throw HelperException(R.string.setup_problem_no_wifi)
                    throw HelperException(R.string.setup_problem_no_answer)
                }
                if (port == null) {
                    if (!onWifi()) throw HelperException(R.string.setup_problem_no_wifi)
                    if (!canToggle) throw HelperException(R.string.setup_problem_turn_on)
                    // On a Wi-Fi it doesn't trust yet, Android asks whether to allow Wireless debugging, and after a restart
                    // nobody may be there to answer: ask once per Wi-Fi connection, and again only when the owner taps Start.
                    if (!ask && wifiConnection() == prefs.getString(UNTRUSTED, null)) throw HelperException(R.string.setup_problem_untrusted_wifi)
                    Settings.Global.putInt(cr, DevSettings.ADB_WIFI, 1)
                    turnedOn = true
                    Log.i(TAG, "turned Wireless debugging on")
                    port = await(FIRST_WAIT_MS, TURNED_ON_TOTAL_MS)
                    if (port == null) {
                        if (!onWifi()) throw HelperException(R.string.setup_problem_no_wifi)
                        // Android switched it straight back off to ask, and nobody allowed it (yet): where Android won't say
                        // whether it's on, that's the likeliest
                        if (DevSettings.read(app, DevSettings.ADB_WIFI) != true) {
                            prefs.edit { putString(UNTRUSTED, wifiConnection()) }
                            throw HelperException(R.string.setup_problem_untrusted_wifi)
                        }
                        throw HelperException(R.string.setup_problem_no_answer)
                    }
                }
                // Every port announced: after Wireless debugging restarts, mDNS can still announce its old port beside the new
                // one, and the old one refuses (or another advertised port answers with something else).
                val tried = mutableSetOf<Int>()
                var next: Int? = port
                var started: BridgeClient? = null
                var retryUntil = 0L
                while (started == null) {
                    val candidate = next ?: run {
                        val left = retryUntil - System.currentTimeMillis()
                        if (left <= 0) throw HelperException(R.string.setup_problem_no_answer_restart)
                        awaitPort(left, found, tried) ?: throw HelperException(R.string.setup_problem_no_answer_restart)
                    }
                    tried += candidate
                    next = null
                    try {
                        started = launch(candidate)
                    } catch (e: AdbdRefused) {
                        // adbd itself answered (key refused, or its shell started no helper): another port won't help
                        Log.w(TAG, "port $candidate: adbd answered: ${e.message}")
                        throw e
                    } catch (e: IOException) {
                        Log.i(TAG, "port $candidate failed: $e; trying another")
                        if (retryUntil == 0L) retryUntil = System.currentTimeMillis() + MORE_PORTS_MS
                    }
                }
                checkNotNull(started)
            }
        } finally {
            try { discovery?.stop() } catch (e: Exception) { Log.w(TAG, "discovery stop: $e") }
            // Leave Wireless debugging as it was: the helper doesn't need it once started, as long as adbd keeps running.
            if (turnedOn) try {
                Settings.Global.putInt(cr, DevSettings.ADB_WIFI, 0)
            } catch (e: SecurityException) {
                Log.w(TAG, "turning Wireless debugging back off: $e")
            }
        }
        // Had adbd stopped or restarted (Wireless debugging going off, USB debugging coming on), it would have taken the
        // helper with it: check it's still there, and if it doesn't answer, that it's gone, so retries don't add helpers.
        Thread.sleep(1_000)
        if (client.ping() == null) {
            client.quit()
            throw HelperException(R.string.setup_problem_stopped)
        }
        prefs.edit { putInt(PORT, client.port); putString(TOKEN, client.token); remove(UNTRUSTED) }
        Log.i(TAG, "helper started on port ${client.port}")
        return client
    }

    /**
     * Tries [port] directly (the owner's manual port, or one saved earlier): the helper started, or null if that port
     * didn't work and mDNS should be tried. A port that refuses is forgotten; one where adbd itself answered and
     * refused (key refused) throws, since another port is the same adbd.
     */
    private fun tryLaunchManual(port: Int): BridgeClient? {
        Log.i(TAG, "trying manual port $port")
        return try {
            launch(port)
        } catch (e: AdbdRefused) {
            throw e
        } catch (e: ConnectException) {
            Log.i(TAG, "manual port $port refused: $e")
            prefs.edit { remove(MANUAL) }
            null
        } catch (e: IOException) {
            Log.w(TAG, "manual port $port failed: $e")
            null
        }
    }

    /**
     * The next port from [found] (not in [skip]) within [waitMs]: one at this phone's own address as soon as it comes;
     * one advertised at another address (or with none, as older Android may report) only after [FALLBACK_GRACE_MS]
     * with no local one, or as time runs out, so it is never dropped, only deferred. Null if none came.
     */
    private fun awaitPort(waitMs: Long, found: BlockingQueue<Found>, skip: Set<Int>): Int? {
        val start = System.currentTimeMillis()
        val deadline = start + waitMs
        val fallbackAt = minOf(start + FALLBACK_GRACE_MS, deadline)
        val deferred = ArrayDeque<Found>()
        while (true) {
            val now = System.currentTimeMillis()
            if (now >= fallbackAt) {
                while (deferred.isNotEmpty()) {
                    val f = deferred.removeFirst()
                    if (f.port !in skip) return f.port
                }
                val left = deadline - now
                if (left <= 0) return null
                val f = found.poll(left, TimeUnit.MILLISECONDS) ?: return null
                if (f.port !in skip) return f.port
                continue
            }
            val f = found.poll(fallbackAt - now, TimeUnit.MILLISECONDS) ?: continue
            if (f.port in skip) continue
            if (f.local == true) return f.port
            deferred.addLast(f)
        }
    }

    /** Starts the bridge through adbd's Wireless debugging port [port]. */
    private fun launch(port: Int): BridgeClient {
        val token = randomHex()
        // adbd's certificate for connections changes with every boot, so it can't be pinned, and any app could
        // advertise a port of its own under adbd's name. So the command also proves it ran as the shell user, by a
        // fresh nonce two ways, either of which will do: written into Droid's own Android/data folder, which the shell
        // user may write and other apps may not (unless that folder is missing or left from an earlier install), and
        // broadcast to [HelperProof], which only the shell user can reach. Without it, whatever answered wasn't adbd,
        // and the token it saw is never used.
        val nonce = randomHex()
        val proof = app.getExternalFilesDir(null)?.let { File(it, "helper.proof") }?.apply { delete() }
        val out = try {
            Adb.shell(key, port, launchCommand(token, nonce, proof), null).output
        } catch (e: HelperException) {
            // (adbd answered and refused Droid's key: another port is still this phone's adbd)
            throw AdbdRefused(e.message ?: str(R.string.setup_problem_key_refused, "")).apply { initCause(e) }
        }
        val proven = runCatching { proof?.takeIf { it.exists() }?.readText()?.trim() == nonce }.getOrDefault(false) ||
            HelperProof.await(nonce, 3000)
        proof?.delete()
        if (!proven) throw HelperException(R.string.setup_problem_not_adbd, port)
        val bridgePort = Regex("(?m)^port=(\\d+)").find(out)?.groupValues?.get(1)?.toInt()
            ?: throw AdbdRefused(str(R.string.setup_problem_did_not_start, out.takeLast(800)))
        return BridgeClient(bridgePort, token)
    }

    /**
     * Run by adbd as the shell user. Grants Droid WRITE_SECURE_SETTINGS ([canToggle]). Keeps the pairing: Android drops
     * a key unused for 7 days (adb_allowed_connection_time, Developer options' "Disable adb authorization timeout"),
     * and Droid connects only to start the helper, once per boot. Turns USB debugging on: whatever it does, the helper
     * stays in adbd's cgroup, and once neither USB nor Wireless debugging is on, Android stops adbd and the whole cgroup
     * with it. That comes first, and a moment before the helper starts: Android applies it in the background, and on
     * some phones it restarts adbd. Then starts the bridge in its own session, so it outlives this connection, and
     * kills it if it doesn't come up within 30 s (a helper whose token Droid never saved would serve nobody).
     */
    private fun launchCommand(token: String, nonce: String, proof: File?) =
        (proof?.let { "echo $nonce > '${it.path}' 2>/dev/null; " } ?: "") +
            "am broadcast -n ${app.packageName}/${HelperProof::class.java.name} --es nonce $nonce >/dev/null 2>&1; " +
            "$grantCommand 2>/dev/null; " +
            "settings put global adb_allowed_connection_time 0; " +
            "[ \"\$(settings get global ${Settings.Global.ADB_ENABLED})\" = 1 ] || { settings put global ${Settings.Global.ADB_ENABLED} 1; sleep 2; }; " +
            "mkdir -p $SHELL_BASE && chmod 700 $SHELL_BASE && cd $SHELL_BASE && rm -f bridge.log || exit 1; " +
            "DROID_TOKEN=$token CLASSPATH='$apk' setsid nohup app_process / com.adetkov.droid.Bridge > bridge.log 2>&1 < /dev/null & pid=\$!; " +
            "for i in \$(seq 300); do grep -q '^port=' bridge.log && break; sleep 0.1; done; " +
            "grep -q '^port=' bridge.log || kill \$pid; cat bridge.log"

    private fun randomHex() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun onWifi() = wifi() != null

    /** The Wi-Fi network, also under a VPN (the active network would be the VPN). */
    @Suppress("DEPRECATION")
    private fun wifi(): Network? {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    /**
     * This connection to Wi-Fi, for [UNTRUSTED]: Android shows apps without the location permission no network names,
     * and a network's handle is new with each connection, but only within one boot.
     */
    private fun wifiConnection() = wifi()?.let { "${Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, 0)}:${it.networkHandle}" }

    /** A CONNECT port Discovery found, and whether its host is one of this phone's own addresses (null: no host reported). */
    private class Found(val port: Int, val local: Boolean?)

    companion object {
        /** Manifest.permission.ACCESS_LOCAL_NETWORK, Android 17. */
        const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val TAG = "DroidAdb"
        private const val SERVER = "server"
        private const val PORT = "port"
        private const val TOKEN = "token"
        /** The Wi-Fi connection ([wifiConnection]) where Android last asked about Wireless debugging and nobody allowed it. */
        private const val UNTRUSTED = "untrusted"
        /** The port the owner typed or pasted ([connectManual]): tried before mDNS on later starts; removed when it refuses. */
        private const val MANUAL = "manual"
        /** How long an announcement Wireless debugging already makes takes to be found (on this phone, a second or two). */
        private const val ANNOUNCED_S = 6L
        /** How long the first discovery listens before it is started afresh (NsdManager can miss a find or lose a resolve). */
        private const val FIRST_WAIT_MS = 10_000L
        /** Total wait for CONNECT when Android says Wireless debugging is on: ~10 s, a fresh discovery, ~25 s more. */
        private const val TOTAL_WAIT_MS = 35_000L
        /** Total wait when Android won't say whether Wireless debugging is on (it may be off, so shorter before trying to turn it on). */
        private const val NULL_TOTAL_MS = 25_000L
        /** Total wait once Droid has turned Wireless debugging on. */
        private const val TURNED_ON_TOTAL_MS = 30_000L
        /** A port at another address (or with none) is taken only after this long with no local one, or near the deadline. */
        private const val FALLBACK_GRACE_MS = 1_500L
        /** Between stopping one discovery and starting a fresh one (NsdManager stops a discovery asynchronously). */
        private const val RESTART_GAP_MS = 250L
        /** How long to wait for further announced ports after one failed to start the helper. */
        private const val MORE_PORTS_MS = 15_000L
    }
}

/** [AdbHelper.launch] failed with adbd itself answering (refused Droid's key, or its shell started no helper): another port can't fix that. */
private class AdbdRefused(message: String) : IOException(message)

/**
 * The other half of [AdbHelper]'s proof that it reached adbd: its launch command, run as the shell user, broadcasts
 * the nonce here. Only senders holding WRITE_SECURE_SETTINGS can (the manifest says so): the shell user, and Droid
 * itself once it has granted itself that. Works whatever state Droid's Android/data folder is in.
 */
class HelperProof : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val nonce = intent.getStringExtra("nonce") ?: return
        synchronized(lock) { nonces += nonce; lock.notifyAll() }
    }

    companion object {
        private val lock = Object()
        private val nonces = mutableSetOf<String>()

        /** Whether [nonce] came, waiting up to [ms] for it (a broadcast can come a moment after the command ends). */
        fun await(nonce: String, ms: Long): Boolean = synchronized(lock) {
            val end = System.currentTimeMillis() + ms
            while (nonce !in nonces) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return false
                lock.wait(left)
            }
            nonces.remove(nonce)
        }
    }
}
