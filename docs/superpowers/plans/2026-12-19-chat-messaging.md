# Chats Read and Message Each Other — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every open Tether chat, Claude or ACP, can list, read and message the other open chats through three `tether` MCP tools. A received message arrives as a labelled turn, and a hop limit holds runaway back-and-forth for the user to decide.

**Architecture:**

- A message is the target chat's ordinary outgoing message, prefixed with a fixed header that names the sender and carries a hop count. The label and the loop guard are both read back from the text, so live chats, queued messages and resumed transcripts behave the same way.
- `Chats` implements a small `ChatDirectory` interface, which the three tools call.
- Claude chats get the tools through the existing in-process MCP server.
- ACP chats get them through a new loopback HTTP server (`ChatToolServer`), offered in `session/new` when the agent supports HTTP MCP.

**Tech Stack:** Kotlin, IntelliJ Platform (BasePlatformTestCase), kotlinx.serialization JSON, JDK `com.sun.net.httpserver`, JUnit 4, plain JS webview.

**Spec:** `docs/superpowers/specs/2026-12-19-chat-messaging-design.md`

## Global Constraints

- No inline comments in new code; document declarations with KDoc (CLAUDE.md).
- The branch is `chat-messaging`. Never push `main`.
- Hop limit: `MAX_HOPS = 3`; a send whose hops would exceed it is held.
- Reply cut: assistant replies longer than 2,000 characters are cut in `read_chat`.
- `read_chat` default `limit` is 20.
- The HTTP server binds `127.0.0.1` (loopback) on port 0, and a token is 256 random bits.
- Only `list_chats`, `read_chat` and `send_message` are served over HTTP.
- Tool names: `list_chats`, `read_chat` and `send_message` on server `tether` (full names `mcp__tether__…`).
- Run the tests with `./gradlew test --tests '<class>'`. Run all of them with `./gradlew test`.

## Deviations from the spec, decided while planning

1. **The header carries the hop count:** `Message from Tether chat "<name>" (id <id>, hop <n>). Reply with …`. The spec's header had no hop, but carrying it means a turn's hops can be read from the message that started it, with no extra state threaded through `AgentSession`.
2. **No "lowest hops in a batch" rule.** Both `ChatSession` and `AcpSession` start one turn per queued message (`ChatSession.kt:1131`), so a turn's hops are those of the latest `UserText`.
3. **`UserText.from` is computed from the text**, not stored. It's a property backed by `ChatMessages.parse`.
4. **No `paused` status yet.** Pause lives on the unmerged `pause-turn` branch. When it lands, add `PAUSED` to `ChatStatus`.

## File Structure

| File | Responsibility |
|---|---|
| Create `src/main/kotlin/tether/messaging/ChatMessages.kt` | `ChatRef`, `Received`, header compose/parse, `MAX_HOPS` |
| Create `src/main/kotlin/tether/messaging/ChatDirectory.kt` | `ChatDirectory` interface, `ChatSummary`, `ChatStatus`, `Lookup`, `Delivery`, `ChatLookup.resolve` |
| Create `src/main/kotlin/tether/messaging/ChatPages.kt` | Pure paging/formatting of a chat's items for `read_chat` |
| Create `src/main/kotlin/tether/messaging/ChatTools.kt` | `ListChatsTool`, `ReadChatTool`, `SendMessageTool` |
| Create `src/main/kotlin/tether/messaging/ChatToolServer.kt` | Loopback Streamable-HTTP MCP endpoint for ACP chats |
| Modify `src/main/kotlin/tether/session/ChatItem.kt` | `UserText.from`; `toJson` sends `from` and the body |
| Modify `src/main/kotlin/tether/session/Chat.kt` | `ref`, `turnHops`, `receive`, held messages, `waiting` |
| Modify `src/main/kotlin/tether/session/Chats.kt` | implements `ChatDirectory`; `sendHeld`; ACP endpoint wiring |
| Modify `src/main/kotlin/tether/session/AgentSession.kt` | `canMessage` |
| Modify `src/main/kotlin/tether/ide/tools/IdeTools.kt` | lends the chat tools; `chatTools()` |
| Modify `src/main/kotlin/tether/cli/TetherPrompt.kt` | one sentence on the tools |
| Modify `src/main/kotlin/tether/cli/Mcp.kt` | `McpEndpoint` |
| Modify `src/main/kotlin/tether/acp/AcpClient.kt`, `JsonAcpClient.kt`, `AcpSession.kt` | `httpMcp` capability, `mcpServers` |
| Modify `src/main/kotlin/tether/ui/ChatBridge.kt` | `held` post; `heldSend`, `heldDiscard`, `showChat` |
| Modify `src/main/resources/webview/{index.html,chat.js,chat.css}` | "From" label, send row, held banner |
| Tests | `src/test/kotlin/tether/messaging/*Test.kt`, `ChatsTest`, `JsonAcpClientTest`, `AcpSessionTest`, `ChatBridgeTest`, `WebAssetsTest`, `src/test/resources/webview/messages.test.js` |

---

### Task 1: The message header

**Files:**
- Create: `src/main/kotlin/tether/messaging/ChatMessages.kt`
- Modify: `src/main/kotlin/tether/session/ChatItem.kt` (`UserText` and `toJson`)
- Test: `src/test/kotlin/tether/messaging/ChatMessagesTest.kt`, `src/test/kotlin/tether/session/ChatItemTest.kt`

**Interfaces:**
- Produces: `data class ChatRef(val id: String, val name: String)`, `data class Received(val from: ChatRef, val hops: Int, val body: String)`, `object ChatMessages { const val MAX_HOPS = 3; fun compose(from: ChatRef, hops: Int, text: String): String; fun parse(text: String): Received?; fun hopsOf(text: String): Int }`, and `val ChatItem.UserText.from: ChatRef?`.

- [ ] **Step 1: Write the failing test**

```kotlin
package tether.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatMessagesTest {
    private val payments = ChatRef("c3", "Payments refactor")

    @Test fun composedTextParsesBackToSenderHopsAndBody() {
        val text = ChatMessages.compose(payments, 2, "Can you rerun the tests?\nThanks")
        assertEquals(Received(payments, 2, "Can you rerun the tests?\nThanks"), ChatMessages.parse(text))
    }

    @Test fun theHeaderNamesTheSenderAndHowToReply() {
        val text = ChatMessages.compose(payments, 1, "hi")
        assertEquals("Message from Tether chat \"Payments refactor\" (id c3, hop 1). Reply with mcp__tether__send_message if it asks for something back.\n\nhi", text)
    }

    @Test fun aNameWithQuotesSurvives() {
        val ref = ChatRef("c1", "the \"big\" one")
        assertEquals(ref, ChatMessages.parse(ChatMessages.compose(ref, 1, "x"))!!.from)
    }

    @Test fun textTypedByTheUserIsNotAMessage() {
        assertNull(ChatMessages.parse("Message from Tether chat, as I said"))
        assertEquals(0, ChatMessages.hopsOf("plain"))
    }

    @Test fun aHeaderLaterInTheTextDoesNotCount() {
        assertNull(ChatMessages.parse("quote: " + ChatMessages.compose(payments, 1, "x")))
    }
}
```

Append to `src/test/kotlin/tether/session/ChatItemTest.kt` (inside the class, which already imports `toJson` helpers; add `import tether.messaging.ChatMessages`, `import tether.messaging.ChatRef`, `import tether.cli.obj`, `import tether.cli.str` if missing):

```kotlin
    @Test fun aReceivedMessageShowsItsBodyAndSender() {
        val item = ChatItem.UserText("u1", ChatMessages.compose(ChatRef("c3", "Payments"), 1, "rerun please"))
        assertEquals(ChatRef("c3", "Payments"), item.from)
        val json = item.toJson()
        assertEquals("rerun please", json.str("text"))
        assertEquals("c3", json.obj("from")!!.str("id"))
        assertEquals("Payments", json.obj("from")!!.str("name"))
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'tether.messaging.ChatMessagesTest' --tests 'tether.session.ChatItemTest'`
Expected: compilation fails because `ChatMessages`, `ChatRef` and `from` are unresolved.

- [ ] **Step 3: Implement**

`src/main/kotlin/tether/messaging/ChatMessages.kt`:

```kotlin
package tether.messaging

/** An open chat as other chats see it: its short [id] (`c<n>`) and its tab title [name] when it was referred to. */
data class ChatRef(val id: String, val name: String)

/** A message one chat sent another: who sent it, how many chat-to-chat hops led to it, and its own text. */
data class Received(val from: ChatRef, val hops: Int, val body: String)

/**
 * The text a chat-to-chat message goes out as: a fixed header naming the sender and the hop count, a blank line, then
 * the message. The header is how a received message is labelled and how the loop guard knows a turn's hops, in live
 * chats and resumed transcripts alike, for Claude and ACP agents.
 */
object ChatMessages {
    /** The most chat-to-chat hops in a row without the user; a send past it is held for the user. */
    const val MAX_HOPS = 3

    private const val REPLY_HINT = "Reply with mcp__tether__send_message if it asks for something back."
    private val HEADER = Regex("""\AMessage from Tether chat "(.*)" \(id (c\d+), hop (\d+)\)\. ${Regex.escape(REPLY_HINT)}\n\n""")

    /** [text] as chat [from] sends it, [hops] hops from the user. */
    fun compose(from: ChatRef, hops: Int, text: String): String =
        "Message from Tether chat \"${from.name}\" (id ${from.id}, hop $hops). $REPLY_HINT\n\n$text"

    /** The message [text] holds when it starts with the header; null for anything else, such as text the user typed. */
    fun parse(text: String): Received? {
        val match = HEADER.find(text) ?: return null
        val (name, id, hops) = match.destructured
        return Received(ChatRef(id, name), hops.toInt(), text.substring(match.range.last + 1))
    }

    /** The hops of the message [text]: 0 for one the user typed. */
    fun hopsOf(text: String): Int = parse(text)?.hops ?: 0
}
```

