/**
 * Spell checking for the message box, by the IDE's spell checker: misspelled words get the editor's wavy typo
 * underline, and right-clicking one, or pressing Alt+Enter (the IDE's quick-fix key), Shift+F10 or the Menu key with
 * the caret in it, opens a menu of corrections and "Save to dictionary".
 *
 * The text is checked once typing pauses. Underlines already shown follow the text as it changes, a word being
 * typed is not underlined until the caret leaves it, and an answer for text that has since changed is dropped.
 */
window.Spelling = (function () {
  'use strict';

  /** How long typing must pause before the text is checked, in milliseconds. */
  const CHECK_DELAY_MS = 400;
  /** Gap between the menu and the word it is for, and least room kept to the page's edges, in pixels. */
  const MENU_GAP = 4;
  const MENU_MARGIN = 8;

  /**
   * Checks [box]'s spelling, drawing the underlines on [overlay] (see InputOverlay) and the menu in [menu], an empty
   * element. [host] asks the IDE: `check(text, done)` calls `done([{ start, end }])`, `suggest(word, done)` calls
   * `done([word])`, and `accept(word)` adds the word to the project's dictionary. [ui] lends the page's helpers:
   * `h(tag, attrs, ...children)` builds an element and `focusItem(item)` focuses a menu item. Returns
   * `{ textChanged }`, to call when the page sets the box's text itself, which fires no input event.
   */
  function install(box, overlay, menu, host, ui) {
    let typos = [];
    let checked = box.value;
    let timer = 0;

    box.spellcheck = false;
    menu.setAttribute('popover', 'auto');
    menu.setAttribute('role', 'menu');
    menu.classList.add('spelling-menu');

    /** The word the caret is at the end of, while typing it, is left alone. */
    const isBeingTyped = (t) =>
      document.activeElement === box && box.selectionStart === box.selectionEnd && box.selectionStart === t.end;

    const underlined = () => typos.filter((t) => !isBeingTyped(t));

    const paint = () => overlay.setTypos(underlined());

    function recheck() {
      clearTimeout(timer);
      timer = setTimeout(() => {
        const text = box.value;
        if (!text.trim()) return showTypos(text, []);
        host.check(text, (found) => showTypos(text, found));
      }, CHECK_DELAY_MS);
    }

    function showTypos(text, found) {
      if (text !== box.value) return;
      checked = text;
      typos = found;
      paint();
    }

    function onInput() {
      typos = window.InputOverlay.shift(typos, checked, box.value);
      checked = box.value;
      closeMenu();
      paint();
      recheck();
    }

    const typoAt = (offset) => underlined().find((t) => t.start <= offset && offset <= t.end) || null;

    function typoUnder(x, y) {
      return underlined().find((t) => overlay.rectsOf(t.start, t.end)
        .some((r) => x >= r.left && x <= r.right && y >= r.top && y <= r.bottom)) || null;
    }

    function item(label, run, disabled = false) {
      const button = ui.h('button', { type: 'button', role: 'menuitem', tabindex: '-1', disabled }, label);
      button.addEventListener('click', () => { closeMenu(); run(); });
      return button;
    }

    /** Puts [typo]'s replacement [word] in the box as one undoable edit, if the typo is still there. */
    function replace(typo, word) {
      box.focus();
      if (box.value.slice(typo.start, typo.end) !== typo.word) return;
      box.setSelectionRange(typo.start, typo.end);
      document.execCommand('insertText', false, word);
    }

    function save(typo) {
      host.accept(typo.word);
      typos = typos.filter((t) => box.value.slice(t.start, t.end) !== typo.word);
      paint();
      box.focus();
      recheck();
    }

    /** Opens the menu for [found] beside [anchor], a client rectangle, once the IDE has suggested corrections. */
    function openMenu(found, anchor) {
      const typo = { ...found, word: box.value.slice(found.start, found.end) };
      host.suggest(typo.word, (words) => {
        if (box.value.slice(typo.start, typo.end) !== typo.word) return;
        menu.textContent = '';
        menu.setAttribute('aria-label', 'Spelling of ' + typo.word);
        if (words.length) words.forEach((w) => menu.appendChild(item(w, () => replace(typo, w))));
        else menu.appendChild(item('No suggestions', () => {}, true));
        menu.appendChild(ui.h('hr'));
        menu.appendChild(item("Save '" + typo.word + "' to dictionary", () => save(typo)));
        menu.showPopover();
        place(anchor);
        ui.focusItem(menu.querySelector('button:not(:disabled)'));
      });
    }

    /** Puts the open menu below [anchor], or above it when there is more room there, and inside the page. */
    function place(anchor) {
      const size = menu.getBoundingClientRect();
      const below = anchor.top < innerHeight - anchor.bottom;
      const top = below ? anchor.bottom + MENU_GAP : anchor.top - size.height - MENU_GAP;
      menu.style.top = Math.max(MENU_MARGIN, Math.min(top, innerHeight - size.height - MENU_MARGIN)) + 'px';
      menu.style.left = Math.max(MENU_MARGIN, Math.min(anchor.left, innerWidth - size.width - MENU_MARGIN)) + 'px';
    }

    function closeMenu() {
      if (menu.matches(':popover-open')) menu.hidePopover();
    }

    function openAtCaret() {
      const typo = typoAt(box.selectionStart);
      if (!typo) return false;
      const rect = overlay.rectsOf(typo.start, typo.end)[0];
      if (!rect) return false;
      openMenu(typo, rect);
      return true;
    }

    const opensMenu = (e) => (e.altKey && e.key === 'Enter' && !e.ctrlKey && !e.metaKey && !e.shiftKey)
      || (e.shiftKey && e.key === 'F10') || e.key === 'ContextMenu';

    box.addEventListener('keydown', (e) => {
      if (window.TextKeys.isComposing(e) || !opensMenu(e)) return;
      if (openAtCaret()) { e.preventDefault(); e.stopImmediatePropagation(); }
    }, true);
    box.addEventListener('contextmenu', (e) => {
      const typo = typoUnder(e.clientX, e.clientY);
      if (!typo) return;
      e.preventDefault();
      openMenu(typo, new DOMRect(e.clientX, e.clientY, 0, 0));
    });
    box.addEventListener('input', onInput);
    for (const type of ['keyup', 'click', 'focus', 'blur']) box.addEventListener(type, paint);

    menu.addEventListener('keydown', (e) => {
      const items = [...menu.querySelectorAll('button:not(:disabled)')];
      const at = items.indexOf(document.activeElement);
      const to = { ArrowDown: at + 1, ArrowUp: at - 1, Home: 0, End: items.length - 1 }[e.key];
      if (to === undefined) return;
      e.preventDefault();
      ui.focusItem(items[(to + items.length) % items.length]);
    });
    menu.addEventListener('toggle', (e) => {
      if (e.newState !== 'closed') return;
      if (menu.contains(document.activeElement) || document.activeElement === document.body) box.focus();
    });

    recheck();
    return { textChanged: onInput };
  }

  return { install };
})();
