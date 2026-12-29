package com.adetkov.droid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class EngineTest {
    init { English.use() }

    private val uuid = "01a1ddd8-1dbf-7762-afe9-090ed9db7961"
    private val ses = "ses_e22272822ffepBB7CC0N4KibaD"

    @Test fun claudeCommandIsUnchanged() {
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent --resume $uuid --model opus", startCommand("/a.apk", uuid, "opus", Engine.CLAUDE))
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent", startCommand("/a.apk", null, "", Engine.CLAUDE))
    }

    @Test fun otherEnginesPassTheirName() {
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent --engine codex --resume $uuid", startCommand("/a.apk", uuid, "", Engine.CODEX))
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent --engine agy --resume $uuid --model gemini-4-neon-high",
            startCommand("/a.apk", uuid, "gemini-4-neon-high", Engine.AGY))
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent --engine opencode --resume $ses --model anthropic/claude-sonnet-4-5",
            startCommand("/a.apk", ses, "anthropic/claude-sonnet-4-5", Engine.OPENCODE))
    }

    @Test fun openCodesDefaultIsLeftToTheAdapter() {
        // droid-engine picks a free model that sees images from OpenCode's own list, each run (they come and go)
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine opencode", startCommand("/a", null, "", Engine.OPENCODE))
    }

    @Test fun sessionIdsAreCheckedPerEngineBeforeReachingAShell() {
        // An OpenCode id isn't a Claude session, and a model name can't carry a shell command.
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent", startCommand("/a", ses, "", Engine.CLAUDE))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine codex", startCommand("/a", "x; reboot", "", Engine.CODEX))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine codex", startCommand("/a", null, "m; reboot", Engine.CODEX))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent", startCommand("/a", null, "gpt-5", Engine.CLAUDE))
    }

    @Test fun devIsWritableOnlyWhenTheOwnerSaysSo() {
        assertEquals("DROID_DEV=rw DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent", startCommand("/a", null, "", Engine.CLAUDE, devWritable = true))
        assertFalse("DROID_DEV" in startCommand("/a", null, "", Engine.CLAUDE))
    }

    @Test fun shellHostCommandsUseItsOwnFolder() {
        assertEquals("DROID_APK='/a' $SHELL_BASE/enter.sh phone-agent", startCommand("/a", null, "", Engine.CLAUDE, SHELL_BASE))
        assertTrue(forgetCommand(uuid, Engine.CLAUDE, SHELL_BASE)!!.startsWith("rm -rf $SHELL_BASE/rootfs/root/.claude/projects/-root/$uuid.jsonl"))
        assertEquals("$SHELL_BASE/enter.sh opencode session delete $ses", forgetCommand(ses, Engine.OPENCODE, SHELL_BASE))
    }

    @Test fun aRunsFilesAreWrittenExactlyInOneCommand() {
        assumeTrue(File("/bin/sh").canExecute())
        val dir = java.nio.file.Files.createTempDirectory("droid-put").toFile()
        try {
            val fs = File(dir, "rootfs")
            fun write(files: List<Put>): Int = ProcessBuilder("/bin/sh", "-s").redirectErrorStream(true).start().run {
                outputStream.use { it.write(putScript(fs.path, files).toByteArray()) }
                waitFor()
            }
            assertTrue(write(listOf(Put("root/x", "x"))) != 0)  // not into a Linux that isn't there
            assertFalse(fs.exists())
            File(fs, "root").mkdirs()
            val odd = "it's 100% \\n \$HOME `id` \"q\" – 日本語 🤖\n\nno newline at the end"
            val scripts = File("src/main/assets/setup/bin").listFiles()!!.map { Put("usr/local/bin/${it.name}", it.readText(), "755") }
            assertEquals(0, write(scripts + Put("root/.droid/odd", odd) + Put("root/empty", "") + Put("$dir/enter.sh", odd, "755")))
            scripts.forEach {
                assertEquals(it.text, File(fs, it.path).readText())
                assertTrue(File(fs, it.path).canExecute())
                assertTrue("${it.path} is too long for one argument", it.text.toByteArray().size < 128 * 1024)
            }
            assertEquals(odd, File(fs, "root/.droid/odd").readText())
            assertEquals("", File(fs, "root/empty").readText())
            assertEquals(odd, File(dir, "enter.sh").readText())
            assertTrue(dir.walk().none { Regex("\\.\\d+$").containsMatchIn(it.name) })  // nothing half-written left
        } finally { dir.deleteRecursively() }
    }

    @Test fun forgetFindsEachEnginesSession() {
        assertTrue(forgetCommand(uuid, Engine.CLAUDE)!!.contains("/root/.claude/projects/-root/$uuid.jsonl"))
        assertTrue(forgetCommand(uuid, Engine.CODEX)!!.contains("/root/.codex/sessions"))
        assertTrue(forgetCommand(uuid, Engine.AGY)!!.endsWith("agy conversations clean --yes $uuid"))
        assertTrue(forgetCommand(ses, Engine.OPENCODE)!!.endsWith("opencode session delete $ses"))
        assertNull(forgetCommand("../../x", Engine.CLAUDE))
        assertNull(forgetCommand("$ses; reboot", Engine.OPENCODE))
        assertNull(forgetCommand(ses, Engine.CODEX))
        assertNull(forgetCommand(ses, Engine.AGY))
    }

    @Test fun modelNames() {
        assertTrue(Engine.OPENCODE.validModel("anthropic/claude-sonnet-4-5"))
        assertTrue(Engine.OPENCODE.validModel("ollama/qwen3:30b"))
        assertTrue(Engine.AGY.validModel("gemini-4-neon-high"))
        assertTrue(Engine.AGY.validModel("gemini-helium-high"))
        assertFalse(Engine.AGY.validModel("neon; reboot"))
        assertFalse(Engine.OPENCODE.validModel("a b"))
        assertFalse(Engine.CLAUDE.validModel("gpt-5"))
        assertTrue(Engine.CLAUDE.validModel("opus"))
        assertEquals("openai/gpt-5", Engine.OPENCODE.model("openai/gpt-5").label)
        assertEquals("Default", Engine.CLAUDE.model("gone").label)
        assertEquals("gemini-9-new", Engine.AGY.model("gemini-9-new").label)
    }

    @Test fun googleAccountOutput() {
        val log = "ERROR: logging before google.Init: I1229 08:49:54.452721       1 server_zerog.go:64] Initialized Android local timezone\n"
        assertEquals("alex@gmail.com", googleAccount(log + "Signed in as alex@gmail.com (Google OAuth).\n"))
        assertNull(googleAccount(log + "Error: not signed in; run 'agy login' to sign in\n"))
    }

    @Test fun geminisModelsAreTheOnesAgyLists() {
        val said = "Signed in as alex@gmail.com (Google OAuth).\nFetching available models...\n" +
            "gemini-4-neon-high\tGemini Neon (High)\ngemini-4-neon-xhigh\tGemini Neon (XHigh)\ngemini-4-neon-low\tGemini Neon (Low)\n" +
            "gemini-pro-orchestrator-neon\tOrchestrator (Neon)\nclaude-opus-5-5-low\tClaude Opus 5.5 (Low)\nclaude-opus-5-5-high\tClaude Opus 5.5 (High)\n"
        val all = AgyModel.parse(said)
        assertEquals(6, all.size)
        assertEquals(all.map { it.id to it.name }, AgyModel.parse(AgyModel.text(all)).map { it.id to it.name })  // as kept between checks
        assertTrue(all.all { Engine.AGY.validModel(it.id) })
        // each model once, at the level picked now, or high
        fun choices(id: String) = AgyModel.choices(all, id).map { it.label to it.alias }
        assertEquals(listOf("Gemini Neon" to "gemini-4-neon-high", "Orchestrator (Neon)" to "gemini-pro-orchestrator-neon", "Claude Opus 5.5" to "claude-opus-5-5-high"), choices(""))
        assertEquals(listOf("gemini-4-neon-low", "gemini-pro-orchestrator-neon", "claude-opus-5-5-low"), choices("gemini-4-neon-low").map { it.second })
        assertEquals("claude-opus-5-5-high", choices("gemini-4-neon-xhigh").last().second)  // it has no such level
        assertEquals(listOf("low", "high", "xhigh"), AgyModel.levels(all, "gemini-4-neon-high").map { it.level })
        assertEquals(emptyList<AgyModel>(), AgyModel.levels(all, "gemini-pro-orchestrator-neon"))
        assertEquals(emptyList<AgyModel>(), AgyModel.levels(all, ""))
        assertEquals(emptyList<AgyModel>(), AgyModel.parse("Error: timed out waiting for available models\n"))
    }

    @Test fun geminiIsOfferedOnlyWhereItRuns() {
        // (these tests run on a computer: Google makes Antigravity for ARM phones)
        assertEquals(System.getProperty("os.arch") == "aarch64", Engine.AGY in Engine.offered)
        assertTrue(Engine.offered.containsAll(Engine.entries - Engine.AGY))
    }

    @Test fun deviceAuthOutput() {
        // Recorded from `codex login --device-auth` 0.169.0 (colors and all); the code in it has expired.
        val out = File("src/test/resources/engines/codex-device-auth.txt").readText()
        val (url, code) = parseDeviceAuth(out)
        assertEquals("https://auth.openai.com/codex/device", url)
        assertTrue(code!!.matches(Regex("[A-Z0-9]{4}-[A-Z0-9]{4,5}")))
        // Before the code is printed there is a page but no code yet.
        assertEquals("https://auth.openai.com/codex/device" to null, parseDeviceAuth(out.substringBefore("2. Enter")))
    }

    @Test fun conversationsRememberTheirEngine() {
        val f = File.createTempFile("convs", ".json")
        val s = Store(f)
        val c = s.create("hello", Engine.OPENCODE)
        assertEquals(Engine.OPENCODE, s.get(c.id)!!.engine)
        assertEquals(Engine.CLAUDE, s.create("old style").engine)
        f.delete()
    }
}

