package com.adetkov.droid

import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import android.service.voice.VoiceInteractionService
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val ALPINE = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases"
private const val SHERPA = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
/** Settings.Secure.ASSIST_SCREENSHOT_ENABLED and ASSIST_STRUCTURE_ENABLED, which are hidden. */
private const val SCREENSHOTS = "assist_screenshot_enabled"
private const val SCREEN_TEXT = "assist_structure_enabled"
/** Remove's exit code when something is mounted under the Linux (rm and su exit with others). */
private const val MOUNTED = 3
/** The agents besides Claude Code, which Setup adds on request. */
private val OTHERS = listOf(Engine.CODEX, Engine.OPENCODE, Engine.PI)

/**
 * An engine besides Claude Code: installed in the chroot, usable (signed in, or needing no sign-in), and what its check
 * said: Codex's own [line] ("Logged in using ChatGPT"), its custom [provider]'s model ("" if unnamed), or how many
 * provider [keys] OpenCode has. [needsProvider]: Pi is installed but has no custom provider configured yet.
 */
data class EngineStatus(val installed: Boolean = false, val signedIn: Boolean = false, val line: String? = null, val keys: Int? = null,
                        val provider: String? = null, val needsProvider: Boolean = false) {
    /** What the UI says of it, in the owner's language. */
    val detail: String get() = when {
        !installed -> str(R.string.setup_engine_not_installed)
        needsProvider -> str(R.string.setup_engine_needs_provider)
        !signedIn -> str(R.string.setup_engine_sign_in_needed)
        provider != null -> if (provider.isBlank()) str(R.string.setup_engine_custom_provider_plain) else str(R.string.setup_engine_custom_provider, provider)
        line != null -> line
        keys == null -> str(R.string.setup_engine_signed_in)
        keys > 0 -> plural(R.plurals.setup_engine_provider_keys, keys, keys)
        else -> str(R.string.setup_engine_free_only)
    }
}

/** What pairing is doing now ([SetupState.pairing]; see [PairingService]), and what Setup says of it ([words]; none for [STEP]). */
enum class PairStatus(@StringRes val words: Int?) {
    /** Waiting on the owner to do a step in Settings, the one at [SetupState.pairStep] ([PairingService.STEPS]). */
    STEP(null),
    /** Waiting for the code in Droid's notification. */
    CODE(R.string.setup_pair_status_code),
    PAIRING(R.string.setup_pair_status_pairing),
    STARTING_HELPER(R.string.setup_pair_status_starting),
    /** The last try failed; the owner opens Pair device with pairing code again. */
    FAILED(R.string.setup_pair_status_failed),
}

/** [SetupState.displayError] when the check gave no reason (the screen puts it in words; the diagnostics keep it as it is). */
const val NO_REASON = "no reason given"

/** How Droid reaches Android: as root, or as the shell user through Wireless debugging (phones without root). */
enum class Access { ROOT, ADB }

data class SetupState(
    val checked: Boolean = false,
    /** `su` works for Droid. */
    val root: Boolean = false,
    /** There is an `su` Droid can run, though it may refuse until the owner allows Droid in the root manager. */
    val su: Boolean = false,
    /** Root if Droid had it at its first check, or what the owner switched to since (see [Setup.setAccess]). */
    val access: Access = Access.ROOT,
    /** Without root: paired with this phone's Wireless debugging. */
    val paired: Boolean = false,
    /** Without root: Droid's helper is running (see AdbHelper). */
    val helper: Boolean = false,
    /** Without root: why the helper isn't running, for the user, or null. */
    val helperError: String? = null,
    /**
     * Without root: Droid may switch Wireless debugging on by itself (WRITE_SECURE_SETTINGS, which starting the helper
     * grants), as it must to start the helper after a restart. Some phones refuse that grant until a setting allows it.
     */
    val secureSettings: Boolean = true,
    /** Without root: what pairing is doing now (see PairingService), or null when it isn't under way. */
    val pairing: PairStatus? = null,
    /** Without root, while pairing: how far the owner got in Settings (see [PairingService.STEPS]). */
    val pairStep: Int = 0,
    /** The Linux environment (Alpine with phone-agent and its scripts; Claude Code too unless the light install without it). */
    val installed: Boolean = false,
    /** Claude Code's symlink is in the Linux (false for a light install without it, see Setup.install). */
    val claudeInstalled: Boolean = false,
    /** Some of the Linux environment is there, maybe half installed: something for Remove to delete. */
    val linux: Boolean = false,
    val signedIn: Boolean = false,
    val voice: Boolean = false,
    /** What the voice lacks for Droid's language, in MB ([Speech.missingMb]): 0 when it has it all. */
    val voiceMissing: Int = 0,
    /** The voice match model. */
    val voiceMatch: Boolean = false,
    /** Droid is the digital assistant, through its [AssistService]. */
    val assistant: Boolean = false,
    /** Android hands the assistant a screenshot of the app it opens over ("Use screenshot"). */
    val screenshots: Boolean = false,
    /** What is running now (e.g. "Installing packages"), in words (made when it started), or null. */
    val busy: String? = null,
    /** The sign-in page while a sign-in waits for its code. */
    val signInUrl: String? = null,
    /** The last failure, with the end of its output. */
    val error: String? = null,
    /** The signed-in Claude account and its plan (e.g. "max"), when known. */
    val email: String? = null,
    val plan: String? = null,
    /** The engine new chats use (from Settings; Pi until picked otherwise), whose sign-in decides [ready]. */
    val engine: Engine = Engine.PI,
    /** True when [engine] is only the default (none was saved): before a check, a known-usable engine may keep new chats. */
    val engineDefaulted: Boolean = false,
    /** Codex, OpenCode and Pi, once checked. */
    val others: Map<Engine, EngineStatus> = emptyMap(),
    /** A check in this process reached the Linux: [installed], [signedIn] and [others] are what it found there. */
    val linuxChecked: Boolean = false,
    /** The one-time code to enter at [signInUrl] while a device-code sign-in (Codex) waits; null for Claude's paste-the-code. */
    val deviceCode: String? = null,
    /** Android refuses the input Droid injects (some makers' phones until a Developer options switch is on), so the agent can't tap or type. */
    val inputBlocked: Boolean = false,
    /** Why a task's hidden display won't start on this phone ([Setup.startDisplay]), or null while it does (or isn't known). */
    val displayError: String? = null,
) {
    /** Whether agent [e] can take a chat: Claude signed in, or the other agent installed and signed in. */
    fun usable(e: Engine) = if (e == Engine.CLAUDE) signedIn else others[e]?.let { it.installed && it.signedIn } == true
    /** The agent for new chats: the one picked in Settings, or else the first that can take one (Pi, Codex, OpenCode,
     *  then Claude). */
    val readyEngine: Engine? get() = engine.takeIf(::usable) ?: PREFERRED.firstOrNull(::usable)
    /**
     * The agent for a new chat, [picked] being the one picked in Settings: that one, unless a check found that it can't
     * take a chat and another can (Pi first, then Codex, OpenCode, Claude). Until a check has reached the Linux, what is
     * known may be out of date: the pick stands.
     */
    fun engineFor(picked: Engine) = when {
        !linuxChecked -> {
            // A Pi that was only defaulted gives way to an engine the last check found usable (an older Claude setup).
            val fallback = if (picked == Engine.PI && engineDefaulted && !usable(picked))
                PREFERRED.firstOrNull { it != Engine.PI && usable(it) } else null
            fallback ?: picked
        }
        usable(picked) -> picked
        else -> PREFERRED.firstOrNull(::usable) ?: picked
    }
    /** Droid can run commands in Android: root, or its helper. */
    val connected get() = if (access == Access.ROOT) root else helper
    val ready get() = isEmulator || (connected && installed && readyEngine != null)
}

/**
 * First-run setup, all from the app: access to Android (root, or Wireless debugging), the Linux environment (Alpine +
 * Claude Code, by install.sh), the Claude sign-in, the voice models and the assistant role. Each step can be re-run;
 * [refresh] reads what is in place.
 */
/** How long what a full check found of the agents' sign-in stands at a process start (see Setup.refreshOnStart). */
private const val FULL_CHECK_EVERY = 60 * 60_000L
/** Setup's pref: [Setup.displayKey] when a hidden display last started. */
private const val DISPLAY_WORKS = "displayWorks"
private const val CHECK_MAC = "02:00:01:00:00:01"
/** Order the fallback picks an engine that can take a chat in: Pi (the default), then Codex, OpenCode and Claude. */
private val PREFERRED = listOf(Engine.PI, Engine.CODEX, Engine.OPENCODE, Engine.CLAUDE)

class Setup(private val app: DroidApp) {
    private val prefs = app.getSharedPreferences("setup", 0)
    /** Decided at the first check and changed only by the owner, so a moment without `su` never moves a rooted phone. */
    private val savedAccess get() = prefs.getString("access", null)?.let { a -> Access.entries.firstOrNull { it.name == a } }
    /** Until a check reaches Android, what the last one that did found. */
    val state = MutableStateFlow(SetupState(
        access = savedAccess ?: Access.ROOT, installed = prefs.getBoolean("installed", false),
        claudeInstalled = prefs.getBoolean("claudeInstalled", false), signedIn = prefs.getBoolean("signedIn", false),
        email = prefs.getString("email", null), plan = prefs.getString("plan", null), engine = app.prefs.engine.value,
        engineDefaulted = !app.prefs.engineChosen, voice = app.speech.installed,
        others = OTHERS.filter { prefs.contains("${it.id}.installed") }.associateWith {
            EngineStatus(prefs.getBoolean("${it.id}.installed", false), prefs.getBoolean("${it.id}.signedIn", false),
                prefs.getString("${it.id}.line", null), prefs.getInt("${it.id}.keys", -1).takeIf { k -> k >= 0 },
                prefs.getString("${it.id}.provider", null), prefs.getBoolean("${it.id}.needsProvider", false))
        },
    ))
    private val host get() = app.host
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var signIn: Process? = null
    @Volatile private var signInCancelled = false
    /** A pasted code Claude Code didn't take within its time: the sign-in ended for that, and says so. */
    @Volatile private var codeRefused = false

