  /* ---------- context gauge ----------
   * Context in use is the LATEST request's prompt size (input + cache read + cache creation), not
   * a running sum: every request re-sends the whole conversation, so the newest number IS the
   * current size. The window is not in the stream — take it from the models payload when the CLI
   * offers one, otherwise infer, since a prompt above the standard window can only mean 1M.
   */
  const CTX_STD = 200000, CTX_1M = 1000000, CTX_WARN_PCT = 50;
  let ctxUsed = 0, ctxWindowFromCli = 0;
  const ctxChip = document.getElementById('ctxChip');
  function ctxWindow() {
    const w = ctxWindowFromCli || CTX_STD;
    return ctxUsed > w ? CTX_1M : w;   // a prompt over the known window can only be the 1M variant
  }
  /**
   * The initialize payload carries no numeric window; the 1M variants are tagged "[1m]" — on
   * `resolvedModel` for default/opus (claude-opus-5[1m]) but on `value` for fable
   * (claude-fable-5[1m], resolvedModel plain), so both fields have to be checked.
   */
  function windowOf(m) {
    if (!m) return 0;
    return /\[1m\]/i.test(String(m.resolvedModel || '') + ' ' + String(m.value || '')) ? CTX_1M : CTX_STD;
  }
  /**
   * Item 17a: the AUTHORITATIVE window, replacing the `[1m]` tag-sniffing above for as long as the
   * CLI keeps sending it — the same "real number beats our estimate" arrangement item 19 uses for
   * thinking tokens, and the tag heuristic stays as the seed because this only arrives later.
   *
   * `modelUsage` rides on the `result` event, so the earliest it can speak is the END of the first
   * turn; there is no window figure in the initialize payload at all (probed 2.1.222 — its keys are
   * account, agents, available_output_styles, commands, models, output_style, pid and the fast-mode
   * / remote-control pair, and nothing else).
   *
   * It is a MAP, not a value, and that is the whole difficulty. One ordinary turn came back keyed by
   * BOTH `claude-opus-5[1m]` (contextWindow 1000000) and `claude-haiku-4-5-20251001` (200000),
   * because the CLI runs small side models for its own errands. Picking the wrong entry would set
   * the denominator to a fifth of the truth and drive the gauge past 100%, so the match must be to
   * OUR model specifically, with the `[1m]` tag ignored on BOTH sides (measured 2026-10-10 on
   * 2.1.296: `set_model "sonnet[1m]"` keys the map `claude-sonnet-5-5[1m]`, plain `sonnet` keys it
   * `claude-sonnet-5-5`, canonicalModel `claude-sonnet-5-5` either way, contextWindow 1M either
   * way); the key, its `canonicalModel`. No match means NO update — the seed heuristic is a decent
   * guess and a wrong number is not. The caller supplies the candidates: the selection, what
   * Default resolves to, and the selection's roster `resolvedModel` — the last is what an ALIAS
   * pick ("sonnet") needs, and its absence left the gauge on the 200K seed after a real turn
   * (user's hand test 2026-10-10: 20% shown for 4% used).
   */
  function windowFromUsage(usage, model) {
    if (!usage || typeof usage !== 'object' || !model) return 0;
    const want = strip1m(model);
    const k = Object.keys(usage).find(function (key) {
      const e = usage[key];
      return key === model || strip1m(key) === want ||
        (e && typeof e.canonicalModel === 'string' && strip1m(e.canonicalModel) === want);
    });
    const w = k && usage[k] && usage[k].contextWindow;
    return typeof w === 'number' && w > 0 ? w : 0;
  }
  function setContext(used) {
    if (!(used > 0)) return;
    ctxUsed = used;
    renderContext();
  }
  /**
   * The gauge ring in front of the percentage — the same figure as a shape, so the chip reads
   * without parsing digits.
   *
   * Geometry is the composer's Lucide geometry, not its own: a 24 viewBox with the shape spanning
   * units 3..21, which is what `r=9` about (12,12) draws and what the square-slash beside it draws
   * as `<rect x=3 width=18>`. `pathLength="100"` redefines the circumference as 100 units, so the
   * dash array in css/60-composer.css is literally the percentage — no 2*pi*r constant to keep in step.
   *
   * Built ONCE and kept: the chip is now [ring, span with a text node], so the `textContent = pct + '%'` this
   * function used to do would delete the <svg> on the first update and never bring it back.
   */
  const CTX_RING = '<svg class="ctx-ring" viewBox="0 0 24 24" aria-hidden="true">' +
    '<circle class="track" cx="12" cy="12" r="9" pathLength="100"></circle>' +
    '<circle class="fill" cx="12" cy="12" r="9" pathLength="100"></circle></svg>';
  let ctxNum = null;
  function ctxLabel() {
    if (ctxNum && ctxNum.isConnected) return ctxNum;
    ctxChip.classList.add('gauge');
    ctxChip.innerHTML = CTX_RING;
    const l = document.createElement('span'); l.className = 'ctx-l';   // goes when the bar is too narrow (fitBar)
    ctxNum = ctxChip.appendChild(l).appendChild(document.createTextNode(''));
    return ctxNum;
  }
  function renderContext() {
    if (!ctxChip) return;
    if (!ctxUsed) {   // clear, not just hide, so a stale figure can never flash back
      ctxChip.hidden = true; ctxLabel().nodeValue = ''; ctxChip.title = '';
      ctxChip.classList.remove('warn');
      ctxChip.style.removeProperty('--ctx-pct');   // and no stale arc behind the next first render
      fitBar();
      return;
    }
    const win = ctxWindow();
    const pct = Math.min(100, Math.round(ctxUsed / win * 100));
    ctxChip.hidden = false;
    ctxLabel().nodeValue = pct + '%';
    // Set beside the text, from the same number, so the ring and the digits cannot disagree.
    ctxChip.style.setProperty('--ctx-pct', pct);
    ctxChip.classList.toggle('warn', pct >= CTX_WARN_PCT);
    ctxChip.title = fmtTok(ctxUsed) + ' of ' + fmtTok(win) + ' context used — click to /compact';
    fitBar();
  }
  // Go through sendTurn, exactly as typing "/compact" and pressing Enter does: a bare
  // bridge({kind:'user'}) reaches the CLI but creates no turn id, no user block and no busy
  // state, so the panel sits there looking like the click did nothing.
  if (ctxChip) ctxChip.onclick = function () {
    if (busy || !ctxUsed) return;     // request in flight, or nothing to compact yet
    sendTurn('/compact', []);
  };
  // The roster opens through the same dropdown system as the other menus, so it closes on Escape,
  // on an outside click, and whenever another menu opens — without repeating any of that here.
  { const bgChip = document.getElementById('bgChip');
    if (bgChip) bgChip.onclick = function (e) { tg('bgMenu', e); }; }

  /**
   * Display name for any tool: drop an `mcp_`/`mcp__` prefix, then Pascal-case what remains,
   * splitting on runs of underscores. One rule for every tool rather than a special case —
   * `mcp__playwright__browser_click` reads as `PlaywrightBrowserClick`, keeping the server for
   * provenance, while names that are already Pascal-case (Read, ExitPlanMode) pass through
   * untouched because only the first letter of each segment is forced up.
   * DISPLAY only: `openTool.name` / `ev.tool` comparisons keep the raw id.
   */
  function toolLabel(name) {
    const raw = String(name || 'tool');
    return raw.replace(/^mcp_+/, '')
      .split(/_+/).filter(Boolean)
      .map(function (w) { return w.charAt(0).toUpperCase() + w.slice(1); })
      .join('') || raw;
  }


  function fmtSize(b) {
    b = Number(b) || 0;
    if (!b) return '';
    if (b < 1024) return b + ' B';
    if (b < 1048576) return Math.round(b / 1024) + ' KB';
    return (b / 1048576 >= 10 ? Math.round(b / 1048576) : Math.round(b / 104857.6) / 10) + ' MB';
  }
  function fmtTok(n) {
    n = Number(n) || 0;
    if (n < 1000) return String(n);
    // whole-session totals reach millions, so roll over rather than printing "23695k"
    if (n >= 1000000) {
      const m = n / 1000000;
      return (m >= 100 ? Math.round(m) : Math.round(m * 10) / 10).toString() + 'M';
    }
    const k = n / 1000;
    return (k >= 100 ? Math.round(k) : Math.round(k * 10) / 10).toString() + 'k';
  }
  function fmtDur(ms) {
    let s = Math.max(1, Math.round(ms / 1000));
    const h = Math.floor(s / 3600); s -= h * 3600;
    const m = Math.floor(s / 60); s -= m * 60;
    const parts = [];
    if (h) parts.push(h + 'h');
    if (m) parts.push(m + 'm');
    if (s || !parts.length) parts.push(s + 's');
    return parts.join(' ');
  }

  /**
   * Everything a `result` frame teaches the footer and the gauge, in one callable piece so the
   * harness can drive it without rendering a whole result's chrome:
   * - item 17a: the AUTHORITATIVE window → gauge denominator (and windowConfirmed, so the
   *   roster/tag seed stops re-seeding the current selection);
   * - fast-mode truth (state + reason), snapping an optimistic toggle back when the account
   *   gates it and tracking on/cooldown/off across turns.
   */
  function reconcileFromResult(ev) {
    // modelUsage is keyed by the REAL id — `default` matches nothing there, so the Default
    // selection asks again by what it resolves to (effectiveModelId, 30-menus.js).
    const usage = ev.modelUsage || ev.model_usage;
    const row = rosterFor(currentModel);
    const w = windowFromUsage(usage, currentModel) || windowFromUsage(usage, effectiveModelId()) ||
      windowFromUsage(usage, row && row.resolvedModel);
    if (w && w !== ctxWindowFromCli) { ctxWindowFromCli = w; renderContext(); }
    if (w) windowConfirmed = true;
    if (typeof ev.fast_mode_state === 'string') {
      fastModeState = ev.fast_mode_state;
      fastModeReason = ev.fast_mode_disabled_reason || '';
      syncModelFooter();
    }
  }
  // Checklist 1.24: `result.terminal_reason` (19 values, protocol doc § 6) says WHY the turn ended.
  // "completed" is the normal case and stays silent; a user stop already reads "Stopped" (the
  // aborted_* reasons are exactly that); everything else — max_turns, prompt_too_long,
  // budget_exhausted, stop_hook_prevented, … — is a fact the summary line would otherwise hide.
  // Wording is the CLI's own token with underscores as spaces: 19 values is too many to rename
  // by hand, and a reader who greps the protocol doc should find the same word. Measured live
  // 2026-08-29 (2.1.251): a normal turn carries terminal_reason:"completed".
  const SILENT_END = { completed: 1, aborted_streaming: 1, aborted_tools: 1, background_requested: 1 };
  function turnEndReason(ev) {
    const r = ev.terminal_reason;
    if (typeof r !== 'string' || !r || SILENT_END[r] || stopping) return;
    (curTurn || log).appendChild(statusLine('Turn ended early · ' + r.replace(/_/g, ' '), SVG_ALERT, 'status err'));
  }
  /* ---------- model-switch handoff: the client's half ----------
     A turn that ended with the marker (turnHandoff): draw the line, then make the changes in
     order — the model (wait for the CLI's answer, `__model_set`), fast mode (apply_flag_settings,
     no answer to wait for), the effort level (a muted /effort turn, exactly the slider's path —
     the user's pick 2026-11-25; wait for its result) — and only then send the continue message
     as the next turn. Nothing is changed when a value is outside the protocol, the model is not in
     the roster, or fast mode is asked of a model without it; nothing after a Stop or an error,
     or past HANDOFF_MAX changes in a row with nothing typed by the user in between. */
  const HANDOFF_MAX = 30;   // user, 2026-11-25
  let handoffPending = null, handoffRun = 0;
  function handoffProblem(mark) {
    if (mark.model && (HANDOFF_MODELS.indexOf(mark.model) < 0 ||
        !allModels().some(function (m) { return m.value === mark.model; })))
      return "Claude asked to switch to '" + mark.model + "', which is not a model this panel can switch to.";
    if (mark.effort && HANDOFF_EFFORTS.indexOf(mark.effort) < 0)
      return "Claude asked for effort '" + mark.effort + "', which is not an effort level.";
    if (mark.speed && HANDOFF_SPEEDS.indexOf(mark.speed) < 0)
      return "Claude asked for speed '" + mark.speed + "', which is neither fast nor standard.";
    if (mark.speed === 'fast') {
      const target = allModels().find(function (m) { return m.value === (mark.model || currentModel); });
      if (!target || !target.supportsFastMode)
        return 'Claude asked for fast mode on ' + chipLabelFor(mark.model || currentModel) + ', which does not offer it.';
      // The account gate (measured live 2026-11-25: `extra_usage_disabled` with usage credits off)
      // snaps the switch back on the next result and the step would run at standard speed — and
      // Claude, told fast mode is still off, asked again. Only the SDK gate is ours to clear.
      if (fastModeState !== 'on' && fastModeReason && fastModeReason !== 'sdk_opt_in_required')
        return 'Claude asked for fast mode, which this account cannot use now (' +
          (fastModeReason === 'extra_usage_disabled' ? 'usage credits are off' : fastModeReason) + ').';
    }
    return null;
  }
  function startHandoff(mark) {
    const problem = handoffProblem(mark);
    if (problem) {
      statusLine(problem + ' Nothing was changed.', SVG_ALERT, 'status err');
      return false;
    }
    if (handoffRun >= HANDOFF_MAX) {
      statusLine('Stopped after ' + HANDOFF_MAX + ' automatic model switches in a row. Send "continue next=' + mark.next + '" to go on.', SVG_ALERT, 'status err');
      return false;
    }
    handoffRun++;
    handoffLine(mark);
    handoffPending = { mark: mark, wait: null, model: !!mark.model && mark.model !== currentModel,
                       speed: !!mark.speed, effort: !!mark.effort };
    handoffAdvance();
    return true;
  }
  // The next change still to make, or the continue message when none is left.
  function handoffAdvance() {
    const h = handoffPending;
    if (!h) return;
    const mark = h.mark;
    h.wait = null;
    if (h.model) {
      h.model = false; h.wait = 'model';
      showModel(mark.model);
      bridge({ kind: 'model', model: mark.model, ack: true });
      return;
    }
    if (h.speed) {
      h.speed = false;
      const on = mark.speed === 'fast';
      if ((fastModeState === 'on') !== on) {
        fastModeState = on ? 'on' : 'off'; fastModeReason = '';
        bridge({ kind: 'fastMode', on: on });
        syncModelFooter();
      }
    }
    if (h.effort) {
      h.effort = false; h.wait = 'effort';
      const i = efDots.findIndex(function (d) { return d.dataset.v === mark.effort; });
      if (i >= 0) setEffortUI(i);
      effortMuted = true;
      bridge({ kind: 'user', text: '/effort ' + mark.effort });
      return;
    }
    handoffPending = null;
    if (busy) return;   // a turn the CLI started on its own got there first
    sendTurn('continue next=' + mark.next, [], null, true);
  }
  // __model_set: the CLI took the switch.
  function handoffContinue(model) {
    const h = handoffPending;
    if (!h || h.wait !== 'model' || h.mark.model !== model) return;
    handoffAdvance();
  }
  // The muted /effort turn's result.
  function handoffEffortDone() {
    const h = handoffPending;
    if (h && h.wait === 'effort') handoffAdvance();
  }

  function onResult(ev) {
    msgStreamed = false;   // an interrupted stream must not mark the next message as drawn
    // A result that ends NO request this page started. The CLI emits one on `--resume` when a
    // background task of the PREVIOUS process is reported (system/task_notification
    // status:"stopped" → init → result num_turns 0, duration_ms ~19, usage all 0; measured
    // 2026-10-11 on 2.1.296 over stdio, fixture 100) — an empty wake whose summary read
    // "✻ Pondered for 1s" right under the Resumed line (fmtDur floors at 1 s). Nothing was sent,
    // streamed or counted, so there is nothing to summarise. A real wake turn (11.7) has
    // num_turns ≥ 1 and keeps its line; anything the page waited for (busy / workStart) is untouched.
    // (not reqTokens: it keeps the LAST request's count until the next sendTurn, so an idle page
    // after a finished turn still has one — fixture 100 step 3 caught the stricter guard)
    if (ev.num_turns === 0 && !busy && !workStart) return;
    const usage = ev.usage || {};
    if (typeof usage.output_tokens === 'number') reqTokens += usage.output_tokens;
    // Item 17a and the footer switches. Deliberately ABOVE the background-task early return
    // below: an intermediate result carries modelUsage too, and the window is worth taking from
    // the first one that offers it rather than waiting for the turn to finish suspending. A miss
    // returns 0 and leaves the tag-derived seed alone.
    reconcileFromResult(ev);
    finishBubble();
    curBubble = null;
    finishThinking();
    // A background subagent suspends the turn: the CLI emits an intermediate `result` while the
    // task runs, then resumes and emits the real one after it reports back (same session_id, so
    // that can't discriminate). Don't finalize — no summary, keep the loader spinning — while any
    // SUSPENDING task is still pending. pendingBgTasks already excludes background shells
    // (task_type "local_bash", see background_tasks_changed): a shell outlives its turn, so for
    // those this result IS the true end. background_tasks_changed empties just before the last
    // result in the subagent case.
    if (!ev.is_error && pendingBgTasks > 0) return;
    const handoff = turnHandoff; turnHandoff = null;
    // 8.12: Stop pressed on the phone ends the turn like Stop here (MEASURED 2026-12-24: is_error,
    // terminal_reason aborted_streaming) — without this it read as an error with a Retry line.
    if (remoteOn() && /^aborted_/.test(ev.terminal_reason || '')) stopping = true;
    // Total request wall-clock (workStart persists across suspends since we don't setBusy(false)
    // on the intermediate results); reqTokens is summed across every turn in the request.
    const durMs = workStart ? Date.now() - workStart : (typeof ev.duration_ms === 'number' ? ev.duration_ms : 0);
    const outTok = reqTokens || (turnTokens + msgTokens);
    setBusy(false);
    if (ev.is_error) {
      // error_max_turns / error_max_budget_usd / … arrive with result:null and the readable text
      // in `errors[]` (measured 2026-08-29, 2.1.251: errors:["Reached maximum number of turns (1)"]);
      // the subtype token is the last resort, not the first.
      const errs = Array.isArray(ev.errors) ? ev.errors.filter(function (e) { return typeof e === 'string' && e; }) : [];
      const resultText = (typeof ev.result === 'string' && ev.result) ? ev.result
        : errs.length ? errs.join('\n') : (ev.subtype || 'error');
      // drain stashed synthetic texts the result does NOT literally repeat — chronologically first
      syntheticEcho.forEach(function (t) { if (t !== resultText) errorBlock(t); });
      if (stopping) { statusLine('Stopped', SVG_STOP); }
      else {
        // the one copy of the taped API-error echo — its identical synthetic twin was stashed
        errorBlock(resultText);
        addRetryLine();
      }
    } else {
      // A <synthetic> frame on a SUCCESSFUL result is not an API-error echo — it is a local
      // built-in's output (/context, /list-agents, …), which the CLI tags '<synthetic>' since
      // ~2.1.24x/2.1.25x (measured 2026-09-04 on 2.1.260; on 2.1.233 the same output was a PLAIN
      // assistant frame, fixture 47). The result's is_error is the discriminator the stash cannot
      // know at push time — fixture 56's taped API echo says subtype:'success' WITH is_error, so
      // subtype can't split them. Error → red echo above; success → the prose it always was.
      // Not track()ed: no stampMessage follows a result, and a pending block would be stamped by
      // the NEXT message's uuid.
      syntheticEcho.forEach(function (t) { mdBlock(el('blk', ''), t); });
      if (handoff && !stopping) startHandoff(handoff);
      const done = el('done', '');
      // reqSeed makes this line's verb survive a resume: the parser hashes the same uuid.
      done.innerHTML = doneHtml(durMs, outTok, reqSeed, null, usage.speed === 'fast');   // time always; token segment only when non-zero
    }
    turnEndReason(ev);
    syntheticEcho = [];   // turn-scoped: a stale echo must not leak into the next result
    // The queue waits for the request to END, not for the stream to go quiet: draining here means
    // a follow-up never lands mid-turn. `stopping` is still true for an interrupted turn, which is
    // exactly when the queue must NOT fire — read it before it is cleared.
    const wasStopped = stopping;
    stopping = false;
    // a handoff in flight goes first: what was typed ahead is sent when the chain of steps ends
    if (!handoffPending) drainQueue(wasStopped);
  }