In `ChatItem.kt`, add the import `tether.messaging.ChatMessages` and `tether.messaging.ChatRef`, then add the property inside `data class UserText` (a body block after the constructor) and update its KDoc's last sentence:

```kotlin
    ) : ChatItem {
        /** The chat that sent this message (see [ChatMessages]); null for one the user typed. */
        val from: ChatRef? get() = ChatMessages.parse(text)?.from
    }
```

In `toJson`, replace the `is ChatItem.UserText ->` branch's `put("text", item.text)` with:

```kotlin
            val received = ChatMessages.parse(item.text)
            put("text", received?.body ?: item.text)
            received?.let { r -> putJsonObject("from") { put("id", r.from.id); put("name", r.from.name) } }
```

Add `import kotlinx.serialization.json.putJsonObject` if missing.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'tether.messaging.ChatMessagesTest' --tests 'tether.session.ChatItemTest'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/messaging/ChatMessages.kt src/main/kotlin/tether/session/ChatItem.kt src/test/kotlin/tether/messaging/ChatMessagesTest.kt src/test/kotlin/tether/session/ChatItemTest.kt
git commit -m "Add the header a message from another chat goes out with"
```

---

### Task 2: Directory types, name lookup and transcript pages

**Files:**
- Create: `src/main/kotlin/tether/messaging/ChatDirectory.kt`, `src/main/kotlin/tether/messaging/ChatPages.kt`
- Test: `src/test/kotlin/tether/messaging/ChatLookupTest.kt`, `src/test/kotlin/tether/messaging/ChatPagesTest.kt`

**Interfaces:**
- Consumes: `ChatRef`, `ChatMessages.parse` (Task 1)
- Produces:

```kotlin
enum class ChatStatus(val label: String) { WORKING("working"), IDLE("idle"), WAITING("waiting on the user"), NOT_STARTED("not started") }
data class ChatSummary(val ref: ChatRef, val agent: String, val status: ChatStatus, val folder: String, val branch: String?, val ticket: String?, val canReply: Boolean)
sealed interface Lookup { data class Found(val summary: ChatSummary, val items: List<ChatItem>) : Lookup; data class Missing(val reason: String) : Lookup }
sealed interface Delivery { val text: String; data class Sent(val to: ChatRef); data class Queued(val to: ChatRef); data class Held(val to: ChatRef); data class Missing(val reason: String) }
interface ChatDirectory { fun others(caller: Int): List<ChatSummary>; fun find(caller: Int, query: String): Lookup; fun send(caller: Int, query: String, text: String): Delivery }
object ChatLookup { fun resolve(query: String, self: ChatRef, open: List<ChatRef>): Resolution }
sealed interface Resolution { data class One(val ref: ChatRef); data class None(val reason: String) }
data class ChatPage(val lines: List<String>, val before: Int?)
object ChatPages { const val DEFAULT_LIMIT = 20; const val MAX_REPLY = 2000; fun page(items: List<ChatItem>, limit: Int, before: Int?): ChatPage; fun statusLine(s: ChatSummary): String }
```

- [ ] **Step 1: Write the failing tests**

`ChatLookupTest.kt`:

```kotlin
package tether.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLookupTest {
    private val me = ChatRef("c1", "main")
    private val pay = ChatRef("c2", "Payments")
    private val wt = ChatRef("c3", "wt-1")
    private val wt2 = ChatRef("c4", "wt-1")
    private val open = listOf(me, pay, wt, wt2)

    @Test fun findsByIdThenByTitle() {
        assertEquals(Resolution.One(pay), ChatLookup.resolve("c2", me, open))
        assertEquals(Resolution.One(pay), ChatLookup.resolve(" Payments ", me, open))
    }

    @Test fun anAmbiguousTitleListsTheIds() {
        val none = ChatLookup.resolve("wt-1", me, open) as Resolution.None
        assertTrue(none.reason, none.reason.contains("c3") && none.reason.contains("c4"))
    }

    @Test fun aChatCannotNameItself() {
        assertTrue(ChatLookup.resolve("main", me, open) is Resolution.None)
        assertTrue(ChatLookup.resolve("c1", me, open) is Resolution.None)
    }

    @Test fun anUnknownNameListsTheOpenChats() {
        val none = ChatLookup.resolve("nope", me, open) as Resolution.None
        assertTrue(none.reason, none.reason.contains("\"Payments\" (c2)"))
    }
}
```

`ChatPagesTest.kt`:

```kotlin
package tether.messaging

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tether.session.ChatItem
import tether.session.ToolStatus

class ChatPagesTest {
    private fun user(i: Int) = ChatItem.UserText("u$i", "ask $i")
    private fun reply(i: Int, text: String = "answer $i") = ChatItem.AssistantText("a$i", text, streaming = false)

    @Test fun newestFirstWithACursorToOlderEntries() {
        val items = (1..3).flatMap { listOf(user(it), reply(it)) }
        val page = ChatPages.page(items, limit = 2, before = null)
        assertEquals(listOf("Reply: answer 3", "User: ask 3"), page.lines)
        assertEquals(4, page.before)
        val older = ChatPages.page(items, limit = 10, before = page.before)
        assertEquals("Reply: answer 2", older.lines.first())
        assertNull(older.before)
    }

    @Test fun aLongReplyIsCut() {
        val line = ChatPages.page(listOf(reply(1, "x".repeat(2500))), 20, null).lines.single()
        assertTrue(line, line.endsWith("… [cut: 500 more characters]"))
        assertEquals("Reply: ".length + 2000 + "… [cut: 500 more characters]".length, line.length)
    }

    @Test fun toolCallsAreOneLineAndSubagentWorkIsLeftOut() {
        val call = ChatItem.ToolCall("t1", "Bash", buildJsonObject { put("description", "Run tests"); put("command", "./gradlew test") }, ToolStatus.DONE)
        val inner = ChatItem.ToolCall("t2", "Read", buildJsonObject { put("file_path", "/a") }, ToolStatus.DONE, parentId = "t9")
        assertEquals(listOf("Tool: Bash — Run tests (done)"), ChatPages.page(listOf(call, inner), 20, null).lines)
    }

    @Test fun aMessageFromAnotherChatIsLabelled() {
        val text = ChatMessages.compose(ChatRef("c2", "Payments"), 1, "rerun")
        assertEquals(listOf("From \"Payments\" (c2): rerun"), ChatPages.page(listOf(ChatItem.UserText("u1", text)), 20, null).lines)
    }

    @Test fun noticesAreLeftOut() {
        assertEquals(emptyList<String>(), ChatPages.page(listOf(ChatItem.Notice("n", "Interrupted", false)), 20, null).lines)
    }
}
```

Before writing the `ToolCall` constructor calls, check the parameter order and names in `ChatItem.kt:67-89`. Adjust the test's positional arguments to match, using named arguments (`input =`, `status =`, `parentId =`).

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'tether.messaging.ChatLookupTest' --tests 'tether.messaging.ChatPagesTest'`
Expected: compilation fails because the types are unresolved.

- [ ] **Step 3: Implement**

`ChatDirectory.kt`:

```kotlin
package tether.messaging

import tether.session.ChatItem

/** What another chat is doing, as `list_chats` and `read_chat` report it. */
enum class ChatStatus(val label: String) {
    WORKING("working"),
    IDLE("idle"),
    WAITING("waiting on the user"),
    NOT_STARTED("not started"),
}

/**
 * One open chat as other chats see it: its [ref], the [agent] running it, its [status], the [folder] it works in, the
 * [branch] and current [ticket] when known, and whether it [canReply] (false for an ACP agent without HTTP MCP).
 */
data class ChatSummary(
    val ref: ChatRef,
    val agent: String,
    val status: ChatStatus,
    val folder: String,
    val branch: String?,
    val ticket: String?,
    val canReply: Boolean,
)

/** The outcome of naming a chat for `read_chat`: the chat with its items, or why none was found. */
sealed interface Lookup {
    data class Found(val summary: ChatSummary, val items: List<ChatItem>) : Lookup
    data class Missing(val reason: String) : Lookup
}

/** The outcome of `send_message`, with the [text] the sending agent is told. */
sealed interface Delivery {
    val text: String

    data class Sent(val to: ChatRef) : Delivery {
        override val text get() = "Sent to \"${to.name}\"; it's starting on it."
    }

    data class Queued(val to: ChatRef) : Delivery {
        override val text get() = "Queued for \"${to.name}\"; it'll run after its current turn."
    }

    data class Held(val to: ChatRef) : Delivery {
        override val text get() =
            "Held: this would be message ${ChatMessages.MAX_HOPS + 1} in a row between chats without the user. The user decides whether it goes to \"${to.name}\"."
    }

    data class Missing(val reason: String) : Delivery {
        override val text get() = reason
    }
}

/** The open chats as seen from chat [caller][Int] (a `Chat.id`): what the chat tools call. Any thread; may block briefly. */
interface ChatDirectory {
    /** Every open chat except [caller], in tab order. */
    fun others(caller: Int): List<ChatSummary>

    /** The chat [query] names (see [ChatLookup]) with its items, oldest first. */
    fun find(caller: Int, query: String): Lookup

    /** Sends [text] from [caller] to the chat [query] names, or holds it past [ChatMessages.MAX_HOPS]. */
    fun send(caller: Int, query: String, text: String): Delivery
}

/** Which chat a `chat` argument names. */
sealed interface Resolution {
    data class One(val ref: ChatRef) : Resolution
    data class None(val reason: String) : Resolution
}

/** Resolves a `chat` argument: an id first, then an exact tab title; never the calling chat. */
object ChatLookup {
    /** The chat in [open] that [query] names, as seen by [self]; [open] may include [self]. */
    fun resolve(query: String, self: ChatRef, open: List<ChatRef>): Resolution {
        val wanted = query.trim()
        val matches = open.filter { it.id.equals(wanted, ignoreCase = true) }.ifEmpty { open.filter { it.name == wanted } }
        val others = matches.filter { it.id != self.id }
        return when {
            matches.isNotEmpty() && others.isEmpty() -> Resolution.None("That's this chat. Name another one.")
            others.size == 1 -> Resolution.One(others.single())
            others.size > 1 -> Resolution.None("Several chats are called \"$wanted\": ${others.joinToString { it.id }}. Name one by its id.")
            else -> Resolution.None("No open chat is called \"$wanted\". Open chats: ${describe(open.filter { it.id != self.id })}.")
        }
    }

    private fun describe(refs: List<ChatRef>) = if (refs.isEmpty()) "none" else refs.joinToString { "\"${it.name}\" (${it.id})" }
}
```

