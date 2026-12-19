package com.adetkov.droid

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.nio.file.Files

class SetupTest {
    init { English.use() }

    // Trimmed from https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/latest-releases.yaml
    private val index = """
        ---
        -
          title: "Raspberry Pi"
          desc: |
            Pi 3 to Pi 5 generations (aarch64).
          flavor: alpine-rpi
          file: alpine-rpi-3.24.3-aarch64.tar.gz
          sha256: 7bc2ac2ac3bd15667f651dc8d10c8423f1272730f028bc8962384c30e5317f62
        -
          title: "Mini root filesystem"
          desc: |
            Minimal root filesystem.
            For use in containers
            and minimal chroots.
          flavor: alpine-minirootfs
          file: alpine-minirootfs-3.24.3-aarch64.tar.gz
          size: 4029999
          sha256: 4d3f80afaebd447c5591a63a73bde380a149fe8b2d85488cafabb2ff97551f50
          sha512: 75e0cc358e93a81c069662bc248fa3e993d5c35c72484a6c91de5f0fc0be8e86
        -
          title: "Netboot"
          flavor: alpine-netboot
          file: alpine-netboot-3.24.3-aarch64.tar.gz
          sha256: 0000000000000000000000000000000000000000000000000000000000000000
    """.trimIndent()

    @Test fun findsTheMinirootfs() = assertEquals(
        "alpine-minirootfs-3.24.3-aarch64.tar.gz" to "4d3f80afaebd447c5591a63a73bde380a149fe8b2d85488cafabb2ff97551f50",
        minirootfs(index),
    )

    @Test fun failsWithoutOne() {
        assertThrows(IOException::class.java) { minirootfs(index.replace("alpine-minirootfs", "alpine-other")) }
    }