    /**
     * Whether setup still needs doing. While Droid can't reach Android (before the first check, or without root or its
     * helper just now, e.g. after a restart away from Wi-Fi), the last answer that could stands: the chats stay open,
     * and a task that can't start says why.
     */
    /** New chats use [e] (Setup's Start, when the agent picked can't take a chat but [e] can). */
    fun useEngine(e: Engine) { app.prefs.setEngine(e); state.update { it.copy(engine = e, engineDefaulted = false) } }

    fun needed(s: SetupState = state.value) = !s.ready && (s.checked && s.connected || !prefs.getBoolean("ready", false))

    /** What is in place, the hidden display too: the owner is looking at Setup (a turn that failed may have sent them). */
    fun refresh() = step(null) { check(display = true) }

    /**
     * A new process's check: whether the agents are signed in is asked again only once the last time is an hour old
     * (each asks by starting its CLI, seconds of work, while the app draws its first screen); till then it stands.
     */
    fun refreshOnStart() = step(null) { check(full = System.currentTimeMillis() - prefs.getLong("fullCheckAt", 0) !in 0..FULL_CHECK_EVERY) }

    /**
     * Phones without root: waits for Settings' pairing dialog (Wireless debugging → Pair device with pairing code) and
     * asks for its code in a notification, then starts Droid's helper. See [PairingService].
     */
    fun pair() {
        DevSettings.wirelessSeen = null  // (an earlier look's may be over; the pairing's own says, see PairingService)
        val step = PairingService.step(app)
        state.update { it.copy(error = null, pairing = PairStatus.STEP, pairStep = step) }
        PairingService.start(app)
    }

    fun cancelPairing() = PairingService.cancel(app)

    /** Called by [PairingService] with what it's doing and how far the owner got, or null when it's over (then [error], if it failed). */
    fun pairingStatus(status: PairStatus?, step: Int? = null, error: String? = null) {
        state.update { it.copy(pairing = status, pairStep = step ?: it.pairStep, error = error ?: it.error) }
        // After a failure the error stands: a check now would try to start the helper again (another long wait), after all.
        if (status == null && error == null) refresh()
    }

    /**
     * Brings Droid back in front of Settings or the browser once what the owner went there for has worked (paired,
     * signed in). Through root or the helper: they may start an activity from the background, the app may not.
     */
    fun comeBack() {
        if (app.resumed) return
        run("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/${MainActivity::class.java.name}")
    }

    /** First run: the install starts by itself once Droid is connected, but not after Remove (the step before uninstalling). */
    val autoInstall get() = !prefs.getBoolean("removed", false)

    /**
     * Starts Droid's helper now (phones without root), e.g. after the phone restarted while away from Wi-Fi. With
     * [port] (the one Settings shows under Wireless debugging's IP address & Port), Droid tries it first, directly.
     */
    fun startHelper(port: Int? = null) = step(R.string.setup_busy_helper) {
        if (port != null) app.adb.saveManualPort(port)
        check(ask = true, manualPort = port)
        // A port typed in by hand that didn't start the helper isn't kept for automatic retries to trip over.
        if (port != null && !state.value.helper) app.adb.clearManualPort()
    }

    /**
     * Starts the helper with the port the owner typed or pasted from Settings (Wireless debugging's "IP address &
     * Port"): tried directly, before mDNS. A bad port or a failure goes to [SetupState.error].
     */
    fun connectWithPort(text: String) {
        val port = parsePort(text)
        if (port == null) {
            state.update { it.copy(error = str(R.string.setup_port_invalid)) }
            return
        }
        step(R.string.setup_busy_helper) {
            try {
                app.adb.connectManual(port.toString())
            } catch (e: Exception) {
                // A port typed in by hand that failed isn't kept for automatic retries to trip over.
                app.adb.clearManualPort()
                throw e
            }
            check(ask = true)
        }
    }

    /**
     * Switches between root and Wireless debugging (the shell user, proot). Each has its own Linux, sign-in and chat
     * history; a chat from the other one goes on in a new session (see phone-agent).
     */
    fun setAccess(a: Access) = step(R.string.setup_busy_switching) {
        if (app.runner.running.value.isNotEmpty()) throw IOException(str(R.string.setup_err_stop_chats))
        app.runner.closeScreens()  // held screens and a warm run belong to the old way in
        app.runner.dropWarm()
        synchronized(checking) {  // a check under way for the old one finishes first
            // Nothing known yet about the other Linux.
            prefs.edit {
                putString("access", a.name)
                putBoolean("ready", false); putBoolean("installed", false); putBoolean("claudeInstalled", false); putBoolean("signedIn", false)
                remove("email"); remove("plan")
                putOthers(emptyMap())
            }
            state.update { SetupState(access = a, busy = it.busy, engine = app.prefs.engine.value, engineDefaulted = !app.prefs.engineChosen) }
        }
        check()
    }

    /**
     * Installs or updates the Linux environment; the first time this downloads Alpine (~4 MB) and, unless skipped,
     * Claude Code (~250 MB). With Pi picked for new chats, the first install skips Claude Code (DROID_SKIP_CLAUDE=1):
     * a smaller, faster light install. Later updates only update Claude Code when it is already installed; installing
     * it fresh is [installClaude] (the explicit Install action for Claude).
     */
    fun install(installClaude: Boolean = false) = step(R.string.setup_busy_checking) {
        val h = host
        var tarball: File? = null
        if (run("test -x ${h.rootfs}/bin/busybox").code != 0) {
            busy(R.string.setup_busy_alpine)
            tarball = File(scratch(), "alpine.tar.gz").also { downloadAlpine(it) }
        }
        val src = unpackAssets()
        File(src, "resolv.conf").apply { writeText(resolvConf(networkDns(app), readText())) }
        val s = state.value
        // Step 2's Install/Update installs/updates the Linux and the engines already there; Claude Code is only
        // downloaded when the owner asks for it (installClaude, e.g. Step 3 or first run with Claude picked) or when
        // it is already installed (then it is updated like before). A light Pi install doesn't pull Claude in later.
        val skipClaude = if (!installClaude && !s.claudeInstalled) "DROID_SKIP_CLAUDE=1 " else ""
        try {
            val r = run("${skipClaude}sh ${src.path}/install.sh ${src.path} ${app.packageName} '${app.applicationInfo.sourceDir}' ${tarball?.path.orEmpty()}", onLine = { line ->
                if (line.startsWith("step: ")) busy(installStep(line.removePrefix("step: ")))
            })
            if (r.code != 0) throw installFailed(str(R.string.setup_err_setup_failed, r.code), r.code, r.out)
        } finally {
            tarball?.delete()
        }
        prefs.edit { remove("removed") }
        check()
    }

    /**
     * Starts `claude auth login`. It opens its sign-in page in the phone's browser through droid-browser (its
     * `$BROWSER`), and signing in there comes back to it on localhost by itself. It also prints a page for signing in
     * elsewhere, which goes to [SetupState.signInUrl]; that one shows a code, which [submitCode] passes on.
     */
    fun signIn(console: Boolean) = step(R.string.setup_busy_sign_in) {
        putBin(unpackAssets(), "droid-browser")  // an install from before it had one gets it now
        val p = host.exec("${host.base}/enter.sh BROWSER=/usr/local/bin/droid-browser claude auth login${if (console) " --console" else ""}")
        signIn = p
        signInCancelled = false
        val out = StringBuilder()
        val code = try {
            // The page's URL comes first; the process then waits for the code on stdin.
            p.inputStream.bufferedReader().forEachLine { line ->
                out.appendLine(line)
                Regex("https://\\S+").find(line)?.let { m -> state.update { it.copy(signInUrl = m.value, busy = null) } }
            }
            p.waitFor()
        } catch (e: IOException) {
            if (signInCancelled) 0 else throw e  // Cancel closes the stream under the reader
        } finally {
            p.destroy()
            signIn = null
            state.update { it.copy(signInUrl = null) }
        }
        if (codeRefused) { codeRefused = false; throw IOException(str(R.string.setup_err_code_refused)) }
        if (code != 0 && !signInCancelled) throw out.lines().lastOrNull { it.isNotBlank() }?.substringAfter("> ")?.let(::IOException) ?: IOException(str(R.string.setup_err_sign_in_failed))
        check()
        if (code == 0 && state.value.signedIn) comeBack()  // from the browser, where signing in finished
    }

    /**
     * Codex's ChatGPT sign-in by device code: `codex login --device-auth` prints a page and a one-time code, then waits
     * until the code is entered there (on this phone or any other device). Nothing to paste back.
     */
    fun signInCodex() = step(R.string.setup_busy_sign_in) {
        val p = host.exec("${host.base}/enter.sh codex login --device-auth")
        p.outputStream.close()
        signIn = p
        signInCancelled = false
        val out = StringBuilder()
        val code = try {
            p.inputStream.bufferedReader().forEachLine { raw ->
                val line = stripAnsi(raw)
                out.appendLine(line)
                val (url, otp) = parseDeviceAuth(out.toString())
                if (url != null && otp != null) state.update { it.copy(signInUrl = url, deviceCode = otp, busy = null) }
            }
            p.waitFor()
        } catch (e: IOException) {
            if (signInCancelled) 0 else throw e
        } finally {
            p.destroy()
            signIn = null
            state.update { it.copy(signInUrl = null, deviceCode = null) }
        }
        if (code != 0 && !signInCancelled) throw out.lines().lastOrNull { it.isNotBlank() }?.let(::IOException) ?: IOException(str(R.string.setup_err_sign_in_failed))
        check()
        if (code == 0 && state.value.others[Engine.CODEX]?.signedIn == true) comeBack()  // from the browser, where the code went in
    }

    /** Signs Codex in with an OpenAI API key (billed per use), which `codex login --with-api-key` reads from stdin. */
    fun codexApiKey(key: String) = step(R.string.setup_busy_saving_key) {
        val r = run("${host.base}/enter.sh codex login --with-api-key", stdin = key.trim() + "\n")
        if (r.code != 0) throw r.out.lines().lastOrNull { it.isNotBlank() }?.let(::IOException) ?: IOException(str(R.string.setup_err_key_not_saved))
        check()
    }

