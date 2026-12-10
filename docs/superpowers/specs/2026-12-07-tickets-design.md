# Tickets in a chat

Date: 2026-12-07
Status: Approved design, ready for an implementation plan.
Mockup: [`2026-12-07-tickets-mockup.html`](2026-12-07-tickets-mockup.html) (light/dark toggle; the pulsing Working dot in it is dropped, see UI).

## Goal

When Claude works on a ticket it found through a tracker's MCP server, the ticket shows in the chat with its status. A chat that works on several tickets shows all of them. Nothing may be specific to one tracker: it must work with any tracker that has an MCP server (ClickUp, Linear, Jira, GitHub Issues…).

When Claude is asked to work through a ticket's subtickets, the chat shows the subtickets, not the parent, however many there are.

## Decisions

1. **Built into Tether**, not a Claude Code plugin. Tether already reads every tool call and result from the CLI stream and serves its own in-process tools.
2. **Tickets belong to a chat; their state is shared.** Each chat has its own list. When several chats hold the same ticket, a change in one shows in all of them at once.
3. **Tether only reads the tracker.** It never writes to the tracker. Claude sets tracker statuses through the tracker's MCP, so status mapping stays with Claude.
4. **Claude declares, Tether spots.** Claude calls `mcp__tether__track_ticket` to add tickets and set their status. Tether also spots ticket-shaped MCP tool results, which become *seen* tickets and keep titles and tracker statuses current.
5. **Statuses:** Working, Needs you, In review, Blocked, Queued, Done. The tracker's own status is a separate grey tag.
6. **It can be turned off.** Settings > Tether > Claude > **Track tickets in chats** (`TetherSettings.tickets`, on by default). Off hides every chat's strip, popover and ticket rows in the log at once (snapshots become `{type: "tickets", enabled: false}`), adds no rows for other chats' changes, drops the current ticket from tab titles, stops spotting tickets in tool results and stops ticket notes. `track_ticket` and its `--append-system-prompt` line are left out of chats started or restarted after. Stored tickets are kept, so turning it back on shows them again.

## Components (`tether/tickets/`)

### `TicketStore`

A project service, the single source of truth.

