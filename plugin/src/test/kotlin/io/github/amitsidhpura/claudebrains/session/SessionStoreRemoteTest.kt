package io.github.amitsidhpura.claudebrains.session

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File

/**
 * 8.12 on the replay path: a prompt that came through Remote Control is marked, the panel's own is
 * not. The keys that tell them apart (`origin`, `clientPlatform`) are those of the records a 2.1.358
 * CLI wrote on 2026-12-24 for a prompt from the Android app and one from stdin.
 */
class SessionStoreRemoteTest {
    private val cwd = "/home/dev/Sites/remote-project"
    private lateinit var home: File
    private lateinit var realHome: File

    @BeforeEach fun setUp() {
        home = File.createTempFile("claude-home-rc", "").let { it.delete(); it.mkdirs(); it }
        realHome = SessionStore.claudeHome
        SessionStore.claudeHome = home
        val dir = File(home, ".claude/projects/${cwd.replace(Regex("[^a-zA-Z0-9]"), "-")}").apply { mkdirs() }
        fun user(uuid: String, parent: String?, text: String, extra: String) =
            """{"parentUuid":${parent?.let { "\"$it\"" }},"isSidechain":false,"type":"user","uuid":"$uuid","cwd":"$cwd","timestamp":"2026-12-24T19:5${uuid.last()}:00.000Z","promptSource":"sdk",$extra"message":{"role":"user","content":[{"type":"text","text":"$text"}]}}"""
        fun reply(uuid: String, parent: String) =
            """{"parentUuid":"$parent","isSidechain":false,"type":"assistant","uuid":"$uuid","cwd":"$cwd","message":{"model":"claude-haiku-5-5","type":"message","role":"assistant","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{}}}"""
        File(dir, "rc.jsonl").writeText(listOf(
            user("u1", null, "from the panel", ""),
            reply("a1", "u1"),
            user("u2", "a1", "from the phone", """"origin":{"kind":"human"},"clientPlatform":"android","queueSkipSlashCommands":true,"""),
            reply("a2", "u2"),
            // sent from claude.ai while the turn ran: no user record, `prompt` a plain string
            """{"parentUuid":"a2","isSidechain":false,"type":"attachment","uuid":"q3","cwd":"$cwd","timestamp":"2026-12-24T19:53:00.000Z","attachment":{"type":"queued_command","prompt":"mid-turn from the web","commandMode":"prompt","origin":{"kind":"human"},"humanTurn":true}}""",
            """{"parentUuid":"q3","isSidechain":false,"type":"assistant","uuid":"a3","cwd":"$cwd","timestamp":"2026-12-24T19:54:00.000Z","message":{"model":"claude-haiku-5-5","type":"message","role":"assistant","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{}}}""",
        ).joinToString("\n") + "\n")
    }

    @AfterEach fun tearDown() { SessionStore.claudeHome = realHome; home.deleteRecursively() }

    private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    @Test fun `only the prompts from the phone are marked`() {
        val users = SessionStore.readTranscript(cwd, "rc").filter { it.s("role") == "user" }
        assertEquals(listOf("from the panel" to null, "from the phone" to "true", "mid-turn from the web" to "true"),
            users.map { it.s("text") to it.s("remote") })
    }

    @Test fun `one sent mid-turn does not end the turn`() {
        val roles = SessionStore.readTranscript(cwd, "rc").map { it.s("role") }
        val last = roles.lastIndexOf("user")
        assertEquals(listOf("assistant", "user", "assistant", "done"), roles.subList(last - 1, roles.size))
    }
}