    /**
     * Saves a custom OpenAI-compatible provider for Codex and Pi: its settings (base URL, default model, API type and
     * every model's limits and thinking levels) in /root/.droid/provider.json and its key (if one is given) only in
     * /root/.droid/provider.key, both mode 600 and written atomically, and the model new Codex and Pi chats start with.
     * A blank key keeps any saved key when [ProviderConfig.keepKey] is true (editing without retyping it), and removes
     * it otherwise (for a provider that needs none). The key is never written into provider.json.
     */
    fun customProvider(baseUrl: String, model: String, key: String) =
        customProvider(ProviderConfig(baseUrl = baseUrl, model = model, key = key))

    /** Saves [c] (validated and normalized by [providerSettings]); see the three-argument overload. */
    fun customProvider(c: ProviderConfig) = step(R.string.setup_busy_saving_key) {
        val conf = providerSettings(c)
        val r = run("${host.base}/enter.sh python3 -I -c '$SAVE_PROVIDER'", stdin = providerPayload(conf))
        if (r.code != 0) throw IOException(str(R.string.setup_err_key_not_saved))
        app.prefs.setModel(Engine.PI, conf.model)
        app.prefs.setModel(Engine.CODEX, conf.model)
        app.prefs.setProvider(conf.baseUrl, conf.model, conf.wireApi, conf.models)
        app.runner.dropWarm()
        check()
    }

    /**
     * Fetches the models a custom provider serves (OpenAI's GET /models) with its API key, if any. When [key] is
     * blank and [keepSavedKey] is set (editing a saved provider without retyping its key), the key saved in
     * /root/.droid/provider.key is used. Blocking: call it off the main thread. Throws IOException with a message for
     * the owner; the key is never logged.
     */
    fun fetchProviderModels(baseUrl: String, key: String, keepSavedKey: Boolean = false): List<FetchedModel> {
        val url = baseUrl.trim()
        if (!providerUrlOk(url)) throw IOException(str(R.string.setup_err_provider_url))
        return ProviderModels.fetch(url, providerFetchKey(host, key, keepSavedKey))
    }

    /** Removes the custom provider saved for Codex and Pi (its snapshots, key and the app's record), back to Codex's own sign-in. */
    fun clearCustomProvider() = step(R.string.setup_busy_saving_key) {
        val r = run("${host.base}/enter.sh rm -rf /root/.droid/provider.current /root/.droid/providers /root/.droid/provider.json /root/.droid/provider.key")
        if (r.code != 0) throw IOException(str(R.string.setup_err_key_not_saved))
        app.prefs.clearProvider()
        app.runner.dropWarm()
        check()
    }

    /** Saves an API key for an OpenCode provider (e.g. "anthropic", "openai", "google", "openrouter") in its auth.json. */
    fun openCodeKey(provider: String, key: String) = step(R.string.setup_busy_saving_key) {
        val id = provider.trim().lowercase()
        if (!Regex("[a-z0-9][a-z0-9._-]{0,40}").matches(id)) throw IOException(str(R.string.setup_err_provider_id))
        val r = run("${host.base}/enter.sh python3 -I -c '$SAVE_KEY' $id", stdin = key.trim() + "\n")
        if (r.code != 0) throw r.out.lines().lastOrNull { it.isNotBlank() }?.let(::IOException) ?: IOException(str(R.string.setup_err_key_not_saved))
        check()
    }

    /**
     * Installs or updates one extra engine (Codex and OpenCode download their musl build from GitHub, checked against
     * GitHub's SHA-256; Pi installs Node.js and npm with apk and then Pi with npm). Only that, not a whole Update, whose
     * package upgrades and Claude Code update have nothing to do with it. Its installer goes in first, as this app has
     * it, by rename as install.sh puts it.
     */
    fun installEngine(e: Engine) = step(R.string.setup_busy_installing, e.label) {
        putBin(unpackAssets(), "droid-install-engine")
        val r = run("${host.base}/enter.sh droid-install-engine ${e.id}")
        if (r.code != 0) throw installFailed(str(R.string.setup_err_install_failed, e.label, r.code), r.code, r.out)
        check()
    }

    /** Puts this app's bin/[name] from [src] into the Linux, by rename as install.sh does, for a step that needs it before the next Update. */
    private fun putBin(src: File, name: String) {
        val bin = "${host.rootfs}/usr/local/bin/$name"
        val r = run("cp ${src.path}/bin/$name $bin.new && chmod 755 $bin.new && mv $bin.new $bin")
        if (r.code != 0) throw IOException(str(R.string.setup_err_update_failed, name, r.code) + "\n\n" + r.out.takeLast(1500))
    }

    fun submitCode(code: String) {
        val p = signIn ?: return
        busy(R.string.setup_busy_signing_in)
        scope.launch {
            try { p.outputStream.use { it.write((code.trim() + "\n").toByteArray()) } } catch (_: IOException) {}
            // A code Claude Code takes signs in within seconds; one it doesn't leaves it waiting on and on, so end that
            delay(30_000)
            if (signIn === p) { codeRefused = true; cancelSignIn() }
        }
    }

    fun cancelSignIn() {
        signInCancelled = true
        val p = signIn
        // Off the main thread: without root, ending it is a message to Droid's helper.
        scope.launch {
            p?.destroy()
            // Destroying the local `su` client (or the helper's shell) leaves the login running: Codex keeps polling for
            // its code, and Claude Code keeps waiting for the browser on localhost.
            run("pkill -f '[c]odex login --device-auth'; pkill -f '[c]laude auth login'")
        }
    }

    /**
     * First run's Start: makes Droid the assistant and downloads voice, each if the owner left it on, in the background
     * while Droid opens. A failure shows in Settings → Setup, where either can be done again.
     */
    fun finish(assistant: Boolean, voice: Boolean) {
        if (!assistant && !voice) return
        step(if (assistant) R.string.setup_busy_assistant else R.string.setup_busy_voice) {
            val failed = if (assistant) runCatching { setAssistant() }.exceptionOrNull() else null
            if (voice) { busy(R.string.setup_busy_voice); fetchVoice() }
            failed?.let { throw it }
            check()
        }
    }

    /** On-device speech: Silero VAD, speech-to-text for Droid's language ([SpeechToText]), Smart Turn, Pocket TTS (voice). */
    fun downloadVoice() = step(R.string.setup_busy_voice) { fetchVoice(); check() }

    /**
     * Brings the voice up to Droid's language ([Speech.missingMb]): its speech-to-text model (a newer one, or the owner
     * changed the language), Smart Turn, the newer Silero, and in English Pocket TTS, keeping the rest. (Those others
     * come first: then all that's missing is the model.)
     */
    fun updateSpeechToText() = step(R.string.setup_busy_speech_to_text) {
        val models = app.speech.dir
        if (!models.resolve(Speech.TURN).isFile) fetchTurn(models)
        if (!models.resolve(Speech.VAD).isFile) fetchVad(models)
        if (Language.english() && !app.speech.speaks) fetchPocket(models, str(R.string.setup_progress_speech_to_text))
        val dir = models.resolve(Speech.STT)
        if (app.speech.missingMb() > 0) {
            val tmp = File(dir.path + ".new").apply { deleteRecursively(); mkdirs() }
            try {
                fetchSpeechToText(tmp, str(R.string.setup_progress_speech_to_text))
                app.speech.release(wait = true)
                dir.deleteRecursively()
                if (!tmp.renameTo(dir)) throw IOException(str(R.string.setup_err_move_speech_to_text))
            } finally {
                tmp.deleteRecursively()
            }
        }
        check()
    }

    /** The speech-to-text model for Droid's language as [to], marked with its name ([Speech.MARKER]). */
    private fun fetchSpeechToText(to: File, label: String) {
        val m = SpeechToText.wanted()
        fetch("$SHERPA/asr-models/${m.archive}.tar.bz2", label) { untarBz2(it, to) }
        File(to, "test_wavs").deleteRecursively()
        File(to, "model.txt").writeText(m.archive)
    }

    /** Pocket TTS, Droid's English voice, into [dir]`/pocket`, with the voice it imitates. */
    private fun fetchPocket(dir: File, label: String) {
        val to = File(dir, "pocket")
        fetch("$SHERPA/tts-models/sherpa-onnx-pocket-tts-int8-2026-01-26.tar.bz2", label) { untarBz2(it, to) }
        File(to, "test_wavs/bria.wav").renameTo(File(to, "voice.wav"))
        File(to, "test_wavs").deleteRecursively()
    }

    /** Smart Turn into [dir], checked against its SHA-256. */
    private fun fetchTurn(dir: File, label: String = str(R.string.setup_progress_speech_to_text)) {
        val tmp = File(dir, Speech.TURN + ".new")
        try {
            if (download(Speech.TURN_URL, tmp, label) != Speech.TURN_SHA256) throw IOException(str(R.string.setup_err_turn_corrupt))
            if (!tmp.renameTo(File(dir, Speech.TURN))) throw IOException(str(R.string.setup_err_move_turn))
        } finally {
            tmp.delete()
        }
    }

    /** Silero [Speech.VAD] into [dir], checked against its SHA-256 (voice detectors already running keep theirs). */
    private fun fetchVad(dir: File, label: String = str(R.string.setup_progress_speech_to_text)) {
        val tmp = File(dir, Speech.VAD + ".new")
        try {
            if (download(Speech.VAD_URL, tmp, label) != Speech.VAD_SHA256) throw IOException(str(R.string.setup_err_vad_corrupt))
            if (!tmp.renameTo(File(dir, Speech.VAD))) throw IOException(str(R.string.setup_err_move_vad))
        } finally {
            tmp.delete()
        }
    }

