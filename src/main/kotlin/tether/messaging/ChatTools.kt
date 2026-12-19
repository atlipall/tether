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
