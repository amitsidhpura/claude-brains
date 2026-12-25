package io.github.amitsidhpura.claudebrains

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 8.12: the Remote Control state machine. The answers and the `connected` frame are the shapes taped
 * on 2.1.358 (2026-12-24, ids replaced); `failed` and `policy_disabled` are read from VS Code's
 * handler and were never seen on the wire.
 */
class RemoteControlTest {
    private val pushed = mutableListOf<JsonObject>()
    private val rc = RemoteControl { pushed.add(it) }
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private val url = "https://claude.ai/code/session_TEST"
    private val answer = obj("""{"session_url":"$url","connect_url":"https://claude.ai/code?environment=","environment_id":"","bridge_epoch":1,"bridge_session_id":"cse_TEST","keeps_session_on_exit":false}""")
    private fun state(s: String, epoch: Int? = 1) =
        obj("""{"type":"system","subtype":"bridge_state","state":"$s"${epoch?.let { ""","bridge_epoch":$it""" } ?: ""}}""")
    private fun open() = rc.opened(rc.opening(), answer, null)

    @Test fun `opens, says so and keeps the link`() {
        rc.onBridgeState(state("ready", null))
        open()
        rc.onBridgeState(state("connected"))
        assertEquals(listOf("connecting", "on"), pushed.map { it.s("status") })
        assertEquals(url, pushed.last().s("url"))
        assertEquals("true", pushed.last().s("say"))
        assertNull(rc.frame().s("say"), "a reloaded page is told the state without a second line")
    }

    @Test fun `a refusal and an answer without a link both read as failed`() {
        rc.opened(rc.opening(), null, "not signed in")
        assertEquals("failed" to "not signed in", rc.frame().let { it.s("status") to it.s("error") })
        rc.opened(rc.opening(), obj("{}"), null)
        assertEquals("failed", rc.frame().s("status"))
    }

    /** TAPED 2026-12-25 on 2.1.358 with CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1:
     *  {"subtype":"error","error":"Remote Control initialization failed","error_code":"remote_control_flags_disabled","refusal_cause":"init_failed_generic"} */
    @Test fun `feature flags turned off names the setting to remove`() {
        rc.opened(rc.opening(), null, "Remote Control initialization failed", "remote_control_flags_disabled")
        val f = rc.frame()
        assertEquals("Claude Code's feature flags are turned off", f.s("error"))
        assertTrue(f.s("hint").orEmpty().contains("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"))
        open()
        assertNull(rc.frame().s("hint"), "gone with the failure")
    }

    @Test fun `the CLI's vague text carries a code we do not know, a clear one stands alone`() {
        rc.opened(rc.opening(), null, "Remote Control initialization failed", "remote_control_other")
        assertEquals("Remote Control initialization failed (remote_control_other)", rc.frame().s("error"))
        assertNull(rc.frame().s("hint"))
        rc.opened(rc.opening(), null, "Your organization does not allow it", "remote_control_other")
        assertEquals("Your organization does not allow it", rc.frame().s("error"))
        rc.opened(rc.opening(), null, "Remote Control initialization failed", null)
        assertEquals("Remote Control initialization failed", rc.frame().s("error"))
    }

    @Test fun `turning off waits for the CLI, and a refusal keeps the link shown`() {
        open()
        val token = rc.closing()
        assertEquals("on", rc.frame().s("status"))
        rc.closed(token, "busy")
        assertEquals("on", rc.frame().s("status"))
        assertEquals("__ctl_error", pushed.last().s("type"))
        rc.closed(rc.closing(), null)
        assertEquals("off", rc.frame().s("status"))
        assertNull(rc.frame().s("url"))
    }

    @Test fun `cancelled while opening, the late answer does not open it`() {
        val opening = rc.opening()
        val closing = rc.closing()
        rc.opened(opening, answer, null)
        rc.closed(closing, null)
        assertEquals("off", rc.frame().s("status"))
        assertTrue(pushed.none { it.s("status") == "on" })
    }

    @Test fun `a lost link fails, but not on an older link's word`() {
        open()
        rc.onBridgeState(state("failed", epoch = 7))
        assertEquals("on", rc.frame().s("status"))
        rc.onBridgeState(state("failed"))
        assertEquals("failed", rc.frame().s("status"))
        rc.closed(rc.closing(), null)
        assertEquals("off", rc.frame().s("status"))
        assertNull(pushed.last().s("say"), "dismissing a failure needs no line")
        open()
        rc.onBridgeState(state("policy_disabled", null))
        assertTrue(rc.frame().s("error")!!.contains("policy"))
    }

    @Test fun `a restart ends it silently and orphans the answers in flight`() {
        val opening = rc.opening()
        rc.reset()
        rc.opened(opening, null, "claude stopped before answering")
        assertEquals("off", rc.frame().s("status"))
        assertNull(pushed.last().s("say"))
        val n = pushed.size
        rc.reset()
        assertEquals(n, pushed.size, "nothing to say when it was off")
    }
}