`ChatPages.kt`:

```kotlin
package tether.messaging

import kotlinx.serialization.json.JsonPrimitive
import tether.session.ChatItem
import tether.session.ToolStatus

/** One page of `read_chat`: its [lines], newest first, and the cursor to pass as `before` for older ones (null: none). */
data class ChatPage(val lines: List<String>, val before: Int?)

/**
 * Turns a chat's items into `read_chat` lines: its messages, replies and top-level tool calls, newest first; subagent
 * work, notices and streaming fragments are left out. A cursor is an index into the item list.
 */
object ChatPages {
    const val DEFAULT_LIMIT = 20
    const val MAX_REPLY = 2000

    /** Up to [limit] lines from the items before index [before] (all of them when null), newest first. */
    fun page(items: List<ChatItem>, limit: Int, before: Int?): ChatPage {
        val end = (before ?: items.size).coerceIn(0, items.size)
        val lines = ArrayList<String>()
        var index = end - 1
        while (index >= 0 && lines.size < limit) {
            line(items[index])?.let(lines::add)
            index--
        }
        val older = (0..index).any { line(items[it]) != null }
        return ChatPage(lines, if (older) index + 1 else null)
    }

    /** The status line both `list_chats` and `read_chat` give for [chat]. */
    fun statusLine(chat: ChatSummary): String = buildList {
        add("\"${chat.ref.name}\" (${chat.ref.id})")
        add(chat.agent)
        add(chat.status.label)
        add(chat.folder)
        chat.branch?.let { add("branch $it") }
        chat.ticket?.let { add("ticket $it") }
        if (!chat.canReply) add("can't reply")
    }.joinToString(" · ")

    private fun line(item: ChatItem): String? = when (item) {
        is ChatItem.UserText -> ChatMessages.parse(item.text)
            ?.let { "From \"${it.from.name}\" (${it.from.id}): ${it.body}" }
            ?: "User: ${item.text}"
        is ChatItem.AssistantText -> if (item.parentId == null && !item.commandOutput) "Reply: ${cut(item.text)}" else null
        is ChatItem.ToolCall -> if (item.parentId == null) "Tool: ${item.name}${summary(item)?.let { " — $it" }.orEmpty()} (${outcome(item.status)})" else null
        is ChatItem.TurnResult -> if (item.isError) "Turn failed: ${item.text.orEmpty()}" else null
        else -> null
    }

    private fun cut(text: String) =
        if (text.length <= MAX_REPLY) text else text.take(MAX_REPLY) + "… [cut: ${text.length - MAX_REPLY} more characters]"

    private fun summary(call: ChatItem.ToolCall): String? =
        listOf("description", "file_path", "command", "pattern", "query", "url")
            .firstNotNullOfOrNull { key -> (call.input[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lineSequence()?.firstOrNull()?.trim()?.ifEmpty { null } }

    private fun outcome(status: ToolStatus) = when (status) {
        ToolStatus.RUNNING -> "running"
        ToolStatus.AWAITING_PERMISSION -> "waiting for permission"
        ToolStatus.DONE -> "done"
        ToolStatus.ERROR -> "failed"
        ToolStatus.DENIED -> "denied"
    }
}
```

Check `ChatItem.TurnResult`'s field names (`isError`, `text`) in `ChatItem.kt:90` and adjust if they differ.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'tether.messaging.ChatLookupTest' --tests 'tether.messaging.ChatPagesTest'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/messaging/ChatDirectory.kt src/main/kotlin/tether/messaging/ChatPages.kt src/test/kotlin/tether/messaging/ChatLookupTest.kt src/test/kotlin/tether/messaging/ChatPagesTest.kt
git commit -m "Add the chat directory types, name lookup and transcript pages"
```

---

### Task 3: The three tools

**Files:**
- Create: `src/main/kotlin/tether/messaging/ChatTools.kt`
- Test: `src/test/kotlin/tether/messaging/ChatToolsTest.kt`

**Interfaces:**
- Consumes: `ChatDirectory`, `ChatPages`, `Lookup`, `Delivery` (Task 2); `McpTool`, `ToolOutput` (`tether.cli`)
- Produces: `class ListChatsTool(directory: ChatDirectory, caller: () -> Int)`, `class ReadChatTool(...)`, `class SendMessageTool(...)`, and `fun chatTools(directory: ChatDirectory, caller: () -> Int): List<McpTool>`. Names: `ListChatsTool.NAME = "list_chats"`, `ReadChatTool.NAME = "read_chat"`, `SendMessageTool.NAME = "send_message"`, `SendMessageTool.FULL_NAME = "mcp__tether__send_message"`.

- [ ] **Step 1: Write the failing test**

```kotlin
package tether.messaging

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tether.session.ChatItem

class ChatToolsTest {
    private val pay = ChatSummary(ChatRef("c2", "Payments"), "Claude", ChatStatus.IDLE, "/p", "feat/pay", "CU-1", canReply = true)
    private val sends = mutableListOf<Triple<Int, String, String>>()
    private val directory = object : ChatDirectory {
        override fun others(caller: Int) = listOf(pay)
        override fun find(caller: Int, query: String) =
            if (query == "c2") Lookup.Found(pay, listOf(ChatItem.UserText("u1", "hello"))) else Lookup.Missing("No open chat is called \"$query\".")
        override fun send(caller: Int, query: String, text: String): Delivery {
            sends += Triple(caller, query, text)
            return Delivery.Queued(pay.ref)
        }
    }
    private val tools = chatTools(directory) { 1 }.associateBy { it.name }

    @Test fun listShowsEachOtherChatsStatusLine() {
        val out = tools.getValue("list_chats").call(buildJsonObject {})
        assertEquals("\"Payments\" (c2) · Claude · idle · /p · branch feat/pay · ticket CU-1", out.text)
    }

    @Test fun readGivesTheStatusLineThenTheEntries() {
        val out = tools.getValue("read_chat").call(buildJsonObject { put("chat", "c2") })
        assertEquals(listOf("\"Payments\" (c2) · Claude · idle · /p · branch feat/pay · ticket CU-1", "", "User: hello"), out.text.lines())
    }

    @Test fun readOfAnUnknownChatIsAnError() {
        val out = tools.getValue("read_chat").call(buildJsonObject { put("chat", "zzz") })
        assertTrue(out.isError)
    }

    @Test fun sendPassesTheCallerAndTellsTheOutcome() {
        val out = tools.getValue("send_message").call(buildJsonObject { put("chat", "Payments"); put("text", "rerun") })
        assertEquals(listOf(Triple(1, "Payments", "rerun")), sends)
        assertEquals("Queued for \"Payments\"; it'll run after its current turn.", out.text)
        assertFalse(out.isError)
    }

    @Test fun sendWithoutTextIsAnError() {
        assertTrue(tools.getValue("send_message").call(buildJsonObject { put("chat", "c2") }).isError)
        assertTrue(sends.isEmpty())
    }

    @Test fun allThreeRunWithoutAsking() {
        assertTrue(tools.values.all { it.readOnly })
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests 'tether.messaging.ChatToolsTest'`
Expected: compilation fails because `chatTools` is unresolved.

- [ ] **Step 3: Implement**

```kotlin
package tether.messaging

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import tether.cli.McpTool
import tether.cli.ToolOutput
import tether.cli.long
import tether.cli.optionalString

/** The three chat tools for the chat whose id [caller] gives, over [directory]. */
fun chatTools(directory: ChatDirectory, caller: () -> Int): List<McpTool> =
    listOf(ListChatsTool(directory, caller), ReadChatTool(directory, caller), SendMessageTool(directory, caller))

/** `list_chats`: the other open chats, one status line each. Changes nothing. */
class ListChatsTool(private val directory: ChatDirectory, private val caller: () -> Int) : McpTool {
    override val name = NAME
    override val readOnly = true
    override val description = """
        Lists the other open Tether chats in this project: name, id, agent, status (working, idle, waiting on the user, not started), folder, branch and current ticket.
        A chat marked "can't reply" can be messaged but can't message back.
    """.trimIndent()
    override val inputSchema: JsonObject = buildJsonObject { put("type", "object"); putJsonObject("properties") {} }

    override fun call(args: JsonObject): ToolOutput {
        val others = directory.others(caller())
        return ToolOutput(if (others.isEmpty()) "No other chats are open." else others.joinToString("\n", transform = ChatPages::statusLine))
    }

    companion object {
        const val NAME = "list_chats"
    }
}

/** `read_chat`: another chat's status and transcript, newest first, a page at a time. Changes nothing. */
class ReadChatTool(private val directory: ChatDirectory, private val caller: () -> Int) : McpTool {
    override val name = NAME
    override val readOnly = true
    override val description = """
        Reads another open Tether chat: its status line, then its messages, replies and tool calls, newest first.
        Pass the `before` cursor from the end of a page to read older entries.
    """.trimIndent()
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("chat") { put("type", "string"); put("description", "The chat's id (c2) or its tab title.") }
            putJsonObject("limit") { put("type", "integer"); put("description", "Entries per page; default ${ChatPages.DEFAULT_LIMIT}.") }
            putJsonObject("before") { put("type", "integer"); put("description", "The cursor a previous page ended with.") }
        }
        putJsonArray("required") { add(JsonPrimitive("chat")) }
    }

