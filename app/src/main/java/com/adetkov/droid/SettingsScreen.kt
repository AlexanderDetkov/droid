package com.adetkov.droid

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One of Droid's own screens: back and its [title] at the top, then its content (Dash speaks where he has something to say, not here). */
@Composable
fun SubScreen(
    title: String, onBack: () -> Unit, backIcon: Int = R.drawable.ic_back, backTag: String = "back",
    actions: @Composable RowScope.() -> Unit = {}, content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(P.bg)) {
        Where(backIcon, stringResource(R.string.settings_back), onBack, title, leftTag = backTag, right = actions)
        content()
    }
}

/**
 * Settings, one screen: who's signed in (the AI for new chats is a tap further), what Dash knows about you, and the few
 * switches anyone wants, then Setup. About and Delete all are its footer; a newer Droid, while there is one, its top.
 */
@Composable
fun SettingsScreen(onBack: () -> Unit, onAccount: () -> Unit, onKnow: () -> Unit, onVoiceMatch: () -> Unit, onSetup: () -> Unit,
                   onAbout: () -> Unit, onDeleteAll: () -> Unit) {
    val app = LocalContext.current.applicationContext as DroidApp
    val prefs = app.prefs
    val setup by app.setup.state.collectAsState()
    val theme by prefs.theme.collectAsState()
    val engine by prefs.engine.collectAsState()
    val speak by prefs.speakReplies.collectAsState()
    val home by prefs.homePage.collectAsState()
    val update by Updates.newer.collectAsState()
    val voiceMatch by app.voiceMatch.enabled.collectAsState()
    val voiceprint by app.voiceMatch.print.collectAsState()
    val convs by app.store.convs.collectAsState()
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var pickLanguage by remember { mutableStateOf(false) }
    if (confirmDeleteAll) ConfirmDialog(
        pluralStringResource(R.plurals.settings_delete_all_title, convs.size, convs.size), stringResource(R.string.settings_delete_all_text),
        stringResource(R.string.settings_delete_all_confirm), onDeleteAll, { confirmDeleteAll = false }, danger = true,
    )

    SubScreen(stringResource(R.string.settings_title), onBack) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
            update?.let { u ->
                Row(Modifier.padding(top = 6.dp, bottom = 6.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Lavender)
                    .clickable { openLink(app, u.url) }.padding(horizontal = 14.dp, vertical = 12.dp).testTag("settings_update"),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(P.call), contentAlignment = Alignment.Center) {
                        Icon(painterResource(R.drawable.ic_download), null, Modifier.size(21.dp), tint = OnCall)
                    }
                    Column(Modifier.padding(start = 14.dp)) {
                        Text(stringResource(R.string.settings_update_title, u.version), style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold), color = CallText)
                        Text(stringResource(R.string.settings_update_text), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = CallText)
                    }
                }
            }
            // who you are, and the AI new chats use, in a line: "Claude Max · Smartest", or what's left to set up
            val usable = if (engine == Engine.CLAUDE) setup.signedIn else setup.others[engine]?.signedIn == true
            val provider = if (engine == Engine.CODEX || engine == Engine.PI) setup.others[engine]?.provider else null
            KitRow(stringResource(R.string.settings_account), Modifier.testTag("settings_account"),
                sub = if (!usable) stringResource(R.string.settings_account_not_set_up, aiName(engine)) else listOfNotNull(
                    if (engine == Engine.CLAUDE) planLabel(setup.plan) ?: "Claude"
                    else if (provider != null) {
                        if (provider.isBlank()) stringResource(R.string.setup_engine_custom_provider_plain)
                        else stringResource(R.string.setup_engine_custom_provider, provider)
                    } else aiName(engine),
                    engine.model(prefs.model(engine)).takeIf { engine.models.size > 1 && it.alias.isNotEmpty() }?.label,
                ).joinToString(" · "),
                lead = { Avatar(setup.email.takeIf { engine == Engine.CLAUDE }, 42.dp) }, onClick = onAccount, trailing = { Chevron() })
            NavItem(R.drawable.ic_memory, stringResource(R.string.settings_know_title), stringResource(R.string.settings_know_detail), onKnow, "settings_know")
            ToggleItem(R.drawable.ic_speaker, stringResource(R.string.settings_speak_title), stringResource(R.string.settings_speak_detail), speak, prefs::setSpeakReplies, "settings_speak")
            ToggleItem(R.drawable.ic_sparkle, stringResource(R.string.settings_home_title), stringResource(R.string.settings_home_detail), home, prefs::setHomePage, "settings_home_page")
            if (setup.assistant) ToggleItem(R.drawable.ic_screen, stringResource(R.string.settings_screenshots_title), stringResource(R.string.settings_screenshots_detail),
                setup.screenshots, app.setup::setScreenshots, "settings_screenshots")
            NavItem(R.drawable.ic_shield, stringResource(R.string.settings_voice_match_title), stringResource(when {
                voiceprint == null -> R.string.settings_voice_match_unset
                voiceMatch -> R.string.settings_voice_match_on
                else -> R.string.settings_voice_match_off
            }), onVoiceMatch, "settings_voice_match")
            KitRow(stringResource(R.string.settings_theme_title), lead = { IconTile(R.drawable.ic_theme) }) {
                Segmented(listOf(stringResource(R.string.settings_theme_phone), stringResource(R.string.settings_theme_light), stringResource(R.string.settings_theme_dark)),
                    theme.ordinal, tags = listOf("phone", "light", "dark")) { prefs.setTheme(ThemeMode.entries[it]) }
            }
            NavItem(R.drawable.ic_language, stringResource(R.string.settings_language_title), Language.name(Language.current(LocalContext.current)),
                { pickLanguage = true }, "settings_language")
            if (pickLanguage) LanguageSheet { pickLanguage = false }
            val shareMsg = stringResource(R.string.settings_share_text)
            NavItem(R.drawable.ic_share, stringResource(R.string.settings_share_title), stringResource(R.string.settings_share_detail),
                { shareText(app, shareMsg) }, "settings_share")
            NavItem(R.drawable.ic_setup, stringResource(R.string.settings_setup_title),
                stringResource(if (setup.voiceMissing > 0) R.string.settings_setup_update_speech else R.string.settings_setup_detail), onSetup, "settings_setup")
            Row(Modifier.fillMaxWidth().padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_about_link, remember { Updates.version(app) }), Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onAbout)
                    .padding(horizontal = 4.dp, vertical = 10.dp).testTag("settings_about"),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = P.muted)
                Spacer(Modifier.weight(1f))
                if (convs.isNotEmpty()) Text(stringResource(R.string.settings_delete_all_link), Modifier.clip(RoundedCornerShape(10.dp)).clickable { confirmDeleteAll = true }
                    .padding(horizontal = 4.dp, vertical = 10.dp).testTag("delete_all"),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = P.danger)
            }
        }
    }
}

