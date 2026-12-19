package tether.messaging

import kotlinx.serialization.json.JsonElement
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
    private val SUMMARY_KEYS = listOf("description", "file_path", "command", "pattern", "query", "url")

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
        is ChatItem.AssistantText -> if (item.parentId == null && !item.commandOutput && !item.streaming) "Reply: ${cut(item.text)}" else null
        is ChatItem.ToolCall -> if (item.parentId == null) "Tool: ${item.name}${summary(item)?.let { " — $it" }.orEmpty()} (${outcome(item.status)})" else null
        is ChatItem.TurnResult -> if (item.isError) "Turn failed: ${item.text.orEmpty()}" else null
        else -> null
    }

    private fun cut(text: String) =
        if (text.length <= MAX_REPLY) text else text.take(MAX_REPLY) + "… [cut: ${text.length - MAX_REPLY} more characters]"

    private fun summary(call: ChatItem.ToolCall): String? =
        SUMMARY_KEYS.firstNotNullOfOrNull { firstLine(call.input[it]) }

    private fun firstLine(value: JsonElement?): String? =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.lineSequence()?.firstOrNull()?.trim()?.ifEmpty { null }

    private fun outcome(status: ToolStatus) = when (status) {
        ToolStatus.RUNNING -> "running"
        ToolStatus.AWAITING_PERMISSION -> "waiting for permission"
        ToolStatus.DONE -> "done"
        ToolStatus.ERROR -> "failed"
        ToolStatus.DENIED -> "denied"
    }
}