    override fun call(args: JsonObject): ToolOutput {
        val query = args.optionalString("chat") ?: return ToolOutput("Give chat.", isError = true)
        return when (val found = directory.find(caller(), query)) {
            is Lookup.Missing -> ToolOutput(found.reason, isError = true)
            is Lookup.Found -> {
                val limit = (args.long("limit")?.toInt() ?: ChatPages.DEFAULT_LIMIT).coerceIn(1, 200)
                val page = ChatPages.page(found.items, limit, args.long("before")?.toInt())
                val body = page.lines.ifEmpty { listOf("Nothing in this chat yet.") }
                val tail = page.before?.let { listOf("", "Older entries: pass before=$it.") }.orEmpty()
                ToolOutput((listOf(ChatPages.statusLine(found.summary), "") + body + tail).joinToString("\n"))
            }
        }
    }

    companion object {
        const val NAME = "read_chat"
    }
}

/**
 * `send_message`: sends text to another open chat, where it arrives as a turn labelled with this chat's name. Runs
 * without asking (it changes only Tether chats); [ChatMessages.MAX_HOPS] guards against loops.
 */
class SendMessageTool(private val directory: ChatDirectory, private val caller: () -> Int) : McpTool {
    override val name = NAME
    override val readOnly = true
    override val description = """
        Sends a message to another open Tether chat. It arrives there as a new turn labelled with this chat's name: at once when that chat is idle, after its current turn when it is busy.
        Use it to hand work to another chat, ask it something, or answer a message it sent you. It returns at once and doesn't wait for a reply; a reply arrives as a message in this chat.
        After several messages in a row between chats without the user, the next one is held until the user lets it go.
    """.trimIndent()
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("chat") { put("type", "string"); put("description", "The chat's id (c2) or its tab title.") }
            putJsonObject("text") { put("type", "string"); put("description", "The message.") }
        }
        putJsonArray("required") { add(JsonPrimitive("chat")); add(JsonPrimitive("text")) }
    }

    override fun call(args: JsonObject): ToolOutput {
        val query = args.optionalString("chat") ?: return ToolOutput("Give chat.", isError = true)
        val text = args.optionalString("text") ?: return ToolOutput("Give text.", isError = true)
        val delivery = directory.send(caller(), query, text)
        return ToolOutput(delivery.text, isError = delivery is Delivery.Missing)
    }

    companion object {
        const val NAME = "send_message"
        const val FULL_NAME = "mcp__tether__$NAME"
    }
}
```

Check that `optionalString` returns null for a blank string (see `tether/cli/JsonExt.kt`). If it doesn't, use `args.str("text")?.takeIf { it.isNotBlank() }`.

- [ ] **Step 4: Run the test to verify it passes**

Run: `./gradlew test --tests 'tether.messaging.ChatToolsTest'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/messaging/ChatTools.kt src/test/kotlin/tether/messaging/ChatToolsTest.kt
git commit -m "Add the list_chats, read_chat and send_message tools"
```

---

### Task 4: Chat receives messages, tracks hops and holds messages

**Files:**
- Modify: `src/main/kotlin/tether/session/Chat.kt`
- Test: `src/test/kotlin/tether/session/ChatsTest.kt`

**Interfaces:**
- Consumes: `ChatRef`, `ChatMessages` (Task 1)
- Produces, on `Chat`:
  - `val ref: ChatRef` (`ChatRef("c$id", title)`)
  - `val turnHops: Int`
  - `fun receive(from: ChatRef, text: String, hops: Int)` (EDT)
  - `data class HeldMessage(val id: String, val to: ChatRef, val text: String)` (top level in `Chat.kt`)
  - `val held: List<HeldMessage>`
  - `fun hold(to: ChatRef, text: String)`
  - `fun takeHeld(id: String): HeldMessage?`
  - `fun discardHeld(id: String)`
  - `waiting` is also true while anything is held

  On `SessionView`: `fun held(messages: List<HeldMessage>) {}`.

- [ ] **Step 1: Write the failing tests** (in `ChatsTest`, which already has `connections`, `RecordingView` and FakeConnection helpers. Look at an existing test such as the one using `connections[0].userMessages()` for the pattern of starting a chat and reading what it sent, and at `FakeConnection.emit` plus `Fx` for finishing a turn.)

```kotlin
    fun testAReceivedMessageGoesOutWithTheHeaderAndNoEditorContext() {
        val chat = chats.open(chats.mainSpec()).also { it.start() }
        chat.receive(ChatRef("c9", "Payments"), "rerun please", hops = 1)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val sent = connections.last().userMessages().single()
        assertTrue(sent, sent.endsWith(ChatMessages.compose(ChatRef("c9", "Payments"), 1, "rerun please")))
        assertFalse(sent, sent.contains("<editor-context"))
    }

    fun testTurnHopsFollowTheMessageThatStartedTheTurn() {
        val chat = chats.open(chats.mainSpec()).also { it.start() }
        chat.receive(ChatRef("c9", "Payments"), "x", hops = 2)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(2, chat.turnHops)
    }

    fun testATypedMessageResetsTurnHops() {
        val chat = chats.open(chats.mainSpec()).also { it.start() }
        chat.receive(ChatRef("c9", "Payments"), "x", hops = 2)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        connections.last().emit(Fx.result())
        chat.send("my own")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(0, chat.turnHops)
    }

    fun testHeldMessagesMakeTheChatWaitAndCanBeTakenOrDiscarded() {
        val chat = chats.open(chats.mainSpec())
        val view = RecordingView()
        chat.attach(view)
        chat.hold(ChatRef("c9", "Payments"), "one")
        chat.hold(ChatRef("c9", "Payments"), "two")
        assertTrue(chat.waiting)
        assertEquals(listOf("one", "two"), view.held.last().map { it.text })
        val first = chat.held.first()
        assertEquals("one", chat.takeHeld(first.id)!!.text)
        chat.discardHeld(chat.held.single().id)
        assertTrue(chat.held.isEmpty())
        assertFalse(chat.waiting)
        assertTrue(view.held.last().isEmpty())
    }
```

Add to `RecordingView`: `val held = mutableListOf<List<HeldMessage>>()` and `override fun held(messages: List<HeldMessage>) { held += messages }`. Add the imports `tether.messaging.ChatMessages` and `tether.messaging.ChatRef`. Check what `Fx` offers for a successful turn result (`grep -n "fun result" src/test/kotlin/tether/testutil/Fx.kt`) and use that name.

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'tether.session.ChatsTest'`
Expected: compilation fails because `receive`, `turnHops`, `hold` and so on are unresolved.

- [ ] **Step 3: Implement in `Chat.kt`**

1. Imports: `tether.messaging.ChatMessages`, `tether.messaging.ChatRef`.
2. Top level, near `RevertChoice`:

```kotlin
/** A message this chat sent another that [ChatMessages.MAX_HOPS] held for the user to send or discard. */
data class HeldMessage(val id: String, val to: ChatRef, val text: String)
```

3. In `SessionView`, after `remoteControl`:

```kotlin
    /** The messages held for the user to send or discard, oldest first; empty hides them. */
    fun held(messages: List<HeldMessage>) {}
```

4. In `Chat`, after `val label`:

```kotlin
    /** This chat as other chats name it: `c<id>` and its current [title]. */
    val ref: ChatRef get() = ChatRef("c$id", title)

    /**
     * How many chat-to-chat hops led to the running (or last) turn: those of the message that started it, 0 for one the
     * user typed. A message this turn sends another chat goes out with one more.
     */
    @Volatile var turnHops: Int = 0
        private set

    private val heldLock = Any()
    private var heldSeq = 0
    /** Held messages, oldest first; guarded by [heldLock]. */
    private var heldMessages: List<HeldMessage> = emptyList()

    /** The messages held for the user (see [hold]), oldest first. */
    val held: List<HeldMessage> get() = synchronized(heldLock) { heldMessages }
```

5. Change `waiting`:

```kotlin
    /** True while the chat waits for the user: a question to answer, a tool to allow, or a held message to send or discard. */
    val waiting: Boolean get() = held.isNotEmpty() || synchronized(activityLock) { sessionActivity == Activity.Waiting }
```

6. In `listener.onItem`, after `val before = keep(shown)`:

```kotlin
            if (shown is ChatItem.UserText) turnHops = ChatMessages.hopsOf(shown.text)
```

7. Give `Outgoing` a `withContext: Boolean = true` constructor parameter. In `drain()`, at the `val resolve = resolveContext` check, treat a message without context like the no-resolver path:

```kotlin
            val resolve = resolveContext
            if (resolve == null || !next.withContext) {
                outbox.removeFirst()
                deliver(next, if (next.withContext) captureContext(ContextNotes::note) else null)
                continue
            }
```

8. Add, after `send`:

