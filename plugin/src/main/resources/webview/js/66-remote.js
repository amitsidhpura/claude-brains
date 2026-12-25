  /* ---------- 8.12 Remote Control ----------
     The conversation goes on from the phone or claude.ai: the CLI holds the link, Kotlin owns its
     state (RemoteControl.kt) and pushes `__remote {status, url?, error?, hint?, say?}` and, with each
     initialize, `__remote {available}`. Turned on only by the user, never by itself and never
     saved: /remote-control (alias /rc), or a click on the phone icon in the message box's bar
     (user's picks: icon only, no label, 2026-12-24; always there and orange when on, 2026-12-25).
     Once it is connecting, on or failed, the icon opens a menu instead. A CLI that does not offer
     Remote Control has no icon. `say` adds a line to the log, because an icon alone cannot tell
     what happened. */
  let remote = { available: false, status: 'off', url: '', error: '' };
  const rcWrap = document.getElementById('rcWrap'), rcChip = document.getElementById('rcChip'),
        rcTitle = document.getElementById('rcTitle'), rcItems = document.getElementById('rcItems');
  const RC_WORDS = { off: 'Turn on Remote Control', connecting: 'Remote Control is connecting…', on: 'Remote Control is on', failed: 'Remote Control failed' };
  function remoteOn() { return remote.status === 'on'; }

  function onRemoteState(ev) {
    if ('available' in ev && ev.available !== remote.available) {
      remote.available = ev.available === true;
      renderPins();                       // 7.13: a pinned /remote-control comes and goes with it
      renderRemote();
    }
    if (typeof ev.status !== 'string') return;
    remote.status = ev.status; remote.url = ev.url || ''; remote.error = ev.error || '';
    renderRemote();
    if (!ev.say) return;
    if (ev.status === 'on') statusLine('Remote Control is on. Continue here, on your phone or at claude.ai/code.', SVG_PHONE);
    else if (ev.status === 'off') statusLine('Remote Control is off', SVG_PHONE);
    else if (ev.status === 'failed') statusLine('Remote Control failed: ' + (remote.error || 'unknown reason') + (ev.hint ? '. ' + ev.hint : ''), SVG_PHONE, 'status err');
  }
  function renderRemote() {
    const s = remote.status;
    rcWrap.hidden = s === 'off' && !remote.available;
    rcChip.className = 'icon-btn rc-' + s;
    rcChip.title = RC_WORDS[s] || '';
    fitBar();
    if (s === 'off') { menuEl('rcMenu').classList.remove('show'); rcItems.textContent = ''; return; }
    rcTitle.textContent = RC_WORDS[s] + (s === 'failed' && remote.error ? ': ' + remote.error : '');
    const row = function (act, icon, text) {
      return '<div class="popup-item" data-act="' + act + '"><span class="pi-ic">' + icon + '</span><div class="pi-body"><div class="pi-title">' + text + '</div></div></div>';
    };
    rcItems.innerHTML =
      s === 'on' ? row('open', SVG_EXTERNAL, 'Open on claude.ai') + row('copy', SVG_COPY, 'Copy link') + row('off', SVG_POWER, 'Turn off')
      : s === 'failed' ? row('on', SVG_RETRY, 'Try again') + row('off', SVG_X, 'Dismiss')
      : row('off', SVG_X, 'Cancel');
  }
  function setRemote(on) { bridge({ kind: 'remote', on: on ? 'true' : 'false' }); }
  // /remote-control: in, and out again when the link is open or opening.
  function toggleRemote() { setRemote(!(remoteOn() || remote.status === 'connecting')); }
  rcChip.onclick = function (e) {
    if (remote.status !== 'off') return tg('rcMenu', e);
    closeMenus(); setRemote(true);
  };
  rcItems.addEventListener('click', function (e) {
    const it = e.target.closest('.popup-item'); if (!it) return;
    e.stopPropagation();   // a new state redraws the rows, and a removed target reads as an outside click
    closeMenus();
    const act = it.dataset.act;
    if (act === 'open') { if (remote.url) bridge({ kind: 'browse', url: remote.url }); }
    else if (act === 'copy') { if (remote.url) bridge({ kind: 'copy', text: remote.url }); }
    else setRemote(act === 'on');
  });

  // A prompt sent from the phone or claude.ai: the CLI's echo of it, which arrives just before its
  // reply starts (MEASURED 2026-12-24, 2.1.358, --replay-user-messages). The panel's own prompts are
  // echoed too, WITHOUT an origin: they are drawn already. `content` is a string or an array.
  function isRemotePrompt(ev) { return ev.isReplay === true && !!ev.origin && ev.origin.kind === 'human'; }
  function onRemotePrompt(ev) {
    const c = ev.message && ev.message.content;
    const blocks = typeof c === 'string' ? [{ type: 'text', text: c }] : Array.isArray(c) ? c : [];
    const text = blocks.filter(function (b) { return b.type === 'text' && b.text; }).map(function (b) { return b.text; }).join('\n').trim();
    const atts = blocks.filter(function (b) { return b.type === 'image' || b.type === 'document'; }).map(function (b) {
      const s = b.source || {}, b64 = s.type === 'base64';
      return b.type === 'image'
        ? { kind: 'image', media_type: s.media_type || 'image/png', data: b64 ? s.data : '', name: 'image' }
        : { kind: 'pdf', media_type: s.media_type || 'application/pdf', data: b64 ? s.data : '', name: b.title || 'document' };
    });
    if (!text && !atts.length) return;
    if (!busy) {
      beginTurn(text, atts, null, true);
      stopping = false; setBusy(true);
      return;
    }
    // It joined a turn that is already running (a prompt sent meanwhile): only the bubble is new. The
    // running request keeps its clock and counts, since one `result` will end both.
    finishBubble(); curBubble = null; finishThinking(); hideWorking();
    daySepBefore(addUserMessage(text, atts, Date.now(), null, true).parentNode);
    turnStamped = false;
    showWorking();
  }

  // The model or the effort was changed on the phone: `session_metadata {metadata:{model}}`, a full
  // id, or `{effort_level}` (MEASURED 2026-12-24 and 25, 2.1.358; the mode comes as an ordinary
  // permissionMode broadcast). The panel follows for this session and saves nothing, as it does
  // for a mode the CLI reports.
  function followRemote(meta) {
    if (!remoteOn()) return;
    const i = efDots.findIndex(function (d) { return d.dataset.v === meta.effort_level; });
    if (i >= 0) setEffortUI(i);
    followRemoteModel(meta.model);
  }
  function followRemoteModel(id) {
    if (typeof id !== 'string' || !id) return;
    if (strip1m(effectiveModelId() || '') === strip1m(id)) return;
    const cur = rosterFor(currentModel);
    if (cur && strip1m(cur.resolvedModel || cur.value) === strip1m(id)) return;
    const row = models.find(function (m) { return m.value !== 'default' && rosterIs(m, id); }) || rosterFor(id);
    showModel(row ? row.value : id);
  }
  function rosterIs(m, id) { return strip1m(m.value) === strip1m(id) || strip1m(m.resolvedModel || '') === strip1m(id); }

  // A card whose ask the CLI took back. With the link open that is nearly always an answer (or a
  // Stop) given on the phone; the frame does not say which, so neither does the line: neutral, not
  // the green of an accept or the red of a refusal.
  function settledElsewhere() { return remoteOn() && !stopping; }
  function withdrawnHtml() {
    return settledElsewhere() ? '<span class="und-t">✓ Settled on another device</span>'
                              : '<span class="no-t">✗ Withdrawn — Claude stopped waiting</span>';
  }
