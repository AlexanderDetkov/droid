package com.adetkov.droid

import androidx.annotation.StringRes

/**
 * A model choice: [alias] is passed to the engine as `--model` ("" lets the engine choose). Its words are string
 * resources ([labelRes], [detailRes]), made into [label] and [detail] when shown; a model with no [labelRes] (one typed
 * in) is shown by its [name], or its alias.
 */
class Model(val alias: String, @StringRes val labelRes: Int = 0, @StringRes val detailRes: Int = 0, val name: String = alias) {
    val label: String get() = if (labelRes == 0) name else str(labelRes)
    val detail: String? get() = if (detailRes == 0) null else str(detailRes)
}

/** A model Antigravity offers ("Gemini Neon"), and how hard it thinks, for those that come in several [level]s. */
data class AgyModel(val id: String, val name: String, val level: String?) {
    companion object {
        /** The levels ids end in, from the least thinking to the most. */
        val LEVELS = listOf("low", "medium", "high", "xhigh")

        /** Reads `agy models`: "gemini-4-neon-high", a tab, "Gemini Neon (High)". */
        fun parse(output: String): List<AgyModel> = output.lines().map { it.trim().split('\t') }.filter { it.size == 2 && it[0].matches(Engine.MODEL_NAME) }.map { (id, name) ->
            val level = id.substringAfterLast('-').takeIf { it in LEVELS }
            AgyModel(id, if (level == null) name else name.substringBeforeLast(" ("), level)
        }

        /** [models] as `agy models` prints them, for [parse]. */
        fun text(models: List<AgyModel>) = models.joinToString("\n") { "${it.id}\t${it.name}${if (it.level == null) "" else " (${it.level})"}" }

        /**
         * The models to pick from: each once, at the level of the one picked now ([id]) where it has that, or at high.
         * Not the Claude models Antigravity has too: a Google plan has very little use of them, and Claude is an AI of its own here.
         */
        fun choices(all: List<AgyModel>, id: String): List<Model> {
            val level = all.firstOrNull { it.id == id }?.level
            return all.filterNot { it.id.startsWith("claude-") }.groupBy { it.name }.map { (name, m) ->
                Model((m.firstOrNull { it.level == level } ?: m.firstOrNull { it.level == "high" } ?: m[0]).id, name = name)
            }
        }

        /** The levels the model [id] comes in, least thinking first. */
        fun levels(all: List<AgyModel>, id: String): List<AgyModel> {
            val name = all.firstOrNull { it.id == id }?.name
            return all.filter { it.name == name && it.level != null }.sortedBy { LEVELS.indexOf(it.level) }
        }
    }
}

/**
 * An agent engine Droid can run. Every engine runs inside phone-agent and speaks Claude Code's stream-json to the app
 * (all but Claude Code through the droid-engine adapter), so the rest of the app doesn't care which one it is.
 * [sessionId] is what the engine's session ids look like; [custom]: the model is free text (provider/model names change
 * too often to list), with [models] as shortcuts.
 */
enum class Engine(val id: String, val label: String, val models: List<Model>, val sessionId: Regex, val custom: Boolean = false) {
    CLAUDE("claude", "Claude Code", listOf(
        // Named for what they're like; the model's own name follows, for those who know it
        Model("", R.string.setup_model_default, R.string.setup_model_claude_default),
        Model("opus", R.string.setup_model_smartest, R.string.setup_model_opus),
        Model("sonnet", R.string.setup_model_balanced, R.string.setup_model_sonnet),
        Model("haiku", R.string.setup_model_fastest, R.string.setup_model_haiku),
    ), Regex("[0-9a-fA-F-]{36}")),
    CODEX("codex", "Codex", listOf(Model("", R.string.setup_model_default, R.string.setup_model_codex_default)),
        Regex("[0-9a-fA-F-]{36}"), custom = true),
    // Through Antigravity, Google's agent, which lists its other models itself (see [AgyModel])
    AGY("agy", "Gemini", listOf(Model("", R.string.setup_model_default, R.string.setup_model_agy_default)),
        Regex("[0-9a-fA-F-]{36}"), custom = true),
    OPENCODE("opencode", "OpenCode", listOf(Model("", R.string.setup_model_default, R.string.setup_model_opencode_default)),
        Regex("ses_[A-Za-z0-9]{10,40}"), custom = true);  // its default is picked each run (droid-engine)

    /** The model entry for [alias]; an unlisted alias of a [custom] engine is shown as itself. */
    fun model(alias: String): Model = models.firstOrNull { it.alias == alias } ?: if (custom && alias.matches(MODEL_NAME)) Model(alias, 0, R.string.setup_model_custom) else models[0]

    fun validModel(alias: String) = alias.isEmpty() || models.any { it.alias == alias } || (custom && alias.matches(MODEL_NAME))

    companion object {
        /** Model ids as engines write them: `opus`, `gpt-5.1-codex`, `anthropic/claude-sonnet-4-5`, `ollama/qwen3:30b`. */
        val MODEL_NAME = Regex("[A-Za-z0-9._:/@+-]{1,80}")
        /** The engines this phone can run: Google makes Antigravity for ARM phones only. */
        val offered = entries.filter { it != AGY || System.getProperty("os.arch") == "aarch64" }
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: CLAUDE
    }
}
