/**
 * Word completion for the message box. While a word is typed at the end of a line, the most likely ending shows in
 * grey after the caret: Tab takes it, Escape hides it until the word changes, and typing on narrows it. Words come
 * from the conversation, most used first, then from the project's class and symbol names as the IDE finds them.
 *
 * [completionSource] offers the same words as a list for the Completion module, opened on demand (Control+Space).
 * Install the hints after the Completion list, so they see whether the list is open after it has followed a change.
 */
window.WordHints = (function () {
  'use strict';

  /** Shortest typed word that gets a hint. */
  const MIN_PREFIX = 3;
  /** How long typing must pause before the IDE is asked for project names, in milliseconds. */
  const PROJECT_DELAY_MS = 150;
  /** How long the conversation must be still before its words are counted again, in milliseconds. */
  const RECOUNT_DELAY_MS = 1000;

  /** The word at the end of some text. */
  const WORD_AT_END = /([\p{L}_][\p{L}\p{N}_]*)$/u;
  /** A word being typed at the end of [before], preceded by the start, a space or punctuation, not `@`, `/` or code. */
  const TYPED_WORD = new RegExp('(?:^|[\\s(["\'{,;:!?])' + WORD_AT_END.source, 'u');
  const WORDS = /[\p{L}_][\p{L}\p{N}_'-]*[\p{L}\p{N}_]/gu;

  /**
   * The words in [root]'s text, counted: `startingWith(prefix, ignoreCase)` gives the words longer than [prefix] that
   * start with it, most used first, then shortest. They are counted when first needed and again once the conversation
   * has been still for a moment, so a streaming reply is not recounted on every key.
   */
  function wordIndex(root) {
    let ranked = null;
    let timer = 0;
    new MutationObserver(() => {
      clearTimeout(timer);
      timer = setTimeout(() => { ranked = null; }, RECOUNT_DELAY_MS);
    }).observe(root, { childList: true, subtree: true, characterData: true });

    function rank() {
      const counts = new Map();
      for (const word of (root.textContent || '').match(WORDS) || []) counts.set(word, (counts.get(word) || 0) + 1);
      ranked = [...counts]
        .sort((a, b) => b[1] - a[1] || a[0].length - b[0].length)
        .map(([word]) => ({ word, lower: word.toLowerCase() }));
      return ranked;
    }

    function startingWith(prefix, ignoreCase = false) {
      const p = ignoreCase ? prefix.toLowerCase() : prefix;
      const key = ignoreCase ? 'lower' : 'word';
      return (ranked || rank())
        .filter((entry) => entry.word.length > prefix.length && entry[key].startsWith(p))
        .map((entry) => entry.word);
    }

    return { startingWith };
  }

  /**
   * The words of [words] (a wordIndex) and [projectWords] as a list for the Completion module, kept quiet until the
   * list is asked for: conversation words first, then project names, case ignored.
   */
  function completionSource(words, projectWords) {
    return {
      label: 'Words',
      empty: 'No matching words',
      manual: true,
      match: (before) => {
        const found = WORD_AT_END.exec(before);
        return found ? { start: before.length - found[1].length, query: found[1] } : null;
      },
      items: (query, give) => {
        const local = words.startingWith(query, true);
        if (query.length < MIN_PREFIX) return give(local);
        projectWords(query, (found) => give([...new Set([...local, ...found])]));
      },
      row: (word) => ({ label: word }),
      text: (word) => word,
    };
  }

  /**
   * Shows hints for [box] on [overlay] (see InputOverlay). [words] is a wordIndex, [projectWords(prefix, done)] asks
   * the IDE for project names starting with prefix, and [blocked()] says when the box's keys belong to something else,
   * such as an open completion list. Returns `{ update }`, to call when the page changes the box's text itself or
   * opens the list.
   */
  function install(box, overlay, words, projectWords, blocked) {
    let shown = null;
    let dismissed = null;
    let timer = 0;
    let asked = 0;

    /** The word being typed at the caret, when the caret ends its line: `{ start, prefix }`, or null. */
    function typed() {
      const caret = box.selectionStart;
      if (caret !== box.selectionEnd) return null;
      const next = box.value[caret];
      if (next !== undefined && next !== '\n') return null;
      const found = TYPED_WORD.exec(box.value.slice(0, caret));
      if (!found || found[1].length < MIN_PREFIX) return null;
      return { start: caret - found[1].length, prefix: found[1] };
    }

    function show(word, at) {
      shown = word ? { word, ...at } : null;
      overlay.setHint(word ? word.slice(at.prefix.length) : '');
    }

    const sameWord = (a, b) => a && b && a.start === b.start && a.prefix === b.prefix;

    function update() {
      clearTimeout(timer);
      asked++;
      const at = blocked() ? null : typed();
      if (!at || (dismissed && dismissed.start === at.start)) {
        if (!at) dismissed = null;
        return show(null);
      }
      const local = words.startingWith(at.prefix)[0];
      if (local) return show(local, at);
      if (shown && shown.word.startsWith(at.prefix) && shown.word.length > at.prefix.length) return show(shown.word, at);
      show(null);
      const request = asked;
      timer = setTimeout(() => projectWords(at.prefix, (found) => {
        if (request === asked && sameWord(typed(), at) && found[0]) show(found[0], at);
      }), PROJECT_DELAY_MS);
    }

    function accept() {
      const rest = shown.word.slice(shown.prefix.length);
      show(null);
      document.execCommand('insertText', false, rest);
    }

    box.addEventListener('keydown', (e) => {
      if (!shown || window.TextKeys.isComposing(e) || e.altKey || e.ctrlKey || e.metaKey || e.shiftKey || blocked()) return;
      if (e.key === 'Tab') accept();
      else if (e.key === 'Escape') { dismissed = { start: shown.start }; show(null); }
      else return;
      e.preventDefault();
      e.stopImmediatePropagation();
    }, true);
    box.addEventListener('input', update);
    box.addEventListener('click', update);
    box.addEventListener('keyup', (e) => {
      if (['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'Home', 'End'].includes(e.key)) update();
    });
    box.addEventListener('blur', () => show(null));

    return { update };
  }

  return { install, wordIndex, completionSource };
})();