```kotlin
    /**
     * Sends [text] from chat [from] as this chat's next message, [hops] chat-to-chat hops from the user (see
     * [ChatMessages]). Goes through the same queue as a typed message, with the edit and git notes but no editor
     * context, since it isn't from the user. Starts the chat when it is a draft. EDT only.
     */
    fun receive(from: ChatRef, text: String, hops: Int) {
        if (session.state == SessionState.DEAD) return
        if (!started) {
            start()
            if (session.state == SessionState.DEAD) return
        }
        outbox += Outgoing(ChatMessages.compose(from, hops, text), editNote(this), emptyList(), emptyList(), bare = false, withContext = false)
        pump()
    }

    /** Holds [text] for chat [to] until the user sends or discards it; the chat waits for the user meanwhile. Any thread. */
    fun hold(to: ChatRef, text: String) = changeHeld { it + HeldMessage("held-${++heldSeq}", to, text) }

    /** Removes and returns held message [id], for sending; null when it isn't held. Any thread. */
    fun takeHeld(id: String): HeldMessage? {
        var taken: HeldMessage? = null
        changeHeld { list -> list.filterNot { (it.id == id).also { match -> if (match) taken = it } } }
        return taken
    }

    /** Drops held message [id]. Any thread. */
    fun discardHeld(id: String) {
        changeHeld { list -> list.filterNot { it.id == id } }
    }

    /** Applies [change] to the held messages and tells the view and the watchers when they changed. */
    private fun changeHeld(change: (List<HeldMessage>) -> List<HeldMessage>) {
        val now = synchronized(heldLock) {
            val next = change(heldMessages)
            if (next == heldMessages) return
            heldMessages = next
            next
        }
        view?.held(now)
        onStatusChanged?.invoke(false)
        workChanged()
    }
```

9. In `attach`, after `remoteControl?.let(view::remoteControl)`: `held.takeIf { it.isNotEmpty() }?.let(view::held)`.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'tether.session.ChatsTest' --tests 'tether.session.ChatSessionTest'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/session/Chat.kt src/test/kotlin/tether/session/ChatsTest.kt
git commit -m "Let a chat receive messages from other chats and hold its own"
```

---

### Task 5: `Chats` is the directory; the tools are lent to Claude chats

**Files:**
- Modify: `src/main/kotlin/tether/session/Chats.kt`, `src/main/kotlin/tether/session/AgentSession.kt`, `src/main/kotlin/tether/ide/tools/IdeTools.kt`, `src/main/kotlin/tether/cli/TetherPrompt.kt`
- Test: `src/test/kotlin/tether/session/ChatsTest.kt`

**Interfaces:**
- Consumes: Tasks 1–4.
- Produces:
  - `class Chats : ChatDirectory`
  - `fun Chats.sendHeld(from: Chat, id: String)` (EDT)
  - `fun Chats.byRef(id: String): Chat?`
  - `AgentSession.canMessage: Boolean` (default `true`)
  - `ChatIdeHost(…, chatId: () -> Int)` with `fun chatTools(): List<McpTool>`; `tools` includes them

- [ ] **Step 1: Write the failing tests** (in `ChatsTest`)

```kotlin
    fun testListShowsTheOtherChatsOnly() {
        val a = chats.open(chats.mainSpec())
        val b = chats.open(chats.mainSpec())
        assertEquals(listOf(b.ref), chats.others(a.id).map { it.ref })
        assertEquals(ChatStatus.NOT_STARTED, chats.others(a.id).single().status)
    }

    fun testSendDeliversWithOneMoreHopAndSaysSent() {
        val a = chats.open(chats.mainSpec()).also { it.start() }
        val b = chats.open(chats.mainSpec()).also { it.start() }
        val outcome = chats.send(a.id, b.ref.id, "hi")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(Delivery.Sent(b.ref), outcome)
        assertEquals(1, b.turnHops)
        assertTrue(connections[1].userMessages().single().contains("Message from Tether chat \"${a.title}\" (id ${a.ref.id}, hop 1)"))
    }

    fun testSendToABusyChatSaysQueued() {
        val a = chats.open(chats.mainSpec()).also { it.start() }
        val b = chats.open(chats.mainSpec()).also { it.start() }
        b.send("busy work")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(Delivery.Queued(b.ref), chats.send(a.id, b.ref.id, "hi"))
    }

    fun testASendPastTheHopLimitIsHeldInTheSendingChat() {
        val a = chats.open(chats.mainSpec()).also { it.start() }
        val b = chats.open(chats.mainSpec()).also { it.start() }
        a.receive(b.ref, "x", hops = ChatMessages.MAX_HOPS)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(Delivery.Held(b.ref), chats.send(a.id, b.ref.id, "again"))
        assertEquals("again", a.held.single().text)
        assertTrue(connections[1].userMessages().isEmpty())
    }

    fun testSendingAHeldMessageDeliversItWithZeroHops() {
        val a = chats.open(chats.mainSpec()).also { it.start() }
        val b = chats.open(chats.mainSpec()).also { it.start() }
        a.hold(b.ref, "go")
        chats.sendHeld(a, a.held.single().id)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue(a.held.isEmpty())
        assertEquals(0, b.turnHops)
        assertTrue(connections[1].userMessages().single().contains("(id ${a.ref.id}, hop 0)"))
    }

    fun testFindGivesTheItems() {
        val a = chats.open(chats.mainSpec())
        val b = chats.open(chats.mainSpec()).also { it.start() }
        b.send("hello")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val found = chats.find(a.id, b.ref.id) as Lookup.Found
        assertTrue(found.items.any { it is ChatItem.UserText && it.text.endsWith("hello") })
    }

    fun testClaudeChatsAreLentTheChatTools() {
        val chat = chats.open(chats.mainSpec())
        val ide = (chat.javaClass.getDeclaredField("ide").apply { isAccessible = true }.get(chat) as tether.session.IdeHost)
        assertTrue(ide.tools.map { it.name }.containsAll(listOf("list_chats", "read_chat", "send_message")))
    }
```

Add the imports `tether.messaging.ChatStatus`, `Delivery`, `Lookup` and `ChatMessages`. The edit note may prefix the text, which is why these tests use `contains` and not `startsWith`.

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'tether.session.ChatsTest'`
Expected: compilation fails because `others`, `send`, `find` and `sendHeld` are unresolved.

- [ ] **Step 3: Implement**

`AgentSession.kt`, after `cwdReported`:

```kotlin
    /** Whether this agent was lent the chat tools, so it can message other chats; false for an ACP agent without HTTP MCP. */
    val canMessage: Boolean get() = true
```

`IdeTools.kt`. Add the constructor parameter `internal val chatId: () -> Int = { 0 }` and the imports `tether.messaging.chatTools` and `com.intellij.openapi.components.service`:

```kotlin
    /** The tools for reading and messaging the other open chats; ACP chats get only these (see `ChatToolServer`). */
    fun chatTools(): List<McpTool> = chatTools(project.service<Chats>(), chatId)

    override val tools: List<McpTool> get() =
        (if (settings.ideTools) readTools(this) + writeTools(this) + debuggerTools(this) else emptyList()) + BugReportTool(this) + chatTools() +
            (if (settings.tickets) listOf(trackTicket(), ShowTicketsTool(TicketStore.getInstance(project), sessionId)) else emptyList())
```

Update the class KDoc: "The bug report and chat tools are always lent…".

`Chats.kt`:
- Make it `class Chats(private val project: Project) : Disposable, ChatDirectory`.
- In `open`, build the host as `ChatIdeHost(project, projectDir, cwd = { chat.cwd }, sessionId = { chat.session.sessionId }, chatId = { chat.id })`.
- Add the members below, plus the imports `tether.messaging.*`, `com.intellij.openapi.application.ApplicationManager`, `com.intellij.openapi.application.ModalityState` and `tether.tickets.TicketStore`.

```kotlin
    /** The open chat whose [Chat.ref] id is [id] (`c<n>`); null when none is. */
    fun byRef(id: String): Chat? = chats.firstOrNull { it.ref.id == id }

    override fun others(caller: Int): List<ChatSummary> = chats.filter { it.id != caller }.map(::summary)

    override fun find(caller: Int, query: String): Lookup {
        val self = chats.firstOrNull { it.id == caller } ?: return Lookup.Missing("This chat is closed.")
        return when (val r = ChatLookup.resolve(query, self.ref, chats.map { it.ref })) {
            is Resolution.None -> Lookup.Missing(r.reason)
            is Resolution.One -> byRef(r.ref.id)?.let { Lookup.Found(summary(it), it.items()) } ?: Lookup.Missing("That chat just closed.")
        }
    }

    override fun send(caller: Int, query: String, text: String): Delivery {
        val from = chats.firstOrNull { it.id == caller } ?: return Delivery.Missing("This chat is closed.")
        val to = when (val r = ChatLookup.resolve(query, from.ref, chats.map { it.ref })) {
            is Resolution.None -> return Delivery.Missing(r.reason)
            is Resolution.One -> byRef(r.ref.id) ?: return Delivery.Missing("That chat just closed.")
        }
        val hops = from.turnHops + 1
        if (hops > ChatMessages.MAX_HOPS) {
            from.hold(to.ref, text)
            return Delivery.Held(to.ref)
        }
        return deliver(from.ref, to, text, hops)
    }

    /** Sends held message [id] of [from] to its chat with 0 hops, as the user let it go; a notice when that chat closed. EDT. */
    fun sendHeld(from: Chat, id: String) {
        val message = from.takeHeld(id) ?: return
        val to = byRef(message.to.id) ?: return from.notice("\"${message.to.name}\" was closed, so the message wasn't sent.")
        deliver(from.ref, to, message.text, hops = 0)
    }

    /** Hands [text] to [to] on the EDT, waiting for it; says whether it starts now or waits behind a running turn. */
    private fun deliver(from: ChatRef, to: Chat, text: String, hops: Int): Delivery {
        var busy = false
        ApplicationManager.getApplication().invokeAndWait({
            busy = to.busy
            to.receive(from, text, hops)
        }, ModalityState.any())
        return if (busy) Delivery.Queued(to.ref) else Delivery.Sent(to.ref)
    }

    /** [chat] as other chats see it. */
    private fun summary(chat: Chat): ChatSummary = ChatSummary(
        ref = chat.ref,
        agent = chat.agent.name,
        status = when {
            !chat.started -> ChatStatus.NOT_STARTED
            chat.waiting -> ChatStatus.WAITING
            chat.busy -> ChatStatus.WORKING
            else -> ChatStatus.IDLE
        },
        folder = chat.cwd,
        branch = chat.shownBranch ?: chat.homeBranch,
        ticket = chat.session.sessionId?.let { id -> TicketStore.getInstance(project).read { it.current(id)?.displayId } },
        canReply = chat.session.canMessage,
    )
```

