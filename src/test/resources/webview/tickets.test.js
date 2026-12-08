window.runTicketsTests = function () {
  const results = [];
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  const test = (name, run) => { try { run(); results.push({ name, passed: true }); } catch (error) { results.push({ name, passed: false, error: error.message }); } };
  const receive = (m) => window.chat.receive(m);
  const strip = () => document.getElementById('tickets');
  const popover = () => document.getElementById('ticket-popover');
  const chips = () => [...strip().querySelectorAll('.tchip:not(.more)')];
  const more = () => strip().querySelector('.tchip.more');
  const key = (target, k) => target.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true }));
  const t = (id, extra) => Object.assign({ key: 'clickup:' + id, displayId: id, title: 'T ' + id, url: 'https://x/' + id, status: 'queued', statusLabel: 'Queued', alsoIn: [] }, extra || {});
  window.__sent.length = 0;
  receive({ type: 'reset', items: [] });

  test('the strip is hidden with no tickets', () => {
    receive({ type: 'tickets', tracked: [], seen: [] });
    assert(strip().hidden, 'strip must be hidden');
    assert(getComputedStyle(strip()).display === 'none', 'a hidden strip takes no room');
  });

  test('a parent whose subtickets are tracked gets no chip', () => {
    receive({ type: 'tickets', current: 'clickup:CU-501', tracked: [t('CU-400'), t('CU-501', { parent: 'clickup:CU-400', parentDisplayId: 'CU-400', status: 'working', statusLabel: 'Working' }), t('CU-502', { parent: 'clickup:CU-400' })], seen: [] });
    assert(!strip().hidden, 'strip must show');
    assert(chips().map((c) => c.textContent).join() === 'CU-501,CU-502', 'chips: ' + chips().map((c) => c.textContent).join());
    assert(chips()[0].getAttribute('aria-current') === 'true', 'current chip is marked');
    assert(chips()[0].getAttribute('aria-label') === 'CU-501, Working', 'label carries the status');
    const tipOf = (el) => el.getAttribute('title') || el.dataset.tip || '';
    assert(tipOf(chips()[0]) === 'CU-501 T CU-501\nWorking', 'hover shows the id and title, then the status: ' + JSON.stringify(tipOf(chips()[0])));
  });

  test('Tab enters the strip once and the arrows move between chips', () => {
    assert(chips()[0].tabIndex === 0 && chips()[1].tabIndex === -1, 'only the current chip is in the tab order');
    chips()[0].focus();
    key(chips()[0], 'ArrowRight');
    assert(document.activeElement === chips()[1], 'Right moves to the next chip');
    assert(chips()[1].tabIndex === 0 && chips()[0].tabIndex === -1, 'the focused chip takes the tab stop');
    key(chips()[1], 'Home');
    assert(document.activeElement === chips()[0], 'Home moves to the first chip');
  });

  test('the close button closes a ticket popover and returns focus to its chip', () => {
    chips()[0].click();
    const close = popover().querySelector('button[aria-label="Close"]');
    assert(close, 'the popover has a Close button');
    assert(document.activeElement !== close, 'opening focuses the content, not Close');
    close.click();
    assert(popover().hidden, 'Close closes the popover');
    assert(document.activeElement === chips()[0], 'focus back on the chip');
  });

  test('the close button closes All…', () => {
    strip().querySelector('.tchip.more').click();
    const close = popover().querySelector('button[aria-label="Close"]');
    assert(close, 'All… has a Close button');
    close.click();
    assert(popover().hidden, 'Close closes All…');
  });

  test('a chip opens its popover and Escape returns focus', () => {
    chips()[0].click();
    assert(!popover().hidden, 'popover must open');
    assert(chips()[0].getAttribute('aria-expanded') === 'true', 'the chip says its popover is open');
    assert(popover().textContent.includes('Open in Tracker'), 'has Open in Tracker');
    assert(popover().textContent.includes('Part of') && popover().textContent.includes('CU-400'), 'names the parent');
    key(popover(), 'Escape');
    assert(popover().hidden, 'Escape closes');
    assert(getComputedStyle(popover()).display === 'none', 'a closed popover takes no room');
    assert(document.activeElement === chips()[0], 'focus back on the chip');
  });

  test('the status menu sends the new status', () => {
    chips()[0].click();
    const select = popover().querySelector('select');
    assert(document.activeElement === select, 'the first control takes focus');
    select.value = 'blocked';
    select.dispatchEvent(new Event('change'));
    const sent = window.__sent.filter((m) => m.type === 'ticketStatus').pop();
    assert(sent && sent.key === 'clickup:CU-501' && sent.status === 'blocked', 'sent ' + JSON.stringify(sent));
    assert(popover().querySelector('.select-box .tdot').classList.contains('ts-blocked'), 'the dot shows the picked status');
    key(popover(), 'Escape');
  });

  test('a mouse click focuses the popover itself, not its first control', () => {
    chips()[0].dispatchEvent(new MouseEvent('click', { bubbles: true, detail: 1 }));
    assert(!popover().hidden, 'popover must open');
    assert(document.activeElement === popover(), 'the popover takes focus, not ' + document.activeElement.tagName);
    key(popover(), 'Escape');
    assert(document.activeElement === chips()[0], 'focus back on the chip');
  });

  test('Shift-Tab from a popover opened by a click closes it', () => {
    chips()[0].dispatchEvent(new MouseEvent('click', { bubbles: true, detail: 1 }));
    popover().dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', shiftKey: true, bubbles: true }));
    assert(popover().hidden, 'Shift-Tab out of the popover closes it');
  });

  test('the popover opens above its chip and inside the page', () => {
    assert(!chips()[1].hidden, 'the chip must be showing for this test');
    chips()[1].click();
    const box = popover().getBoundingClientRect();
    const chip = chips()[1].getBoundingClientRect();
    assert(box.bottom <= chip.top, 'above the chip: ' + box.bottom + ' > ' + chip.top);
    assert(box.left >= 0 && box.right <= window.innerWidth, 'inside the page: ' + box.left + '..' + box.right);
    assert(box.left <= chip.left + 1 && box.right >= chip.right - 1, 'over its chip: ' + box.left + '..' + box.right);
    key(popover(), 'Escape');
  });

  test('a snapshot keeps focus in the open popover', () => {
    const tracked = (status, statusLabel) => [t('CU-400'), t('CU-501', { parent: 'clickup:CU-400', parentDisplayId: 'CU-400', status, statusLabel }), t('CU-502', { parent: 'clickup:CU-400' })];
    chips()[0].click();
    assert(document.activeElement === popover().querySelector('select'), 'the select has focus');
    receive({ type: 'tickets', current: 'clickup:CU-501', tracked: tracked('blocked', 'Blocked'), seen: [] });
    const select = popover().querySelector('select');
    assert(document.activeElement === select, 'focus stays on the select, not ' + document.activeElement.tagName);
    assert(select.value === 'blocked', 'the select shows the new status');
    popover().querySelector('[data-act="remove"]').focus();
    receive({ type: 'tickets', current: 'clickup:CU-501', tracked: tracked('working', 'Working'), seen: [] });
    assert(document.activeElement === popover().querySelector('[data-act="remove"]'), 'focus stays on the same action');
    key(document.activeElement, 'Escape');
    assert(popover().hidden, 'Escape still closes');
    assert(document.activeElement === chips()[0], 'focus back on the chip');
  });

  test('a snapshot keeps focus on All…\'s rows', () => {
    receive({ type: 'tickets', tracked: [t('CU-1')], seen: [t('CU-8'), t('CU-9')] });
    more().click();
    popover().querySelector('[data-add="clickup:CU-9"]').focus();
    receive({ type: 'tickets', tracked: [t('CU-1'), t('CU-8')], seen: [t('CU-9')] });
    assert(document.activeElement === popover().querySelector('[data-add="clickup:CU-9"]'), 'focus stays on the same Add');
    popover().querySelector('[data-add="clickup:CU-9"]').click();
    receive({ type: 'tickets', tracked: [t('CU-1'), t('CU-8'), t('CU-9')], seen: [] });
    assert(popover().contains(document.activeElement), 'focus moves to the first control when its own is gone, not ' + document.activeElement.tagName);
    key(document.activeElement, 'Escape');
    receive({ type: 'tickets', current: 'clickup:CU-501', tracked: [t('CU-400'), t('CU-501', { parent: 'clickup:CU-400', parentDisplayId: 'CU-400', status: 'working', statusLabel: 'Working' }), t('CU-502', { parent: 'clickup:CU-400' })], seen: [] });
  });

  test('Open in Tracker and Remove from Chat send the ticket', () => {
    chips()[1].click();
    popover().querySelector('[data-act="open"]').click();
    assert(window.__sent.some((m) => m.type === 'openUrl' && m.url === 'https://x/CU-502'), 'openUrl sent');
    popover().querySelector('[data-act="remove"]').click();
    assert(window.__sent.some((m) => m.type === 'ticketRemove' && m.key === 'clickup:CU-502'), 'ticketRemove sent');
    assert(popover().hidden, 'Remove closes the popover');
  });

  test('a snapshot without the open ticket closes its popover', () => {
    chips()[1].click();
    receive({ type: 'tickets', tracked: [t('CU-1')], seen: [] });
    assert(popover().hidden, 'the popover closes');
    assert(more().hidden, 'All… stays hidden with nothing seen or folded');
  });

  test('All… lists seen tickets with Add', () => {
    receive({ type: 'tickets', tracked: [t('CU-1')], seen: [t('CU-9', { status: undefined, statusLabel: undefined })] });
    assert(!more().hidden, 'All… shows with seen tickets');
    more().click();
    const add = popover().querySelector('[data-add="clickup:CU-9"]');
    assert(add, 'Add button for the seen ticket');
    add.click();
    assert(window.__sent.some((m) => m.type === 'ticketAdd' && m.key === 'clickup:CU-9'), 'ticketAdd sent');
    key(popover(), 'Escape');
  });

  test('All… groups subtickets under their parent', () => {
    strip().style.width = '60px';
    receive({ type: 'tickets', tracked: [t('CU-501', { parent: 'clickup:CU-400' }), t('CU-400'), t('CU-502', { parent: 'clickup:CU-400' })], seen: [] });
    more().click();
    const rows = [...popover().querySelectorAll('.row')].map((r) => r.querySelector('code').textContent + (r.classList.contains('child') ? '>' : ''));
    assert(rows.join() === 'CU-400,CU-501>,CU-502>', 'rows: ' + rows.join());
    key(popover(), 'Escape');
    strip().style.width = '';
  });

  test('subtickets of an untracked parent sit under its name in All…', () => {
    const sub = (id) => t(id, { parent: 'clickup:CU-400', parentDisplayId: 'CU-400', parentTitle: 'Epic' });
    strip().style.width = '60px';
    receive({ type: 'tickets', tracked: [t('CU-7'), sub('CU-501'), sub('CU-502')], seen: [] });
    more().click();
    const rows = [...popover().querySelectorAll('.row')].map((r) => r.querySelector('code').textContent + (r.classList.contains('child') ? '>' : ''));
    assert(rows.join() === 'CU-7,CU-400,CU-501>,CU-502>', 'rows: ' + rows.join());
    key(popover(), 'Escape');
    strip().style.width = '';
  });

  test('chips that do not fit fold into All…, Done first', () => {
    strip().style.width = '260px';
    receive({ type: 'tickets', tracked: [t('CU-11'), t('CU-12'), t('CU-13'), t('CU-14'), t('CU-15', { status: 'done', statusLabel: 'Done' })], seen: [] });
    const hidden = chips().filter((c) => c.hidden).map((c) => c.textContent);
    strip().style.width = '';
    assert(hidden.length > 0, 'some chips fold');
    assert(hidden[0] === 'CU-15' || hidden.includes('CU-15'), 'the Done chip folds first: ' + hidden.join());
    assert(!more().hidden && more().textContent === 'All… +' + hidden.length, 'All… counts them: ' + more().textContent);
  });

  test('ticket rows render, dashed for other chats', () => {
    receive({ type: 'items', items: [
      { id: 'e1', kind: 'ticket', tickets: ['CU-1'], status: 'Working', source: 'own' },
      { id: 'e2', kind: 'ticket', tickets: ['CU-1'], status: 'In review', pr: '#57', source: 'other', chat: 'Review fixes' },
    ] });
    const rows = [...document.querySelectorAll('#log-content .ticket-event')];
    assert(rows.length === 2, 'two rows');
    assert(rows[1].classList.contains('elsewhere'), 'other chat row is dashed');
    window.__sent.length = 0;
    receive({ type: 'item', item: { id: 'e2', kind: 'ticket', tickets: ['CU-1'], status: 'In review', pr: '#57', source: 'other', chat: 'Review fixes' } });
    rows[1].querySelector('button[data-chat]').click();
    assert(window.__sent.filter((m) => m.type === 'switchChat' && m.name === 'Review fixes').length === 1, 'switchChat sent once: ' + JSON.stringify(window.__sent));
  });

  test('a change to many subtickets is counted', () => {
    receive({ type: 'item', item: { id: 'e3', kind: 'ticket', tickets: ['A-1', 'A-2', 'A-3', 'A-4'], status: 'Queued', parent: 'A-0', source: 'own' } });
    const row = [...document.querySelectorAll('#log-content .ticket-event')].pop();
    assert(row.textContent.includes('4 subtickets') && row.textContent.includes('of A-0'), 'row: ' + row.textContent);
  });

  test('track_ticket tool rows are hidden', () => {
    receive({ type: 'item', item: { id: 'tt', kind: 'tool', name: 'mcp__tether__track_ticket', input: {}, status: 'done' } });
    const el = [...document.querySelectorAll('#log-content > *')].pop();
    assert(el.hidden, 'the tool row must be hidden');
  });

  test('a reset closes the popover', () => {
    receive({ type: 'tickets', tracked: [t('CU-1')], seen: [] });
    chips()[0].click();
    receive({ type: 'reset', items: [] });
    assert(popover().hidden, 'the popover closes on reset');
  });

  test('removing the last tracked ticket keeps All… to add it back', () => {
    receive({ type: 'tickets', tracked: [t('CU-1')], seen: [] });
    chips()[0].click();
    popover().querySelector('[data-act="remove"]').click();
    receive({ type: 'tickets', tracked: [], seen: [t('CU-1')] });
    assert(!strip().hidden, 'the strip stays');
    assert(chips().length === 0 && !more().hidden, 'only All… shows');
    assert(document.activeElement === more(), 'focus moves to All…, not ' + document.activeElement.tagName);
    more().click();
    assert(popover().querySelector('[data-add="clickup:CU-1"]'), 'All… offers Add for the removed ticket');
    key(popover(), 'Escape');
    receive({ type: 'tickets', tracked: [], seen: [] });
    assert(strip().hidden, 'with nothing left at all the strip hides');
  });

  test('All… opens scrolled to its top', () => {
    receive({ type: 'tickets', tracked: Array.from({ length: 40 }, (_, i) => t('CU-T' + i)), seen: [t('CU-S1')] });
    more().click();
    assert(popover().scrollHeight > popover().clientHeight, 'the list must overflow for this test');
    assert(popover().scrollTop === 0, 'scrolled to ' + popover().scrollTop);
    popover().scrollTop = 50;
    chips()[0].click();
    more().click();
    assert(popover().scrollTop === 0, 'reopened from another popover, scrolled to ' + popover().scrollTop);
    key(popover(), 'Escape');
  });

  test('the view button switches the strip to cards and back, and the IDE is told', () => {
    receive({ type: 'tickets', current: 'clickup:CU-1', tracked: [t('CU-1', { status: 'working', statusLabel: 'Working', step: 'Writing tests', pr: 'https://github.com/a/b/pull/57' })], seen: [] });
    const view = () => strip().querySelector('.tview');
    assert(view() && view().getAttribute('aria-pressed') === 'false', 'the view button shows, not pressed');
    window.__sent.length = 0;
    view().click();
    assert(window.__sent.some((m) => m.type === 'ticketView' && m.cards === true), 'ticketView sent: ' + JSON.stringify(window.__sent));
    assert(strip().classList.contains('cards') && view().getAttribute('aria-pressed') === 'true', 'the strip shows cards');
    const card = chips()[0];
    assert(card.classList.contains('tcard'), 'the chip is a card');
    assert(card.querySelector('.title').textContent === 'T CU-1', 'the card shows the title');
    assert(card.querySelector('.step').textContent === 'Writing tests', 'the card shows the step');
    assert(card.querySelector('.meta').textContent === 'Working · PR #57', 'the card shows the status and facts: ' + card.querySelector('.meta').textContent);
    assert(document.activeElement === view(), 'focus stays on the view button');
    view().click();
    assert(!strip().classList.contains('cards') && !chips()[0].classList.contains('tcard'), 'back to chips');
  });

  test('a snapshot with cards on shows cards, and All… lists cards with Add for seen tickets', () => {
    receive({ type: 'tickets', cards: true, tracked: [t('CU-1', { status: 'blocked', statusLabel: 'Blocked' }), t('CU-2', { title: null })], seen: [t('CU-9', { status: null, statusLabel: null })] });
    assert(chips().every((c) => c.classList.contains('tcard')), 'every chip is a card');
    assert(chips()[1].querySelector('.l1').textContent === 'CU-2' && chips()[1].querySelector('.l1.untitled'), 'an untitled ticket shows its id alone');
    strip().style.width = Math.round(2.5 * chips()[0].offsetWidth) + 'px';
    try {
      receive({ type: 'tickets', cards: true, tracked: [1, 2, 3, 4, 5].map((n) => t('CU-' + n)), seen: [] });
      const folded = chips().filter((c) => c.hidden);
      assert(folded.length > 0 && folded.every((c) => getComputedStyle(c).display === 'none'), 'cards that do not fit fold away');
      assert(strip().scrollWidth <= strip().clientWidth, 'the rest fit: ' + strip().scrollWidth + ' > ' + strip().clientWidth);
    } finally {
      strip().style.width = '';
    }
    receive({ type: 'tickets', cards: true, tracked: [t('CU-1', { status: 'blocked', statusLabel: 'Blocked' }), t('CU-2', { title: null })], seen: [t('CU-9', { status: null, statusLabel: null })] });
    more().click();
    assert(popover().classList.contains('detailed'), 'All… lists cards');
    assert(popover().querySelectorAll('.card').length === 3, 'one card per ticket');
    assert(popover().querySelector('.card .st').textContent === 'Blocked', 'a tracked card shows its status');
    assert(popover().querySelector('.card [data-add="clickup:CU-9"]'), 'a seen card offers Add');
    key(popover(), 'Escape');
    chips()[0].click();
    assert(!popover().classList.contains('detailed'), 'a ticket popover is not a list');
    key(popover(), 'Escape');
    receive({ type: 'tickets', tracked: [], seen: [] });
  });

  test('tickets turned off hide the strip and close the popover; turning them on shows them again', () => {
    receive({ type: 'tickets', tracked: [t('CU-1')], seen: [] });
    chips()[0].click();
    receive({ type: 'item', item: { id: 'tk-off', kind: 'ticket', source: 'own', tickets: ['CU-1'], status: 'Working' } });
    const row = document.querySelector('[data-id="tk-off"]') || [...document.querySelectorAll('.msg.ticket-event')].pop();
    receive({ type: 'tickets', enabled: false });
    assert(strip().hidden && popover().hidden, 'strip and popover hide');
    assert(getComputedStyle(row).display === 'none', 'the log\'s ticket rows hide');
    receive({ type: 'tickets', tracked: [t('CU-1')], seen: [] });
    assert(!strip().hidden && chips().length === 1, 'the strip comes back');
    assert(getComputedStyle(row).display !== 'none', 'and so do the rows');
    receive({ type: 'tickets', tracked: [], seen: [] });
  });

  test('show_tickets draws cards in groups; Add to List asks the IDE and the card follows the snapshot', () => {
    const shown = (id, extra) => Object.assign({ id, title: 'Shown ' + id, url: 'https://linear.app/t/issue/' + id + '/x', status: 'Todo' }, extra || {});
    const input = { tracker: 'Linear', groups: [{ heading: 'Next up', tickets: [shown('ENG-1'), shown('ENG-2', { assignee: 'Ann' })] }, { heading: 'Done', tickets: [shown('ENG-3')] }] };
    receive({ type: 'tickets', enabled: false });
    const seenShown = ['ENG-1', 'ENG-2', 'ENG-3'].map((id) => t(id, { key: 'linear:' + id, tracker: 'linear', status: null, statusLabel: null }));
    receive({ type: 'tickets', tracked: [], seen: seenShown });
    assert(strip().hidden, 'seen tickets alone keep the strip hidden');
    receive({ type: 'item', item: { id: 'st', kind: 'tool', name: 'mcp__tether__show_tickets', input, status: 'done' } });
    const el = [...document.querySelectorAll('#log-content > *')].pop();
    assert(!strip().hidden && !more().hidden && chips().length === 0, 'after a shown list the strip offers All… for its seen tickets');
    more().click();
    assert(popover().textContent.includes('Shown ENG-1') || popover().textContent.includes('T ENG-1'), 'All… lists them: ' + popover().textContent);
    key(popover(), 'Escape');
    const cards = () => [...el.querySelectorAll('.icard')];
    assert(el.classList.contains('shown-tickets') && !el.hidden, 'the call is drawn as cards');
    assert([...el.querySelectorAll('.tgrid-head h3')].map((x) => x.textContent).join() === 'Next up,Done', 'one heading per group');
    assert(cards().length === 3, 'one card per ticket');
    assert(cards()[1].querySelector('.meta').textContent === 'Linear: Todo · Ann', 'the tracker status and assignee: ' + cards()[1].querySelector('.meta').textContent);
    window.__sent.length = 0;
    cards()[0].querySelector('.title').click();
    cards()[0].querySelector('.meta').click();
    assert(window.__sent.filter((m) => m.type === 'openUrl' && m.url === input.groups[0].tickets[0].url).length === 2, 'the title and the card open the ticket: ' + JSON.stringify(window.__sent));
    window.__sent.length = 0;
    cards()[0].querySelector('[data-add-shown]').focus();
    cards()[0].querySelector('[data-add-shown]').click();
    const added = window.__sent.find((m) => m.type === 'ticketAddShown');
    assert(added && added.tracker === 'Linear' && added.ticket.id === 'ENG-1' && added.ticket.title === 'Shown ENG-1', 'Add to List sends the ticket: ' + JSON.stringify(window.__sent));
    assert(!window.__sent.some((m) => m.type === 'openUrl'), 'Add to List does not open the ticket');
    const pressed = cards()[0].querySelector('[data-add-shown]');
    assert(pressed.disabled && pressed.textContent === 'Added', 'Add to List stays pressed until the snapshot comes');
    receive({ type: 'tickets', tracked: [t('ENG-1', { key: 'linear:ENG-1', tracker: 'linear', url: input.groups[0].tickets[0].url })], seen: [] });
    assert(!cards()[0].querySelector('[data-add-shown]'), 'a tracked ticket has no Add to List');
    assert(cards()[0].classList.contains('tracked') && cards()[0].querySelector('.meta .st').textContent === 'Queued', 'it shows its Tether status');
    assert(document.activeElement === cards()[0].querySelector('a.title'), 'focus moves from the gone Add to List to the same card\'s title');
    receive({ type: 'tickets', enabled: false });
    assert(getComputedStyle(cards()[1].querySelector('[data-add-shown]')).display === 'none', 'Add to List hides while tickets are off');
    receive({ type: 'tickets', tracked: [], seen: [] });
  });

  test('a shown #N matches a tracked issue by url only, and without a url has no Add to List', () => {
    receive({ type: 'tickets', tracked: [t('#4', { key: 'github:a/b#4', tracker: 'github', url: 'https://github.com/a/b/issues/4' })], seen: [] });
    const input = { tracker: 'GitHub', tickets: [{ id: '#4', title: 'Other repo', url: 'https://github.com/c/d/issues/4' }, { id: '#4', title: 'Same repo', url: 'https://github.com/a/b/issues/4' }, { id: '#5', title: 'No url' }] };
    receive({ type: 'item', item: { id: 'st-gh', kind: 'tool', name: 'mcp__tether__show_tickets', input, status: 'done' } });
    const cards = [...document.querySelectorAll('#log-content > *')].pop().querySelectorAll('.icard');
    assert(!cards[0].classList.contains('tracked') && cards[1].classList.contains('tracked'), 'only the same repo\'s issue is tracked');
    assert(!cards[2].querySelector('[data-add-shown]'), 'an issue number without a url can\'t be added');
    receive({ type: 'tickets', tracked: [], seen: [] });
  });

  test('a ticket shows its subagents and what the other chats on it are doing', () => {
    const agents = [{ name: 'Build the form', kind: 'Explore', state: 'running', lastTool: 'Edit' }, { name: 'Review it', state: 'done', chat: 'Review fixes' }];
    const alsoIn = [{ chat: 'Review fixes', folder: 'tether', current: true, activity: 'needs_you' }];
    receive({ type: 'tickets', cards: true, tracked: [t('CU-7', { status: 'working', statusLabel: 'Working', agents, alsoIn })], seen: [] });
    assert(chips()[0].querySelector('.meta').textContent.includes('1 agent running'), 'the strip card counts the running agents: ' + chips()[0].querySelector('.meta').textContent);
    chips()[0].click();
    const rows = [...popover().querySelectorAll('.worker')].map((r) => r.textContent);
    assert(rows[0] === 'Build the formRunning · Explore · Edit', 'a running agent shows its state, type and tool: ' + rows[0]);
    assert(rows[1] === 'Review itDone · in Review fixes', 'another chat\'s agent names its chat: ' + rows[1]);
    assert(rows[2] === 'Review fixesNeeds you · tether · current ticket', 'another chat shows what it is doing: ' + rows[2]);
    window.__sent.length = 0;
    popover().querySelector('.worker .meta button[data-chat]').click();
    assert(window.__sent.some((m) => m.type === 'switchChat' && m.name === 'Review fixes'), 'the chat name switches to it');
    receive({ type: 'tickets', cards: false, tracked: [], seen: [] });
  });

  test('a show_tickets call that failed or lists nothing is a plain tool row', () => {
    receive({ type: 'item', item: { id: 'st-bad', kind: 'tool', name: 'mcp__tether__show_tickets', input: { tracker: 'Linear', tickets: [{ id: 'X' }] }, status: 'done' } });
    const el = [...document.querySelectorAll('#log-content > *')].pop();
    assert(el.classList.contains('tool') && !el.querySelector('.icard'), 'drawn as a tool row');
  });

  return results;
};
