/**
 * A layer behind a textarea that lays its text out exactly as the box does, so the page can mark parts of the text
 * (a wavy underline under a misspelled word) and show a grey completion hint after the caret, which a textarea
 * can't do itself. The layer's own text is invisible; only the marks and the hint show through the box.
 *
 * Marks are CSS custom highlights named `typo` on the layer's text; nothing is exposed to assistive technology, which
 * reads the textarea.
 */
window.InputOverlay = (function () {
  'use strict';

  /** The box's styles that decide where its text falls, copied onto the layer. */
  const LAYOUT_STYLES = ['fontFamily', 'fontSize', 'fontWeight', 'fontStyle', 'letterSpacing', 'wordSpacing', 'lineHeight',
    'tabSize', 'textIndent', 'textTransform', 'paddingTop', 'paddingRight', 'paddingBottom', 'paddingLeft',
    'borderTopWidth', 'borderRightWidth', 'borderBottomWidth', 'borderLeftWidth', 'direction'];

  /**
   * Puts a layer behind [box], inside its positioned parent, and returns
   * `{ setTypos(ranges), setHint(text), hint, rectsOf(start, end), sync(), relayout() }`:
   * - `setTypos` takes `[{ start, end }]` offsets into the box's value to underline;
   * - `setHint` shows [text] in grey at the caret ('' hides it), and `hint` is what is shown; the hint takes no room,
   *   so the text after it stays where the box has it;
   * - `rectsOf` gives the client rectangles of the text between two offsets, to find what a pointer is over;
   * - `sync` follows a change to the box's text or scroll, which is cheap when nothing changed;
   * - `relayout` copies the box's font, padding and size again, after the theme changed. The layer follows changes
   *   to the box's size by itself.
   */
  function install(box) {
    const layer = document.createElement('div');
    layer.className = 'input-overlay';
    layer.setAttribute('aria-hidden', 'true');
    box.parentNode.insertBefore(layer, box);

    const before = document.createTextNode('');
    const hintNode = document.createElement('span');
    hintNode.className = 'input-hint-text';
    const after = document.createTextNode('');
    layer.append(before, hintNode, after);

    let typos = [];
    let hint = '';
    let hintAt = 0;
    /** The typos last painted, as a string, so painting the same ones on the same text again is skipped. */
    let painted = '';

    /** The text node and offset in it that hold offset [at] of the box's value. */
    function point(at) {
      return at <= before.length ? [before, at] : [after, Math.min(at - before.length, after.length)];
    }

    function rangeOf(start, end) {
      const range = new Range();
      range.setStart(...point(start));
      range.setEnd(...point(end));
      return range;
    }

    function paintTypos(textChanged = false) {
      if (!window.CSS || !CSS.highlights) return;
      const key = JSON.stringify(typos);
      if (!textChanged && key === painted) return;
      painted = key;
      const length = box.value.length;
      const ranges = typos.filter((t) => t.end <= length).map((t) => rangeOf(t.start, t.end));
      if (ranges.length) CSS.highlights.set('typo', new Highlight(...ranges));
      else CSS.highlights.delete('typo');
    }

    function copyLayout() {
      const style = getComputedStyle(box);
      for (const name of LAYOUT_STYLES) layer.style[name] = style[name];
      layer.style.borderColor = 'transparent';
      layer.style.borderStyle = 'solid';
      layer.style.left = box.offsetLeft + 'px';
      layer.style.top = box.offsetTop + 'px';
      const borders = (a, b) => parseFloat(style[a]) + parseFloat(style[b]);
      layer.style.width = box.clientWidth + borders('borderLeftWidth', 'borderRightWidth') + 'px';
      layer.style.height = box.clientHeight + borders('borderTopWidth', 'borderBottomWidth') + 'px';
    }

    function sync() {
      const value = box.value;
      const split = hint ? hintAt : value.length;
      const changed = before.data !== value.slice(0, split) || after.data !== value.slice(split);
      if (changed) {
        before.data = value.slice(0, split);
        after.data = value.slice(split);
      }
      if (hintNode.textContent !== hint) hintNode.textContent = hint;
      layer.scrollTop = box.scrollTop;
      if (changed) paintTypos(true);
    }

    function relayout() {
      copyLayout();
      sync();
    }

    function setTypos(ranges) {
      typos = ranges;
      paintTypos();
    }

    function setHint(text) {
      if (text === hint && (!text || hintAt === box.selectionStart)) return;
      hint = text;
      hintAt = box.selectionStart;
      sync();
    }

    const rectsOf = (start, end) => [...rangeOf(start, end).getClientRects()];

    box.addEventListener('scroll', () => { layer.scrollTop = box.scrollTop; });
    new ResizeObserver(relayout).observe(box);
    relayout();
    return { setTypos, setHint, get hint() { return hint; }, rectsOf, sync, relayout };
  }

  /** Whether [c] can be part of a word, so text typed against a word changes it. */
  const isWordChar = (c) => c !== undefined && /[\p{L}\p{N}'_]/u.test(c);

  /**
   * Where the ranges in [ranges] are in [now], the box's text after it was [was]: ranges before the edit stay, ranges
   * after it move with the text, and ranges the edit touched, or changed by typing against them, are dropped.
   */
  function shift(ranges, was, now) {
    let start = 0;
    while (start < was.length && start < now.length && was[start] === now[start]) start++;
    let tail = 0;
    while (tail < was.length - start && tail < now.length - start
      && was[was.length - 1 - tail] === now[now.length - 1 - tail]) tail++;
    const editEnd = was.length - tail;
    const by = now.length - was.length;
    return ranges.flatMap((r) => {
      if (r.end < start || (r.end === start && !isWordChar(now[start]))) return [r];
      const moved = { start: r.start + by, end: r.end + by };
      if (r.start > editEnd || (r.start === editEnd && !isWordChar(now[moved.start - 1]))) return [moved];
      return [];
    });
  }

  return { install, shift };
})();