/** What each agent is called in Droid: the AI behind it, not the tool. */
@Composable
fun aiName(e: Engine) = when (e) {
    Engine.CLAUDE -> "Claude"; Engine.CODEX -> "ChatGPT"; Engine.OPENCODE -> stringResource(R.string.settings_ai_free); Engine.PI -> "Pi"
}

/**
 * Your account: who's signed in, the AI for new chats (one that isn't set up yet goes to Setup), and how hard it
 * thinks. A chat keeps what it started with. Other ways to sign in (a Console account, API keys) are in Setup.
 */
@Composable
fun AccountScreen(onBack: () -> Unit, onSetup: () -> Unit) {
    val app = LocalContext.current.applicationContext as DroidApp
    val prefs = app.prefs
    val setup by app.setup.state.collectAsState()
    val engine by prefs.engine.collectAsState()
    val models by prefs.models.collectAsState()
    val reasoning by prefs.reasoning.collectAsState()
    val provider by prefs.provider.collectAsState()
    SubScreen(stringResource(R.string.settings_account_title), onBack, backTag = "account_close") {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
            // who's signed in to Claude; with no Claude account, the AI that new chats use
            val (who, whoSub) = when {
                setup.email != null -> setup.email!! to (planLabel(setup.plan)?.let { stringResource(R.string.settings_account_signed_in_plan, it) }
                    ?: if (setup.signedIn) stringResource(R.string.settings_account_signed_in) else null)
                setup.signedIn -> stringResource(R.string.settings_account_signed_in_claude) to planLabel(setup.plan)
                engine == Engine.OPENCODE -> stringResource(R.string.settings_account_free_ai) to stringResource(R.string.settings_account_no_account_needed)
                engine == Engine.CODEX && setup.others[engine]?.signedIn == true -> "ChatGPT" to setup.others[engine]?.detail
                engine == Engine.PI && setup.others[engine]?.signedIn == true -> "Pi" to setup.others[engine]?.detail
                else -> stringResource(R.string.settings_account_not_signed_in) to null
            }
            KitRow(who, sub = whoSub, lead = { Avatar(setup.email, 42.dp) })
            KitLabel(stringResource(R.string.settings_ai_for_new_chats))
            Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // Pi first: the default engine; the enum's own order stays as it is.
                val order = listOf(Engine.PI, Engine.CODEX, Engine.OPENCODE, Engine.CLAUDE)
                order.forEach { e ->
                    val usable = if (e == Engine.CLAUDE) setup.signedIn else setup.others[e]?.signedIn == true
                    val base = when {
                        e == Engine.CLAUDE && setup.signedIn -> planLabel(setup.plan)?.let { stringResource(R.string.settings_ai_claude_plan, it) }
                            ?: stringResource(R.string.settings_ai_claude_account)
                        e == Engine.CLAUDE -> stringResource(R.string.settings_ai_not_set_up)
                        usable -> setup.others[e]?.detail ?: stringResource(R.string.settings_ai_ready)
                        e == Engine.CODEX -> stringResource(R.string.settings_ai_chatgpt_not_set_up)
                        e == Engine.PI -> (setup.others[e]?.takeIf { it.needsProvider }?.detail ?: stringResource(R.string.settings_ai_pi_not_set_up))
                        else -> stringResource(R.string.settings_ai_free_not_set_up)
                    }
                    AiOption(aiName(e), base, icon = engineIcon(e), picked = e == engine, usable = usable,
                        badge = if (e == Engine.PI) stringResource(R.string.settings_ai_default_badge) else null, tag = "engine_" + e.id) {
                        if (usable) prefs.setEngine(e) else onSetup()
                    }
                }
            }
            val choices = engine.models
            if (choices.size > 1) {
                KitLabel(stringResource(R.string.settings_model_title))
                val current = choices.indexOfFirst { it.alias == models[engine].orEmpty() }.coerceAtLeast(0)
                Box(Modifier.padding(top = 8.dp)) {
                    Segmented(choices.map { it.label }, current, tags = choices.map { it.alias.ifEmpty { "default" } }) { prefs.setModel(engine, choices[it].alias) }
                }
                Text(stringResource(R.string.settings_model_next_message, choices[current].detail), Modifier.padding(start = 4.dp, top = 10.dp),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = P.muted)
            } else if (engine.custom) {
                val providerModels = if (engine == Engine.CODEX || engine == Engine.PI)
                    providerModelList(provider, setup.others[engine]?.provider) else emptyList()
                Box(Modifier.padding(top = 14.dp)) {
                    ModelItem(engine, models[engine].orEmpty(), providerModels) { id ->
                        prefs.setModel(engine, id); app.runner.dropWarm()
                    }
                }
                if (providerModels.isNotEmpty()) {
                    val selected = models[engine].orEmpty().ifEmpty { provider.model }
                    val info = providerModels.firstOrNull { it.id == selected }
                    modelLimitsText(info)?.let {
                        Text(it, Modifier.padding(start = 4.dp, top = 10.dp).testTag("settings_model_limits"),
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = P.muted)
                    }
                }
            }
            if (engine == Engine.CODEX || engine == Engine.PI) {
                KitLabel(stringResource(R.string.settings_how_hard))
                // Pi's selector offers only the levels the picked provider model supports (unknown: all of them).
                val levels = if (engine == Engine.PI) {
                    val selected = models[engine].orEmpty().ifEmpty { provider.model }
                    piLevelsFor(provider.models.firstOrNull { it.id == selected })
                } else reasoningLevels(engine)
                val labels = levels.map { stringResource(reasoningLabel(it)) }
                val tags = levels.map { it.ifEmpty { "default" } }
                val current = levels.indexOf(reasoning[engine].orEmpty()).coerceAtLeast(0)
                ThinkingChoices(labels, tags, current) { i -> prefs.setReasoning(engine, levels[i]); app.runner.dropWarm() }
                Text(stringResource(if (engine == Engine.PI) R.string.settings_reasoning_pi_detail else R.string.settings_reasoning_detail),
                    Modifier.padding(start = 4.dp, top = 10.dp),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = P.muted)
            }
            Spacer(Modifier.height(18.dp))
            KitRow(stringResource(R.string.settings_other_sign_in), Modifier.testTag("other_sign_in"), sub = stringResource(R.string.settings_other_sign_in_detail), line = true,
                onClick = onSetup) { Chevron() }
        }
    }
}