    private fun fetchVoice() {
        val dir = app.speech.dir
        val tmp = File(dir.path + ".new").apply { deleteRecursively(); mkdirs() }
        try {
            val parts = if (Language.english()) 4 else 3
            fetchVad(tmp, str(R.string.setup_progress_voice_part, 1, parts))
            fetchSpeechToText(File(tmp, Speech.STT), str(R.string.setup_progress_voice_part, 2, parts))
            fetchTurn(tmp, str(R.string.setup_progress_voice_part, 3, parts))
            if (parts == 4) fetchPocket(tmp, str(R.string.setup_progress_voice_part, 4, parts))
            app.speech.release()
            dir.deleteRecursively()
            if (!tmp.renameTo(dir)) throw IOException(str(R.string.setup_err_move_voice))
        } finally {
            tmp.deleteRecursively()  // what a failed download left, up to a gigabyte (once moved into place, nothing)
        }
    }

    /** The voice match model (NVIDIA TitaNet small), checked against its SHA-256. */
    fun downloadVoiceMatch() = step(R.string.setup_busy_voice_match) {
        val model = app.voiceMatch.model
        val tmp = File(model.path + ".new").apply { parentFile?.mkdirs() }
        try {
            // "recongition" is the release tag's own spelling.
            if (download("$SHERPA/speaker-recongition-models/${VoiceMatch.MODEL}", tmp, str(R.string.setup_progress_voice_match)) != VoiceMatch.MODEL_SHA256) {
                throw IOException(str(R.string.setup_err_voice_match_corrupt))
            }
            app.voiceMatch.release()
            if (!tmp.renameTo(model)) throw IOException(str(R.string.setup_err_move_voice_match))
        } finally {
            tmp.delete()  // what a failed download left
        }
        check()
    }

    /**
     * Makes Droid the digital assistant (long-press power), as root or the shell user: Android has no prompt for this role. Also
     * turns on Android's "Use screenshot" for it, so the panel gets the app it was opened over.
     */
    fun makeAssistant() = step(R.string.setup_busy_assistant) { setAssistant(); check() }

    private suspend fun setAssistant() {
        val role = RoleManager.ROLE_ASSISTANT
        val pkg = app.packageName
        // Holding the role from before Droid had its assistant service: adding it again changes nothing, so drop it first.
        val reset = if (roleHeld() && !serviceActive()) "cmd role remove-role-holder $role $pkg; " else ""
        val r = run("${reset}cmd role add-role-holder $role $pkg && ${screenshotsCmd(true)}")
        if (r.code != 0) throw r.out.ifBlank { null }?.let(::IOException) ?: IOException(str(R.string.setup_err_assistant))
        for (i in 1..20) if (serviceActive()) break else delay(100)  // Android switches to it in the background
    }

    /** Whether the assistant gets a screenshot of the app it opens over. */
    fun setScreenshots(on: Boolean) {
        state.update { it.copy(screenshots = on) }
        scope.launch { if (run(screenshotsCmd(on)).code != 0) check() }
    }

    /**
     * Android's "Use screenshot" setting, and "Use text from screen", without which Android takes no screenshot. Droid
     * doesn't declare usesAssistStructureScreenContent (see assist_service.xml), so it gets no text from the screen.
     */
    private fun screenshotsCmd(on: Boolean) = (if (on) 1 else 0).let {
        "settings put secure $SCREENSHOTS $it && settings put secure $SCREEN_TEXT $it"
    }