- One record per ticket, keyed by tracker and tracker id (`clickup:86c1x2a`). A record holds: title, url, display id (`CU-412`), status, step (one line on what's happening), tracker status, PR, parent key, and the last change (when, and by whom: a session id or `user`).
- Per chat, keyed by Claude session id: the tracked keys (in the order they were tracked), the seen keys and the current key.
- Changes happen under one lock. Listeners (webviews, tab titles, `TicketNotes`) are notified on the EDT after the lock is released. The latest change wins, in arrival order.
- Only status changes (from `track_ticket` or the popover) record a last change. Spotter updates of title and tracker status don't.
- A record that no chat holds is deleted.
- When a chat's session id changes (a resume that forks the session), its list moves to the new id.

### `TicketSpotter`

Reads the results of tools named `mcp__*`, excluding `mcp__tether__*`.

- Parses the result's text content as JSON. Anything that doesn't parse (plain text, markdown, truncated output, a preview of a saved file) is skipped silently and logged at debug level. The spotter never throws and never extracts JSON from prose.
- **A ticket** is a JSON object with an id-like field (`id`, `key`, `number`, `custom_id`), a title-like field (`name`, `title`, `summary`) and a url. Status is optional: a string or `{status: "…"}`. A result may be one ticket, an array of them, or an object wrapping such an array (`tasks`, `issues`, `items`, `nodes`).
- **Tracker** comes from the MCP server name in the tool name (`mcp__claude_ai_ClickUp__…` → `clickup`). **Display id** prefers `custom_id`, then `key`, then `#number`, then the id.
- **Subtickets.** A ticket's child array (`subtasks`, `children`, `sub_issues`, `subIssues`) yields child tickets with their parent key set. Children need an id and a title; a url is optional, since some trackers omit it in nested entries. A list result whose tickets all name the same parent (`parent`, `parent_id`, `parent.id`) is also treated as a parent's subtickets.
- **Search limit.** A plain list result with more than `MAX_SEEN_FROM_LIST = 10` tickets updates tracked tickets only and adds no seen ones. Subtickets are exempt: all of a parent's children become seen, whatever their count.
- A tracked ticket gets its title and tracker status updated. An untracked one becomes seen in that chat. A ticket whose url matches a bare record (see `track_ticket`) fills that record in instead of creating a second one.
- Each chat keeps at most `MAX_SEEN = 30` seen tickets, dropping the oldest first, but never drops tickets from the result being processed.

### `mcp__tether__track_ticket`

An in-process tool alongside `diagnostics` and `fixes`. No permission prompt: it changes only Tether's own state.

- **Input:** `ticket` (a url or the id as the tracker shows it, or `{ticket, title}` to give its title too, or an array of them), `status`, `step?`, `pr?`, `agent?`, `current?`. `agent` is the description of the Agent call Claude handed the ticket to; the ticket keeps the last eight it was given (`Ticket.agents`, stored with the chat's session id). With an array, the status, step and PR apply to every ticket. `current` defaults to true when a single ticket is set to Working, and is ignored for an array.
- **Lookup**, for each ticket: by key, then url, then display id (case-insensitive), first among this chat's seen tickets, then the whole store.
  - Not found, with a url: creates a bare record. Tracker from the host (`app.clickup.com` → clickup, `linear.app` → linear, `*.atlassian.net` → jira, `github.com` → github, else the host); id from the url path. Later tool results fill it in. A title given with the ticket names a record that has none, such as a GitHub issue read with `gh`; a tracker's own title is never replaced.
  - Not found, without a url: an error naming the ticket: "Tether doesn't know CU-999 yet. Pass the ticket's url, or fetch it with the tracker's tools first." With an array, the known tickets are still tracked and the reply lists the unknown ones.
- **Reply** names other chats holding the ticket ("also in 'Review fixes', Working").
- **Description** says when to call it: on starting a ticket, opening a PR, stopping with a question, getting blocked, or finishing; and, when asked to work through a ticket's subtickets, to track all the subtickets as Queued in one call and not track the parent. Because Claude Code may hold MCP tool descriptions back until Claude searches for a tool, Tether also appends one line to Claude's system prompt (`--append-system-prompt`, `cli/TetherPrompt.kt`) naming `mcp__tether__track_ticket` and when to call it.
- Claude gets no remove action; it reports Done.

### `mcp__tether__show_tickets`

Claude shows a list of tickets (search results, a backlog, a sprint) as cards in its reply instead of a markdown list. No permission prompt: it changes only Tether's own state. The system prompt line names it too.

- **Input:** `tracker` (its name as Claude writes it: Linear, ClickUp…), and `groups` (`{heading?, tickets}`) or a flat `tickets`. Each ticket has `id` (as the tracker shows it) and `title`, and optionally `url`, `status` (the tracker's) and `assignee`. Entries without an id or title are skipped; none left is an error.
- **Store:** each ticket becomes a seen ticket in the chat, reachable from All… even before the chat tracks anything, as a tracker result would make it. It is keyed by its url as `track_ticket` keys a bare url, or else by the tracker (a known one by its own name, any other by its letters and digits) and the id. A record Tether already has, found by url or by tracker and display id, takes the given title and tracker status instead. A `#88` id without a url names an issue only within its repo, so it is drawn but not stored and has no Add to List. Showing tickets that change nothing tells no chat.
- **Page:** the tool row is drawn from the call's input as a grid of cards under each heading with a count, so a transcript reload draws it too. A card shows the id and title (two lines at most), the tracker's status and assignee, and **Add to List** (a 22px target). It has no dot until the chat tracks the ticket, so the hollow Queued ring never also means not in this chat. A card whose ticket the chat tracks (by url, else by display id) shows its Tether status in its colour in place of Add to List and an accent border; the cards follow every snapshot. The title, or a click anywhere else on the card, opens its url. A failed call, or one listing nothing, stays a plain tool row. Add to List hides while tickets are off.
- **Add to List:** sends `ticketAddShown {tracker, ticket}`. The IDE tracks the ticket in the chat as Queued, by the user (a ticket that already has a status keeps it), then sends Claude "I added ENG-7 (title) to this chat's tickets. Assign it to me in Linear, and don't start on it until I ask.", queued behind a turn in progress. The button reads Added until the snapshot shows the ticket tracked.

### `TicketNotes`

Modelled on `ide/GitTracker.kt`.

- Each chat remembers the last state it has seen of each of its tickets.
- The chat's next message carries an `[IDE] Tickets:` hidden note listing changes made elsewhere: "CU-412: In review in chat 'Recipe polish' (PR #57)". Repeated changes to one ticket collapse to the latest.
- A chat's own `track_ticket` changes are never reported back to it. Changes made in the popover (`user`) are reported to every chat holding the ticket, including the one it was made in, so Claude learns that the user marked it Blocked.

### ACP agents

Not covered for now. ACP tool updates carry a display title rather than an `mcp__server__tool` name, so the spotter can't tell which tracker a result came from, and ACP chats show no strip.

## UI

### Ticket strip

- `<div id="tickets" role="toolbar" aria-label="Tickets">` directly above `#activity` in `index.html`. Visible while idle; hidden when the chat tracks nothing, except that All… stays on its own while seen tickets are left once the strip has shown chips (so a removed last ticket can be added back) or the chat has shown a `show_tickets` list (so its tickets can be added from All…).
- Each chip is a `<button>`: monospace display id plus a status dot. The current ticket has an accent border and `aria-current="true"`. The accessible name and tooltip carry the status ("CU-412, Working: writing tests"), so colour is never the only signal.
- The Working dot does not pulse; the activity strip below already animates while Claude works.
- Chips are in tracked order, with Done chips moved to the end. A Done ticket's dot is a check, so Done doesn't rest on colour; nothing is dimmed, so its text keeps full contrast. There's no timer that drops Done tickets; removing stays the user's call.
- Overflow is measured by the page against the strip's width. Chips that don't fit fold into **All…**, Done chips first.
- A parent whose subtickets this chat tracks is not shown in the strip; the popover and All… show it.
- **Cards.** A view button after All… (`aria-pressed`, "Show ticket details" / "Show compact chips") switches the strip to cards: each 155–215px wide and three lines tall, with the dot, id and title (the id alone, in the title's weight, while it has none), Claude's step, then on the bottom line the status followed by the subagents at work, the pull request and the other chats holding it. The bottom line sits at the card's foot whether or not there is a step. All… and the view button sit side by side at the right. All… then lists the tickets as cards too, up to 560px wide, each with its status at the right (Add for seen tickets), and adds the tracker's status and who made the last change when. The choice is the `ticketCards` setting, the same for every chat: the page sends `ticketView`, the IDE saves it and redraws the strip of every chat in every open project, and each `tickets` snapshot carries it as `cards`.

### Popover

Modelled on the skills popover: a non-modal `role="dialog"` anchored to its chip (above it, at most 440px wide, kept inside the page and moved with the strip when the layout changes, always opening scrolled to its top), closed by its Close button (top right), Esc, a click outside or opening another chip.

- Content: title, status and tracker status, step, PR link, "Part of CU-400" for a subticket, "Also in: <chat> · <worktree>", plus "current ticket" when it is that chat's current one (status is shared, so it isn't repeated; each chat name is a link that switches to its tab), last change (when, which chat or "you").
- A status menu to set the status, for Claude and ACP chats alike.
- Layout: the parent line and the ID sit muted above the title; the step is plain text under it; the status menu has the tracker status beside it as muted text; only the PR, Agents and Also in keep labels; the last change is a muted footnote.
- Actions: **Open in Tracker** as the primary button and **Remove from Chat** as red link-style text at the far end. Remove has no confirmation: it only drops the ticket from this chat, and All… can add it back.
- **All…** opens the same popover with the chat's tickets in two groups, Tracked and Seen; subtickets are grouped under their parent. Each seen row has an **Add** button.

### Untitled GitHub issues

A GitHub issue tracked by url alone has no title until a tool result or `track_ticket` gives one. `IssueTitles` asks the GitHub CLI (`gh issue view <url> --json title,state`) for each such issue once per IDE session, off the EDT, and fills in its title and tracker status. It runs after every store change once a chat is open, while tickets are on. Until then a card shows the issue's id alone, in the title's weight.

### Who works on a ticket

The popover lists, under **Agents**, the subagents Claude handed the ticket to: each one's state as a coloured dot and its label (Starting until the CLI reports on it, then Running, Done or Stopped), its name, its subagent type, the tool it is using while it runs, and the chat it runs in when that is another one. Under **Also in**, each other chat holding the ticket shows what it is doing (Working, Needs you or Idle), its folder and whether the ticket is its current one; a chat's name switches to it. The popover widens past its usual width to keep its action buttons on one line when a larger IDE font makes them wider. A strip card counts the subagents at work ("2 agents running"). `TicketHub.agents` finds each link's Agent call by its description in the linked chat (`Chat.agentCall`, an index kept as items arrive), outside the store's lock. A link whose chat is closed is left out, and so is one whose chat has no such call (as after a reload, which restores no tool calls) unless that chat is busy. A chat whose tickets another chat also holds, or whose subagents work on a ticket, redraws every chat's tickets when it turns busy or idle, starts waiting for the user, or a subagent changes state or tool (`Chat.watchWork`); a burst of these redraws once, on the EDT.

### Keyboard and focus

- Roving tabindex: Tab enters the strip once; Left/Right, Home, End move between chips.
- Enter or Space opens the popover and focuses its first control; a click opens it with focus on the popover itself, so no focus ring shows on a control the user didn't pick. Esc closes it and returns focus to the chip. Tab past the last control closes it.

### Colour

Status colours come from the IDE theme the page already receives (`theme` message), so light, dark and high-contrast themes all work. On cards a status is its coloured dot plus its label in the normal text colour: the theme's status colours don't reach 4.5:1 for small text in every theme, so colour stays on the dot. The tracker status uses the existing grey tag style.

### Bridge messages (`ui/ChatBridge.kt`)

- Kotlin → page: `tickets {tracked: [...], seen: [...]}`, a full snapshot of the chat's tickets on every change. Each entry includes `parent`, `alsoIn` and `lastChange`, so the page never asks for more.
- Page → Kotlin: `ticketOpen {key}` (opens the url with `BrowserUtil`), `ticketAdd {key}`, `ticketRemove {key}`, `ticketStatus {key, status}`, `ticketAddShown {tracker, ticket}`, `switchChat {chatId}`.

### Tab titles (`ui/ChatTabs.kt`)

With a current ticket the tab reads "Recipe polish · CU-412". `ChatTabs` listens to `TicketStore` next to its title listener; the status icon is unchanged.

### Event rows in the log

A `ChatItem.TicketEvent` item, built from the transcript, so rows survive a reload with no extra storage. A reload restores only user and assistant text, so rows can't be tool rows.

- **This chat's changes:** `track_ticket`'s reply starts `[Tether] Tracked …`; live, the chat turns the tool's output into a row, and on reload `SessionStore` does the same from the `tool_result` line. The page hides `track_ticket`'s tool row.
- **Other chats' and popover changes:** shown live as dashed rows as soon as they happen; clicking the chat name switches to its tab. On reload, `SessionStore.stripIdeNotes` turns the `[IDE] Tickets:` note into dashed rows instead of dropping it, so they appear just before the message that carried the note. A change that was never delivered (no message sent afterwards) is not rebuilt on reload; the strip still shows the current state.

## Stored state

`@State(name = "TetherTickets", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])`, like `OpenChats`:

```
State { version = 1
        tickets: key → { title, url, displayId, status, step, trackerStatus, pr, parent, changedAt, changedBy }
        chats:   sessionId → { tracked: [key], seen: [key], current: key? } }
```

An unknown version or state that doesn't parse loads as empty, with a warning in the log. Version 1 has nothing to migrate; the field exists for later changes.

## Tests

JUnit, next to the existing tests under `src/test/kotlin/tether/`.

- **Spotter**, against fixture files of real result shapes: ClickUp (captured from its MCP server while planning), Linear, Jira and GitHub (from each server's documented output). Cases: single ticket, array, wrapped array, the 10-ticket limit, subtickets beyond the limit (both as a child array and as a same-parent list), children without urls, non-JSON and truncated input, `{status: {status}}`, server name to tracker, bare-record fill-in by url.
- **Store:** two chats sharing a record and both notified; removing deletes an unheld record; the seen cap, keeping the current result; moving a chat to a new session id; save/load round-trip; bad state loading empty.
- **`TicketNotes`:** own changes not reported; other chats' changes reported; popover changes reported to every chat; collapse to latest.
- **`track_ticket`:** lookup order; bare record from a url; error without a url; array input with some unknown; `current` defaults; "also in" wording.
- **`show_tickets`:** shown tickets become seen; an existing record is updated, not doubled; Add to List tracks as Queued by the user and keeps an existing status; flat lists and tracker names; errors.
- **Transcript reload:** `track_ticket` rows and `[IDE] Tickets:` notes come back as event rows.
