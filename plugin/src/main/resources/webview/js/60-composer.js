  /* ---------- attachments (composer chips) ---------- */
  let pending = []; // { kind:'image'|'pdf'|'text', media_type, data(base64), name, w, h }

  /* ---------- editor selection (6.6) ----------
     Kotlin's SelectionTracker pushes `__selection {path,start,end,text}` (debounced) whenever the
     active editor's selection or caret moves or the editor tab changes; a bare `__selection` means
     no editor. The page keeps the LAST one as ideSel and draws it as the FIRST chip in #chips — a
     live pill, so what will ride the message is visible before send, not after (user, 2026-10-10).
     The pill's × drops it for the current message only (selDropped, cleared by the next change).
     The paperclip menu's footer holds two switches in #modelFooter's idiom (a click never closes
     the menu), both Kotlin-persisted through ONE {kind:'selPref', on, file} and seeded on every
     load by `__selPref`: "Include selection" (selIncluded, default ON) and "Include open file"
     (fileIncluded, default OFF — the active file's CONTENT rides when nothing is highlighted; the
     highlight always wins, VS Code's rule). The page only ever sends a `file` FLAG: Kotlin reads
     the buffer at send time (RenderLimits.ideSelectionTag with the content), so nothing big
     crosses the bridge on caret moves. Kotlin turns the object into the <ide_selection> /
     <ide_opened_file> text the CLI's own IDE integration marks this context with; the page never
     sees that text. The CLI's own route — a `selection_changed` notification over the IDE socket
     — was measured dead in stream-json mode on 2.1.296 (fixture 99's provenance), which is why
     the panel carries it itself. */
  let ideSel = null, selIncluded = true, fileIncluded = false, selDropped = false;
  // What rides the next message: the highlight when the selection switch is on; else the whole
  // file (flag only) when that switch is on; else the cursor line; else nothing.
  function activeSel() {
    if (!ideSel || selDropped) return null;
    if (selIncluded && ideSel.text) return ideSel;
    if (fileIncluded) return { path: ideSel.path, start: ideSel.start, end: ideSel.end, text: '', file: true };
    return selIncluded ? ideSel : null;
  }
  function selRange(s) { return s.start + (s.end > s.start ? '-' + s.end : ''); }
  function selName(s) { return String(s.path || '').split(/[\\/]/).pop() || s.path; }
  function selLabel(s) { return s.file ? selName(s) + ' · file' : selName(s) + ':' + selRange(s); }
  // The pill: lead icon + `File.kt:12-18` (or `File.kt · file`); the composer's copy carries the ×
  // (same .rm plate as a file chip); a click anywhere else opens the file at those lines.
  function selChip(s, withRm) {
    const chip = document.createElement('span');
    chip.className = 'att isel click';
    chip.title = s.file ? s.path + ' · whole file · cursor line ' + s.start : s.path + ':' + selRange(s);
    chip.innerHTML = (s.file ? SVG_FILE : SVG_SEL) + '<span class="isel-l">' + esc(selLabel(s)) + '</span>' +
      (withRm ? '<button class="rm" title="Not for this message">' + SVG_X + '</button>' : '');
    chip.onclick = function (e) {
      if (e.target.closest('.rm')) { selDropped = true; renderAttachments(); return; }
      // the whole file rode: land on the cursor line, highlight nothing (a selected line would
      // misstate what was sent); a selection pill re-selects exactly the lines that went
      if (s.file) bridge({ kind: 'open', path: s.path, line: s.start, select: false });
      else bridge({ kind: 'open', path: s.path, line: s.start, endLine: s.end });
    };
    return chip;
  }
  function setIdeSelection(s) {
    const start = s && +s.start > 0 ? +s.start : 1;
    ideSel = (s && s.path) ? { path: s.path, start: start, end: +s.end > start ? +s.end : start, text: s.text == null ? '' : String(s.text) } : null;
    selDropped = false;   // a fresh selection is a fresh offer
    renderAttachments();
  }
  const tglSel = document.getElementById('tglSel'), tglFile = document.getElementById('tglFile');
  function syncSelMenu() {
    if (tglSel) setTgl(tglSel, selIncluded);
    if (tglFile) setTgl(tglFile, fileIncluded);
  }
  function bridgeSelPref() { bridge({ kind: 'selPref', on: selIncluded, file: fileIncluded }); }
  function setSelIncluded(on, fromUser) {
    selIncluded = on !== false;
    syncSelMenu(); renderAttachments();
    if (fromUser) bridgeSelPref();
  }
  function setFileIncluded(on, fromUser) {
    fileIncluded = on === true;
    syncSelMenu(); renderAttachments();
    if (fromUser) bridgeSelPref();
  }
  if (tglSel) {   // the switch rows: flip, persist, re-render; stopPropagation as tglFast does
    tglSel.onclick = function (e) { e.stopPropagation(); setSelIncluded(!selIncluded, true); };
    tglFile.onclick = function (e) { e.stopPropagation(); setFileIncluded(!fileIncluded, true); };
  }

  // File categorisation, ported from the reference webview (sit / ait / ybe / wbe / cit). Images send
  // as base64 image blocks; PDFs and any text/code file send as `document` blocks. Code files carry an
  // empty MIME in the browser, so the extension allowlist is what lets .php/.py/.js/… through.
  const IMG_MIME = ['image/jpeg', 'image/png', 'image/gif', 'image/webp'];
  const TEXT_MIME = ['application/json', 'application/xml', 'application/javascript', 'application/typescript',
    'application/x-javascript', 'application/x-typescript', 'application/x-yaml', 'application/yaml',
    'application/x-sh', 'application/x-shellscript', 'application/sql', 'application/graphql', 'application/toml', 'application/x-toml'];
  const TEXT_EXT = new Set(('json yaml yml toml ini cfg conf config env properties js jsx ts tsx mjs cjs mts cts ' +
    'py pyw rb go rs java kt kts scala c h cpp hpp cc cxx cs fs fsx swift php pl pm lua r jl ex exs erl hrl clj ' +
    'cljs cljc elm hs ml mli v sv vhd vhdl asm s html htm xhtml xml svg css scss sass less vue svelte astro sh ' +
    'bash zsh fish ps1 psm1 psd1 bat cmd csv tsv sql graphql gql prisma md mdx markdown rst txt text rtf tex ' +
    'latex org adoc asciidoc makefile cmake gradle dockerfile containerfile vagrantfile rakefile gemfile podfile ' +
    'fastfile brewfile procfile lock sum log diff patch gitignore gitattributes editorconfig prettierrc eslintrc ' +
    'babelrc npmrc nvmrc yarnrc').split(' '));
  const NAME_TEXT = ['license', 'readme', 'changelog', 'authors', 'contributors', 'copying'];
  function isTextFile(mime, name) {
    if (mime.indexOf('text/') === 0) return true;
    if (TEXT_MIME.indexOf(mime) >= 0) return true;
    const low = (name || '').toLowerCase();
    return TEXT_EXT.has(low.split('.').pop()) || TEXT_EXT.has(low) || NAME_TEXT.indexOf(low) >= 0;
  }
  function fileKind(file) {
    const mime = (file.type || '').toLowerCase();
    if (IMG_MIME.indexOf(mime) >= 0) return 'image';
    if (mime === 'application/pdf') return 'pdf';
    if (isTextFile(mime, file.name || '')) return 'text';
    return null; // unsupported binary — skipped
  }
  // non-image attachments download via a native save dialog on the Kotlin side; images open the lightbox
  function downloadAtt(p) {
    if (p.data) bridge({ kind: 'download', name: p.name || 'file', media_type: p.media_type, data: p.data });
  }
  // click an attachment chip (composer or sent message): image → lightbox, other file → download
  function openAtt(p) {
    if (!p.data) return;   // past-budget replay chip: name only, nothing to open
    if (p.kind === 'image') openLB('data:' + p.media_type + ';base64,' + p.data, p.name || 'file');
    else downloadAtt(p);
  }
  // chip size label: byte count straight from the base64 length (the base64 IS the file's bytes).
  // fmtSize() (shared with the history panel) renders it as B / KB / MB — B below 1 KB so a tiny file
  // reads "17 B", not a misleading "0 KB"; MB at 1024 KB. Binary thresholds throughout.
  function b64Bytes(b64) {
    if (!b64) return 0;
    let pad = 0;
    if (b64.charCodeAt(b64.length - 1) === 61) pad++;   // '='
    if (b64.charCodeAt(b64.length - 2) === 61) pad++;
    return Math.floor(b64.length * 3 / 4) - pad;
  }

  function attChipHtml(p, withRm, i) {
    // image → thumbnail (or, past the transcript budget, nothing); any other file → a file icon
    const lead = p.kind === 'image'
      ? (p.data ? '<span class="thumb"><img src="data:' + p.media_type + ';base64,' + p.data + '"></span>' : '')
      : SVG_FILE;
    return lead +
      esc(p.name || 'file') +
      (p.data ? '<span class="meta">' + fmtSize(b64Bytes(p.data)) + '</span>' : '') +
      (withRm ? '<button class="rm" title="Remove" data-i="' + i + '">' + SVG_X + '</button>' : '');
  }
  function renderAttachments() {
    chips.innerHTML = '';
    const sel = activeSel();
    if (sel) chips.appendChild(selChip(sel, true));   // 6.6: first in the row — the one chip the composer updates by itself
    pending.forEach(function (p, i) {
      const chip = document.createElement('span');
      chip.className = p.data ? 'att click' : 'att';
      chip.innerHTML = attChipHtml(p, true, i);
      chip.onclick = function (e) { if (!e.target.closest('.rm')) openAtt(p); };  // image → lightbox, file → download; rm handles itself
      chips.appendChild(chip);
    });
    chips.style.display = (pending.length || sel) ? 'flex' : 'none';
    // file chips only: the selection pill's × is wired in selChip (and has no index to splice)
    Array.prototype.forEach.call(chips.querySelectorAll('.att:not(.isel) .rm'), function (b) {
      b.onclick = function () { pending.splice(+b.dataset.i, 1); renderAttachments(); };
    });
  }
  function addFile(file) {
    const kind = fileKind(file);
    if (!kind) { console.warn('Unsupported file skipped:', file.name); return; }
    const reader = new FileReader();
    reader.onload = function () {
      const url = String(reader.result);      // data:<mt>;base64,<data>
      const data = url.slice(url.indexOf(',') + 1);
      // images keep their real type; pdf/text are normalised (a code file's browser MIME is empty)
      const mt = kind === 'pdf' ? 'application/pdf'
        : kind === 'text' ? 'text/plain'
        : (url.slice(5, url.indexOf(';')) || 'image/png');
      pending.push({ kind: kind, media_type: mt, data: data, name: file.name || 'file' });
      renderAttachments();
    };
    reader.readAsDataURL(file);
  }
  input.addEventListener('paste', function (e) {
    const items = (e.clipboardData && e.clipboardData.items) || [];
    let took = false;
    for (const it of items) {
      if (it.kind === 'file') {
        const f = it.getAsFile();
        if (f && fileKind(f)) { addFile(f); took = true; }
      }
    }
    if (took) e.preventDefault();   // otherwise let a normal text paste through
  });
  ['dragover', 'drop'].forEach(function (ev) { document.addEventListener(ev, function (e) { e.preventDefault(); }); });
  document.addEventListener('drop', function (e) {
    const fs = (e.dataTransfer && e.dataTransfer.files) || [];
    for (const f of fs) addFile(f);   // addFile categorises and skips unsupported
  });
  // Delivery layer for OS file drags (manual-test 2.9): JCEF-on-Linux never turns them into
  // DOM drop events, so ChatPanel's AWT DropTarget reads the files and calls this with
  // [{name, mime, data(b64)}]. Same normalisation as addFile from here; fileKind still
  // gatekeeps, so unsupported binaries are skipped identically to paste/picker.
  window.__dropFiles = function (files) {
    (files || []).forEach(function (f) {
      const kind = fileKind({ type: (f.mime || '').toLowerCase(), name: f.name || '' });
      if (!kind) { console.warn('Unsupported file skipped:', f.name); return; }
      const mt = kind === 'pdf' ? 'application/pdf'
        : kind === 'text' ? 'text/plain'
        : (f.mime || 'image/png');
      pending.push({ kind: kind, media_type: mt, data: f.data, name: f.name || 'file' });
    });
    renderAttachments();
  };
  const fileInput = document.getElementById('fileInput');
  document.getElementById('attachBtn').onclick = function (e) { tg('attachMenu', e); };
  Array.prototype.forEach.call(document.querySelectorAll('#attachMenu .popup-item'), function (item) {
    item.addEventListener('click', function () {
      closeMenus();
      if (item.dataset.act === 'upload') fileInput.click();
      else if (item.dataset.act === 'context') {
        const pos = input.selectionStart || input.value.length;
        input.value = input.value.slice(0, pos) + '@' + input.value.slice(pos);
        input.setSelectionRange(pos + 1, pos + 1);
        input.focus(); updateAuto();
      }
    });
  });
  fileInput.onchange = function () {
    Array.from(fileInput.files).forEach(function (f) { addFile(f); });
    fileInput.value = '';
  };
  document.getElementById('slashBtn').onclick = function (e) { tg('slashMenu', e); };

  /* ---------- send / stop / retry ---------- */
  /**
   * Fold an over-long block: collapsed shows 2 full lines + a fading 3rd, and the WHOLE block is
   * the click-toggle (both directions, no separate button). Measured after a frame so the real
   * height is known; content of ≤3 lines gets no fold and no affordance at all. A click that ends
   * a text selection never toggles (or copying from code/output would be impossible), and clicks
   * on interactive children (links, attachment chips) pass through.
   */
  function foldBlock(elm) {
    if (!elm || elm.dataset.folded) return;
    elm.dataset.folded = '1';
    // An attachment-chip row is overhead, not content: widen the collapsed cap by its height so
    // "3 lines" means 3 TEXT lines — otherwise a chip row leaves ~1 visible line of text.
    // Measured BEFORE .fold is applied (and synchronously, not in the rAF below): deferring it
    // made the box paint one frame at the un-widened cap and then grow, and a sticky element
    // resizing right after it appears is exactly what leaves a stale tile in JCEF. The layout
    // flush this costs is paid only by messages that HAVE attachments, which are rare.
    // Height comes from getBoundingClientRect (offsetHeight rounds, and a rounded-up cap shows
    // a sliver of the next line); the margin is read rather than hardcoded because
    // .msg-atts:last-child (image-only message) drops it to 0.
    const atts = elm.querySelector(':scope > .msg-atts');
    let syncExtra = function () {};
    if (atts) {
      syncExtra = function () {
        const mb = parseFloat(getComputedStyle(atts).marginBottom) || 0;
        elm.style.setProperty('--fold-extra', (atts.getBoundingClientRect().height + mb) + 'px');
      };
      syncExtra();
      // ResizeObserver covers rewraps with no interaction; it does NOT fire in headless
      // Chrome (no compositor), so the toggle below re-measures as well.
      if (window.ResizeObserver) new ResizeObserver(syncExtra).observe(atts);
    }
    elm.classList.add('fold');
    requestAnimationFrame(function () {
      if (elm.scrollHeight <= elm.clientHeight + 4) { elm.classList.remove('fold'); return; }
      elm.title = 'Show more';
      elm.addEventListener('click', function (e) {
        if (e.target.closest('a, button, input, .att, .mention')) return;
        if (window.getSelection && String(window.getSelection())) return;
        // An editable command box (3.8) only ever OPENS: the first click unfolds it so the whole
        // command can be edited, and later clicks place the caret instead of folding the text
        // being edited out of sight. It stays open once the card is decided.
        if (elm.isContentEditable) {
          if (!elm.classList.contains('open')) { elm.classList.add('open'); elm.title = 'Edit the command here before accepting'; }
          return;
        }
        syncExtra();   // the chip row may have rewrapped since the cap was last measured
        elm.title = elm.classList.toggle('open') ? 'Show less' : 'Show more';
      });
    });
  }
  function foldCode(root) {
    if (root) root.querySelectorAll('.codeblock pre').forEach(foldBlock);
  }

  // ts (1.30): the prompt's instant, epoch ms — the page clock live (the typed prompt has no wire
  // frame), the record's timestamp on replay. Omitted → no stamp, no data-day.
  // sel (6.6): the editor selection that rode the prompt — the composer's object live, the
  // item's {path,start,end} on replay (SessionStore parses the tag back out). Drawn as the first
  // chip of the bubble's row, the same pill the composer showed, minus the ×.
  // remote (8.12): the prompt came from the phone or claude.ai — said beside its time.
  function addUserMessage(text, imgs, ts, sel, remote) {
    const turnEl = newTurn();
    const d = document.createElement('div');
    d.className = 'msg-user';
    if (imgs.length || sel) {
      const atts = document.createElement('span');
      atts.className = 'msg-atts';
      if (sel && sel.path) atts.appendChild(selChip({ path: sel.path, start: +sel.start || 1, end: +sel.end || +sel.start || 1, file: !!sel.file }, false));
      imgs.forEach(function (p) {
        const chip = document.createElement('span');
        chip.className = p.data ? 'att click' : 'att';
        chip.innerHTML = attChipHtml(p, false, 0);
        if (p.data) chip.onclick = function () { openAtt(p); };   // image → lightbox, file → download
        atts.appendChild(chip);
      });
      d.appendChild(atts);
    }
    if (text) {
      // an element, not a bare text node — .msg-atts:last-child (which drops the chip row's
      // bottom margin on image-only messages) is blind to text nodes
      const t = document.createElement('span');
      t.innerHTML = mentionHtml(text);   // escaped text + @-mention chips (6.9); textContent === text
      d.appendChild(t);
      // 7.11: keep this prompt as a /command. Not on a prompt that already IS one. First child, so
      // the float takes the bubble's top line; its own listener, because the bubble's fold toggle
      // would otherwise take the click too.
      if (!/^\/[a-z]/i.test(text.trim())) {
        const b = document.createElement('button');
        b.type = 'button'; b.className = 'msg-save'; b.title = 'Save as command';
        b.innerHTML = SVG_SAVE_CMD;
        b.onclick = function (e) { e.stopPropagation(); saveAsCommand(text); };
        d.insertBefore(b, d.firstChild);
      }
    }
    turnEl.prepend(d); maybeScroll();   // before .turn-body, and outside its containment
    foldBlock(d);   // long prompts fold to 2 lines + fade; the box itself toggles
    if (ts != null && !isNaN(+ts)) {
      const k = dayKey(ts);
      if (k) turnEl.dataset.day = k;
      turnEl.prepend(tsLine(ts, remote));     // above the bubble: [.ts, .msg-user, .turn-body]
    }
    return d;
  }

  /* ---------- 15.7 workspace trust line ----------
     Kotlin owns the fact (`__trust {untrusted, dir, failed?}`, read from Claude Code's own record);
     the page only draws it. Two clicks to trust: "Trust folder…" swaps the line for its confirm
     (.asking), Trust sends bridge kind 'trust' — the CLI restarts with the answer on its
     initialize and the next __trust says whether it was recorded. Cancel stores nothing. While a
     reply is streaming the Trust click is refused in words: the restart would cut the turn. */
  const trustEl = document.getElementById('trust');
  let trustSent = false;
  function showTrust(ev) {
    if (!trustEl) return;
    const failed = trustSent && ev.failed === true;
    trustSent = false;
    document.getElementById('trustDir').textContent = ev.dir || 'this folder';
    trustEl.classList.remove('asking', 'sent');
    document.getElementById('trustYes').disabled = false;
    trustEl.hidden = !ev.untrusted;
    // doubt 13 (2026-11-26): the folder's .mcp.json servers start untrusted all the same (measured on
    // 2.1.332) — say so only when Kotlin found one, so the notice stays true either way.
    const mcpEl = document.getElementById('trustMcp');
    if (mcpEl) mcpEl.hidden = ev.mcp !== true;
    if (failed) errorBlock('Claude Code did not record trust for ' + (ev.dir || 'this folder') +
      '. Run `claude` in a terminal in that folder and accept its trust prompt there.');
  }
  if (trustEl) {
    document.getElementById('trustBtn').onclick = function () { trustEl.classList.add('asking'); };
    document.getElementById('trustNo').onclick = function () { trustEl.classList.remove('asking'); };
    document.getElementById('trustYes').onclick = function () {
      const yes = document.getElementById('trustYes');
      if (busy) { yes.title = 'Wait for the reply to finish — trusting restarts Claude'; trustEl.classList.add('wait'); return; }
      trustEl.classList.remove('wait'); yes.title = '';
      yes.disabled = true; trustSent = true; trustEl.classList.add('sent');
      bridge({ kind: 'trust' });
    };
  }

  /* ---------- 1.32 prompt suggestion ----------
     The CLI's guess at the next prompt (`prompt_suggestion`, about a second after a reply ends,
     not after every reply). Shown as the message box's PLACEHOLDER, marked in words — user's pick
     A, 2026-11-22, against a tag and an icon rendered beside it: "Suggestion: <text>   (Ctrl+Enter
     to send, Tab to edit)", the hint worded like the default placeholder's. A placeholder shows
     only while the box is empty, so typing hides it for free and emptying the box brings it
     back. Tab in the empty box writes the suggestion in and sends nothing; Ctrl+Enter or the
     Send button on the empty box sends it as it is (submit(), 2026-11-25 — the user's design,
     against a button of its own inside the box). It dies with the turn it followed: cleared when the next turn starts and at the
     CLI boundary, and one that arrives while a turn is already running is dropped (stale).
     The placeholder is one line: whitespace is collapsed and a long suggestion is cut at 90
     characters for DISPLAY only — Tab writes, and a send sends, the whole text. */
  const INPUT_PLACEHOLDER = input.placeholder;
  let suggestion = '';
  function setSuggestion(text) {
    suggestion = String(text == null ? '' : text).trim();
    if (!suggestion) { input.placeholder = INPUT_PLACEHOLDER; return; }
    let shown = suggestion.replace(/\s+/g, ' ');
    if (shown.length > 90) shown = shown.slice(0, 89).trimEnd() + '…';
    input.placeholder = 'Suggestion: ' + shown + '   (Ctrl+Enter to send, Tab to edit)';
  }
  function onPromptSuggestion(ev) {
    if (busy || typeof ev.suggestion !== 'string') return;
    setSuggestion(ev.suggestion);
  }
  input.addEventListener('keydown', function (e) {
    if (e.key !== 'Tab' || e.shiftKey || e.ctrlKey || e.altKey || e.metaKey || !suggestion || input.value) return;
    e.preventDefault();
    const s = suggestion;
    setSuggestion('');
    input.value = s;
    input.dispatchEvent(new Event('input', { bubbles: true }));   // auto-grow and the menus follow the text
    input.setSelectionRange(s.length, s.length);
  });

  let busy = false, stopping = false, effortMuted = false; // effortMuted: swallow a silent /effort turn
  function setBusy(b) {
    busy = b;
    send.title = b ? 'Stop' : 'Send';
    send.classList.toggle('stop', b);
    if (b) setSuggestion('');   // 1.32: a suggestion belongs to the turn it followed
    if (b) showWorking();
    else {
      hideWorking(); workStart = 0; workNote = null; awaitingUser = false;
      defaultLearnHeld = false;   // #57: the turn a model pick interrupted is over
      // Nothing is in flight once the turn is over. An interrupt, an API error or a process exit
      // ends a turn with a tool_use that never gets a tool_result at all, and that line would go on
      // pulsing for the rest of the session — the same failure .t-prog.run is guarded against
      // above, and the one that left a hidden bg chip pulsing forever (manual-test 7.3, see the
      // .chip-btn[hidden] note in css/60-composer.css). Every setBusy(false) caller is a real end of turn: the
      // one intermediate `result`, where a suspending background task is still pending, returns
      // before reaching here on purpose.
      log.querySelectorAll('.tool-line.run').forEach(function (el) { el.classList.remove('run'); });
    }
  }

  let lastUser = null;                 // { text, images, selection } — for Retry
  let retrySeen = null;                // last "attempt/max" retry line drawn — the wire emits each retry twice (see api_retry)
  let history = [], histIdx = 0, histDraft = ''; // sent-message history for ↑/↓ recall

  // sel (6.6): the selection snapshot taken when the message was composed (activeSel() at
  // submit, the queue item's own on drain, lastUser's on Retry) — null sends no selection key.
  // auto: the panel's own continue message after a model-switch handoff — not a typed prompt, so
  // it stays out of the ↑/↓ history and does not reset the count of switches in a row.
  function sendTurn(t, imgs, sel, auto) {
    beginTurn(t, imgs, sel, false, auto);
    const frame = { kind: 'user', text: t, images: imgs.map(function (p) { return { kind: p.kind, media_type: p.media_type, data: p.data, name: p.name }; }) };
    if (sel && sel.path) {
      frame.selection = { path: sel.path, start: sel.start, end: sel.end, text: sel.text || '' };
      if (sel.file) frame.selection.file = true;   // Kotlin reads the buffer; no content on the bridge
    }
    bridge(frame);
    stopping = false;
    setBusy(true);
    smoothToBottom();
  }
  // The page's half of a new turn: the bubble and the per-turn state. Shared by a prompt sent here
  // and one that came through Remote Control (8.12, onRemotePrompt), which is sent already.
  function beginTurn(t, imgs, sel, remote, auto) {
    pendingPlanMode = null;   // a parked plan-row mode switch dies with its turn
    handoffPending = null; turnHandoff = null;   // any new turn ends a handoff still waiting
    if (!auto) handoffRun = 0;
    const bubble = addUserMessage(t, imgs, Date.now(), sel, remote);
    daySepBefore(bubble.parentNode);   // 1.30: a date line when the day changed since the last turn
    turnStamped = false;               // the reply's first text block gets its own stamp
    lastUser = { text: t, images: imgs, selection: sel || null };
    if (!auto && !remote && t && history[history.length - 1] !== t) history.push(t); // record for ↑/↓ recall
    histIdx = history.length; histDraft = '';
    turnTokens = 0; msgTokens = 0; reqTokens = 0; pendingBgTasks = 0; reqSeed = null; retrySeen = null;
    msgStreamed = false;   // this turn's answer must prove its own streaming (or render whole)
    // The roster is deliberately NOT reset here. A background shell outlives the turn that started
    // it — that is what run_in_background means — so wiping it on every message hid work that was
    // still running, and nothing re-advertised it: the CLI emits this level signal only when
    // membership CHANGES, so the roster stayed wrong until the next start/exit. The reset belongs
    // to the CLI process lifetime instead (clearLogUI); see the schema quote there.
  }

  // 6.5: mentions arriving from the IDE (Project-view / editor context menu → MentionAction.kt →
  // a `__mention` host frame). Inserted at the caret as `@path ` tokens, replacing any selection,
  // with a separating space when the caret follows a non-space character so a token never fuses
  // with what was already typed; the caret lands after the last token. Fixture 75 pins the rule.
  function insertMentions(paths) {
    const toks = (paths || []).filter(Boolean).map(function (p) { return mentionToken(p) + ' '; }).join('');   // quoted when the path holds a space (fixture 91)
    if (!toks) return;
    const v = input.value, before = v.slice(0, input.selectionStart), after = v.slice(input.selectionEnd);
    const sep = before && !/\s$/.test(before) ? ' ' : '';
    input.value = before + sep + toks + after;
    const caret = before.length + sep.length + toks.length;
    input.setSelectionRange(caret, caret);
    input.focus(); autoGrow(); updateAuto();   // updateAuto: the caret sits after a space, so the @-menu stays shut
  }

  function clearComposer() { input.value = ''; pending = []; renderAttachments(); autoGrow(); closeMenus(); hideMenu(); slashEscaped = false; mentionEscaped = false; }

  /**
   * Messages typed while a turn is in flight (client-parity item 24).
   *
   * Held CLIENT-side, deliberately. There is no CLI queue to drive: `queue-operation` records exist
   * (2287 locally) but they are the CLI's own message-pipeline bookkeeping — `enqueue` and
   * `dequeue` come in matched pairs, one per turn, whether or not anything was ever queued by a
   * human. The only user-facing operation is `remove` (5 records). So the terminal's queue is a
   * client feature too, and ours holds the text until the turn ends.
   *
   * Sending mid-turn was not merely unsupported, it was HARMFUL: `submit()` had no busy check, so
   * Ctrl+Enter during a turn called `sendTurn`, which resets `reqTokens`, `reqSeed` and the
   * background roster — corrupting the accounting of the request still running, and mis-seeding its
   * completion summary.
   */
  let queue = [];
  function renderQueue() {
    const q = document.getElementById('queue');
    if (!q) return;
    q.hidden = !queue.length;
    q.textContent = '';
    queue.forEach(function (item, i) {
      const row = document.createElement('div');
      row.className = 'q-row';
      const txt = document.createElement('span');
      txt.className = 'q-text';
      // One line each: the composer is not the place to re-read a long draft, and the row is
      // clickable to bring it back for editing anyway.
      txt.textContent = (item.text || '').replace(/\s+/g, ' ');
      txt.title = 'Click to edit';
      txt.onclick = function () {
        // Editing takes the item OUT of the queue: leaving a copy behind would send it twice.
        queue.splice(i, 1);
        input.value = item.text;
        pending = (item.images || []).slice();
        renderAttachments(); renderQueue(); autoGrow(); input.focus();
      };
      const n = (item.images || []).length;
      if (n) {
        const c = document.createElement('span');
        c.className = 'q-att'; c.textContent = n === 1 ? '1 image' : n + ' images';
        txt.appendChild(c);
      }
      const x = document.createElement('button');
      // Same control as the attachment chip's remove: class .rm, same glyph, hover-revealed.
      x.className = 'rm'; x.type = 'button'; x.title = 'Remove'; x.innerHTML = SVG_X;
      x.onclick = function () { queue.splice(i, 1); renderQueue(); };
      row.appendChild(txt); row.appendChild(x);
      q.appendChild(row);
    });
  }
  /**
   * Send the next queued message once the turn that was running has finished.
   *
   * NOT after a Stop: interrupting is a request for everything to stop, and firing the queue into
   * that would be the opposite. The messages stay queued and visible, so nothing typed is lost —
   * dropping them silently is the failure this item exists to fix.
   */
  function drainQueue(interrupted) {
    if (interrupted || busy || !queue.length) return;
    const next = queue.shift();
    renderQueue();
    sendTurn(next.text, next.images || [], next.selection || null);
  }

  function submit() {
    let t = input.value.trim();
    // 1.32: an empty box under a showing suggestion sends the suggestion. Attachments alone go
    // as they always did, without it.
    if (!t && !pending.length && !busy && suggestion) t = suggestion;
    if (!t && !pending.length) return;
    // slash-command routing (only for a bare "/cmd [args]" turn with no attachments): native
    // commands are handled in the IDE; TUI-only built-ins are refused rather than sent as literal
    // text to the model; everything else falls through and is sent as a turn for the CLI to expand.
    // The name must be the ENTIRE first token (whitespace or end after it) — a message starting
    // with a path ("/home/x …") is ordinary text, not a command named "home".
    const sc = pending.length ? null : t.match(/^\/([a-z][\w-]*)(?:\s+([\s\S]*))?$/i);
    if (sc) {
      // Aliases resolve to their command before the gate: the CLI advertises `/review` for
      // `/code-review`, and a typed alias must reach the same branch as the name it stands for. The turn is sent under the canonical name too.
      const name = canonicalCmd(sc[1]);
      if (name !== sc[1].toLowerCase()) t = '/' + name + (sc[2] != null ? ' ' + sc[2] : '');
      if (cmdKind(name) !== 'tui') noteCmdUsed(name);   // 7.12: a refused command is not a use
      if (name === 'btw') { clearComposer(); sideOpen(sc[2] || ''); return; }             // side question (8.11)
      if (name === 'remote-control' && cmdKind(name) === 'native') { clearComposer(); toggleRemote(); return; }   // 8.12
      if (cmdKind(name) === 'tui') {
        clearComposer();
        statusLine("'/" + name + "' isn't available in the IDE.", SVG_ALERT, 'status err');
        return;
      }
      // else 'text' → fall through and send as a normal turn (CLI expands custom/prompt commands)
    }
    const imgs = pending, sel = activeSel();   // 6.6: the selection as composed, even if it is queued
    clearComposer();
    // A turn is already running: hold this one instead of racing it (item 24).
    if (busy) { queue.push({ text: t, images: imgs, selection: sel }); renderQueue(); smoothToBottom(); return; }
    sendTurn(t, imgs, sel);
  }
  send.onclick = function () { if (busy) { stopping = true; bridge({ kind: 'stop' }); } else submit(); };

  function addRetryLine() {
    if (!lastUser) return;
    const r = el('retry', '');
    r.innerHTML = '<a href="#">' + SVG_RETRY + 'Retry</a>';
    r.querySelector('a').onclick = function (e) {
      e.preventDefault();
      if (!busy && lastUser) { r.remove(); sendTurn(lastUser.text, lastUser.images, lastUser.selection || null); }
    };
  }

  /* ---------- auto-grow textarea + composer-height tracking ---------- */
  const LINE = 20, MAXLINES = 10;
  function autoGrow() {
    const max = LINE * MAXLINES;
    if (!input.value) {                 // empty: rest at exactly one line (ignore placeholder metrics)
      input.style.height = LINE + 'px';
      input.style.overflowY = 'hidden';
      return;
    }
    input.style.height = 'auto';
    input.style.height = Math.min(input.scrollHeight, max) + 'px';
    input.style.overflowY = input.scrollHeight > max ? 'auto' : 'hidden';
  }
  function syncGutter() {
    const sb = log.offsetWidth - log.clientWidth;   // actual scrollbar width (0 if none)
    composerEl.style.paddingRight = (14 + sb) + 'px';
    // #scrollBtn centres on #app (full panel), but in-block buttons centre inside #log's content
    // box, which the scrollbar narrows — without this they sit sb/2 apart.
    if (scrollBtn) scrollBtn.style.left = sb ? 'calc(50% - ' + (sb / 2) + 'px)' : '50%';
  }
  // Re-run whenever the composer or the bookmarks card (8.15, which rides it and must not cover
  // the newest output) changes height: the card's height is simply added to the composer's.
  function padLog() {
    const h = composerEl.offsetHeight + bmExtra();
    const wasAtBottom = pinned && !gliding && atBottom();
    log.style.paddingBottom = (h + 12) + 'px';
    fadeEl.style.height = (h + 18) + 'px';
    if (scrollBtn) scrollBtn.style.bottom = (h + 20) + 'px'; // float just above the composer
    if (wasAtBottom) log.scrollTop = log.scrollHeight;   // stay pinned while typing
    syncGutter(); updateScrollBtn();
  }
  new ResizeObserver(function () { padLog(); }).observe(composerEl);
  new ResizeObserver(syncGutter).observe(log);
  /**
   * The bar under the message box in a panel too narrow for its labels: take the first step at which
   * Send ends inside it (the steps and what each drops: css/60-composer.css). Measured, not a width
   * query: how much stands in the bar depends on the mode, the tasks, the gauge and the phone icon.
   * Every writer of one of those calls this, since a hidden label changes no size an observer sees.
   * Elements are looked up here because the menus' script runs its first sync before this file.
   */
  function fitBar() {
    const bar = document.getElementById('inputbar'), snd = document.getElementById('send'),
          name = document.querySelector('#modelChip .chip-l');
    if (!bar || !snd) return;
    const steps = ['tight', 'tighter', 'tightest'];
    bar.classList.remove('tight', 'tighter', 'tightest', 'no-model');
    const fits = function () {
      return snd.getBoundingClientRect().right <= bar.getBoundingClientRect().right - parseFloat(getComputedStyle(bar).paddingRight) + .5;
    };
    for (let i = 0; i < steps.length && !fits(); i++) {
      if (i) bar.classList.remove(steps[i - 1]);
      bar.classList.add(steps[i]);
    }
    // under about 20px there is room for a letter at most, and often only for a sliver of one
    if (name && name.scrollWidth > name.clientWidth && name.clientWidth < 20) bar.classList.add('no-model');
  }
  new ResizeObserver(fitBar).observe(document.getElementById('inputbar'));
  syncGutter();
  // keep the top fade pinned just under the header (header height can change with the title/actions)
  function syncHeadFade() {
    document.documentElement.style.setProperty('--head-h', document.getElementById('head').offsetHeight + 'px');
  }
  new ResizeObserver(syncHeadFade).observe(document.getElementById('head'));
  syncHeadFade();
  autoGrow();