    private fun roleHeld() = app.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT)
    private fun serviceActive() = VoiceInteractionService.isActiveService(app, ComponentName(app, AssistService::class.java))

    /**
     * Deletes the Linux environment (chats' transcripts, sign-in and instructions included). Not while tasks run. With
     * root, the one Droid uses through Wireless debugging goes too: Remove is the step before uninstalling Droid.
     */
    fun remove() = step(R.string.setup_busy_removing) {
        if (app.runner.running.value.isNotEmpty()) throw IOException(str(R.string.setup_err_stop_chats))
        // Screens held open after an answer: their agents exit once told to.
        app.runner.closeScreens()
        for (i in 0 until 100) { if (app.runner.screens.value.isEmpty()) break; delay(100) }
        if (app.runner.screens.value.isNotEmpty()) throw IOException(str(R.string.setup_err_screens_closing))
        app.runner.dropWarm()?.join()  // it removes its display and association on the way out
        val h = host
        val r = if (h == RootHost) {
            // Mounts exist only inside each run's private namespace, so none can be under the base here; check anyway.
            run("grep -q ' ${h.base}' /proc/self/mountinfo && exit $MOUNTED; rm -rf ${h.base} $SHELL_BASE")
        } else {
            // All but the helper, which stays for the next install, and its folder. What the agent made read-only (Go's
            // module cache, say) is made writable first, or rm couldn't empty it.
            run("chmod -R u+w ${h.base} 2>/dev/null; rm -rf ${h.base}/*")
        }
        when (r.code) {
            0 -> prefs.edit { putBoolean("removed", true) }  // no install by itself on the setup screen that follows
            MOUNTED -> throw IOException(str(R.string.setup_err_mounted, h.base))
            else -> throw IOException(str(R.string.setup_err_remove_failed, r.code) + "\n\n" + r.out.takeLast(1500))
        }
        check()
    }

    fun dismissError() = state.update { it.copy(error = null) }

    /** A bug report's facts ([diagnosticsReport]) for the owner to copy. Blocking: call it off the main thread. */
    fun diagnostics(): String {
        val s = state.value
        val props = parseProps(runCatching { ProcessBuilder("getprop").start().inputStream.bufferedReader().readText() }.getOrDefault(""))
        val versions = if (!s.connected || !s.installed) emptyList() else buildList {
            // (one display check at a time: they share their address, and each clears what a cut-short one left)
            synchronized(checking) { startDisplay() }?.let { d ->
                add("Hidden display" to (d.error?.let { "won't start: $it" } ?: "starts") + d.notes.joinToString("") { "; $it" })
            }
            run("cat ${host.rootfs}/etc/alpine-release").takeIf { it.code == 0 }?.let { add("Alpine" to it.out.trim()) }
            for ((cmd, label) in listOf("claude" to Engine.CLAUDE.label) + s.others.keys.map { it.id to it.label }) {
                val r = run("${host.base}/enter.sh $cmd --version")
                if (r.code == 0) add("$label version" to stripAnsi(r.out).lines().firstOrNull { it.isNotBlank() }.orEmpty().trim())
            }
        }
        val droid = listOf(
            "Battery use" to if (app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName)) "unrestricted" else "optimized",
            "Notifications" to if (app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) "on" else "off",
        )
        return diagnosticsReport(Updates.version(app), phoneFacts(props) + droid, setupFacts(s, versions))
    }

    /** What starting a hidden display found: [error], why it didn't start (null if it did); [notes], what it did without. */
    private class DisplayCheck(val error: String?, val notes: List<String>)

    /**
     * Starts a hidden display as a task does, asks it for a screenshot, and ends it (vd-check.sh, run from the app's
     * assets: Linux installed before it had none); null if that couldn't be asked (Android out of reach, or a Linux
     * installed before vd-start.sh). Only under [checking]: checks share their address.
     */
    private fun startDisplay(): DisplayCheck? {
        fun asset(name: String) = app.assets.open("setup/$name").bufferedReader().use { it.readText() }
        // The scripts a task runs, as this app has them (a task writes them too, as it starts): what's checked is what runs
        for (f in listOf("vd-start.sh", "vd-stop.sh"))
            exec(host, "[ -d ${host.base} ] && cat > ${host.base}/$f.\$\$ && chmod 755 ${host.base}/$f.\$\$ && mv ${host.base}/$f.\$\$ ${host.base}/$f", stdin = asset(f))
        val script = asset("vd-check.sh")
        // (a made-up address phone-agent never uses: its are 02:00:00:…)
        val r = exec(host, "sh -s ${host.base} $CHECK_MAC ${shellQuote(app.applicationInfo.sourceDir)}", stdin = script, timeoutS = 45)
        val lines = r.out.lines()
        fun value(key: String) = lines.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
        val notes = lines.filter { it.startsWith("note=") }.map { it.removePrefix("note=") }
        return when {
            value("error") != null -> DisplayCheck(value("error")!!.ifBlank { NO_REASON }, notes)
            value("answered") != null -> DisplayCheck(null, notes)
            else -> null
        }
    }

    /** This Droid on this Android: a hidden display that started once is checked again only when either changes. */
    private fun displayKey() = "${Updates.version(app)} ${Build.FINGERPRINT}"

    /** What a full check found of the engines besides Claude, and whether the custom provider file is surely gone. */
    private class EngineCheck(val statuses: Map<Engine, EngineStatus>, val providerAbsent: Boolean = false)

    /**
     * The custom provider settings JSON as the Linux has it: the active versioned snapshot (`provider.current` names
     * `providers/<generation>/provider.json`) or the legacy single `provider.json`; null when neither reads.
     */
    private fun readProviderJson(): String? {
        val root = host.rootfs
        val gen = probe("cat $root/root/.droid/provider.current 2>/dev/null").let { r ->
            if (r.code == 0) r.out.trim().takeIf { it.matches(Regex("[A-Za-z0-9._-]{1,80}")) } else null
        }
        if (gen != null) {
            val snap = probe("cat $root/root/.droid/providers/$gen/provider.json 2>/dev/null")
            if (snap.code == 0) return snap.out
        }
        val legacy = probe("cat $root/root/.droid/provider.json 2>/dev/null")
        return if (legacy.code == 0) legacy.out else null
    }

    private fun checkEngines(installed: Boolean): EngineCheck {
        if (!installed) return EngineCheck(emptyMap())
        val bin = "${host.rootfs}/root/.local/bin"
        val last = state.value.others
        val out = HashMap<Engine, EngineStatus>()
        // A custom provider needs no sign-in: its settings are what Codex and Pi run with (see droid-engine).
        val pj = readProviderJson()
        val provider = pj?.let { p -> runCatching { JSONObject(p) }.getOrNull() }?.takeIf(::isCustomProvider)
        // Only a file that is surely gone ends the app's record of a provider: a failed or malformed read keeps it.
        val providerAbsent = provider == null &&
            probe("test -e ${host.rootfs}/root/.droid/provider.current -o -e ${host.rootfs}/root/.droid/provider.json").code == 1
        for (e in OTHERS) when (probe("test -x $bin/${e.id}").code) {
            0 -> out[e] = when (e) {
                Engine.CODEX -> if (provider != null && providerWire(provider) == WIRE_RESPONSES) EngineStatus(true, true, provider = providerModel(provider))
                else {
                    // Current Codex CLIs take custom providers only through the Responses API; a Chat Completions
                    // provider is Pi-only, so Codex keeps its native sign-in state and launch path.
                    val r = probe("${host.base}/enter.sh codex login status")
                    val ok = r.code == 0
                    // Only Codex saying so is a sign-out; a check that failed otherwise keeps what the last one found.
                    last[e]?.takeIf { !ok && "not logged in" !in stripAnsi(r.out).lowercase() }
                        ?: EngineStatus(true, ok, if (ok) stripAnsi(r.out).lines().firstOrNull { it.isNotBlank() }?.trim() else null)
                }
                Engine.PI -> if (provider != null) EngineStatus(true, true, provider = providerModel(provider))
                            else EngineStatus(true, false, needsProvider = true)
                else -> {
                    // OpenCode runs on its free models with no key, so it's usable either way; keys add providers.
                    val n = Regex("(\\d+) credential").find(stripAnsi(probe("${host.base}/enter.sh opencode auth list").out))?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    EngineStatus(true, true, keys = n)
                }
            }
            1 -> {}  // not installed
            else -> last[e]?.let { out[e] = it }  // no answer (the helper, say): what the last check found stands
        }
        return EngineCheck(out, providerAbsent)
    }

    /** One check at a time, so an older one never overwrites a newer answer. */
    private val checking = Any()

    /**
     * Reads what is in place. [ask]: the owner tapped Start, so starting the helper may ask them (see [AdbHelper.ensure]).
     * [display]: start a hidden display to see that it works, which otherwise happens only once per Droid and Android.
     * [manualPort]: a port the owner typed in (Setup's port field), tried directly before mDNS; automatic checks pass
     * none, so a stale one isn't tried forever.
     */
    private fun check(ask: Boolean = false, full: Boolean = true, display: Boolean = false, manualPort: Int? = null): Unit = synchronized(checking) {
        // Longer than the others: the root manager may be asking the owner whether to allow Droid.
        val root = exec(RootHost, "id", timeoutS = 90).let { it.code == 0 && "uid=0" in it.out }
        // Root stays on offer wherever there is an su (see SetupScreen): Magisk's is there while it refuses Droid (its
        // prompt missed or denied). KernelSU and APatch don't ask, and show theirs once Droid is allowed in their app,
        // which Setup notices on coming back from it.
        val su = root || System.getenv("PATH").orEmpty().split(':').any { File(it, "su").canExecute() }
        val access = savedAccess ?: (if (root) Access.ROOT else Access.ADB).also { a -> prefs.edit { putString("access", a.name) } }
        state.update { it.copy(root = root, su = su, access = access, paired = app.adb.paired) }
        var helperError: String? = null
        val helper = access == Access.ADB && app.adb.paired && try {
            app.adb.ensure(ask = ask, manualPort = manualPort); true
        } catch (e: Exception) {  // a damaged key or a revoked permission too: the helper is what's missing
            helperError = e.message ?: e.toString()
            HelperJob.schedule(app)  // tries again once there is Wi-Fi
            false
        }
        val connected = if (access == Access.ROOT) root else helper
        val assistant = roleHeld() && serviceActive()
        // Starting the helper grants Droid the right to switch Wireless debugging on, but some phones refuse the shell
        // user that until a setting in Developer options allows it: ask again on each check, so it's there once it does.
        val secureSettings = !helper || app.adb.canToggle || probe(app.adb.grantCommand).let { app.adb.canToggle }
        val reached = { s: SetupState ->
            s.copy(checked = true, root = root, su = su, access = access, paired = app.adb.paired, helper = helper, helperError = helperError,
                secureSettings = secureSettings, voice = app.speech.installed, voiceMissing = if (app.speech.installed) app.speech.missingMb() else 0, voiceMatch = app.voiceMatch.installed, assistant = assistant,
                engine = app.prefs.engine.value, engineDefaulted = !app.prefs.engineChosen)
        }
        // Out of reach for now: what the last check found in the Linux stands (see [needed]).
        if (!connected) return state.update(reached)
        val claude = probe("test -L ${host.rootfs}/root/.local/bin/claude")  // links into the rootfs's own /root
        if (claude.code !in 0..1) return state.update(reached)  // gone out of reach after all (the helper stopped, say)
        // Some makers' phones (Xiaomi's, OPPO's) refuse input from adb until a switch in Developer options is on, which
        // would leave the agent able to see the hidden screen but not tap it. A key no app handles shows whether they do.
        val inputBlocked = inputRefused(probe("input keyevent 0").out)
        // Up to date only when the app's scripts are in place: a light install without Claude has them too.
        val claudeInstalled = claude.code == 0
        val linuxReady = probe("test -x ${host.rootfs}/bin/busybox && test -x ${host.rootfs}/usr/local/bin/phone-agent").code == 0
        val installed = claudeInstalled || linuxReady
        val linux = installed || probe("test -e ${host.rootfs} -o -e ${host.rootfs}.new").code == 0
        val status = if (!claudeInstalled || !full) null else authStatus(probe("${host.base}/enter.sh claude auth status --json").out)
        // No answer at all (the command itself failed): what the last check found stands, as when Android is out of reach.
        val last = state.value
        val kept = claudeInstalled && status == null
        val signedIn = if (kept) last.signedIn else status?.optBoolean("loggedIn") == true
        // optString gives "null" for a JSON null, which `claude auth status` reports before it has the account's profile.
        fun field(name: String) = status?.takeIf { signedIn && !it.isNull(name) }?.optString(name)?.takeIf { it.isNotBlank() }
        val email = if (kept) last.email else field("email")
        val plan = if (kept) last.plan else field("subscriptionType")
        val engines = if (full) checkEngines(installed) else EngineCheck(last.others)
        val others = engines.statuses
        // A custom provider (Codex's, Pi's) the Linux no longer has (removed outside Setup, or a Linux reinstalled): forget its record.
        if (engines.providerAbsent) app.prefs.clearProvider()
        val screenshots = assistant && probe("settings get secure $SCREENSHOTS; settings get secure $SCREEN_TEXT").out.lines()
            .filter { it.isNotBlank() }.all { it.trim() == "1" }
        // Every task needs its hidden display: a phone that won't start one says so here, with why, not in each task.
        val displayError = when {
            !installed -> last.displayError
            !display && prefs.getString(DISPLAY_WORKS, null) == displayKey() -> null  // it started for this Droid and Android
            else -> when (val d = startDisplay()) {
                null -> last.displayError  // couldn't be asked: what was found stands
                else -> d.error.also { e -> prefs.edit { if (e == null) putString(DISPLAY_WORKS, displayKey()) else remove(DISPLAY_WORKS) } }
            }
        }
        state.update {
            reached(it).copy(installed = installed, claudeInstalled = claudeInstalled, linux = linux, signedIn = signedIn, screenshots = screenshots,
                email = email, plan = plan, others = others, inputBlocked = inputBlocked, displayError = displayError, linuxChecked = true)
        }
        prefs.edit {
            putBoolean("ready", state.value.ready); putBoolean("installed", installed); putBoolean("claudeInstalled", claudeInstalled)
            putBoolean("signedIn", signedIn)
            putString("email", email); putString("plan", plan)
            putOthers(others)
            if (full) putLong("fullCheckAt", System.currentTimeMillis())
        }
    }

    /** Keeps what a check found of the other agents for the next process, which needs it before its first check. */
    private fun SharedPreferences.Editor.putOthers(others: Map<Engine, EngineStatus>) = OTHERS.forEach { e ->
        val s = others[e]
        listOf("installed", "signedIn", "line", "keys", "provider", "needsProvider", "detail").forEach { remove("${e.id}.$it") }  // ("detail": English, from before)
        if (s != null) {
            putBoolean("${e.id}.installed", s.installed); putBoolean("${e.id}.signedIn", s.signedIn); putBoolean("${e.id}.needsProvider", s.needsProvider)
            s.line?.let { putString("${e.id}.line", it) }; s.keys?.let { putInt("${e.id}.keys", it) }
            s.provider?.let { putString("${e.id}.provider", it) }
        }
    }

    private fun busy(what: String) = state.update { it.copy(busy = what) }

    private fun busy(@StringRes what: Int, vararg args: Any) = busy(str(what, *args))

    /** Runs a step in the background. One labelled [what] doesn't start while another step or a sign-in is under way. */
    private fun step(@StringRes what: Int, vararg args: Any, block: suspend () -> Unit) = step(str(what, *args), block)

    private fun step(what: String?, block: suspend () -> Unit) {
        if (what != null) {
            if (state.value.busy != null || signIn != null) return
            state.update { it.copy(busy = what, error = null) }
        }
        scope.launch {
            try { block() } catch (e: Exception) {
                Log.w("Droid", "setup failed", e)
                state.update { it.copy(error = e.message ?: e.toString()) }
            } finally {
                if (what != null) state.update { it.copy(busy = null) }
            }
        }
    }

    private class Out(val code: Int, val out: String)

    /** Runs [cmd] on the current host (root, or the helper), stdout and stderr together, handing each line to [onLine]. */
    private fun run(cmd: String, stdin: String? = null, onLine: (String) -> Unit = {}): Out = exec(host, cmd, stdin, onLine = onLine)

    /**
     * [run] for a check, which every step ends with: one stuck command (a sign-in status that never answers, a helper
     * that stopped answering) gives up after a while instead of holding up every step after it.
     */
    private fun probe(cmd: String): Out = exec(host, cmd, timeoutS = 30)

    /** [timeoutS]: if more than 0, the command is stopped after that many seconds, as if it had failed. */
    private fun exec(h: Host, cmd: String, stdin: String? = null, timeoutS: Long = 0, onLine: (String) -> Unit = {}): Out {
        val p = try {
            h.exec(cmd).also { p -> if (stdin != null) p.outputStream.use { it.write(stdin.toByteArray()) } else p.outputStream.close() }
        } catch (e: IOException) {
            return Out(-1, e.message.orEmpty())  // no su binary, or no helper
        }
        val out = StringBuffer()
        // Read on a thread of its own, so a command that hangs can be given up on.
        val reader = thread(isDaemon = true, name = "setup-output") {
            try { p.inputStream.bufferedReader().forEachLine { out.appendLine(it); onLine(it) } } catch (_: IOException) {}
        }
        if (timeoutS > 0 && !p.waitFor(timeoutS, TimeUnit.SECONDS)) {
            p.destroy()
            return Out(-1, "No answer within $timeoutS s: $cmd")
        }
        // A background child may hold the output open after the command exits: with a time limit, not for long.
        reader.join(if (timeoutS > 0) 5_000 else 0)
        return Out(p.waitFor(), out.toString())
    }

    /**
     * Where the app leaves files for the host to read: its private storage for root, its folder in shared storage for
     * the shell user (who may read Android/data, while other apps may not).
     */
    private fun scratch(): File = (if (host == RootHost) app.cacheDir else app.externalCacheDir ?: throw IOException(str(R.string.setup_err_no_storage))).apply { mkdirs() }

    /** The newest Alpine minirootfs for this CPU, checked against the release index's SHA-256. */
    private fun downloadAlpine(to: File) {
        val arch = when (Build.SUPPORTED_ABIS.firstOrNull()) {
            "arm64-v8a" -> "aarch64"
            "x86_64" -> "x86_64"
            else -> throw IOException(str(R.string.setup_err_cpu))
        }
        val (file, sha256) = minirootfs(fetch("$ALPINE/$arch/latest-releases.yaml", str(R.string.setup_busy_alpine)) { it.reader().readText() })
        if (download("$ALPINE/$arch/$file", to, str(R.string.setup_busy_alpine)) != sha256) {
            to.delete()
            throw IOException(str(R.string.setup_err_alpine_corrupt))
        }
    }

    /** Downloads [url] into [to], showing progress as [label]; returns its SHA-256. */
    private fun download(url: String, to: File, label: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fetch(url, label) { input -> to.outputStream().use { DigestInputStream(input, digest).copyTo(it) } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Streams [url] to [use], showing progress as [label]; a stalled connection fails rather than hanging Setup. */
    private fun <T> fetch(url: String, label: String, use: (InputStream) -> T): T {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 30_000
        c.readTimeout = 60_000
        try {
            if (c.responseCode != 200) throw IOException(str(R.string.setup_err_download_http, c.responseCode, url))
            return Progress(c.inputStream, c.contentLengthLong, label).use(use)
        } finally {
            c.disconnect()
        }
    }

    /** Shows how many megabytes of [total] have been read, once per megabyte. */
    private inner class Progress(input: InputStream, private val total: Long, private val label: String) : FilterInputStream(input) {
        private var done = 0L

        override fun read(): Int = super.read().also { if (it >= 0) count(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it) }

        private fun count(n: Int) {
            val before = done shr 20
            done += n
            val mb = done shr 20
            if (mb != before) busy(if (total > 0) str(R.string.setup_progress_of_total, label, mb, total shr 20) else str(R.string.setup_progress_so_far, label, mb))
        }
    }

    /** The setup scripts, copied from the APK's assets to where the host can read them. */
    private fun unpackAssets(): File {
        val root = scratch()
        val dir = File(root, "setup").apply { deleteRecursively() }
        fun copy(path: String) {
            val children = app.assets.list(path).orEmpty()
            if (children.isEmpty()) {
                File(root, path).apply { parentFile?.mkdirs() }.outputStream().use { out -> app.assets.open(path).use { it.copyTo(out) } }
            } else children.forEach { copy("$path/$it") }
        }
        copy("setup")
        return dir
    }
}

/** Unpacks a release archive's single top-level directory as [to], skipping anything that would land outside it. */
internal fun untarBz2(input: InputStream, to: File) {
    TarArchiveInputStream(BZip2CompressorInputStream(input.buffered(1 shl 16))).use { tar ->
        while (true) {
            val e = tar.nextEntry ?: break
            val rel = e.name.substringAfter('/', "")
            if (rel.isEmpty() || rel.split('/').any { it == ".." }) continue
            val f = File(to, rel)
            when {
                e.isDirectory -> f.mkdirs()
                e.isSymbolicLink || e.isLink -> {}  // none in these archives; never follow one out of [to]
                else -> { f.parentFile?.mkdirs(); f.outputStream().use { tar.copyTo(it) } }
            }
        }
    }
}

/** The minirootfs file name and SHA-256 from Alpine's `latest-releases.yaml`. */
internal fun minirootfs(index: String): Pair<String, String> {
    val entry = index.split("\n-").firstOrNull { "flavor: alpine-minirootfs" in it } ?: throw IOException("No Alpine minirootfs found")
    fun field(name: String) = Regex("\\n\\s*$name: (\\S+)").find(entry)?.groupValues?.get(1) ?: throw IOException("Bad Alpine index")
    return field("file") to field("sha256")
}

/** `claude auth status --json`'s answer, or null if [output] holds none (the command itself failed). */
internal fun authStatus(output: String): JSONObject? = try {
    JSONObject(output.substring(output.indexOf('{'))).takeIf { it.has("loggedIn") }
} catch (_: Exception) {
    null
}

/**
 * The Linux's resolv.conf: up to two of the network's own DNS servers, since some networks block public ones, ahead of
 * [fallback] (assets/setup/resolv.conf, public ones). musl asks the first three at once and takes the first answer.
 */
internal fun resolvConf(network: List<InetAddress>, fallback: String): String =
    network.filter { !it.isLinkLocalAddress && !it.isLoopbackAddress }.take(2)
        .joinToString("") { "nameserver ${it.hostAddress}\n" } + fallback

/** The DNS servers of the network the phone uses now (under a VPN, the VPN's). */
fun networkDns(ctx: Context): List<InetAddress> {
    val cm = ctx.getSystemService(ConnectivityManager::class.java)
    return cm.activeNetwork?.let { cm.getLinkProperties(it)?.dnsServers }.orEmpty()
}

private val ANSI = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
internal fun stripAnsi(s: String) = ANSI.replace(s, "")

/** The page and one-time code from `codex login --device-auth`'s output (either may still be missing while it prints). */
internal fun parseDeviceAuth(output: String): Pair<String?, String?> {
    val text = stripAnsi(output)
    val url = Regex("https://\\S+").find(text)?.value
    // The code is printed on its own line, after the page's link: letters and digits in groups, e.g. ABCD-12345.
    val code = Regex("(?m)^\\s*([A-Z0-9]{4,}-[A-Z0-9]{4,})\\s*$").find(text)?.groupValues?.get(1)
    return url to code
}

/**
 * Whether [url] can be a custom provider's base URL: https for any host, or plain http only for localhost and private
 * LAN addresses (this phone, an emulator's 10.0.2.2, a model server on the network), with a host and no spaces.
 */
internal fun providerUrlOk(url: String): Boolean {
    if (!Regex("^https?://\\S+$").matches(url)) return false
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.rawAuthority.isNullOrBlank()) return false
    val host = uri.host ?: return false
    return when (uri.scheme?.lowercase()) {
        "https" -> host.isNotBlank()
        "http" -> localHost(host)
        else -> false
    }
}

