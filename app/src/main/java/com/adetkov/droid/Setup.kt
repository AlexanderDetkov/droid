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
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

private const val ALPINE = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases"
private const val SHERPA = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
/** Settings.Secure.ASSIST_SCREENSHOT_ENABLED and ASSIST_STRUCTURE_ENABLED, which are hidden. */
private const val SCREENSHOTS = "assist_screenshot_enabled"
private const val SCREEN_TEXT = "assist_structure_enabled"
/** Remove's exit code when something is mounted under the Linux (rm and su exit with others). */
private const val MOUNTED = 3
/** The agents besides Claude Code, whose checks fill [SetupState.others]. */
private val OTHERS = Engine.entries - Engine.CLAUDE

/**
 * An engine besides Claude Code: installed in the chroot, usable (signed in, or needing no sign-in), and what its check
 * said: Codex's own [line] ("Logged in using ChatGPT"), the Google account Antigravity is signed in to, or how many
 * provider [keys] OpenCode has. [models]: those Antigravity offers that account.
 */
data class EngineStatus(val installed: Boolean = false, val signedIn: Boolean = false, val line: String? = null, val keys: Int? = null,
                        val models: List<AgyModel> = emptyList()) {
    /** What the UI says of it, in the owner's language. */
    val detail: String get() = when {
        !installed -> str(R.string.setup_engine_not_installed)
        !signedIn -> str(R.string.setup_engine_sign_in_needed)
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
    /** The Linux environment, without the agents: each is added when picked (see [Setup.installEngine]). */
    val installed: Boolean = false,
    /** Claude Code is installed in it. */
    val claude: Boolean = false,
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
    /** The agent that sign-in is for, when it's one that opens the browser (see [Setup.browserSignIn]). */
    val signInEngine: Engine? = null,
    /** The last failure, with the end of its output. */
    val error: String? = null,
    /** The signed-in Claude account and its plan (e.g. "max"), when known. */
    val email: String? = null,
    val plan: String? = null,
    /** The engine new chats use (from Settings), whose sign-in decides [ready]. */
    val engine: Engine = Engine.CLAUDE,
    /** The agents besides Claude Code, once checked. */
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
    /** Whether agent [e] is installed in the Linux. */
    fun has(e: Engine) = if (e == Engine.CLAUDE) claude else others[e]?.installed == true
    /** Whether agent [e] can take a chat: installed and signed in (or, OpenCode, needing no sign-in). */
    fun usable(e: Engine) = has(e) && if (e == Engine.CLAUDE) signedIn else others[e]?.signedIn == true
    /** The email of the account agent [e] is signed in to, when known. */
    fun email(e: Engine) = if (e == Engine.CLAUDE) email else others[e]?.line?.takeIf { '@' in it }
    /** The agent for new chats: the one picked in Settings, or else the first that can take one (say OpenCode's free
     *  models, for someone without a Claude account). */
    val readyEngine: Engine? get() = engine.takeIf(::usable) ?: Engine.entries.firstOrNull(::usable)
    /**
     * The agent for a new chat, [picked] being the one picked in Settings: that one, unless a check found that it can't
     * take a chat and another can. Until a check has reached the Linux, what is known may be out of date: the pick stands.
     */
    fun engineFor(picked: Engine) = if (!linuxChecked || usable(picked)) picked else Engine.entries.firstOrNull(::usable) ?: picked
    /** Droid can run commands in Android: root, or its helper. */
    val connected get() = if (access == Access.ROOT) root else helper
    val ready get() = isEmulator || (connected && installed && readyEngine != null)
}

/**
 * First-run setup, all from the app: access to Android (root, or Wireless debugging), the Linux environment (Alpine and
 * the tools agents use, by install.sh), the agent picked (by droid-install-engine) and its sign-in, the voice models and the assistant role. Each step can be re-run;
 * [refresh] reads what is in place.
 */
/** How long what a full check found of the agents' sign-in stands at a process start (see Setup.refreshOnStart). */
private const val FULL_CHECK_EVERY = 60 * 60_000L
/** Setup's pref: [Setup.displayKey] when a hidden display last started. */
private const val DISPLAY_WORKS = "displayWorks"
private const val CHECK_MAC = "02:00:01:00:00:01"

class Setup(private val app: DroidApp) {
    private val prefs = app.getSharedPreferences("setup", 0)
    /** Decided at the first check and changed only by the owner, so a moment without `su` never moves a rooted phone. */
    private val savedAccess get() = prefs.getString("access", null)?.let { a -> Access.entries.firstOrNull { it.name == a } }
    /** Until a check reaches Android, what the last one that did found. */
    val state = MutableStateFlow(SetupState(
        access = savedAccess ?: Access.ROOT, installed = prefs.getBoolean("installed", false), signedIn = prefs.getBoolean("signedIn", false),
        claude = prefs.getBoolean("claude", prefs.getBoolean("installed", false)),  // (until 0.13 the Linux always had it)
        email = prefs.getString("email", null), plan = prefs.getString("plan", null), engine = app.prefs.engine.value, voice = app.speech.installed,
        others = OTHERS.filter { prefs.contains("${it.id}.installed") }.associateWith {
            EngineStatus(prefs.getBoolean("${it.id}.installed", false), prefs.getBoolean("${it.id}.signedIn", false),
                prefs.getString("${it.id}.line", null), prefs.getInt("${it.id}.keys", -1).takeIf { k -> k >= 0 },
                AgyModel.parse(prefs.getString("${it.id}.models", null).orEmpty()))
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
    fun useEngine(e: Engine) { if (app.prefs.engine.value != e) { app.prefs.setEngine(e); state.update { it.copy(engine = e) } } }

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
        if (status == null) refresh()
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

    /** Starts Droid's helper now (phones without root), e.g. after the phone restarted while away from Wi-Fi. */
    fun startHelper() = step(R.string.setup_busy_helper) { check(ask = true) }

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
                putBoolean("ready", false); putBoolean("installed", false); putBoolean("claude", false); putBoolean("signedIn", false); remove("email"); remove("plan")
                putOthers(emptyMap())
            }
            state.update { SetupState(access = a, busy = it.busy, engine = app.prefs.engine.value) }
        }
        check()
    }

    /**
     * Installs or updates the Linux environment and updates the agents in it; the first time this downloads Alpine and
     * its packages (~30 MB), and no agent: [installEngine] adds the one picked.
     */
    fun install() = step(R.string.setup_busy_checking) {
        val h = host
        var tarball: File? = null
        if (run("test -x ${h.rootfs}/bin/busybox").code != 0) {
            busy(R.string.setup_busy_alpine)
            tarball = File(scratch(), "alpine.tar.gz").also { downloadAlpine(it) }
        }
        val src = unpackAssets()
        File(src, "resolv.conf").apply { writeText(resolvConf(networkDns(app), readText())) }
        try {
            val r = run("sh ${src.path}/install.sh ${src.path} ${app.packageName} '${app.applicationInfo.sourceDir}' ${tarball?.path.orEmpty()}",
                onLine = follow(str(R.string.setup_busy_checking)))
            if (r.code != 0) throw installFailed(str(R.string.setup_err_setup_failed, r.code), r.code, r.out)
        } finally {
            tarball?.delete()
        }
        prefs.edit { remove("removed"); putBoolean("installed", true) }
        inPlace { it.copy(installed = true, linux = true) }
        check()
    }

    /** Claude's sign-in. The page it prints is for signing in elsewhere: it shows a code, which [submitCode] passes on. */
    fun signIn(console: Boolean) = browserSignIn(Engine.CLAUDE, "claude auth login${if (console) " --console" else ""}")

    /**
     * Gemini's sign-in, with a Google account. The page it prints is the one it opened, for opening again. Google's build
     * for Android opens it with Termux's command for that, not with `$BROWSER`.
     */
    fun signInAgy() = browserSignIn(Engine.AGY, "sh -c 'ln -sf droid-browser /usr/local/bin/termux-open-url && exec agy login'")

    /**
     * Starts [login], agent [e]'s own sign-in. It opens its page in the phone's browser through droid-browser, and
     * signing in there comes back to it on localhost by itself. It also prints a page, which goes to
     * [SetupState.signInUrl].
     */
    private fun browserSignIn(e: Engine, login: String) = step(R.string.setup_busy_sign_in) {
        if (!state.value.has(e)) { addEngine(e); check(full = false); busy(R.string.setup_busy_sign_in) }  // added when it's wanted
        putBin(unpackAssets(), "droid-browser")  // an install from before it had one gets it now
        val p = host.exec("${host.base}/enter.sh BROWSER=/usr/local/bin/droid-browser $login")
        signIn = p
        signInCancelled = false
        val out = StringBuilder()
        val code = try {
            // The page's URL comes first; the process then waits for the code on stdin.
            p.inputStream.bufferedReader().forEachLine { line ->
                out.appendLine(line)
                Regex("https://\\S+").find(line)?.let { m -> state.update { it.copy(signInUrl = m.value, signInEngine = e, busy = null) } }
            }
            p.waitFor()
        } catch (e: IOException) {
            if (signInCancelled) 0 else throw e  // Cancel closes the stream under the reader
        } finally {
            p.destroy()
            signIn = null
            state.update { it.copy(signInUrl = null, signInEngine = null) }
        }
        if (codeRefused) { codeRefused = false; throw IOException(str(R.string.setup_err_code_refused)) }
        if (code != 0 && !signInCancelled) throw out.lines().lastOrNull { it.isNotBlank() }?.substringAfter("> ")?.removePrefix("Error: ")?.let(::IOException) ?: IOException(str(R.string.setup_err_sign_in_failed))
        check()
        if (code == 0 && state.value.usable(e)) comeBack()  // from the browser, where signing in finished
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

    /** Saves an API key for an OpenCode provider (e.g. "anthropic", "openai", "google", "openrouter") in its auth.json. */
    fun openCodeKey(provider: String, key: String) = step(R.string.setup_busy_saving_key) {
        val id = provider.trim().lowercase()
        if (!Regex("[a-z0-9][a-z0-9._-]{0,40}").matches(id)) throw IOException(str(R.string.setup_err_provider_id))
        val r = run("${host.base}/enter.sh python3 -I -c '$SAVE_KEY' $id", stdin = key.trim() + "\n")
        if (r.code != 0) throw r.out.lines().lastOrNull { it.isNotBlank() }?.let(::IOException) ?: IOException(str(R.string.setup_err_key_not_saved))
        check()
    }

    /** Installs or updates one engine, the one the owner picked, and only that: not a whole Update. */
    fun installEngine(e: Engine) = step(R.string.setup_busy_installing, e.label) { addEngine(e); check() }

    /**
     * Adds or updates agent [e], from its maker (droid-install-engine). That script goes in first, as this app has it.
     */
    private fun addEngine(e: Engine) {
        val first = str(R.string.setup_busy_installing, e.label)
        busy(first)
        val src = unpackAssets()
        putBin(src, "enter.sh", host.base, from = "")  // an older one can't run Antigravity
        putBin(src, "droid-install-engine")
        putBin(src, "lock.sh", "${host.rootfs}/usr/local/lib/droid", from = "", mode = "644")
        val r = run("${host.base}/enter.sh droid-install-engine ${e.id}", onLine = follow(first))
        if (r.code != 0) throw installFailed(str(R.string.setup_err_install_failed, e.label, r.code), r.code, r.out)
        inPlace {
            if (e == Engine.CLAUDE) it.copy(claude = true) else it.copy(others = it.others + (e to (it.others[e] ?: EngineStatus()).copy(installed = true)))
        }
    }

    /** Puts this app's [from]/[name] from [src] into [dir], by rename as install.sh does, for a step that needs it before the next Update. */
    private fun putBin(src: File, name: String, dir: String = "${host.rootfs}/usr/local/bin", from: String = "bin/", mode: String = "755") {
        val r = run("mkdir -p $dir && cp ${src.path}/$from$name $dir/$name.new && chmod $mode $dir/$name.new && mv $dir/$name.new $dir/$name")
        if (r.code != 0) throw IOException(str(R.string.setup_err_update_failed, name, r.code) + "\n\n" + r.out.takeLast(1500))
    }

    /** Shows a setup script's `step:` and `progress:` lines (lock.sh) as they come; [first], what it's doing until it says. */
    private fun follow(first: String): (String) -> Unit {
        var now = first
        return { line ->
            when {
                line.startsWith("step: ") -> { now = installStep(line.removePrefix("step: ")); busy(now) }
                line.startsWith("progress: ") -> line.removePrefix("progress: ").trim().toIntOrNull()?.let { busy(str(R.string.setup_progress_so_far, now, it)) }
            }
        }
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
            // its code, and Claude Code and Antigravity keep waiting for the browser on localhost.
            run("pkill -f '[c]odex login --device-auth'; pkill -f '[c]laude auth login'; pkill -f '[a]gy login'")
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
            for ((cmd, label) in (if (s.claude) listOf("claude" to Engine.CLAUDE.label) else emptyList()) + s.others.keys.map { it.id to it.label }) {
                val r = run("${host.base}/enter.sh sh -c '$cmd --version 2>/dev/null'")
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

    private fun checkEngines(installed: Boolean): Map<Engine, EngineStatus> {
        if (!installed) return emptyMap()
        val bin = "${host.rootfs}/root/.local/bin"
        val last = state.value.others
        val out = HashMap<Engine, EngineStatus>()
        // Which are there, in one command (each is another `su` with root, and Magisk tells the owner of every one)
        val there = probe("cd $bin && for e in ${OTHERS.joinToString(" ") { it.id }}; do [ -x \$e ] && echo \$e; done; true")
        if (there.code != 0) return last  // no answer (the helper, say): what the last check found stands
        for (e in OTHERS) if (e.id in there.out.lines()) {
            out[e] = if (e != Engine.OPENCODE) {
                // (with no network `agy models` would wait: the models it last gave stand)
                val r = probe("${host.base}/enter.sh " + if (e == Engine.AGY) "sh -c 'agy login --status && { timeout 5 agy models || true; }'" else "codex login status")
                val said = stripAnsi(r.out)
                // Only the agent saying so is a sign-out; a check that failed otherwise keeps what the last one found.
                if (r.code == 0 && e == Engine.AGY) EngineStatus(true, true, googleAccount(said), models = AgyModel.parse(said).ifEmpty { last[e]?.models.orEmpty() })
                else if (r.code == 0) EngineStatus(true, true, said.lines().firstOrNull { it.isNotBlank() }?.trim())
                else last[e]?.takeIf { !Regex("not (logged|signed) in", RegexOption.IGNORE_CASE).containsMatchIn(said) } ?: EngineStatus(true)
            } else {
                // OpenCode runs on its free models with no key, so it's usable either way; keys add providers.
                val n = Regex("(\\d+) credential").find(stripAnsi(probe("${host.base}/enter.sh opencode auth list").out))?.groupValues?.get(1)?.toIntOrNull() ?: 0
                EngineStatus(true, true, keys = n)
            }
        }
        return out
    }

    /** One check at a time, so an older one never overwrites a newer answer. */
    private val checking = Any()

    /**
     * What a step has just put in place, known even if the check after it can't tell. Once a check under way is over: it
     * may have looked before this was there, and would say it isn't.
     */
    private fun inPlace(change: (SetupState) -> SetupState) = synchronized(checking) { state.update(change) }

    /**
     * Reads what is in place. [ask]: the owner tapped Start, so starting the helper may ask them (see [AdbHelper.ensure]).
     * [display]: start a hidden display to see that it works, which otherwise happens only once per Droid and Android.
     */
    private fun check(ask: Boolean = false, full: Boolean = true, display: Boolean = false): Unit = synchronized(checking) {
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
            app.adb.ensure(update = true, ask = ask); true  // (one from before an app update is replaced once it's idle)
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
                engine = app.prefs.engine.value)
        }
        // Out of reach for now: what the last check found in the Linux stands (see [needed]).
        if (!connected) return state.update(reached)
        val fs = host.rootfs
        // install.sh's mark that the Linux is all there, and Claude Code, a link into the rootfs's own /root
        val found = probe("[ -e $fs/etc/droid-installed ] && [ -x $fs/bin/busybox ] && echo linux; [ -L $fs/root/.local/bin/claude ] && echo claude; true")
        if (found.code != 0) return state.update(reached)  // gone out of reach after all (the helper stopped, say)
        // Some makers' phones (Xiaomi's, OPPO's) refuse input from adb until a switch in Developer options is on, which
        // would leave the agent able to see the hidden screen but not tap it. A key no app handles shows whether they do.
        val inputBlocked = inputRefused(probe("input keyevent 0").out)
        val claude = "claude" in found.out.lines()
        val installed = "linux" in found.out.lines() || claude  // (installs from before 0.13 have no mark, and always had Claude Code)
        val linux = installed || probe("test -e ${host.rootfs} -o -e ${host.rootfs}.new").code == 0
        val status = if (!claude || !full) null else authStatus(probe("${host.base}/enter.sh claude auth status --json").out)
        // No answer at all (the command itself failed): what the last check found stands, as when Android is out of reach.
        val last = state.value
        val kept = claude && status == null
        val signedIn = if (kept) last.signedIn else status?.optBoolean("loggedIn") == true
        // optString gives "null" for a JSON null, which `claude auth status` reports before it has the account's profile.
        fun field(name: String) = status?.takeIf { signedIn && !it.isNull(name) }?.optString(name)?.takeIf { it.isNotBlank() }
        val email = if (kept) last.email else field("email")
        val plan = if (kept) last.plan else field("subscriptionType")
        val others = if (full) checkEngines(installed) else last.others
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
            reached(it).copy(installed = installed, claude = claude, linux = linux, signedIn = signedIn, screenshots = screenshots, email = email, plan = plan,
                others = others, inputBlocked = inputBlocked, displayError = displayError, linuxChecked = true)
        }
        prefs.edit {
            putBoolean("ready", state.value.ready); putBoolean("installed", installed); putBoolean("claude", claude); putBoolean("signedIn", signedIn)
            putString("email", email); putString("plan", plan)
            putOthers(others)
            if (full) putLong("fullCheckAt", System.currentTimeMillis())
        }
    }

    /** Keeps what a check found of the other agents for the next process, which needs it before its first check. */
    private fun SharedPreferences.Editor.putOthers(others: Map<Engine, EngineStatus>) = OTHERS.forEach { e ->
        val s = others[e]
        listOf("installed", "signedIn", "line", "keys", "models", "detail").forEach { remove("${e.id}.$it") }  // ("detail": English, from before)
        if (s != null) {
            putBoolean("${e.id}.installed", s.installed); putBoolean("${e.id}.signedIn", s.signedIn)
            s.line?.let { putString("${e.id}.line", it) }; s.keys?.let { putInt("${e.id}.keys", it) }
            if (s.models.isNotEmpty()) putString("${e.id}.models", AgyModel.text(s.models))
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
        // Downloaded beside it and renamed over it: an install the app started before it was closed may still be
        // unpacking the last one, and keeps reading that.
        val part = File(to.path + ".part")
        if (download("$ALPINE/$arch/$file", part, str(R.string.setup_busy_alpine)) != sha256 || !part.renameTo(to)) {
            part.delete()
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
        } catch (e: IOException) {  // the Wi-Fi went, say: in plain words, with Java's under them for a bug report
            if (e is SocketException || e is UnknownHostException || e is SocketTimeoutException || e is SSLException)
                throw IOException(str(R.string.setup_err_download_failed) + "\n\n" + e, e)
            throw e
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

/** The account in `agy login --status`'s output: "Signed in as you@gmail.com (Google OAuth)." */
internal fun googleAccount(output: String) = Regex("""Signed in as (\S+@\S+)""").find(output)?.groupValues?.get(1)

/** The page and one-time code from `codex login --device-auth`'s output (either may still be missing while it prints). */
internal fun parseDeviceAuth(output: String): Pair<String?, String?> {
    val text = stripAnsi(output)
    val url = Regex("https://\\S+").find(text)?.value
    // The code is printed on its own line, after the page's link: letters and digits in groups, e.g. ABCD-12345.
    val code = Regex("(?m)^\\s*([A-Z0-9]{4,}-[A-Z0-9]{4,})\\s*$").find(text)?.groupValues?.get(1)
    return url to code
}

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
with os.fdopen(fd, 'w') as f:
    json.dump(d, f)
os.replace(p + '.new', p)
""".trimIndent().replace("'", "\"")

/** curl's exit codes for a network that failed it (couldn't resolve or connect, timed out, TLS, nothing or a broken reply). */
private val NETWORK_EXITS = setOf(6, 7, 16, 18, 28, 35, 52, 55, 56, 92)
private val NETWORK_LOG = Regex("""curl: \((?:6|7|16|18|28|35|52|55|56|92)\)|Download failed|(?:temporary|transient) error|Could not resolve host""")

/**
 * An install that failed: when its log says a download did (the Wi-Fi went, say), the owner hears that in plain words;
 * else [said]. The log's end goes under it, for a bug report.
 */
internal fun installFailed(said: String, code: Int, out: String): IOException {
    val log = out.lines().filterNot { it.startsWith("step: ") || it.startsWith("progress: ") }.joinToString("\n").trim()
    val why = when {
        "step: stuck" in out -> str(R.string.setup_err_stuck)  // lock.sh gave up on an earlier setup
        code in NETWORK_EXITS || NETWORK_LOG.containsMatchIn(log.takeLast(4000)) -> str(R.string.setup_err_download_failed)
        else -> said
    }
    return IOException(why + "\n\n" + log.takeLast(1500))
}

/** install.sh's `step:` line ("update codex") as the owner reads it. */
internal fun installStep(step: String): String {
    val engine = step.substringAfter(' ', "").let { id -> Engine.entries.firstOrNull { it.id == id }?.label ?: id }
    return when (step.substringBefore(' ')) {
        "waiting" -> str(R.string.setup_step_waiting)
        "unpack" -> str(R.string.setup_step_unpacking)
        "packages" -> str(R.string.setup_step_packages)
        "install" -> str(R.string.setup_busy_installing, engine)
        "update" -> str(R.string.setup_step_updating_engine, engine)
        "update-failed" -> str(R.string.setup_step_update_failed, engine)
        "background" -> str(R.string.setup_step_background)
        "done" -> str(R.string.setup_step_done)
        else -> step
    }
}