`Chat` needs `fun items(): List<ChatItem> = synchronized(lock) { items.values.toList() }`. Add it with KDoc "The items shown so far, oldest first. Any thread." Check that `Agent` has a `name` (`grep -n "class Agent" -A10 src/main/kotlin/tether/session/*.kt`) and that `Chat.notice(text, isError)` exists (`Chat.kt:668`). Use them as they are.

`TetherPrompt.kt`: append to `TEXT`:

```kotlin
        " Other Tether chats in this project can be listed, read and messaged with mcp__tether__list_chats, " +
        "mcp__tether__read_chat and mcp__tether__send_message. A message from another chat arrives labelled with its " +
        "name; when it asks for something back, reply with send_message."
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'tether.session.*' --tests 'tether.messaging.*'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/session/Chats.kt src/main/kotlin/tether/session/Chat.kt src/main/kotlin/tether/session/AgentSession.kt src/main/kotlin/tether/ide/tools/IdeTools.kt src/main/kotlin/tether/cli/TetherPrompt.kt src/test/kotlin/tether/session/ChatsTest.kt
git commit -m "Let chats list, read and message each other through the tether tools"
```

---

### Task 6: The loopback HTTP endpoint

**Files:**
- Create: `src/main/kotlin/tether/messaging/ChatToolServer.kt`
- Modify: `src/main/kotlin/tether/cli/Mcp.kt` (`McpEndpoint`), `src/main/resources/META-INF/plugin.xml` (application service, only if the project registers services in XML; it uses `@Service` annotations, so check with `grep -n applicationService src/main/resources/META-INF/plugin.xml`)
- Test: `src/test/kotlin/tether/messaging/ChatToolServerTest.kt`

**Interfaces:**
- Consumes: `McpServer` (`tether.cli`)
- Produces: `data class McpEndpoint(val url: String, val token: String)` in `tether.cli`, and `class ChatToolServer : Disposable { fun register(server: McpServer): McpEndpoint; fun unregister(endpoint: McpEndpoint); companion object { fun getInstance(): ChatToolServer } }`

- [ ] **Step 1: Write the failing test**

```kotlin
package tether.messaging

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tether.cli.McpServer
import tether.cli.McpTool
import tether.cli.ToolOutput
import tether.cli.parseJsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

class ChatToolServerTest {
    private val echo = object : McpTool {
        override val name = "echo"
        override val description = "Echoes"
        override val inputSchema = buildJsonObject { put("type", "object") }
        override fun call(args: JsonObject) = ToolOutput("ok")
    }
    private val server = ChatToolServer()
    private val endpoint = server.register(McpServer("tether", listOf(echo)))
    private val http = HttpClient.newHttpClient()

    @After fun stop() = server.dispose()

    private fun post(body: String, token: String? = endpoint.token): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI(endpoint.url)).POST(HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
        token?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test fun listensOnLoopbackOnly() {
        assertTrue(endpoint.url, endpoint.url.startsWith("http://127.0.0.1:") && endpoint.url.endsWith("/mcp"))
    }

    @Test fun aToolCallRoundTrips() {
        val response = post("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{}}}""")
        assertEquals(200, response.statusCode())
        assertTrue(response.headers().firstValue("Content-Type").get().startsWith("application/json"))
        assertTrue(response.body(), parseJsonObject(response.body())!!.toString().contains("\"ok\""))
    }

    @Test fun aNotificationIsAccepted() {
        assertEquals(202, post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").statusCode())
    }

    @Test fun aMissingOrWrongTokenIsRefused() {
        assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = null).statusCode())
        assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = "nope").statusCode())
    }

    @Test fun anUnregisteredTokenIsRefused() {
        server.unregister(endpoint)
        assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""").statusCode())
    }

    @Test fun getIsNotOffered() {
        val request = HttpRequest.newBuilder(URI(endpoint.url)).GET().header("Authorization", "Bearer ${endpoint.token}").build()
        assertEquals(405, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    @Test fun tokensAreLongAndDistinct() {
        val other = server.register(McpServer("tether", listOf(echo)))
        assertTrue(endpoint.token != other.token && endpoint.token.length >= 43)
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests 'tether.messaging.ChatToolServerTest'`
Expected: compilation fails because `ChatToolServer` is unresolved.

- [ ] **Step 3: Implement**

In `Mcp.kt`:

```kotlin
/** Where an agent reaches an MCP server over HTTP: [url], with `Authorization: Bearer [token]` on every request. */
data class McpEndpoint(val url: String, val token: String)
```

`ChatToolServer.kt`:

```kotlin
package tether.messaging

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.util.concurrency.AppExecutorUtil
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import tether.cli.McpEndpoint
import tether.cli.McpServer
import tether.cli.parseJsonObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Serves MCP servers to ACP agents over Streamable HTTP, answering each POST with plain JSON (no SSE). It listens on the
 * loopback address only, on a port picked when the first server is registered. Each registered server has its own
 * random bearer token, which is how a request finds its chat and how other local processes are kept out.
 */
@Service(Service.Level.APP)
class ChatToolServer : Disposable {
    private val servers = ConcurrentHashMap<String, McpServer>()
    private val random = SecureRandom()
    @Volatile private var http: HttpServer? = null

    /** Serves [server] under a new token; starts listening on first use. */
    fun register(server: McpServer): McpEndpoint {
        val token = newToken()
        servers[token] = server
        return McpEndpoint("http://127.0.0.1:${listening().address.port}$PATH", token)
    }

    /** Stops serving [endpoint]'s server; its token is refused from now on. */
    fun unregister(endpoint: McpEndpoint) {
        servers.remove(endpoint.token)
    }

    @Synchronized private fun listening(): HttpServer = http ?: HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
        it.createContext(PATH, ::handle)
        it.executor = AppExecutorUtil.getAppExecutorService()
        it.start()
        http = it
    }

    private fun newToken(): String = ByteArray(TOKEN_BYTES).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    /** Answers one request: 401 without a known token, 405 for anything but POST, 202 for a notification, else the reply. */
    private fun handle(exchange: HttpExchange) {
        exchange.use {
            val token = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.trim()
            val server = token?.let(servers::get) ?: return respond(exchange, 401)
            if (exchange.requestMethod != "POST") return respond(exchange, 405)
            val message = parseJsonObject(exchange.requestBody.readBytes().decodeToString()) ?: return respond(exchange, 400)
            if (!server.isRequest(message)) return respond(exchange, 202)
            val body = server.reply(message).toString().encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.write(body)
        }
    }

    private fun respond(exchange: HttpExchange, status: Int) = exchange.sendResponseHeaders(status, -1)

    override fun dispose() {
        http?.stop(0)
        servers.clear()
    }

    companion object {
        private const val PATH = "/mcp"
        private const val TOKEN_BYTES = 32

        fun getInstance(): ChatToolServer = service()
    }
}
```

In a plain JUnit test there's no IntelliJ application, so `AppExecutorUtil` may fail there. If it does, give the constructor a parameter `private val executor: Executor = AppExecutorUtil.getAppExecutorService()` and pass `Executors.newCachedThreadPool()` in the test.

- [ ] **Step 4: Run the test to verify it passes**

Run: `./gradlew test --tests 'tether.messaging.ChatToolServerTest'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/messaging/ChatToolServer.kt src/main/kotlin/tether/cli/Mcp.kt src/test/kotlin/tether/messaging/ChatToolServerTest.kt
git commit -m "Serve MCP tools to ACP agents over loopback HTTP"
```

---

### Task 7: ACP chats get the chat tools over HTTP

**Files:**
- Modify: `src/main/kotlin/tether/acp/AcpClient.kt`, `JsonAcpClient.kt`, `AcpSession.kt`, `src/main/kotlin/tether/session/Chats.kt`
- Test: `src/test/kotlin/tether/acp/JsonAcpClientTest.kt`, `src/test/kotlin/tether/acp/AcpSessionTest.kt`, `src/test/kotlin/tether/session/ChatsTest.kt`

**Interfaces:**
- Consumes: `McpEndpoint` and `ChatToolServer` (Task 6), `ChatIdeHost.chatTools()` (Task 5)
- Produces:
  - `AgentInfo(loadSession, images, httpMcp: Boolean = false)`
  - `AcpClient.newSession(cwd: String, mcpServers: List<McpEndpoint> = emptyList())` and `loadSession(sessionId, cwd, mcpServers = emptyList())`
  - `AcpSession(…, mcp: (() -> McpEndpoint?)? = null)`, whose `canMessage` is true once a session opened with the endpoint

- [ ] **Step 1: Write the failing tests**

`JsonAcpClientTest`, next to the test at line 79 that asserts an empty `mcpServers`:

```kotlin
    @Test fun readsWhetherTheAgentTakesHttpMcpServers() {
        val pending = client.connect(listener)
        reply(idOf("initialize"), """{"protocolVersion":1,"agentCapabilities":{"mcpCapabilities":{"http":true}}}""")
        assertTrue(pending.get().httpMcp)
    }

    @Test fun sendsTheGivenHttpServerWithItsToken() {
        connected()
        client.newSession("/a", listOf(McpEndpoint("http://127.0.0.1:5/mcp", "tok")))
        val server = lastRequest("session/new").obj("params")!!.arr("mcpServers")!!.single().jsonObject
        assertEquals("http", server.str("type"))
        assertEquals("tether", server.str("name"))
        assertEquals("http://127.0.0.1:5/mcp", server.str("url"))
        val header = server.arr("headers")!!.single().jsonObject
        assertEquals("Authorization", header.str("name"))
        assertEquals("Bearer tok", header.str("value"))
    }
```