/**
 * Whether [host] is this phone or its local network: localhost, the loopback addresses, or a private IPv4 address
 * (10.0.0.0/8, 192.168.0.0/16, 172.16.0.0/12). Plain http is allowed only to these.
 */
internal fun localHost(host: String): Boolean {
    val h = host.trim('[', ']').lowercase()
    if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h == "0:0:0:0:0:0:0:1") return true
    val octets = h.split('.')
    if (octets.size != 4 || octets.any { it.isEmpty() || it.length > 3 || it.any { c -> c !in '0'..'9' } }) return false
    val o = octets.map { it.toInt() }
    if (o.any { it !in 0..255 }) return false
    return o[0] == 10 || (o[0] == 192 && o[1] == 168) || (o[0] == 172 && o[1] in 16..31)
}

/** A model a custom provider listed by its GET /models: its [id] and its limits, when the provider says. */
data class FetchedModel(val id: String, val contextWindow: Int? = null, val maxTokens: Int? = null)

/** Shell (in Droid's Linux) printing the active custom provider snapshot's saved API key, if there is one. */
private const val PROVIDER_KEY_SH =
    "d=/root/.droid; p=\$(cat \"\$d/provider.current\" 2>/dev/null); " +
    "case \"\$p\" in *[!A-Za-z0-9._-]* ) p= ;; esac; " +
    "if [ -n \"\$p\" ] && [ -f \"\$d/providers/\$p/provider.json\" ]; then " +
    "[ -s \"\$d/providers/\$p/provider.key\" ] && cat \"\$d/providers/\$p/provider.key\"; " +
    "elif [ -s \"\$d/provider.key\" ]; then cat \"\$d/provider.key\"; fi"

/**
 * The API key a provider model-list fetch uses: the typed [key] when non-blank, or, when it is blank and
 * [keepSavedKey] is set (editing a saved provider at the same origin with the key field left blank), the key saved in
 * the active provider snapshot's provider.key (or the legacy file), read through [host]. Empty when there is none or
 * the read fails. The key stays out of the app's prefs and logs.
 */
internal fun providerFetchKey(host: Host, key: String, keepSavedKey: Boolean): String {
    val typed = key.trim()
    if (typed.isNotEmpty() || !keepSavedKey) return typed
    return try {
        val p = host.exec("${host.base}/enter.sh sh -c " + shellQuote(PROVIDER_KEY_SH))
        try {
            val text = p.inputStream.bufferedReader().use { it.readText() }
            if (p.waitFor() == 0) text.trim() else ""
        } finally {
            p.destroy()
        }
    } catch (_: Exception) {
        ""
    }
}

