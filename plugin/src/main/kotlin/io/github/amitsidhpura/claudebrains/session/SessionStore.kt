package io.github.amitsidhpura.claudebrains.session

import io.github.amitsidhpura.claudebrains.RenderLimits
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

/**
 * Reads Claude Code's on-disk conversation history for the current project.
 *
 * Layout (matches the CLI): ~/.claude/projects/<enc-cwd>/<sessionId>.jsonl
 * where enc-cwd = cwd with every non-alphanumeric char replaced by '-'.
 */
object SessionStore {

    data class SessionInfo(
        val id: String,
        /** Last real conversation activity — NOT the file mtime; see [lastActivityOf]. */
        val lastActivity: Long,
        val title: String,
        val sizeBytes: Long = 0,
        val tokens: Long = 0,
    )

    /**
     * Timestamp of the last user/assistant record. The file's mtime is *last touched*, not *last
     * talked*: merely resuming a session makes the CLI append bookkeeping (`mode`,
     * `queue-operation`, `last-prompt`), which bumps mtime by up to an hour or more without any
     * conversation happening — so a session appeared to "update" just by being opened.
     *
     * Only the tail is read, since we want the last such record; falls back to mtime if the tail
     * holds no conversation record (e.g. a huge trailing tool result).
     */
    /**
     * Last records of a transcript, without reading the whole file. The first line is dropped when
     * the file is larger than the window, since seeking mid-file lands inside a record.
     */
    private fun tailLines(f: File, window: Long = 256L * 1024): List<String> {
        val text = runCatching {
            java.io.RandomAccessFile(f, "r").use { raf ->
                val from = maxOf(0L, raf.length() - window)
                raf.seek(from)
                val buf = ByteArray((raf.length() - from).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
        }.getOrNull() ?: return emptyList()
        return text.lineSequence().drop(if (f.length() > window) 1 else 0).toList()
    }

    /**
     * Per-file stats valid for one (mtime, size) — a stale entry is replaced wholesale. Fields fill
     * lazily: list() wants lastActivity for every file but title/tokens only for the shown page.
     * A 170 MB transcript is scanned once, not on every panel open.
     */
    private class FileStats(val mtime: Long, val size: Long) {
        var tokens: Long? = null
        var lastActivity: Long? = null
        var title: String? = null
        var context: Long? = null
    }
    private val statsCache = HashMap<String, FileStats>()

    private fun statsOf(f: File): FileStats {
        val cur = statsCache[f.path]
        if (cur != null && cur.mtime == f.lastModified() && cur.size == f.length()) return cur
        return FileStats(f.lastModified(), f.length()).also { statsCache[f.path] = it }
    }

    private fun lastActivityOf(f: File): Long {
        val s = statsOf(f)
        s.lastActivity?.let { return it }
        var result = f.lastModified()
        for (line in tailLines(f).asReversed()) {
            if (!line.contains("\"timestamp\"")) continue
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
            val type = obj["type"]?.jsonPrimitive?.content
            if (type != "user" && type != "assistant") continue
            val ts = obj["timestamp"]?.jsonPrimitive?.content ?: continue
            val ms = runCatching { java.time.Instant.parse(ts).toEpochMilli() }.getOrNull() ?: continue
            result = ms
            break
        }
        s.lastActivity = result
        return result
    }

    /**
     * Total output tokens across the session. Only assistant records carry `usage`, so reject lines
     * on a substring before paying for a JSON parse — that keeps even the largest local transcript
     * (177 MB) well under a second, and the cache means it is paid once.
     *
     * Counted once per `message.id`: one API message is persisted as one record per content block and
     * each repeats the same cumulative `usage`, so summing records over-reported by 2.45x across local
     * sessions (worst 3.63x). Same trap as the per-request summary in readTranscript.
     */
    private fun tokensOf(f: File): Long {
        val s = statsOf(f)
        s.tokens?.let { return it }
        var total = 0L
        val seen = HashSet<String>()
        runCatching {
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!line.contains("\"output_tokens\"")) continue
                    val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                    val msg = obj["message"]?.jsonObject
                    val mid = msg?.get("id")?.jsonPrimitive?.content
                    if (mid != null && !seen.add(mid)) continue
                    total += msg?.get("usage")?.jsonObject
                        ?.get("output_tokens")?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                }
            }
        }.onFailure { log.warning("tokensOf ${f.name}: $it") }
        s.tokens = total
        return total
    }

    /**
     * First index of a tail chunk of at most [maxBlocks] blocks ending at [endExclusive], aligned
     * forward to a turn boundary (a `user` block) so a chunk never starts mid-turn — tool lines,
     * cards and summaries stay with the user message they answer. Falls back to the unaligned cut
     * if the window contains no user block at all (one giant turn).
     */
    fun alignedStart(items: List<JsonObject>, endExclusive: Int, maxBlocks: Int): Int {
        val candidate = maxOf(0, endExclusive - maxBlocks)
        if (candidate == 0) return 0
        var i = candidate
        while (i < endExclusive) {
            if (items[i]["role"]?.jsonPrimitive?.content == "user") return i
            i++
        }
        return candidate
    }

    /**
     * Context in use at the end of a session: the last assistant record's prompt size
     * (input + cache read + cache creation). Not a sum — every request re-sends the whole
     * conversation, so the newest request's prompt IS the current context size. Lets a resumed
     * thread show its gauge straight away instead of waiting for the next turn.
     */
    fun contextTokens(cwd: String, id: String): Long {
        val f = File(projectDir(cwd), "$id.jsonl")
        if (!f.isFile) return 0
        val s = statsOf(f)
        s.context?.let { return it }
        return computeContextTokens(f).also { s.context = it }
    }

    private fun computeContextTokens(f: File): Long {
        for (line in tailLines(f).asReversed()) {
            // A compaction resets the context, and scanning BACKWARDS we meet the boundary before
            // the request that preceded it — a request whose usage is the PRE-compact size. Reading
            // past it re-seeded a resumed session with the very figure the compaction removed (34%
            // of a 1M window, observed after compacting at 345k). Live already clears the chip on
            // this event; stopping here is the same rule for replay. 0 = unknown, and the chip stays
            // hidden until the next turn's message_start reports the real post-compact prompt.
            if (line.contains("compact_boundary")) {
                val o = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
                if (o?.get("subtype")?.jsonPrimitive?.contentOrNull == "compact_boundary") return 0
            }
            if (!line.contains("\"usage\"")) continue
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
            if (obj["type"]?.jsonPrimitive?.content != "assistant") continue
            val u = obj["message"]?.jsonObject?.get("usage")?.jsonObject ?: continue
            fun n(k: String) = u[k]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val used = n("input_tokens") + n("cache_read_input_tokens") + n("cache_creation_input_tokens")
            if (used > 0) return used
        }
        return 0
    }

    /**
     * Delete a session transcript and its sibling `<id>/` directory (overflow tool results).
     * Irreversible — the caller is responsible for confirming. Returns false if the id looks
     * unsafe or the transcript was not there.
     */
    fun delete(cwd: String, id: String): Boolean {
        // the id arrives from the webview: never let it walk out of the project directory
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return false
        val dir = projectDir(cwd)
        val transcript = File(dir, "$id.jsonl")
        if (transcript.parentFile?.canonicalFile != dir.canonicalFile) return false
        val sidecar = File(dir, id)
        if (sidecar.isDirectory) sidecar.deleteRecursively()
        statsCache.remove(transcript.path)
        return transcript.isFile && transcript.delete()
    }

    /**
     * Name a conversation — the write half of the `custom-title` record [computeTitle] already
     * reads (client-parity item 34).
     *
     * The record is the CLI's own, read verbatim out of the 2.1.226 binary rather than guessed:
     *
     *     let line = JSON.stringify({type:"custom-title", customTitle: title.trim(), sessionId}) + "\n";
     *     await Def(sessionId, line, opts);      // -> open(O_WRONLY|O_APPEND), append
     *
     * Three fields, no uuid, no timestamp, appended. Matching it byte for byte is the point: a
     * rename here and a `/rename` in the terminal produce the same line, so neither client sees a
     * name the other cannot explain.
     *
     * Safe on the LIVE transcript, and that is not an accident of ours — the CLI opens with
     * O_APPEND per write, so it cannot land on top of this line. (The same fact is why *deleting*
     * a live session is not safe and goes the long way round; see [delete].)
     *
     * Returns false rather than throwing on a blank title, an unsafe id, or a missing transcript.
     */
    fun rename(cwd: String, id: String, title: String): Boolean {
        val name = title.trim()
        if (name.isEmpty()) return false            // the CLI refuses this too: "title must be non-empty"
        // the id arrives from the webview: never let it walk out of the project directory
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return false
        val dir = projectDir(cwd)
        val transcript = File(dir, "$id.jsonl")
        if (transcript.parentFile?.canonicalFile != dir.canonicalFile) return false
        if (!transcript.isFile) return false        // no file yet = a conversation with nothing in it
        val line = buildJsonObject {
            put("type", "custom-title")
            put("customTitle", name)
            put("sessionId", id)
        }
        return runCatching {
            transcript.appendText(json.encodeToString(JsonObject.serializer(), line) + "\n")
            // The cache keys on (mtime,size) and the append moves both, so it would re-read anyway;
            // dropping the entry makes that a fact rather than a timing question.
            statsCache.remove(transcript.path)
            true
        }.getOrElse { log.warning("rename $id: $it"); false }
    }

    private val json = Json { ignoreUnknownKeys = true }

    // java.util.logging, NOT the IntelliJ Logger: SessionStore stays platform-free so the plain
    // JUnit tests (and the probe task) can run it outside an IDE fixture.
    private val log = java.util.logging.Logger.getLogger("claudecode.SessionStore")

    /**
     * Cap on base64 image payload embedded in one replayed transcript; chips past it fall back to
     * name-only. The whole transcript ships as a single `executeJavaScript` string literal, so this
     * keeps a screenshot-heavy session from producing a huge frame.
     */
    private const val IMAGE_BUDGET = 4 * 1024 * 1024

    /**
     * Blocks [readTranscript] keeps. A runaway guard, NOT a paging window — every real transcript
     * measured fits inside it (the largest local one, 38 MB / 11,638 records, parses to ~6,000).
     *
     * The number was 4,000 and the cap was applied by stopping the read, which kept the OLDEST
     * 4,000 blocks and silently dropped everything after them: a session resumed on 2026-08-12
     * replayed as if it had ended on 2026-08-06, with the "Resumed" line drawn under a six-day-old
     * turn. Blocks are now dropped from the FRONT — what is on screen is the tail, so the tail is
     * what must survive. See the eviction in [readTranscript].
     *
     * 20,000 blocks is ~21 MB once serialized (extrapolated from the 4.29 MB measured at 4,000;
     * cxtify panel/docs/rendering-limits.md § Volume), which is affordable because the per-block cost is bounded: `RenderLimits`
     * caps IN/OUT/description, and [IMAGE_BUDGET] is applied to whatever survives the window.
     */
    const val MAX_BLOCKS = 20_000

    /** Root holding `.claude/projects`. Overridable so tests can point at a fixture tree. */
    internal var claudeHome: File = File(System.getProperty("user.home"))

    fun projectDir(cwd: String): File {
        val enc = cwd.replace(Regex("[^a-zA-Z0-9]"), "-")
        return File(File(claudeHome, ".claude/projects"), enc)
    }

    /**
     * The session's task list, read from the store the CLI keeps on disk:
     * `~/.claude/tasks/<sessionId>/<n>.json`, one file per task, each carrying
     * `{id, subject, description, activeForm, status, blocks, blockedBy}`.
     *
     * This is the CURRENT state and nothing else — the store is overwritten in place, so it can
     * answer "what does the list look like now" but never "what did it look like at that point in
     * the turn". Replay therefore reconstructs its own snapshots from the transcript's increments
     * (see the `Task*` handling in [readTranscript]); this is the LIVE source.
     *
     * Sorted numerically, because `10.json` sorts before `2.json` as text and a checklist that
     * jumps its own order reads as a bug.
     */
    fun tasks(sessionId: String): JsonArray {
        if (!sessionId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return JsonArray(emptyList())
        val dir = File(File(claudeHome, ".claude/tasks"), sessionId)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?: return JsonArray(emptyList())
        val items = files
            .sortedBy { it.nameWithoutExtension.toIntOrNull() ?: Int.MAX_VALUE }
            .mapNotNull { f ->
                runCatching { json.parseToJsonElement(f.readText()).jsonObject }.getOrNull()
            }
        return JsonArray(items)
    }

    fun list(cwd: String, limit: Int = 40): List<SessionInfo> {
        val files = projectDir(cwd).listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?: return emptyList()
        // sort on the same value we display, so ordering matches the dates the user reads
        return files.map { it to lastActivityOf(it) }
            .sortedByDescending { it.second }
            .take(limit)
            .map { (f, activity) ->
                SessionInfo(f.nameWithoutExtension, activity, titleOf(f), f.length(), tokensOf(f))
            }
    }

    /**
     * True once a session has records on disk. The CLI hands out a session id at startup but
     * doesn't create the file until the first turn, and `--resume <id>` on a file that isn't
     * there yet exits 1 — so anything restarting the CLI mid-session must check this first.
     */
    fun exists(cwd: String, id: String): Boolean =
        File(projectDir(cwd), "$id.jsonl").let { it.isFile && it.length() > 0 }

    /** What a restart of the live session [id] may hand to `--resume`: [id] once it has records,
     *  else null, a fresh start — nothing was said yet, so nothing is lost. */
    fun resumable(cwd: String, id: String?): String? = id?.takeIf { exists(cwd, it) }

    /**
     * Title of one session by id, or null if its transcript isn't on disk yet — a brand-new
     * session has no file until the CLI writes its first record. Rides the same (mtime,size)
     * cache as [list], so polling it while a live session grows re-reads only after a write.
     */
    fun titleOf(cwd: String, id: String): String? =
        File(projectDir(cwd), "$id.jsonl").takeIf { it.isFile }?.let { titleOf(it) }

    /**
     * Derive a human title. The CLI writes an `ai-title` record (current versions) and older
     * sessions carry a `summary` record; fall back to the first user message.
     */
    private fun titleOf(f: File): String {
        val s = statsOf(f)
        s.title?.let { return it }
        return computeTitle(f).also { s.title = it }
    }

    /**
     * Lines parsed in full. Everything the DERIVED title can come from (the first user message, a
     * legacy `summary`) is at the head of the transcript, so paying for a JSON parse past this is
     * only worth it for the two records that can still change the answer — see [computeTitle].
     */
    private const val TITLE_HEAD_LINES = 400

    private fun computeTitle(f: File): String {
        var firstUser: String? = null
        var aiTitle: String? = null
        var customTitle: String? = null
        var summary: String? = null
        runCatching {
            f.bufferedReader().useLines { lines ->
                var n = 0
                for (line in lines) {
                    if (line.isBlank()) continue
                    // A rename is appended WHERE IT HAPPENS, which on a long-lived thread is
                    // thousands of records in (measured: a 10,458-line transcript whose renames sat
                    // on lines 10455-10458, so a head-only scan showed the derived title forever and
                    // the rename looked like it had done nothing). Neither a head window nor a tail
                    // one is safe — the record can be anywhere — so scan the whole file, and past the
                    // head reject on a substring before paying for a JSON parse. That is the rule
                    // tokensOf already uses to stay under a second on the largest local transcript
                    // (177 MB), and list() pays exactly that scan for every session anyway.
                    val head = ++n <= TITLE_HEAD_LINES
                    if (!head && !line.contains("\"custom-title\"") && !line.contains("\"ai-title\"")) continue
                    val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                    when (obj["type"]?.jsonPrimitive?.content) {
                        // the user's own rename — a `/rename` in the TUI, the panel's own header
                        // rename, or a fork's "… (fork)" stamp (client-parity item 34). An explicit
                        // name outranks every derived one, and later renames supersede earlier ones,
                        // so keep scanning.
                        "custom-title" -> obj["customTitle"]?.jsonPrimitive?.content?.trim()
                            ?.takeIf { it.isNotBlank() }?.let { customTitle = it }
                        "summary" -> if (head) obj["summary"]?.jsonPrimitive?.content?.trim()
                            ?.takeIf { it.isNotBlank() }?.let { if (summary == null) summary = it }
                        // keep scanning: later ai-title records supersede earlier ones
                        "ai-title" -> obj["aiTitle"]?.jsonPrimitive?.content?.trim()
                            ?.takeIf { it.isNotBlank() }?.let { aiTitle = it }
                        // fall back to the first REAL user message: skip caveat/stdout/task wrappers
                        // (isMeta + cleanInjected) exactly as replay does, so the title isn't a
                        // <local-command-caveat> blob. Head-only: a user message that merely quotes
                        // the string "ai-title" must not become a late first-user candidate.
                        "user" -> if (head && firstUser == null && obj["isMeta"]?.jsonPrimitive?.content != "true") {
                            firstUser = userText(obj)?.let { cleanInjected(it) }?.trim()?.takeIf { it.isNotBlank() }
                        }
                    }
                }
            }
        }.onFailure { log.warning("titleOf ${f.name}: $it") }
        return customTitle ?: summary ?: aiTitle ?: firstUser?.take(80)?.ifBlank { null } ?: "(untitled session)"
    }

    /**
     * Fold a `Task*` result into the reconstructed list. `TaskCreate` is the only one whose id is
     * not knowable until here ("Task #3 created successfully: Build the endpoints"); `TaskList`
     * returns the whole list ("#1 [pending] Subject") and is treated as authoritative, which also
     * repairs any drift from records the replay window never shipped.
     */
    private val CREATED = Regex("""Task #(\S+) created successfully:\s*(.*)""")
    private val LISTED = Regex("""(?m)^#(\S+)\s+\[([^]]+)]\s+(.*)$""")

    private fun applyTaskResult(
        item: Item,
        result: String,
        state: LinkedHashMap<String, MutableMap<String, String>>,
    ) {
        if (item.text == "TaskList") {
            val rows = LISTED.findAll(result).toList()
            if (rows.isEmpty()) return
            state.clear()
            rows.forEach { m ->
                state[m.groupValues[1]] = linkedMapOf(
                    "id" to m.groupValues[1],
                    "status" to m.groupValues[2].trim(),
                    "subject" to m.groupValues[3].trim(),
                )
            }
            return
        }
        if (item.text != "TaskCreate") return
        val m = CREATED.find(result) ?: return
        val id = m.groupValues[1]
        val inp = item.pendingCreate
        state[id] = linkedMapOf(
            "id" to id,
            "status" to "pending",
            "subject" to (m.groupValues[2].trim().ifBlank {
                (inp?.get("subject") as? JsonPrimitive)?.contentOrNull.orEmpty()
            }),
        ).also { t ->
            (inp?.get("activeForm") as? JsonPrimitive)?.contentOrNull?.let { t["activeForm"] = it }
        }
        item.pendingCreate = null
    }

    /** The reconstructed list in the shape the checklist renderer takes. */
    private fun taskSnapshot(state: LinkedHashMap<String, MutableMap<String, String>>): JsonArray =
        JsonArray(state.values.map { t ->
            buildJsonObject {
                put("content", t["subject"] ?: "")
                put("status", t["status"] ?: "pending")
                t["activeForm"]?.let { put("activeForm", it) }
            }
        })

    /** A [RenderLimits.Cut] on the wire — the same `{lines, bytes}` shape the live path builds. */
    private fun cutJson(c: RenderLimits.Cut): JsonObject = buildJsonObject {
        put("lines", c.lines)
        put("bytes", c.bytes)
    }

    /** One replayable block. Mirrors what the live renderer draws; serialized straight to the webview. */
    private class Item(val role: String) {
        var text: String = ""              // user text / assistant markdown / thinking / tool name
        var desc: String? = null           // tool description or file path
        var isPath: Boolean = false
        // The path UNCAPPED, when desc is one. `desc` is cut to DESC_MAX for display, and a path is
        // exactly the string where the tail matters most: the webview shortens it for display and
        // clicks THIS, so a 140-char cap can never send a half path to the editor.
        var fullPath: String? = null
        var cmd: String? = null            // Bash IN
        var out: String? = null            // Bash OUT
        var cmdCut: RenderLimits.Cut? = null   // what CMD_MAX dropped from cmd, if anything
        var outCut: RenderLimits.Cut? = null   // what OUT_MAX dropped from out, if anything
        // The CLI truncates before we do: it caps stdout around 30k and spills the whole result to
        // a file, recording the true size. outTotal is that size (honest even when the file is gone);
        // outFile is set ONLY when the path still exists, so the marker can never be a dead link.
        var outTotal: Long? = null
        var outFile: String? = null
        var note: String? = null           // the CLI's exit-code explanation ("No matches found")
        var interrupted: Boolean = false   // the command was killed rather than finishing
        var trigger: String? = null        // compaction: "auto" (context ran out) or "manual" (/compact)
        // `system/informational` prominence: info | notice | suggestion | warning (item 22)
        var level: String? = null
        // Appended after the description and OUTSIDE its cap — a Read's "(lines 40-80)" is what
        // distinguishes reading a slice from reading the whole file, so a long path must not eat it.
        var suffix: String? = null
        // The same range as NUMBERS (1-based), so clicking the path can select it in the editor.
        // The formatted suffix is for reading; these are for navigating — parsing the string back
        // would be a second encoding of the same fact.
        var line: Long? = null
        var endLine: Long? = null
        // TodoWrite's whole list, straight from the tool input. It arrives complete on every call,
        // so the checklist needs no aggregation — unlike TaskCreate/TaskUpdate, which are increments.
        var todos: JsonElement? = null
        /** TaskCreate's input, held until its result reveals the id the CLI assigned. */
        var pendingCreate: JsonObject? = null
        // Record uuid this block came from. Only needed so a refusal fallback (or an assistant
        // `supersedes` list) can withdraw it — nothing else reads it, and it never reaches the wire.
        var uuid: String? = null
        var isError: Boolean = false
        var patch: JsonElement? = null     // structuredPatch hunks (authoritative diff + line numbers)
        // Bash's `bashEditDiff` sidecar (1.29, CLI 2.1.269+): {files:[{filePath, hunks, created}],
        // moreFiles, changedFiles} — passed through whole; the renderer (appendBashDiff) caps it.
        var bashDiff: JsonObject? = null
        var tweaked = false                // the applied edit differs from the proposed one (3.5)
        var input: JsonObject? = null      // the tool_use input, for the tweak comparison; never serialized
        var files: List<String>? = null    // paths the request's edit tools touched (3.6, on `done`)
        var content: String? = null        // Write body (no patch available)
        var oldStr: String? = null         // Edit fallback when no patch
        var newStr: String? = null
        var file: String? = null
        var toolId: String? = null         // the tool_use id, so a replayed cut box can ask for its whole text (1.27)
        var images = mutableListOf<JsonObject>()
        var selection: io.github.amitsidhpura.claudebrains.RenderLimits.IdeSelection? = null // the editor selection that rode the prompt (6.6)
        var remote: Boolean = false        // the prompt came through Remote Control (8.12)
        var questions: JsonElement? = null // AskUserQuestion input
        var answers: JsonElement? = null   // chosen answers (from toolUseResult)
        var plan: String? = null           // ExitPlanMode plan markdown
        var planFeedback: String? = null   // the typed reason a plan OR an edit was refused (deny message, 3.7)
        var planComments: List<io.github.amitsidhpura.claudebrains.RenderLimits.PlanComment>? = null // anchored plan comments (5.6)
        var denied: Boolean = false        // permission was refused — card reads ✗, not ✓
        var resolved: Boolean = false      // a tool_result arrived — without one a plan card is UNDECIDED
        var icon: String? = null           // status glyph key ("stop")
        var durMs: Long? = null            // thinking duration / request wall-clock
        var redacted: Boolean = false      // an API `redacted_thinking` block: no text, ever (1.21)
        var tokens: Long? = null           // output tokens for the request summary
        // Blocks the window dropped, on the `truncated` head block. The COUNT travels and the
        // wording lives in chat.html, the same split the `auth` status line uses: the panel says
        // it once, and replay cannot word it differently from live.
        var dropped: Long? = null
        var seed: String? = null           // first assistant uuid — picks the summary's whimsical verb
        var prevSeed: String? = null       // previous summary's seed, so two in a row can't share a verb
        var fast: Boolean = false          // the request was served in fast mode (backlog #7) — "· fast" on the summary
        // The record's timestamp, epoch ms — on user and assistant items only (1.30): the webview
        // stamps the prompt bubble and the turn's first reply text with it, and lays date lines
        // between turns from it. Live uses the page clock for the same two stamps.
        var ts: Long? = null

        fun toJson(): JsonObject = buildJsonObject {
            put("role", role)
            put("text", text)
            ts?.let { put("ts", it) }
            uuid?.let { put("uuid", it) }   // 8.15: what a bookmark names; replay stamps it as data-uuid
            plan?.let { put("plan", it) }
            planFeedback?.let { put("planFeedback", it) }
            planComments?.let { cs ->
                put("planComments", buildJsonArray {
                    cs.forEach { c ->
                        add(buildJsonObject {
                            put("a", c.anchor); put("t", c.note)
                            if (c.occurrence > 0) put("n", c.occurrence)
                        })
                    }
                })
            }
            if (denied) put("denied", true)
            // A plan whose tool_use never got a tool_result was neither approved nor refused —
            // the session died (or was reloaded) with the card still pending. Without this flag
            // replay's approved/denied branch showed "✓ Approved" for a decision never made
            // (user report 2026-08-23).
            if (plan != null && !resolved) put("undecided", true)
            icon?.let { put("icon", it) }
            if (redacted) put("redacted", true)
            durMs?.let { put("durMs", it) }
            tokens?.let { put("tokens", it) }
            dropped?.let { put("dropped", it) }
            seed?.let { put("seed", it) }
            prevSeed?.let { put("prevSeed", it) }
            if (fast) put("fast", true)
            files?.takeIf { it.isNotEmpty() }?.let { put("files", JsonArray(it.map { p -> JsonPrimitive(p) })) }
            desc?.let { put("desc", it) }
            suffix?.let { put("suffix", it) }
            todos?.let { put("todos", it) }
            line?.let { put("line", it) }
            endLine?.let { put("endLine", it) }
            if (isPath) put("isPath", true)
            fullPath?.let { put("fullPath", it) }
            cmd?.let { put("cmd", it) }
            out?.let { put("out", it) }
            toolId?.let { put("toolId", it) }
            cmdCut?.let { put("cmdCut", cutJson(it)) }
            outCut?.let { put("outCut", cutJson(it)) }
            outTotal?.let { put("outTotal", it) }
            outFile?.let { put("outFile", it) }
            note?.let { put("note", it) }
            if (tweaked) put("tweaked", true)
            if (interrupted) put("interrupted", true)
            trigger?.let { put("trigger", it) }
            level?.let { put("level", it) }
            if (isError) put("isError", true)
            patch?.let { put("patch", it) }
            bashDiff?.let { put("bashDiff", it) }
            content?.let { put("content", it) }
            oldStr?.let { put("oldStr", it) }
            newStr?.let { put("newStr", it) }
            file?.let { put("file", it) }
            questions?.let { put("questions", it) }
            answers?.let { put("answers", it) }
            if (images.isNotEmpty()) put("images", buildJsonArray { images.forEach { add(it) } })
            if (remote) put("remote", true)
            selection?.let { s -> put("selection", buildJsonObject { put("path", s.path); put("start", s.start); put("end", s.end); if (s.file) put("file", true) }) }
        }
    }

    /**
     * An anchor into the block list marking where records the file wrote OUT OF ORDER insert
     * back in. Transcript file order is chronological except where measured otherwise — a
     * late-flushed retry lands after the error that ended its storm, a manual compaction's
     * command records land after the boundary they triggered — and in those spots a record
     * that FOLLOWS the anchor in file order but PRECEDES its timestamp is inserted at the
     * anchor instead of appended, so replay shows live's order. One mechanism, per-case
     * activation: an anchor is only ever [arm]ed where a real transcript proved the file
     * lies, never on the assumption that timestamps outrank file order in general.
     */
    private class DisplacedAnchor {
        private var idx = -1
        private var ts: java.time.Instant? = null

        /** Track [at] — the slot the anchor item is about to occupy — with that record's timestamp. */
        fun arm(at: Int, recTs: java.time.Instant?) { idx = at; ts = recTs }

        fun clear() { idx = -1; ts = null }

        /**
         * Insert [item] at the anchor when [recTs] proves it predates the anchor record;
         * append otherwise. The range guard degrades to append if a removal shifted the
         * tracked index. [clearOnAppend] is for anchors whose displaced records form one
         * contiguous run: an appended record at or past the anchor's instant means the run
         * is behind us, so tracking stops and nothing later can insert into a turn that has
         * moved on. A retry anchor instead stays armed — the next storm re-arms it and
         * eviction forgets it.
         */
        fun addOrInsert(
            out: ArrayList<Item>, item: Item, recTs: java.time.Instant?,
            clearOnAppend: Boolean = false,
        ) {
            val a = ts
            if (idx in 0..out.size && a != null && recTs != null && recTs.isBefore(a)) {
                out.add(idx, item)
                idx++
            } else {
                out.add(item)
                if (clearOnAppend) clear()
            }
        }

        /** Eviction dropped [k] items off the head: shift the index, forget an evicted anchor. */
        fun onEvict(k: Int) {
            if (idx < 0) return
            idx -= k
            if (idx < 0) clear()
        }
    }

    /**
     * Parse a session's JSONL into renderable blocks: user text/images, thinking, assistant
     * markdown, tool lines (description, Bash IN/OUT, failure), Edit/Write diffs, and answered
     * AskUserQuestion cards. Tool results arrive in later records, so tool items are indexed by
     * `tool_use_id` and patched in place as their results are read.
     *
     * The whole file is read even when it holds more than [max] blocks: a mid-file range cannot be
     * parsed in isolation (results patch earlier blocks by `tool_use_id`, the task list is rebuilt
     * from increments, a compact summary attaches to its boundary by `parentUuid`), so the scan is
     * the price of the answer either way. What [max] bounds is what is HELD — see the eviction below.
     */
    fun readTranscript(cwd: String, id: String, max: Int = MAX_BLOCKS): List<JsonObject> {
        val f = File(projectDir(cwd), "$id.jsonl")
        if (!f.isFile) return emptyList()
        val out = ArrayList<Item>()
        val byToolId = HashMap<String, Item>()

        // A message steered into a turn MID-FLIGHT (the plan card's approve-with-notes, or any
        // input the CLI consumed without queueing to the next turn) persists ONLY as an
        // `attachment` record ({type:"queued_command", commandMode:"prompt"}) — no user record
        // ever follows, so replay silently lost text the model demonstrably acted on. A message
        // queued to the NEXT turn writes BOTH records (measured 2026-08-16 across local
        // transcripts: 3 attachment-only, 2 attachment+user for the same text). So the attachment
        // renders as the user bubble only when no user record in the file carries the same text —
        // the delivered copy is the better one (right position, normal pipeline). The pre-pass
        // runs only when the file mentions queued_command at all, which almost none do.
        val deliveredTexts: Set<String> = if (f.readText().contains("\"queued_command\"")) {
            f.bufferedReader().useLines { pre ->
                pre.mapNotNull { l ->
                    runCatching { json.parseToJsonElement(l).jsonObject }.getOrNull()
                        ?.takeIf { it["type"]?.jsonPrimitive?.contentOrNull == "user" }
                        ?.let { userTextFull(it) }
                }.toSet()
            }
        } else emptySet()

        // Per-request accounting for the trailing "✻ … for Ns · ↓ N tokens" summary. A request runs
        // from a user turn to the next one; `prevTs` also gives thinking blocks an approximate
        // duration (record-to-record wall time — the JSONL has no per-block timer).
        var prevTs: java.time.Instant? = null
        var reqStart: java.time.Instant? = null
        var reqLast: java.time.Instant? = null
        var reqTokens = 0L
        var reqWork = false
        // Whether the request's LAST assistant record was an API error (8.2). Live never draws a
        // completion summary on an error-terminated turn — onResult's `is_error` branch is error
        // block + Retry, no verb line — but replay counted the error record as reqWork and stamped
        // "✻ Conjured for 1s" on a turn that produced nothing. Last-record-wins rather than sticky,
        // so a request that somehow recovers after an error record keeps its summary.
        var reqError = false
        // The file ORDER of a retry storm lies (9.1's replay half): the CLI buffers `api_error`
        // records and flushes them AFTER the error record that concluded the storm — measured
        // 2026-08-09 on a real network-off session: the error record sits at file position 21
        // (ts 09:47:24) while its ten retries sit at 24–33 with EARLIER timestamps
        // (09:44:20–09:46:45), parent-chained user → attempt 1 → … → attempt 10 → resend-user.
        // Timestamps and the parent chain are chronological; only file order is not. So track
        // where the last error-terminated turn's items begin: a retry whose timestamp PRECEDES
        // that error is inserted there instead of appended, and replay shows live's order —
        // the retries, then the failure that ended them. The timestamp guard keeps a LATER
        // request's retries (which are younger than the error) out of the old turn.
        val apiErrAnchor = DisplacedAnchor()
        var reqSeed: String? = null            // first assistant uuid of the request (verb seed)
        // Whether the request's LAST assistant record was served in fast mode (backlog #7): its
        // `message.usage.speed` ("fast" / "standard" — the key is on every persisted assistant
        // record, checked 2026-11-22 on 2.1.330 transcripts). Live reads the same key off the
        // turn's `result`, which closes the request, so last-record-wins is the matching rule.
        var reqFast = false
        val reqMsgIds = HashSet<String>()      // message.ids already counted — see the "assistant" branch
        // A compaction boundary awaiting its summary. The CLI writes the marker and the summary as
        // two records, linked by parentUuid; holding the marker here lets the summary fold into it
        // instead of becoming a message the user never sent.
        var openCompact: Item? = null
        var openCompactUuid: String? = null
        // The marker's slot in `out`. The CLI writes the boundary + summary records when
        // compaction FINISHES, physically BEFORE the /compact command records that triggered it —
        // which keep their typed-at timestamps (measured 2026-08-21: boundary 13:20:19 at file
        // position 295, its /compact command 13:18:11 at 298). A user bubble that follows the
        // marker in FILE order but precedes it in TIME is inserted back in front of the marker,
        // so replay shows live's order: the /compact bubble, then the marker. Same trick as
        // apiErrAnchor above. Also catches a prompt queued DURING compaction, which live echoes
        // before the boundary arrives. Auto-trigger boundaries have no command record; the
        // timestamp guard simply never fires for them.
        val compactAnchor = DisplacedAnchor()
        // Reconstructed task list. The on-disk store ([tasks]) holds only the CURRENT state, so the
        // only way to show what the list looked like at each point in a resumed turn is to replay
        // the increments the transcript already records: TaskCreate's RESULT carries the id the CLI
        // assigned ("Task #3 created successfully: …"), TaskUpdate's INPUT carries taskId+status,
        // and TaskList's result is a full authoritative resync.
        val taskState = LinkedHashMap<String, MutableMap<String, String>>()
        var pendingTaskItem: Item? = null
        // Seed of the previous summary, so the renderer can refuse to draw the same verb twice in a
        // row. It travels on the item rather than being inferred from render order, because windowed
        // replay renders earlier chunks LAST (prepended) — document order isn't render order.
        var prevDoneSeed: String? = null
        // Paths the request's Edit/Write/MultiEdit calls named, for the done item's files line (3.6).
        val reqFiles = LinkedHashSet<String>()

        fun flushSummary() {
            val s = reqStart
            val e = reqLast
            // A finished request always took time, so emit the summary whenever real work happened
            // (reqWork = an assistant record appeared). The renderer omits the "↓ N tokens" segment
            // when it is 0, so there is no noisy "↓ 0 tokens" — but the "for Ns" time still shows.
            // A truly empty turn (no assistant record) has reqWork == false and is skipped here.
            if (reqWork && !reqError && s != null && e != null) {
                // Seed the verb on the first assistant uuid — the CLI puts the same uuid on the live
                // stream event, so a turn keeps the verb it was born with across every resume. Falls
                // back to the request's start instant, which is at least stable within the file.
                val sd = reqSeed ?: s.toEpochMilli().toString()
                out.add(Item("done").apply {
                    durMs = java.time.Duration.between(s, e).toMillis().coerceAtLeast(0)
                    tokens = reqTokens
                    seed = sd
                    prevSeed = prevDoneSeed
                    fast = reqFast
                    files = reqFiles.toList()
                })
                prevDoneSeed = sd
            }
            reqFiles.clear()
            reqStart = null; reqLast = null; reqTokens = 0L; reqWork = false; reqError = false
            reqSeed = null; reqMsgIds.clear(); reqFast = false
        }

        // Blocks dropped by the window. Reaching the top of a windowed list is otherwise
        // indistinguishable from reaching the start of the conversation — the webview's "load
        // earlier" is silent by design — so this count becomes a `truncated` head block below, and
        // a log line. A cap that trims history in silence is the failure this window was rewritten
        // to stop; going quiet at the other end would be the same failure, one edge along.
        var droppedCount = 0

        /**
         * Hold [max] blocks by dropping the OLDEST, never by stopping the read. Eviction is done in
         * chunks rather than one block at a time so the O(n) shift of an ArrayList is amortised, and
         * the retained list is aligned FORWARD to a `user` block — the same turn-boundary rule
         * [alignedStart] applies when shipping, so the top of the window is never a tool result
         * whose tool line was just evicted, and never an assistant reply to a question that is no
         * longer there.
         *
         * The cut is the FIRST `user` block at or after the minimum that has to go, scanned with no
         * bound short of the list itself. A bounded scan is what the first version did — one chunk,
         * then give up and cut where it stood — and on a real transcript it gave up constantly:
         * 253 retained blocks of `metrobuildsuppliers` hold just 9 user messages (~28 blocks a
         * turn), so a 37-block window missed the boundary most times and the panel opened on an
         * assistant reply with no question above it. Unbounded costs at most one turn of extra
         * blocks and is the only version that always lands on a boundary.
         *
         * Eviction is therefore triggered on `max + chunk`, not `max`: the slack is what amortises
         * the O(n) shift, since each cut now removes at least a chunk. So the list is held in
         * [max - one turn, max + chunk] and can finish slightly OVER the cap — 321 of 300 on a real
         * session — because whatever arrives after the last cut is kept. `max` bounds the order of
         * magnitude, not the exact count.
         *
         * One giant turn (no `user` block after the cut at all) falls back to the unaligned cut
         * rather than emptying the list.
         */
        fun evictOldest() {
            val chunk = maxOf(1, max / 8)
            if (out.size <= max + chunk) return
            val plain = out.size - max
            var k = plain
            while (k < out.size && out[k].role != "user") k++
            if (k >= out.size) k = plain
            out.subList(0, k).clear()
            droppedCount += k
            // The anchors index `out`; shift them, and forget one entirely once its turn is
            // gone — a stale index would insert a displaced record into an unrelated turn.
            apiErrAnchor.onEvict(k)
            compactAnchor.onEvict(k)
        }

        runCatching {
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    evictOldest()
                    if (line.isBlank()) continue
                    val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                    val ts = obj["timestamp"]?.jsonPrimitive?.content
                        ?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
                    val sincePrev = if (prevTs != null && ts != null)
                        java.time.Duration.between(prevTs, ts).toMillis() else null
                    if (ts != null) prevTs = ts
                    when (obj["type"]?.jsonPrimitive?.content) {
                        "user" -> {
                            val content = obj["message"]?.jsonObject?.get("content")
                            // tool results first: they patch an earlier tool item, not a new block
                            if (content is JsonArray) {
                                for (block in content) {
                                    val b = block.jsonObject
                                    if (b["type"]?.jsonPrimitive?.content == "tool_result") {
                                        val denied = obj["toolDenialKind"] != null
                                        applyToolResult(b, obj["toolUseResult"], byToolId, denied = denied)
                                        // An edit that was refused or failed changed nothing: take
                                        // it back out of the turn's "files changed" list, which was
                                        // filled at tool_use time. Live has the before/after texts
                                        // and drops it by comparison (TurnChanges.endTurn); replay
                                        // only has the result's verdict. Found by the 3.7 hand test
                                        // 2026-09-05: a rejected Edit replayed as "1 file changed".
                                        b["tool_use_id"]?.jsonPrimitive?.content?.let(byToolId::get)?.let { ti ->
                                            if ((denied || ti.isError) && ti.text in EDIT_TOOLS) ti.fullPath?.let(reqFiles::remove)
                                        }
                                    }
                                }
                            }
                            // Task* results complete the reconstruction and emit the snapshot. Done
                            // here rather than in applyToolResult because the snapshot is a BLOCK in
                            // the stream, not a field on the tool it follows.
                            pendingTaskItem?.let { ti ->
                                val txt = content?.let { c ->
                                    (c as? JsonArray)?.mapNotNull { blk ->
                                        (blk as? JsonObject)?.takeIf {
                                            it["type"]?.jsonPrimitive?.contentOrNull == "tool_result"
                                        }?.let { resultText(it["content"]) }
                                    }?.joinToString("\n")
                                }.orEmpty()
                                if (txt.isNotBlank()) {
                                    applyTaskResult(ti, txt, taskState)
                                    if (taskState.isNotEmpty()) {
                                        out.add(Item("tasks").apply { todos = taskSnapshot(taskState) })
                                    }
                                    pendingTaskItem = null
                                }
                            }
                            // an interrupt ends the request with "⏹ Stopped" and no summary,
                            // exactly as the live path does — not as a user message
                            if (obj["interruptedByShutdown"]?.jsonPrimitive?.content == "true") {
                                reqWork = false; flushSummary()
                                out.add(Item("status").apply { text = "Stopped"; icon = "stop" })
                                continue
                            }
                            // A mid-turn Stop is ALSO persisted as a user record whose whole text is
                            // a literal marker string (client-parity item 33) — the human never typed
                            // it. Measured: 28 such records locally and only 5 carry
                            // interruptedByShutdown (caught above), so keying on the flag alone left
                            // 23 replaying as blue user boxes. WHOLE-BLOCK equality, never contains:
                            // all 28 real markers are exactly one of these two strings, and 3 local
                            // messages merely QUOTE the marker and must stay user text. Both variants
                            // draw the same "⏹ Stopped" the live path draws — the tool-use one's
                            // cancelled tool line is already on screen just above it.
                            val stopMarker = userTextFull(obj)?.trim()
                            if (stopMarker == "[Request interrupted by user]" ||
                                stopMarker == "[Request interrupted by user for tool use]"
                            ) {
                                reqWork = false; flushSummary()
                                out.add(Item("status").apply { text = "Stopped"; icon = "stop" })
                                continue
                            }
                            // Since CLI 2.1.330 a transcript can also hold markers for a turn or an
                            // agent that ended with nobody stopping it (the session or its process
                            // went away). The human typed none of them, so none may replay as a user
                            // box; each draws as a status line in the CLI's own words, brackets off —
                            // not "Stopped", which would say the user asked. Same whole-block
                            // equality as above. Read from the 2.1.330 binary's marker list, where
                            // the CLI itself tests a user record's text against them; NO real record
                            // has been seen (none in the local transcripts, 2026-11-22), so the
                            // record shape here is the stop marker's, assumed. The same texts as an
                            // errored tool_result already draw in that call's OUT row.
                            if (stopMarker in ENDED_MARKERS) {
                                reqWork = false; flushSummary()
                                out.add(Item("status").apply { text = stopMarker!!.removeSurrounding("[", "]"); icon = "stop" })
                                continue
                            }
                            // A scheduler fire (backlog #2): the prompt a `/loop` wakeup or a scheduled
                            // job submitted is persisted as a META user record carrying
                            // `wakeupSource` ("schedule_wakeup" | "loop_wakeup" — taped 2026-11-22 on
                            // 2.1.330 with `/loop 1m …`; its uuid is the live frame's command_uuid).
                            // Nobody typed it, so it is no bubble — but it DID start a request:
                            // close the previous one and say what woke the conversation, as live
                            // does from `command_lifecycle{started, wakeup_source}`. The text is the
                            // CODE; the wording lives in the webview (icon "wake", like "auth").
                            val wake = (obj["wakeupSource"] as? JsonPrimitive)?.contentOrNull
                            if (wake != null && obj["isMeta"]?.jsonPrimitive?.content == "true") {
                                flushSummary()
                                out.add(Item("status").apply { text = wake; icon = "wake" })
                                reqStart = ts
                                continue
                            }
                            // A Stop hook that blocked (backlog #3): its message to the model is a
                            // META user record "Stop hook feedback:\n[<command>]: <stderr>" (taped
                            // 2026-11-22 on 2.1.330). Nobody typed it and the request goes on, so no
                            // bubble and no summary flush — the line and box the live path draws
                            // from the same text. `text` is the message with the prefix off; the
                            // wording lives in the webview (icon "stophook", like "wake").
                            if (obj["isMeta"]?.jsonPrimitive?.content == "true") {
                                val fb = io.github.amitsidhpura.claudebrains.RenderLimits.stopHookFeedback(userTextFull(obj))
                                if (!fb.isNullOrBlank()) {
                                    out.add(Item("status").apply { text = fb; icon = "stophook" })
                                    continue
                                }
                            }
                            if (obj["isMeta"]?.jsonPrimitive?.content == "true") continue // caveat wrapper
                            // The CLI's post-compaction summary is written as a `user` record — but the
                            // user never typed it. It carries isCompactSummary rather than isMeta, so
                            // the filter above misses it and a resumed session showed a 25k–41k char
                            // blue message box attributed to the human. It belongs to the boundary
                            // that precedes it (parentUuid == that record's uuid — a real link, not
                            // adjacency), folded under the marker.
                            if (obj["isCompactSummary"]?.jsonPrimitive?.content == "true") {
                                val body = userTextFull(obj)?.takeIf { it.isNotBlank() }
                                val parent = obj["parentUuid"]?.jsonPrimitive?.contentOrNull
                                val marker = openCompact   // local: the var is captured by flushSummary
                                if (marker != null && parent != null && parent == openCompactUuid) {
                                    marker.text = body ?: ""
                                } else {
                                    // Orphaned — its boundary was never written, or sits in a file we
                                    // are not reading. Still not a user message: show it as a compact
                                    // block with no metadata rather than misattributing it again.
                                    flushSummary()
                                    out.add(Item("compact").apply { text = body ?: "" })
                                }
                                openCompact = null; openCompactUuid = null
                                continue
                            }
                            // A local command's own output also lands as a plain `user` record whose
                            // content is a STRING (a failing /security-review writes exactly one).
                            // Route it through the same mapping the system/local_command branch
                            // uses rather than the drop list, which swallowed stdout outright and
                            // let stderr through as raw XML in a blue user box.
                            val rawUser = userTextFull(obj)
                            if (rawUser != null) {
                                var routed = false
                                LOCAL_OUT_RE.find(rawUser)?.groupValues?.get(1)?.trim()
                                    ?.takeIf { it.isNotEmpty() }?.let {
                                        flushSummary(); out.add(Item("assistant").apply { text = it }); routed = true
                                    }
                                LOCAL_ERR_RE.find(rawUser)?.groupValues?.get(1)?.trim()
                                    ?.takeIf { it.isNotEmpty() }?.let {
                                        flushSummary(); out.add(Item("error").apply { text = it }); routed = true
                                    }
                                if (routed) continue
                            }
                            // 6.6: the panel's own selection tag rides the prompt's text block; it
                            // comes off here and draws as the bubble's pill. Only our wording parses —
                            // the TUI's own <ide_selection> record still falls to cleanInjected.
                            val (body, sel) = io.github.amitsidhpura.claudebrains.RenderLimits.splitIdeSelection(userTextFull(obj))
                            val text = body?.let { cleanInjected(it) }?.takeIf { it.isNotBlank() }
                            val atts = attachmentsOf(content)
                            if (text == null && atts.isEmpty() && sel == null) continue
                            val item = Item("user")
                            item.text = text ?: ""
                            item.selection = sel
                            item.remote = fromRemote(obj)
                            item.ts = ts?.toEpochMilli()
                            // Attach everything here; the budget is applied afterwards walking
                            // from the NEWEST turn back (see trimAttachments) so the visible tail
                            // wins. Spending it in file order let early turns — which windowed
                            // replay may never even ship — starve the images actually on screen.
                            atts.forEach { att -> if (att["data"] != null) item.images.add(att) }
                            flushSummary() // close the previous request before the next turn opens
                            // Displaced by a compaction: file order put this bubble after the
                            // boundary marker, but its timestamp proves it was typed before the
                            // compaction finished (the /compact command itself, or a prompt queued
                            // while compacting). Insert it ahead of the marker so replay shows
                            // live's order. clearOnAppend: a bubble at or past the boundary's
                            // instant means the displaced records are behind us — stop tracking.
                            // See compactAnchor's declaration.
                            compactAnchor.addOrInsert(out, item, ts, clearOnAppend = true)
                            reqStart = ts
                        }
                        "assistant" -> {
                            // #59 follow-up (2026-11-26): a turn whose CLI was killed mid-reply keeps
                            // nothing of the reply, and resuming it makes the CLI write a reply of its
                            // own — model "<synthetic>", "No response requested." — that never streams
                            // live. Claude never said it: draw a status line in its place and count no
                            // work, so no summary follows (measured on 2.1.332, `_local/probe-59/`;
                            // SessionStoreKilledTurnTest). Only this exact text: other synthetic
                            // records (local command output, API-error echoes) draw as they did.
                            if (isNoReplyRecord(obj)) {
                                out.add(Item("status").apply { text = NO_REPLY_LINE; icon = "stop" })
                                continue
                            }
                            reqWork = true
                            if (ts != null) reqLast = ts
                            val msg = obj["message"]?.jsonObject
                            // The live path seeds the summary's verb from this uuid, which the CLI
                            // emits verbatim on its `assistant` stream event — so keying on the
                            // request's FIRST assistant record makes both paths agree exactly.
                            if (reqSeed == null) reqSeed = obj["uuid"]?.jsonPrimitive?.content
                            // One API message is persisted as one record PER CONTENT BLOCK (thinking,
                            // tool_use, text…), and every one of them repeats the same cumulative
                            // `usage` — so summing records inflated the count by the block count
                            // (2.45x across local sessions, up to 3.63x). Count each message.id once.
                            val mid = msg?.get("id")?.jsonPrimitive?.content
                            if (mid == null || reqMsgIds.add(mid)) {
                                msg?.get("usage")?.jsonObject
                                    ?.get("output_tokens")?.jsonPrimitive?.content?.toLongOrNull()
                                    ?.let { reqTokens += it }
                            }
                            // only a record that HAS the key speaks: a synthetic one (a local
                            // command's output, an API-error echo) carries no real usage
                            (msg?.get("usage") as? JsonObject)?.get("speed")
                                ?.let { reqFast = (it as? JsonPrimitive)?.contentOrNull == "fast" }
                            // an API error ("session limit", "usage credits") is persisted as an
                            // ordinary assistant record + `isApiErrorMessage`; live draws it as an
                            // `.error` block, so replay must not render it as prose
                            val isApiError = obj["isApiErrorMessage"]?.jsonPrimitive?.content == "true"
                            val role = if (isApiError) "error" else "assistant"
                            // Last assistant record wins (see reqError's declaration): an error
                            // record marks the request error-terminated, a later normal one clears it.
                            reqError = isApiError
                            // The ACCOUNT half of the error enum ALSO gets the status line live
                            // draws when the assistant frame arrives — the route out ("run `claude`
                            // in a terminal…"), which used to vanish on resume while the error block
                            // survived (8.2). Same persisted `error` field live keys off; the code
                            // travels and chat.html's AUTH_BLOCKED map supplies the wording, so the
                            // text exists once. Emitted BEFORE the error item, matching live order
                            // (status at the assistant frame, error block at the `result`).
                            if (isApiError) {
                                // Armed BEFORE the status item so late-flushed retries insert
                                // ahead of the whole error tail (status line included), not
                                // between its halves. See apiErrAnchor's declaration.
                                apiErrAnchor.arm(out.size, ts)
                                obj["error"]?.jsonPrimitive?.contentOrNull
                                    ?.takeIf { it in RenderLimits.AUTH_BLOCKED_CODES }
                                    ?.let { code ->
                                        out.add(Item("status").apply { text = code; icon = "auth" })
                                    }
                            }
                            val recUuid = obj["uuid"]?.jsonPrimitive?.contentOrNull
                            val recTs = ts?.toEpochMilli()   // 1.30: the reply stamp's instant
                            // The SECOND retraction lane: an assistant record can supersede earlier
                            // ones directly, with no refusal event involved. Never seen locally
                            // either; guarded the same way (user blocks are untouchable).
                            (obj["supersedes"] as? JsonArray)
                                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                                ?.toSet()?.takeIf { it.isNotEmpty() }
                                ?.let { dead -> out.removeAll { it.uuid in dead && it.role != "user" } }
                            val content = obj["message"]?.jsonObject?.get("content")
                            if (content is JsonPrimitive) {
                                out.add(Item(role).apply { text = content.content; uuid = recUuid; this.ts = recTs })
                            } else if (content is JsonArray) {
                                for (block in content) {
                                    val b = block.jsonObject
                                    when (b["type"]?.jsonPrimitive?.content) {
                                        "text" -> b["text"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                                            ?.let { out.add(Item(role).apply { text = it; uuid = recUuid; this.ts = recTs }) }
                                        // emit even when the body is blank — the CLI frequently
                                        // persists only a signature; the block replays as a
                                        // `think no-body` "Thought for Ns" line, matching live
                                        "thinking" -> out.add(Item("thinking").apply {
                                            text = b["thinking"]?.jsonPrimitive?.content ?: ""
                                            durMs = sincePrev
                                        })
                                        // The API's encrypted variant (`data`, never text): the
                                        // same line, labelled redacted, so live and replay agree.
                                        "redacted_thinking" -> out.add(Item("thinking").apply {
                                            redacted = true
                                            durMs = sincePrev
                                        })
                                        // A web search the API ran server-side. Shaped exactly like
                                        // `tool_use` (id / name / input), and `query` is already in
                                        // DESC_KEYS, so the existing builder describes it correctly.
                                        // Item 12: replay dropped these as silently as live did.
                                        "server_tool_use" -> out.add(toolItem(b, byToolId))
                                        "web_search_tool_result" -> {
                                            val target = (b["tool_use_id"] as? JsonPrimitive)
                                                ?.contentOrNull?.let { byToolId[it] }
                                            val arr = b["content"] as? JsonArray
                                            val res = RenderLimits.searchResults(
                                                arr?.map { r ->
                                                    val o = r as? JsonObject
                                                    val title = (o?.get("title") as? JsonPrimitive)
                                                        ?.contentOrNull.orEmpty()
                                                    val url = (o?.get("url") as? JsonPrimitive)
                                                        ?.contentOrNull.orEmpty()
                                                    title to url
                                                },
                                                ((b["content"] as? JsonObject)?.get("error_code")
                                                    as? JsonPrimitive)?.contentOrNull,
                                            )
                                            // No tool line to hang it under (a windowed replay can
                                            // cut between the two blocks) — emit a standalone one
                                            // rather than dropping the result on the floor.
                                            val item = target ?: Item("tool").apply {
                                                text = "web_search"
                                            }.also { out.add(it) }
                                            item.outCut = RenderLimits.cut(res.text, RenderLimits.OUT_MAX)
                                            item.out = item.outCut?.shown ?: res.text
                                            if (res.isError) item.isError = true
                                        }
                                        "tool_use" -> {
                                            val ti = toolItem(b, byToolId)
                                            out.add(ti)
                                            if (ti.text in EDIT_TOOLS) ti.fullPath?.let { reqFiles.add(it) }
                                            // Task* increments rebuild the checklist. TaskUpdate is
                                            // complete from its INPUT; TaskCreate needs the id the
                                            // CLI assigns, which only its result carries — so that
                                            // one is applied in applyToolResult and both then emit
                                            // the snapshot through pendingTaskItem.
                                            val tn = ti.text
                                            if (tn == "TaskUpdate" || tn == "TaskCreate" || tn == "TaskList") {
                                                val binp = b["input"] as? JsonObject
                                                if (tn == "TaskUpdate") {
                                                    val id = (binp?.get("taskId") as? JsonPrimitive)?.contentOrNull
                                                    val st = (binp?.get("status") as? JsonPrimitive)?.contentOrNull
                                                    if (id != null) {
                                                        val t = taskState.getOrPut(id) { linkedMapOf("id" to id) }
                                                        if (st != null) t["status"] = st
                                                        (binp["subject"] as? JsonPrimitive)?.contentOrNull
                                                            ?.let { t["subject"] = it }
                                                    }
                                                }
                                                if (tn == "TaskCreate") {
                                                    // stash the input; the id arrives with the result
                                                    ti.pendingCreate = binp
                                                }
                                                pendingTaskItem = ti
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        // Where the context was compacted. `system` records were skipped entirely, so
                        // a compaction left no trace at all — while its summary leaked through as a
                        // user message (see the isCompactSummary branch above). The marker is emitted
                        // here and the summary folded into it when the next record claims this uuid.
                        "attachment" -> {
                            // See deliveredTexts above: a queued_command/prompt attachment is the
                            // ONLY trace of a mid-turn steered message; render it as the user
                            // bubble it was — unless a real user record carries the same text
                            // (the queued-to-next-turn case), which renders itself. Non-prompt
                            // modes (task-notification etc.) are system machinery, never a bubble.
                            // `prompt` is a list of blocks, or a plain string (2.1.358, SEEN
                            // 2026-12-25 for a prompt from claude.ai sent while a command ran).
                            val att = obj["attachment"] as? JsonObject
                            if (att?.get("type")?.jsonPrimitive?.contentOrNull == "queued_command" &&
                                att["commandMode"]?.jsonPrimitive?.contentOrNull == "prompt"
                            ) {
                                val prompt = att["prompt"]
                                val text = ((prompt as? JsonPrimitive)?.contentOrNull ?: (prompt as? JsonArray)
                                    ?.mapNotNull { (it as? JsonObject)
                                        ?.takeIf { b -> b["type"]?.jsonPrimitive?.contentOrNull == "text" }
                                        ?.get("text")?.jsonPrimitive?.contentOrNull }
                                    ?.joinToString("\n"))?.trim()
                                if (!text.isNullOrBlank() && text !in deliveredTexts) {
                                    // 8.12: one from the phone is marked, and joins the running
                                    // turn: one summary at its end, as live.
                                    val remote = fromRemote(att)
                                    if (!remote) flushSummary()
                                    out.add(Item("user").apply {
                                        this.text = text
                                        this.remote = remote
                                        if (remote) this.ts = ts?.toEpochMilli()
                                    })
                                }
                            }
                        }
                        "system" -> {
                            // A transient API failure the CLI is retrying. 24 of these across local
                            // transcripts, every one invisible: the panel simply stalled while the
                            // CLI backed off. Rule 1 territory — there is no terminal to check,
                            // because the terminal is not running this session.
                            // Item 32: `api_error` is the persisted internal twin of the wire's
                            // `api_retry` ({attempt, max_retries, error_status, error:"<code>"}).
                            // Transcripts hold only the former today; accept both shapes so a CLI
                            // that starts persisting the wire frame doesn't go invisible again.
                            if (obj["subtype"]?.jsonPrimitive?.content in setOf("api_error", "api_retry")) {
                                val msg = when (val err = obj["error"]) {
                                    is JsonObject -> ((err["formatted"] ?: err["message"]) as? JsonPrimitive)
                                        ?.contentOrNull
                                    is JsonPrimitive -> err.contentOrNull?.takeIf { it.isNotBlank() }
                                        ?.let { s ->
                                            (obj["error_status"] as? JsonPrimitive)?.contentOrNull
                                                ?.let { "$it $s" } ?: s
                                        }
                                    else -> null
                                } ?: "API error"
                                val n = ((obj["retryAttempt"] ?: obj["attempt"]) as? JsonPrimitive)?.contentOrNull
                                val max = ((obj["maxRetries"] ?: obj["max_retries"]) as? JsonPrimitive)?.contentOrNull
                                val item = Item("status").apply {
                                    text = msg + if (n != null && max != null) " — retrying ($n/$max)" else ""
                                    icon = "alert"
                                }
                                // Late-flushed retry: file order puts it after the error that ended
                                // the storm, but its timestamp proves it happened before. Insert it
                                // ahead of that error (see apiErrAnchor's declaration).
                                apiErrAnchor.addOrInsert(out, item, ts)
                                continue
                            }
                            // A safety classifier flagged the exchange: the CLI retried on another
                            // model and WITHDREW what it had already sent. Replay both halves — the
                            // notice, and the removal — or a resumed session would show text the
                            // model took back. NOTE: no local transcript has ever contained one of
                            // these; the shape is inferred from the VS Code bundle, so an unexpected
                            // payload must degrade to "no notice" rather than to a wrong removal.
                            if (obj["subtype"]?.jsonPrimitive?.content == "model_refusal_fallback") {
                                // Both spellings: the CLI's emission site writes camelCase while the
                                // VS Code validator reads snake_case — same split as compactMetadata.
                                val retracted = ((obj["retracted_message_uuids"]
                                    ?: obj["retractedMessageUuids"]) as? JsonArray)
                                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                                    ?.toSet().orEmpty()
                                // A user block is never withdrawn: the model cannot take back what
                                // the human typed. Same guard as the live path.
                                if (retracted.isNotEmpty()) {
                                    out.removeAll { it.uuid in retracted && it.role != "user" }
                                }
                                val orig = (obj["original_model"] ?: obj["originalModel"])
                                    ?.jsonPrimitive?.contentOrNull
                                val fb = (obj["fallback_model"] ?: obj["fallbackModel"])
                                    ?.jsonPrimitive?.contentOrNull
                                val body = obj["content"]?.jsonPrimitive?.contentOrNull
                                    ?: "Safeguards flagged this message."
                                // `scope` says whether the SESSION model actually changed. The wire
                                // schema: "'session': the main thread fell back and the session model
                                // is swapped. 'local': a subagent / side-question (/btw) / background
                                // fork fell back — only that response came from the fallback model and
                                // the session model is unchanged. Absent from older CLIs (treat as
                                // 'session')." Verified against 2.1.222; the live path had the same
                                // bug and repainted the model chip for a switch that never happened.
                                val local = (obj["scope"]?.jsonPrimitive?.contentOrNull
                                    ?: "session") == "local"
                                flushSummary()
                                out.add(Item("error").apply {
                                    text = when {
                                        fb != null && local ->
                                            "$body That response came from $fb; the session model is unchanged."
                                        orig != null && fb != null -> "$body Switched from $orig to $fb."
                                        else -> body
                                    }
                                })
                                continue
                            }
                            // The refusal that was NOT retried: "no fallback model is configured, or
                            // per-category routing declined the retry". No fallback_model and no
                            // retractions ride on it, so there is nothing to withdraw — the record
                            // exists purely to say the turn ended and why. Mirrors onRefusalNoFallback.
                            if (obj["subtype"]?.jsonPrimitive?.content == "model_refusal_no_fallback") {
                                val orig = (obj["original_model"] ?: obj["originalModel"])
                                    ?.jsonPrimitive?.contentOrNull
                                val body = obj["content"]?.jsonPrimitive?.contentOrNull
                                    ?.takeIf { it.isNotBlank() }
                                flushSummary()
                                out.add(Item("error").apply {
                                    text = body ?: ((orig ?: "The model") +
                                        " declined to answer, and no fallback model was available.")
                                })
                                continue
                            }
                            // The CLI's own notices (item 22). These ARE persisted — verified
                            // against a real transcript — and the one that matters is a hook
                            // denying a non-tool event, which produces this record and no turn at
                            // all. Note the spelling split, again: the wire says
                            // A LOCAL built-in's output (`/context`, `/recap`, `/list-agents`, …):
                            // the transcript spells it system/local_command with the text wrapped
                            // in <local-command-stdout>/<local-command-stderr>, while the live wire
                            // spells the SAME content as a bare whole-message assistant frame with
                            // zero stream_events (measured 2026-08-15, CLI 2.1.233 — neither path
                            // shares a spelling with the other). Replay through the same roles the
                            // live panel draws: stdout -> assistant block, stderr -> error block.
                            if (obj["subtype"]?.jsonPrimitive?.content == "local_command") {
                                val body = obj["content"]?.jsonPrimitive?.contentOrNull
                                if (body != null) {
                                    LOCAL_OUT_RE.find(body)?.groupValues?.get(1)?.trim()
                                        ?.takeIf { it.isNotEmpty() }?.let {
                                            flushSummary()
                                            out.add(Item("assistant").apply { text = it })
                                        }
                                    LOCAL_ERR_RE.find(body)?.groupValues?.get(1)?.trim()
                                        ?.takeIf { it.isNotEmpty() }?.let {
                                            flushSummary()
                                            out.add(Item("error").apply { text = it })
                                        }
                                }
                                continue
                            }
                            // `prevent_continuation`, the transcript `preventContinuation`.
                            // `level` rides along so replay maps prominence through the SAME
                            // INFO_LEVELS table the live path uses.
                            if (obj["subtype"]?.jsonPrimitive?.content == "informational") {
                                val body = obj["content"]?.jsonPrimitive?.contentOrNull
                                    ?.takeIf { it.isNotBlank() }
                                if (body != null) {
                                    flushSummary()
                                    // No uuid: nothing retracts a notice, so recording one would
                                    // advertise a capability the block does not have.
                                    out.add(Item("info").apply {
                                        text = body
                                        level = obj["level"]?.jsonPrimitive?.contentOrNull
                                    })
                                }
                                continue
                            }
                            if (obj["subtype"]?.jsonPrimitive?.content != "compact_boundary") continue
                            val meta = obj["compactMetadata"] as? JsonObject
                            flushSummary()   // close the previous request, exactly as a user turn does
                            val item = Item("compact").apply {
                                trigger = (meta?.get("trigger") as? JsonPrimitive)?.contentOrNull
                                tokens = (meta?.get("preTokens") as? JsonPrimitive)?.longOrNull
                            }
                            // Armed BEFORE the add: the tracked slot IS the marker, so a
                            // displaced /compact bubble inserts in front of it.
                            compactAnchor.arm(out.size, ts)
                            out.add(item)
                            openCompact = item
                            openCompactUuid = obj["uuid"]?.jsonPrimitive?.contentOrNull
                        }
                    }
                }
            }
            flushSummary() // the last request has no following user turn to close it
            evictOldest()  // the closing summary can be the block that tips it over
        }.onFailure { log.warning("readTranscript $id truncated at ${out.size} blocks: $it") }
        if (droppedCount > 0) {
            // `out.size` and not `max`: the retained count is not the cap — eviction runs on
            // `max + chunk` and cuts at a turn boundary, so it lands near it from either side
            // (321 of 300 on a real 6,034-block session). Logging the cap would report a number
            // the panel never held.
            log.info("readTranscript $id: window capped at $max, kept ${out.size}, dropped $droppedCount older")
            // Head of the list, so it ships only once the reader has scrolled all the way up —
            // the same reason it needs no wire field of its own: `more` reaching 0 is what puts
            // this block on screen, and until then it is simply further up the list.
            out.add(0, Item("truncated").apply { dropped = droppedCount.toLong() })
        }
        trimAttachments(out)
        return out.map { it.toJson() }
    }

    /**
     * Apply [IMAGE_BUDGET] walking from the newest block backwards: attachments near the end of the
     * transcript keep their bytes, older ones degrade to name-only chips. The whole transcript ships
     * as one `executeJavaScript` string and windowed replay sends only the tail first, so the images
     * a user actually sees must win the budget — spending it in file order gave it to the oldest.
     */
    private fun trimAttachments(items: List<Item>) {
        var used = 0L
        for (item in items.asReversed()) {
            if (item.images.isEmpty()) continue
            val kept = ArrayList<JsonObject>(item.images.size)
            for (att in item.images) {
                val data = att["data"]?.jsonPrimitive?.content
                if (data != null && used + data.length <= IMAGE_BUDGET) {
                    used += data.length
                    kept.add(att)
                } else {
                    kept.add(buildJsonObject {   // past the budget: keep the chip, drop the bytes
                        put("kind", att["kind"]?.jsonPrimitive?.content ?: "image")
                        put("name", att["name"]?.jsonPrimitive?.content ?: "file")
                    })
                }
            }
            item.images.clear(); item.images.addAll(kept)
        }
    }

    private val EDIT_TOOLS = setOf("Edit", "Write", "MultiEdit")

    /** Build the block for a tool_use, indexing it so its result can be attached later. */
    private fun toolItem(b: JsonObject, byToolId: HashMap<String, Item>): Item {
        val name = b["name"]?.jsonPrimitive?.content ?: "tool"
        val inp = b["input"] as? JsonObject
        val item = if (name == "AskUserQuestion") {
            Item("ask").apply { questions = inp?.get("questions") }
        } else {
            Item("tool").apply {
                text = name
                fun str(key: String) = (inp?.get(key) as? JsonPrimitive)?.contentOrNull
                val path = str("file_path") ?: str("path")
                // Order, caps and path-ness all come from RenderLimits, which chat.html's live
                // `content_block_stop` handler reads through the same splice — the two paths can no
                // longer drift. First NON-BLANK key wins (a blank value is not a description).
                val descKey = RenderLimits.DESC_KEYS.firstOrNull { !str(it).isNullOrBlank() }
                if (descKey != null) {
                    desc = str(descKey)!!.take(RenderLimits.DESC_MAX)
                    isPath = descKey in RenderLimits.PATH_KEYS
                    if (isPath) fullPath = str(descKey)
                    // A Read of lines 40-80 used to render exactly like a Read of the whole file.
                    // Appended AFTER the cap so the range survives a long path being truncated —
                    // it is the part that changes what the line means.
                    val off = (inp?.get("offset") as? JsonPrimitive)?.longOrNull
                    val lim = (inp?.get("limit") as? JsonPrimitive)?.longOrNull
                    suffix = RenderLimits.descSuffix(name, off, lim).ifBlank { null }
                    if (suffix != null) {
                        line = off ?: 1L
                        endLine = if (off != null && lim != null) off + lim - 1 else lim
                    }
                }
                file = path
                // What the tool was ASKED — Bash's command, or a sub-agent's prompt (item 3). The
                // order is RenderLimits.IN_KEYS, which chat.html walks through the same splice, so
                // the two cannot drift into showing different boxes for the same call.
                RenderLimits.IN_KEYS.firstNotNullOfOrNull { k -> str(k)?.takeIf { it.isNotBlank() } }
                    ?.let { full ->
                        cmdCut = RenderLimits.cut(full, RenderLimits.CMD_MAX)
                        cmd = cmdCut?.shown ?: full
                    }
                if (name == "ExitPlanMode") plan = inp?.get("plan")?.jsonPrimitive?.content
                // The checklist is how you follow a long turn without reading every tool line.
                // TodoWrite's result is boilerplate telling the MODEL to keep using the list
                // (hence RESULT_SKIP); the list itself is in the input.
                if (name == "TodoWrite") todos = (inp?.get("todos") as? JsonArray)
                    ?.takeIf { it.isNotEmpty() }
                oldStr = inp?.get("old_string")?.jsonPrimitive?.content
                newStr = inp?.get("new_string")?.jsonPrimitive?.content
                if (name == "Write") content = inp?.get("content")?.jsonPrimitive?.content
            }
        }
        item.input = inp
        b["id"]?.jsonPrimitive?.content?.let { item.toolId = it; byToolId[it] = item }
        return item
    }

    /**
     * The WHOLE text behind a replayed IN/OUT box (checklist 1.27): the transcript's own tool_use
     * input (the first [RenderLimits.IN_KEYS] value, uncut) for `which = "in"`, or the tool_result's
     * text for `"out"`, for the tool_use [toolId] in session [id]. Replay ships the CMD_MAX /
     * OUT_MAX-capped copy; a click on the cut marker asks for this. A line scan with a cheap
     * substring pre-check, not [readTranscript]: one record is wanted and parsing is the expensive
     * half. Null when the file, the block or the text is not there.
     */
    /**
     * 8.15: the assistant text behind each of [uuids], with the record's timestamp — through the
     * replay parser, so what the bookmarks card shows is exactly what the log replays for that
     * block. A record with several text blocks (never measured, allowed by the API) joins them.
     * Uncapped: a bookmark may sit far above the replayed window.
     */
    fun textsByUuid(cwd: String, id: String, uuids: Set<String>): Map<String, Pair<String, Long?>> {
        if (uuids.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Pair<String, Long?>>()
        for (b in readTranscript(cwd, id, max = 1_000_000)) {
            if (b["role"]?.jsonPrimitive?.contentOrNull != "assistant") continue
            val u = b["uuid"]?.jsonPrimitive?.contentOrNull?.takeIf { it in uuids } ?: continue
            val text = b["text"]?.jsonPrimitive?.contentOrNull ?: continue
            val ts = b["ts"]?.jsonPrimitive?.longOrNull
            out[u] = out[u]?.let { (prev, pts) -> (prev + "\n\n" + text) to pts } ?: (text to ts)
        }
        return out
    }

    fun toolText(cwd: String, id: String, toolId: String, which: String): String? {
        val f = File(projectDir(cwd), "$id.jsonl")
        if (!f.isFile || toolId.isBlank()) return null
        val wantIn = which == "in"
        f.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (!line.contains(toolId)) continue
                val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                val content = obj["message"]?.jsonObject?.get("content") as? JsonArray ?: continue
                for (el in content) {
                    val blk = el as? JsonObject ?: continue
                    val type = blk["type"]?.jsonPrimitive?.contentOrNull
                    if (wantIn && type == "tool_use" && blk["id"]?.jsonPrimitive?.contentOrNull == toolId) {
                        val inp = blk["input"] as? JsonObject ?: return null
                        return RenderLimits.IN_KEYS.firstNotNullOfOrNull { k ->
                            (inp[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                        }
                    }
                    if (!wantIn && type == "tool_result" && blk["tool_use_id"]?.jsonPrimitive?.contentOrNull == toolId) {
                        return resultText(blk["content"]).takeIf { it.isNotBlank() }
                    }
                }
            }
        }
        return null
    }

    /**
     * Attach a tool result to its tool block: failure flag, Bash output, the authoritative
     * structuredPatch for edits, and the answers chosen on an AskUserQuestion card.
     */
    private fun applyToolResult(
        block: JsonObject,
        toolUseResult: JsonElement?,
        byToolId: Map<String, Item>,
        denied: Boolean = false,
    ) {
        val id = block["tool_use_id"]?.jsonPrimitive?.content ?: return
        val item = byToolId[id] ?: return
        item.resolved = true
        if (block["is_error"]?.jsonPrimitive?.content == "true") item.isError = true
        // a refused permission isn't a tool failure: the card must read ✗ Rejected, not ✓ Applied
        if (denied) { item.denied = true; item.isError = false }
        // A denied plan's tool_result IS the deny message (probed 2.1.233: delivered verbatim) —
        // the user's typed reason when one was given. The stock no-reason message stays off the
        // card, so old transcripts keep their plain "✗ Kept planning".
        // The same for a refused EDIT card (3.7): the note typed on the card is the deny message,
        // and the diff card replays, so it quotes the note the way the plan card does. Bash cards
        // do not replay at all (gotchas § Replay), so their note stays live-only.
        if (denied && (item.plan != null || item.text in EDIT_TOOLS)) {
            resultText(block["content"])
                ?.takeIf {
                    it.isNotBlank() && it != RenderLimits.REJECT_MESSAGE &&
                        // the CLI's own abort-on-death deny (see the constant) — machinery too
                        !it.startsWith(RenderLimits.PERMISSION_ABORT_PREFIX)
                }
                ?.let {
                    // Anchored comments (5.6) travel inside the deny message as [Re: "…"] lines
                    // (the reference client's format, which the live card also produces). The
                    // machinery prefix/header never reaches the quoted footer.
                    val (free, cs) = RenderLimits.parsePlanComments(it)
                    item.planFeedback = free
                    if (cs.isNotEmpty()) item.planComments = cs
                }
        }
        // An APPROVED plan's notes ride the approved plan itself (updatedInput append, see
        // ClaudeCli): toolUseResult.plan carries the marker section; the original tool_use input
        // (what item.plan holds, and what the card body shows) does not.
        if (!denied && item.plan != null) {
            (toolUseResult as? JsonObject)?.get("plan")?.jsonPrimitive?.contentOrNull
                ?.substringAfter(RenderLimits.PLAN_NOTES_MARKER, "")
                ?.trim()?.takeIf { it.isNotBlank() }
                ?.let {
                    // Approve-with-comments: the same [Re: "…"] lines ride under the marker.
                    val (free, cs) = RenderLimits.parsePlanComments(it)
                    item.planFeedback = free
                    if (cs.isNotEmpty()) item.planComments = cs
                }
        }

        val res = toolUseResult as? JsonObject
        if (item.role == "ask") { res?.get("answers")?.let { item.answers = it }; return }

        res?.get("structuredPatch")?.takeIf { it is JsonArray && it.jsonArray.isNotEmpty() }
            ?.let { item.patch = it }
        // Bash edit diff (1.29): the CLI (2.1.269+, measured 2.1.270 on 2026-09-13) reports the files
        // a Bash command edited as structuredPatch-shaped hunks on the sidecar. Passed through whole
        // so live (which reads the same object off `tool_use_result`) and replay draw identical
        // cards from one builder; the file and row caps are the renderer's (MAX_BASH_DIFF_FILES,
        // MAX_DIFF_ROWS).
        (res?.get("bashEditDiff") as? JsonObject)?.takeIf { it["files"] is JsonArray }?.let { item.bashDiff = it }
        // Tweak-travel (3.5): the patch above already shows the edit that RAN; this says why it
        // differs from the block the model proposed. Needs the original input, kept on the item.
        if (res != null && item.input != null && item.text in setOf("Edit", "Write")) {
            item.tweaked = io.github.amitsidhpura.claudebrains.EditProposals.tweaked(item.text, item.input!!, res)
        }

        // An image the tool returned — a Playwright screenshot, or `Read` on a PNG (item 8).
        // Discriminated by `toolUseResult.type == "image"`, NOT by `isImage`: that field exists but
        // belongs to Bash results, where it is always false, which is why measuring it found zero
        // and this looked unreachable. Read from a real record.
        //
        // Parked on `images`, the same list user attachments use, so `trimAttachments` applies the
        // 4 MB budget to tool images for free and a screenshot cannot starve the visible tail.
        if (res?.get("type")?.jsonPrimitive?.contentOrNull == "image") {
            val file = res["file"] as? JsonObject
            val b64 = file?.get("base64")?.jsonPrimitive?.contentOrNull
            if (!b64.isNullOrEmpty()) {
                val dims = file["dimensions"] as? JsonObject
                item.images.add(buildJsonObject {
                    put("kind", "image")
                    put("media_type", file["type"]?.jsonPrimitive?.contentOrNull ?: "image/png")
                    put("data", b64)
                    put("name", item.desc?.substringAfterLast('/') ?: "image")
                    // Reserves the box before the data URI decodes, so replay does not reflow.
                    if (dims != null) put("dimensions", dims)
                })
            }
        }

        // Every tool's result, not just Bash's — EXCEPT the ones whose outcome the panel already
        // shows (RenderLimits.RESULT_SKIP). An error is never skipped: a failure is not a
        // restatement of a success, so it shows whatever the tool. The stdout/stderr, spill and
        // exit-code handling below is keyed on fields only Bash-shaped results carry, so it costs
        // nothing for the others.
        // A caveat appended to an otherwise-successful result (item 11): "the file had been modified
        // on disk since you last read it". Read ABOVE the skip below, because the tools it applies
        // to — Edit, Write — are precisely the ones whose result text RESULT_SKIP drops. The skip is
        // still right ("updated successfully" restates the diff); the parenthetical is not, since
        // the card reads ✓ Applied and nothing else says the file moved under us.
        //
        // Taken from the TEXT, not from `toolUseResult.staleRecovered`, so live and replay share one
        // rule — the flag exists only on the persisted record.
        RenderLimits.resultNote(resultText(block["content"]))?.let { item.note = it }

        // The same rule as RESULT_SKIP, keyed on content because the tool name cannot tell an async
        // sub-agent LAUNCH (all model-facing bookkeeping) from its COMPLETION (the report). 7.4.
        val internal = !item.isError && RenderLimits.isInternalResult(resultText(block["content"]))

        if ((item.text !in RenderLimits.RESULT_SKIP && !internal) || item.isError) {
            // Match the live path (onUserEvent): show the tool_result block's content — the
            // model-facing result text — so a resumed OUT box reads identically. stdout/stderr are
            // only a fallback for the rare record whose content block is empty.
            val fromBlock = resultText(block["content"]).takeIf { it.isNotBlank() }
            val stdout = res?.get("stdout")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val stderr = res?.get("stderr")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            // Plumbing tags stripped BEFORE the cut, so the cap counts real output — same order
            // as the live path (onUserEvent strips right after assembling the text).
            val txt = RenderLimits.stripPlumbing(fromBlock ?: listOfNotNull(stdout, stderr).joinToString("\n"))
            // The CLI's OWN truncation, above ours: an oversized result arrives as a wrapper naming
            // the file it was spilled to. Unwrap it so the box shows the preview rather than the raw
            // <persisted-output> tag, and so what we then cut is real output.
            val spill = RenderLimits.persistedOutput(txt)
            val shown = spill?.preview ?: txt
            shown.trim().takeIf { it.isNotBlank() }?.let { full ->
                item.outCut = RenderLimits.cut(full, RenderLimits.OUT_MAX)
                item.out = item.outCut?.shown ?: full
            }
            // Structured fields first — they are exact, where the wrapper's "402.7KB" is rounded.
            // Report the size whether or not the file survived (it is the honest total either way),
            // but only offer the LINK when the path still resolves: sessions outlive their
            // tool-results dir, and a project rename orphans every path.
            item.outTotal = (res?.get("persistedOutputSize") as? JsonPrimitive)?.longOrNull
                ?: spill?.bytes
            item.outFile = ((res?.get("persistedOutputPath") as? JsonPrimitive)?.contentOrNull
                ?: spill?.path)
                ?.takeIf { it.isNotBlank() && File(it).isFile }

            // The CLI's explanation of a non-obvious exit code ("No matches found" for a grep that
            // matched nothing). Measured across local transcripts: 35 records carry one and 33 of
            // them say something the result text does NOT — including the case that matters most,
            // where the content is only "(Bash completed with no output)" and this is the sole
            // reason given. Suppressed when the content already says it, on the same
            // no-duplication rule the <persisted-output> unwrap follows.
            // `?: item.note` so this does not CLOBBER a `(note: …)` caveat already taken from the
            // result text (item 11) when the tool has no exit-code interpretation. Bash's own
            // explanation still wins when it has one — it is the more specific of the two.
            item.note = (res?.get("returnCodeInterpretation") as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() && !shown.contains(it, ignoreCase = true) }
                ?: item.note
            // Built blind: `interrupted` is true in ZERO of 5673 local records, so this path has
            // never been seen in real data and cannot be verified against it. Cheap enough to carry
            // rather than leave a killed command indistinguishable from one that simply finished.
            item.interrupted = (res?.get("interrupted") as? JsonPrimitive)?.contentOrNull == "true"
        }
    }

    /**
     * Text parts of a message `content` value, which is either a bare string or an array of typed
     * blocks — the shared shape behind tool results and user messages alike.
     */
    private fun textParts(content: JsonElement?): List<String> = when (content) {
        is JsonPrimitive -> listOf(content.content)
        is JsonArray -> content.mapNotNull { p ->
            p.jsonObject.takeIf { it["type"]?.jsonPrimitive?.content == "text" }
                ?.get("text")?.jsonPrimitive?.content
        }
        else -> emptyList()
    }

    private fun resultText(content: JsonElement?): String = textParts(content).joinToString("\n")

    /**
     * Image + document attachments on a user message, as {kind, media_type, data, name}. Images stay
     * base64; a text document's raw text is re-base64'd so the chip's download path is uniform with
     * images/pdf. Documents carry a `title` (the CLI stores the real filename), so — unlike images —
     * replayed PDFs/text files show their actual name.
     */
    private fun attachmentsOf(content: JsonElement?): List<JsonObject> {
        if (content !is JsonArray) return emptyList()
        return content.mapNotNull { p ->
            val b = p.jsonObject
            val src = b["source"]?.jsonObject ?: return@mapNotNull null
            when (b["type"]?.jsonPrimitive?.content) {
                "image" -> {
                    val data = src["data"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val mt = src["media_type"]?.jsonPrimitive?.content ?: "image/png"
                    buildJsonObject { put("kind", "image"); put("media_type", mt); put("data", data); put("name", imageName(mt)) }
                }
                "document" -> {
                    val title = b["title"]?.jsonPrimitive?.content
                    if (src["type"]?.jsonPrimitive?.content == "text") {
                        val raw = src["data"]?.jsonPrimitive?.content ?: return@mapNotNull null
                        val data = java.util.Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
                        buildJsonObject { put("kind", "text"); put("media_type", "text/plain"); put("data", data); put("name", title ?: "file.txt") }
                    } else {
                        val data = src["data"]?.jsonPrimitive?.content ?: return@mapNotNull null   // base64 pdf
                        val mt = src["media_type"]?.jsonPrimitive?.content ?: "application/pdf"
                        buildJsonObject { put("kind", "pdf"); put("media_type", mt); put("data", data); put("name", title ?: "file.pdf") }
                    }
                }
                else -> null
            }
        }
    }

    // The real filename is never sent to the CLI (sendTurn ships only media_type + data), so it can't
    // be recovered on replay — but the media_type can, so at least the extension is honest: a pasted
    // JPEG reads "file.jpg", not a misleading "image.png". Base stays generic ("file").
    private fun imageName(mediaType: String): String {
        val sub = mediaType.substringAfter('/', "").substringBefore('+').lowercase()
        val ext = when (sub) {
            "jpeg" -> "jpg"   // canonical subtype is jpeg; files are .jpg
            "" -> "png"       // media_type malformed/absent
            else -> sub       // png, gif, webp, bmp, avif, svg (from svg+xml), …
        }
        return "file.$ext"
    }

    // The CLI injects bookkeeping as user messages: slash-command wrappers, background-task
    // notifications and IDE context. Drop the caveat/stdout/task-notification/ide-opened-file
    // wrappers (plumbing the main agent consumes — its own replies carry the user-facing content;
    // and they must never become a session title), and collapse a
    // <command-name>/x</command-name>…<command-args>y</command-args> block into a compact "/x y".
    // Two wrapper shapes exist on disk (both measured 2026-08-15, CLI 2.1.228): a built-in writes
    // name → message → args, but an arg-less CUSTOM command writes message → name with NO
    // <command-args> tag at all. Name and args are therefore matched independently — the previous
    // single name-then-args pattern silently missed the custom shape, and the day custom commands
    // became sendable from the panel (3.1) the raw XML leaked into a session title.
    private val CMD_NAME_RE = Regex("<command-name>\\s*(.*?)\\s*</command-name>", RegexOption.DOT_MATCHES_ALL)
    private val CMD_ARGS_RE = Regex("<command-args>\\s*(.*?)\\s*</command-args>", RegexOption.DOT_MATCHES_ALL)
    // system/local_command bodies — a record can carry either wrapper (or, defensively, both)
    private val LOCAL_OUT_RE = Regex("<local-command-stdout>([\\s\\S]*?)</local-command-stdout>")
    private val LOCAL_ERR_RE = Regex("<local-command-stderr>([\\s\\S]*?)</local-command-stderr>")
    private fun cleanInjected(text: String): String? {
        val t = text.trim()
        if (t.startsWith("<local-command-caveat>") || t.startsWith("<local-command-stdout>") ||
            t.startsWith("<task-notification>") || t.startsWith("<ide_opened_file>") ||
            // a TUI-attached IDE's selection notification (client-parity item 37) — the one
            // injected tag a full census of local user records found unstripped; 4 real records
            // replayed as raw XML in a blue user box
            t.startsWith("<ide_selection>")) return null
        CMD_NAME_RE.find(t)?.let { m ->
            val name = m.groupValues[1].trim()
            // A model switch from the panel's chip (a `set_model` control request — the composer
            // refuses typing /model) still makes the CLI write a /model command trio to disk, and
            // the effort slider's /effort turn persists the same trio with its confirmation as
            // `system`/`local_command` (both measured 2026-08-25, CLI 2.1.245). Live draws
            // neither wrapper — each change shows as its confirmation line alone — so replay
            // dropping them restores parity, and a session title can no longer become
            // "/model haiku" (this function feeds computeTitle's first-user fallback too).
            // Drop list is {/model, /effort} ONLY, by user decisions 2026-08-25 (the /effort one
            // REVERSES the 2026-07-30 "keep the bubble as audit trail" acceptance — the audit
            // trail is now the confirmation line both paths render; cxtify decisions.md D63).
            if (name == "/model" || name == "/effort") return null
            val args = CMD_ARGS_RE.find(t)?.groupValues?.get(1)?.trim().orEmpty()
            return if (args.isEmpty()) name else "$name $args"
        }
        return text
    }

    /**
     * 8.12: only a prompt from the phone or claude.ai carries `origin {kind:"human"}` (2.1.358,
     * taped 2026-12-24; the panel's own and the terminal's have no origin) — on its user record, or
     * on the queued_command attachment of one sent mid-turn. The live frame has the same key.
     */
    private fun fromRemote(o: JsonObject): Boolean =
        ((o["origin"] as? JsonObject)?.get("kind") as? JsonPrimitive)?.contentOrNull == "human"

    /** Full user text (all text parts, newlines preserved) — skips tool_result-only messages. */
    /** Synthetic "ended, nobody stopped it" texts of CLI 2.1.330 — see the replay loop's user arm. */
    private val ENDED_MARKERS = setOf(
        "[This turn ended before it finished.]",
        "[Request interrupted: the session ended before this agent finished. Nobody asked it to stop.]",
        "[Agent call interrupted: the process running this conversation stopped before this agent finished, " +
            "so it returned no result. Nobody asked it to stop.]",
    )

    /** The status line for the CLI's own no-reply record (see the replay loop's assistant arm). */
    private const val NO_REPLY_LINE = "No reply: the CLI stopped before answering"

    /** The record a resume writes for a turn killed before any reply was saved (CLI 2.1.332). */
    private fun isNoReplyRecord(obj: JsonObject): Boolean {
        val msg = obj["message"] as? JsonObject ?: return false
        if ((msg["model"] as? JsonPrimitive)?.contentOrNull != "<synthetic>") return false
        return textParts(msg["content"]).joinToString("").trim() == "No response requested."
    }

    // The panel's `<session_state>` note (SessionStateNote) never shows on replay or in a title.
    private fun userTextFull(obj: JsonObject): String? =
        io.github.amitsidhpura.claudebrains.SessionStateNote.split(
            textParts(obj["message"]?.jsonObject?.get("content")).joinToString("\n")).first
            ?.ifBlank { null }

    /** First text part only, flattened to one line — the compact form titles and lists use. */
    private fun userText(obj: JsonObject): String? =
        textParts(obj["message"]?.jsonObject?.get("content"))
            .firstOrNull()
            ?.let { io.github.amitsidhpura.claudebrains.SessionStateNote.split(it).first }
            ?.let { io.github.amitsidhpura.claudebrains.RenderLimits.splitIdeSelection(it).first }   // 6.6: never title a thread by its selection tag
            ?.trim()?.replace("\n", " ")
}