Check how the existing tests call `connect` (the `listener` field name and the `connected()` helper at line 43) and match them.

`AcpSessionTest.kt`, in `FakeAcpClient` (top of the file): add `val servers = mutableListOf<List<McpEndpoint>>()` and change the two open methods so they keep `args` as they are (existing tests compare them) and record the servers separately:

```kotlin
    override fun newSession(cwd: String, mcpServers: List<McpEndpoint>) =
        Call<SessionOpened>(listOf("new", cwd)).also { opens += it; servers += mcpServers }.result
    override fun loadSession(sessionId: String, cwd: String, mcpServers: List<McpEndpoint>) =
        Call<SessionOpened>(listOf("load", sessionId, cwd)).also { opens += it; servers += mcpServers }.result
```

In `AcpSessionTest`, give the `session(...)` helper a parameter `mcp: (() -> McpEndpoint?)? = null` and pass `mcp = mcp` to `AcpSession`. Then add these tests, importing `tether.cli.McpEndpoint`:

```kotlin
    private val endpoint = McpEndpoint("http://127.0.0.1:5/mcp", "tok")

    @Test fun anAgentWithHttpMcpOpensWithTheChatToolsAndCanMessage() {
        val s = session(AgentInfo(loadSession = true, images = true, httpMcp = true), mcp = { endpoint })
        assertFalse(s.canMessage)
        client.ready()
        assertEquals(listOf(listOf(endpoint)), client.servers)
        assertTrue(s.canMessage)
    }

    @Test fun anAgentWithoutHttpMcpOpensWithNoServersAndCannotMessage() {
        val s = session(AgentInfo(loadSession = true, images = true, httpMcp = false), mcp = { endpoint })
        client.ready()
        assertEquals(listOf(emptyList<McpEndpoint>()), client.servers)
        assertFalse(s.canMessage)
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'tether.acp.*'`
Expected: compilation fails because `httpMcp` and the `mcpServers` parameter are unresolved.

- [ ] **Step 3: Implement**

`AcpClient.kt`:
- Change to `data class AgentInfo(val loadSession: Boolean, val images: Boolean, val httpMcp: Boolean = false)`.
- Give `newSession` and `loadSession` a trailing parameter `mcpServers: List<McpEndpoint> = emptyList()`, with KDoc saying that they are offered to the agent as HTTP MCP servers.

`JsonAcpClient.kt`:
- In `initialize`, add `httpMcp = capabilities?.obj("mcpCapabilities")?.bool("http") == true`.
- Pass `mcpServers` through to `sessionParams`, and replace `putJsonArray("mcpServers") {}` with:

```kotlin
            putJsonArray("mcpServers") {
                for (endpoint in mcpServers) addJsonObject {
                    put("type", "http")
                    put("name", MCP_SERVER_NAME)
                    put("url", endpoint.url)
                    putJsonArray("headers") { addJsonObject { put("name", "Authorization"); put("value", "Bearer ${endpoint.token}") } }
                }
            }
```

  Add `private const val MCP_SERVER_NAME = "tether"` to the companion.

`AcpSession.kt`:
- Add the constructor parameter `private val mcp: (() -> McpEndpoint?)? = null`, documented as "The chat tools' HTTP endpoint, offered when the agent takes HTTP MCP servers; null offers none."
- Add `@Volatile private var messaging = false` and `override val canMessage: Boolean get() = messaging`.
- In `open(c, info)` (`AcpSession.kt:109`), compute `val servers = if (info.httpMcp) listOfNotNull(mcp?.invoke()) else emptyList()` first, keep it in a field `private var offered: List<McpEndpoint> = emptyList()`, and pass `servers` to each of the three `newSession`/`loadSession` calls there. In `opened(c, opened, error)`, on success (no `error`), set `messaging = offered.isNotEmpty()`.

`Chats.kt`:
- Add `private val endpoints = ConcurrentHashMap<Int, McpEndpoint>()`.
- In `open`'s `acpSession` lambda, pass `mcp = { endpoints.getOrPut(chat.id) { ChatToolServer.getInstance().register(McpServer(ChatSession.IDE_SERVER, ide.chatTools())) } }`. Check that `IDE_SERVER` is accessible (`grep -n "IDE_SERVER =" src/main/kotlin/tether/session/ChatSession.kt`); if it is private, use the literal `"tether"` through a new `const val` in `ChatToolServer`'s companion.
- In `close`, add `endpoints.remove(chat.id)?.let(ChatToolServer.getInstance()::unregister)`.

Add a `ChatsTest` test: set `settings.acpCommand = "hermes acp"` and `chats.acpConnector = { _, _ -> FakeConnection().also { acpConnections += it } }`, as `ChatBridgeTest.setUp` does. Open a chat, `selectAgent` the ACP agent, start it, answer `initialize` with `"mcpCapabilities":{"http":true}`, and assert that the `session/new` request's `mcpServers` has one entry whose url starts with `http://127.0.0.1:`. Close the chat and assert that a POST with that token gets 401, using the `HttpClient` approach from Task 6.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'tether.acp.*' --tests 'tether.session.ChatsTest'`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/acp src/main/kotlin/tether/session/Chats.kt src/test/kotlin/tether/acp src/test/kotlin/tether/session/ChatsTest.kt
git commit -m "Offer ACP agents the chat tools over HTTP when they take HTTP MCP servers"
```

---

### Task 8: The page shows who a message is from, sent messages and held messages

Load `apple-hig-skills:hig-components-status` and `hig-patterns` before this task (CLAUDE.md).

**Files:**
- Modify: `src/main/kotlin/tether/ui/ChatBridge.kt`, `src/main/resources/webview/index.html`, `chat.js`, `chat.css`
- Test: `src/test/kotlin/tether/ui/ChatBridgeTest.kt`, `src/test/kotlin/tether/ui/WebAssetsTest.kt`, `src/test/resources/webview/messages.test.js`

**Interfaces:**
- Consumes: `Chat.held`, `takeHeld`, `discardHeld`, `HeldMessage`, `SessionView.held` (Task 4); `Chats.sendHeld`, `byRef` (Task 5); `UserText` JSON `from` (Task 1); `SendMessageTool.FULL_NAME` (Task 3)
- Produces:
  - Posts `{"type":"held","items":[{"id","to":{"id","name"},"text"}]}`.
  - Handles `{"type":"heldSend","id"}`, `{"type":"heldDiscard","id"}` and `{"type":"showChat","id":"c3"}`.

- [ ] **Step 1: Write the failing tests**

`ChatBridgeTest`:

```kotlin
    fun testHeldMessagesArePostedAndCanBeSentOrDiscarded() {
        chat.start()
        val other = chats.open(ChatSpec.inProject(root)).also { it.start() }
        bridge.handle("""{"type":"ready"}""")
        chat.hold(other.ref, "go on")
        val held = posted.last { it.str("type") == "held" }.arr("items")!!.single().jsonObject
        assertEquals("go on", held.str("text"))
        assertEquals(other.ref.id, held.obj("to")!!.str("id"))
        bridge.handle("""{"type":"heldSend","id":"${held.str("id")}"}""")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue(chat.held.isEmpty())
        assertTrue(connections[1].userMessages().single().contains("go on"))
        chat.hold(other.ref, "drop me")
        bridge.handle("""{"type":"heldDiscard","id":"${chat.held.single().id}"}""")
        assertTrue(chat.held.isEmpty())
        assertTrue(posted.last { it.str("type") == "held" }.arr("items")!!.isEmpty())
    }

    fun testAReceivedMessagePostsItsSenderAndBody() {
        chat.start()
        bridge.handle("""{"type":"ready"}""")
        chat.receive(tether.messaging.ChatRef("c9", "Payments"), "rerun", 1)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val item = posted.last { it.str("type") == "item" }.obj("item")!!
        assertEquals("Payments", item.obj("from")!!.str("name"))
        assertTrue(item.str("text")!!.endsWith("rerun"))
    }
```

`WebAssetsTest`:

```kotlin
    @Test fun thePageHasTheHeldMessageBannerAndItsActions() {
        val page = WebAssets.page()
        assertTrue(page.contains("<section id=\"held-bar\""))
        assertTrue(page.contains("'heldSend'"))
        assertTrue(page.contains("'showChat'"))
    }
