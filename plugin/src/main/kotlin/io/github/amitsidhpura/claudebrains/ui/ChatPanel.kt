package io.github.amitsidhpura.claudebrains.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.util.Disposer
import com.intellij.ide.BrowserUtil
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import io.github.amitsidhpura.claudebrains.ClaudeSessionService
import io.github.amitsidhpura.claudebrains.EditProposals
import io.github.amitsidhpura.claudebrains.RenderLimits
import io.github.amitsidhpura.claudebrains.WorkspaceTrust
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDropEvent
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JComponent

/**
 * JCEF host for the chat UI. Bridges the web UI to the session service.
 *
 * JS -> Kotlin: a single `window.__bridge(json)` channel carrying `{kind:"user"|"perm", ...}`.
 * Kotlin -> JS: `window.onClaudeEvent(rawStreamJsonLine)` — including synthetic
 * `{type:"permission_request"}` frames for tool approvals.
 */
class ChatPanel(private val project: Project, parent: Disposable) {

    private val browser = JBCefBrowser()
    private val jsToKotlin = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val session = project.getService(ClaudeSessionService::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    // The editor half of an edit permission (dual-surface, first answer wins — 2026-08-09):
    // when the CLI asks can_use_tool for an Edit/Write/MultiEdit, the panel card AND a real
    // editor diff both open; ClaudeSessionService.respondPermission arbitrates. Keyed by the
    // permission request_id so whichever surface answers can retire the other.
    private val permDiffReview = io.github.amitsidhpura.claudebrains.bridge.DiffReview(project)
    private val permDiffs =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<List<String>>>()

    val component: JComponent get() = browser.component
    private var loadRequested = false

    init {
        Disposer.register(parent, browser)

        // The page is NOT loaded here: the browser has no real bounds yet, CEF would lay it out
        // against its default surface (~300x180) and the first frame would show the header and
        // composer squashed into the top-left corner until the tool window's layout arrived. So
        // the load waits for the browser component's first non-empty resize — the CEF surface
        // tracks that component, so by then the viewport is the tool window's and the first
        // painted frame is the right one. The component must stay VISIBLE meanwhile: 0.12.2 hid
        // it until onLoadEnd, an invisible BorderLayout child gets no bounds, so CEF kept its
        // default surface and the flash happened on every open. The pre-load frame is dark
        // because CEF paints PAGE_BG, not white.
        browser.setPageBackgroundColor(PAGE_BG)
        browser.component.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                val c = e.component
                if (c.width <= 0 || c.height <= 0 || loadRequested) return
                loadRequested = true
                c.removeComponentListener(this)
                loadUi()
            }
        })

        jsToKotlin.addHandler { raw ->
            handleFromWeb(raw)
            null
        }

        // No popups, ever: the panel renders off-screen, and a CEF popup spawned from an OSR
        // browser has no surface to draw on — it appeared as a blank PhpStorm window (user,
        // 2026-08-29, from target="_blank" links in messages). The webview now routes link
        // clicks through the `browse` bridge frame; this is the catch-all for whatever else
        // would open a window (window.open, middle/ctrl-click), sent the same way. Returning
        // true cancels the popup.
        browser.jbCefClient.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onBeforePopup(b: CefBrowser?, frame: CefFrame?, targetUrl: String?, targetFrameName: String?): Boolean {
                if (!targetUrl.isNullOrBlank()) BrowserUtil.browse(targetUrl)
                return true
            }
        }, browser.cefBrowser)

        // Nor navigations: a middle-click on a link fires no popup at all — CEF loads the URL in
        // the MAIN frame and the panel becomes that page (user, 2026-08-29, second round; the
        // panel had to be brought back with history.back() over CDP). Any http(s) navigation of
        // the main frame goes to the system browser instead and is cancelled here, whatever
        // triggered it; chat.html itself is a file:// page, so the panel's own loads pass.
        browser.jbCefClient.addRequestHandler(object : CefRequestHandlerAdapter() {
            override fun onBeforeBrowse(b: CefBrowser?, frame: CefFrame?, request: CefRequest?, userGesture: Boolean, isRedirect: Boolean): Boolean {
                val url = request?.url ?: return false
                if (frame?.isMain != true || !(url.startsWith("http://") || url.startsWith("https://"))) return false
                BrowserUtil.browse(url)
                return true
            }
        }, browser.cefBrowser)

        // Backlog #4: HTML `title` tooltips. The off-screen browser draws none of its own — CEF
        // only REPORTS the text to the display handler (measured 2026-11-22 in the sandbox, Linux,
        // 2024.2.6: onTooltip("haiku") on entering the model chip and again on every move over
        // it, onTooltip("") on leaving) and for a year nothing listened, so every `title` in the
        // page was invisible. WebTooltip hands the text to the IDE's own tooltip manager.
        // Off-screen only: a windowed browser has a native surface that may draw its own, and
        // returning false there leaves that as it was.
        if (browser.isOffScreenRendering) {
            val tip = WebTooltip(browser.cefBrowser.uiComponent as? JComponent)
            browser.jbCefClient.addDisplayHandler(object : org.cef.handler.CefDisplayHandlerAdapter() {
                override fun onTooltip(b: CefBrowser?, text: String?): Boolean {
                    javax.swing.SwingUtilities.invokeLater { tip.set(text) }
                    return true
                }
            }, browser.cefBrowser)
        }

        browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
            // Main frame only: this fires per frame, and seedUi() must not run several times for
            // one load. Nothing in chat.html is framed today, so `started` had been hiding that.
            override fun onLoadEnd(b: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                if (frame?.isMain == false) return
                browser.cefBrowser.executeJavaScript(
                    "window.__bridge = function(p){ ${jsToKotlin.inject("p")} };",
                    browser.cefBrowser.url, 0,
                )
                // The session starts once; the page is seeded on every load, since a reload leaves
                // the DOM back at its defaults with a live CLI still attached. See seedUi().
                startSession()
                seedUi()
            }
        }, browser.cefBrowser)

        installFileDrop()
    }

    /**
     * OS file drags never reach the DOM: JCEF's AWT→CEF drag bridge is not wired for OSR on
     * Linux, so the page's own `drop` handler (which works — proven with a synthetic
     * DataTransfer drop) simply never fires for external files (manual-test 2.9). This AWT
     * DropTarget is the delivery layer instead: read the files off the EDT, base64 them, and
     * hand them to the page's `__dropFiles`, which routes into the same pending/attachment
     * pipeline as paste and the picker (fileKind still decides what is supported, so
     * unsupported binaries are skipped identically). If a future JBR ever wires native DnD,
     * a drop could arrive on both paths and duplicate chips — take the DOM handler out then.
     */
    private fun installFileDrop() {
        DropTarget(browser.component, object : DropTargetAdapter() {
            override fun drop(e: DropTargetDropEvent) {
                e.acceptDrop(DnDConstants.ACTION_COPY)
                val files = runCatching {
                    @Suppress("UNCHECKED_CAST")
                    (e.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File>)
                }.getOrNull().orEmpty()
                e.dropComplete(files.isNotEmpty())
                if (files.isEmpty()) return
                ApplicationManager.getApplication().executeOnPooledThread {
                    val skipped = mutableListOf<Pair<String, Long>>()
                    val payload = buildJsonArray {
                        files.forEach { f ->
                            if (!f.isFile) return@forEach
                            val bytes = f.length()
                            if (DropLimit.tooLarge(bytes)) {
                                log.warn("drop: ${f.name} skipped ($bytes bytes > ${DropLimit.MAX_BYTES})")
                                skipped += f.name to bytes
                                return@forEach
                            }
                            add(buildJsonObject {
                                put("name", f.name)
                                // extension-based; a code file often probes null, and the page's
                                // isTextFile falls back to the extension list — same as paste
                                put("mime", runCatching { java.nio.file.Files.probeContentType(f.toPath()) }
                                    .getOrNull() ?: "")
                                put("data", Base64.getEncoder().encodeToString(f.readBytes()))
                            })
                        }
                    }
                    if (skipped.isNotEmpty()) warn(DropLimit.TITLE, DropLimit.message(skipped))
                    if (payload.isEmpty()) return@executeOnPooledThread
                    val jsArg = JsonPrimitive(payload.toString()).toString()
                    ApplicationManager.getApplication().invokeLater {
                        browser.cefBrowser.executeJavaScript(
                            "window.__dropFiles && window.__dropFiles(JSON.parse($jsArg));",
                            browser.cefBrowser.url, 0,
                        )
                    }
                }
            }
        })
    }

    private fun handleFromWeb(raw: String) {
        val msg = runCatching { json.parseToJsonElement(raw) as JsonObject }.getOrNull() ?: return
        when (msg["kind"]?.jsonPrimitive?.content) {
            "user" -> {
                val text = msg["text"]?.jsonPrimitive?.content ?: ""
                val attachments = (msg["images"] as? JsonArray)?.mapNotNull { e ->
                    val o = e.jsonObject
                    val data = o["data"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val mt = o["media_type"]?.jsonPrimitive?.content ?: "application/octet-stream"
                    val kind = o["kind"]?.jsonPrimitive?.content ?: "image"
                    val name = o["name"]?.jsonPrimitive?.content ?: "file"
                    io.github.amitsidhpura.claudebrains.cli.Attachment(kind, mt, data, name)
                } ?: emptyList()
                // 6.6: the composer's selection snapshot → the tag the model reads, after the
                // prompt. The page sends {path,start,end,text[,file]}; an absent key sends nothing
                // extra. `file` ("Include open file", nothing highlighted) means READ THE BUFFER
                // HERE, at send time — the page never carries file content, and this handler runs
                // on the CEF thread, so the read (a read action) hops to a pooled thread the way
                // openEditorPermissionDiff's does; ClaudeCli.writeLine is synchronized.
                val sel = msg["selection"] as? JsonObject
                val path = sel?.get("path")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                if (sel == null || path == null) { session.sendUser(text, attachments); return }
                val start = sel["start"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                val end = sel["end"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceAtLeast(start) ?: start
                val selText = sel["text"]?.jsonPrimitive?.contentOrNull ?: ""
                val wantFile = selText.isEmpty() && sel["file"]?.jsonPrimitive?.contentOrNull == "true"
                if (!wantFile) {
                    session.sendUser(RenderLimits.withIdeSelection(text, RenderLimits.ideSelectionTag(path, start, end, selText)), attachments)
                    return
                }
                ApplicationManager.getApplication().executeOnPooledThread {
                    // a giant file is cut at OPEN_FILE_MAX_CHARS anyway — never read a multi-MB one whole;
                    // an unreadable file degrades to the cursor-line tag (the bubble still said · file)
                    val content = if (runCatching { File(path).length() }.getOrDefault(0L) > MAX_OPEN_FILE_READ_BYTES) null
                        else readFileText(path)
                    session.sendUser(RenderLimits.withIdeSelection(text, RenderLimits.ideSelectionTag(path, start, end, "", content)), attachments)
                }
            }
            "selPref" -> {   // 6.6: the two paperclip switches, persisted together
                session.setIncludeSelection(msg["on"]?.jsonPrimitive?.content == "true")
                msg["file"]?.jsonPrimitive?.contentOrNull?.let { session.setIncludeOpenFile(it == "true") }
            }
            "download" -> {
                val data = msg["data"]?.jsonPrimitive?.content ?: return
                val name = msg["name"]?.jsonPrimitive?.content ?: "file"
                saveAttachment(name, data)
            }
            // Every copy control on the page (code block, Copy response, the export popup's row —
            // 1.11 / 15.4) lands here rather than in navigator.clipboard: Chromium's clipboard API
            // needs a focused document AND a user activation, which a tool-window webview does not
            // always hold (measured 2026-10-10: a programmatic click rejected the write), while the
            // IDE's clipboard manager has neither condition and is the one Ctrl+C uses.
            // Backlog #38: the page asks again each time the @ menu opens (at most once every few
            // seconds), so a file created or deleted since the page loaded is in or out of the list.
            // The list was a one-shot at page load before.
            "files" -> ApplicationManager.getApplication().executeOnPooledThread { pushProjectFiles() }
            "copy" -> msg["text"]?.jsonPrimitive?.content?.let { text ->
                ApplicationManager.getApplication().invokeLater {
                    com.intellij.openapi.ide.CopyPasteManager.getInstance()
                        .setContents(java.awt.datatransfer.StringSelection(text))
                }
            }
            // Copy image (thread hover button, the lightbox's Copy): the page always sends PNG
            // (copyImage redraws on a canvas), so ImageIO never meets a format it cannot read.
            "copyImage" -> msg["data"]?.jsonPrimitive?.content?.let { data ->
                val image = runCatching {
                    javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(data)))
                }.getOrNull() ?: return
                ApplicationManager.getApplication().invokeLater {
                    com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(ImageSelection(image))
                }
            }
            "perm" -> {
                val id = msg["id"]?.jsonPrimitive?.content ?: return
                val allow = msg["allow"]?.jsonPrimitive?.content == "true"
                // "sugg" is a comma-separated list of grant tokens: "N" accepts suggestion N
                // whole (the merged "Always allow" button sends every suggestion's index), and
                // "N.R" accepts only rule R of suggestion N — a split-menu partial grant of a
                // compound command, whose rules arrive as ONE addRules suggestion (measured
                // 2026-08-09, CLI 2.1.226). "-1" is the no-suggestion sentinel.
                val suggs = (msg["sugg"]?.jsonPrimitive?.content ?: "")
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "-1" }
                // "text" is the plan card's typed feedback; empty means none was given
                val feedback = msg["text"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                // "dest" (4.8) is present only when a destination row was picked on the card
                val dest = msg["dest"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                // "cmd" (3.8) is the Bash command as edited on the card; absent when untouched
                val cmd = msg["cmd"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                session.respondPermission(id, allow, suggs, feedback, destination = dest, command = cmd)
                // The card answered (or lost the race — either way the question is settled):
                // the editor half must not keep advertising a live decision.
                permDiffs.remove(id)?.let { permDiffReview.dismiss(it) }
            }
            "answer" -> {
                val id = msg["id"]?.jsonPrimitive?.content ?: return
                session.answerQuestion(id, msg["answers"]?.jsonPrimitive?.content ?: "{}")
            }
            // A host dialog's answer (4.10): the dialog kind's own result token. Allowlisted here so
            // nothing but the two answers the card offers can reach the wire (`cancelled`, the
            // enum's third value, is the CLI's silent default and never a host's choice).
            "dialog" -> {
                val id = msg["id"]?.jsonPrimitive?.content ?: return
                val result = msg["result"]?.jsonPrimitive?.content ?: return
                if (result == "continue" || result == "interrupt") session.respondDialog(id, result)
            }
            // "Files changed · Review" (3.6): open a diff chain of the turn's (baseline, now) pairs.
            "review" -> msg["turn"]?.jsonPrimitive?.content?.toIntOrNull()?.let { turn ->
                val pairs = session.reviewTurn(turn)
                if (pairs.isNotEmpty()) permDiffReview.openChain("Claude: changes (turn $turn)", pairs)
            }
            "mode" -> msg["mode"]?.jsonPrimitive?.content?.let { session.setPermissionMode(it) }
            "model" -> msg["model"]?.jsonPrimitive?.content?.let {
                session.setModel(it, ack = msg["ack"]?.jsonPrimitive?.content == "true")
            }
            "fastMode" -> session.setFastMode(msg["on"]?.jsonPrimitive?.content == "true")
            "thinking" -> session.setThinking(msg["on"]?.jsonPrimitive?.content != "false")
            // 15.7: Trust on the panel's trust line — the second click, after its own confirm.
            "trust" -> session.trustFolder()
            "customModels" -> msg["json"]?.jsonPrimitive?.content?.let { session.setCustomModels(it) }
            "stop" -> session.interrupt()
            "remote" -> session.setRemoteControl(msg["on"]?.jsonPrimitive?.content == "true")   // 8.12
            // ✕ on a background-task roster row (11.3): kill that one task, not the turn.
            "stopTask" -> msg["id"]?.jsonPrimitive?.content?.let { session.stopTask(it) }
            // A roster row's output pane asked for the task's captured output (11.7). The answer
            // rides a __taskOutput frame keyed by task_id; the page re-asks once a second while
            // the pane is open and stops on the first error (an ended-and-dropped task, a
            // sub-agent id, no CLI).
            "taskOutput" -> msg["id"]?.jsonPrimitive?.content?.let { id ->
                session.getTaskOutput(id) { response, error ->
                    pushFrame(buildJsonObject {
                        put("type", "__taskOutput")
                        put("id", id)
                        if (error != null) put("error", error)
                        else {
                            put("output", response?.get("output") ?: JsonPrimitive(""))
                            put("total_bytes", response?.get("total_bytes") ?: JsonPrimitive(0))
                            put("truncated", response?.get("truncated") ?: JsonPrimitive(false))
                        }
                    })
                }
            }
            // "Run in background" on a foreground tool line (11.7): the CLI says whether it found
            // and moved the call; the roster / task_updated frames that follow are the real state.
            "backgroundTask" -> msg["id"]?.jsonPrimitive?.content?.let { id ->
                session.backgroundTask(id) { response, error ->
                    pushFrame(buildJsonObject {
                        put("type", "__backgrounded")
                        put("id", id)
                        if (error != null) put("error", error)
                        // Absent = true, the reference client's own reading of the schema
                        // ("Empty object when all foreground tasks were backgrounded").
                        else put("backgrounded", response?.get("backgrounded") ?: JsonPrimitive(true))
                    })
                }
            }
            // Export conversation (15.4): the header popup asked for the CLI's own /export text. The
            // answer rides a __export frame; the page copies or saves it with the panel's widgets.
            "export" -> session.exportConversation { response, error ->
                pushFrame(buildJsonObject {
                    put("type", "__export")
                    if (error != null) put("error", error)
                    else {
                        put("text", response?.get("text") ?: JsonPrimitive(""))
                        put("default_filename", response?.get("default_filename") ?: JsonPrimitive("conversation.txt"))
                    }
                })
            }
            // "Save to file…" on that popup: the text the popup showed comes back with the click
            // (not re-asked — a turn that ran meanwhile must not change what was counted) and goes
            // into the IDE's native save dialog under the CLI's own file name. The name is reduced
            // to a basename the way the reference client does it; nothing else is trusted.
            "exportSave" -> {
                val text = msg["text"]?.jsonPrimitive?.content ?: return
                val name = msg["name"]?.jsonPrimitive?.content
                    ?.substringAfterLast('/')?.substringAfterLast('\\')?.replace(":", "")
                    ?.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "conversation.txt"
                saveText(name, text)
            }
            // Side question (8.11): the page's own row id rides the request and comes back on the
            // `__side` frame, so the answer lands on the row that asked — order is not assumed.
            // Bookmarks (8.15): the page toggled one; the store answers with the whole list, texts
            // read from the transcript. Off the EDT: both the store and the transcript are files.
            "bookmark" -> {
                val uuid = msg["uuid"]?.jsonPrimitive?.contentOrNull ?: return
                val on = msg["on"]?.jsonPrimitive?.contentOrNull == "true"
                val id = session.currentSessionId() ?: return
                ApplicationManager.getApplication().executeOnPooledThread {
                    val writtenAt = if (on) session.bookmarkTexts(id, setOf(uuid))[uuid]?.second else null
                    bookmarkStore.update(id, uuid, on, writtenAt)
                    pushBookmarks(id)
                }
            }
            // 7.12: a slash command was sent; the store keeps its time for the / menu's order.
            "cmdUsed" -> msg["name"]?.jsonPrimitive?.contentOrNull?.takeIf { CMD_NAME.matches(it) }
                ?.let { session.noteCommandUsed(it) }
            // 7.13: the page sends the WHOLE pin list on every change (a toggle on a / menu row);
            // the service keeps only plausible names.
            "cmdPins" -> msg["pins"]?.let { session.setCommandPins(it.toString()) }
            // 7.11 Save as command: the bubble's text into the native dialog, which writes the file;
            // the page hears the result so the menu has it before the CLI's watcher reports it.
            "saveCommand" -> {
                val text = msg["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return
                val taken = (msg["taken"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
                ApplicationManager.getApplication().invokeLater {
                    val dialog = SaveCommandDialog(project, text, taken)
                    if (!dialog.showAndGet()) return@invokeLater
                    val s = dialog.saved ?: return@invokeLater
                    pushFrame(buildJsonObject {
                        put("type", "__cmdSaved")
                        put("name", s.name); put("scope", s.scope); put("description", s.description)
                        s.argumentHint?.let { put("argumentHint", it) }
                    })
                }
            }
            "side" -> {
                val id = msg["id"]?.jsonPrimitive?.content ?: return
                val question = msg["question"]?.jsonPrimitive?.content ?: return
                val history = msg["history"] as? JsonArray ?: JsonArray(emptyList())
                session.askSideQuestion(question, history) { response, error ->
                    pushFrame(buildJsonObject {
                        put("type", "__side")
                        put("id", id)
                        when {
                            error != null -> put("error", error)
                            else -> {
                                // `response` is null when the model returned nothing (the CLI's own
                                // contract); the page shows its no-answer line for that.
                                put("response", response?.get("response") ?: JsonNull)
                                put("synthetic", response?.get("synthetic") ?: JsonPrimitive(false))
                            }
                        }
                    })
                }
            }
            // Pre-apply gutter lookup for an auto-approved edit's diff (4.4). The page asks at
            // content_block_stop — before the CLI runs the tool — which is the only moment
            // old_string is still findable. File IO goes to a pooled thread; the answer rides
            // a __lineStart frame and may legitimately arrive after tool_result (late = the
            // diff simply renders without a gutter, same as a null answer).
            "lineStart" -> {
                val id = msg["id"]?.jsonPrimitive?.content ?: return
                val tool = msg["tool"]?.jsonPrimitive?.content ?: return
                val input = msg["input"]?.jsonPrimitive?.content ?: return
                ApplicationManager.getApplication().executeOnPooledThread {
                    val line = editLineStart(tool, input)
                    pushFrame(buildJsonObject {
                        put("type", "__lineStart")
                        put("id", id)
                        line?.let { put("line", it) }
                    })
                }
            }
            "new" -> {
                transcriptItems = emptyList(); transcriptFrom = 0  // "more" must not serve the old session
                clearLog(); session.newConversation(); pushTitle(null)
            }
            // stopForReplay BEFORE pushTranscript, here and in "refresh": a dying CLI flushes a
            // pending permission's auto-deny to the transcript within ms, so reading first showed
            // that record one reload LATE (a pending plan card replayed "Approved", then flipped
            // to the recorded denial on the next reload — user report 2026-08-23).
            "resume" -> msg["id"]?.jsonPrimitive?.content?.let { id ->
                clearLog(); session.stopForReplay(); pushTranscript(id); session.resumeSession(id); pushTitle(id); pushBookmarks(id)
            }
            // Reload the current conversation from disk — same path as picking it in history, so
            // out-of-band edits (and a CLI that died) come back as a clean replay. An id with no
            // file yet is an untouched session: `--resume` would exit 1, so restart it clean.
            "refresh" -> {
                val id = session.currentSessionId()?.takeIf { session.sessionExists(it) }
                transcriptItems = emptyList(); transcriptFrom = 0
                clearLog()
                if (id != null) { session.stopForReplay(); pushTranscript(id); session.resumeSession(id); pushBookmarks(id) }
                else session.newConversation()
                pushTitle(id)
            }
            // openFile returns false when the path no longer resolves, and a click that does
            // NOTHING reads as a broken panel. Truncation markers make this reachable — a session
            // outlives the CLI's tool-results dir — but it covers every file reference in the log.
            // line/endLine are optional and 1-based: a Read that named a range selects it, anything
            // else opens at the top exactly as before.
            // External links go to the user's default browser (the IDE's own opener honours the
            // Web Browsers setting). http(s) only — the webview filters, this is the second gate.
            "browse" -> msg["url"]?.jsonPrimitive?.contentOrNull?.let { url ->
                if (url.startsWith("http://") || url.startsWith("https://")) BrowserUtil.browse(url)
            }
            "open" -> msg["path"]?.jsonPrimitive?.content?.let {
                val line = msg["line"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                val endLine = msg["endLine"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                val select = msg["select"]?.jsonPrimitive?.contentOrNull != "false"   // the · file pill: caret only
                if (!session.openFile(it, line, endLine, select)) notifyMissing(it)
            }
            // 1.27: the cut marker on a LIVE IN/OUT box — the page still holds the whole text.
            "openText" -> {
                val text = msg["text"]?.jsonPrimitive?.contentOrNull ?: return
                session.openText(msg["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Tool output", text)
            }
            // …and on a REPLAYED one, whose whole text only the transcript still has.
            "openTool" -> {
                val id = msg["id"]?.jsonPrimitive?.contentOrNull ?: return
                val which = msg["which"]?.jsonPrimitive?.contentOrNull ?: "out"
                val title = msg["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Tool output"
                session.toolText(id, which)?.let { session.openText(title, it) } ?: notifyMissing(title)
            }
            // The CLI keeps the task list on disk, keyed by session id; the webview asks after
            // any Task* call rather than us parsing the stream for them.
            "tasks" -> pushTasks(msg["id"]?.jsonPrimitive?.content)
            "more" -> pushEarlier()
            "history" -> pushSessions()
            // No id: the header renames the thread you are IN, and Kotlin owns which that is.
            // pushTitle skips an unchanged name, so re-pushing after a no-op rename costs nothing.
            "rename" -> msg["title"]?.jsonPrimitive?.contentOrNull?.let { title ->
                if (session.renameSession(title)) { pushTitle(session.currentSessionId()); pushSessions() }
            }
            "delete" -> msg["id"]?.jsonPrimitive?.content?.let { id ->
                if (id == session.currentSessionId()) {
                    // Deleting the live thread leaves it first — same reset the "new" action
                    // does — and the service removes the file once the old CLI is gone (a dying
                    // process can still flush a write). The list re-pushes when it's done.
                    transcriptItems = emptyList(); transcriptFrom = 0
                    clearLog(); pushTitle(null)
                    session.deleteCurrentSession { pushSessions() }
                } else {
                    session.deleteSession(id); pushSessions()
                }
            }
        }
    }

    /**
     * Current task list for the live session, mapped into the shape the checklist renderer takes
     * (`content`/`status`/`activeForm`) so live and replay feed the SAME builder.
     */
    private fun pushTasks(toolUseId: String? = null) {
        val id = session.currentSessionId() ?: return
        val items = session.tasks(id).map { t ->
            val o = t.jsonObject
            buildJsonObject {
                put("content", o["subject"]?.jsonPrimitive?.contentOrNull ?: "")
                put("status", o["status"]?.jsonPrimitive?.contentOrNull ?: "pending")
                o["activeForm"]?.jsonPrimitive?.contentOrNull?.let { put("activeForm", it) }
            }
        }
        if (items.isEmpty()) return
        pushFrame(buildJsonObject {
            put("type", "__tasks")
            // Echoed so the page can attach the checklist to the Task* tool line that asked —
            // without it every snapshot appended at the turn's end, and a parallel-call turn
            // stacked detached duplicate lists there (the live-vs-replay gap the user showed).
            toolUseId?.let { put("id", it) }
            put("items", JsonArray(items))
        })
    }

    /** Same balloon group DiffReview uses, so a failed open is reported the one way the plugin reports. */
    private fun notifyMissing(path: String) = warn("File not found", path)

    private fun warn(title: String, content: String) {
        com.intellij.notification.NotificationGroupManager.getInstance()
            .getNotificationGroup("Claude Brains")
            .createNotification(
                title,
                content,
                com.intellij.notification.NotificationType.WARNING,
            )
            .notify(project)
    }

    private fun frameOf(type: String, items: JsonElement): String =
        json.encodeToString(JsonObject.serializer(), buildJsonObject { put("type", type); put("items", items) })

    /** The project's files for the @ menu — at page load, and again when the page asks (bridge `files`). */
    private fun pushProjectFiles() {
        runCatching {
            val files = session.listProjectFiles()
            pushFrame(buildJsonObject {
                put("type", "files")
                put("items", buildJsonArray { files.forEach { add(JsonPrimitive(it)) } })
            })
        }
    }

    private fun pushFrame(frame: JsonObject) =
        pushEvent(json.encodeToString(JsonObject.serializer(), frame))

    private fun clearLog() = pushEvent("""{"type":"__clear"}""")

    private val bookmarkStore = io.github.amitsidhpura.claudebrains.session.BookmarkStore.default()

    /** 8.15: `__bookmarks` — the conversation's list with each reply's text (null when its record is gone). */
    private fun pushBookmarks(id: String) {
        val list = bookmarkStore.list(id)
        val texts = if (list.isEmpty()) emptyMap() else session.bookmarkTexts(id, list.map { it.uuid }.toSet())
        pushFrame(buildJsonObject {
            put("type", "__bookmarks")
            put("bookmarks", buildJsonArray {
                list.forEach { b ->
                    add(buildJsonObject {
                        put("uuid", b.uuid); put("addedAt", b.addedAt)
                        b.writtenAt?.let { put("writtenAt", it) }
                        texts[b.uuid]?.first?.let { put("text", it) }
                    })
                }
            })
        })
    }

    /** Last title shipped, so the per-turn re-check only pushes when the CLI renames the thread. */
    private var lastTitle: String? = null

    /** Whether this turn already looked for a name, so the scan below runs at most once per turn. */
    private var titleProbed = false

    /**
     * Header title. [id] null = fresh conversation; the page shows its own "New conversation"
     * placeholder when the text is empty, so an unnamed live session doesn't flash a stale name.
     */
    private fun pushTitle(id: String?) {
        val title = id?.let { session.sessionTitle(it) } ?: ""
        if (title == lastTitle) return
        lastTitle = title
        pushFrame(buildJsonObject { put("type", "__title"); put("text", title) })
    }

    /** Full parsed transcript of the resumed session; only the tail is shipped up front. */
    private var transcriptItems: List<JsonObject> = emptyList()
    private var transcriptFrom = 0   // items before this index have not been sent yet

    /** Blocks [from, to) of the parsed transcript, plus the aligned cut both chunk kinds need. */
    private fun chunkItems(from: Int, to: Int) =
        buildJsonArray { transcriptItems.subList(from, to).forEach { add(it) } }

    private fun alignedCut(endExclusive: Int, maxBlocks: Int) =
        io.github.amitsidhpura.claudebrains.session.SessionStore.alignedStart(transcriptItems, endExclusive, maxBlocks)

    private fun pushTranscript(id: String) {
        // The parse is cheap (~0.1s even for a 177 MB file) and unavoidable — tool results patch
        // earlier blocks, so the tail can't be read in isolation. What was slow is shipping and
        // rendering all of it at once, so only the newest turns go now; the rest wait for "more".
        transcriptItems = session.readTranscript(id)
        transcriptFrom = alignedCut(transcriptItems.size, INITIAL_BLOCKS)
        pushFrame(buildJsonObject {
            put("type", "__transcript")
            put("context", session.contextTokens(id))   // seeds the context gauge
            put("more", transcriptFrom)                 // blocks still available above
            put("items", chunkItems(transcriptFrom, transcriptItems.size))
        })
    }

    private fun pushEarlier() {
        val to = transcriptFrom
        if (to <= 0) return
        transcriptFrom = alignedCut(to, MORE_BLOCKS)
        pushFrame(buildJsonObject {
            put("type", "__transcript_more")
            put("more", transcriptFrom)
            put("items", chunkItems(transcriptFrom, to))
        })
    }

    private fun pushSessions() {
        val frame = buildJsonObject {
            put("type", "sessions")
            session.currentSessionId()?.let { put("current", it) } // row is marked, delete hidden
            put("items", buildJsonArray {
                session.listSessions().forEach { s ->
                    add(buildJsonObject {
                        put("id", s.id)
                        put("title", s.title)
                        put("time", s.lastActivity)
                        put("size", s.sizeBytes)
                        put("tokens", s.tokens)
                    })
                }
            })
        }
        pushFrame(frame)
    }

    /**
     * 1-based line where an Edit/Write/MultiEdit lands in the file, so the diff can show a
     * line-number gutter. Edit: locate `old_string` in the current file text. MultiEdit: locate
     * the FIRST edit's old_string (the page numbers only the first section). Write: line 1.
     * null when it can't be found. Must run PRE-apply — once the CLI has written the file,
     * old_string is gone and this correctly answers null (the diff renders without a gutter).
     */
    private fun editLineStart(tool: String, inputJson: String): Int? {
        val obj = runCatching { json.parseToJsonElement(inputJson).jsonObject }.getOrNull() ?: return null
        if (tool == "Write") return 1
        val old = when (tool) {
            "Edit" -> obj["old_string"]?.jsonPrimitive?.content
            "MultiEdit" -> (obj["edits"] as? JsonArray)?.firstOrNull()
                ?.let { it as? JsonObject }?.get("old_string")?.jsonPrimitive?.content
            else -> null
        } ?: return null
        val path = (obj["file_path"] ?: obj["path"])?.jsonPrimitive?.content ?: return null
        val text = readFileText(path) ?: return null
        val idx = text.indexOf(old)
        if (idx < 0) return null
        var line = 1
        for (i in 0 until idx) if (text[i] == '\n') line++
        return line
    }

    /**
     * The editor surface of an edit permission: a real diff (Accept/Reject buttons on the
     * in-editor banner, right pane editable) opened alongside the panel card, either of which
     * answers the can_use_tool. An edited pane rides back as `updatedInput` (tweak-travel, 3.5 —
     * EditProposals.tweakedInput; whole-file shape as VS Code sends it) and the card is redrawn
     * with the edit that actually ran plus a note. Verdict mapping
     * differs from the bridge flow on ONE point — TAB_CLOSED here means "the editor bows out",
     * not accept-as-proposed: closing the diff without deciding leaves the card as the sole
     * surface, because a permission must never be granted by a window being tidied away.
     */
    private fun openEditorPermissionDiff(requestId: String, tool: String, inputJson: String, suggestionsJson: String?) {
        if (tool != "Edit" && tool != "Write" && tool != "MultiEdit") return
        ApplicationManager.getApplication().executeOnPooledThread {
            val obj = runCatching { json.parseToJsonElement(inputJson).jsonObject }.getOrNull()
                ?: return@executeOnPooledThread
            val path = (obj["file_path"] ?: obj["path"])?.jsonPrimitive?.content
                ?: return@executeOnPooledThread
            // Degrade to card-only when the proposal can't be reconstructed (old_string not
            // found — e.g. the file changed underneath): a wrong diff is worse than none.
            // ONE read feeds the proposal, the left pane and the tweak's whole-file old_string:
            // a second read could differ (unsaved buffer vs disk, VFS lag) and the CLI would then
            // fail to find the old_string it is handed.
            val current = readFileText(path)
            val proposed = EditProposals.proposedContent(tool, obj, current)
                ?: return@executeOnPooledThread
            // The bar's COMBINED suggestion button (user's spec 2026-08-09): one button that
            // grants every allow-suggestion whole — deliberately no split/partial-grant
            // dropdown here; the panel card keeps that.
            val combined = combinedSuggestion(suggestionsJson)
            val future = permDiffReview.open(
                path, proposed, File(path).name,
                acceptAllLabel = combined?.first, current = current,
            )
            permDiffs[requestId] = future
            future.whenComplete { verdict, _ ->
                permDiffs.remove(requestId)
                val tweak = verdict?.getOrNull(1)?.let { EditProposals.tweakedInput(tool, obj, current, it) }
                val tweakDiff = tweak?.let { Pair(current ?: "", verdict[1]) }
                when (verdict?.firstOrNull()) {
                    "FILE_SAVED" -> respondFromEditor(requestId, allow = true, updatedInput = tweak, tweakDiff = tweakDiff)
                    "FILE_SAVED_ALL" -> respondFromEditor(requestId, allow = true,
                        suggestionTokens = combined?.second.orEmpty(), updatedInput = tweak, tweakDiff = tweakDiff)
                    "DIFF_REJECTED" -> respondFromEditor(requestId, allow = false)
                    // TAB_CLOSED / cancellation: no answer from the editor; the card stands.
                }
            }
        }
    }

    /**
     * The editor bar's combined suggestion button: label + grant tokens, or null when the CLI
     * offered nothing usable. Recognizes the same entries the page's permSuggestions does
     * (allow setMode/acceptEdits, allow addRules with rules) and grants them ALL whole — each
     * token is a suggestion's ORIGINAL index, because respondPermission echoes by position.
     * Label follows the card's vocabulary: rules present -> "Always allow" (the wider grant
     * names the button), mode-only -> "Accept all edits".
     */
    private fun combinedSuggestion(suggestionsJson: String?): Pair<String, List<String>>? {
        val arr = suggestionsJson
            ?.let { runCatching { json.parseToJsonElement(it) as? JsonArray }.getOrNull() }
            ?: return null
        var hasRules = false
        val tokens = ArrayList<String>()
        arr.forEachIndexed { idx, s ->
            val o = s as? JsonObject ?: return@forEachIndexed
            val behavior = o["behavior"]?.jsonPrimitive?.contentOrNull
            if (behavior != null && behavior != "allow") return@forEachIndexed
            val type = o["type"]?.jsonPrimitive?.contentOrNull
            val isMode = type == "setMode" && o["mode"]?.jsonPrimitive?.contentOrNull == "acceptEdits"
            val isRules = type == "addRules" && ((o["rules"] as? JsonArray)?.size ?: 0) > 0
            if (!isMode && !isRules) return@forEachIndexed
            if (isRules) hasRules = true
            tokens.add(idx.toString())
        }
        if (tokens.isEmpty()) return null
        return (if (hasRules) "Always allow" else "Accept all edits") to tokens
    }

    /**
     * Editor verdict → control response, and (when it won the race) retire the panel card.
     * [tweakDiff] (current → final pane text) rides the frame so the card can redraw its diff as
     * the edit that actually ran — live's counterpart of replay's `structuredPatch`.
     */
    private fun respondFromEditor(
        requestId: String, allow: Boolean, suggestionTokens: List<String> = emptyList(),
        updatedInput: JsonObject? = null, tweakDiff: Pair<String, String>? = null,
    ) {
        if (session.respondPermission(requestId, allow, suggestionTokens, updatedInput = updatedInput)) {
            pushFrame(buildJsonObject {
                put("type", "__perm_answered")
                put("id", requestId)
                put("allow", allow)
                if (tweakDiff != null) {
                    put("tweaked", true)
                    put("oldStr", tweakDiff.first)
                    put("newStr", tweakDiff.second)
                }
            })
        }
    }

    /**
     * Current text of a file. Reads fresh from disk (the CLI applies edits to disk out-of-band, so
     * the IDE's VFS/document cache is stale right after an edit) — but honors the in-editor buffer
     * when it has genuine unsaved changes, since that's what Claude matched `old_string` against.
     */
    private fun readFileText(path: String): String? = runCatching {
        val vf = io.github.amitsidhpura.claudebrains.findVFile(path)
        val unsaved: String? = if (vf != null) {
            io.github.amitsidhpura.claudebrains.readLocked {
                val fdm = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
                val doc = fdm.getDocument(vf)
                if (doc != null && fdm.isDocumentUnsaved(doc)) doc.text else null
            }
        } else null
        unsaved ?: java.io.File(path).readText()
    }.getOrNull()

    /**
     * Save a downloaded attachment to disk. JCEF registers no CefDownloadHandler, so a JS
     * `<a download>` no-ops — instead the page routes the bytes here and we show the IDE's native
     * save dialog. Runs on the EDT; base64 is the standard data-URL alphabet.
     */
    private fun saveAttachment(name: String, base64: String) {
        val bytes = runCatching { java.util.Base64.getDecoder().decode(base64) }.getOrNull() ?: return
        ApplicationManager.getApplication().invokeLater {
            val descriptor = saveDescriptor("Save Attachment", "Save the attached file to disk")
            val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            val wrapper = dialog.save(null as com.intellij.openapi.vfs.VirtualFile?, name)
            if (wrapper != null) runCatching { wrapper.file.writeBytes(bytes) }
                .onFailure {
                    com.intellij.openapi.diagnostic.Logger.getInstance(ChatPanel::class.java)
                        .warn("saving attachment $name failed", it)
                }
        }
    }

    /** The export popup's plain text (15.4), through the same native dialog as [saveAttachment]. */
    private fun saveText(name: String, text: String) {
        ApplicationManager.getApplication().invokeLater {
            val descriptor = saveDescriptor("Export Conversation", "Save the conversation as plain text")
            val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            // Start in the project root; a project with no folder gets null, the dialog's own default.
            val wrapper = dialog.save(project.guessProjectDir(), name)
            if (wrapper != null) runCatching { wrapper.file.writeText(text, StandardCharsets.UTF_8) }
                .onFailure {
                    com.intellij.openapi.diagnostic.Logger.getInstance(ChatPanel::class.java)
                        .warn("saving export $name failed", it)
                }
        }
    }

    /**
     * 2025.1+ deprecates the (title, description, vararg extensions) ctor in favor of a two-arg
     * overload that doesn't exist on our 242 baseline. Reflection lets one binary use whichever
     * the running IDE has, without a direct bytecode ref the Plugin Verifier would flag.
     */
    private fun saveDescriptor(title: String, desc: String): FileSaverDescriptor =
        runCatching {
            FileSaverDescriptor::class.java.getConstructor(String::class.java, String::class.java)
                .newInstance(title, desc)
        }.getOrElse {
            FileSaverDescriptor::class.java
                .getConstructor(String::class.java, String::class.java, Array<String>::class.java)
                .newInstance(title, desc, emptyArray<String>())
        }

    private fun loadUi() {
        // loadHTML has no base URL, so neither a <link> nor a <script src> can resolve — the
        // page's JS (webview/js/*.js) is spliced by WebviewAssets.page(), and the styles
        // (webview/css/*.css, also linked one by one by design/mockup.html) at the marker below.
        val html = WebviewAssets.page()
        val css = WebviewAssets.css()
        browser.loadHTML(
            html.replace("<!--CSS-->", "<style>\n$css\n</style>")
                // KaTeX (1.34), in blocks of its own — WebviewAssets.vendorJs / vendorCss.
                .replace("<!--VENDOR_CSS-->", "<style>\n${WebviewAssets.vendorCss()}\n</style>")
                .replace("<!--VENDOR_JS-->", "<script>\n${WebviewAssets.vendorJs()}\n</script>")
                // Welcome-screen version, spliced (not pushed as an event) so it is present on
                // first paint. Read from our own descriptor — never hardcode, it would drift
                // from build.gradle.kts. getPluginByClass avoids repeating the plugin id and is
                // non-deprecated on 242 → 262 (checked in platform bytecode).
                .replace("<!--VERSION-->", pluginVersion()?.let { "v$it" } ?: "")
                // Caps/key-order shared with the replay parser. Spliced for the same reason as the
                // version: one source (RenderLimits.kt), so live and replay cannot drift apart.
                .replace("<!--LIMITS-->", "<script>window.LIMITS=${RenderLimits.asJs()}</script>")
        )
    }

    /**
     * Our own version, read from the `plugin.xml` that Gradle's `patchPluginXml` writes into our
     * jar — still sourced from `build.gradle.kts`, never hardcoded, so it cannot drift.
     *
     * Deliberately NOT `PluginManager.getPluginByClass`: that is annotated `@ApiStatus.Internal`,
     * which the Plugin Verifier reports on 2026.2 (it is not deprecated, so a deprecation check
     * misses it — check for BOTH). Every public alternative varies across the 242 → 262 range,
     * whereas reading our own resource depends on no platform API at all and cannot rot.
     */
    private fun pluginVersion(): String? = runCatching {
        javaClass.getResourceAsStream("/META-INF/plugin.xml")!!
            .use { it.readBytes() }.toString(StandardCharsets.UTF_8)
            .let { Regex("<version>([^<]+)</version>").find(it)?.groupValues?.get(1)?.trim() }
            ?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private var started = false
    private fun startSession() {
        if (started) return
        started = true
        session.start(
            onEvent = { line ->
                pushEvent(line)
                // The roster after a `commands_changed` push is state the page cannot recover on
                // its own: a reload used to replay only the INITIALIZE-time roster, so a skill
                // discovered mid-session vanished from the / menu (checklist 7.10). Keep the raw
                // frame and replay it after the init seed — same handler, same REPLACE semantics.
                if (line.contains("\"commands_changed\"")) lastCommandsChanged = line
                // The CLI names a thread with an `ai-title` record written around the end of a
                // turn, so re-read at every result; pushTitle no-ops unless the name changed.
                if (line.contains("\"type\":\"result\"")) {
                    titleProbed = false
                    pushTitle(session.currentSessionId())
                } else if (lastTitle.isNullOrEmpty() && !titleProbed && line.contains("\"message_start\"")) {
                    // Waiting for `result` leaves an UNNAMED header for the length of a whole turn,
                    // while the history list — which reads the same titleOf() straight off disk on
                    // every open — already shows the name. Measured on a real session: first prompt
                    // 10:09, next 11:10, so the header read "New conversation" beside a titled
                    // "current" row for an hour (the CLI wrote no ai-title for it at all, so the
                    // first-user-message fallback was the final answer the whole time).
                    // message_start is the first point where the record that fallback derives from
                    // is certainly on disk. It fires once per assistant message, and titleOf scans
                    // the whole file with a (mtime,size) cache that a growing transcript misses
                    // every time — hence once per turn, and only while there is no name to lose.
                    titleProbed = true
                    pushTitle(session.currentSessionId())
                }
            },
            onPermission = { requestId, toolName, inputJson, suggestionsJson, reason ->
                val frame = buildJsonObject {
                    put("type", "permission_request")
                    put("id", requestId)
                    put("tool", toolName)
                    put("input", inputJson) // raw JSON string; the page parses/pretty-prints
                    suggestionsJson?.let { put("suggestions", it) } // CLI's don't-ask-again options
                    reason?.let { put("reason", it) }               // CLI's decision_reason (1.23)
                    editLineStart(toolName, inputJson)?.let { put("lineStart", it) } // for the diff gutter
                }
                pushFrame(frame)
                openEditorPermissionDiff(requestId, toolName, inputJson, suggestionsJson)
            },
            // A host dialog (4.10) — the CLI's request_user_dialog, translated the way asks are:
            // the kind names the card, the payload rides as a raw JSON string the page parses.
            onDialog = { requestId, kind, payloadJson ->
                pushFrame(buildJsonObject {
                    put("type", "dialog_request")
                    put("id", requestId)
                    put("kind", kind)
                    put("payload", payloadJson)
                })
            },
            onInit = { metaJson ->
                lastInitMeta = metaJson   // kept so a reloaded page can be seeded without a CLI restart
                lastCommandsChanged = null // a fresh initialize is the newer roster; a push from the old CLI is stale
                pushInitMeta(metaJson)
            },
            // A withdrawn ask (1.28): the card stops looking answerable and the editor half — the
            // diff tab with its Accept / Reject bar — stops advertising a live decision, the same
            // dismissal a card answer triggers.
            onCancel = { requestId ->
                pushFrame(buildJsonObject {
                    put("type", "__perm_cancelled")
                    put("id", requestId)
                })
                permDiffs.remove(requestId)?.let { permDiffReview.dismiss(it) }
            },
            // Carry the stderr tail on a NON-ZERO exit: "claude process exited (1)" with the reason
            // buried in idea.log is a dead end, and there is no terminal to check — the CLI that
            // just died is this session's.
            onExit = { code ->
                pushFrame(buildJsonObject {
                    put("type", "__exit")
                    put("code", code)
                    if (code != 0) {
                        session.stderrTail().takeIf { it.isNotEmpty() }
                            ?.let { put("stderr", it.joinToString("\n")) }
                        // Died without ever speaking the protocol = an argument-parse rejection,
                        // in practice an old CLI meeting a newer flag vocabulary (before 2.1.200
                        // it rejects `--permission-mode manual`, D103). The webview turns this
                        // into the "may be out of date" hint; a mid-session crash must not carry it.
                        if (!session.sawFrame()) put("early", true)
                    }
                })
            },
        )
    }

    /** The CLI's `initialize` payload, replayed into a reloaded page — it arrives only at CLI start. */
    private var lastInitMeta: String? = null

    /** The newest `system/commands_changed` frame from THIS CLI process, replayed after [lastInitMeta]. */
    private var lastCommandsChanged: String? = null

    /**
     * 15.7: `__trust {untrusted, dir, failed?}` — whether the trust line shows. The CLI's own
     * record is the truth and is re-read on every push (a terminal may have accepted meanwhile);
     * [recorded] is the CLI's answer to an attestation just sent: true hides the line at once,
     * false keeps it and says so. Off the EDT: the record is a file.
     */
    private fun pushTrust(recorded: Boolean? = null) {
        com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            val (trusted, dir) = session.trustPosture()
            pushFrame(buildJsonObject {
                put("type", "__trust")
                put("untrusted", recorded != true && trusted == false)
                put("dir", WorkspaceTrust.display(dir.absolutePath))
                if (recorded == false) put("failed", true)
                // doubt 13: the folder's .mcp.json servers run untrusted all the same
                project.basePath?.let { if (WorkspaceTrust.hasProjectMcp(java.io.File(it))) put("mcp", true) }
            })
        }
    }

    /** Slash commands + the model roster, from the CLI's initialize payload. */
    private fun pushInitMeta(metaJson: String) {
        val meta = runCatching { json.parseToJsonElement(metaJson).jsonObject }.getOrNull() ?: return
        pushTrust(runCatching { meta["workspace_trust_recorded"]?.jsonPrimitive?.booleanOrNull }.getOrNull())
        meta["commands"]?.let { pushEvent(frameOf("__commands", it)) }
        // custom models first, so a restored custom selection can resolve its display name
        runCatching { json.parseToJsonElement(session.customModels()) }.getOrNull()
            ?.let { pushFrame(buildJsonObject { put("type", "__customModels"); put("items", it) }) }
        meta["models"]?.let { models ->
            val frame = buildJsonObject {
                put("type", "__models"); put("items", models)
                session.selectedModel()?.let { put("selected", it) }
            }
            pushFrame(frame)
        }
        // The mode the CLI actually landed on (2.1.241+). The CLI is always launched with the
        // project's mode flag (since 2026-11-26), so this merely reconciles (manual comes back as
        // `default`; the chip aliases it). Replayed into a reloaded page with the rest of this payload.
        runCatching { meta["current_permission_mode"]?.jsonPrimitive?.content }.getOrNull()?.let { m ->
            pushFrame(buildJsonObject { put("type", "__mode"); put("mode", m) })
        }
        // 8.12: whether Remote Control can be offered at all (2.1.251+); absent on an older CLI = no.
        pushFrame(buildJsonObject {
            put("type", "__remote")
            put("available", runCatching { meta["remote_control_available"]?.jsonPrimitive?.booleanOrNull }.getOrNull() == true)
        })
        // Fast-mode truth rides the same payload (fast_mode_state / fast_mode_disabled_reason);
        // forward it with the persisted preference so the footer switch reflects the CLI, and the
        // pref covers the gap when the state is absent. Replayed on every load via seedUi.
        pushFrame(buildJsonObject {
            put("type", "__fastMode")
            meta["fast_mode_state"]?.let { put("state", it) }
            meta["fast_mode_disabled_reason"]?.let { put("reason", it) }
            put("pref", session.fastMode())
        })
    }

    /**
     * Push everything the page cannot know on its own. Runs on EVERY load, not just the first.
     *
     * The webview is a view; Kotlin owns this state. A reload — a renderer restart, a reload from
     * DevTools — puts the DOM back to its markup defaults, and every one of these was previously
     * sent once inside [startSession] behind the `started` guard: the header fell back to "New
     * conversation", the mode chip to "default", tool lines to absolute paths, and the model and
     * slash-command menus to empty, with nothing left to correct any of it. The title is the one
     * that could never heal on its own, because [pushTitle] only pushes on a CHANGE and the name
     * had not changed — hence clearing [lastTitle] first, so the page is told what it is showing
     * rather than what it was last sent.
     */
    private fun seedUi() {
        // Seed the mode chip with the project's mode the CLI was just launched with — it isn't in
        // the initialize payload. Since 2026-11-26 there always is one (`manual` when the project
        // never picked a mode), and the CLI is always launched with that flag.
        pushFrame(buildJsonObject { put("type", "__mode"); put("mode", session.selectedMode()) })

        // The project root, so a tool line can show `plugin/src/…` instead of repeating the whole
        // prefix on every row. From the IDE rather than the CLI's `system/init` cwd, which carries
        // the same value but only arrives at the FIRST TURN — a resumed transcript renders before
        // that, and would show absolute paths until the user spoke. The webview refreshes from
        // init's cwd anyway, since that is what the model's paths are actually relative to.
        project.basePath?.let { pushFrame(buildJsonObject { put("type", "__project"); put("root", it) }) }

        if (lastInitMeta == null) pushTrust()   // else pushInitMeta below pushes it
        lastInitMeta?.let { pushInitMeta(it) }
            // before the CLI's first initialize there is still a preference to show on the switch
            ?: pushFrame(buildJsonObject { put("type", "__fastMode"); put("pref", session.fastMode()) })
        // Thinking is Kotlin-owned preference with no CLI echo — seed it on every load.
        pushFrame(buildJsonObject { put("type", "__thinking"); put("on", !session.thinkingOff()) })
        // 9.2: the effort the CLI runs on (or the saved pick before its answer) — the slider's
        // markup default is High, which a reloaded page would otherwise show whatever is applied.
        pushFrame(buildJsonObject { put("type", "__effort"); put("level", session.shownEffort()) })
        // 6.6: the selection switch and whatever the editor holds right now — the tracker only
        // pushes on CHANGE, so a reloaded page would otherwise show no pill until the caret moved.
        pushFrame(buildJsonObject { put("type", "__selPref"); put("on", session.includeSelection()); put("file", session.includeOpenFile()) })
        pushSelection(selectionTracker.current())
        lastCommandsChanged?.let { pushEvent(it) }   // after the seed: it REPLACES the init roster
        pushFrame(buildJsonObject { put("type", "__cmdRecent"); put("recent", json.parseToJsonElement(session.commandRecents())) })   // 7.12
        pushFrame(buildJsonObject { put("type", "__cmdPins"); put("pins", json.parseToJsonElement(session.commandPins())) })   // 7.13

        pushFrame(session.remoteFrame())   // 8.12: a link that is open survives a page reload

        lastTitle = null; titleProbed = false
        pushTitle(session.currentSessionId())

        // Feed the file list for @-mention autocomplete.
        pushProjectFiles()

        // 6.5: mentions the IDE handed over before the page could take them (first open of the
        // tool window through the context-menu action) go in now, after the seed they belong to.
        uiSeeded = true
        flushPendingMentions()
    }

    /**
     * 6.6: the active editor's selection, live. [SelectionTracker] watches selection, caret and
     * editor-tab changes (debounced) and calls back only when the result differs; the page keeps
     * the last one as the composer pill. Before the page is seeded the frame is dropped like any
     * other, and seedUi re-pushes [SelectionTracker.current]. Text is already capped by the tracker.
     */
    private val selectionTracker = SelectionTracker(project, parent) { pushSelection(it) }

    /** "Include open file" reads the buffer whole before cutting at OPEN_FILE_MAX_CHARS; past this
     *  size the read is skipped and the cursor-line tag goes instead. */
    private val MAX_OPEN_FILE_READ_BYTES = 4L * 1024 * 1024

    private fun pushSelection(sel: SelectionTracker.Sel?) {
        pushFrame(buildJsonObject {
            put("type", "__selection")
            if (sel != null) {
                put("path", sel.path); put("start", sel.start); put("end", sel.end); put("text", sel.text)
            }
        })
    }

    /** Set once the page has loaded and been seeded; before that a pushed frame finds no
     *  `window.onClaudeEvent` and is silently dropped, so anything that must arrive is parked. */
    @Volatile private var uiSeeded = false
    private val pendingMentions = mutableListOf<String>()

    /**
     * Insert `@path` tokens into the composer (checklist 6.5, MentionAction). Parked until the
     * page is seeded when the tool window was just created by the action itself; delivered at
     * once otherwise. The composer decides placement (fixture 75).
     */
    fun insertMentions(paths: List<String>) {
        if (paths.isEmpty()) return
        synchronized(pendingMentions) {
            if (!uiSeeded) { pendingMentions.addAll(paths); return }
        }
        pushFrame(buildJsonObject {
            put("type", "__mention")
            put("items", buildJsonArray { paths.forEach { add(JsonPrimitive(it)) } })
        })
    }

    private fun flushPendingMentions() {
        val parked = synchronized(pendingMentions) { pendingMentions.toList().also { pendingMentions.clear() } }
        if (parked.isNotEmpty()) insertMentions(parked)
    }

    /** Deliver a raw stream-json line to the page's window.onClaudeEvent(json). */
    private fun pushEvent(jsonLine: String) {
        // Encode as a fully-escaped JS string literal (robust for large/complex payloads like init).
        val jsArg = JsonPrimitive(jsonLine).toString()
        // ModalityState.any(): at the default (non-modal) level nothing ran while a modal IDE
        // dialog was open — Settings, the plugin's own Save as command — so the panel stopped
        // drawing and caught up when the dialog closed (measured 2026-11-22: a whole haiku turn
        // finished in the transcript while the page still showed none of it). Handing a frame to
        // the page changes no IDE model, which is the one thing `any` must not be used for, and
        // every frame takes this one road, so their order is unchanged.
        ApplicationManager.getApplication().invokeLater({
            browser.cefBrowser.executeJavaScript(
                "window.onClaudeEvent && window.onClaudeEvent($jsArg);",
                browser.cefBrowser.url, 0,
            )
        }, com.intellij.openapi.application.ModalityState.any())
    }

    /** Open Chrome DevTools for the webview. Reached only through the "Claude Brains:
     *  Open DevTools" action (DevToolsAction) — logged because every keyboard route into
     *  JCEF has failed silently at least once (WM grabs, OSR), which is why there is none. */
    fun openDevtools() {
        log.info("openDevtools requested, url=${browser.cefBrowser.url}")
        runCatching { browser.openDevtools() }
            .onFailure { log.warn("openDevtools failed", it) }
    }

    companion object {
        /** Mirrors `--bg: #1a1a1a` in webview/css/00-tokens.css — keep the two in step. */
        private const val PAGE_BG = "#1a1a1a"
        private const val INITIAL_BLOCKS = 250
        private const val MORE_BLOCKS = 500
        /** A roster name as the page sends it (7.12): built-ins, custom files, `mcp__server__prompt`. */
        private val CMD_NAME = Regex("[A-Za-z0-9:._-]{1,120}")
        private val log = Logger.getInstance(ChatPanel::class.java)

        /** The project's live panel, stashed by ClaudeToolWindowFactory so actions can reach it. */
        val PANEL_KEY: com.intellij.openapi.util.Key<ChatPanel> =
            com.intellij.openapi.util.Key.create("claude-brains.chatPanel")
    }
}

/** An image on the clipboard — AWT ships StringSelection but no image counterpart. */
private class ImageSelection(private val image: java.awt.Image) : java.awt.datatransfer.Transferable {
    override fun getTransferDataFlavors() = arrayOf(java.awt.datatransfer.DataFlavor.imageFlavor)
    override fun isDataFlavorSupported(flavor: java.awt.datatransfer.DataFlavor) =
        flavor == java.awt.datatransfer.DataFlavor.imageFlavor
    override fun getTransferData(flavor: java.awt.datatransfer.DataFlavor): Any {
        if (!isDataFlavorSupported(flavor)) throw java.awt.datatransfer.UnsupportedFlavorException(flavor)
        return image
    }
}