/** One AI to pick: its [icon], name (with a [badge], e.g. Pi's Default), what it takes, and a check while it's the one. */
@Composable
private fun AiOption(name: String, sub: String, icon: Int, picked: Boolean, usable: Boolean, badge: String? = null, tag: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(if (picked) Lavender else P.bg).border(1.5.dp, if (picked) Ring else P.hairline, shape)
        .clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp).testTag(tag), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(if (picked) P.bg.copy(alpha = .7f) else P.surface), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(24.dp), tint = if (picked) CallText else P.text)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold), color = if (picked) CallText else P.text)
                if (badge != null) Text(badge, Modifier.padding(start = 8.dp).clip(RoundedCornerShape(50)).background(P.call).padding(horizontal = 8.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold), color = OnCall)
            }
            Text(sub, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp), color = if (picked) CallText.copy(alpha = .8f) else P.muted)
        }
        when {
            picked -> Box(Modifier.size(26.dp).clip(CircleShape).background(P.call), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_check), null, Modifier.size(16.dp), tint = OnCall)
            }
            !usable -> Chevron()
            else -> Box(Modifier.size(26.dp).clip(CircleShape).border(2.dp, P.hairline, CircleShape))
        }
    }
}

/** Each engine's icon on its card (24 dp, tint-friendly). */
private fun engineIcon(e: Engine): Int = when (e) {
    Engine.PI -> R.drawable.ic_engine_pi
    Engine.CODEX -> R.drawable.ic_engine_codex
    Engine.OPENCODE -> R.drawable.ic_engine_opencode
    Engine.CLAUDE -> R.drawable.ic_engine_claude
}