```

`src/test/resources/webview/messages.test.js`, in the style of `tasks.test.js`:

```js
window.runMessagesTests = function () {
  const results = [];
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  const receive = (message) => window.chat.receive(message);
  const test = (name, run) => {
    try { run(); results.push({ name, passed: true }); }
    catch (error) { results.push({ name, passed: false, error: error.message }); }
  };
  const log = () => document.getElementById('log-content');
  const bar = () => document.getElementById('held-bar');
  const sent = (type) => window.__sent.filter((message) => message.type === type);
  window.__sent.length = 0;
  receive({ type: 'reset', items: [] });

  receive({ type: 'items', items: [{ id: 'u1', kind: 'user', text: 'rerun please', from: { id: 'c3', name: 'Payments' } }] });

  test('a message from another chat is labelled with its sender', () => {
    const msg = log().querySelector('.msg.user.from-chat');
    assert(msg, 'The message must be marked as from another chat');
    assert(msg.querySelector('.from').textContent.includes('Payments'), 'The label must name the sender');
    assert(!msg.textContent.includes('Message from Tether chat'), 'The header must not show');
  });

  test('the sender name selects its tab', () => {
    log().querySelector('.from button').click();
    assert(sent('showChat').some((m) => m.id === 'c3'), 'Clicking the name must ask for the sender tab');
  });

  receive({ type: 'items', items: [{ id: 't1', kind: 'tool', name: 'mcp__tether__send_message', input: { chat: 'Payments', text: 'hi' }, status: 'done', resultPreview: 'Queued for "Payments"; it\'ll run after its current turn.' }] });

  test('a sent message shows as a row naming its chat and outcome', () => {
    const row = log().querySelector('[data-id="t1"]');
    assert(row.textContent.includes('Message to Payments'), 'The row must name the chat');
    assert(row.textContent.includes('Queued'), 'The row must show the outcome');
  });

  test('the held bar is hidden with nothing held', () => {
    receive({ type: 'held', items: [] });
    assert(bar().hidden, 'An empty held bar must be hidden');
  });

  receive({ type: 'held', items: [{ id: 'held-1', to: { id: 'c3', name: 'Payments' }, text: 'Can you rerun\nthe tests?' }] });

  test('a held message shows its chat, first line and buttons', () => {
    assert(!bar().hidden, 'The held bar must show');
    assert(bar().textContent.includes('Payments') && bar().textContent.includes('Can you rerun'), 'It must name the chat and quote the first line');
    assert(!bar().textContent.includes('the tests?'), 'Only the first line is quoted');
  });

  test('Send and Discard post their actions', () => {
    bar().querySelector('[data-action="heldSend"]').click();
    bar().querySelector('[data-action="heldDiscard"]').click();
    assert(sent('heldSend').some((m) => m.id === 'held-1'), 'Send must post heldSend');
    assert(sent('heldDiscard').some((m) => m.id === 'held-1'), 'Discard must post heldDiscard');
  });

  return results;
};
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'tether.ui.ChatBridgeTest' --tests 'tether.ui.WebAssetsTest'`
Expected: FAIL. No `held` post is sent, there's no `#held-bar`, and the `from` assertion fails only if Task 1's `toJson` change is missing.

- [ ] **Step 3: Implement**

`ChatBridge.kt`. Add these cases to `handle`'s `when`, and import `tether.session.HeldMessage`:

```kotlin
            "heldSend" -> msg.str("id")?.let { Chats.getInstance(project).sendHeld(chat, it) }
            "heldDiscard" -> msg.str("id")?.let(chat::discardHeld)
            "showChat" -> msg.str("id")?.let { id -> Chats.getInstance(project).byRef(id)?.let { ChatTabs.find(project)?.select(it) } }
```

Add the override next to `queue`:

```kotlin
    override fun held(messages: List<HeldMessage>) = post(buildJsonObject {
        put("type", "held")
        putJsonArray("items") {
            for (m in messages) addJsonObject {
                put("id", m.id)
                putJsonObject("to") { put("id", m.to.id); put("name", m.to.name) }
                put("text", m.text)
            }
        }
    }.toString())
```

`index.html`: add after the `branch-bar` section:

```html
<section id="held-bar" aria-label="Held messages" hidden></section>
```

`chat.css`: add after the `#branch-bar` rules:

```css
#held-bar { display: flex; flex-direction: column; gap: 4px; padding: 6px 8px; border-bottom: 1px solid var(--warn-border); background: var(--warn-bg); }
#held-bar[hidden] { display: none; }
.held { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 8px; }
.held-text { flex: 1 1 16em; min-width: 0; overflow-wrap: anywhere; }
.held-actions { display: flex; gap: 4px; margin-left: auto; }
.msg.user.from-chat { background: color-mix(in srgb, var(--muted) 10%, var(--bg)); border-color: color-mix(in srgb, var(--muted) 30%, var(--bg)); }
.msg.user .from { font-size: .9em; color: var(--muted); margin-bottom: 2px; white-space: normal; }
.msg.user .from button { font: inherit; }
```

`chat.js`:

1. Constants near `TRACK_TICKET`: `const SEND_MESSAGE = 'mcp__tether__send_message';` and `const heldBar = document.getElementById('held-bar');` next to `branchBar`.
2. In `renderUser`, after setting `el.className`:

```js
    const from = item.from && typeof item.from.name === 'string' && typeof item.from.id === 'string' ? item.from : null;
    if (from) {
      el.classList.add('from-chat');
      el.append(h('div', { class: 'from' }, 'From ', h('button', { class: 'link', 'data-action': 'showChat', 'data-chat': from.id, title: 'Show this chat' }, from.name)));
    }
```

3. In `toolDescription`'s `switch`: `case SEND_MESSAGE: return 'Message to ' + str(i.chat);`.
4. In `renderToolRow`, after the error side note: `if (t.name === SEND_MESSAGE && typeof t.resultPreview === 'string') side.append(h('span', { class: 'tool-outcome' }, ' \u00b7 ' + firstLine(t.resultPreview).split(/[ :;]/)[0]));`
5. In the message `switch` next to `case 'branchBar'`: `case 'held': setHeld(msg); break;`.
6. Add next to `setBranchBar`:

```js
  /**
   * Shows the messages this chat sent other chats that were held for the user, each with the chat it was for, its first
   * line, and Send and Discard; hides the bar when none are held. Text is plain, never markup.
   */
  function setHeld(msg) {
    const items = Array.isArray(msg.items) ? msg.items.filter((m) => m && typeof m.id === 'string' && m.to && typeof m.to.name === 'string') : [];
    heldBar.hidden = !items.length;
    heldBar.replaceChildren(...items.map((m) => h('div', { class: 'held', role: 'status' },
      h('span', { class: 'held-text' }, 'Held a message to ', h('strong', {}, m.to.name), ': \u201c', firstLine(String(m.text || '')), '\u201d \u2014 the next in a row between chats without you.'),
      h('span', { class: 'held-actions' },
        h('button', { 'data-action': 'heldSend', 'data-id': m.id }, 'Send'),
        h('button', { class: 'link', 'data-action': 'heldDiscard', 'data-id': m.id }, 'Discard')))));
  }
```

7. In the click dispatcher, after the `queueSendNow` line:

```js
    else if (action === 'heldSend' || action === 'heldDiscard') send({ type: action, id: b.dataset.id });
    else if (action === 'showChat') send({ type: 'showChat', id: b.dataset.chat });
```

Check that `firstLine` exists (it's used in `toolDescription`) and that `h()` registers its buttons in `trusted` (`grep -n "trusted.add" src/main/resources/webview/chat.js`).

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'tether.ui.*'`
Expected: PASS

Then run `messages.test.js` the way the other `src/test/resources/webview/*.test.js` files are run. No Gradle task runs them. Load the built page (`WebAssets.page()`) with those test scripts in Chrome through the `chrome-devtools` skill, stub `window.__sent`, and call `window.runMessagesTests()`. If the repo has a runner script for this that you can't find, ask the user how they run these files rather than skipping them, and report every failing case.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/ui/ChatBridge.kt src/main/resources/webview src/test/kotlin/tether/ui src/test/resources/webview/messages.test.js
git commit -m "Show who a message came from, the messages sent, and the ones held"
```

---

### Task 9: Receive-only tooltip, then a full check in the IDE

**Files:**
- Modify: `src/main/kotlin/tether/ui/ChatBridge.kt` (the `agent` post), `src/main/resources/webview/chat.js` (agent picker tooltip)
- Test: `src/test/kotlin/tether/ui/ChatBridgeTest.kt`

**Interfaces:**
- Consumes: `AgentSession.canMessage` (Tasks 5 and 7)
- Produces: the `agent` post gains `"canMessage": Boolean`.

- [ ] **Step 1: Write the failing test**

Find `override fun agent(` in `ChatBridge.kt` and the existing test for the `agent` post in `ChatBridgeTest` (`grep -n "\"agent\"" src/test/kotlin/tether/ui/ChatBridgeTest.kt`). Add:

```kotlin
    fun testTheAgentPostSaysWhetherTheChatCanMessageOthers() {
        bridge.handle("""{"type":"ready"}""")
        assertEquals(true, posted.last { it.str("type") == "agent" }.bool("canMessage"))
    }
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests 'tether.ui.ChatBridgeTest.testTheAgentPostSaysWhetherTheChatCanMessageOthers'`
Expected: FAIL (null).

- [ ] **Step 3: Implement**

- In `ChatBridge.agent(...)`, add `put("canMessage", chat.session.canMessage)`.
- In `chat.js`, where the `agent` message sets the picker, set the tooltip of the selected ACP agent's control (`msg.canMessage === false`) to `'Can be messaged by other chats, but can\u2019t message them'`. When it's true, leave the existing tooltip.
- `AcpSession` only knows `canMessage` after the session opens. Make `Chat` call `showAgent(view)` again when the session state first becomes `IDLE` after start. Look at what `showAgent` posts and add the call in `listener.onState`, guarded by `!agent.native`.

- [ ] **Step 4: Run the whole suite**

Run: `./gradlew test`
Expected: PASS, apart from tests that already failed on `main` (check them against `git stash; ./gradlew test` on `main` if any fail).

- [ ] **Step 5: Check it in the IDE**

Use the `run` skill to start the sandbox IDE (`./gradlew runIde`) and work through this:

1. Open two Claude chats, A and B. In A, ask "List the other chats, then ask B to say hello back".
2. B gets a turn labelled "From A", and A gets B's reply labelled "From B".
3. Ask A to keep a ping-pong going with B. After three hops, A shows the held bar with Send and Discard, and its tab has the yellow dot.
4. Send it: it arrives with hop 0. Discard another: nothing arrives.
5. Restart the IDE. The "From" labels survive in both resumed chats.
6. With an ACP agent configured, check that its chat appears in `list_chats` and that a message from A arrives there. If the agent supports HTTP MCP, check that it can call `send_message` back.

Report what you saw at each point, including anything that didn't work.

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/tether src/main/resources/webview src/test/kotlin/tether/ui/ChatBridgeTest.kt
git commit -m "Say in the agent picker when an ACP chat can't message other chats"
```
