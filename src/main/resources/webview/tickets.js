/**
 * The ticket strip above the working strip, its popover, and the log's ticket rows.
 *
 * The IDE sends a full `tickets` snapshot on every change: the chat's tracked tickets (Done last) and the seen ones.
 * Chips show tracked tickets except a parent whose subtickets the chat tracks; chips that don't fit fold into All…,
 * Done ones first. A chip opens a non-modal popover with the ticket's details and its actions; All… opens the same
 * popover listing every ticket, subtickets under their parent, and seen tickets with Add.
 *
 * Keys: Tab enters the strip once; Left, Right, Home and End move between chips; Enter or Space opens a chip's
 * popover and focuses its first control (a click focuses the popover itself, so no focus ring shows); Escape closes it
 * and gives focus back to the chip; Tab past the popover's last control closes it.
 */
window.Tickets = (function () {
  'use strict';

  /** The statuses the menu offers, as the IDE names them and as the page shows them. */
  const STATUSES = [['working', 'Working'], ['needs_you', 'Needs you'], ['in_review', 'In review'], ['blocked', 'Blocked'], ['queued', 'Queued'], ['done', 'Done']];

  /** Above this many tickets a log row counts them instead of listing them. */
  const MAX_LISTED = 3;

  /** The popover's controls, in focus order. */
  const CONTROLS = 'button:not([hidden]), a[href], select';

  /** The popover's widest, so it reads as a callout from its chip rather than a panel across the chat. */
  const POPOVER_MAX_WIDTH = 440;

  /** The gap between the popover and the page's sides. */
  const POPOVER_MARGIN = 10;

  /**
   * Wires [strip] and [popover]. `ui` gives the page's helpers: `h(tag, attrs, ...children)` makes a trusted element,
   * `send(msg)` posts to the IDE, `placeAbove(popover, rect, maxWidth, margin)` puts a popover above a rect, and
   * `movers` are the elements below the strip whose size changes move it. Returns
   * `{ update(msg), renderEvent(el, item), close(refocus) }`.
   */
  function install(strip, popover, ui) {
    const { h, send, placeAbove, movers } = ui;
    const following = new ResizeObserver(() => { if (openFor) place(); });
    [strip, ...(movers || [])].filter(Boolean).forEach((el) => following.observe(el));
    let state = { tracked: [], seen: [], current: null };
    let openFor = null;
    /** Whether this chat has shown a chip, so a strip emptied by removals keeps All… for adding tickets back. */
    let hadChips = false;

    /** The classes of a dot that shows [status] in its colour. */
    const dotClass = (status) => 'tdot ts-' + (status || 'none');
    const dot = (status) => h('span', { class: dotClass(status), 'aria-hidden': 'true' });
    /** A chip's accessible name: its id and status, with the step when there is one. */
    const label = (t) => t.displayId + ', ' + (t.statusLabel || 'No status') + (t.step ? ': ' + t.step : '');
    /** A chip's hover text: its id and title, then its status and step on the next line. */
    const hover = (t) => t.displayId + (t.title ? ' ' + t.title : '') + '\n' + (t.statusLabel || 'No status') + (t.step ? ': ' + t.step : '');

    /** Tracked tickets that get a chip: not a parent of another tracked ticket. */
    function chipTickets() {
      const parents = new Set(state.tracked.map((t) => t.parent).filter(Boolean));
      return state.tracked.filter((t) => !parents.has(t.key));
    }

    /**
     * Takes a `tickets` snapshot: redraws the strip and the open popover, closing it if its ticket is gone. Focus inside
     * the popover stays on the same control after the redraw, or moves to its first control when that one is gone.
     */
    function update(msg) {
      state = { tracked: msg.tracked || [], seen: msg.seen || [], current: msg.current || null };
      renderStrip();
      if (!openFor) return;
      const t = openFor === 'all' ? null : find(openFor);
      if (openFor !== 'all' && !t) { close(popover.contains(document.activeElement)); return; }
      const focused = popover.contains(document.activeElement) ? controlSelector(document.activeElement) : null;
      if (t) renderTicket(t); else renderAll();
      place();
      if (focused) (popover.querySelector(focused) || popover.querySelector(CONTROLS) || popover).focus({ preventScroll: true });
    }

    /** A selector that finds popover control [el] again after a redraw: by its tag and the data attribute naming it. */
    function controlSelector(el) {
      const named = ['act', 'add', 'chat'].find((name) => el.dataset[name]);
      return el.tagName.toLowerCase() + (named ? '[data-' + named + '="' + CSS.escape(el.dataset[named]) + '"]' : '');
    }

    /** The tracked or seen ticket with [key], if the chat has it. */
    function find(key) { return state.tracked.find((t) => t.key === key) || state.seen.find((t) => t.key === key); }

    /**
     * Redraws the chips and All…, folds what doesn't fit, and keeps the strip's one tab stop and any focus on it. With
     * no chips the strip hides, unless chips were shown before and seen tickets are left: then All… alone stays, so a
     * removed ticket can be added back.
     */
    function renderStrip() {
      const focused = strip.contains(document.activeElement) ? document.activeElement.dataset.key : null;
      const shown = chipTickets();
      if (shown.length) hadChips = true;
      strip.hidden = shown.length === 0 && !(hadChips && state.seen.length);
      strip.replaceChildren(...shown.map((t) => {
        const chip = h('button', { class: 'tchip' + (t.status === 'done' ? ' done' : ''), 'data-key': t.key, title: hover(t), 'aria-label': label(t),
          'aria-haspopup': 'dialog', 'aria-expanded': String(openFor === t.key), tabindex: '-1' }, dot(t.status), t.displayId);
        if (t.key === state.current) chip.setAttribute('aria-current', 'true');
        return chip;
      }));
      strip.append(h('button', { class: 'tchip more', 'data-key': 'all', tabindex: '-1', 'aria-haspopup': 'dialog', 'aria-expanded': String(openFor === 'all') }, 'All…'));
      fold();
      const chips = visibleChips();
      const stop = chips.find((c) => c.dataset.key === focused) || chips.find((c) => c.getAttribute('aria-current') === 'true') || chips[0];
      if (!stop) return;
      stop.tabIndex = 0;
      if (focused) stop.focus();
    }

    /** The chips not folded away, All… included, in order. */
    function visibleChips() { return [...strip.querySelectorAll('.tchip:not([hidden])')]; }

    /** Hides chips that don't fit, Done first then from the end, and shows All… with the count folded. */
    function fold() {
      const more = strip.querySelector('.tchip.more');
      const chips = [...strip.querySelectorAll('.tchip:not(.more)')];
      const order = [...chips.filter((c) => c.classList.contains('done')).reverse(), ...chips.filter((c) => !c.classList.contains('done')).reverse()];
      let folded = 0;
      more.hidden = state.seen.length === 0;
      for (const chip of order) {
        if (strip.scrollWidth <= strip.clientWidth) break;
        chip.hidden = true;
        folded++;
        more.hidden = false;
      }
      more.textContent = folded ? 'All… +' + folded : 'All…';
      more.setAttribute('aria-label', folded ? 'All tickets, ' + folded + ' more' : 'All tickets');
    }

    /** The chip for ticket [key], or All… for `all`. */
    function chipFor(key) { return strip.querySelector('.tchip[data-key="' + CSS.escape(key) + '"]'); }

    /**
     * Opens the popover for ticket [key], or for the full list when [key] is `all`, scrolled to its top. From the
     * keyboard ([byKeyboard]) it focuses its first control; from a click it focuses the popover itself, so Tab still
     * reaches the controls but no focus ring shows on a control the user didn't pick.
     */
    function open(key, byKeyboard) {
      openFor = key;
      strip.querySelectorAll('.tchip').forEach((c) => c.setAttribute('aria-expanded', String(c.dataset.key === key)));
      if (key === 'all') renderAll(); else renderTicket(find(key));
      popover.hidden = false;
      popover.scrollTop = 0;
      place();
      const first = byKeyboard && popover.querySelector(CONTROLS);
      (first || popover).focus({ preventScroll: true });
    }

    /**
     * Puts the popover just above its chip, or above the strip's start when the chip is folded away, kept inside the
     * page. Runs again whenever the page, the strip or one of the [movers] below it changes size, so the popover
     * follows the strip.
     */
    function place() {
      const chip = chipFor(openFor);
      placeAbove(popover, (chip && !chip.hidden ? chip : strip).getBoundingClientRect(), POPOVER_MAX_WIDTH, POPOVER_MARGIN);
    }

    /** Closes the popover, giving focus back to its chip when [refocus] is set. */
    function close(refocus) {
      if (!openFor) return;
      const key = openFor;
      openFor = null;
      popover.hidden = true;
      strip.querySelectorAll('.tchip').forEach((c) => c.setAttribute('aria-expanded', 'false'));
      if (refocus) {
        const chip = chipFor(key);
        if (chip && !chip.hidden) chip.focus(); else if (visibleChips()[0]) visibleChips()[0].focus();
      }
    }

    /**
     * A pop-up menu of [STATUSES] for ticket [t] that sends `ticketStatus` on change, in a box that draws its arrow and
     * the status's coloured dot, which follows the menu as soon as the user picks.
     */
    function statusMenu(t) {
      const select = h('select', { 'aria-label': 'Status of ' + t.displayId });
      if (!t.status) select.append(h('option', { value: '', disabled: true, selected: true }, 'No status'));
      for (const [id, text] of STATUSES) {
        const option = h('option', { value: id }, text);
        if (id === t.status) option.selected = true;
        select.append(option);
      }
      const statusDot = dot(t.status);
      select.addEventListener('change', () => {
        statusDot.className = dotClass(select.value);
        send({ type: 'ticketStatus', key: t.key, status: select.value });
      });
      return h('span', { class: 'select-box' }, statusDot, select);
    }

    /** A pull request as given: a link when it is an address, plain text such as `#57` otherwise. */
    function pullRequest(pr) {
      return /^https?:\/\//i.test(pr) ? h('a', { class: 'url', href: pr, title: pr }, pr) : pr;
    }

    /**
     * The popover's Close button. It comes last in the popover so opening it focuses the content first; CSS places it
     * at the top right, where IntelliJ popups put theirs.
     */
    function closeButton() {
      return h('button', { class: 'link popover-close', 'data-act': 'close', 'aria-label': 'Close', title: 'Close (Esc)' },
        h('span', { class: 'glyph glyph-close', 'aria-hidden': 'true' }));
    }

    /** Fills the popover with ticket [t]'s details and actions. */
    function renderTicket(t) {
      popover.setAttribute('aria-label', 'Ticket ' + t.displayId);
      const rows = [];
      if (t.parentDisplayId) rows.push(h('dt', {}, 'Part of'), h('dd', {}, t.parentDisplayId + (t.parentTitle ? ' ' + t.parentTitle : '')));
      rows.push(h('dt', {}, 'Status'), h('dd', { class: 'status' }, statusMenu(t), t.trackerStatus ? h('span', { class: 'tracker-tag', title: 'Status in the tracker' }, t.trackerStatus) : null));
      if (t.step) rows.push(h('dt', {}, 'Step'), h('dd', {}, t.step));
      if (t.pr) rows.push(h('dt', {}, 'Pull request'), h('dd', {}, pullRequest(t.pr)));
      if (t.alsoIn && t.alsoIn.length) rows.push(h('dt', {}, 'Also in'), h('dd', {}, ...t.alsoIn.flatMap((o, i) => [
        i ? ', ' : null, h('button', { class: 'link', 'data-chat': o.chat }, o.chat), (o.folder ? ' · ' + o.folder : '') + (o.current ? ' · current ticket' : ''),
      ])));
      if (t.lastChange) rows.push(h('dt', {}, 'Last change'), h('dd', {}, t.lastChange.by + ' · ' + ago(t.lastChange.at)));
      const actions = h('div', { class: 'actions' });
      if (t.url) actions.append(h('button', { 'data-act': 'open' }, 'Open in Tracker'));
      actions.append(h('button', { 'data-act': 'mention' }, 'Show Last Mention'), h('button', { class: 'remove', 'data-act': 'remove' }, 'Remove from Chat'));
      const head = h('div', { class: 'head' + (t.title ? '' : ' untitled') }, h('code', {}, t.displayId), t.title ? h('strong', {}, t.title) : null);
      popover.replaceChildren(head, h('dl', {}, ...rows), actions, closeButton());
      popover.dataset.key = t.key;
    }

    /** One row of All…: a seen ticket offers Add, a tracked one shows its status. */
    function listRow(t, child) {
      const row = h('div', { class: 'row' + (child ? ' child' : '') }, dot(t.status), h('code', {}, t.displayId), h('span', { class: 'title' }, t.title || ''));
      row.append(state.seen.includes(t) ? h('button', { class: 'link', 'data-add': t.key, 'aria-label': 'Add ' + t.displayId }, 'Add') : h('span', { class: 'what' }, t.statusLabel || ''));
      return row;
    }

    /** The name of a parent the chat doesn't track, heading its tracked subtickets in All…. */
    function parentRow(t) {
      return h('div', { class: 'row' }, dot(null), h('code', {}, t.parentDisplayId || ''), h('span', { class: 'title' }, t.parentTitle || ''), h('span', {}));
    }

    /** Tracked tickets in order, each subticket right under its parent, named by a heading row when untracked. */
    function trackedRows() {
      const tracked = state.tracked;
      const isTracked = (key) => tracked.some((p) => p.key === key);
      const children = new Map();
      for (const t of tracked) if (t.parent) children.set(t.parent, [...(children.get(t.parent) || []), t]);
      const rows = [];
      const placed = new Set();
      for (const t of tracked) {
        if (t.parent && isTracked(t.parent)) continue;
        if (t.parent) {
          if (placed.has(t.parent)) continue;
          placed.add(t.parent);
          rows.push(parentRow(t), ...children.get(t.parent).map((c) => listRow(c, true)));
          continue;
        }
        rows.push(listRow(t, false), ...(children.get(t.key) || []).map((c) => listRow(c, true)));
      }
      return rows;
    }

    /** Fills the popover with every ticket in the chat: tracked ones, then seen ones with Add. */
    function renderAll() {
      popover.setAttribute('aria-label', 'All tickets in this chat');
      const seen = state.seen.length ? [h('div', { class: 'group' }, 'Seen'), ...state.seen.map((t) => listRow(t, false))] : [];
      const list = h('div', { class: 'list' }, h('div', { class: 'group' }, 'Tracked'), ...trackedRows(), ...seen);
      popover.replaceChildren(h('div', { class: 'head' }, h('strong', {}, 'Tickets in this chat')), list, closeButton());
      delete popover.dataset.key;
    }

    /** How long ago epoch millis [at] was, in words. */
    function ago(at) {
      const s = Math.max(0, Math.round((Date.now() - at) / 1000));
      if (s < 60) return 'just now';
      if (s < 3600) return Math.round(s / 60) + ' min ago';
      if (s < 86400) return Math.round(s / 3600) + ' h ago';
      return Math.round(s / 86400) + ' d ago';
    }

    /** Scrolls the log to the last row that mentions [displayId]. */
    function showLastMention(displayId) {
      const rows = [...document.querySelectorAll('#log-content .msg')].filter((el) => !el.hidden && el.textContent.includes(displayId));
      const last = rows[rows.length - 1];
      if (last) last.scrollIntoView({ block: 'center' });
    }

    strip.addEventListener('click', (e) => {
      const chip = e.target.closest('.tchip');
      if (!chip) return;
      if (openFor === chip.dataset.key) close(true); else open(chip.dataset.key, e.detail === 0);
    });

    strip.addEventListener('keydown', (e) => {
      const chips = visibleChips();
      const i = chips.indexOf(document.activeElement);
      const go = { ArrowRight: i + 1, ArrowLeft: i - 1, Home: 0, End: chips.length - 1 }[e.key];
      if (go === undefined || i < 0) return;
      e.preventDefault();
      const next = chips[Math.max(0, Math.min(chips.length - 1, go))];
      chips.forEach((c) => { c.tabIndex = -1; });
      next.tabIndex = 0;
      next.focus();
    });

    popover.addEventListener('click', (e) => {
      const target = e.target.closest('button');
      if (!target) return;
      const t = popover.dataset.key && find(popover.dataset.key);
      if (target.dataset.act === 'close') close(true);
      else if (target.dataset.add) send({ type: 'ticketAdd', key: target.dataset.add });
      else if (target.dataset.chat) send({ type: 'switchChat', name: target.dataset.chat });
      else if (t && target.dataset.act === 'open') send({ type: 'openUrl', url: t.url });
      else if (t && target.dataset.act === 'mention') { close(false); showLastMention(t.displayId); }
      else if (t && target.dataset.act === 'remove') { send({ type: 'ticketRemove', key: t.key }); close(true); }
    });

    popover.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); close(true); return; }
      if (e.key !== 'Tab') return;
      const controls = [...popover.querySelectorAll(CONTROLS)];
      const edges = e.shiftKey ? [popover, controls[0]] : [controls[controls.length - 1]];
      const leaving = edges.includes(document.activeElement);
      if (leaving) close(false);
    });

    document.addEventListener('pointerdown', (e) => {
      if (openFor && !popover.contains(e.target) && !strip.contains(e.target)) close(false);
    });

    document.addEventListener('click', (e) => {
      const b = e.target.closest('.ticket-event button[data-chat]');
      if (b && b.dataset.chat) send({ type: 'switchChat', name: b.dataset.chat });
    });

    window.addEventListener('resize', () => {
      if (!strip.hidden) renderStrip();
      if (openFor) place();
    });

    /** A log row for a `ticket` item: own changes solid, others' dashed with a link to their chat. */
    function renderEvent(el, item) {
      el.className = 'msg ticket-event' + (item.source === 'own' ? '' : ' elsewhere');
      const tickets = Array.isArray(item.tickets) ? item.tickets : [];
      const status = (STATUSES.find(([, text]) => text === item.status) || ['none'])[0];
      const ids = tickets.length > MAX_LISTED ? tickets.length + ' subtickets' : tickets.join(', ');
      const what = [item.status ? '→ ' + item.status : null, item.pr ? 'PR ' + item.pr : null, item.parent ? 'of ' + item.parent : null].filter(Boolean).join(' · ');
      el.append(dot(status), h('strong', {}, ids), h('span', { class: 'what' }, what));
      if (item.source === 'user') el.append(h('span', { class: 'what' }, 'set by you'));
      if (item.source === 'other') el.append(h('span', { class: 'what' }, 'in'), item.chat ? h('button', { class: 'link', 'data-chat': item.chat }, item.chat) : h('span', { class: 'what' }, 'another chat'));
    }

    return { update, renderEvent, close };
  }

  return { install };
})();