    @Test fun unpacksTheTopDirectoryOnly() {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(BZip2CompressorOutputStream(bytes)).use { tar ->
            fun file(name: String, text: String) {
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size = text.length.toLong() })
                tar.write(text.toByteArray()); tar.closeArchiveEntry()
            }
            tar.putArchiveEntry(TarArchiveEntry("model/")); tar.closeArchiveEntry()
            file("model/tokens.txt", "a b")
            file("model/test_wavs/0.wav", "wav")
            file("model/../escape.txt", "no")
            tar.putArchiveEntry(TarArchiveEntry("model/link", TarArchiveEntry.LF_SYMLINK).apply { linkName = "/etc/passwd" }); tar.closeArchiveEntry()
        }
        val root = Files.createTempDirectory("untar").toFile()
        val to = root.resolve("parakeet")
        untarBz2(ByteArrayInputStream(bytes.toByteArray()), to)
        assertEquals("a b", to.resolve("tokens.txt").readText())
        assertEquals("wav", to.resolve("test_wavs/0.wav").readText())
        assertFalse(root.resolve("escape.txt").exists())
        assertFalse(to.resolve("link").exists())
        root.deleteRecursively()
    }

    @Test fun readsTheAuthStatusPastOtherOutput() {
        val status = authStatus("Checking...\n{\"loggedIn\": true, \"email\": \"a@b.c\"}\n")
        assertEquals(true, status?.optBoolean("loggedIn"))
        assertEquals("a@b.c", status?.optString("email"))
        // Signed out is an answer too, whatever the exit code was
        assertEquals(false, authStatus("{\"loggedIn\": false}")?.optBoolean("loggedIn", true))
    }

    @Test fun noAuthStatusWhenTheCommandFailed() {
        assertNull(authStatus(""))
        assertNull(authStatus("droid-bridge: Droid's helper went away"))
        assertNull(authStatus("{\"error\": \"timeout\"}"))
        assertNull(authStatus("{ not json"))
    }

    @Test fun newChatsGoToThePickedAgentUntilACheckSaysOtherwise() {
        val codex = mapOf(Engine.CODEX to EngineStatus(installed = true, signedIn = false))
        // A new process, before its first check reaches the Linux: the pick stands, whatever was saved.
        assertEquals(Engine.CODEX, SetupState(signedIn = true).engineFor(Engine.CODEX))
        assertEquals(Engine.CODEX, SetupState(signedIn = true, others = codex).engineFor(Engine.CODEX))
        // Checked: an agent that can't take a chat gives way to one that can, if there is one.
        assertEquals(Engine.CLAUDE, SetupState(signedIn = true, others = codex, linuxChecked = true).engineFor(Engine.CODEX))
        assertEquals(Engine.CODEX, SetupState(others = codex, linuxChecked = true).engineFor(Engine.CODEX))
        val signedIn = mapOf(Engine.CODEX to EngineStatus(installed = true, signedIn = true))
        assertEquals(Engine.CODEX, SetupState(signedIn = true, others = signedIn, linuxChecked = true).engineFor(Engine.CODEX))
    }

    @Test fun aDefaultedPiGivesWayToAKnownUsableEngineBeforeTheFirstCheck() {
        val noPi = mapOf(Engine.PI to EngineStatus(true, false, needsProvider = true))
        // An older Claude setup with no saved engine pick: Pi is only the default, so Claude takes new chats until a check.
        assertEquals(Engine.CLAUDE, SetupState(signedIn = true, engineDefaulted = true).engineFor(Engine.PI))
        assertEquals(Engine.CLAUDE, SetupState(signedIn = true, others = noPi, engineDefaulted = true).engineFor(Engine.PI))
        // A Pi the last check found usable stands, and so does one the owner explicitly picked.
        val piReady = mapOf(Engine.PI to EngineStatus(true, true, provider = "m"))
        assertEquals(Engine.PI, SetupState(signedIn = true, others = piReady, engineDefaulted = true).engineFor(Engine.PI))
        assertEquals(Engine.PI, SetupState(signedIn = true, others = noPi, engineDefaulted = false).engineFor(Engine.PI))
        // With nothing known usable, the default stands.
        assertEquals(Engine.PI, SetupState(engineDefaulted = true).engineFor(Engine.PI))
    }

    @Test fun putsTheNetworksDnsFirst() {
        val public = "nameserver 1.1.1.1\nnameserver 8.8.8.8\n"
        val net = listOf("192.168.1.1", "fe80::1", "127.0.0.1", "10.0.0.2", "10.0.0.3").map(InetAddress::getByName)
        assertEquals("nameserver 192.168.1.1\nnameserver 10.0.0.2\n$public", resolvConf(net, public))
        assertEquals(public, resolvConf(emptyList(), public))
        assertTrue(resolvConf(listOf(InetAddress.getByName("2001:db8::53")), public).startsWith("nameserver 2001:db8:"))
    }

    @Test fun anEngineIsDescribedFromWhatItsCheckFound() {
        assertEquals("Not installed", EngineStatus().detail)
        assertEquals("Installed, sign-in needed", EngineStatus(true, false).detail)
        assertEquals("Logged in using ChatGPT", EngineStatus(true, true, line = "Logged in using ChatGPT").detail)
        assertEquals("Installed, 1 provider key", EngineStatus(true, true, keys = 1).detail)
        assertEquals("Installed, free models only until you add a key", EngineStatus(true, true, keys = 0).detail)
        // Pi installed without its custom provider.
        assertEquals("Installed, set up a custom provider in Setup", EngineStatus(true, false, needsProvider = true).detail)
        // (a provider is checked before the sign-in branch)
        assertEquals("Installed, set up a custom provider in Setup", EngineStatus(true, true, needsProvider = true).detail)
    }

    @Test fun piIsUsableWithItsCustomProvider() {
        val ready = mapOf(Engine.PI to EngineStatus(true, true, provider = "llama-3"))
        assertTrue(SetupState(others = ready, linuxChecked = true).usable(Engine.PI))
        assertEquals(Engine.PI, SetupState(others = ready, linuxChecked = true).engineFor(Engine.PI))
        assertEquals(Engine.PI, SetupState(others = ready).readyEngine)
        val noProvider = mapOf(Engine.PI to EngineStatus(true, false, needsProvider = true))
        assertFalse(SetupState(others = noProvider, linuxChecked = true).usable(Engine.PI))
        // A check that found Pi unusable sends new chats to Claude when it can take them.
        assertEquals(Engine.CLAUDE, SetupState(signedIn = true, others = noProvider, linuxChecked = true).engineFor(Engine.PI))
        // Before a check reaches the Linux, the pick stands.
        assertEquals(Engine.PI, SetupState(signedIn = true, others = noProvider).engineFor(Engine.PI))
    }

    @Test fun aCustomProviderIsDescribedByItsModel() {
        assertEquals("Custom provider: llama-3", EngineStatus(true, true, provider = "llama-3").detail)
        assertEquals("Custom provider", EngineStatus(true, true, provider = "").detail)
        // A custom provider is what Codex runs with, even if Codex itself is signed in too.
        assertEquals("Custom provider: llama-3", EngineStatus(true, true, line = "Logged in using ChatGPT", provider = "llama-3").detail)
    }

    @Test fun customProviderUrlsAreChecked() {
        // https is allowed for any host.
        assertTrue(providerUrlOk("https://api.openai.com/v1"))
        assertTrue(providerUrlOk("https://example.com"))
        assertTrue(providerUrlOk("https://192.168.1.5/v1"))
        // Plain http only for localhost, loopback and private LAN addresses.
        assertTrue(providerUrlOk("http://localhost:11434/v1"))
        assertTrue(providerUrlOk("http://127.0.0.1:8080/v1"))
        assertTrue(providerUrlOk("http://[::1]:8080/v1"))
        assertTrue(providerUrlOk("http://10.0.2.2:11434/v1"))
        assertTrue(providerUrlOk("http://10.255.0.1/v1"))
        assertTrue(providerUrlOk("http://192.168.0.10:1234/v1"))
        assertTrue(providerUrlOk("http://172.16.0.1/v1"))
        assertTrue(providerUrlOk("http://172.31.255.254/v1"))
        // Other plain http hosts are refused.
        assertFalse(providerUrlOk("http://api.openai.com/v1"))
        assertFalse(providerUrlOk("http://example.com"))
        assertFalse(providerUrlOk("http://localhost.example.com/v1"))
        assertFalse(providerUrlOk("http://172.15.0.1/v1"))
        assertFalse(providerUrlOk("http://172.32.0.1/v1"))
        assertFalse(providerUrlOk("http://192.169.0.1/v1"))
        assertFalse(providerUrlOk("http://11.0.0.1/v1"))
        assertFalse(providerUrlOk("http://127.0.0.2/v1"))
        assertFalse(providerUrlOk("http://0.0.0.0/v1"))
        assertFalse(providerUrlOk("http://10.0.0.999/v1"))
        // Not URLs at all.
        assertFalse(providerUrlOk(""))
        assertFalse(providerUrlOk("ftp://example.com"))
        assertFalse(providerUrlOk("https://"))
        assertFalse(providerUrlOk("https://example.com/v1 with space"))
        assertFalse(providerUrlOk("not a url"))
    }

    @Test fun providerModelListsAreParsedForCommonProviders() {
        val openai = """{"object":"list","data":[
            {"id":"gpt-5","object":"model"},
            {"id":"gpt-5-mini","context_window":400000,"max_output_tokens":128000},
            {"id":"llama-3","context_length":131072,"top_provider":{"max_completion_tokens":8192}},
            {"id":"gemini","max_context_length":1000000,"max_input_tokens":900000},
            {"id":"m4","context_window":32768,"max_tokens":4096}
        ]}"""
        assertEquals(listOf(
            FetchedModel("gpt-5", null, null),
            FetchedModel("gpt-5-mini", 400000, 128000),
            FetchedModel("llama-3", 131072, 8192),
            FetchedModel("gemini", 1000000, null),
            FetchedModel("m4", 32768, 4096),
        ), parseModelsResponse(openai))
        // A plain array of models is tolerated too.
        assertEquals(listOf(FetchedModel("a", 8192, 2048)),
            parseModelsResponse("""[{"id":"a","context_length":8192,"max_output_tokens":2048}]"""))
        // Duplicates and nameless entries are dropped; broken JSON is no models.
        assertEquals(listOf(FetchedModel("a")), parseModelsResponse("""{"data":[{"id":"a"},{"id":"a"},{"name":""},42]}"""))
        assertEquals(emptyList<FetchedModel>(), parseModelsResponse("not json"))
        assertEquals(emptyList<FetchedModel>(), parseModelsResponse(""))
        // The models URL, then /v1/models when the base URL has no /v1 yet.
        assertEquals(listOf("https://api.example.com/models", "https://api.example.com/v1/models"),
            ProviderModels.candidateUrls("https://api.example.com/"))
        assertEquals(listOf("https://api.example.com/v1/models"), ProviderModels.candidateUrls("https://api.example.com/v1/"))
    }

    @Test fun clearingTheProviderDropsItsModels() {
        val saved = ProviderPrefs(true, "https://example.com/v1", "big", WIRE_CHAT, listOf(ProviderModel("big"), ProviderModel("small")))
        assertTrue(staleProviderModel(saved, "big"))
        assertTrue(staleProviderModel(saved, "small"))
        assertTrue(staleProviderModel(saved, "typed-other"))  // the provider was set: any picked model was its own
        assertFalse(staleProviderModel(saved, ""))
        // A record known only from the Linux status can't name its model, so a picked provider model still goes.
        val statusOnly = ProviderPrefs()
        assertTrue(staleProviderModel(statusOnly, "llama-3"))
        val statusWithModels = ProviderPrefs(false, "", "", WIRE_CHAT, listOf(ProviderModel("small")))
        assertTrue(staleProviderModel(statusWithModels, "small"))
        assertFalse(staleProviderModel(statusWithModels, "other"))
    }

    @Test fun providerRedirectsAreValidatedLikeBaseUrls() {
        // Relative and same-host redirects resolve; a scheme or host change is allowed only when providerUrlOk allows it.
        assertEquals("https://api.example.com/v2/models", ProviderModels.redirectTarget("https://api.example.com/v1/models", "/v2/models"))
        assertEquals("https://other.example.com/v1/models", ProviderModels.redirectTarget("https://api.example.com/v1/models", "//other.example.com/v1/models"))
        assertNull(ProviderModels.redirectTarget("https://api.example.com/v1/models", "http://example.com/v1/models"))
        assertNull(ProviderModels.redirectTarget("https://api.example.com/v1/models", "ftp://api.example.com/v1/models"))
        assertEquals("http://localhost:11434/v1/models", ProviderModels.redirectTarget("https://api.example.com/v1/models", "http://localhost:11434/v1/models"))
        // The key is kept only within one origin (scheme, host, port).
        assertTrue(ProviderModels.sameOrigin("https://api.example.com/v1", "https://api.example.com:443/v2"))
        assertTrue(ProviderModels.sameOrigin("http://192.168.1.5:8080/a", "http://192.168.1.5:8080/b"))
        assertFalse(ProviderModels.sameOrigin("https://api.example.com/v1", "http://api.example.com/v1"))
        assertFalse(ProviderModels.sameOrigin("https://api.example.com/v1", "https://other.example.com/v1"))
        assertFalse(ProviderModels.sameOrigin("https://api.example.com/v1", "https://api.example.com:8443/v1"))
    }

    @Test fun aModelFetchUsesTheSavedKeyWhenEditingWithABlankKeyField() {
        val reads = mutableListOf<String>()
        val host = object : Host {
            override val base = "/base"
            override fun exec(cmd: String, mergeStderr: Boolean): Process {
                reads += cmd
                return FakeProcess("secret-key\n", 0)
            }
        }
        // Editing a saved provider with the key field blank reuses the active snapshot's provider.key.
        assertEquals("secret-key", providerFetchKey(host, "", keepSavedKey = true))
        assertEquals(1, reads.size)
        assertTrue(reads[0].startsWith("/base/enter.sh sh -c "))
        assertTrue("provider.current" in reads[0])
        assertTrue("provider.key" in reads[0])
        // A typed key wins and the saved key is not read.
        assertEquals("typed", providerFetchKey(host, " typed ", keepSavedKey = true))
        assertEquals(1, reads.size)
        // A new provider (or Remove saved key) with a blank field sends no key and doesn't ask the Linux.
        assertEquals("", providerFetchKey(host, "  ", keepSavedKey = false))
        assertEquals(1, reads.size)
        // A missing key file, or a host that can't run the command, sends no key.
        val missing = object : Host {
            override val base = "/base"
            override fun exec(cmd: String, mergeStderr: Boolean): Process = FakeProcess("cat: No such file\n", 1)
        }
        assertEquals("", providerFetchKey(missing, "", keepSavedKey = true))
        val unreachable = object : Host {
            override val base = "/base"
            override fun exec(cmd: String, mergeStderr: Boolean): Process = throw IOException("no su")
        }
        assertEquals("", providerFetchKey(unreachable, "", keepSavedKey = true))
    }

    @Test fun providerModelsRoundTripThroughPrefsJson() {
        val models = listOf(
            ProviderModel("gpt-5", 400_000, 128_000, true, listOf("low", "high", "max")),
            ProviderModel("llama-3", 128_000, 16_384, false),
        )
        assertEquals(models, parseProviderModels(providerModelsJson(models)))
        assertEquals(emptyList<ProviderModel>(), parseProviderModels(null))
        assertEquals(emptyList<ProviderModel>(), parseProviderModels(""))
        assertEquals(emptyList<ProviderModel>(), parseProviderModels("{not json"))
        // Unknown levels are dropped; a model with no valid levels gets them all.
        assertEquals(listOf(
            ProviderModel("m1", 8000, 2000, false, listOf("low", "max")),
            ProviderModel("m2", 0, 0, true, THINKING_LEVELS),
        ), parseProviderModels("""[{"id":"m1","context_window":8000,"max_tokens":2000,"reasoning":false,"thinking_levels":["low","max"]},
            {"id":"m2","thinking_levels":["bogus"]},{"context_window":1}]"""))
    }

    @Test fun providerSettingsValidateAndBuildTheFullConfig() {
        val conf = providerSettings(ProviderConfig(
            baseUrl = " https://api.example.com/v1/ ", model = " big ", key = " sk-secret ",
            wireApi = WIRE_RESPONSES,
            models = listOf(
                ProviderModel("small", 8000, 2000),
                ProviderModel("big", 1, 1),
                ProviderModel("bad id!"),
                ProviderModel("small", 1, 1),
            ),
            contextWindow = 200000, maxTokens = 64000, reasoning = true,
            thinkingLevels = listOf("low", "high", "bogus", "max"),
        ))
        assertEquals("https://api.example.com/v1/", conf.baseUrl)
        assertEquals("big", conf.model)
        assertEquals("sk-secret", conf.key)
        assertEquals(WIRE_RESPONSES, conf.wireApi)
        assertEquals(listOf("big", "small"), conf.models.map { it.id })
        assertEquals(ProviderModel("big", 200000, 64000, true, listOf("low", "high", "max")), conf.models[0])
        assertEquals(ProviderModel("small", 8000, 2000, true, listOf("low", "high", "max")), conf.models[1])
        assertEquals(listOf("low", "high", "max"), conf.thinkingLevels)
        // The SAVE_PROVIDER stdin JSON carries the full settings and the key separately (for provider.key only).
        val payload = JSONObject(providerPayload(conf))
        assertEquals("https://api.example.com/v1/", payload.getString("base_url"))
        assertEquals("big", payload.getString("model"))
        assertEquals("responses", payload.getString("wire_api"))
        assertEquals("sk-secret", payload.getString("key"))
        val models = payload.getJSONArray("models")
        assertEquals(2, models.length())
        val first = models.getJSONObject(0)
        assertEquals("big", first.getString("id"))
        assertEquals(200000, first.getInt("context_window"))
        assertEquals(64000, first.getInt("max_tokens"))
        assertEquals(true, first.getBoolean("reasoning"))
        val levels = first.getJSONArray("thinking_levels")
        assertEquals(listOf("low", "high", "max"), (0 until levels.length()).map { levels.getString(it) })
        // Defaults for missing/out-of-range numbers and empty levels.
        val defaults = providerSettings(ProviderConfig("https://example.com", "m", wireApi = "", contextWindow = 0,
            maxTokens = -1, thinkingLevels = emptyList()))
        assertEquals(WIRE_CHAT, defaults.wireApi)
        assertEquals(DEFAULT_CONTEXT_WINDOW, defaults.contextWindow)
        assertEquals(DEFAULT_MAX_TOKENS, defaults.maxTokens)
        assertEquals(THINKING_LEVELS, defaults.thinkingLevels)
        assertEquals(listOf("m"), defaults.models.map { it.id })
    }

    @Test fun providerSettingsDistinguishKeepingAKeyFromRemovingIt() {
        // Editing the same origin with the key field blank keeps the saved key.
        val keep = providerSettings(ProviderConfig("https://example.com/v1", "m", key = "  ", keepKey = true,
            savedUrl = "https://example.com/v1"))
        assertEquals("", keep.key)
        assertTrue(keep.keepKey)
        assertEquals(true, JSONObject(providerPayload(keep)).getBoolean("keep_key"))
        // A changed origin must not reuse the old address's key: the form and Setup both require a new one (or none).
        val other = providerSettings(ProviderConfig("https://other.example.com/v1", "m", key = "", keepKey = true,
            savedUrl = "https://example.com/v1"))
        assertFalse(other.keepKey)
        assertEquals(false, JSONObject(providerPayload(other)).getBoolean("keep_key"))
        // A new provider (or an explicit removal) with a blank key removes any saved key.
        val remove = providerSettings(ProviderConfig("https://example.com/v1", "m", key = "", keepKey = false))
        assertFalse(remove.keepKey)
        assertEquals(false, JSONObject(providerPayload(remove)).getBoolean("keep_key"))
        // Typing a new key replaces the saved one and clears keep_key.
        val replace = providerSettings(ProviderConfig("https://example.com/v1", "m", key = " sk-new ", keepKey = true,
            savedUrl = "https://example.com/v1"))
        assertEquals("sk-new", replace.key)
        assertFalse(replace.keepKey)
        val payload = JSONObject(providerPayload(replace))
        assertEquals("sk-new", payload.getString("key"))
        assertEquals(false, payload.getBoolean("keep_key"))
    }

    @Test fun providerSettingsRejectInvalidProviders() {
        fun fails(c: ProviderConfig) = assertThrows(IOException::class.java) { providerSettings(c) }.message
        assertEquals("Enter an https:// base URL like https://api.example.com/v1. Plain http:// works only for localhost or a private network address.",
            fails(ProviderConfig("http://example.com/v1", "m")))
        assertEquals("Pick Chat Completions or Responses API", fails(ProviderConfig("https://example.com/v1", "m", wireApi = "magic")))
        assertEquals("Enter a model name your provider serves", fails(ProviderConfig("https://example.com/v1", "bad model")))
        assertEquals("Enter a model name your provider serves", fails(ProviderConfig("https://example.com/v1", "")))
        // https for any host and plain http to localhost/private addresses are fine.
        providerSettings(ProviderConfig("https://example.com/v1", "m"))
        providerSettings(ProviderConfig("http://localhost:11434/v1", "m"))
        providerSettings(ProviderConfig("http://192.168.1.5:1234/v1", "m"))
        providerSettings(ProviderConfig("http://10.0.2.2:11434/v1", "m"))
        providerSettings(ProviderConfig("http://172.16.0.1/v1", "m"))
    }

    @Test fun aCustomProviderConfigIsCheckedAsDroidEngineReadsIt() {
        val full = JSONObject("""{"base_url":"https://api.example.com/v1","model":"big","wire_api":"chat","models":[
            {"id":"big","context_window":200000,"max_tokens":32000,"reasoning":true,"thinking_levels":["low","high"]},
            {"id":"small","context_window":8000,"max_tokens":2000,"reasoning":false}]}""")
        assertTrue(isCustomProvider(full))
        assertEquals("big", providerModel(full))
        assertEquals(WIRE_CHAT, providerWire(full))
        assertEquals(WIRE_RESPONSES, providerWire(JSONObject("""{"base_url":"https://api.example.com/v1","wire_api":"responses"}""")))
        assertEquals(WIRE_CHAT, providerWire(JSONObject("""{"base_url":"https://api.example.com/v1"}""")))
        // Legacy files still count, and their first listed model is the name when 'model' is missing.
        assertTrue(isCustomProvider(JSONObject("""{"base_url":"http://192.168.1.2:8080/v1","model":"llama-3"}""")))
        assertTrue(isCustomProvider(JSONObject("""{"base_url":"https://api.example.com/v1","wire_api":"responses","models":[{"id":"small"}]}""")))
        assertEquals("small", providerModel(JSONObject("""{"base_url":"https://api.example.com/v1","models":[{"id":"small"}]}""")))
        assertEquals("", providerModel(JSONObject("{}")))
        // No model and no models list: droid-engine couldn't run it.
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"https://api.example.com/v1","wire_api":"responses"}""")))
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"https://api.example.com/v1","models":[]}""")))
        // What droid-engine rejects: bad URL schemes/hosts, unknown wire_api, bad model ids, malformed models.
        assertFalse(isCustomProvider(null))
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"http://example.com/v1"}""")))
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"ftp://example.com/v1"}""")))
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"https://api.example.com/v1","wire_api":"magic"}""")))
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"https://api.example.com/v1","model":"bad model"}""")))
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"https://api.example.com/v1","models":[{"id":"a b"}]}""")))
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"https://api.example.com/v1","models":[{"nope":1}]}""")))
        assertFalse(isCustomProvider(JSONObject("""{"base_url":"https://api.example.com/v1","models":"nope"}""")))
    }

    @Test fun codexReasoningLevelsGainedMinimalAndXhigh() {
        assertEquals(listOf("", "minimal", "low", "medium", "high", "xhigh"), REASONING_LEVELS)
        assertEquals(REASONING_LEVELS, reasoningLevels(Engine.CODEX))
        assertTrue("minimal" in reasoningLevels(Engine.CODEX))
        assertTrue("xhigh" in reasoningLevels(Engine.CODEX))
        assertFalse("off" in reasoningLevels(Engine.CODEX))
        for (level in listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")) assertTrue(level in reasoningLevels(Engine.PI))
        assertEquals(listOf(""), reasoningLevels(Engine.CLAUDE))
        assertEquals(listOf(""), reasoningLevels(Engine.OPENCODE))
    }

    @Test fun piThinkingLevelsFollowTheSelectedProviderModel() {
        assertEquals(PI_REASONING_LEVELS, piLevelsFor(null))
        assertEquals(listOf("", "off", "low", "high"), piLevelsFor(ProviderModel("m", thinkingLevels = listOf("off", "low", "high"))))
        // A model with no valid levels listed gets the full range.
        assertEquals(PI_REASONING_LEVELS, piLevelsFor(ProviderModel("m", thinkingLevels = emptyList())))
    }

    @Test fun piIsTheDefaultEngineAndFallsBackFirst() {
        assertEquals(Engine.PI, SetupState().engine)
        assertEquals(Engine.PI, SetupState(others = mapOf(Engine.PI to EngineStatus(true, true, provider = "m")), linuxChecked = true).readyEngine)
        // Picked Codex can't take a chat: Pi comes before Claude.
        val both = mapOf(Engine.PI to EngineStatus(true, true, provider = "m"), Engine.CODEX to EngineStatus(true, false))
        assertEquals(Engine.PI, SetupState(engine = Engine.CODEX, signedIn = true, others = both, linuxChecked = true).readyEngine)
        assertEquals(Engine.PI, SetupState(signedIn = true, others = both, linuxChecked = true).engineFor(Engine.CODEX))
        // The picked engine still wins while it is usable, or before a check has reached the Linux.
        assertEquals(Engine.PI, SetupState(engine = Engine.PI, signedIn = true, others = both, linuxChecked = true).engineFor(Engine.PI))
        assertEquals(Engine.CODEX, SetupState(engine = Engine.CODEX, signedIn = true, others = both + (Engine.CODEX to EngineStatus(true, true)), linuxChecked = true).engineFor(Engine.CODEX))
        assertEquals(Engine.CODEX, SetupState(signedIn = true, others = both).engineFor(Engine.CODEX))
        // Without Pi usable, Codex and OpenCode come before Claude.
        val oc = mapOf(Engine.OPENCODE to EngineStatus(true, true, keys = 0))
        assertEquals(Engine.OPENCODE, SetupState(signedIn = true, others = oc, linuxChecked = true).engineFor(Engine.PI))
    }

    @Test fun readsThePortTheOwnerTypesOrPastes() {
        assertEquals(12345, parsePort("12345"))
        assertEquals(12345, parsePort(" 12345 "))
        assertEquals(41234, parsePort("192.168.1.5:41234"))
        assertEquals(41234, parsePort("[fe80::1]:41234"))
        assertEquals(12345, parsePort("[::1]:12345"))
        assertEquals(12345, parsePort("10.0.0.1:12345"))
        assertEquals(1, parsePort("1"))
        assertEquals(65535, parsePort("65535"))
        assertNull(parsePort(""))
        assertNull(parsePort("   "))
        assertNull(parsePort("0"))
        assertNull(parsePort("65536"))
        assertNull(parsePort("abc"))
        assertNull(parsePort("1.2.3.4:"))
        assertNull(parsePort("12345:abc"))
        assertNull(parsePort("abc:12345"))
        assertNull(parsePort("192.168.1.5:0"))
        assertNull(parsePort("192.168.1.5:65536"))
        assertNull(parsePort("-1"))
        assertNull(parsePort("http://192.168.1.5:12345"))
        // Malformed hosts are rejected, not just non-address characters.
        assertNull(parsePort("1:12345"))
        assertNull(parsePort("8080:9090"))
        assertNull(parsePort("1.2.3:12345"))
        assertNull(parsePort("1.2.3.256:12345"))
        assertNull(parsePort("1..2.3:12345"))
        assertNull(parsePort("[::::]:12345"))
        assertNull(parsePort("[fe80::1%wlan0]:12345"))
    }
}

private class FakeProcess(private val text: String, private val exit: Int) : Process() {
    override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
    override fun getInputStream(): InputStream = ByteArrayInputStream(text.toByteArray())
    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    override fun waitFor(): Int = exit
    override fun exitValue(): Int = exit
    override fun destroy() {}
}
