package com.adetkov.droid

import android.app.UiModeManager
import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class ThemeMode(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

/** Codex's reasoning levels Droid offers ("" leaves the choice to the engine). */
internal val REASONING_LEVELS = listOf("", "minimal", "low", "medium", "high", "xhigh")

/** Pi's thinking levels Droid offers ("" leaves the choice to Pi). */
internal val PI_REASONING_LEVELS = listOf("", "off", "minimal", "low", "medium", "high", "xhigh", "max")

/** The reasoning levels [e] accepts: Codex's list, Pi's full range, or only "" (the default) for the others. */
internal fun reasoningLevels(e: Engine): List<String> = when (e) {
    Engine.CODEX -> REASONING_LEVELS
    Engine.PI -> PI_REASONING_LEVELS
    else -> listOf("")
}

/** Pi's thinking levels for [model] (its provider model's thinking levels, with "" first); the full range when unknown. */
internal fun piLevelsFor(model: ProviderModel?): List<String> {
    val allowed = model?.thinkingLevels?.filter { it in THINKING_LEVELS }?.takeIf { it.isNotEmpty() } ?: THINKING_LEVELS
    return PI_REASONING_LEVELS.filter { it.isEmpty() || it in allowed }
}

/** The API types a custom OpenAI-compatible provider may speak: Chat Completions (the default) or Responses. */
internal const val WIRE_CHAT = "chat"
internal const val WIRE_RESPONSES = "responses"
internal val WIRE_APIS = setOf(WIRE_CHAT, WIRE_RESPONSES)

/** A reasoning model's thinking levels, in order: the provider form's chips and what droid-engine understands. */
internal val THINKING_LEVELS = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")

/** A custom provider's defaults when a model or an older provider.json doesn't name limits. */
internal const val DEFAULT_CONTEXT_WINDOW = 128000
internal const val DEFAULT_MAX_TOKENS = 16384
internal const val MAX_CONTEXT_WINDOW = 10_000_000
internal const val MAX_MAX_TOKENS = 1_000_000

/** One model a custom provider serves: its [id], limits (0 when unknown; the defaults apply), and whether/how it thinks. */
data class ProviderModel(
    val id: String,
    val contextWindow: Int = 0,
    val maxTokens: Int = 0,
    val reasoning: Boolean = true,
    val thinkingLevels: List<String> = THINKING_LEVELS,
)

/** A custom OpenAI-compatible provider saved for Codex and Pi, as the UI shows it (the files are in Droid's Linux). */
data class ProviderPrefs(
    val set: Boolean = false,
    val url: String = "",
    val model: String = "",
    val wireApi: String = WIRE_CHAT,
    val models: List<ProviderModel> = emptyList(),
)

/** Whether [current] (a Codex/Pi model choice) came from the custom provider [cleared] that is being removed. */
internal fun staleProviderModel(cleared: ProviderPrefs, current: String): Boolean {
    if (current.isEmpty()) return false
    if (cleared.set || current == cleared.model || cleared.models.any { it.id == current }) return true
    // The record came only from the Linux status (it names no model): whatever model was picked came from that provider.
    return cleared.url.isEmpty() && cleared.model.isEmpty() && cleared.models.isEmpty()
}

/** The provider's models as stored in prefs: a JSON array of {id, context_window, max_tokens, reasoning, thinking_levels}. */
internal fun providerModelsJson(models: List<ProviderModel>): String = JSONArray().apply {
    models.forEach { m ->
        put(JSONObject()
            .put("id", m.id)
            .put("context_window", m.contextWindow)
            .put("max_tokens", m.maxTokens)
            .put("reasoning", m.reasoning)
            .put("thinking_levels", JSONArray().apply { m.thinkingLevels.forEach { put(it) } }))
    }
}.toString()

/** [providerModelsJson]'s inverse; a missing or malformed value is no models. */
internal fun parseProviderModels(json: String?): List<ProviderModel> {
    if (json.isNullOrBlank()) return emptyList()
    return runCatching {
        val a = JSONArray(json)
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val id = (o.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val levels = o.optJSONArray("thinking_levels")?.let { arr ->
                (0 until arr.length()).mapNotNull { j -> (arr.opt(j) as? String)?.takeIf { it in THINKING_LEVELS } }
            }?.takeIf { it.isNotEmpty() } ?: THINKING_LEVELS
            ProviderModel(
                id,
                o.optInt("context_window", 0).coerceAtLeast(0),
                o.optInt("max_tokens", 0).coerceAtLeast(0),
                if (o.has("reasoning")) o.optBoolean("reasoning", true) else true,
                levels,
            )
        }.distinctBy { it.id }
    }.getOrDefault(emptyList())
}

/** The user's settings. Each one is a flow the UI watches; setters persist at once. */
class Prefs(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("prefs", 0)

    val theme = MutableStateFlow(runCatching { ThemeMode.valueOf(sp.getString("theme", null)!!) }.getOrDefault(ThemeMode.SYSTEM))
    /** The engine new chats use; a chat keeps the engine it started with. Pi by default (see [Engine.of]). */
    val engine = MutableStateFlow(Engine.of(sp.getString("engine", null)))
    /** Whether an engine was explicitly saved; false means [engine] is only the default Pi. */
    val engineChosen get() = sp.contains("engine")
    /** The model chosen for each engine ("" = the engine's default). Claude's keeps the old `model` key. */
    val models = MutableStateFlow(Engine.entries.associateWith { e ->
        sp.getString(modelKey(e), "").orEmpty().takeIf(e::validModel).orEmpty()
    })
    /** How hard each engine thinks ("" = its default): Codex's levels, or Pi's full range (stored as reasoning_<id>). */
    val reasoning = MutableStateFlow(Engine.entries.associateWith { e ->
        val levels = reasoningLevels(e)
        if (levels.size > 1) sp.getString("reasoning_${e.id}", "").orEmpty().takeIf { it in levels }.orEmpty() else ""
    })
    /** The custom OpenAI-compatible provider saved for Codex and Pi, as the UI knows it (Setup writes the files in the Linux). */
    val provider = MutableStateFlow(ProviderPrefs(
        sp.getBoolean("provider_set", false),
        sp.getString("provider_url", "").orEmpty(),
        sp.getString("provider_model", "").orEmpty(),
        sp.getString("provider_wire_api", WIRE_CHAT).orEmpty().takeIf { it in WIRE_APIS } ?: WIRE_CHAT,
        parseProviderModels(sp.getString("provider_models", null)),
    ))
    /** Read the answer aloud when the request was spoken. */
    val speakReplies = MutableStateFlow(sp.getBoolean("speak", false))
    /** Dash makes the home page each day: the owner's day at a glance (see [HomeDay]). */
    val homePage = MutableStateFlow(sp.getBoolean("home_page", false))  // off until the owner turns it on
    /** With root, the agent can't create, delete or replace files in Android's /dev (see enter.sh); on unless the owner turns it off. */
    val protectDev = MutableStateFlow(sp.getBoolean("protect_dev", true))
    /** The chat Dash makes it in, and when he was last asked to. */
    var homeChat: String?
        get() = sp.getString("home_chat", null)
        set(v) = sp.edit { putString("home_chat", v) }
    var homeAsked: Long
        get() = sp.getLong("home_asked", 0)
        set(v) = sp.edit { putLong("home_asked", v) }

    /**
     * Chats the owner set aside from home ("Not now"), each with the time of its last message then: a new message
     * brings it back.
     */
    val notNow = MutableStateFlow(sp.getStringSet("not_now", emptySet()).orEmpty().mapNotNull { e ->
        e.substringBeforeLast(':', "").takeIf { it.isNotEmpty() }?.let { it to (e.substringAfterLast(':').toLongOrNull() ?: 0L) }
    }.toMap())
    fun setNotNow(conv: String, lastAt: Long) {
        val m = (notNow.value + (conv to lastAt)).entries.sortedByDescending { it.value }.take(200).associate { it.key to it.value }
        notNow.value = m
        sp.edit { putStringSet("not_now", m.map { "${it.key}:${it.value}" }.toSet()) }
    }

    /** Takes a Not now back (Undo): the chat needs the owner again, if it did. */
    fun clearNotNow(conv: String) {
        val m = notNow.value - conv
        notNow.value = m
        sp.edit { putStringSet("not_now", m.map { "${it.key}:${it.value}" }.toSet()) }
    }
    fun setTheme(v: ThemeMode) { theme.value = v; sp.edit { putString("theme", v.name) }; applyTheme() }
    /** Tells Android too, so its splash and window behind Droid match from the first frame (API 31+). */
    fun applyTheme() {
        ctx.getSystemService(UiModeManager::class.java).setApplicationNightMode(when (theme.value) {
            ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO; ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO; ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
        })
    }
    fun setEngine(v: Engine) { engine.value = v; sp.edit { putString("engine", v.id) } }
    fun setModel(e: Engine, v: String) {
        if (!e.validModel(v)) return
        models.value = models.value + (e to v); sp.edit { putString(modelKey(e), v) }
    }
    fun model(e: Engine) = models.value[e].orEmpty()
    fun setReasoning(e: Engine, v: String) {
        if (v !in reasoningLevels(e)) return
        reasoning.value = reasoning.value + (e to v)
        sp.edit { putString("reasoning_${e.id}", v) }
    }
    /** Codex's reasoning level (the original single-engine setter). */
    fun setReasoning(v: String) = setReasoning(Engine.CODEX, v)
    /** The reasoning level for [e]: Codex's, Pi's, or "" for any other engine. */
    fun reasoningFor(e: Engine) = reasoning.value[e].orEmpty()
    fun setProvider(url: String, model: String, wireApi: String = WIRE_CHAT, models: List<ProviderModel> = emptyList()) {
        val wire = wireApi.takeIf { it in WIRE_APIS } ?: WIRE_CHAT
        val list = models.filter { it.id.isNotBlank() }.distinctBy { it.id }
        provider.value = ProviderPrefs(true, url, model, wire, list)
        sp.edit {
            putBoolean("provider_set", true); putString("provider_url", url); putString("provider_model", model)
            putString("provider_wire_api", wire); putString("provider_models", providerModelsJson(list))
        }
    }
    fun clearProvider() {
        val cleared = provider.value
        provider.value = ProviderPrefs()
        sp.edit { remove("provider_set"); remove("provider_url"); remove("provider_model"); remove("provider_wire_api"); remove("provider_models") }
        // A model the custom provider set (or any of its models) is no model for Codex's or Pi's own sign-in.
        for (e in listOf(Engine.CODEX, Engine.PI)) if (staleProviderModel(cleared, model(e))) setModel(e, "")
    }
    /** Each engine's own commands, as its runs last listed them ("compact", "context"…): what typing "/" offers. */
    val commands = MutableStateFlow(Engine.entries.associateWith { e ->
        sp.getString("commands_${e.id}", null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()
    })
    fun commands(e: Engine) = commands.value[e].orEmpty()
    fun setCommands(e: Engine, names: List<String>) {
        if (names == commands(e)) return
        commands.value = commands.value + (e to names); sp.edit { putString("commands_${e.id}", names.joinToString("\n")) }
    }
    private fun modelKey(e: Engine) = if (e == Engine.CLAUDE) "model" else "model_${e.id}"
    fun setSpeakReplies(v: Boolean) { speakReplies.value = v; sp.edit { putBoolean("speak", v) } }
    fun setHomePage(v: Boolean) { homePage.value = v; sp.edit { putBoolean("home_page", v) } }
    fun setProtectDev(v: Boolean) { protectDev.value = v; sp.edit { putBoolean("protect_dev", v) } }
}