/** The adapter's output for recorded Codex and OpenCode runs, through the app's own stream parser. */
class AdapterTest {
    private val setup = File("src/main/assets/setup/bin")
    private val samples = File("src/test/resources/engines")

    private fun python(vararg args: String): Pair<Int, String>? = try {
        val p = ProcessBuilder("python3", "-I", *args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor() to out
    } catch (_: java.io.IOException) { null }

    private fun replay(engine: String, sample: String): Conv {
        val (code, out) = python(File(setup, "droid-engine").path, "--replay", engine, File(samples, sample).path)
            .also { assumeTrue("python3 not installed", it != null) }!!
        assertEquals(out, 0, code)
        return out.lines().filter { it.isNotBlank() }.fold(Conv("c", "t", createdAt = 0).add(Kind.USER, "hi", 0)) { c, l ->
            parseLine(l).fold(c) { acc, ev -> acc.apply(ev, 1) }
        }
    }

    @Test fun codexRun() {
        val c = replay("codex", "codex-new.jsonl")
        assertEquals("01a1ddd8-1dbf-7762-afe9-090ed9db7961", c.sessionId)
        assertEquals(listOf(Kind.USER, Kind.NOTE, Kind.STEP, Kind.AGENT), c.messages.map { it.kind })
        assertEquals("ls", c.messages[2].text)
        assertTrue(c.messages.last().text.contains("PINEAPPLE-7319"))
    }

    @Test fun codexFailure() {
        val c = replay("codex", "codex-error.jsonl")
        assertEquals(Kind.STATUS, c.messages.last().kind)
        assertTrue(c.messages.last().text.startsWith("Error: The 'nonexistent-model-xyz' model"))
    }

    @Test fun openCodeRun() {
        val c = replay("opencode", "opencode-new.jsonl")
        assertEquals("ses_e22272822ffepBB7CC0N4KibaD", c.sessionId)
        assertEquals(listOf("ls", "Looking at the screen"), c.messages.filter { it.kind == Kind.STEP }.map { it.text })
        assertEquals(Kind.AGENT, c.messages.last().kind)
    }

    @Test fun openCodeFailure() {
        val c = replay("opencode", "opencode-error.jsonl")
        assertEquals("Error: Model not found: opencode/nonexistent-model.", c.messages.last().text)
    }

    @Test fun agyRun() {
        val c = replay("agy", "agy-new.jsonl")
        assertEquals("135fcc8f-43ec-4751-9e6c-be641b6ff2cf", c.sessionId)
        assertEquals(listOf("Checking files", "Looking at the screen"), c.messages.filter { it.kind == Kind.STEP }.map { it.text })
        assertEquals(Kind.AGENT, c.messages.last().kind)
        assertTrue(c.messages.last().text.contains("PINEAPPLE-7319"))
    }

    @Test fun agyFailure() {
        val c = replay("agy", "agy-error.jsonl")
        assertEquals(Kind.STATUS, c.messages.last().kind)
        assertEquals("Error: authentication failed or timed out", c.messages.last().text)
    }

    @Test fun adapterScriptTests() {
        val (code, out) = python("src/test/python/test_droid_engine.py").also { assumeTrue("python3 not installed", it != null) }!!
        assertEquals(out, 0, code)
    }
}
