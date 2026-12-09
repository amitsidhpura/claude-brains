  /* ---------- quote / side question on selected reply text (checklist 6.10, backlog #69) ----------
     Select text in a reply and a small pill offers Quote (into the message box, as `> ` lines) and
     Ask (into the side question box). VS Code 2.1.340 puts the same two commands on its webview's
     context menu; this panel has none (a right-click menu was turned down twice as harder to
     find, decisions.md), so the pill floats by the selection — below where it ends, where the
     pointer is when a drag finishes (the user's pick of three candidates rendered in the sandbox,
     2026-12-09). It shows only on reply text (`#log .blk`): not on prompts, tool output, thinking,
     the side panel's answers or the bookmarks card — and not on a card's `.blk`: the plan card's
     body is one, and selecting there already brings its own Comment pill (5.6).
     A selection made with the keyboard (Shift+arrows) shows it too, on the Shift key's release —
     the plan card learned the same the hard way (backlog #15: keys never meet a mouseup).
     Its mousedown is cancelled, so pressing a button never collapses the selection it acts on. */
  const selPill = document.getElementById('selPill');
  let selPillRange = null;   // the Range the pill was placed for; null while hidden
  let selPillText = '';      // the selection's own text — Selection.toString keeps paragraph
                             // breaks, Range.toString runs paragraphs together

  function selBlk(n) {
    const e = n && (n.nodeType === 1 ? n : n.parentElement);
    const b = e ? e.closest('#log .blk') : null;
    return b && !b.closest('.card') ? b : null;
  }
  /** The live selection when it is non-empty text with both ends inside reply blocks, else null. */
  function replySelection() {
    const s = window.getSelection();
    if (!s || s.isCollapsed || !s.rangeCount) return null;
    const r = s.getRangeAt(0);
    if (!selBlk(r.startContainer) || !selBlk(r.endContainer)) return null;
    if (!s.toString().trim()) return null;
    return r;
  }
  function selPillHide() { selPill.classList.remove('show'); selPillRange = null; selPillText = ''; }
  function selPillPlace() {
    const r = selPillRange; if (!r) return;
    const rects = Array.prototype.filter.call(r.getClientRects(), function (x) { return x.width > 0 && x.height > 0; });
    if (!rects.length) return selPillHide();
    const first = rects[0], last = rects[rects.length - 1];
    const lr = log.getBoundingClientRect(), floor = composerEl.getBoundingClientRect().top - 6;
    const pw = selPill.offsetWidth, ph = selPill.offsetHeight;
    let y = last.bottom + 6, x = last.right - pw;         // below the end, right edge at the end
    if (y + ph > floor) {                                  // the composer is in the way: above, centred
      const box = r.getBoundingClientRect();
      y = first.top - ph - 6; x = box.left + (box.width - pw) / 2;
    }
    x = Math.max(lr.left + 8, Math.min(x, lr.left + log.clientWidth - pw - 8));
    // scrolled out of the log's visible band (under the header or the composer): keep it, unseen
    selPill.style.visibility = (y < lr.top || y + ph > floor) ? 'hidden' : '';
    selPill.style.left = Math.round(x) + 'px';
    selPill.style.top = Math.round(y) + 'px';
  }
  function selPillShow() {
    const r = replySelection();
    if (!r) return selPillHide();
    selPillRange = r.cloneRange(); selPillText = window.getSelection().toString();
    selPill.classList.add('show');
    selPillPlace();
  }

  /** `text` as markdown quote lines: blank lines become a bare `>`. */
  function quoteLines(text) {
    return String(text).replace(/\r\n?/g, '\n').replace(/^\s*\n|\s+$/g, '')
      .split('\n').map(function (l) { return l.trim() ? '> ' + l : '>'; }).join('\n');
  }
  /** Quote: after what is already typed, a blank line, the quote, a blank line; caret at the end. */
  function quoteIntoComposer(text) {
    const cur = input.value.replace(/\s+$/, '');
    input.value = (cur ? cur + '\n\n' : '') + quoteLines(text) + '\n\n';
    const end = input.value.length;
    input.focus(); input.setSelectionRange(end, end);
    autoGrow(); updateAuto(); input.scrollTop = input.scrollHeight;
  }
  /** Ask: the side question box opens with the passage in it, caret below it for the question. */
  function quoteIntoSide(text) {
    sideOpen();
    const cur = sideInput.value.replace(/\s+$/, '');
    sideInput.value = (cur ? cur + '\n\n' : '') + String(text).trim() + '\n';
    const end = sideInput.value.length;
    sideInput.focus(); sideInput.setSelectionRange(end, end);
    sideGrow(); sideInput.scrollTop = sideInput.scrollHeight;
  }

  selPill.addEventListener('mousedown', function (e) { e.preventDefault(); });
  selPill.addEventListener('click', function (e) {
    const b = e.target.closest('button[data-act]'); if (!b || !selPillRange) return;
    const text = selPillText;
    selPillHide();
    if (!text.trim()) return;
    if (b.dataset.act === 'quote') quoteIntoComposer(text); else quoteIntoSide(text);
  });
  // Shown on release, not while dragging; hidden the moment the selection stops qualifying.
  document.addEventListener('mouseup', function (e) {
    if (e.button !== 0 || selPill.contains(e.target)) return;
    setTimeout(selPillShow, 0);   // the selection settles after mouseup
  });
  document.addEventListener('keyup', function (e) {
    if (e.shiftKey || e.key === 'Shift') setTimeout(selPillShow, 0);
  });
  document.addEventListener('selectionchange', function () {
    if (!selPillRange) return;
    const r = replySelection();
    if (!r) return selPillHide();
    selPillRange = r.cloneRange(); selPillText = window.getSelection().toString();
    selPillPlace();   // extended by shift-click: follow it
  });
  document.addEventListener('keydown', function (e) { if (e.key === 'Escape' && selPillRange) selPillHide(); });
  log.addEventListener('scroll', selPillPlace);
  window.addEventListener('resize', selPillPlace);
