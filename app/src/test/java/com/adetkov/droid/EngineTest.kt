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
    private val piSession = "pi-4f2c1a9b7d3e"

    @Test fun claudeCommandIsUnchanged() {
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent --resume $uuid --model opus", startCommand("/a.apk", uuid, "opus", Engine.CLAUDE))
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent", startCommand("/a.apk", null, "", Engine.CLAUDE))
    }

    @Test fun otherEnginesPassTheirName() {
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent --engine codex --resume $uuid", startCommand("/a.apk", uuid, "", Engine.CODEX))
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent --engine opencode --resume $ses --model anthropic/claude-sonnet-4-5",
            startCommand("/a.apk", ses, "anthropic/claude-sonnet-4-5", Engine.OPENCODE))
        assertEquals("DROID_APK='/a.apk' ${RootHost.base}/enter.sh phone-agent --engine pi --resume $piSession --model llama-3",
            startCommand("/a.apk", piSession, "llama-3", Engine.PI))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine pi", startCommand("/a", null, "", Engine.PI))
    }

    @Test fun piIdsAndModelsAreCheckedBeforeReachingAShell() {
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine pi", startCommand("/a", "short", "", Engine.PI))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine pi", startCommand("/a", "$piSession; reboot", "", Engine.PI))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine pi", startCommand("/a", null, "m; reboot", Engine.PI))
        assertTrue(piSession.matches(Engine.PI.sessionId))
        // Pi's ids must start and end with a letter or number.
        assertFalse("-abcdefg".matches(Engine.PI.sessionId))
        assertFalse("........".matches(Engine.PI.sessionId))
        assertFalse("abcdefg-".matches(Engine.PI.sessionId))
        assertTrue(Engine.PI.validModel("openai/gpt-4o-mini"))
        assertTrue(Engine.PI.validModel("qwen3:30b"))
        assertFalse(Engine.PI.validModel("a b"))
        assertEquals(Engine.PI, Engine.of("pi"))
        assertEquals("Pi", Engine.PI.label)
        assertTrue(Engine.PI.custom)
    }

    @Test fun piIsTheEngineForNoneOrAnUnknownOne() {
        assertEquals(Engine.PI, Engine.of(null))
        assertEquals(Engine.PI, Engine.of(""))
        assertEquals(Engine.PI, Engine.of("unknown"))
        assertEquals(Engine.PI, Engine.of("CLAUDE"))  // ids are exact; an unknown one falls back to Pi
        assertEquals(Engine.CLAUDE, Engine.of("claude"))
        assertEquals(Engine.CODEX, Engine.of("codex"))
        assertEquals(Engine.OPENCODE, Engine.of("opencode"))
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

    @Test fun codexReasoningIsPassedToThePhoneAgent() {
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine codex --reasoning high",
            startCommand("/a", null, "", Engine.CODEX, reasoning = "high"))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine codex --resume $uuid --model gpt-5.1-codex --reasoning low",
            startCommand("/a", uuid, "gpt-5.1-codex", Engine.CODEX, reasoning = "low"))
        // Only Codex gets it, and only a level Droid offers.
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent", startCommand("/a", null, "", Engine.CLAUDE, reasoning = "high"))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine opencode", startCommand("/a", null, "", Engine.OPENCODE, reasoning = "high"))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine codex", startCommand("/a", null, "", Engine.CODEX, reasoning = "extreme"))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine codex", startCommand("/a", null, "", Engine.CODEX, reasoning = ""))
        // Codex takes minimal through xhigh (not off, max or anything else).
        for (level in listOf("minimal", "low", "medium", "high", "xhigh")) {
            assertEquals(" --reasoning $level", reasoningFlag(Engine.CODEX, level))
        }
        assertEquals(" --reasoning minimal", reasoningFlag(Engine.CODEX, "minimal"))
        assertEquals(" --reasoning xhigh", reasoningFlag(Engine.CODEX, "xhigh"))
        assertEquals("", reasoningFlag(Engine.CODEX, "off"))
        assertEquals("", reasoningFlag(Engine.CODEX, "max"))
        // Pi takes its full range, from off to max.
        for (level in listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")) {
            assertEquals(" --reasoning $level", reasoningFlag(Engine.PI, level))
            assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine pi --model llama-3 --reasoning $level",
                startCommand("/a", null, "llama-3", Engine.PI, reasoning = level))
        }
        assertEquals("", reasoningFlag(Engine.PI, ""))
        assertEquals("", reasoningFlag(Engine.PI, "extreme"))
        assertEquals("DROID_APK='/a' ${RootHost.base}/enter.sh phone-agent --engine pi", startCommand("/a", null, "", Engine.PI, reasoning = "extreme"))
        // Claude and OpenCode take none.
        assertEquals("", reasoningFlag(Engine.OPENCODE, "high"))
        assertEquals("", reasoningFlag(Engine.CLAUDE, "high"))
    }

    @Test fun shellHostCommandsUseItsOwnFolder() {
        assertEquals("DROID_APK='/a' $SHELL_BASE/enter.sh phone-agent", startCommand("/a", null, "", Engine.CLAUDE, SHELL_BASE))
        assertTrue(forgetCommand(uuid, Engine.CLAUDE, SHELL_BASE)!!.startsWith("rm -rf $SHELL_BASE/rootfs/root/.claude/projects/-root/$uuid.jsonl"))
        assertEquals("$SHELL_BASE/enter.sh opencode session delete $ses", forgetCommand(ses, Engine.OPENCODE, SHELL_BASE))
    }

    @Test fun forgetFindsEachEnginesSession() {
        assertTrue(forgetCommand(uuid, Engine.CLAUDE)!!.contains("/root/.claude/projects/-root/$uuid.jsonl"))
        assertTrue(forgetCommand(uuid, Engine.CODEX)!!.contains("/root/.codex/sessions"))
        assertTrue(forgetCommand(ses, Engine.OPENCODE)!!.endsWith("opencode session delete $ses"))
        val pi = forgetCommand(piSession, Engine.PI)!!
        assertTrue(pi, pi.startsWith("find ${RootHost.base}/rootfs/root/.droid/pi/sessions ${RootHost.base}/rootfs/root/.pi/agent/sessions"))
        assertTrue(pi, pi.contains("-type f -name '*$piSession*.jsonl' -delete 2>/dev/null"))
        assertTrue(forgetCommand(piSession, Engine.PI, SHELL_BASE)!!.startsWith("find $SHELL_BASE/rootfs/root/.droid/pi/sessions"))
        assertNull(forgetCommand("../../x", Engine.CLAUDE))
        assertNull(forgetCommand("$ses; reboot", Engine.OPENCODE))
        assertNull(forgetCommand(ses, Engine.CODEX))
        assertNull(forgetCommand("short", Engine.PI))
        assertNull(forgetCommand("$piSession; reboot", Engine.PI))
    }

    @Test fun modelNames() {
        assertTrue(Engine.OPENCODE.validModel("anthropic/claude-sonnet-4-5"))
        assertTrue(Engine.OPENCODE.validModel("ollama/qwen3:30b"))
        assertFalse(Engine.OPENCODE.validModel("a b"))
        assertFalse(Engine.CLAUDE.validModel("gpt-5"))
        assertTrue(Engine.CLAUDE.validModel("opus"))
        assertEquals("openai/gpt-5", Engine.OPENCODE.model("openai/gpt-5").label)
        assertEquals("Default", Engine.CLAUDE.model("gone").label)
        assertEquals("llama-3", Engine.PI.model("llama-3").label)
        assertEquals("Default", Engine.PI.model("").label)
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

    @Test fun piRun() {
        val c = replay("pi", "pi-new.jsonl")
        assertTrue(c.sessionId!!, c.sessionId!!.matches(Engine.PI.sessionId))
        assertEquals(listOf("ls", "Looking at the screen"), c.messages.filter { it.kind == Kind.STEP }.map { it.text })
        assertEquals(Kind.AGENT, c.messages.last().kind)
        assertTrue(c.messages.last().text.contains("PINEAPPLE-7319"))
    }

    @Test fun piFailure() {
        val c = replay("pi", "pi-error.jsonl")
        assertEquals(Kind.STATUS, c.messages.last().kind)
        assertEquals("Error: Provider returned 401: Invalid API key", c.messages.last().text)
    }

    @Test fun adapterScriptTests() {
        val (code, out) = python("src/test/python/test_droid_engine.py").also { assumeTrue("python3 not installed", it != null) }!!
        assertEquals(out, 0, code)
    }
}
