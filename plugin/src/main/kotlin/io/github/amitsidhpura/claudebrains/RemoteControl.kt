package io.github.amitsidhpura.claudebrains

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Remote Control (checklist 8.12): the state of the link that lets the user carry this conversation
 * on from their phone or claude.ai. The CLI does the work — the panel asks it to open or close the
 * link and shows what it answers. Kotlin owns the state, so a reloaded page can be told again.
 *
 * MEASURED 2026-12-24 on 2.1.358 over stdio: `remote_control {enabled:true}` answers in under a
 * second with `{session_url, connect_url, bridge_session_id, bridge_epoch, …}`, `system/bridge_state
 * {state:"ready"}` comes just before the answer and `{state:"connected", bridge_epoch}` half a
 * second after; `{enabled:false}` answers an empty success. READ from VS Code 2.1.340, never seen on
 * the wire: a link that is lost says `bridge_state` with `failed` or `policy_disabled`.
 *
 * The link belongs to one CLI process: a new conversation, a resume or an exit ends it ([reset]).
 */
class RemoteControl(private val push: (JsonObject) -> Unit) {
    enum class Status { OFF, CONNECTING, ON, FAILED }

    private var status = Status.OFF
    private var url: String? = null
    private var error: String? = null
    /** What the user can do about [error], when we know; the log line says it, the menu does not. */
    private var hint: String? = null
    private var epoch: Int? = null
    /** Which request the state waits for: an answer to an older one is ignored. */
    private var gen = 0

    /** The user asked for the link; the returned token goes back into [opened]. */
    @Synchronized fun opening(): Int {
        set(Status.CONNECTING)
        return ++gen
    }

    /** The CLI's answer to `enabled:true`; [code] is a refusal's `error_code`. */
    @Synchronized fun opened(token: Int, response: JsonObject?, err: String?, code: String? = null) {
        if (token != gen) return
        val link = response?.text("session_url")
        when {
            err != null -> refused(err, code)
            link == null -> set(Status.FAILED, error = "Claude Code returned no link to the session", say = true)
            else -> { epoch = response.int("bridge_epoch"); set(Status.ON, url = link, say = true) }
        }
    }

    /**
     * The CLI says the same vague sentence for many causes and names the cause only in `error_code`.
     * MEASURED 2026-12-25 on 2.1.358: with `CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1` it cannot load
     * the feature flags Remote Control needs, and refuses with `remote_control_flags_disabled` although
     * `initialize` still says `remote_control_available:true`. "Usually", because other settings may
     * turn the flags off too. A code we do not know is shown beside the sentence.
     */
    private fun refused(err: String, code: String?) = when {
        code == "remote_control_flags_disabled" -> set(Status.FAILED, say = true,
            error = "Claude Code's feature flags are turned off",
            hint = "This is usually CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC in ~/.claude/settings.json or your environment. " +
                "Remove it, then start a new conversation.")
        err == VAGUE && code != null -> set(Status.FAILED, error = "$err ($code)", say = true)
        else -> set(Status.FAILED, error = err, say = true)
    }

    /** The user asked to end the link (or to dismiss a failure); the token goes back into [closed]. */
    @Synchronized fun closing(): Int = ++gen

    /** The CLI's answer to `enabled:false`. A refusal leaves the state as it was and says so: the
     *  panel must never show a link as closed while the phone still has it. */
    @Synchronized fun closed(token: Int, err: String?) {
        if (token != gen) return
        if (err == null) { val was = status; set(Status.OFF, say = was == Status.ON); return }
        if (status == Status.CONNECTING) set(Status.FAILED, error = err, say = true)
        else push(buildJsonObject { put("type", "__ctl_error"); put("error", "Remote Control could not be turned off: $err") })
    }

    /** A `system/bridge_state` frame. Only the two states that END an open link change anything. */
    @Synchronized fun onBridgeState(frame: JsonObject) {
        if (status != Status.ON) return
        val ep = frame.int("bridge_epoch")
        if (ep != null && epoch != null && ep != epoch) return   // an older link's last word
        when (frame.text("state")) {
            "failed" -> set(Status.FAILED, error = frame.text("detail") ?: "the connection was lost", say = true)
            "policy_disabled" -> set(Status.FAILED, error = "your organization's policy does not allow it", say = true)
        }
    }

    /** The CLI process is going or gone, and the link with it. */
    @Synchronized fun reset() {
        gen++
        if (status != Status.OFF) set(Status.OFF)
    }

    /** `__remote {status, url?, error?, hint?, say?}`; `say` asks the page for a line in the log. */
    @Synchronized fun frame(say: Boolean = false): JsonObject = buildJsonObject {
        put("type", "__remote")
        put("status", status.name.lowercase())
        url?.let { put("url", it) }
        error?.let { put("error", it) }
        hint?.let { put("hint", it) }
        if (say) put("say", true)
    }

    private fun set(s: Status, url: String? = null, error: String? = null, hint: String? = null, say: Boolean = false) {
        status = s; this.url = url; this.error = error; this.hint = hint
        if (s != Status.ON) epoch = null
        push(frame(say))
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private companion object { const val VAGUE = "Remote Control initialization failed" }
}
