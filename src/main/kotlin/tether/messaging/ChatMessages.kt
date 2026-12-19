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

    private const val REPLY_HINT = "Reply with Tether's send_message tool if it asks for something back."
    private val HEADER = Regex("""\AMessage from Tether chat "(.*)" \(id (c\d+), hop (\d+)\)\. ${Regex.escape(REPLY_HINT)}\n\n""")

    /** [text] as chat [from] sends it, [hops] hops from the user. */
    fun compose(from: ChatRef, hops: Int, text: String): String =
        "Message from Tether chat \"${from.name}\" (id ${from.id}, hop $hops). $REPLY_HINT\n\n$text"

    /** The message [text] holds when it starts with the header; null for anything else, such as text the user typed. */
    fun parse(text: String): Received? {
        val match = HEADER.find(text) ?: return null
        val (name, id, hops) = match.destructured
        return Received(ChatRef(id, name), hops.toIntOrNull() ?: return null, text.substring(match.range.last + 1))
    }

    /** The hops of the message [text]: 0 for one the user typed. */
    fun hopsOf(text: String): Int = parse(text)?.hops ?: 0
}
