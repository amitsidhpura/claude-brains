package io.github.amitsidhpura.claudebrains.cli

import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.concurrent.thread

/**
 * A user-message attachment. [kind] is "image" | "pdf" | "text"; [data] is base64 (images/pdf) or,
 * for text, still base64 as received from the webview — decoded to raw text when the block is built.
 */
data class Attachment(val kind: String, val mediaType: String, val data: String, val name: String)

/**
 * Spawns and drives the official `claude` CLI in streaming mode.
 *
 * Two channels over stream-json:
 *  - conversation: `assistant`/`stream_event`/`result` lines -> [onEvent]; user turns on stdin.
 *  - control protocol: the CLI asks permission via `control_request{subtype:can_use_tool}`;
 *    we surface it through [onPermission] and answer with `control_response` on stdin.
 *
 * Permission routing is enabled by `--permission-prompt-tool stdio` (the SDK sentinel that sends
 * permission requests over stdio) plus `--permission-mode`, which the panel always sends since
 * 2026-11-26 (`manual` when the project never picked a mode). The flag beats the user's
 * `permissions.defaultMode`; without it the CLI would apply that setting, else its own default
 * (measured 2026-09-04, checklist 4.7).
 *
 * A third lane rides the same control channel: host-registered HOOKS. The `initialize` request
 * declares them (`hooks: {PreToolUse: [{matcher, hookCallbackIds}]}` — the SDK's own shape, read
 * from the 2.1.233 binary), and the CLI then blocks each matching tool call on a
 * `control_request{subtype:hook_callback, callback_id, input, tool_use_id}` until we answer.
 * [onHook] receives them; the answer is a hook JSON output (`{continue:true}` for "carry on").
 */