/** The string resource of a reasoning/thinking level's label ("" is the default choice). */
internal fun reasoningLabel(level: String): Int = when (level) {
    "off" -> R.string.settings_reasoning_off
    "minimal" -> R.string.settings_reasoning_minimal
    "low" -> R.string.settings_reasoning_low
    "medium" -> R.string.settings_reasoning_medium
    "high" -> R.string.settings_reasoning_high
    "xhigh" -> R.string.settings_reasoning_xhigh
    "max" -> R.string.settings_reasoning_max
    else -> R.string.settings_reasoning_default
}

/** A token count as the owner reads it, e.g. 128,000. */
internal fun tokenCount(n: Int): String = java.text.NumberFormat.getIntegerInstance().format(n)

/** The provider's models for the model menu: the default model first, the rest as saved, else the provider's status model. */
private fun providerModelList(provider: ProviderPrefs, statusModel: String?): List<ProviderModel> {
    val out = LinkedHashMap<String, ProviderModel>()
    val default = provider.model.trim()
    if (default.isNotEmpty()) out[default] = provider.models.firstOrNull { it.id == default } ?: ProviderModel(default)
    provider.models.forEach { m -> if (m.id.isNotBlank() && m.id !in out) out[m.id] = m }
    val status = statusModel?.trim().orEmpty()
    if (status.isNotEmpty() && status !in out) out[status] = ProviderModel(status)
    return out.values.toList()
}

