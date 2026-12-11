window.runComposerAssistTests = async function () {
  const results = [];
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  const same = (actual, expected, message) =>
    assert(JSON.stringify(actual) === JSON.stringify(expected), `${message}: got ${JSON.stringify(actual)}`);
  const test = async (name, run) => {
    try { await run(); results.push({ name, passed: true }); }
    catch (error) { results.push({ name, passed: false, error: error.message }); }
  };
  const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

  /** A box in a positioned parent, the way the chat lays its box out, with a layer behind it. */
  function box(value = '') {
    const parent = document.createElement('div');
    parent.style.cssText = 'position: relative; width: 400px;';
    const area = document.createElement('textarea');
    area.style.cssText = 'position: relative; width: 100%; font: 13px monospace; padding: 8px; border: 0; background: transparent;';
    parent.appendChild(area);
    document.body.appendChild(parent);
    area.value = value;
    area.focus();
    area.setSelectionRange(value.length, value.length);
    return { area, overlay: window.InputOverlay.install(area) };
  }
  const type = (area, text) => document.execCommand('insertText', false, text);
  const press = (area, key, modifiers = {}) => {
    const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, ...modifiers });
    area.dispatchEvent(event);
    return event.defaultPrevented;
  };
  const ui = {
    h: (tag, attrs, ...children) => {
      const el = document.createElement(tag);
      for (const [k, v] of Object.entries(attrs || {})) if (v !== false) el.setAttribute(k, v === true ? '' : v);
      el.append(...children);
      return el;
    },
    focusItem: (item) => item.focus(),
  };
  const typoText = () => CSS.highlights.has('typo')
    ? [...CSS.highlights.get('typo')].map((range) => range.toString()) : [];

  await test('shift keeps ranges before an edit, moves ranges after it, drops ranges it touched', () => {
    const ranges = [{ start: 0, end: 3 }, { start: 8, end: 11 }, { start: 12, end: 15 }];
    same(window.InputOverlay.shift(ranges, 'abc def ghi jkl', 'abc XXdef ghi jkl').map((r) => r.start), [0, 10, 14], 'insert before a range');
    same(window.InputOverlay.shift(ranges, 'abc def ghi jkl', 'abc def gXi jkl'), [{ start: 0, end: 3 }, { start: 12, end: 15 }], 'edit inside a range');
  });

  await test('typing a letter against an underlined word drops its underline, a space keeps it', () => {
    const ranges = [{ start: 0, end: 5 }];
    same(window.InputOverlay.shift(ranges, 'wrold', 'wrolds'), [], 'letter');
    same(window.InputOverlay.shift(ranges, 'wrold', 'wrold '), ranges, 'space');
  });

  await test('the layer lays the text out where the box does', () => {
    const { area, overlay } = box('hello wrold');
    overlay.setTypos([{ start: 6, end: 11 }]);
    const [rect] = overlay.rectsOf(6, 11);
    const areaRect = area.getBoundingClientRect();
    assert(rect.left > areaRect.left + 8 && rect.right < areaRect.right, 'the word sits inside the box');
    same(typoText(), ['wrold'], 'the typo is highlighted');
  });

  await test('spelling underlines what the IDE flags, but not the word being typed', async () => {
    const { area, overlay } = box();
    const menu = document.createElement('div');
    document.body.appendChild(menu);
    const host = {
      check: (text, done) => done([...text.matchAll(/wrold|teh/g)].map((m) => ({ start: m.index, end: m.index + m[0].length }))),
      suggest: (word, done) => done(['world', 'would']),
      accept: (word) => { host.accepted = word; },
    };
    window.Spelling.install(area, overlay, menu, host, ui);
    type(area, 'hello wrold');
    await wait(450);
    same(typoText(), [], 'the word at the caret is still being typed');
    type(area, ' again');
    await wait(450);
    same(typoText(), ['wrold'], 'underlined once the caret moved on');

    area.setSelectionRange(8, 8);
    assert(press(area, 'Enter', { altKey: true }), 'Alt+Enter opens the menu on the word at the caret');
    await wait(0);
    assert(menu.matches(':popover-open'), 'the menu is open');
    same([...menu.querySelectorAll('[role=menuitem]')].map((b) => b.textContent),
      ['world', 'would', "Save 'wrold' to dictionary"], 'suggestions, then save');
    assert(document.activeElement === menu.querySelector('[role=menuitem]'), 'the first item has focus');
    menu.querySelector('[role=menuitem]').click();
    same(area.value, 'hello world again', 'the suggestion replaces the word');
    assert(!menu.matches(':popover-open'), 'the menu closed');
    assert(document.activeElement === area, 'focus is back in the box');
    document.execCommand('undo');
    same(area.value, 'hello wrold again', 'one undo brings the typo back');
  });

  await test('saving a word to the dictionary tells the IDE and drops its underline', async () => {
    const { area, overlay } = box();
    const menu = document.createElement('div');
    document.body.appendChild(menu);
    const host = {
      check: (text, done) => done(text.includes('tetherish') && !host.accepted ? [{ start: 0, end: 9 }] : []),
      suggest: (word, done) => done([]),
      accept: (word) => { host.accepted = word; },
    };
    window.Spelling.install(area, overlay, menu, host, ui);
    type(area, 'tetherish ok');
    await wait(450);
    area.setSelectionRange(3, 3);
    press(area, 'Enter', { altKey: true });
    await wait(0);
    const items = [...menu.querySelectorAll('[role=menuitem]')];
    assert(items[0].disabled && items[0].textContent === 'No suggestions', 'no suggestions is shown, disabled');
    items[1].click();
    same(host.accepted, 'tetherish', 'the IDE was asked to save the word');
    same(typoText(), [], 'the underline is gone');
  });

  await test('a word typed at the end of a line gets a grey hint that Tab takes', async () => {
    const { area, overlay } = box();
    const log = document.createElement('div');
    log.textContent = 'The CompletionList and the CompletionList again, and Completed once.';
    document.body.appendChild(log);
    let blocked = false;
    window.WordHints.install(area, overlay, window.WordHints.wordIndex(log), (p, done) => done([]), () => blocked);
    type(area, 'see Comp');
    same(overlay.hint, 'letionList', 'the most used word wins');
    type(area, 'letionL');
    same(overlay.hint, 'ist', 'typing on narrows the hint');
    assert(press(area, 'Tab'), 'Tab takes the hint');
    same(area.value, 'see CompletionList', 'the word is completed');
    same(overlay.hint, '', 'the hint is gone');

    type(area, ' Comp');
    assert(press(area, 'Escape'), 'Escape hides the hint');
    same(overlay.hint, '', 'hidden');
    type(area, 'l');
    same(overlay.hint, '', 'it stays hidden while the same word is typed');
    type(area, ' ');
    blocked = true;
    type(area, 'Comp');
    same(overlay.hint, '', 'no hint while something else has the keys');
  });

  await test('the menu does not open on the word still being typed', async () => {
    const { area, overlay } = box();
    const menu = document.createElement('div');
    document.body.appendChild(menu);
    window.Spelling.install(area, overlay, menu, {
      check: (text, done) => done([{ start: 0, end: 5 }]), suggest: (w, done) => done(['world']), accept: () => {},
    }, ui);
    type(area, 'wrold');
    await wait(450);
    assert(!press(area, 'Enter', { altKey: true }), 'Alt+Enter is left alone');
    assert(!menu.matches(':popover-open'), 'no menu');
  });

  await test('a long hint takes no room, so the lines below stay put', () => {
    const { area, overlay } = box('first\nsecond');
    const [before] = overlay.rectsOf(6, 12);
    area.setSelectionRange(5, 5);
    overlay.setHint(' and a hint long enough to run well past the end of the line it sits on');
    const [after] = overlay.rectsOf(6, 12);
    same(after.top, before.top, 'the second line did not move');
  });

  await test('no hint before other text on the line, after @ or / or for short words', () => {
    const { area, overlay } = box();
    const log = document.createElement('div');
    log.textContent = 'CompletionList';
    document.body.appendChild(log);
    window.WordHints.install(area, overlay, window.WordHints.wordIndex(log), (p, done) => done([]), () => false);
    type(area, '@Comp');
    same(overlay.hint, '', 'after @');
    area.value = '';
    type(area, 'Co');
    same(overlay.hint, '', 'too short');
    area.value = 'Comp rest';
    area.setSelectionRange(4, 4);
    area.dispatchEvent(new Event('click'));
    same(overlay.hint, '', 'text follows on the line');
  });

  await test('project names fill in when the conversation has no word', async () => {
    const { area, overlay } = box();
    const asked = [];
    window.WordHints.install(area, overlay, window.WordHints.wordIndex(document.createElement('div')),
      (prefix, done) => { asked.push(prefix); setTimeout(() => done(['ComposerAssist']), 10); }, () => false);
    type(area, 'Compos');
    await wait(200);
    same(asked, ['Compos'], 'the IDE was asked once typing paused');
    same(overlay.hint, 'erAssist', 'its name is the hint');
  });

  await test('the words list opens only on request', () => {
    const { area } = box();
    const list = document.createElement('div');
    list.id = 'words-list';
    const status = document.createElement('span');
    area.parentNode.append(list, status);
    const log = document.createElement('div');
    log.textContent = 'apple applet application';
    const source = window.WordHints.completionSource(window.WordHints.wordIndex(log), (p, done) => done([]));
    const completion = window.Completion.install(area, list, status, [source]);
    type(area, 'ap');
    assert(!completion.isOpen(), 'closed while typing');
    completion.open();
    assert(completion.isOpen(), 'open on request');
    same([...list.querySelectorAll('.completion-label')].map((l) => l.textContent), ['apple', 'applet', 'application'], 'the words');
    press(area, 'Enter');
    same(area.value, 'apple', 'Enter takes the first');
    assert(!completion.isOpen(), 'closed again');
  });

  return results;
};