class ClaudeCli(
    private val workingDir: File,
    private val ssePort: Int,
    private val authToken: String,
    private val executable: String,
    private val permissionMode: String?,
    private val resumeSessionId: String? = null,
    /** Content roots outside [workingDir], each passed as `--add-dir` (checklist 2.12, [WorkspaceRoots]). */
    private val addDirs: List<String> = emptyList(),
    /**
     * 15.7: when set, `initialize` carries `workspaceTrust {accepted:true, directory}` — the
     * user's answer to the panel's trust line, for the CLI to record. The schema's own rule:
     * "Only send true after showing the user a trust dialog". Null on every ordinary start.
     */
    private val trustDirectory: String? = null,
    private val onEvent: (String) -> Unit,
    private val onPermission: (requestId: String, toolName: String, input: JsonObject, suggestions: JsonArray?, reason: String?) -> Unit,
    private val onInit: (commandsJson: String) -> Unit,
    private val onExit: (Int) -> Unit,
    /**
     * The CLI withdrew an in-flight control request of its own (checklist 1.28):
     * `{type:"control_cancel_request", request_id}`. MEASURED 2026-09-05 on 2.1.261: an interrupt
     * over a parked `can_use_tool` sends it with the ask's request_id, BEFORE the auto-deny
     * tool_result and the aborted `result`. The binary also writes it on shutdown with a parked
     * question, on resume of a stale parked prompt, and when a hook answer supersedes a parked
     * hook_callback. The card must stop looking answerable; a late answer goes nowhere.
     */
    private val onCancel: (requestId: String) -> Unit = {},
    /**
     * A host dialog (checklist 4.10): `control_request{subtype:request_user_dialog, dialog_kind,
     * payload, tool_use_id?}` for a kind this host declared in [sendInitialize] ([DIALOG_KINDS]).
     * The CLI blocks on it: [respondDialog] MUST follow (or a `control_cancel_request` withdraws it
     * via [onCancel]) — the schema's own words: "an unanswered dialog is cancelled by the CLI after
     * its dialog deadline". Payload shape is per kind; passed through opaquely.
     */
    private val onDialog: (requestId: String, kind: String, payload: JsonObject) -> Unit = { _, _, _ -> },
    /** A declared hook fired: [respond] MUST be called (once) or the CLI stalls until its timeout. */
    private val onHook: (callbackId: String, input: JsonObject, respond: (JsonObject) -> Unit) -> Unit =
        { _, _, respond -> respond(buildJsonObject { put("continue", true) }) },
) {
    private val log = Logger.getInstance(ClaudeCli::class.java)

    /**
     * Transcript the CLI is currently writing (`~/.claude/projects/<enc-cwd>/<id>.jsonl`), so the UI
     * can refuse to delete it out from under a live session. Known immediately when resuming; for a
     * fresh session the CLI assigns the id, so it stays null until an event carries it.
     */
    @Volatile
    var sessionId: String? = resumeSessionId
        private set

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var process: Process? = null
    private var stdin: OutputStreamWriter? = null

    /** Temp file backing `--mcp-config`; deleted when the process is stopped. */
    private var mcpConfigFile: File? = null

    @Volatile
    private var stopped = false

    /**
     * Last few stderr lines, for reporting WHY the CLI died. Bounded because a crashing process can
     * print without limit, and only the tail explains the exit anyway.
     */
    private val stderrTail = ArrayDeque<String>()
    /** Recent stderr, newest last — empty when the process said nothing. */
    fun stderrTail(): List<String> = synchronized(stderrTail) { stderrTail.toList() }

    @Volatile
    private var sawFrame = false
    /**
     * Whether this process ever produced a parseable stream-json frame. False on a non-zero exit
     * means it died at startup — argument parsing, in practice an old CLI rejecting a newer flag
     * vocabulary — which is when the panel may fairly suggest updating.
     */
    fun sawFrame(): Boolean = sawFrame

    /** `--mcp-config` JSON pointing the CLI at the plugin's MCP-over-WebSocket bridge. */
    private fun ideMcpConfig(): String {
        val cfg = buildJsonObject {
            put("mcpServers", buildJsonObject {
                put("ide", buildJsonObject {
                    put("type", "ws")
                    put("url", "ws://127.0.0.1:$ssePort")
                    put("headers", buildJsonObject {
                        put("x-claude-code-ide-authorization", authToken)
                    })
                })
            })
        }
        return json.encodeToString(JsonObject.serializer(), cfg)
    }

    /**
     * Spill the MCP config to a temp file and hand the CLI its path.
     *
     * `--mcp-config` also accepts the JSON inline, but not on Windows: ProcessBuilder joins argv
     * into one command line and only quotes arguments containing whitespace. This JSON has none,
     * so it goes through raw and the CLI's C-runtime argument parser eats every `"` — the CLI then
     * sees `{mcpServers:{ide:...}}`, decides it must be a filename, and exits 1 with
     * "MCP config file not found". A path has no quotes to lose, and works identically on POSIX.
     */
    private fun writeMcpConfig(): File =
        File.createTempFile("claude-brains-mcp", ".json").apply {
            deleteOnExit() // backstop if stop() never runs (IDE killed)
            writeText(ideMcpConfig(), StandardCharsets.UTF_8)
            mcpConfigFile = this
        }

    fun start() {
        val cmd = mutableListOf(
            executable,
            "--input-format", "stream-json",
            "--output-format", "stream-json",
            "--include-partial-messages",
            "--verbose",
            "--permission-prompt-tool", "stdio",
            // 8.12: echo user messages back on stdout, which is the ONLY way a prompt sent from the
            // phone or claude.ai reaches this side with its text (MEASURED 2026-12-24 on 2.1.358:
            // without the flag just a `command_lifecycle` with its uuid). The panel's own prompts
            // come back too, `isReplay:true` without an `origin`; the page draws only those with one.
            "--replay-user-messages",
            // Expose the IDE bridge to the model. In stream-json mode the CLI never auto-connects
            // from CLAUDE_CODE_SSE_PORT (that discovery only runs in the interactive TUI), so the
            // server must be passed explicitly. Plain "ws" transport (the "ws-ide" type is filtered
            // as internal-only from user config); the CLI requests WebSocket subprotocol "mcp",
            // which IdeMcpServer advertises. Tools surface to the model as mcp__ide__<name>.
            "--mcp-config", writeMcpConfig().absolutePath,
        )
        if (resumeSessionId != null) {
            cmd += listOf("--resume", resumeSessionId)
        }
        // One flag per directory, as the VS Code host does (extension.js: `for (l of dirs)
        // push("--add-dir", l)`). Measured 2026-09-05: a Read inside such a directory runs with no
        // can_use_tool; without the flag it asks on every touch.
        addDirs.forEach { cmd += listOf("--add-dir", it) }
        // The panel always passes a mode (see the class doc). Null leaves the flag out, and the CLI
        // then honours the user's own `permissions.defaultMode`, which the flag beats.
        if (permissionMode != null) {
            cmd += listOf("--permission-mode", permissionMode)
        }
        val pb = ProcessBuilder(cmd).directory(workingDir).redirectErrorStream(false)
        pb.environment().apply {
            // A desktop-launched IDE carries the bare GUI-session environment — no nvm/pyenv/…
            // PATH additions from the user's shell init — so anything the CLI spawns through
            // them dies with ENOENT while the identical config works in a terminal (measured
            // 2026-08-09: `npx @playwright/mcp` failed under the IDE, fine in zsh; npx lived
            // only in nvm's shell-added dir). The shell layer (ShellEnv KDoc has the whole
            // story: platform snapshot + our own capture) goes on first, our keys last. The
            // SAME layer resolved `executable` — never spawn on a PATH the lookup did not see.
            putAll(io.github.amitsidhpura.claudebrains.ShellEnv.overlay())
            put("CLAUDE_CODE_SSE_PORT", ssePort.toString())
            put("CLAUDE_CODE_ENTRYPOINT", "phpstorm-claude-brains")
            gitBashPath()?.let { put("CLAUDE_CODE_GIT_BASH_PATH", it) }
        }

        val p = pb.start().also { process = it }
        stdin = OutputStreamWriter(p.outputStream, StandardCharsets.UTF_8)

        // Backlog #39: stop() destroys the process and its pipes while these two readers sit in
        // a blocking read, which then throws `IOException: Stream closed` — uncaught, it ended
        // each thread with a stack trace in idea.log on every New conversation (real idea.log,
        // 2026-10-10). During teardown that is the expected way out; any other time it is worth
        // a line, and the claude-wait thread reports the exit either way.
        fun reading(what: String, body: () -> Unit) {
            try { body() } catch (e: java.io.IOException) {
                if (!stopped) log.warn("claude $what reader ended: ${e.message}")
            }
        }
        val outThread = thread(name = "claude-stdout", isDaemon = true) {
            reading("stdout") {
            p.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.isNotBlank()) runCatching { route(line) }
                        .onFailure { log.warn("dropped stream line: ${line.take(200)}", it) }
                }
            }
            }
        }
        val errThread = thread(name = "claude-stderr", isDaemon = true) {
            reading("stderr") {
            p.errorStream.bufferedReader(StandardCharsets.UTF_8).forEachLine {
                log.info("[claude] $it")
                // Keep the tail so a non-zero exit can SAY why. The panel used to show
                // "claude process exited (1)" with the reason only in idea.log, which a normal user
                // never opens — and unlike everything else, there is no terminal to check, because
                // this session's CLI is the one that just died.
                synchronized(stderrTail) {
                    stderrTail.addLast(it)
                    while (stderrTail.size > STDERR_TAIL) stderrTail.removeFirst()
                }
            }
            }
        }
        thread(name = "claude-wait", isDaemon = true) {
            val code = p.waitFor()
            // The pipes can still hold the death note: a process failing at argument parsing
            // writes stderr and exits faster than the reader threads run (measured 2026-09-05
            // with a stub CLI — the exit reported with stderrTail still empty, so the ERR box
            // never rendered). Draining first also settles sawFrame before the exit frame reads
            // it. Bounded, so a wedged pipe cannot hang the exit report.
            runCatching { outThread.join(1000); errThread.join(1000) }
            log.info("claude exited: $code")
            if (!stopped) onExit(code) // suppress when we intentionally restarted/stopped
        }

        // Ask for metadata (slash commands, models, account) up front — the CLI doesn't emit
        // its `init` until the first user turn, but the initialize control request returns it now.
        sendInitialize()
    }

    private fun sendInitialize() {
        val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("type", "control_request")
            put("request_id", INIT_REQ_ID)
            put("request", buildJsonObject {
                put("subtype", "initialize")
                // The autosave hook, registered exactly as the VS Code host registers its own
                // (`PreToolUse Edit|Write|Read → saveFileIfNeeded`, extension.js 2.1.233; we add
                // MultiEdit, which takes the same file_path). The CLI validates this shape strictly:
                // an object of hook events → arrays of {matcher?, hookCallbackIds[], timeout?}.
                put("hooks", buildJsonObject {
                    put("PreToolUse", buildJsonArray {
                        add(buildJsonObject {
                            put("matcher", "Edit|Write|MultiEdit|Read")
                            put("hookCallbackIds", buildJsonArray { add(JsonPrimitive(HOOK_AUTOSAVE)) })
                        })
                    })
                })
                // Host dialogs this panel renders (4.10). A `request_user_dialog` is only sent for a
                // kind some attached client declared here — undeclared, the CLI "stays silent so a
                // capable client (or the worker's park deadline) settles it" and the auto-mode
                // fallback notice never reaches the user. Declaring a kind is a promise to answer
                // it (handleControlRequest → onDialog → the webview's renderDialog → respondDialog).
                // Accepted by 2.1.296 (measured over stdio 2026-10-10: a bare initialize carrying
                // exactly this list answered `success`).
                put("supportedDialogKinds", buildJsonArray { DIALOG_KINDS.forEach { add(JsonPrimitive(it)) } })
                // 1.32: ask for prompt suggestions. With this declared the CLI sends
                // `{type:"prompt_suggestion", suggestion, uuid, session_id}` about a second after a
                // turn's `result`, when it has one (MEASURED 2026-11-22 on 2.1.330 over stdio, haiku:
                // 4 of 7 turns with it declared, 0 of 1 without; the `--prompt-suggestions` flag is
                // not needed). The user's own `promptSuggestionEnabled:false` in settings.json turns
                // it off (0 of 4 turns under `--settings`) — that setting, in the terminal's half,
                // is the only switch: the panel has none (user, 2026-11-22). Each suggestion costs
                // a little usage. The frame is a conversation event and reaches the page as is.
                put("promptSuggestions", true)
                // Model-switch handoff: the protocol text rides the initialize request, not a
                // spawn flag — no argv quoting on Windows, and an old CLI that does not know the
                // key is not stopped at arg parse. MEASURED 2026-11-25 on 2.1.331 over stdio:
                // with only this key (no --append-system-prompt) a haiku → sonnet task ended its
                // step with the marker on the last line and resumed from the continue message.
                put("appendSystemPrompt", HANDOFF_PROTOCOL)
                // 15.7: the answer comes back on this request's response as `workspace_trust_recorded`.
                trustDirectory?.let { dir ->
                    put("workspaceTrust", buildJsonObject { put("accepted", true); put("directory", dir) })
                }
            })
        })
        writeLine(line)
    }

    /** Split control-protocol frames from conversation events. */
    private fun route(line: String) {
        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
        if (obj != null) sawFrame = true
        when (obj?.get("type")?.jsonPrimitive?.content) {
            "control_request" -> handleControlRequest(obj!!)
            "control_response" -> handleControlResponse(obj!!)
            // A withdrawn ask (1.28). Never a conversation event: before this arm the frame fell
            // through to onEvent and the webview ignored it, leaving the card live.
            "control_cancel_request" ->
                obj!!["request_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let(onCancel)
            else -> {
                // conversation events carry the id of the transcript being written; accept either
                // spelling since the stream and the on-disk records disagree (session_id/sessionId)
                (obj?.get("session_id") ?: obj?.get("sessionId"))?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() }
                    ?.let { if (it != sessionId) { sessionId = it; log.info("live session $it") } }
                // Same idiom as `if (!stopped) onExit(code)`: a restart pushes __clear before the
                // old process dies, so a frame still buffered in this reader could land in the NEW
                // conversation's log. Worse than a stray block: a stale message_start would set the
                // webview busy with no result ever coming to clear it.
                if (!stopped) onEvent(line)
            }
        }
    }

    /**
     * Host requests that want their answer back, keyed by request_id. Everything else the host
     * sends is fire-and-forget (set_model, interrupt, …) and only its error is surfaced. A
     * side question is the first request whose SUCCESS carries the payload the user is waiting
     * for, so its callback is registered before the line is written and consumed exactly once.
     */
    private val pending = java.util.concurrent.ConcurrentHashMap<String, (response: JsonObject?, error: String?, code: String?) -> Unit>()

    private fun handleControlResponse(obj: JsonObject) {
        val resp = obj["response"]?.jsonObject ?: return
        val reqId = resp["request_id"]?.jsonPrimitive?.content
        reqId?.let { pending.remove(it) }?.let { cb ->
            if (resp["subtype"]?.jsonPrimitive?.content == "error")
                cb(null, resp["error"]?.jsonPrimitive?.content ?: "control request failed", resp["error_code"]?.jsonPrimitive?.contentOrNull)
            else cb(resp["response"]?.jsonObject ?: JsonObject(emptyMap()), null, null)
            return
        }
        // A refused host request (e.g. set_permission_mode the CLI won't honour) must reach the
        // user — swallowing it once left the mode chip lying about Auto mode.
        if (resp["subtype"]?.jsonPrimitive?.content == "error") {
            val msg = resp["error"]?.jsonPrimitive?.content ?: "control request failed"
            log.warn("control error ($reqId): $msg")
            onEvent(json.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("type", "__ctl_error"); put("error", msg)
            }))
            return
        }
        when {
            reqId == INIT_REQ_ID ->
                resp["response"]?.jsonObject?.let { onInit(it.toString()) } // { commands, models, account, ... }
        }
    }

    private fun handleControlRequest(obj: JsonObject) {
        val reqId = obj["request_id"]?.jsonPrimitive?.content ?: return
        val request = obj["request"]?.jsonObject
        when (request?.get("subtype")?.jsonPrimitive?.content) {
            "can_use_tool" -> {
                val tool = request["tool_name"]?.jsonPrimitive?.content ?: "tool"
                val input = request["input"]?.jsonObject ?: JsonObject(emptyMap())
                // Ready-made "don't ask again" options the CLI computed for this exact prompt
                // (setMode / addRules / addDirectories) — echoed back as `updatedPermissions`.
                // EXCEPT sandbox escalations (`blocked_path`): those re-ask on every command no
                // matter what is granted — allow rules, additionalDirectories and acceptEdits were
                // all probed (2.1.220) and none suppresses the next prompt (only a bare "Bash"
                // rule or bypassPermissions does). Offering "don't ask again" there would be a
                // lie, so those cards fall back to plain Accept / Reject.
                val suggestions =
                    if (request["blocked_path"] == null) request["permission_suggestions"] as? JsonArray
                    else null
                // Why the ask escalated, when the CLI says (schema: "human-readable reason … for the
                // consent line of the host's dialog"; checklist 1.23). Absent on every ask measured
                // so far — a plain mode-requires-it prompt carries no reason.
                val reason = request["decision_reason"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                onPermission(reqId, tool, input, suggestions, reason)
            }
            "hook_callback" -> {
                val id = request["callback_id"]?.jsonPrimitive?.content ?: ""
                val input = request["input"]?.jsonObject ?: JsonObject(emptyMap())
                onHook(id, input) { out -> writeControlResponse(reqId, out) }
            }
            // MCP elicitation (a server asking the user a question). The panel has no form for
            // it, so answer with the schema's honest no-answer — the response enum is
            // `action: accept|decline|cancel` and a bare `{}` is invalid (checklist 11.5, 2026-08-29).
            "elicitation" -> writeControlResponse(reqId, buildJsonObject { put("action", "decline") })
            // A host dialog (4.10). The CLI sends only kinds declared on initialize (DIALOG_KINDS),
            // so a kind outside the list means this list and the webview's renderDialog drifted.
            // The 2.1.296 schema is explicit about that case: "a host that receives a kind it did
            // not declare must not answer it (an error-subtype response is discarded and the dialog
            // stays pending) — never with {behavior:"cancelled"}, which is a real settlement" — so
            // an unknown kind is logged and left alone, NOT acknowledged like the arm below.
            "request_user_dialog" -> {
                val kind = request["dialog_kind"]?.jsonPrimitive?.content ?: ""
                val payload = request["payload"] as? JsonObject ?: JsonObject(emptyMap())
                if (kind in DIALOG_KINDS) onDialog(reqId, kind, payload)
                else log.warn("request_user_dialog of undeclared kind '$kind' ($reqId) left unanswered")
            }
            // Anything else we don't implement (sdk mcp): acknowledge so the CLI won't hang.
            else -> writeControlResponse(reqId, buildJsonObject {})
        }
    }

    /**
     * Settle a host dialog (4.10). [result] is the dialog kind's own enum — for
     * `auto_mode_server_fallback`: `continue` (keep going in auto mode on the billed built-in
     * classifier) or `interrupt` (end this turn). The enum's third value, `cancelled`, is the CLI's
     * silent default and never a host's answer for a kind it rendered. Answer shape read from the
     * 2.1.296 binary's dialog-response schema: `{behavior:"completed"|"cancelled", result}`.
     */
    fun respondDialog(requestId: String, result: String) =
        writeControlResponse(requestId, buildJsonObject { put("behavior", "completed"); put("result", result) })

    /**
     * Answer a can_use_tool request. allow=true applies the tool; false rejects it.
     * [updatedPermissions] optionally carries the accepted permission suggestion(s), which the CLI
     * persists (session or settings file, per each entry's `destination`) so it stops asking.
     *
     * [feedback] is the user's typed reason (the plan card's input). On deny it IS the message —
     * probed 2.1.233: the deny message is delivered to the model verbatim as the tool_result, so
     * the CLI's own "the user said" branch fires and it revises instead of asking. On allow it is
     * APPENDED TO THE APPROVED PLAN via `updatedInput` (the terminal's ctrl+g edit path): the
     * ExitPlanMode tool_result echoes the approved plan, so the model reads the note in the same
     * message as the approval, before its first implementation call — the terminal's own
     * shift+tab does the equivalent, pushing acceptFeedback as an extra text block on that
     * tool_result. Two dead ends, both probed on 2.1.233: a `feedback` field on the allow
     * response is silently dropped, and a user message steered in via stdin is only read at the
     * NEXT model call — when the model starts implementing immediately, the first tool call wins
     * and the note arrives after it (observed live 2026-08-16).
     */
    fun respondPermission(
        requestId: String, allow: Boolean, input: JsonObject,
        updatedPermissions: JsonArray? = null, feedback: String? = null,
    ) {
        val response = if (allow) {
            // Approve-with-notes: the note becomes part of the approved plan (and of the plan
            // file the CLI writes), under the shared marker heading SessionStore parses back out.
            val finalInput = if (!feedback.isNullOrBlank() && input["plan"] != null) {
                JsonObject(input.toMutableMap().apply {
                    put("plan", kotlinx.serialization.json.JsonPrimitive(
                        (input["plan"]?.jsonPrimitive?.content ?: "") +
                            io.github.amitsidhpura.claudebrains.RenderLimits.PLAN_NOTES_MARKER + feedback))
                })
            } else input
            buildJsonObject {
                put("behavior", "allow")
                put("updatedInput", finalInput)
                if (updatedPermissions != null) put("updatedPermissions", updatedPermissions)
            }
        } else {
            buildJsonObject {
                put("behavior", "deny")
                put("message", feedback?.takeIf { it.isNotBlank() }
                    ?: io.github.amitsidhpura.claudebrains.RenderLimits.REJECT_MESSAGE)
            }
        }
        writeControlResponse(requestId, response)
    }

    private fun writeControlResponse(requestId: String, response: JsonObject) {
        val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("type", "control_response")
            put("response", buildJsonObject {
                put("subtype", "success")
                put("request_id", requestId)
                put("response", response)
            })
        })
        writeLine(line)
    }

    /**
     * Host-initiated: change the permission mode — manual | acceptEdits | plan | auto, all of
     * which the CLI accepts at runtime (probed 2.1.220). `bypassPermissions` is the exception it
     * refuses to be raised to without `--dangerously-skip-permissions`; nothing sends it.
     */
    fun setPermissionMode(mode: String) = sendControlRequest(buildJsonObject {
        put("subtype", "set_permission_mode")
        put("mode", mode)
    })

    /** Host-initiated: interrupt the in-flight response. */
    fun interrupt() = sendControlRequest(buildJsonObject { put("subtype", "interrupt") })

    /** Host-initiated: kill ONE background task (a sub-agent or a backgrounded shell) by the
     * `task_id` the `background_tasks_changed` roster carries. Schema `stop_task{task_id}`; in
     * the stdio host since 2.1.238 (probed 2026-08-23). The CLI answers success for unknown ids
     * too, so the only confirmation is the next roster frame no longer listing the task. */
    fun stopTask(taskId: String) = sendControlRequest(buildJsonObject {
        put("subtype", "stop_task")
        put("task_id", taskId)
    })

    /** Host-initiated: the captured output of ONE shell (or Monitor) task, running or ended
     * (11.7). Schema `get_task_output{task_id}`; the `task_id` is the one `task_started` /
     * `background_tasks_changed` carry. Success is `{output, total_bytes, truncated}` — MEASURED
     * 2026-10-10 on 2.1.296 over stdio: a running shell answers the bytes so far (`""`, 0, false
     * before the first line), an ended one its whole output with the CLI's own
     * `\n\n[exited with code N]\n` tail, an unknown id the error "get_task_output: no shell or
     * Monitor task with that task_id in this session" (a sub-agent's id answers that too — only
     * shells and Monitors keep a captured stream). The reference client polls this once a second
     * while its output section is open; so does the panel. */
    fun getTaskOutput(taskId: String, onAnswer: (response: JsonObject?, error: String?) -> Unit) =
        sendControlRequest(buildJsonObject {
            put("subtype", "get_task_output")
            put("task_id", taskId)
        }, onAnswer)

    /** Host-initiated: move a FOREGROUND tool call (a Bash the turn is blocking on) to the
     * background, the terminal's Ctrl+B and the reference client's "Run in background" (11.7).
     * Schema `background_tasks{tool_use_id}`; the answer is `{backgrounded}` ("whether a matching
     * foreground task was found and backgrounded" — the binary's own schema text). MEASURED
     * 2026-10-10 on 2.1.296: a running foreground Bash answered `{backgrounded:true}` and, in the
     * same instant, `background_tasks_changed` listing it, `task_updated{patch:{is_backgrounded:
     * true}}`, then the tool_result "Command was manually backgrounded by user with ID: …" and
     * the turn's `result` — the model answers with the command still running. The CLI only
     * registers a foreground shell as a task a few seconds in (`task_started{is_backgrounded:
     * false}` at +3 s), which is the frame the panel's offer waits for. The "disabled" answer
     * is the error "Background tasks are disabled in this session." (MEASURED 2026-10-10 under
     * `CLAUDE_CODE_DISABLE_BACKGROUND_TASKS=1` — where the foreground shell also never gets a
     * `task_started`, so the offer that would send this never appears). */
    fun backgroundTask(toolUseId: String, onAnswer: (response: JsonObject?, error: String?) -> Unit) =
        sendControlRequest(buildJsonObject {
            put("subtype", "background_tasks")
            put("tool_use_id", toolUseId)
        }, onAnswer)

    /** Host-initiated: the conversation as the plain text the terminal's `/export` writes, with
     * the file name that command would offer (checklist 15.4). Schema `export_conversation{}` →
     * `{text, default_filename}` ("for a host that copies or saves it with its own widgets" — the
     * binary's own schema text). MEASURED 2026-10-10 on 2.1.296 over stdio: a turnless session
     * answers `text:""` with `conversation-2026-10-10-160049.txt`; after one turn the text is
     * "\n❯ <prompt>\n\n● <reply>" (the TUI's own glyphs, no header) under
     * `2026-10-10-160050-<slug of the first prompt>.txt`; a `--resume`d process serves its whole
     * history before any turn. The CLI builds the text — the panel never re-derives it from the
     * DOM, so what the user copies is what `/export` in the terminal would have written. */
    fun exportConversation(onAnswer: (response: JsonObject?, error: String?) -> Unit) =
        sendControlRequest(buildJsonObject { put("subtype", "export_conversation") }, onAnswer)

    /**
     * Host-initiated: switch the model for this session (e.g. "sonnet", "opus[1m]", "default").
     * Answered — not fire-and-forget since 2.1.251: a user's `PreModelSwitch` hook runs for this
     * request (`source:"sdk"`) and a deny comes back as `{subtype:"error", error:"Model switch
     * blocked by a PreModelSwitch hook: …"}` (measured 2026-08-30). [onResponse] gets that error
     * so the caller can revert what it changed optimistically (checklist 9.11).
     */
    fun setModel(model: String, onResponse: ((JsonObject?, String?) -> Unit)? = null) =
        sendControlRequest(buildJsonObject {
            put("subtype", "set_model")
            put("model", model)
        }, onResponse)

    /** Host-initiated: merge settings into the CLI's per-process flag layer (probed 2026-08-24:
     * {"fastMode": true} clears the SDK fast-mode gate, false reverts — get_settings.effective
     * reflects both directions). */
    fun applyFlagSettings(settings: JsonObject) = sendControlRequest(buildJsonObject {
        put("subtype", "apply_flag_settings")
        put("settings", settings)
    })

    /** Read-only, no turn: the applied model and effort (`applied`), measured 2026-11-25. */
    fun getSettings(onResponse: (JsonObject?, String?) -> Unit) =
        sendControlRequest(buildJsonObject { put("subtype", "get_settings") }, onResponse)

    /** Read-only, no turn: plan usage (`rate_limits`), measured 2026-11-25 — 0.4 s the first
     *  time in a process, about 0.02 s after. */
    fun getUsage(onResponse: (JsonObject?, String?) -> Unit) =
        sendControlRequest(buildJsonObject { put("subtype", "get_usage") }, onResponse)

    /** Host-initiated: cap extended thinking. null = reset to the session default; 0 = off.
     * (The CLI schema: max_thinking_tokens int|null, "omitted or null … resets".) */
    fun setMaxThinkingTokens(maxTokens: Int?) = sendControlRequest(buildJsonObject {
        put("subtype", "set_max_thinking_tokens")
        put("max_thinking_tokens", maxTokens?.let { JsonPrimitive(it) } ?: JsonNull)
    })


    /**
     * Host-initiated: a side question (checklist 8.11; the TUI's `/btw`). The CLI answers it on a
     * one-turn fork of the conversation — tools denied, transcript write skipped — so nothing
     * lands in the thread (measured 2026-08-29: `system/control_request_progress{started}`, then
     * `control_response{response:{response, synthetic}}`; no record on disk, no turn on the wire).
     * [history] is the panel's earlier `{question, response}` pairs so a follow-up reads as one;
     * the CLI keeps none itself. The answer, or the CLI's error text, comes back on [onAnswer].
     */
    fun askSideQuestion(question: String, history: JsonArray, onAnswer: (response: JsonObject?, error: String?) -> Unit) =
        sendControlRequest(buildJsonObject {
            put("subtype", "side_question")
            put("question", question)
            if (history.isNotEmpty()) put("history", history)
        }, onAnswer)

    /** Host-initiated: open or close Remote Control (8.12); [RemoteControl] holds the shapes.
     *  [name] is what the session is called in the user's claude.ai list; null lets the CLI pick.
     *  A refusal's `code` is the CLI's `error_code`: its text alone is one vague sentence for many causes. */
    fun remoteControl(enabled: Boolean, name: String?, onAnswer: (response: JsonObject?, error: String?, code: String?) -> Unit) =
        sendCodedRequest(buildJsonObject {
            put("subtype", "remote_control")
            put("enabled", enabled)
            if (enabled && !name.isNullOrBlank()) put("name", name)
        }, onAnswer)

    private fun sendControlRequest(request: JsonObject, onResponse: ((JsonObject?, String?) -> Unit)? = null) =
        sendCodedRequest(request, onResponse?.let { cb -> { r, err, _ -> cb(r, err) } })

    private fun sendCodedRequest(request: JsonObject, onResponse: ((JsonObject?, String?, String?) -> Unit)?) {
        val id = java.util.UUID.randomUUID().toString()
        onResponse?.let { pending[id] = it }
        val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("type", "control_request")
            put("request_id", id)
            put("request", request)
        })
        writeLine(line)
    }


    /** Send a user turn with optional attachments. */
    fun sendUserMessage(text: String, attachments: List<Attachment>) {
        val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("type", "user")
            put("message", buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray {
                    if (text.isNotBlank()) {
                        add(buildJsonObject { put("type", "text"); put("text", text) })
                    }
                    // images -> image blocks; pdf/text -> document blocks (matching the VS Code extension)
                    attachments.forEach { att ->
                        when (att.kind) {
                            "pdf" -> add(buildJsonObject {
                                put("type", "document")
                                put("source", buildJsonObject {
                                    put("type", "base64"); put("media_type", "application/pdf"); put("data", att.data)
                                })
                                if (att.name.isNotBlank()) put("title", att.name)
                            })
                            "text" -> add(buildJsonObject {
                                put("type", "document")
                                put("source", buildJsonObject {
                                    put("type", "text"); put("media_type", "text/plain"); put("data", decodeBase64Text(att.data))
                                })
                                if (att.name.isNotBlank()) put("title", att.name)
                            })
                            else -> add(buildJsonObject {   // "image"
                                put("type", "image")
                                put("source", buildJsonObject {
                                    put("type", "base64"); put("media_type", att.mediaType); put("data", att.data)
                                })
                            })
                        }
                    }
                })
            })
        })
        writeLine(line)
    }

    private fun decodeBase64Text(b64: String): String =
        runCatching { String(Base64.getDecoder().decode(b64), Charsets.UTF_8) }.getOrDefault("")

    private fun writeLine(line: String) {
        val w = stdin ?: return
        // A dead pipe is an expected state, not a caller error: a CLI that fails at argument
        // parsing is gone before the very first sendInitialize(), and the throw used to unwind
        // out of start() — leaving ClaudeSessionService.cli unassigned, so the exit frame read
        // stderrTail/sawFrame off a null instance (measured 2026-09-05, stub CLI). The exit
        // path, not the writer, reports the death.
        runCatching { synchronized(w) { w.write(line); w.write("\n"); w.flush() } }
            .onFailure { log.warn("write to claude failed (process dead?): ${it.message}") }
    }

    fun stop() {
        stopped = true
        // A question still in flight will never be answered by this process; say so rather than
        // leave the panel's row pending forever.
        pending.keys.toList().forEach { id -> pending.remove(id)?.invoke(null, "claude stopped before answering", null) }
        runCatching { stdin?.close() }
        process?.destroy()
        // Carries the bridge auth token; don't leave it in the temp dir.
        runCatching { mcpConfigFile?.delete() }
        mcpConfigFile = null
    }

    /**
     * Bounded wait for the process to actually die after [stop] (which only SENDS the signal).
     * For callers that must outlive-proof a file operation — a dying CLI can still flush a
     * write, resurrecting a transcript deleted too early. Call OFF the EDT.
     */
    fun awaitExit(timeoutMs: Long) {
        runCatching { process?.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    companion object {
        const val INIT_REQ_ID = "sdk-init"

        /** The model-switch handoff protocol, appended to every session's system prompt. Its
         *  marker syntax is what `handoffSplit` in webview/js/20-markdown.js parses — change
         *  both together (pinned by HandoffProtocolTest). */
        val HANDOFF_PROTOCOL: String by lazy {
            ClaudeCli::class.java.getResourceAsStream("/handoff/protocol.md")!!
                .use { it.readBytes() }.toString(Charsets.UTF_8)
        }
        /** callback_id of the PreToolUse autosave hook declared in [sendInitialize]. */
        const val HOOK_AUTOSAVE = "autosave"
        /**
         * `request_user_dialog` kinds this host renders (4.10), declared on initialize — "declare
         * exactly the kinds you can render". One entry: the auto-mode server-fallback Continue/Stop
         * notice (CLI 2.1.281+). The VS Code extension at 2.1.296 also declares
         * `fable_overage_consent_prompt` (checklist 9.7, deferred — no card exists for it here).
         * Every kind listed MUST have a branch in the webview's renderDialog.
         */
        val DIALOG_KINDS = listOf("auto_mode_server_fallback")
        /** stderr lines kept for the exit message — the tail is what explains a crash. */
        const val STDERR_TAIL = 8
    }

    private fun gitBashPath(): String? {
        if (!System.getProperty("os.name").startsWith("Windows")) return null
        return listOf(
            "C:/Program Files/Git/bin/bash.exe",
            "C:/Program Files (x86)/Git/bin/bash.exe",
        ).firstOrNull { File(it).exists() }
    }
}