/** [m]'s context window and max output as one line, when the provider named either; null when it named neither. */
@Composable
internal fun modelLimitsText(m: ProviderModel?): String? {
    if (m == null) return null
    val cw = m.contextWindow.takeIf { it > 0 }
    val mt = m.maxTokens.takeIf { it > 0 }
    return when {
        cw != null && mt != null -> stringResource(R.string.settings_model_limits, tokenCount(cw), tokenCount(mt))
        cw != null -> stringResource(R.string.settings_model_context_only, tokenCount(cw))
        mt != null -> stringResource(R.string.settings_model_output_only, tokenCount(mt))
        else -> null
    }
}

/** Droid's version, its source and the licenses of what it's built with and downloads ([about.md](assets/about.md)). */
@Composable
fun AboutScreen(onBack: () -> Unit, onLicenses: () -> Unit) {
    val ctx = LocalContext.current
    val text = remember { runCatching { ctx.assets.open("about.md").bufferedReader().use { it.readText() } }.getOrDefault("") }
    SubScreen(stringResource(R.string.settings_about_title), onBack, backTag = "about_close") {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 20.dp)) {
            Text(stringResource(R.string.settings_about_headline, remember { Updates.version(ctx) }), Modifier.padding(top = 8.dp, bottom = 12.dp), style = MaterialTheme.typography.headlineSmall)
            Markdown(text)
            KitRow(stringResource(R.string.settings_licenses_title), Modifier.testTag("about_licenses"), sub = stringResource(R.string.settings_licenses_detail), line = true, onClick = onLicenses) { Chevron() }
            Spacer(Modifier.height(32.dp))
        }
    }
}

/**
 * The full license texts of what's built into Droid (assets/licenses, one file each: its title line, then the text), as
 * their licenses ask. Their hard-wrapped lines are joined into paragraphs that fit the screen; indented lines stay.
 */
@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val parts by produceState(emptyList<Pair<Boolean, String>>()) {
        value = withContext(Dispatchers.IO) {
            val files = ctx.assets.list("licenses").orEmpty().sorted()
            files.flatMap { f ->
                val text = runCatching { ctx.assets.open("licenses/$f").bufferedReader().use { it.readText() } }.getOrDefault("")
                val title = text.substringBefore('\n')
                listOf(true to title) + paragraphs(text.substringAfter('\n', "")).map { false to it }
            }
        }
    }
    SubScreen(stringResource(R.string.settings_licenses_title), onBack, backTag = "licenses_close") {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
            items(parts.size) { i ->
                val (title, text) = parts[i]
                if (title) Text(text, Modifier.padding(top = if (i == 0) 8.dp else 28.dp, bottom = 8.dp), style = MaterialTheme.typography.titleMedium)
                else Text(text, Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodySmall, color = P.muted)
            }
        }
    }
}

/**
 * [text]'s paragraphs (split at blank lines), less their common indent, each line joined to the one before unless it's
 * indented further or a list item.
 */
internal fun paragraphs(text: String): List<String> =
    text.split(Regex("\n\\s*\n")).map { p ->
        p.trimIndent().lines().fold("") { acc, line ->
            when {
                acc.isEmpty() -> line.trimEnd()
                line.startsWith(" ") || line.startsWith("\t") || Regex("^([-*•]|\\d+[.)]|\\([a-z0-9]+\\))\\s").containsMatchIn(line) -> acc + "\n" + line.trimEnd()
                else -> acc + " " + line.trim()
            }
        }
    }.filter { it.isNotBlank() }

