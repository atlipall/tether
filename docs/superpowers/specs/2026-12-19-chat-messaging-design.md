# Tether — Chats read and message each other

Date: 2026-12-19
Status: Approved in chat

## Goal

Every open Tether chat, Claude or ACP, can list the other open chats, read their transcripts with status, and send them messages. A message arrives in the receiving chat as a turn, labelled with its sender. Sending needs no approval, and a hop limit stops chats from messaging each other back and forth without the user.

## Scope

- In scope: the open tabs of one project's Tether tool window, Claude and ACP chats alike.
- Out of scope: subagents inside a chat, Claude sessions outside Tether (terminal `claude`, other projects), closed chats, and serving the IDE tools (refactors, debugger…) to ACP agents.

## Tools

Three tools on the `tether` MCP server. Each knows its calling chat: the in-process server is built per chat, and the HTTP server (see below) finds the chat from its token.

### `list_chats` (read-only)

Lists every open chat except the caller. For each:

- `name` is the tab title, and `id` is a short id that stays the same while the chat is open.
- `agent`: Claude, or the ACP agent's name.
- `status`: one of `working`, `idle`, `waiting on the user` (a question or permission prompt), `paused` or `not started`.
- `folder`: the folder or worktree, plus the branch and the current ticket.
- `canReply`: false for an ACP chat whose agent can't use HTTP MCP servers.

### `read_chat` (read-only)

Arguments are `chat` (name or id, required), `limit` (default 20) and `before` (a cursor from an earlier page).

It returns the same status line as `list_chats`, then entries newest first, taken from the chat's in-memory items (not the transcript file, so Claude and ACP chats read alike):

- User messages, with the sender's label on messages from other chats.
- Replies. A reply over 2,000 characters is cut, with a marker that says so.
- Tool calls, one line each: the tool's name, a short summary and its outcome.

Notices are left out. When there are older entries, the result ends with a `before` cursor.

### `send_message`

Arguments are `chat` (name or id) and `text`, both required. It returns at once with one of:

- `Sent to "X"; it's starting on it.`
- `Queued for "X"; it'll run after its current turn.` (also used when X is paused)
- `Held: this would be the 4th message in a row between chats without the user. The user decides whether it goes.`

It runs without asking the user (`readOnly = true` on the tool, so it is allowed like the others).

### Naming a chat

`chat` matches an id, then a tab title, exactly. If a title matches more than one chat, the error lists their ids. A chat can't name itself, and closed chats aren't found.

### Prompt

`TetherPrompt.TEXT` gains: "Other Tether chats in this project can be listed, read and messaged with mcp__tether__list_chats, mcp__tether__read_chat and mcp__tether__send_message. A message from another chat arrives labelled with its name; when it asks for something back, reply with send_message."

## Delivery

- `send_message` calls `Chat.receive(from: ChatRef, text: String, hops: Int)` on the target. It goes through the same outbox and queue as a typed message:
  - An idle chat starts a turn at once.
  - A busy chat queues the message.
  - A paused chat keeps it queued until resumed.
  - A chat with no session yet starts one.
- No editor context is attached, because the message isn't from the user.
- The agent gets a fixed header, a blank line, then the text: `Message from Tether chat "<name>" (id <id>, hop <n>). Reply with Tether's send_message tool if it asks for something back.` The hop count is how the loop guard knows a turn's hops. Leading IDE notes are stripped before the header is read, for Claude and ACP transcripts alike.
- `ChatItem.UserText` gains `from: ChatRef?` (name and id). When a transcript is resumed, the header is recognised and parsed back into `from`, so the label survives restarts for Claude and ACP alike.

## Loop guard

- Every outgoing message carries `hops`. A message the user typed has 0 hops.
- A turn's `hops` is the lowest `hops` among the messages that started it, so anything the user typed resets the chain.
- `send_message` from a turn with `hops = h` sends with `h + 1`.
- A send with `hops > MAX_HOPS` (3) is held, not delivered. That allows A→B→A→B and holds the next one.
- The limit is on chains, not fan-out: a turn the user started can message any number of chats.
- A held message stays with the sending chat until the user picks:
  - **Send** delivers it with `hops = 0`, since the user approved it.
  - **Discard** drops it.
- Held messages last while the chat is open. They aren't persisted.

## ACP transport

- `ChatToolServer` is an app-level service built on the JDK `com.sun.net.httpserver.HttpServer`. It's bound to `127.0.0.1` on port 0 (any free port) and started when the first ACP chat that supports HTTP MCP opens.
- Each such chat gets a random 256-bit token, registered as token → chat. The token is removed when the chat closes.
- `JsonAcpClient` reads `agentCapabilities.mcpCapabilities.http` from the `initialize` reply. When it's true, `session/new` (and `session/load`) sends this in `mcpServers`: `{"type": "http", "name": "tether", "url": "http://127.0.0.1:<port>/mcp", "headers": [{"name": "Authorization", "value": "Bearer <token>"}]}`. When it's false, `mcpServers` stays empty and the chat is receive-only (`canReply = false`).
- Request handling:
  - `POST /mcp` with a valid token runs the body through that chat's `McpServer.reply()` and returns it as `application/json`.
  - A notification (no id) gets `202` with no body.
  - `GET` gets `405`.
  - A missing or unknown token gets `401`.
- Only the three chat tools are served over HTTP.
- Claude chats are unchanged and keep the in-process server.

## UI

Non-modal throughout. Nothing interrupts the user; held messages wait in their own tab.

- **Received message:** shown as a user message, marked as not the user's. It has a "From *name*" label above it and a secondary-tinted bubble instead of the accent colour. The name is a link that selects the sender's tab, if it is still open.
- **Sent message:** the `send_message` call shows as a compact tool row, "Message to *name*", with the text revealed on expand and its outcome shown as Sent, Queued or Held.
- **Held message:** an inline banner above the message box in the sending tab reads "Held a message to *name*: '<first line>' — held so chats don't message each other in a loop without you", with **Send** and **Discard** buttons. Several held messages stack in one banner, each with its own buttons. The tab shows the existing attention badge (`TabAttention`) while any are held.
- **Receive-only ACP chat:** the agent picker's tooltip says "Can be messaged by other chats, but can't message them."

## Testing

- Unit tests:
  - `list_chats`, `read_chat` (paging, truncation, status) and `send_message` against fake chats.
  - Name resolution, including ambiguous titles and naming yourself.
  - Hop counting through queued batches, holding past 3, and Send resetting to 0.
  - Parsing the header back from resumed transcripts.
- `ChatToolServer`: token checks, a JSON-RPC round trip, the notification `202`, and the `GET` `405`.
- `JsonAcpClient`: `mcpServers` sent only when `mcpCapabilities.http` is true.
- `ChatBridgeTest` and `WebAssetsTest`: the received-message label, the held banner and its actions.