/**
 * Fetches a custom provider's model list: GET baseUrl/models (or baseUrl/v1/models when baseUrl has no /v1 and the
 * first answers 404) with "Authorization: Bearer <key>" when a key is given. The key is never logged. Blocking.
 */
internal object ProviderModels {
    const val TIMEOUT_MS = 15_000
    const val MAX_REDIRECTS = 5
    const val MAX_BODY_BYTES = 4 * 1024 * 1024

    /** The URLs asked, in order. */
    fun candidateUrls(baseUrl: String): List<String> {
        val base = baseUrl.trim().trimEnd('/')
        return buildList {
            add("$base/models")
            if (!base.endsWith("/v1")) add("$base/v1/models")
        }
    }

    /** [current] resolved with a redirect's Location, or null when the target isn't allowed by [providerUrlOk]. */
    internal fun redirectTarget(current: String, location: String): String? = try {
        URI(current).resolve(location.trim()).toString().takeIf(::providerUrlOk)
    } catch (_: Exception) {
        null
    }

    /** Whether two URLs share scheme, host and port. */
    internal fun sameOrigin(a: String, b: String): Boolean = try {
        val x = URI(a)
        val y = URI(b)
        x.scheme.equals(y.scheme, ignoreCase = true) && x.host.equals(y.host, ignoreCase = true) && portOf(x) == portOf(y)
    } catch (_: Exception) {
        false
    }

    private fun portOf(u: URI): Int = u.port.takeIf { it >= 0 }
        ?: when (u.scheme?.lowercase()) { "https" -> 443; "http" -> 80; else -> -1 }

    fun fetch(baseUrl: String, apiKey: String): List<FetchedModel> {
        val key = apiKey.trim()
        val urls = candidateUrls(baseUrl)
        var lastError: Exception? = null
        for ((i, url) in urls.withIndex()) {
            val (code, body) = try {
                get(url, key)
            } catch (e: Exception) {
                throw IOException(safeMessage(e, key))
            }
            if (code in 200..299) {
                val models = parseModelsResponse(body)
                if (models.isEmpty()) throw IOException(str(R.string.setup_err_models_empty))
                return models
            }
            if (code == 404 && i < urls.lastIndex) {
                lastError = IOException(str(R.string.setup_err_models_http, code))
            } else {
                throw IOException(str(R.string.setup_err_models_http, code))
            }
        }
        throw lastError ?: IOException(str(R.string.setup_err_models_failed, ""))
    }

    /**
     * GETs [url]. Redirects are followed by hand (HttpURLConnection's automatic ones are off), each target checked
     * with [providerUrlOk], with the API key dropped when the target isn't the same origin; the body is capped at
     * [MAX_BODY_BYTES].
     */
    private fun get(url: String, key: String): Pair<Int, String> {
        if (!providerUrlOk(url)) throw IOException(str(R.string.setup_err_provider_url))
        var current = url
        var auth = key.isNotEmpty()
        var redirects = 0
        while (true) {
            val c = URI(current).toURL().openConnection() as HttpURLConnection
            try {
                c.requestMethod = "GET"
                c.instanceFollowRedirects = false
                c.connectTimeout = TIMEOUT_MS
                c.readTimeout = TIMEOUT_MS
                c.useCaches = false
                c.setRequestProperty("Accept", "application/json")
                if (auth) c.setRequestProperty("Authorization", "Bearer $key")
                val code = c.responseCode
                if (code in 300..399) {
                    val next = c.getHeaderField("Location")?.let { redirectTarget(current, it) }
                        ?: throw IOException(str(R.string.setup_err_models_http, code))
                    if (++redirects > MAX_REDIRECTS) throw IOException(str(R.string.setup_err_models_http, code))
                    if (!sameOrigin(current, next)) auth = false
                    current = next
                    continue
                }
                if (code in 200..299) return code to readCapped(c.inputStream)
                return code to ""
            } finally {
                c.disconnect()
            }
        }
    }

    private fun readCapped(input: InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        input.use { stream ->
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (out.size() + n > MAX_BODY_BYTES) throw IOException(str(R.string.setup_err_models_too_large))
                out.write(buf, 0, n)
            }
        }
        return out.toString("UTF-8")
    }

    private fun safeMessage(e: Exception, key: String): String {
        val raw = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        return if (key.isNotEmpty()) raw.replace(key, "***") else raw
    }
}

private fun positiveInt(v: Any?): Int? = when (v) {
    is Int -> v.takeIf { it > 0 }
    is Long -> v.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
    is Double -> v.takeIf { it > 0 && it <= Int.MAX_VALUE.toDouble() && it == it.toLong().toDouble() }?.toInt()
    is String -> v.trim().toIntOrNull()?.takeIf { it > 0 }
    else -> null
}

private fun firstPositive(o: JSONObject, vararg keys: String): Int? {
    for (k in keys) positiveInt(o.opt(k))?.let { return it }
    return null
}

/**
 * Parses an OpenAI-compatible model list: {"data":[{"id":..,"context_length"/"context_window"/"max_context_length"/
 * "max_input_tokens":..,"max_output_tokens":..,"top_provider":{..}}]} (and the common aliases), or a plain array of
 * models. Malformed JSON is no models. Pure: unit-tested.
 */
internal fun parseModelsResponse(json: String): List<FetchedModel> {
    val text = json.trim()
    if (text.isEmpty()) return emptyList()
    val items: List<JSONObject> = runCatching {
        val arr: JSONArray = if (text.startsWith("[")) JSONArray(text) else {
            val o = JSONObject(text)
            o.optJSONArray("data") ?: o.optJSONArray("models") ?: JSONArray()
        }
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }.getOrDefault(emptyList<JSONObject>())
    return items.mapNotNull { o ->
        val id = (o.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (o.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@mapNotNull null
        val top = o.optJSONObject("top_provider")
        val ctx = firstPositive(o, "context_length", "context_window", "max_context_length", "max_input_tokens")
            ?: top?.let { firstPositive(it, "context_length", "context_window", "max_context_length", "max_input_tokens") }
        val out = firstPositive(o, "max_output_tokens", "max_tokens", "max_completion_tokens")
            ?: top?.let { firstPositive(it, "max_completion_tokens", "max_tokens", "max_output_tokens") }
        FetchedModel(id, ctx, out)
    }.distinctBy { it.id }
}

/**
 * The Wireless debugging port the owner typed or pasted: "12345" or an address with the port, "192.168.1.5:12345"
 * (IPv6 in brackets, "[fe80::1]:12345"). Droid always connects to 127.0.0.1, so the address is only checked to be a
 * well-formed IPv4 address (four 0..255 octets) or IPv6 literal, not used. Valid ports are 1..65535; anything else
 * gives null.
 */
internal fun parsePort(input: String): Int? {
    val s = input.trim()
    if (s.isEmpty()) return null
    val port: String
    if (':' in s) {
        val host: String
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end < 0 || end + 1 >= s.length || s[end + 1] != ':') return null
            host = s.substring(1, end)
            port = s.substring(end + 2)
            if (host.isEmpty() || ':' !in host || !host.all { it.isHexDigit() || it == ':' || it == '.' }) return null
            // (a colon-only string is parsed locally, no DNS lookup)
            if (runCatching { InetAddress.getByName(host) }.getOrNull() !is java.net.Inet6Address) return null
        } else {
            val i = s.lastIndexOf(':')
            host = s.substring(0, i)
            port = s.substring(i + 1)
            // a dotted-quad IPv4 address; "1:12345", "8080:9090", "abc:12345" and "http://..." are not one
            val parts = host.split('.')
            if (parts.size != 4 || parts.any { it.isEmpty() || it.length > 3 || it.any { c -> c !in '0'..'9' } || it.toInt() > 255 }) return null
        }
    } else {
        port = s
    }
    if (port.isEmpty() || port.length > 5 || !port.all { it in '0'..'9' }) return null
    return port.toIntOrNull()?.takeIf { it in 1..65535 }
}

private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/**
 * Whether [o] is a custom provider droid-engine can use: by the same rules as its `read_provider()`, a JSON object
 * whose `base_url` is https (or http to a local address), whose `wire_api` (when given) is chat or responses, whose
 * `model` and `models` ids are valid model names, and which names a model (top-level `model` or a non-empty `models`).
 */
internal fun isCustomProvider(o: JSONObject?): Boolean {
    if (o == null) return false
    val url = (o.opt("base_url") as? String)?.trim().orEmpty()
    if (!providerUrlOk(url)) return false
    val wire = o.opt("wire_api")
    if (wire != null && wire != JSONObject.NULL) {
        if (wire !is String) return false
        if (wire.trim().lowercase().let { it.isNotEmpty() && it !in WIRE_APIS }) return false
    }
    val model = o.opt("model")
    if (model != null && model != JSONObject.NULL) {
        if (model !is String) return false
        if (model.trim().isNotEmpty() && !Engine.MODEL_NAME.matches(model.trim())) return false
    }
    val modelName = (model as? String)?.trim().orEmpty()
    if (o.has("models") && !o.isNull("models") && o.optJSONArray("models") == null) return false
    val models = o.optJSONArray("models")
    if (models != null) for (i in 0 until models.length()) {
        val entry = models.optJSONObject(i) ?: return false
        val id = (entry.opt("id") as? String)?.trim().orEmpty()
        if (id.isEmpty() || !Engine.MODEL_NAME.matches(id)) return false
    }
    // droid-engine must have a model to run (the top-level one, or the first in models): Setup shouldn't call it ready otherwise.
    return modelName.isNotEmpty() || (models != null && models.length() > 0)
}

/** The custom provider's API type as droid-engine reads it: "chat" (default) or "responses". */
internal fun providerWire(o: JSONObject): String =
    ((o.opt("wire_api") as? String)?.trim()?.lowercase().orEmpty()).ifEmpty { WIRE_CHAT }

