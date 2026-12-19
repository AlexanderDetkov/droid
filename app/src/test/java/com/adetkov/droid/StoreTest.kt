package com.adetkov.droid

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StoreTest {
    private fun file() = File.createTempFile("convs", ".json").also { it.deleteOnExit() }
    private fun bad(f: File) = File(f.path + ".bad").also { it.deleteOnExit() }
    private fun conv(id: String) = """{"id":"$id","title":"T","sessionId":null,"createdAt":1,"updatedAt":1,"running":false,"messages":[]}"""

    @Test fun aChatThatCantBeReadDoesntTakeTheOthersWithIt() {
        val f = file()
        val text = """[${conv("a")},{"id":"b"},${conv("c")}]"""
        f.writeText(text)
        assertEquals(listOf("a", "c"), Store(f).convs.value.map { it.id })
        assertEquals(text, bad(f).readText())  // kept aside before a save leaves "b" out
    }

    @Test fun aFileThatCantBeReadIsKeptAside() {
        val f = file()
        f.writeText("""[${conv("a")},{"id":""")  // cut short
        assertTrue(Store(f).convs.value.isEmpty())
        assertEquals("""[${conv("a")},{"id":""", bad(f).readText())
    }

    @Test fun aSaveReplacesTheFileWhole() {
        val f = file().also { it.delete() }
        val store = Store(f)
        store.create("hi")
        val until = System.currentTimeMillis() + 5_000
        while (!f.exists() && System.currentTimeMillis() < until) Thread.sleep(50)
        assertEquals(1, JSONArray(f.readText()).length())
        assertFalse(File(f.path + ".tmp").exists())
        assertFalse(bad(f).exists())
    }

    @Test fun anOldChatWithoutAnEngineIsClaude() {
        val f = file()
        f.writeText("""[${conv("old")},{"id":"pi","title":"T","sessionId":null,"createdAt":1,"updatedAt":1,"running":false,"engine":"pi","messages":[]}]""")
        val store = Store(f)
        assertEquals(Engine.CLAUDE, store.get("old")?.engine)
        assertEquals(Engine.PI, store.get("pi")?.engine)
    }

    @Test fun savedChatsKeepTheirEngine() {
        val f = file().also { it.delete() }
        val store = Store(f, wait = 60_000)
        val pi = store.create("pi chat", Engine.PI)
        val claude = store.create("claude chat", Engine.CLAUDE)
        store.saveNow()
        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until) {
            if (f.exists() && runCatching { JSONArray(f.readText()).length() }.getOrNull() == 2) break
            Thread.sleep(50)
        }
        val json = JSONArray(f.readText())
        assertEquals("pi", json.getJSONObject(0).getString("engine"))
        assertEquals("claude", json.getJSONObject(1).getString("engine"))
        val reloaded = Store(f)
        assertEquals(Engine.PI, reloaded.get(pi.id)?.engine)
        assertEquals(Engine.CLAUDE, reloaded.get(claude.id)?.engine)
    }

    /** A wake-up's message exists nowhere else once it is out of later.json. */
    @Test fun saveNowDoesntWait() {
        val f = file().also { it.delete() }
        val store = Store(f, wait = 60_000)
        store.create("hi")
        store.saveNow()
        val until = System.currentTimeMillis() + 5_000
        while (!f.exists() && System.currentTimeMillis() < until) Thread.sleep(50)
        assertEquals(1, JSONArray(f.readText()).length())
    }
}
