package io.github.amitsidhpura.claudebrains.session

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Which id a restart may hand to `--resume`. The CLI names a session at startup and writes its
 * file at the first turn; before that `--resume` answers "No conversation found with session ID"
 * and exits 1. Trust on a new conversation ran into it (15.7, user report 2026-12-29).
 */
class SessionStoreResumableTest {

    companion object {
        private const val CWD = "/home/dev/Sites/resumable-project"
        private lateinit var home: File
        private lateinit var realHome: File

        @BeforeAll
        @JvmStatic
        fun layOutFixture() {
            home = File.createTempFile("claude-home-resumable", "").let { it.delete(); it.mkdirs(); it }
            realHome = SessionStore.claudeHome
            SessionStore.claudeHome = home
            val dir = SessionStore.projectDir(CWD).apply { mkdirs() }
            File(dir, "talked.jsonl").writeText("""{"type":"user","message":{"role":"user","content":"hi"}}""" + "\n")
            File(dir, "empty.jsonl").writeText("")
        }

        @AfterAll
        @JvmStatic
        fun restore() {
            SessionStore.claudeHome = realHome
            home.deleteRecursively()
        }
    }

    @Test
    fun `a conversation with records is resumed`() {
        assertEquals("talked", SessionStore.resumable(CWD, "talked"))
    }

    @Test
    fun `a session that has said nothing yet is started fresh`() {
        assertNull(SessionStore.resumable(CWD, "named-at-startup-only"), "the CLI wrote no file yet")
        assertNull(SessionStore.resumable(CWD, "empty"), "a file with no records is no conversation")
    }

    @Test
    fun `a folder no session ever ran in is started fresh`() {
        assertNull(SessionStore.resumable("/home/dev/Sites/never-opened", "named-at-startup-only"))
    }

    @Test
    fun `no live session gives nothing to resume`() {
        assertNull(SessionStore.resumable(CWD, null))
    }
}