/** The custom provider's default model name, as droid-engine reads it ("" if none; falls back to the models list). */
internal fun providerModel(o: JSONObject): String {
    val m = (o.opt("model") as? String)?.trim().orEmpty()
    if (m.isNotEmpty()) return m
    val models = o.optJSONArray("models") ?: return ""
    for (i in 0 until models.length()) {
        val id = (models.optJSONObject(i)?.opt("id") as? String)?.trim().orEmpty()
        if (id.isNotEmpty()) return id
    }
    return ""
}

/**
 * A custom OpenAI-compatible provider as the setup screen edits it. [models] are the fetched/configured models apart
 * from the default one ([model]); [contextWindow] and [maxTokens] apply to [model], and [reasoning] and
 * [thinkingLevels] to every model. [key] is only ever written to provider.key, never to provider.json.
 */
data class ProviderConfig(
    val baseUrl: String,
    val model: String,
    val key: String = "",
    val wireApi: String = WIRE_CHAT,
    val models: List<ProviderModel> = emptyList(),
    val contextWindow: Int = DEFAULT_CONTEXT_WINDOW,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    val reasoning: Boolean = true,
    val thinkingLevels: List<String> = THINKING_LEVELS,
    /** When [key] is blank, leave a saved key as it is instead of removing it (editing a saved provider). */
    val keepKey: Boolean = false,
    /** The saved provider's base URL before this edit: a blank key is reused only while the origin stays the same. */
    val savedUrl: String = "",
)

/**
 * [c] checked and normalized for saving: a valid provider URL, API type and model name, positive limits (the defaults
 * otherwise), thinking levels Pi knows, and the default model first in [ProviderConfig.models]. Throws IOException with
 * a message for the owner when something isn't valid.
 */
internal fun providerSettings(c: ProviderConfig): ProviderConfig {
    val url = c.baseUrl.trim()
    val m = c.model.trim()
    val wire = c.wireApi.trim().lowercase().ifEmpty { WIRE_CHAT }
    if (!providerUrlOk(url)) throw IOException(str(R.string.setup_err_provider_url))
    if (wire !in WIRE_APIS) throw IOException(str(R.string.setup_err_provider_wire))
    if (!Engine.MODEL_NAME.matches(m)) throw IOException(str(R.string.setup_err_provider_model))
    val cw = c.contextWindow.takeIf { it in 1..MAX_CONTEXT_WINDOW } ?: DEFAULT_CONTEXT_WINDOW
    val mt = c.maxTokens.takeIf { it in 1..MAX_MAX_TOKENS } ?: DEFAULT_MAX_TOKENS
    val levels = c.thinkingLevels.map { it.trim() }.filter { it in THINKING_LEVELS }.distinct().ifEmpty { THINKING_LEVELS }
    val selected = ProviderModel(m, cw, mt, c.reasoning, levels)
    val others = c.models.mapNotNull { raw ->
        val id = raw.id.trim()
        if (id.isEmpty() || id == m || !Engine.MODEL_NAME.matches(id)) return@mapNotNull null
        ProviderModel(
            id,
            raw.contextWindow.takeIf { it in 1..MAX_CONTEXT_WINDOW } ?: cw,
            raw.maxTokens.takeIf { it in 1..MAX_MAX_TOKENS } ?: mt,
            c.reasoning, levels,
        )
    }.distinctBy { it.id }
    // A saved key belongs to the saved provider's origin: keep it on same-origin edits only, never for a new address.
    val sameOrigin = c.savedUrl.isNotBlank() && ProviderModels.sameOrigin(c.savedUrl, url)
    return ProviderConfig(url, m, c.key.trim(), wire, listOf(selected) + others, cw, mt, c.reasoning, levels,
        keepKey = c.keepKey && c.key.isBlank() && sameOrigin, savedUrl = c.savedUrl)
}

/** The JSON the SAVE_PROVIDER helper reads on stdin; the key travels here separately and is never put into provider.json. */
internal fun providerPayload(conf: ProviderConfig): String = JSONObject()
    .put("base_url", conf.baseUrl)
    .put("model", conf.model)
    .put("wire_api", conf.wireApi)
    .put("key", conf.key)
    .put("keep_key", conf.keepKey)
    .put("models", JSONArray().apply {
        conf.models.forEach { m ->
            put(JSONObject()
                .put("id", m.id)
                .put("context_window", m.contextWindow)
                .put("max_tokens", m.maxTokens)
                .put("reasoning", m.reasoning)
                .put("thinking_levels", JSONArray().apply { m.thinkingLevels.forEach { put(it) } }))
        }
    })
    .toString()

/**
 * Saves the custom provider: JSON on stdin ({base_url, model, wire_api, key, keep_key, models}). One immutable
 * snapshot under `/root/.droid/providers/<id>/` gets provider.json (base_url, model, wire_api, models; never the key)
 * and, when there is a key, provider.key (both mode 600), then `/root/.droid/provider.current` is replaced atomically to
 * point at it; readers resolve the pointer and both files of one snapshot are consistent. A blank key keeps the saved
 * key when keep_key is true (same-origin edit) and removes it otherwise. Legacy files are migrated and removed on save.
 */
private val SAVE_PROVIDER = """
import json, os, shutil, sys, uuid
d = json.load(sys.stdin)
base = '/root/.droid'
os.makedirs(base, mode=0o700, exist_ok=True)
pointer = os.path.join(base, 'provider.current')
legacy_json = os.path.join(base, 'provider.json')
legacy_key = os.path.join(base, 'provider.key')
providers = os.path.join(base, 'providers')
def current_paths():
    try:
        with open(pointer) as f:
            gen = f.read().strip()
    except OSError:
        gen = ''
    if gen and all(c.isalnum() or c in '._-' for c in gen):
        j = os.path.join(providers, gen, 'provider.json')
        if os.path.isfile(j):
            return j, os.path.join(providers, gen, 'provider.key')
    return legacy_json, legacy_key
def read_json(path):
    try:
        with open(path) as f:
            o = json.load(f)
        return o if isinstance(o, dict) else {}
    except Exception:
        return {}
def read_key(path):
    try:
        with open(path) as f:
            return f.read().strip()
    except OSError:
        return ''
def write_file(path, text):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    os.fchmod(fd, 0o600)
    with os.fdopen(fd, 'w') as f:
        f.write(text)
cur_json, cur_key = current_paths()
old_gen = os.path.basename(os.path.dirname(cur_json)) if cur_json.startswith(providers + os.sep) else ''
old = read_json(cur_json)
old_key = read_key(cur_key)
conf = {k: v for k, v in old.items() if k not in ('key', 'models')}
models = d.get('models')
if isinstance(models, list) and models:
    for k in ('context_window', 'contextWindow', 'max_tokens', 'maxTokens'):
        conf.pop(k, None)
    conf['models'] = models
conf['base_url'] = d['base_url']
conf['model'] = d['model']
conf['wire_api'] = d.get('wire_api') or 'chat'
conf.pop('key', None)
os.makedirs(providers, mode=0o700, exist_ok=True)
gen = uuid.uuid4().hex
gen_dir = os.path.join(providers, gen)
os.makedirs(gen_dir, mode=0o700)
write_file(os.path.join(gen_dir, 'provider.json'), json.dumps(conf))
key = (d.get('key') or '').strip()
if not key and d.get('keep_key'):
    key = old_key
if key:
    write_file(os.path.join(gen_dir, 'provider.key'), key + '\n')
tmp_pointer = pointer + '.new'
write_file(tmp_pointer, gen + '\n')
os.replace(tmp_pointer, pointer)
for p in (legacy_json, legacy_key):
    try:
        os.remove(p)
    except OSError:
        pass
for name in os.listdir(providers):
    if name != gen and name != old_gen:
        try:
            shutil.rmtree(os.path.join(providers, name))
        except OSError:
            pass
""".trimIndent().replace("'", "\"")

/** Saves one API key into OpenCode's auth.json (mode 600): argv[1] is the provider, the key comes on stdin. */
private val SAVE_KEY = """
import json, os, sys
p = os.path.expanduser('~/.local/share/opencode/auth.json')
os.makedirs(os.path.dirname(p), exist_ok=True)
try:
    d = json.load(open(p))
except Exception:
    d = {}
key = sys.stdin.readline().strip()
if not key:
    sys.exit('Empty key')
d[sys.argv[1]] = {'type': 'api', 'key': key}
fd = os.open(p + '.new', os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
os.fchmod(fd, 0o600)
with os.fdopen(fd, 'w') as f:
    json.dump(d, f)
os.replace(p + '.new', p)
""".trimIndent().replace("'", "\"")

/** curl's exit codes for a network that failed it (couldn't resolve or connect, timed out, TLS, nothing or a broken reply). */
private val NETWORK_EXITS = setOf(6, 7, 28, 35, 52, 56)
private val NETWORK_LOG = Regex("""curl: \((?:6|7|28|35|52|56)\)|Download failed|temporary error \(try again later\)|Could not resolve host""")

/**
 * An install that failed: when its log says a download did (the Wi-Fi went, say), the owner hears that in plain words;
 * else [said]. The log's end goes under it, for a bug report.
 */
internal fun installFailed(said: String, code: Int, out: String): IOException {
    val network = code in NETWORK_EXITS || NETWORK_LOG.containsMatchIn(out.takeLast(4000))
    return IOException((if (network) str(R.string.setup_err_download_failed) else said) + "\n\n" + out.takeLast(1500))
}

/** install.sh's `step:` line ("update codex") as the owner reads it. */
internal fun installStep(step: String): String {
    val engine = step.substringAfter(' ', "").let { id -> Engine.entries.firstOrNull { it.id == id }?.label ?: id }
    return when (step.substringBefore(' ')) {
        "unpack" -> str(R.string.setup_step_unpacking)
        "packages" -> str(R.string.setup_step_packages)
        "update-claude" -> str(R.string.setup_step_updating_claude)
        "install-claude" -> str(R.string.setup_step_installing_claude)
        "update" -> str(R.string.setup_step_updating_engine, engine)
        "update-failed" -> str(R.string.setup_step_update_failed, engine)
        "background" -> str(R.string.setup_step_background)
        "done" -> str(R.string.setup_step_done)
        else -> step
    }
}
