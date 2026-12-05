/**
 * The composer's Skills popover: the skills Claude can use in this chat's checkout, in sections for the project's,
 * the user's own and the plugins', with a filter. The list is asked of the IDE each time the popover opens, so a
 * skill made or deleted since shows at once.
 *
 * A row's name puts `/name ` at the start of the message box; its document button opens the skill's `SKILL.md` in
 * the editor; its ⋯ button opens a menu to reveal the folder, copy its path, copy it to the other scope, or delete it.
 * The IDE does the work, asks before deleting, and is only ever told a skill by the id it gave.
 *
 * Keys: typing filters; Down moves from the filter into the rows and Up and Down between them, Up from the first row
 * going back to the filter; Enter uses the first row from the filter, or the focused one; Cmd or Ctrl and Enter opens
 * it instead; Escape closes the row's menu, then the popover, giving focus back to the button.
 */
window.Skills = (function () {
  'use strict';

  /** The popover's sections, in order, by the scope the IDE reports. */
  const SECTIONS = [
    { scope: 'project', label: 'This project', where: '.claude/skills' },
    { scope: 'personal', label: 'Personal', where: '~/.claude/skills' },
    { scope: 'plugin', label: 'Plugins', where: 'read-only' },
  ];

  /**
   * Wires [button] to open [popover]. `ui` gives the page's helpers: `h(tag, attrs, ...children)` makes a trusted
   * element, `send(msg)` posts to the IDE, `request(msg, onReply)` posts a request and calls back with its answer,
   * `use(name)` puts `/name ` in the message box and focuses it, `focusItem(el)` focuses an entry and scrolls it into
   * view, and `mac` says which key opens a skill. Returns
   * `{ close, isOpen }`.
   */
  function install(button, popover, ui) {
    const { h, send, request, use, focusItem, mac } = ui;
    const filter = popover.querySelector('.skills-filter');
    const list = popover.querySelector('.skills-list');
    const newButton = popover.querySelector('.skills-new');
    let skills = null;
    let revealLabel = 'Reveal in Finder';
    let menuFor = null;

    popover.querySelector('.skills-keys').textContent = '↩ Use · ' + (mac ? '⌘' : 'Ctrl+') + '↩ Open';

    function isOpen() { return !popover.hidden; }

    function open() {
      if (button.disabled || button.hidden) return;
      popover.hidden = false;
      button.setAttribute('aria-expanded', 'true');
      filter.value = '';
      skills = null;
      menuFor = null;
      place();
      render();
      filter.focus({ preventScroll: true });
      request({ type: 'listSkills' }, (reply) => {
        if (!isOpen() || !reply) return;
        skills = Array.isArray(reply.items) ? reply.items.filter(valid) : [];
        if (typeof reply.revealLabel === 'string') revealLabel = reply.revealLabel;
        const typing = document.activeElement === filter;
        render();
        place();
        if (typing) filter.focus({ preventScroll: true });
      });
    }

    function close(refocus) {
      if (!isOpen()) return;
      popover.hidden = true;
      menuFor = null;
      button.setAttribute('aria-expanded', 'false');
      if (refocus) button.focus({ preventScroll: true });
    }

    const valid = (s) => s && typeof s.id === 'string' && typeof s.name === 'string' && SECTIONS.some((x) => x.scope === s.scope);

    /** Above the button, as wide as the webview allows up to a comfortable reading width, never off its edges. */
    function place() {
      const anchor = button.getBoundingClientRect();
      const width = Math.min(380, innerWidth - 16);
      popover.style.width = width + 'px';
      popover.style.maxHeight = Math.max(160, Math.min(460, anchor.top - 12)) + 'px';
      popover.style.left = Math.max(8, Math.min(anchor.left, innerWidth - width - 8)) + 'px';
      popover.style.bottom = (innerHeight - anchor.top + 4) + 'px';
    }

    function matches(s, query) {
      return !query || s.name.toLowerCase().includes(query) || String(s.description || '').toLowerCase().includes(query);
    }

    function render() {
      if (skills === null) {
        list.replaceChildren(h('p', { class: 'skills-note', role: 'status' }, 'Loading skills…'));
        return;
      }
      const query = filter.value.trim().toLowerCase();
      const parts = [];
      for (const section of SECTIONS) {
        const all = skills.filter((s) => s.scope === section.scope);
        const shown = all.filter((s) => matches(s, query));
        if (shown.length) parts.push(sectionOf(section, shown));
        else if (!query && !all.length && section.scope === 'project') parts.push(emptyProject(section));
      }
      if (!parts.length) parts.push(h('p', { class: 'skills-note', role: 'status' }, query ? 'No skills match “' + filter.value.trim() + '”.' : 'No skills yet.'));
      list.replaceChildren(...parts);
    }

    function heading(section, count) {
      return h('h3', { class: 'skills-heading' }, section.label, h('span', { class: 'skills-where' }, section.where),
        count === null ? null : h('span', { class: 'skills-count' }, String(count)));
    }

    function sectionOf(section, shown) {
      return h('section', { class: 'skills-section', 'aria-label': section.label }, heading(section, shown.length),
        h('ul', { class: 'skills-rows' }, ...shown.map(row)));
    }

    function emptyProject(section) {
      return h('section', { class: 'skills-section', 'aria-label': section.label }, heading(section, null),
        h('p', { class: 'skills-note' }, 'No skills in this project yet. ',
          h('button', { class: 'link', type: 'button', 'data-action': 'new' }, 'Create one…')));
    }

    function row(s) {
      const name = h('span', { class: 'skills-name' }, '/' + s.name);
      const label = h('span', { class: 'skills-label' }, name,
        s.shadowed ? h('span', { class: 'skills-badge', title: 'A personal skill with the same name is used instead of this one.' }, 'Shadowed') : null);
      const item = h('li', { class: 'skills-row', 'data-id': s.id },
        h('button', { class: 'skills-use', type: 'button', 'data-action': 'use', title: s.description || s.name },
          label, s.description ? h('span', { class: 'skills-desc' }, s.description) : null),
        h('button', { class: 'skills-icon', type: 'button', 'data-action': 'open', 'aria-label': 'Open SKILL.md for ' + s.name, title: 'Open SKILL.md' },
          h('span', { class: 'glyph glyph-doc', 'aria-hidden': 'true' })),
        h('button', { class: 'skills-icon', type: 'button', 'data-action': 'menu', 'aria-label': 'More for ' + s.name, title: 'More',
          'aria-haspopup': 'menu', 'aria-expanded': String(menuFor === s.id) },
        h('span', { class: 'glyph glyph-more', 'aria-hidden': 'true' })));
      if (menuFor === s.id) item.append(rowMenu(s));
      return item;
    }

    function rowMenu(s) {
      const entry = (action, text, cls) => h('button', { type: 'button', role: 'menuitem', tabindex: '-1', class: cls || null, 'data-action': action }, text);
      return h('div', { class: 'skills-menu picker-menu', role: 'menu', 'aria-label': s.name },
        entry('reveal', revealLabel),
        entry('copyPath', 'Copy Path'),
        s.other ? entry('copyTo', 'Copy to ' + s.other) : null,
        s.editable ? h('hr', { role: 'separator' }) : null,
        s.editable ? entry('delete', 'Delete…', 'danger') : null);
    }

    const skillOf = (el) => {
      const item = el.closest('.skills-row');
      return item && skills ? skills.find((s) => s.id === item.dataset.id) : null;
    };
    const rowButtons = () => [...list.querySelectorAll('.skills-use')];
    const menuItems = () => [...list.querySelectorAll('.skills-menu [role="menuitem"]')];

    function choose(s) { close(false); use(s.name); }
    function openFile(s) { close(false); send({ type: 'openSkill', id: s.id }); }

    function toggleMenu(s) {
      menuFor = menuFor === s.id ? null : s.id;
      render();
      const items = menuItems();
      const target = menuFor ? items[0] : list.querySelector('.skills-row[data-id="' + CSS.escape(s.id) + '"] [data-action="menu"]');
      if (target) target.focus({ preventScroll: true });
    }

    function act(action, s) {
      close(false);
      send({ type: 'skillAction', id: s.id, action });
    }

    function newSkill() { close(false); send({ type: 'newSkill' }); }

    list.addEventListener('click', (e) => {
      const target = e.target.closest('[data-action]');
      if (!target) return;
      if (target.dataset.action === 'new') return newSkill();
      const s = skillOf(target);
      if (!s) return;
      switch (target.dataset.action) {
        case 'use': return choose(s);
        case 'open': return openFile(s);
        case 'menu': return toggleMenu(s);
        default: return act(target.dataset.action, s);
      }
    });

    /** Moves focus [by] rows from [from], stopping at the last, or to the filter above the first. */
    function moveRow(from, by) {
      const rows = rowButtons();
      const next = rows.indexOf(from) + by;
      if (next < 0) filter.focus({ preventScroll: true });
      else if (rows.length) focusItem(rows[Math.min(next, rows.length - 1)]);
    }

    function onMenuKey(e) {
      const items = menuItems();
      const at = items.indexOf(document.activeElement);
      const moves = { ArrowDown: at + 1, ArrowUp: at - 1, Home: 0, End: items.length - 1 };
      if (e.key in moves) focusItem(items[(moves[e.key] + items.length) % items.length]);
      else if (e.key === 'Escape' || e.key === 'Tab') {
        const s = skillOf(document.activeElement);
        if (s) toggleMenu(s);
      } else return false;
      return true;
    }

    popover.addEventListener('keydown', (e) => {
      const active = document.activeElement;
      const command = mac ? e.metaKey : e.ctrlKey;
      let handled = true;
      if (active && active.closest('.skills-menu')) handled = onMenuKey(e);
      else if (e.key === 'Escape') close(true);
      else if (active === filter && e.key === 'ArrowDown') moveRow(null, 1);
      else if (active === filter && e.key === 'Enter') {
        const first = rowButtons()[0];
        const s = first && skillOf(first);
        if (s) (command ? openFile : choose)(s);
      } else if (active && active.classList.contains('skills-use') && (e.key === 'ArrowDown' || e.key === 'ArrowUp')) moveRow(active, e.key === 'ArrowDown' ? 1 : -1);
      else if (active && active.classList.contains('skills-use') && e.key === 'Enter' && command) openFile(skillOf(active));
      else if (active && active !== filter && e.key.length === 1 && !e.metaKey && !e.ctrlKey && !e.altKey) {
        filter.focus({ preventScroll: true });
        handled = false;
      } else handled = false;
      if (handled) { e.preventDefault(); e.stopPropagation(); }
    });

    filter.addEventListener('input', () => { menuFor = null; render(); });
    newButton.addEventListener('click', newSkill);
    button.addEventListener('click', () => (isOpen() ? close(true) : open()));
    document.addEventListener('pointerdown', (e) => {
      if (isOpen() && !popover.contains(e.target) && !button.contains(e.target)) close(false);
    });
    window.addEventListener('blur', () => close(false));
    window.addEventListener('resize', () => { if (isOpen()) place(); });

    return { close, isOpen };
  }

  return { install };
})();