/** A section of rows, under its [label] (a little room instead, for none). */
@Composable
internal fun Group(label: String?, content: @Composable ColumnScope.() -> Unit) {
    Column {
        if (label != null) KitLabel(label) else Spacer(Modifier.height(20.dp))
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

/** Between two rows of a [Group]. */
@Composable
internal fun Divider() = HorizontalDivider(Modifier.padding(start = 60.dp), color = P.hairline)

@Composable
internal fun NavItem(icon: Int, title: String, detail: String?, onClick: () -> Unit, tag: String? = null) =
    KitRow(title, if (tag != null) Modifier.testTag(tag) else Modifier, sub = detail, lead = { IconTile(icon) }, onClick = onClick, trailing = { Chevron() })

@Composable
internal fun ToggleItem(icon: Int, title: String, detail: String?, on: Boolean, set: (Boolean) -> Unit, tag: String) =
    KitRow(title, Modifier.testTag(tag), sub = detail, lead = { IconTile(icon) }, onClick = { set(!on) }) { KitSwitch(on, set) }

@Composable
private fun ModelItem(engine: Engine, model: String, providerModels: List<ProviderModel> = emptyList(), set: (String) -> Unit) {
    Box {
        var open by remember { mutableStateOf(false) }
        var typing by remember { mutableStateOf(false) }
        if (typing) TextDialog(stringResource(R.string.settings_model_name_title), model, stringResource(R.string.settings_model_name_use), { set(it.trim()) }, { typing = false })
        // a model's name as people say it: its last part ("llama-3.3-70b-instruct", not the provider path)
        KitRow(stringResource(R.string.settings_model_title), Modifier.testTag("settings_model"), sub = if (model.isEmpty()) stringResource(R.string.settings_model_chosen_for_you) else model.substringAfterLast('/'),
            lead = { IconTile(R.drawable.ic_sparkle) }, onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_expand), null, Modifier.size(20.dp), tint = P.faint)
        }
        DropdownMenu(open, { open = false }, shape = RoundedCornerShape(18.dp), containerColor = P.sheet) {
            engine.models.forEach { m ->
                ModelRow(m.label, m.detail, m.alias == model) { set(m.alias); open = false }
            }
            providerModels.forEach { m ->
                ModelRow(m.id, modelLimitsText(m) ?: stringResource(R.string.settings_model_from_provider), m.id == model) {
                    set(m.id); open = false
                }
            }
            if (engine.custom) Row(Modifier.width(280.dp).clickable { open = false; typing = true }.padding(horizontal = 16.dp, vertical = 10.dp)
                .testTag("model_custom"), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.padding(end = 12.dp)) {
                    Text(stringResource(R.string.settings_model_other), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(when (engine) {
                        Engine.OPENCODE -> R.string.settings_model_other_opencode
                        Engine.PI -> R.string.settings_model_other_pi
                        else -> R.string.settings_model_other_codex
                    }), style = MaterialTheme.typography.bodySmall, color = P.muted)
                }
            }
        }
    }
}

/** One choice in [ModelItem]'s menu: a name, a line about it, and a check while it's the picked one. */
@Composable
private fun ModelRow(title: String, detail: String?, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.width(280.dp).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = P.muted)
        }
        Icon(painterResource(R.drawable.ic_check), null, Modifier.size(20.dp), tint = if (selected) P.text else Color.Transparent)
    }
}

/** Pills for a longer list of options (Pi's eight thinking levels), wrapped in rows of four so they fit the screen. */
@Composable
private fun ThinkingChoices(labels: List<String>, tags: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.chunked(4).forEachIndexed { row, chunk ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                chunk.forEachIndexed { col, label ->
                    val i = row * 4 + col
                    val on = i == selected  // picked: lavender, like every pick
                    Text(
                        label, Modifier.clip(RoundedCornerShape(50)).background(if (on) Lavender else P.raised).clickable { onSelect(i) }
                            .padding(horizontal = 12.dp, vertical = 6.dp).testTag("seg_" + tags[i]),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = if (on) FontWeight.Bold else FontWeight.Medium),
                        color = if (on) CallText else P.text,
                    )
                }
            }
        }
    }
}

/** A small pill switch between a few options. */
@Composable
fun Segmented(options: List<String>, selected: Int, tags: List<String>, onSelect: (Int) -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(50)).background(P.raised).padding(3.dp)) {
        options.forEachIndexed { i, o ->
            val on = i == selected  // picked: lavender, like every pick
            Text(
                o, Modifier.clip(RoundedCornerShape(50)).background(if (on) Lavender else Color.Transparent).clickable { onSelect(i) }
                    .padding(horizontal = 12.dp, vertical = 6.dp).testTag("seg_" + tags[i]),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = if (on) FontWeight.Bold else FontWeight.Medium), color = if (on) CallText else P.text,
            )
        }
    }
}
